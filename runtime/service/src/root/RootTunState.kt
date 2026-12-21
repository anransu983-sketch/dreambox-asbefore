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

package com.suanran.dreambox.runtime.service.root

import android.content.Context
import android.os.RemoteCallbackList
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.root.RootTunStateStoreContract
import com.suanran.dreambox.runtime.api.root.RootTunStateStoreFactoryContract
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.api.root.rootTunDecode
import com.suanran.dreambox.runtime.api.root.rootTunEncode
import com.suanran.dreambox.service.root.IRootTunStateObserver
import com.tencent.mmkv.MMKV

class RootTunStateStore(@Suppress("UNUSED_PARAMETER") context: Context) : RootTunStateStoreContract {
    private val store = MMKV.mmkvWithID(STORE_ID, MMKV.MULTI_PROCESS_MODE)

    @Volatile private var cachedEncoded: String? = null

    @Volatile private var cachedStatus: RootTunStatus? = null

    @Synchronized
    override fun snapshot(): RootTunStatus {
        val encoded = store.decodeString(KEY_STATUS_JSON)
        if (!encoded.isNullOrBlank()) {
            val lastEncoded = cachedEncoded
            val lastStatus = cachedStatus
            if (lastEncoded != null && lastEncoded == encoded && lastStatus != null) {
                return lastStatus
            }
            // D-26：解码失败不缓存回退结果。旧实现把 legacy 回退连同损坏的
            // encoded 一起缓存，损坏 JSON 不变期间永远返回同一回退快照，
            // 后续 legacy 键更新/JSON 被修复都感知不到。
            return runCatching { rootTunDecode<RootTunStatus>(encoded) }
                .onSuccess { decoded ->
                    cachedEncoded = encoded
                    cachedStatus = decoded
                }
                .getOrElse { legacySnapshot() }
        }

        cachedEncoded = null
        cachedStatus = null
        return legacySnapshot()
    }

    override fun isRunning(): Boolean = snapshot().running

    @Synchronized
    override fun updateStatus(status: RootTunStatus) {
        // D-26 seq 协调：本地直写（seq==0，如主进程 markIdle）保留 store 现有
        // seq 不回退，观察者不会把这次更新当旧 seq 丢弃；带 seq 的写入（root
        // publisher 或主进程回写 root 状态）原样落盘，陈旧回写的 seq 回退由
        // 观察者 seqFloor 丢弃、publisher 下次以 max(store, 自身) 递增兜底。
        val existingEncoded = store.decodeString(KEY_STATUS_JSON)
        val existingSeq = if (existingEncoded.isNullOrBlank()) 0L else snapshot().seq
        val normalized =
            status.copy(
                running = status.state.isActiveOrStopping,
                seq = if (status.seq == 0L) existingSeq else status.seq,
            )
        val encoded = rootTunEncode(normalized)
        // D-26 原子化：单键 JSON 是权威状态、单次 encode 即提交点。已有 JSON 时
        // 先写 legacy 镜像键、最后写 JSON 提交，跨进程读方要么看到旧 JSON（完整
        // 旧状态）、要么看到新 JSON（完整新状态），不见撕裂组合；首次写入无 JSON
        // 可读时先写 JSON，避免读方落到写了一半的 legacy 键。
        if (existingEncoded.isNullOrBlank()) {
            store.encode(KEY_STATUS_JSON, encoded)
            writeLegacyKeys(normalized)
        } else {
            writeLegacyKeys(normalized)
            store.encode(KEY_STATUS_JSON, encoded)
        }
        cachedEncoded = encoded
        cachedStatus = normalized
    }

    private fun writeLegacyKeys(status: RootTunStatus) {
        store.encode(KEY_RUNNING, status.running)
        encodeNullable(KEY_LAST_ERROR, status.lastError)
        encodeNullable(KEY_PROFILE_UUID, status.profileUuid)
        encodeNullable(KEY_PROFILE_NAME, status.profileName)
    }

    override fun markIdle(error: String?) {
        updateStatus(
            RootTunStatus(
                state = RuntimePhase.Idle,
                lastError = error,
                runtimeReady = false,
                controllerReady = true,
            )
        )
    }

    @Synchronized
    override fun clear() {
        store.clearAll()
        cachedEncoded = null
        cachedStatus = null
    }

    private fun legacySnapshot(): RootTunStatus {
        val running = store.decodeBool(KEY_RUNNING, false)
        val state = if (running) RuntimePhase.Running else RuntimePhase.Idle
        return RootTunStatus(
            state = state,
            running = state.isActiveOrStopping,
            lastError = store.decodeString(KEY_LAST_ERROR),
            profileUuid = store.decodeString(KEY_PROFILE_UUID),
            profileName = store.decodeString(KEY_PROFILE_NAME),
            runtimeReady = state == RuntimePhase.Running,
            controllerReady = false,
        )
    }

    private fun encodeNullable(key: String, value: String?) {
        if (value.isNullOrBlank()) {
            store.removeValueForKey(key)
        } else {
            store.encode(key, value)
        }
    }

    private companion object {
        const val STORE_ID = "root_tun_state"
        const val KEY_STATUS_JSON = "status_json"
        const val KEY_RUNNING = "running"
        const val KEY_LAST_ERROR = "last_error"
        const val KEY_PROFILE_UUID = "profile_uuid"
        const val KEY_PROFILE_NAME = "profile_name"
    }
}

object RootTunStateStoreFactory : RootTunStateStoreFactoryContract {
    override fun create(context: Context): RootTunStateStoreContract {
        return RootTunStateStore(context)
    }
}

/**
 * Single root-side write path for [RootTunStateStore]. Wraps every store mutation with a fan-out
 * broadcast to registered [IRootTunStateObserver] callbacks so the main process can observe state
 * over a binder channel instead of polling shared MMKV.
 *
 * The store remains the backing persistence; this class only adds the push channel. With zero
 * observers registered, [update]/[markIdle] are behavior-identical to calling the store directly.
 */
class RootTunStatePublisher(private val store: RootTunStateStore) {
    private val observers = RemoteCallbackList<IRootTunStateObserver>()

    // Seeded from the persisted snapshot so a root-process restart keeps stamping
    // strictly after every status the main process may already have seen.
    private var seq: Long = store.snapshot().seq

    fun snapshot(): RootTunStatus = store.snapshot()

    @Synchronized
    fun update(status: RootTunStatus) {
        // D-26：seq 以 store 为准取 max 再递增。主进程可能直写 store（回写 root
        // 状态/本地 markIdle），只靠进程内计数器会在 root 重启或主进程写入更高
        // seq 后发出被观察者当旧 seq 丢弃的更新。
        seq = maxOf(seq, store.snapshot().seq) + 1
        store.updateStatus(status.copy(seq = seq))
        broadcast(store.snapshot())
    }

    @Synchronized
    fun markIdle(error: String? = null) {
        update(
            RootTunStatus(
                state = RuntimePhase.Idle,
                lastError = error,
                runtimeReady = false,
                controllerReady = true,
            )
        )
    }

    fun register(observer: IRootTunStateObserver) {
        observers.register(observer)
        runCatching { observer.onStatusChanged(encode(store.snapshot())) }
    }

    fun unregister(observer: IRootTunStateObserver) {
        observers.unregister(observer)
    }

    private fun broadcast(status: RootTunStatus) {
        val json = encode(status)
        val count = observers.beginBroadcast()
        try {
            for (i in 0 until count) {
                runCatching { observers.getBroadcastItem(i).onStatusChanged(json) }
            }
        } finally {
            observers.finishBroadcast()
        }
    }

    private fun encode(status: RootTunStatus): String = rootTunEncode(status)
}
