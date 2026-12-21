/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.runtime.service.session.telemetry

import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.traffic.Traffic
import com.suanran.dreambox.core.util.TrafficPushHub
import com.suanran.dreambox.runtime.api.root.rootTunEncode
import com.suanran.dreambox.runtime.service.session.RuntimeHost
import com.suanran.dreambox.runtime.service.session.spec.RuntimeLogChunk
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

internal class SessionRuntimeTelemetry(
    private val host: RuntimeHost,
    private val scope: CoroutineScope,
    private val onLogReadyChanged: (Boolean) -> Unit,
) {
    @Volatile
    private var logJob: Job? = null

    // A-42: every start/stop bumps the generation; a superseded job's finally must not
    // unsubscribe the new stream or flip logReady back off. All transitions (subscribe,
    // unsubscribe, ready notifications) are serialized on logLock so a stale job cannot
    // interleave its native subscribe/unsubscribe with the current one.
    private val logLock = Any()
    private var logGeneration = 0L
    private var currentUnsubscribe: (() -> Unit)? = null
    private val logSeq = AtomicLong(0L)

    // Raw messages, encoded only when queried: buffering is unconditional (bounded ring) so
    // the first queryRecentLogsJson already returns history (A-50), without paying the
    // encode cost for every log line when nobody is reading.
    private val recentLogs = ArrayDeque<Pair<Long, LogMessage>>()
    @Volatile
    private var localLogObserver: ((LogMessage) -> Unit)? = null

    // 流量数据统一从 TrafficPushHub 读取，不再独立轮询
    val trafficNow: StateFlow<Traffic> = TrafficPushHub.trafficNow
    val trafficTotal: StateFlow<Traffic> = TrafficPushHub.trafficTotal

    fun setLogObserver(observer: ((LogMessage) -> Unit)?) {
        localLogObserver = observer
    }

    fun queryRecentLogsJson(sinceSeq: Long): RuntimeLogChunk {
        synchronized(recentLogs) {
            val items =
                recentLogs.filter { it.first > sinceSeq }.map { rootTunEncode(it.second) }
            return RuntimeLogChunk(nextSeq = logSeq.get(), items = items)
        }
    }

    fun isLogStreaming(): Boolean = logJob?.isActive == true

    fun startLogStream(subscribe: () -> ReceiveChannel<LogMessage>, unsubscribe: () -> Unit) {
        synchronized(logLock) {
            stopLogStreamLocked()
            val generation = ++logGeneration
            currentUnsubscribe = unsubscribe
            logJob =
                scope.launch(Dispatchers.IO) {
                    var receiver: ReceiveChannel<LogMessage>? = null
                    try {
                        // Subscribe under the lock, and only if still current: a superseded job
                        // must not overwrite the native callback of the stream that replaced it.
                        synchronized(logLock) {
                            if (generation == logGeneration) {
                                receiver = subscribe()
                                host.onLogReady(true)
                                onLogReadyChanged(true)
                            }
                        }
                        val channel = receiver ?: return@launch
                        while (isActive) {
                            val item = channel.receive()
                            // A throwing consumer must not kill the stream (A-42).
                            runCatching { localLogObserver?.invoke(item) }
                                .onFailure { Timber.w(it, "local log observer failed") }
                            runCatching { host.onLogItem(item) }
                                .onFailure { Timber.w(it, "host log consumer failed") }
                            val seq = logSeq.incrementAndGet()
                            synchronized(recentLogs) {
                                recentLogs.addLast(seq to item)
                                while (recentLogs.size > MAX_BUFFERED_LOGS) {
                                    recentLogs.removeFirst()
                                }
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        // subscribe() failure or a closed channel: visible, not a silent dead job
                        // still reporting isLogStreaming()=true via a stale ready flag.
                        Timber.w(error, "log stream ended with error")
                    } finally {
                        receiver?.cancel()
                        synchronized(logLock) {
                            if (generation == logGeneration) {
                                currentUnsubscribe = null
                                runCatching { unsubscribe() }
                                    .onFailure { Timber.w(it, "log unsubscribe failed") }
                                host.onLogReady(false)
                                onLogReadyChanged(false)
                            }
                        }
                    }
                }
        }
    }

    fun stopLogStream() {
        synchronized(logLock) { stopLogStreamLocked() }
    }

    /** Caller must hold [logLock]. Bumping the generation retires the old job's finally. */
    private fun stopLogStreamLocked() {
        logGeneration++
        logJob?.cancel()
        logJob = null
        synchronized(recentLogs) { recentLogs.clear() }
        currentUnsubscribe?.let { unsubscribe ->
            currentUnsubscribe = null
            runCatching { unsubscribe() }
                .onFailure { Timber.w(it, "log unsubscribe failed") }
        }
        host.onLogReady(false)
    }

    /**
     * There is no independent telemetry/connection-tracking job: traffic comes from
     * TrafficPushHub and the only stream owned here is the log stream. Stopping telemetry
     * therefore stops that stream (idempotent) instead of being a silent no-op (A-50).
     */
    fun stopTelemetry() {
        stopLogStream()
    }

    private companion object {
        private const val MAX_BUFFERED_LOGS = 256
    }
}
