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

package com.suanran.dreambox.core.util.coroutine

import com.tencent.mmkv.MMKV
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gate for auto start behavior.
 *
 * Manual pause blocks auto start within the current process and, since D-42,
 * across process death: [markManualPaused] persists a marker in MMKV and
 * [clearManualPaused] (user resumed) removes it, so a periodic recovery
 * worker in a fresh process does not resurrect a proxy the user stopped by
 * hand. The store id / key are the contract shared with RuntimeRecoveryWorker
 * (runtime/service), which reads and clears the same marker; keep them in
 * sync via these constants, never by copying the literals.
 *
 * Foreground auto actions still run at most once per process lifetime.
 */
object AutoStartSessionGate {
    /** D-42 manual-pause marker store/key, shared with RuntimeRecoveryWorker. */
    const val MANUAL_PAUSE_STORE_ID = "runtime_recovery"
    const val KEY_MANUAL_PAUSED_AT = "manual_paused_at"

    private val paused = AtomicBoolean(false)
    private val autoInFlight = AtomicBoolean(false)
    private val autoHandled = AtomicBoolean(false)

    @Volatile
    private var manualPauseStore: MMKV? = null

    /**
     * MMKV must be initialized by the app before use; in a process where that
     * has not happened (or initialization failed) fall back to the in-memory
     * gate instead of crashing an auto-start check. A failed lookup is not
     * cached, so a later call after initialization still picks the store up.
     */
    private fun store(): MMKV? {
        manualPauseStore?.let { return it }
        val opened = runCatching {
            MMKV.mmkvWithID(MANUAL_PAUSE_STORE_ID, MMKV.MULTI_PROCESS_MODE)
        }.getOrNull() ?: return null
        manualPauseStore = opened
        return opened
    }

    fun markManualPaused() {
        paused.set(true)
        // Keep the earliest pause timestamp if a marker already exists
        // (mirrors RuntimeRecoveryWorker.persistManualPauseMarker).
        runCatching {
            val store = store() ?: return
            if (!store.containsKey(KEY_MANUAL_PAUSED_AT)) {
                store.encode(KEY_MANUAL_PAUSED_AT, System.currentTimeMillis())
            }
        }
    }

    fun clearManualPaused() {
        paused.set(false)
        runCatching { store()?.removeValueForKey(KEY_MANUAL_PAUSED_AT) }
    }

    fun shouldSkipAutoStart(): Boolean =
        paused.get() ||
            runCatching { store()?.containsKey(KEY_MANUAL_PAUSED_AT) == true }
                .getOrDefault(false)

    fun tryBeginAutoActions(): Boolean {
        if (autoHandled.get()) return false
        if (!autoInFlight.compareAndSet(false, true)) return false
        // Re-check after acquiring: finishAutoActions(markHandled = true) may have
        // run between the first check and the CAS (it sets autoHandled before
        // releasing autoInFlight), in which case this attempt must not proceed.
        if (autoHandled.get()) {
            autoInFlight.set(false)
            return false
        }
        return true
    }

    fun finishAutoActions(markHandled: Boolean) {
        // Mark handled BEFORE releasing the in-flight flag; the reverse order
        // leaves a window where tryBeginAutoActions() succeeds and the auto
        // actions run a second time.
        if (markHandled) autoHandled.set(true)
        autoInFlight.set(false)
    }
}
