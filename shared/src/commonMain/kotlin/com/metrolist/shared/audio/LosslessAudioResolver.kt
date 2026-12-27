/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.PlaybackFailureCategory
import com.metrolist.shared.settings.AudioClarityMode
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.logging.YtLogger
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import com.metrolist.shared.youtube.playback.StreamResolver
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "LosslessAudioResolver"
private const val LOOKUP_TIMEOUT_MS = 3_000L
private const val MAX_CACHE_ENTRIES = 128
private const val CACHE_TTL_MS = 15L * 60L * 1_000L
private const val MAX_LOSSLESS_RETRIES_PER_TRACK = 1
private const val DURATION_TOLERANCE_SECONDS = 2L
private const val MAX_RESPONSE_CHARS = 512 * 1024

private const val QUALITY_HI_RES = "HI_RES_LOSSLESS"
private const val QUALITY_LOSSLESS = "LOSSLESS"
private const val CLIENT_HIFI_API = "hifi-api"

private val RETRYABLE_HTTP_STATUSES = setOf(401, 403, 410)

private val PARENTHETICAL_NOISE =
    Regex(
        """\s*[\(\[](?:official\s*(?:music\s*)?(?:video|audio|visualizer|lyric\s*video)|lyrics?|hd|hq|4k|audio|video|remaster(?:ed)?(?:\s*\d{4})?|explicit|clean)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
private val FEAT_SUFFIX = Regex("""\s*(?:\(|\[)?(?:feat\.?|ft\.?|featuring)\s+[^\)\]]*(?:\)|\])?""", RegexOption.IGNORE_CASE)
private val NON_ALNUM = Regex("""[^\p{L}\p{N}\s]+""")
private val MULTI_SPACE = Regex("""\s+""")
private val IPV4_LITERAL = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

/**
 * Validates a JSON array of HTTPS mirror base URLs compatible with the open `hifi-api` schema.
 * Rejects non-HTTPS schemes, embedded credentials, loopback names, and raw IP literals.
 */
fun parseLosslessMirrorUrls(raw: String): List<String>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyList()
    val element = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
    val array = element as? JsonArray ?: return null
    val result = mutableListOf<String>()
    for (entry in array) {
        val value = (entry as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim() ?: return null
        if (value.isEmpty()) return null
        val normalized = value.trimEnd('/')
        val parsed = runCatching { Url(normalized) }.getOrNull() ?: return null
        if (!isSafeLosslessMirrorUrl(parsed)) return null
        if (normalized !in result) result += normalized
    }
    return result
}

internal fun isSafeLosslessMirrorUrl(url: Url): Boolean {
    if (url.protocol != URLProtocol.HTTPS) return false
    if (url.user != null || url.password != null) return false
    val host = url.host.lowercase()
    if (host.isBlank()) return false
    if (host == "localhost" || host.endsWith(".local") || host.endsWith(".localhost")) return false
    if (host.startsWith("[") || ':' in host || IPV4_LITERAL.matches(host)) return false
    return true
}

internal fun normalizeTrackText(raw: String): String =
    raw
        .replace(PARENTHETICAL_NOISE, " ")
        .replace(FEAT_SUFFIX, " ")
        .lowercase()
        .replace(NON_ALNUM, " ")
        .replace(MULTI_SPACE, " ")
        .trim()

internal data class LosslessCandidate(
    val id: String,
    val title: String,
    val artist: String,
    val durationSeconds: Long?,
)

private data class CacheKey(
    val videoId: String,
    val mode: AudioClarityMode,
)

private data class CachedEntry(
    val resource: PlaybackResource,
    val expiresAtMs: Long,
)

private data class ResolvedManifest(
    val streamUrl: String,
    val mimeType: String,
    val codecs: String,
    val sampleRate: Int,
    val bitDepth: Int,
    val bitrate: Int,
    val profileId: String,
)

/**
 * 2-tier audio waterfall decorating Metrolist's [StreamResolver]:
 *  - Tier 1: Hi-Res 24-bit/96kHz FLAC -> CD 16-bit/44.1kHz FLAC via fastest healthy HTTPS `hifi-api` mirror
 *    (`3000ms` total ceiling, `0ms` cached ISRC matching, 15-minute signed URL LRU cache).
 *  - Tier 2 (Guaranteed): YouTube Music HIGH (`Opus itag 251` / `AAC 141`).
 * Never bypasses DRM or authentication, and enforces max 1 lossless retry per track on 401/403/410.
 */
class LosslessAudioResolver(
    private val delegate: StreamResolver,
    private val httpClient: HttpClient,
    private val healthEngine: MirrorHealthEngine,
    private val registrySyncer: MirrorRegistrySyncer,
    private val isrcResolver: IsrcResolver,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : StreamResolver by delegate {
    private val cacheMutex = Mutex()
    private val urlCache = LinkedHashMap<CacheKey, CachedEntry>(MAX_CACHE_ENTRIES, 0.75f, true)
    private val retryCounts = mutableMapOf<String, Int>()
    private val bypassedTracks = mutableSetOf<String>()

    override suspend fun resolve(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
    ): PlaybackResource {
        clearTrackRetryState(videoId)
        val mode = Settings.shared.audioClarityMode
        val effectiveQuality = if (audioQuality == AudioQuality.LOW) audioQuality else AudioQuality.HIGH
        if (shouldBypassLossless(mode, hints, sourceSong, audioQuality)) {
            return delegate.resolve(videoId, hints, effectiveQuality, sourceSong)
        }
        sourceSong?.let(isrcResolver::warmAsync)
        val key = CacheKey(videoId, mode)
        readCache(key)?.let { return it }
        val resolved = tryResolveLossless(videoId, sourceSong, mode)
        if (resolved != null) {
            writeCache(key, resolved)
            return resolved
        }
        return delegate.resolve(videoId, hints, effectiveQuality, sourceSong)
    }

    override suspend fun resolveRemote(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
        refresh: Boolean,
        excludedProfiles: Set<String>,
    ): PlaybackResource {
        val mode = Settings.shared.audioClarityMode
        val effectiveQuality = if (audioQuality == AudioQuality.LOW) audioQuality else AudioQuality.HIGH
        val hifiExcluded = QUALITY_HI_RES in excludedProfiles && QUALITY_LOSSLESS in excludedProfiles
        val trackBypassed = cacheMutex.withLock { videoId in bypassedTracks }
        if (trackBypassed || hifiExcluded || shouldBypassLossless(mode, hints, sourceSong, audioQuality)) {
            return delegate.resolveRemote(videoId, hints, effectiveQuality, sourceSong, refresh, excludedProfiles)
        }
        sourceSong?.let(isrcResolver::warmAsync)
        val key = CacheKey(videoId, mode)
        if (refresh) {
            evictCache(videoId)
        } else {
            readCache(key)?.let { return it }
        }
        val allowedQualities = requestedQualities(mode).filterNot { it in excludedProfiles }
        if (allowedQualities.isNotEmpty()) {
            val resolved = tryResolveLossless(videoId, sourceSong, mode, allowedQualities)
            if (resolved != null) {
                writeCache(key, resolved)
                return resolved
            }
        }
        return delegate.resolveRemote(videoId, hints, effectiveQuality, sourceSong, refresh, excludedProfiles)
    }

    override suspend fun refresh(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
    ): PlaybackResource {
        evictCache(videoId)
        val effectiveQuality = if (audioQuality == AudioQuality.LOW) audioQuality else AudioQuality.HIGH
        return delegate.refresh(videoId, hints, effectiveQuality, sourceSong)
    }

    override suspend fun clearPlaybackFailures(videoId: String) {
        evictCache(videoId)
        clearTrackRetryState(videoId)
        delegate.clearPlaybackFailures(videoId)
    }

    override suspend fun reportPlaybackSuccess(
        profileId: String?,
        hints: ContentHints,
    ) {
        delegate.reportPlaybackSuccess(profileId, hints)
    }

    override suspend fun reportPlaybackFailure(
        videoId: String,
        clientName: String?,
        responseCode: Int?,
        profileId: String?,
        hints: ContentHints,
        category: PlaybackFailureCategory,
    ) {
        if (clientName == CLIENT_HIFI_API) {
            evictCache(videoId)
            val isAuthOrExpired = responseCode in RETRYABLE_HTTP_STATUSES
            cacheMutex.withLock {
                if (!isAuthOrExpired) {
                    bypassedTracks += videoId
                    retryCounts.remove(videoId)
                } else {
                    val attempts = (retryCounts[videoId] ?: 0) + 1
                    retryCounts[videoId] = attempts
                    if (attempts > MAX_LOSSLESS_RETRIES_PER_TRACK) {
                        bypassedTracks += videoId
                        retryCounts.remove(videoId)
                    }
                }
            }
        }
        delegate.reportPlaybackFailure(videoId, clientName, responseCode, profileId, hints, category)
    }

    private fun shouldBypassLossless(
        mode: AudioClarityMode,
        hints: ContentHints,
        sourceSong: SongItem?,
        audioQuality: AudioQuality,
    ): Boolean {
        if (!Settings.shared.audiophileAutopilotEnabled) return true
        if (!PlaybackNetworkStateStore.current.connected) return true
        if (mode == AudioClarityMode.HIGH_EFFICIENCY) return true
        if (audioQuality == AudioQuality.LOW) return true
        if (sourceSong == null) return true
        if (sourceSong.isLocal || sourceSong.isUploaded || sourceSong.isLive || sourceSong.isPodcast) return true
        if (hints.wantVideo || hints.isLive == true || hints.isUploaded == true || hints.playbackClientOverrideId != null) return true
        return candidateMirrors().isEmpty()
    }

    private fun candidateMirrors(): List<String> {
        val synced = registrySyncer.cachedMirrors()
        val devOverride = parseLosslessMirrorUrls(Settings.shared.losslessMirrorUrlsJson).orEmpty()
        return (synced + devOverride).distinct()
    }

    private fun requestedQualities(mode: AudioClarityMode): List<String> =
        when (mode) {
            AudioClarityMode.UNBEATABLE -> listOf(QUALITY_HI_RES, QUALITY_LOSSLESS)
            AudioClarityMode.LOSSLESS_CD -> listOf(QUALITY_LOSSLESS)
            AudioClarityMode.HIGH_EFFICIENCY -> emptyList()
        }

    private suspend fun tryResolveLossless(
        videoId: String,
        song: SongItem?,
        mode: AudioClarityMode,
        qualities: List<String> = requestedQualities(mode),
    ): PlaybackResource? {
        if (song == null || qualities.isEmpty()) return null
        val artist = song.artists.joinToString(" ") { it.name }.trim()
        val primaryArtist = song.artists.firstOrNull()?.name?.trim().orEmpty()
        val title = song.title.trim()
        if (title.isBlank()) return null
        val fallbackQuery = listOf(primaryArtist, title).filter(String::isNotBlank).joinToString(" - ")
        val cachedIsrc = isrcResolver.getCachedIsrc(videoId)
        val targetDuration = song.duration?.takeIf { it > 0L }
        val mirrors = healthEngine.rankedMirrors(candidateMirrors())
        if (mirrors.isEmpty()) return null

        return withTimeoutOrNull(LOOKUP_TIMEOUT_MS.milliseconds) {
            for (mirror in mirrors) {
                val startedAt = nowMs()
                try {
                    val candidate =
                        (cachedIsrc?.let { findCandidateByIsrc(mirror, it, targetDuration) })
                            ?: findBestCandidate(mirror, fallbackQuery, title, artist, targetDuration)
                    if (candidate == null) continue
                    for (quality in qualities) {
                        val manifest = fetchManifest(mirror, candidate.id, quality) ?: continue
                        healthEngine.recordSuccess(mirror, (nowMs() - startedAt).coerceAtLeast(1L))
                        val now = Clock.System.now()
                        return@withTimeoutOrNull PlaybackResource(
                            videoId = videoId,
                            url = manifest.streamUrl,
                            headers = emptyMap(),
                            loudnessDb = null,
                            expiresAt = now + CACHE_TTL_MS.milliseconds,
                            mimeType = manifest.mimeType,
                            codecs = manifest.codecs,
                            bitrate = manifest.bitrate,
                            sampleRate = manifest.sampleRate,
                            bitDepth = manifest.bitDepth,
                            durationSeconds = candidate.durationSeconds ?: targetDuration,
                            clientName = CLIENT_HIFI_API,
                            profileId = manifest.profileId,
                            requireBoundedRange = false,
                            allowPlaybackTrackingFallback = true,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    healthEngine.recordFailure(mirror)
                    YtLogger.d(
                        TAG,
                        "mirror lookup failed host=${runCatching { Url(mirror).host }.getOrDefault("unknown")} type=${error::class.simpleName}",
                    )
                }
            }
            null
        }
    }

    private suspend fun findCandidateByIsrc(
        mirror: String,
        isrc: String,
        targetDurationSeconds: Long?,
    ): LosslessCandidate? {
        val response =
            httpClient.get("$mirror/search/") {
                parameter("s", isrc)
            }
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) return null
        val root = json.parseToJsonElement(body).asObjectOrNull() ?: return null
        val items = extractSearchItems(root)
        return items.firstOrNull { candidate ->
            val duration = candidate.durationSeconds
            targetDurationSeconds == null || duration == null || abs(duration - targetDurationSeconds) <= DURATION_TOLERANCE_SECONDS
        }
    }

    private suspend fun findBestCandidate(
        mirror: String,
        query: String,
        targetTitle: String,
        targetArtist: String,
        targetDurationSeconds: Long?,
    ): LosslessCandidate? {
        val response =
            httpClient.get("$mirror/search/") {
                parameter("s", query)
            }
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) return null
        val root = json.parseToJsonElement(body).asObjectOrNull() ?: return null
        val items = extractSearchItems(root)
        if (items.isEmpty()) return null

        val normTitle = normalizeTrackText(targetTitle)
        val normArtist = normalizeTrackText(targetArtist)
        if (normTitle.isBlank()) return null

        val scored =
            items.mapNotNull { candidate ->
                val candTitle = normalizeTrackText(candidate.title)
                val candArtist = normalizeTrackText(candidate.artist)
                val titleMatch = candTitle == normTitle || (candTitle.contains(normTitle) && normTitle.length >= 4)
                if (!titleMatch) return@mapNotNull null

                val artistMatch =
                    normArtist.isBlank() ||
                        candArtist.contains(normArtist) ||
                        normArtist.contains(candArtist.substringBefore(' '))
                if (!artistMatch) return@mapNotNull null

                val duration = candidate.durationSeconds ?: fetchTrackDuration(mirror, candidate.id)
                if (targetDurationSeconds != null) {
                    if (duration == null || abs(duration - targetDurationSeconds) > DURATION_TOLERANCE_SECONDS) {
                        return@mapNotNull null
                    }
                }
                val exactTitleBonus = if (candTitle == normTitle) 10 else 0
                val durationPenalty = if (targetDurationSeconds != null && duration != null) abs(duration - targetDurationSeconds).toInt() else 2
                (exactTitleBonus - durationPenalty) to candidate.copy(durationSeconds = duration)
            }
        return scored.maxByOrNull { it.first }?.second
    }

    private suspend fun fetchTrackDuration(
        mirror: String,
        trackId: String,
    ): Long? {
        val response =
            httpClient.get("$mirror/info/") {
                parameter("id", trackId)
            }
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) return null
        val data = json.parseToJsonElement(body).asObjectOrNull()?.let { it["data"]?.asObjectOrNull() ?: it } ?: return null
        return data["duration"]?.jsonPrimitive?.longOrNull
    }

    private suspend fun fetchManifest(
        mirror: String,
        trackId: String,
        quality: String,
    ): ResolvedManifest? {
        val response =
            httpClient.get("$mirror/manifest/") {
                parameter("id", trackId)
                parameter("quality", quality)
            }
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) return null
        val raw = json.parseToJsonElement(body).asObjectOrNull() ?: return null
        val container = raw["data"]?.asObjectOrNull() ?: raw
        val manifestObj =
            container["manifest"]?.jsonPrimitive?.contentOrNull?.let(::decodeBase64Manifest)
                ?: container

        val encryption = manifestObj["encryptionType"]?.jsonPrimitive?.contentOrNull?.uppercase()
        if (encryption != null && encryption != "NONE") return null

        val mimeType = manifestObj["mimeType"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: return null
        if (!mimeType.contains("flac")) return null

        val streamUrl =
            manifestObj["urls"]
                ?.let { it as? JsonArray }
                ?.firstOrNull()
                ?.jsonPrimitive
                ?.contentOrNull
                ?.takeIf(::isValidStreamUrl)
                ?: manifestObj["url"]?.jsonPrimitive?.contentOrNull?.takeIf(::isValidStreamUrl)
                ?: return null

        val isHiRes = quality == QUALITY_HI_RES || container["audioQuality"]?.jsonPrimitive?.contentOrNull == QUALITY_HI_RES
        val sampleRate =
            manifestObj["sampleRate"]?.jsonPrimitive?.intOrNull
                ?: container["sampleRate"]?.jsonPrimitive?.intOrNull
                ?: if (isHiRes) 96_000 else 44_100
        val bitDepth =
            manifestObj["bitDepth"]?.jsonPrimitive?.intOrNull
                ?: container["bitDepth"]?.jsonPrimitive?.intOrNull
                ?: if (isHiRes) 24 else 16
        val bitrate =
            manifestObj["bitrate"]?.jsonPrimitive?.intOrNull
                ?: container["bitrate"]?.jsonPrimitive?.intOrNull
                ?: estimateFlacBitrate(sampleRate, bitDepth)
        val codecs = manifestObj["codecs"]?.jsonPrimitive?.contentOrNull?.ifBlank { "flac" } ?: "flac"
        return ResolvedManifest(
            streamUrl = streamUrl,
            mimeType = "audio/flac",
            codecs = codecs,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            bitrate = bitrate,
            profileId = if (bitDepth >= 24 || sampleRate > 48_000) QUALITY_HI_RES else QUALITY_LOSSLESS,
        )
    }

    private fun decodeBase64Manifest(encoded: String): JsonObject? =
        runCatching {
            val decoded = Base64.decode(encoded).decodeToString()
            json.parseToJsonElement(decoded).asObjectOrNull()
        }.getOrNull()

    private fun extractSearchItems(root: JsonObject): List<LosslessCandidate> {
        val dataNode = root["data"]?.asObjectOrNull() ?: root
        val array =
            dataNode["items"]?.let { it as? JsonArray }
                ?: dataNode["tracks"]?.asObjectOrNull()?.get("items")?.let { it as? JsonArray }
                ?: root["items"]?.let { it as? JsonArray }
                ?: return emptyList()
        return array.mapNotNull { entry ->
            val obj = entry.asObjectOrNull() ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val artist =
                obj["artist"]?.asObjectOrNull()?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: obj["artists"]
                        ?.let { it as? JsonArray }
                        ?.mapNotNull { it.asObjectOrNull()?.get("name")?.jsonPrimitive?.contentOrNull }
                        ?.joinToString(" ")
                    ?: ""
            val duration = obj["duration"]?.jsonPrimitive?.longOrNull
            LosslessCandidate(id = id, title = title, artist = artist, durationSeconds = duration)
        }
    }

    private fun isValidStreamUrl(url: String): Boolean {
        val parsed = runCatching { Url(url) }.getOrNull() ?: return false
        return isSafeLosslessMirrorUrl(parsed)
    }

    private fun estimateFlacBitrate(
        sampleRate: Int,
        bitDepth: Int,
    ): Int {
        // Typical lossless FLAC compression ratio (~0.62x uncompressed stereo PCM).
        val uncompressedBps = sampleRate.toLong() * bitDepth.toLong() * 2L
        return (uncompressedBps * 62L / 100L).toInt()
    }

    private suspend fun readCache(key: CacheKey): PlaybackResource? {
        val currentMs = nowMs()
        return cacheMutex.withLock {
            val entry = urlCache[key] ?: return@withLock null
            if (entry.expiresAtMs <= currentMs) {
                urlCache.remove(key)
                null
            } else {
                entry.resource
            }
        }
    }

    private suspend fun writeCache(
        key: CacheKey,
        resource: PlaybackResource,
    ) {
        val expiry = resource.expiresAt?.toEpochMilliseconds() ?: (nowMs() + CACHE_TTL_MS)
        cacheMutex.withLock {
            while (urlCache.size >= MAX_CACHE_ENTRIES) {
                val oldestKey = urlCache.keys.firstOrNull() ?: break
                urlCache.remove(oldestKey)
            }
            urlCache[key] = CachedEntry(resource, expiry)
        }
    }

    private suspend fun evictCache(videoId: String) {
        cacheMutex.withLock {
            urlCache.keys.removeAll { it.videoId == videoId }
        }
    }

    private suspend fun clearTrackRetryState(videoId: String) {
        cacheMutex.withLock {
            retryCounts.remove(videoId)
            bypassedTracks.remove(videoId)
        }
    }

    private fun JsonElement.asObjectOrNull(): JsonObject? = this as? JsonObject
}
