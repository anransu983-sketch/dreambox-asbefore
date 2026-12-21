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

package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import android.util.Log
import com.suanran.dreambox.runtime.service.session.spec.CompiledConfigPipeline
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex

/**
 * 解析UI中显示的代理组列表。
 * 当会话正在运行时，运行中的核心本身是代理组**顺序 + 成员资格 + 实时状态**的唯一权威来源：mihomo分叉保留`proxy-groups:`声明的顺序 （`config/config.go`），原生的`QueryProxyGroupNames`严格按照该声明顺序遍历GLOBAL提供商。
 * 由于rust覆盖路径现在已正确加载rawConfig，运行中的核心已能给出正确的顺序并附带实时的`now` / `proxies`，因此在运行期间进行规范化重新编译是多余的。
 * [canonicalGroups]（已编译的rawConfig，`proxy-groups:`声明顺序）仅作为预览来源保留，并作为核心加载完成前的瞬态窗口的回退方案。
 */
class RuntimeProxyGroupResolver(private val compiledConfigPipeline: CompiledConfigPipeline) {
    private companion object {
        const val TAG = "RuntimeProxyGroupResolver"

        /** 空编译结果的负缓存时长：防止坏配置/启动瞬态下每次刷新都重跑全量编译。 */
        const val NEGATIVE_CACHE_TTL_MS = 5_000L

        /**
         * 正缓存时长上限（A-27）：指纹不变时 provider 节点更新不会改变指纹，无 TTL 会让
         * 预览组列表无限期陈旧；到期后下一次调用重新编译预览刷新。
         */
        const val POSITIVE_CACHE_TTL_MS = 5 * 60_000L

        /** 等待编译互斥的上限：UI 预览编译不得无限期堵住启动的 expectedGroupNames。 */
        const val COMPILE_QUEUE_TIMEOUT_MS = 30_000L
    }
    /** 编译是阻塞 JNI 且不可中断，单飞互斥避免并发编译堆积饿死 CPU。 */
    private val compileMutex = Mutex()
    private val expectedNameCacheLock = Any()
    private var expectedNameCache: ExpectedGroupCache? = null
    private var expectedNameNegative: ExpectedGroupNegative? = null
    private val canonicalCacheLock = Any()
    private var canonicalCache: CanonicalGroupCache? = null
    private var canonicalNegative: CanonicalGroupNegative? = null
    /**
     * 权威的有序代理组列表，直接来自编译后的 rawConfig（`proxy-groups:`）。
     * 始终通过 [CompiledConfigPipeline.previewGroups] 从新编译中重建，因此它永远不会读取磁盘上过期的 runtime.yaml；由 [CanonicalGroupKey] 缓存，因此重新编译仅在配置/覆盖集实际发生变化（指纹翻转）时才会触发，而不是每次刷新都触发。
     * 空结果不会被正向缓存：启动窗口期间的瞬时空编译不得污染会话其余部分的缓存。相反，它被保存在短命的负缓存中，这样重复刷新就不会堆积无法编译的重复项。
     */
    suspend fun canonicalGroups(spec: RuntimeSpec, excludeNotSelectable: Boolean): List<ProxyGroup> {
        val cacheKey = CanonicalGroupKey(
            profileUuid = spec.profileUuid,
            effectiveFingerprint = spec.effectiveFingerprint,
            excludeNotSelectable = excludeNotSelectable,
            ageSecretKeyFingerprint = sha256Short(spec.ageSecretKey),
        )
        synchronized(canonicalCacheLock) {
            canonicalCache
                ?.takeIf { it.key == cacheKey && it.isFresh() }
                ?.let {
                    return it.groups
                }
            canonicalNegative
                ?.takeIf { it.key == cacheKey && it.isFresh() }
                ?.let {
                    return emptyList()
                }
        }
        if (!tryAcquireCompileMutex()) {
            // A preview compile is stuck/queued too long: serve the stale same-key cache if we
            // have one rather than blocking the caller (UI refresh / startup fallback) forever.
            Log.w(TAG, "canonicalGroups compile queue timeout; serving stale cache if present")
            return synchronized(canonicalCacheLock) {
                canonicalCache?.takeIf { it.key == cacheKey }?.groups ?: emptyList()
            }
        }
        try {
            // 双检：排队等锁期间可能已被并发调用者填充。
            synchronized(canonicalCacheLock) {
                canonicalCache
                    ?.takeIf { it.key == cacheKey && it.isFresh() }
                    ?.let { return it.groups }
                canonicalNegative
                    ?.takeIf { it.key == cacheKey && it.isFresh() }
                    ?.let { return emptyList() }
            }
            val groups =
                try {
                    compiledConfigPipeline.previewGroups(spec, excludeNotSelectable)
                        .filter { it.name.isNotBlank() }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "canonicalGroups preview failed", error)
                    emptyList()
                }
            synchronized(canonicalCacheLock) {
                if (groups.isNotEmpty()) {
                    canonicalCache =
                        CanonicalGroupCache(cacheKey, groups, System.currentTimeMillis())
                    canonicalNegative = null
                } else {
                    canonicalNegative = CanonicalGroupNegative(cacheKey, System.currentTimeMillis())
                }
            }
            return groups
        } finally {
            compileMutex.unlock()
        }
    }

    suspend fun expectedGroupNames(spec: RuntimeSpec, excludeNotSelectable: Boolean): List<String> {
        val cacheKey = ExpectedGroupKey(
            profileUuid = spec.profileUuid,
            effectiveFingerprint = spec.effectiveFingerprint,
            excludeNotSelectable = excludeNotSelectable,
            ageSecretKeyFingerprint = sha256Short(spec.ageSecretKey),
        )
        synchronized(expectedNameCacheLock) {
            expectedNameCache
                ?.takeIf { it.key == cacheKey && it.isFresh() }
                ?.let {
                    return it.names
                }
            expectedNameNegative
                ?.takeIf { it.key == cacheKey && it.isFresh() }
                ?.let { negative ->
                    // A cached compile failure must not masquerade as "no groups expected"
                    // (that is how startup verification got bypassed); a genuinely empty
                    // compile result still returns empty.
                    negative.failure?.let { throw IllegalStateException(it) }
                    return emptyList()
                }
        }
        if (!tryAcquireCompileMutex()) {
            throw IllegalStateException(
                "expected group preview compile queue timeout (${COMPILE_QUEUE_TIMEOUT_MS}ms)"
            )
        }
        try {
            // 双检：排队等锁期间可能已被并发调用者填充。
            synchronized(expectedNameCacheLock) {
                expectedNameCache
                    ?.takeIf { it.key == cacheKey && it.isFresh() }
                    ?.let { return it.names }
                expectedNameNegative
                    ?.takeIf { it.key == cacheKey && it.isFresh() }
                    ?.let { negative ->
                        negative.failure?.let { throw IllegalStateException(it) }
                        return emptyList()
                    }
            }
            // 所有配置文件（加密和非加密的）都会经过原生内存编译，因此预期的名称从不依赖于磁盘上的 runtime.yaml。
            val names =
                try {
                    compiledConfigPipeline.previewGroupNames(spec, excludeNotSelectable)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    synchronized(expectedNameCacheLock) {
                        expectedNameNegative =
                            ExpectedGroupNegative(
                                cacheKey,
                                System.currentTimeMillis(),
                                failure = "expected group preview failed: ${error.message}",
                            )
                    }
                    throw error
                }
            // 永远不要将空结果缓存为有效结果：启动窗口期间的瞬时空编译不得将整个会话锁定为空的预期名称集。
            synchronized(expectedNameCacheLock) {
                if (names.isNotEmpty()) {
                    expectedNameCache =
                        ExpectedGroupCache(cacheKey, names, System.currentTimeMillis())
                    expectedNameNegative = null
                } else {
                    expectedNameNegative =
                        ExpectedGroupNegative(cacheKey, System.currentTimeMillis(), failure = null)
                }
            }
            return names
        } finally {
            compileMutex.unlock()
        }
    }

    /**
     * Bounded wait for the preview compile mutex. Polling tryLock avoids the
     * timeout-cancels-lock() race where the lock can be acquired just as the timeout fires and
     * then never released.
     */
    private suspend fun tryAcquireCompileMutex(): Boolean {
        val deadline = System.currentTimeMillis() + COMPILE_QUEUE_TIMEOUT_MS
        while (true) {
            if (compileMutex.tryLock()) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(50)
        }
    }

    fun runtimeGroupNames(excludeNotSelectable: Boolean): List<String> =
        Clash.queryGroupNames(excludeNotSelectable)

    suspend fun resolvedGroupNames(
        spec: RuntimeSpec?,
        excludeNotSelectable: Boolean,
    ): List<String> {
        // Running core is the source of truth: GLOBAL provider order == proxy-groups declaration
        // order.
        val coreNames = runtimeGroupNames(excludeNotSelectable).filter(String::isNotBlank)
        if (coreNames.isNotEmpty()) {
            return coreNames
        }
        // Core not loaded yet (preview / transient start window): fall back to the compiled
        // rawConfig.
        return spec
            ?.let { canonicalGroups(it, excludeNotSelectable) }
            .orEmpty()
            .map(ProxyGroup::name)
            .filter(String::isNotBlank)
    }

    /**
     * The ordered, complete group list.
     *
     * @param enrichLive when true (running session) the list is taken straight from the live core
     *   ([coreGroups]): it already carries the `proxy-groups:` declaration order plus real-time
     *   `now` / `proxies`, so no canonical recompile is needed. When the core is not loaded yet
     *   (transient start window) or when [enrichLive] is false (preview / not running), the
     *   compiled rawConfig ([canonicalGroups]) is used instead.
     */
    suspend fun resolvedGroups(
        spec: RuntimeSpec?,
        excludeNotSelectable: Boolean,
        enrichLive: Boolean = true,
    ): List<ProxyGroup> {
        var partialCoreGroups: List<ProxyGroup> = emptyList()
        if (enrichLive) {
            val core = coreGroups(excludeNotSelectable)
            if (core != null && core.complete) {
                return core.groups
            }
            // Incomplete live table: do not accept it as complete (A-26) when a canonical list
            // can be compiled; keep it only as a last resort when there is no spec to compile.
            partialCoreGroups = core?.groups.orEmpty()
        }
        // Preview / core not loaded yet: use the compiled rawConfig (no running core to read from).
        val canonical = spec?.let { canonicalGroups(it, excludeNotSelectable) }.orEmpty()
        return canonical.ifEmpty { partialCoreGroups }
    }

    /**
     * Groups straight from the live core, in GLOBAL-provider order (== `proxy-groups:` declaration
     * order in the mihomo fork). One group-name query plus one batch query per call (A-26: the
     * trimmed-name lookup reuses the same name list instead of querying the core a second time,
     * which mattered under the 300ms startup readiness polling).
     *
     * Returns null when no core is loaded. [CoreGroups.complete] is false when any queried name
     * cannot be resolved to a usable group, signalling the caller to fall back to
     * [canonicalGroups] for a complete list instead of silently returning a partial one.
     */
    private fun coreGroups(excludeNotSelectable: Boolean): CoreGroups? {
        val names = runtimeGroupNames(excludeNotSelectable).filter(String::isNotBlank)
        if (names.isEmpty()) return null
        // Batch query: single JNI call replaces N × queryGroup() round-trips.
        val batchResult = Clash.queryGroupsBatch(names, ProxySort.Default)
        val batchByName = batchResult.associateBy { it.name }
        // Only build the trimmed lookup when an exact match is actually missing.
        val coreNamesByTrimmed by lazy { buildCoreNamesByTrimmed(names) }
        val distinctNames = names.distinct()
        val resolved = distinctNames.mapNotNull { name ->
            // Try exact match from batch result first.
            batchByName[name]?.takeIf(::isUsable)
                // Retry with the core's actual (untrimmed) key for this trimmed name.
                ?: run {
                    val actualKey = coreNamesByTrimmed[name.trim()]
                    if (actualKey != null && actualKey != name) {
                        batchByName[actualKey]?.takeIf(::isUsable)
                    } else null
                }
        }
        if (resolved.size < distinctNames.size) {
            Log.w(
                TAG,
                "coreGroups incomplete: resolved=${resolved.size} queried=${distinctNames.size};" +
                    " falling back to canonical groups",
            )
            return CoreGroups(resolved, complete = false)
        }
        return CoreGroups(resolved, complete = true)
    }

    private data class CoreGroups(
        val groups: List<ProxyGroup>,
        val complete: Boolean,
    )

    private fun buildCoreNamesByTrimmed(coreNames: List<String>): Map<String, String> {
        val lookup = HashMap<String, String>(coreNames.size)
        coreNames.forEach { coreName ->
            val key = coreName.trim()
            if (key.isEmpty()) return@forEach
            // Prefer an exact (already-trimmed) registration; only fill from an untrimmed twin when
            // no exact key has been recorded for this trimmed name.
            val existing = lookup[key]
            if (existing == null || (existing != key && coreName == key)) {
                lookup[key] = coreName
            }
        }
        return lookup
    }

    fun isUsable(group: ProxyGroup): Boolean {
        if (group.name.isBlank()) {
            return false
        }
        return group.type != Proxy.Type.Unknown ||
            group.proxies.isNotEmpty() ||
            group.now.isNotBlank() ||
            !group.icon.isNullOrBlank()
    }

    /**
     * Short SHA-256 hash of the age secret key. The raw key is NEVER stored in the cache key; only
     * this hash is. Returns the literal "none" when the profile is not age-encrypted so a
     * null/non-null transition still invalidates the caches.
     */
    private fun sha256Short(value: String?): String {
        if (value == null) return "none"
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private data class ExpectedGroupKey(
        val profileUuid: String,
        val effectiveFingerprint: String,
        val excludeNotSelectable: Boolean,
        val ageSecretKeyFingerprint: String,
    )

    private data class ExpectedGroupCache(
        val key: ExpectedGroupKey,
        val names: List<String>,
        val at: Long,
    ) {
        fun isFresh(): Boolean = System.currentTimeMillis() - at <= POSITIVE_CACHE_TTL_MS
    }

    private data class ExpectedGroupNegative(
        val key: ExpectedGroupKey,
        val at: Long,
        /** Non-null when the preview compile failed, as opposed to returning no groups. */
        val failure: String?,
    ) {
        fun isFresh(): Boolean = System.currentTimeMillis() - at <= NEGATIVE_CACHE_TTL_MS
    }

    private data class CanonicalGroupKey(
        val profileUuid: String,
        val effectiveFingerprint: String,
        val excludeNotSelectable: Boolean,
        val ageSecretKeyFingerprint: String,
    )

    private data class CanonicalGroupCache(
        val key: CanonicalGroupKey,
        val groups: List<ProxyGroup>,
        val at: Long,
    ) {
        fun isFresh(): Boolean = System.currentTimeMillis() - at <= POSITIVE_CACHE_TTL_MS
    }

    private data class CanonicalGroupNegative(
        val key: CanonicalGroupKey,
        val at: Long,
    ) {
        fun isFresh(): Boolean = System.currentTimeMillis() - at <= NEGATIVE_CACHE_TTL_MS
    }
}
