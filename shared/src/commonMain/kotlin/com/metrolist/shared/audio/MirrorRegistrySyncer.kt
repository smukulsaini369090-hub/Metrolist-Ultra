/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

import com.metrolist.shared.BuildConfig
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.logging.YtLogger
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "MirrorRegistrySyncer"
private const val SYNC_INTERVAL_MS = 12L * 60L * 60L * 1_000L
private const val FETCH_TIMEOUT_MS = 3_000L
private const val MAX_REGISTRY_CHARS = 128 * 1024

@Serializable
data class MirrorRegistryPayload(
    val mirrors: List<String> = emptyList(),
)

/**
 * Silently syncs and validates HTTPS `hifi-api` mirror endpoints from `BuildConfig.LOSSLESS_REGISTRY_URL`
 * at startup and at most every 12 hours, strictly on `Dispatchers.IO`.
 */
class MirrorRegistrySyncer(
    private val httpClient: HttpClient,
    private val healthEngine: MirrorHealthEngine,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val registryUrlProvider: () -> String = { BuildConfig.LOSSLESS_REGISTRY_URL },
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val syncMutex = Mutex()

    fun cachedMirrors(): List<String> =
        parseLosslessMirrorUrls(Settings.shared.losslessRegistryCacheJson).orEmpty()

    suspend fun syncIfStale(force: Boolean = false) {
        val registryUrl = registryUrlProvider().trim()
        if (registryUrl.isBlank()) return
        if (!PlaybackNetworkStateStore.current.connected) return
        val parsedRegistry = runCatching { Url(registryUrl) }.getOrNull() ?: return
        if (!isSafeLosslessMirrorUrl(parsedRegistry)) return

        syncMutex.withLock {
            val currentMs = nowMs()
            val lastSync = Settings.shared.losslessRegistrySyncedAtMs
            if (!force && lastSync > 0L && currentMs - lastSync < SYNC_INTERVAL_MS) {
                val existing = cachedMirrors()
                if (existing.isNotEmpty()) {
                    healthEngine.probeAll(existing)
                }
                return@withLock
            }

            val fetched =
                withContext(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(FETCH_TIMEOUT_MS.milliseconds) {
                            val response = httpClient.get(registryUrl)
                            if (!response.status.isSuccess()) return@withTimeoutOrNull null
                            val body = response.bodyAsText()
                            if (body.length > MAX_REGISTRY_CHARS) return@withTimeoutOrNull null
                            parseRegistryBody(body)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        YtLogger.d(TAG, "registry sync skipped type=${error::class.simpleName}")
                        null
                    }
                } ?: return@withLock

            val validated =
                fetched
                    .map { it.trim().trimEnd('/') }
                    .filter { candidate ->
                        val parsed = runCatching { Url(candidate) }.getOrNull()
                        parsed != null && isSafeLosslessMirrorUrl(parsed)
                    }.distinct()

            Settings.shared.losslessRegistryCacheJson = json.encodeToString(validated)
            Settings.shared.losslessRegistrySyncedAtMs = currentMs
            if (validated.isNotEmpty()) {
                healthEngine.probeAll(validated)
            }
        }
    }

    private fun parseRegistryBody(body: String): List<String>? {
        val element = runCatching { json.parseToJsonElement(body.trim()) }.getOrNull() ?: return null
        return when (element) {
            is JsonArray -> {
                element.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull }
            }

            else -> {
                runCatching { json.decodeFromString<MirrorRegistryPayload>(body).mirrors }.getOrNull()
            }
        }
    }
}
