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

package com.suanran.dreambox.runtime.api.contract

import android.os.SystemClock
import android.util.Log
import com.tencent.mmkv.MMKV
import java.util.UUID

/**
 * Cross-entry "an auto-start sequence is already running" gate (B-50/B-53).
 *
 * The v2 record is `elapsedRealtime|wallClock|ownerToken`:
 * - expiry is judged on the monotonic [SystemClock.elapsedRealtime] clock, so
 *   a wall-clock rollback/forward jump can neither clear a live gate nor
 *   keep a dead one alive. After a reboot elapsedRealtime restarts below
 *   the stored value, which is treated as expired.
 * - the owner token means only the acquirer can release its own mark;
 *   the legacy token-less [clear] only clears legacy marks.
 *
 * All read-modify-write sequences run under one in-process lock (the
 * auto-start entry points live in the main process). The MMKV store itself
 * is multi-process, but check-and-set across processes is not atomic; the
 * 5-minute expiry bounds any cross-process double-run.
 */
object AutoStartExecutionGate {
    private const val TAG = "AutoStartExecutionGate"
    private const val KEY_AUTO_START_EXECUTING_AT = "auto_start_executing_at"
    private const val KEY_AUTO_START_GATE_V2 = "auto_start_gate_v2"
    private const val LEGACY_OWNER = "legacy"
    // 5 minutes: covers warmup (≤30s) + profile update (≤30s) + activation poll (60s) with margin.
    private const val ACTIVE_WINDOW_MS = 5 * 60 * 1000L

    private val lock = Any()

    private data class GateRecord(val elapsedAt: Long, val wallAt: Long, val owner: String)

    private fun readRecord(serviceCache: MMKV): GateRecord? {
        val raw = serviceCache.decodeString(KEY_AUTO_START_GATE_V2) ?: return null
        val parts = raw.split('|', limit = 3)
        if (parts.size != 3) return null
        val elapsedAt = parts[0].toLongOrNull() ?: return null
        val wallAt = parts[1].toLongOrNull() ?: return null
        if (parts[2].isBlank()) return null
        return GateRecord(elapsedAt, wallAt, parts[2])
    }

    private fun encodeRecord(record: GateRecord): String =
        "${record.elapsedAt}|${record.wallAt}|${record.owner}"

    /** True while [record] is inside the active window on the monotonic clock. */
    private fun isRecordActive(record: GateRecord): Boolean {
        val elapsed = SystemClock.elapsedRealtime() - record.elapsedAt
        // elapsed < 0 means the device rebooted since the mark was written.
        return elapsed in 0..ACTIVE_WINDOW_MS
    }

    /**
     * Active record, clearing an expired/corrupt one. Caller must hold [lock].
     * Falls back to the legacy wall-clock key written by older versions.
     */
    private fun activeRecordLocked(serviceCache: MMKV, wallNow: Long): GateRecord? {
        val record = readRecord(serviceCache)
        if (record != null) {
            if (isRecordActive(record)) return record
            // Only clear the exact record we just read, never a fresher mark.
            if (serviceCache.decodeString(KEY_AUTO_START_GATE_V2) == encodeRecord(record)) {
                serviceCache.removeValueForKey(KEY_AUTO_START_GATE_V2)
            }
            return null
        }
        // Legacy v1 mark (wall clock only). A rollback makes it look expired;
        // that is the pre-B-53 behaviour and only affects marks from old builds.
        val legacyStartedAt = serviceCache.decodeLong(KEY_AUTO_START_EXECUTING_AT, 0L)
        if (legacyStartedAt <= 0L) return null
        val legacyActive = wallNow >= legacyStartedAt &&
            wallNow - legacyStartedAt <= ACTIVE_WINDOW_MS
        if (!legacyActive) {
            serviceCache.removeValueForKey(KEY_AUTO_START_EXECUTING_AT)
            return null
        }
        return GateRecord(elapsedAt = 0L, wallAt = legacyStartedAt, owner = LEGACY_OWNER)
    }

    /**
     * Atomically occupy the gate. Returns the owner token to pass to
     * [release], or null when another auto-start sequence already holds it.
     */
    fun tryAcquire(serviceCache: MMKV): String? = synchronized(lock) {
        val wallNow = System.currentTimeMillis()
        val active = activeRecordLocked(serviceCache, wallNow)
        if (active != null) {
            Log.i(TAG, "Auto-start gate already held by owner=${active.owner}")
            return@synchronized null
        }
        val token = UUID.randomUUID().toString()
        serviceCache.encode(
            KEY_AUTO_START_GATE_V2,
            encodeRecord(
                GateRecord(
                    elapsedAt = SystemClock.elapsedRealtime(),
                    wallAt = wallNow,
                    owner = token,
                )
            ),
        )
        serviceCache.removeValueForKey(KEY_AUTO_START_EXECUTING_AT)
        token
    }

    /** Release only the mark owned by [token]; a foreign mark is left intact. */
    fun release(serviceCache: MMKV, token: String?) {
        if (token.isNullOrBlank()) return
        synchronized(lock) {
            val record = readRecord(serviceCache)
            if (record?.owner == token) {
                serviceCache.removeValueForKey(KEY_AUTO_START_GATE_V2)
            } else if (record != null) {
                Log.w(TAG, "Ignoring auto-start gate release from non-owner")
            }
        }
    }

    /**
     * Legacy token-less mark (AutoRestartService via the bootstrap contract).
     * Does not steal a gate already held by someone else.
     */
    fun markStarted(serviceCache: MMKV, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val active = activeRecordLocked(serviceCache, now)
            if (active != null) {
                Log.i(TAG, "Auto-start gate already held by owner=${active.owner}; not stealing")
                return
            }
            serviceCache.encode(
                KEY_AUTO_START_GATE_V2,
                encodeRecord(
                    GateRecord(
                        elapsedAt = SystemClock.elapsedRealtime(),
                        wallAt = now,
                        owner = LEGACY_OWNER,
                    )
                ),
            )
            serviceCache.removeValueForKey(KEY_AUTO_START_EXECUTING_AT)
        }
    }

    /** Legacy token-less clear: only clears legacy marks, never a token owner's. */
    fun clear(serviceCache: MMKV) {
        synchronized(lock) {
            val record = readRecord(serviceCache)
            when {
                record == null -> serviceCache.removeValueForKey(KEY_AUTO_START_EXECUTING_AT)
                record.owner == LEGACY_OWNER -> {
                    serviceCache.removeValueForKey(KEY_AUTO_START_GATE_V2)
                    serviceCache.removeValueForKey(KEY_AUTO_START_EXECUTING_AT)
                }
                else -> Log.w(TAG, "Ignoring legacy clear of token-owned auto-start gate")
            }
        }
    }

    /**
     * [now] is the wall clock and is only used for legacy v1 marks; v2 marks
     * are judged on the monotonic clock.
     */
    fun isExecuting(serviceCache: MMKV, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) { activeRecordLocked(serviceCache, now) != null }
}
