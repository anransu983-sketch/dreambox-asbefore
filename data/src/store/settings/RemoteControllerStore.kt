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

package com.suanran.dreambox.data.store

import com.suanran.dreambox.core.contract.RemoteControllerStoreReader
import com.suanran.dreambox.core.model.PausedLocalRuntime
import com.suanran.dreambox.core.model.RemoteBackend
import com.tencent.mmkv.MMKV

/**
 * 持久化外部控制器模式状态：应用是否应作为纯遥控器运行、已保存的后端列表以及当前活跃的后端。
 *
 * 存储在独立的MMKV文件 (`remote_controller`) 中，使用 [MMKV.MULTI_PROCESS_MODE]，以确保UI进程和服务进程观察到相同的配置。
 *
 * [controllerEnabled] 表示用户偏好设置。应用仅在 [isActive] 为true时才会接管作为远程控制器（偏好设置开启、已选择后端，且该后端当前已连接）。
 */
class RemoteControllerStore(externalMmkv: MMKV) : MMKVPreference(externalMmkv = externalMmkv), RemoteControllerStoreReader {
    /** 主开关——开启时（且存在活跃的后端），应用将进入*遥控模式*。 */
    override val controllerEnabled by boolFlow(false)

    /**
     * 仅当会话实际附加到可达的远程后端时，此状态才为真。服务进程通过 [isActive] 读取此状态，以便在首选项已开启但控制器关闭时，不会跳过本地启动。
     *
     * C-21: backed by an expiring flag — the watchdog re-asserts `set(true)` on every probe
     * tick while attached, so a value left behind by a killed process reads as false after
     * [ATTACHED_TTL_MS] instead of claiming "attached" forever.
     */
    override val controllerAttached by expiringBoolFlow(ATTACHED_TTL_MS, key = "controllerAttached")

    // C-21: owner+mode live in one combined key so remember/take are single atomic writes;
    // the two Preference views below parse/patch that combined value. Legacy two-key values
    // are still read (and cleared on the next write/take).
    override val pausedLocalOwner by customFlow(
        default = "",
        getter = { _, _ -> readPausedLocal().first },
        setter = { _, value -> writePausedLocal(value, readPausedLocal().second) },
        key = "pausedLocalOwner",
    )
    override val pausedLocalMode by customFlow(
        default = "",
        getter = { _, _ -> readPausedLocal().second },
        setter = { _, value -> writePausedLocal(readPausedLocal().first, value) },
        key = "pausedLocalMode",
    )

    /** All saved backends. C-03: encrypted at rest (contains [RemoteBackend.secret]). */
    override val backends by encryptedJsonListFlow(
        default = emptyList<RemoteBackend>(),
        decode = { str -> decodeFromString<List<RemoteBackend>>(str) },
        encode = { value -> encodeToString(value) },
        key = "backends",
    )

    /** Id of the currently active backend, or blank if none selected. */
    override val activeBackendId by strFlow("")

    /** Convenience: resolve the active [RemoteBackend], or null if unset / missing. */
    override fun activeBackend(): RemoteBackend? {
        val id = activeBackendId.value
        if (id.isBlank()) return null
        return backends.value.firstOrNull { it.id == id }
    }

    /**首选项已启用且已选择后端——这并不意味着我们已接管。** */
    override fun isWanted(): Boolean = controllerEnabled.value && activeBackend() != null

    /**当前已连接到可达的远程控制器。*/
    override fun isActive(): Boolean = isWanted() && controllerAttached.value

    private fun readPausedLocal(): Pair<String, String> {
        val combined = mmkv.decodeString(KEY_PAUSED_LOCAL)
        if (combined != null) {
            val parts = combined.split(PAUSED_SEPARATOR, limit = 2)
            return (parts.getOrNull(0) ?: "") to (parts.getOrNull(1) ?: "")
        }
        // Legacy layout: two separate keys.
        return (mmkv.decodeString("pausedLocalOwner") ?: "") to
            (mmkv.decodeString("pausedLocalMode") ?: "")
    }

    private fun writePausedLocal(owner: String, mode: String): Boolean {
        val ok = if (owner.isBlank() && mode.isBlank()) {
            mmkv.removeValueForKey(KEY_PAUSED_LOCAL)
            true
        } else {
            mmkv.encode(KEY_PAUSED_LOCAL, owner + PAUSED_SEPARATOR + mode)
        }
        if (ok) {
            mmkv.removeValueForKey("pausedLocalOwner")
            mmkv.removeValueForKey("pausedLocalMode")
        }
        return ok
    }

    override fun rememberPausedLocal(ownerName: String, modeName: String) {
        synchronized(PAUSED_LOCK) {
            val (owner, mode) = readPausedLocal()
            // Keep a complete existing record; a half-written legacy record must not block
            // remembering a fresh one forever (C-21).
            if (owner.isNotBlank() && mode.isNotBlank()) return
            if (writePausedLocal(ownerName, modeName)) {
                pausedLocalOwner.refresh()
                pausedLocalMode.refresh()
            }
        }
    }

    override fun takePausedLocal(): PausedLocalRuntime? {
        synchronized(PAUSED_LOCK) {
            val (ownerName, modeName) = readPausedLocal()
            if (ownerName.isBlank() && modeName.isBlank()) return null
            // Always clear, even a half record, so it cannot wedge future remember/take.
            writePausedLocal("", "")
            pausedLocalOwner.refresh()
            pausedLocalMode.refresh()
            if (ownerName.isBlank() || modeName.isBlank()) return null
            return PausedLocalRuntime(ownerName = ownerName, modeName = modeName)
        }
    }

    companion object {
        private const val MMKV_ID = "remote_controller"
        private const val KEY_PAUSED_LOCAL = "pausedLocal"
        private const val PAUSED_SEPARATOR = "\u0001"
        // Watchdog probes at most every 60s (screen off); 10min leaves ample margin while
        // bounding how long a killed process can leave a stale "attached" behind.
        private const val ATTACHED_TTL_MS = 10 * 60 * 1_000L
        private val PAUSED_LOCK = Any()

        private val gate by lazy { RemoteControllerStore(MMKVProvider().getMMKV(MMKV_ID)) }

        fun isActive(): Boolean = gate.isActive()
    }
}
