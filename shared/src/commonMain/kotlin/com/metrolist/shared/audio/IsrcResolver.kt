/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

import com.metrolist.shared.BuildConfig
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.logging.YtLogger
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "IsrcResolver"
private const val MAX_ISRC_CACHE_ENTRIES = 512
private const val MUSICBRAINZ_TIMEOUT_MS = 1_500L
private const val MIN_REQUEST_INTERVAL_MS = 1_000L
private const val MAX_RESPONSE_CHARS = 256 * 1024
private const val ISRC_DURATION_TOLERANCE_MS = 3_000L
private val ISRC_FORMAT = Regex("""^[A-Z]{2}[A-Z0-9]{3}\d{7}$""")

@Serializable
data class MusicBrainzSearchResponse(
    val recordings: List<MusicBrainzRecording> = emptyList(),
)

@Serializable
data class MusicBrainzRecording(
    val title: String = "",
    val length: Long? = null,
    val isrcs: List<String> = emptyList(),
)

/**
 * Resolves 12-character studio-master ISRCs via MusicBrainz with zero Room schema changes.
 * Persists `{videoId -> isrc}` in a 512-entry LRU JSON cache backed by [Settings].
 * Cache reads are instant (`0ms`); misses warm asynchronously in the background so playback start
 * is never blocked.
 */
class IsrcResolver(
    private val httpClient: HttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val cacheMutex = Mutex()
    private val rateLimitMutex = Mutex()
    private val inflight = mutableSetOf<String>()
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loadedFromSettings = false
    private var lastRequestAtMs = 0L

    private val lruCache = LinkedHashMap<String, String>(MAX_ISRC_CACHE_ENTRIES, 0.75f, true)

    suspend fun getCachedIsrc(videoId: String): String? =
        cacheMutex.withLock {
            ensureLoadedLocked()
            lruCache[videoId]
        }

    fun warmAsync(song: SongItem) {
        if (!PlaybackNetworkStateStore.current.connected) return
        val title = song.title.trim()
        val artist = song.artists.firstOrNull()?.name?.trim().orEmpty()
        if (title.isBlank() || artist.isBlank()) return
        warmScope.launch {
            val shouldFetch =
                cacheMutex.withLock {
                    ensureLoadedLocked()
                    if (song.id in lruCache || !inflight.add(song.id)) {
                        false
                    } else {
                        true
                    }
                }
            if (!shouldFetch) return@launch
            try {
                val resolved = lookupMusicBrainzIsrc(title, artist, song.duration)
                if (resolved != null) {
                    storeIsrc(song.id, resolved)
                }
            } finally {
                cacheMutex.withLock { inflight.remove(song.id) }
            }
        }
    }

    private suspend fun lookupMusicBrainzIsrc(
        title: String,
        artist: String,
        durationSeconds: Long?,
    ): String? {
        if (!PlaybackNetworkStateStore.current.connected) return null
        val userAgent = "MetrolistUltra/${BuildConfig.APP_VERSION} (https://github.com/MetrolistGroup/Metrolist)"
        val escapedTitle = normalizeTrackText(title).ifBlank { title }
        val escapedArtist = normalizeTrackText(artist).ifBlank { artist }
        val query = """recording:"$escapedTitle" AND artist:"$escapedArtist""""
        return try {
            awaitRateLimitSlot()
            withTimeoutOrNull(MUSICBRAINZ_TIMEOUT_MS.milliseconds) {
                val response =
                    httpClient.get("https://musicbrainz.org/ws/2/recording") {
                        header(HttpHeaders.UserAgent, userAgent)
                        parameter("query", query)
                        parameter("fmt", "json")
                        parameter("limit", "5")
                    }
                if (!response.status.isSuccess()) return@withTimeoutOrNull null
                val body = response.bodyAsText()
                if (body.length > MAX_RESPONSE_CHARS) return@withTimeoutOrNull null
                val parsed = json.decodeFromString<MusicBrainzSearchResponse>(body)
                selectBestIsrc(parsed.recordings, durationSeconds)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            YtLogger.d(TAG, "ISRC lookup skipped type=${error::class.simpleName}")
            null
        }
    }

    private fun selectBestIsrc(
        recordings: List<MusicBrainzRecording>,
        durationSeconds: Long?,
    ): String? {
        val targetMs = durationSeconds?.takeIf { it > 0L }?.times(1_000L)
        val candidate =
            recordings
                .filter { it.isrcs.isNotEmpty() }
                .firstOrNull { recording ->
                    val lengthMs = recording.length
                    targetMs == null || lengthMs == null || abs(lengthMs - targetMs) <= ISRC_DURATION_TOLERANCE_MS
                } ?: return null
        return candidate.isrcs
            .map { it.trim().uppercase() }
            .firstOrNull { ISRC_FORMAT.matches(it) }
    }

    private suspend fun awaitRateLimitSlot() {
        rateLimitMutex.withLock {
            val now = nowMs()
            val waitMs = (lastRequestAtMs + MIN_REQUEST_INTERVAL_MS) - now
            if (waitMs > 0L) delay(waitMs.milliseconds)
            lastRequestAtMs = nowMs()
        }
    }

    private suspend fun storeIsrc(
        videoId: String,
        isrc: String,
    ) {
        val serialized =
            cacheMutex.withLock {
                ensureLoadedLocked()
                while (lruCache.size >= MAX_ISRC_CACHE_ENTRIES) {
                    val oldest = lruCache.keys.firstOrNull() ?: break
                    lruCache.remove(oldest)
                }
                lruCache[videoId] = isrc
                json.encodeToString(lruCache.toMap())
            }
        withContext(Dispatchers.IO) {
            Settings.shared.losslessIsrcCacheJson = serialized
        }
    }

    private fun ensureLoadedLocked() {
        if (loadedFromSettings) return
        loadedFromSettings = true
        val raw = Settings.shared.losslessIsrcCacheJson.trim()
        if (raw.isEmpty()) return
        val map = runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull() ?: return
        map.entries.take(MAX_ISRC_CACHE_ENTRIES).forEach { (id, isrc) ->
            if (id.isNotBlank() && ISRC_FORMAT.matches(isrc)) {
                lruCache[id] = isrc
            }
        }
    }
}
