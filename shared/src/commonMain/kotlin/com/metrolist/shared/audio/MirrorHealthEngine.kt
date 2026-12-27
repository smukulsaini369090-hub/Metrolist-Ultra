/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

import com.metrolist.shared.youtube.logging.YtLogger
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "MirrorHealthEngine"
private const val PROBE_TIMEOUT_MS = 2_000L
private const val CIRCUIT_FAILURE_THRESHOLD = 3
private const val CIRCUIT_COOLDOWN_MS = 5L * 60L * 1_000L

private data class MirrorHealthRecord(
    var latencyMs: Long = Long.MAX_VALUE,
    var consecutiveFailures: Int = 0,
    var cooldownUntilMs: Long = 0L,
    var lastStatusOk: Boolean = false,
)

/**
 * Silent background mirror health monitor and latency ranker.
 * Runs parallel lightweight probes (`2000ms` hard timeout) and enforces a per-mirror circuit
 * breaker (3 consecutive failures -> 5-minute cooldown) with zero user-facing latency UI.
 */
class MirrorHealthEngine(
    private val httpClient: HttpClient,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val mutex = Mutex()
    private val records = mutableMapOf<String, MirrorHealthRecord>()

    suspend fun probeAll(mirrors: List<String>) {
        if (mirrors.isEmpty()) return
        if (!PlaybackNetworkStateStore.current.connected) return
        val distinct = mirrors.distinct()
        withContext(Dispatchers.IO) {
            coroutineScope {
                distinct
                    .map { mirror ->
                        async { probeSingle(mirror) }
                    }.awaitAll()
            }
        }
    }

    suspend fun rankedMirrors(candidates: List<String>): List<String> {
        if (candidates.isEmpty()) return emptyList()
        val currentMs = nowMs()
        return mutex.withLock {
            val active =
                candidates
                    .distinct()
                    .filter { mirror ->
                        val record = records[mirror]
                        record == null || record.cooldownUntilMs <= currentMs
                    }
            if (active.isEmpty()) return@withLock emptyList()
            active.sortedWith(
                compareBy<String>(
                    { mirror -> if (records[mirror]?.lastStatusOk == true) 0 else 1 },
                    { mirror -> records[mirror]?.latencyMs ?: (Long.MAX_VALUE / 2) },
                ),
            )
        }
    }

    suspend fun recordSuccess(
        mirror: String,
        latencyMs: Long,
    ) {
        mutex.withLock {
            val record = records.getOrPut(mirror) { MirrorHealthRecord() }
            record.consecutiveFailures = 0
            record.cooldownUntilMs = 0L
            record.latencyMs = latencyMs.coerceAtLeast(1L)
            record.lastStatusOk = true
        }
    }

    suspend fun recordFailure(mirror: String) {
        val currentMs = nowMs()
        mutex.withLock {
            val record = records.getOrPut(mirror) { MirrorHealthRecord() }
            record.lastStatusOk = false
            record.latencyMs = Long.MAX_VALUE
            record.consecutiveFailures += 1
            if (record.consecutiveFailures >= CIRCUIT_FAILURE_THRESHOLD) {
                record.cooldownUntilMs = currentMs + CIRCUIT_COOLDOWN_MS
                record.consecutiveFailures = 0
                YtLogger.d(TAG, "mirror circuit open host=${safeHost(mirror)}")
            }
        }
    }

    private suspend fun probeSingle(mirror: String) {
        if (!PlaybackNetworkStateStore.current.connected) return
        val startedAt = nowMs()
        try {
            val statusCode =
                withTimeoutOrNull(PROBE_TIMEOUT_MS.milliseconds) {
                    httpClient.get("$mirror/").status.value
                }
            if (statusCode != null && statusCode in 200..499) {
                val elapsed = (nowMs() - startedAt).coerceAtLeast(1L)
                recordSuccess(mirror, elapsed)
            } else {
                recordFailure(mirror)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            recordFailure(mirror)
        }
    }

    private fun safeHost(mirror: String): String = runCatching { Url(mirror).host }.getOrDefault("unknown")
}
