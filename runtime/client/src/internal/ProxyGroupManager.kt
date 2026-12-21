package com.suanran.dreambox.runtime.client.internal

import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.bridge.Bridge
import com.suanran.dreambox.core.contract.ProxySelectTimeoutException
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.core.util.ProxyChainResolver
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import com.suanran.dreambox.runtime.client.RuntimeBackendRouter
import com.suanran.dreambox.runtime.client.remote.ServiceClient
import com.suanran.dreambox.runtime.client.root.RootTunController
import com.suanran.dreambox.runtime.client.manager.parseDelayMillis
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

internal class ProxyGroupManager(
    private val onProxyGroupsPublished: (List<ProxyGroupInfo>) -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val router: RuntimeBackendRouter? = null,
    private val appContext: android.content.Context? = null,
    private val snapshotProvider: () -> RuntimeSnapshot = { RuntimeSnapshot() },
    private val isRootSessionActive: () -> Boolean = { false },
    private val connectCurrentBackend: suspend () -> Unit = {},
    private val onScheduleFullRefresh: (Long) -> Unit = { _ -> },
) {
    private data class DelayCacheEntry(
        val delay: Int,
        val updatedAt: Long,
    )
    /** B-03: 延迟缓存键含后端/profile 作用域与组名，同名节点跨配置不串延迟。 */
    private data class DelayCacheKey(
        val scope: String,
        val groupName: String,
        val proxyName: String,
    )
    private data class PreviewCacheKey(
        val profileId: java.util.UUID,
        val profileUpdatedAt: Long,
        val excludeNotSelectable: Boolean,
        val overrideSignature: String,
    )
    /** B-01/B-05: 一次选择意图的序号与类型，迟到完成据此判新旧。 */
    private data class SelectionRequest(
        val seq: Long,
        val group: String,
        val proxyName: String,
        val force: Boolean,
    )
    private data class PreviewCacheEntry(val key: PreviewCacheKey, val groups: List<ProxyGroupInfo>)
    private companion object {
        const val PROXY_DELAY_CACHE_TTL_MS = 5 * 60 * 1000L
        const val PROXY_SELECT_FULL_REFRESH_DELAY_MS = 400L
        const val PROXY_GROUP_QUERY_TIMEOUT_MS = 8_000L
        /** 单次 patchSelector 超时。release 非阻塞 + closeConnByGroup 异步 + OnLeave 限流之后，选择路径只剩「改 Selector 内存状态 + cachefile 落盘 + 起后台关连接」，正常毫秒级返回；3s 只兜 cachefile 磁盘抖动 / 残留的原生阻塞。 */
        const val SELECT_TIMEOUT_MS = 3_000L
        /** 含恢复重试在内的总尝试次数：第 1 次阻塞 → 恢复控制链 → 再试 1 次。 */
        const val SELECT_MAX_ATTEMPTS = 2
        /** 有效延迟上限，与 UI 口径一致；65535 等哨兵/超限值视为失败（B-03）。 */
        const val MAX_VALID_DELAY_MS = 5_000
        /** 单组 healthCheck 上限（B-08）。 */
        const val HEALTH_CHECK_TIMEOUT_MS = 4_500L
        /** healthCheckAll 总预算，须小于调用方 5s 超时，留出刷新余量（B-08）。 */
        const val HEALTH_CHECK_ALL_TIMEOUT_MS = 4_500L
        const val HEALTH_CHECK_ALL_CONCURRENCY = 4
        /** 单节点测速上限（B-08）。 */
        const val HEALTH_CHECK_PROXY_TIMEOUT_MS = 5_500L
        /** 单节点测速完成后合并刷新的静默期：并发完成只触发最后一次（B-56）。 */
        const val DELAY_TEST_REFRESH_COALESCE_MS = 250L
        private val UNSET_RESULT = Any()
    }
    @Volatile
    private var previewCacheEntry: PreviewCacheEntry? = null
    @Volatile
    private var previewProfile: Profile? = null

    fun setPreviewProfile(profile: Profile?) {
        previewProfile = profile
        // B-10: profile 切换后旧预览缓存立即失效，不等下一次 fallback 才发现归属不符。
        val cached = previewCacheEntry
        if (cached != null && cached.key.profileId != profile?.uuid) {
            previewCacheEntry = null
        }
    }
    /** 保护 _proxyGroups 读-改-写与 hash 状态；publishProxyGroups 必须在此锁内调用。 */
    private val refreshProxyGroupsMutex = Mutex()
    /**
     * B-07: 查询门许可由实际查询 job 持有到原生调用真正返回（含被超时遗弃的 job），
     * 外层超时/取消不释放，避免下一轮查询与遗弃查询并发进 JNI。
     * tryAcquire 失败即跳过本轮（轮询/调度刷新会重试），不阻塞协程。
     */
    private val queryGate = Semaphore(1)
    /** 查询代次：clearGroups 与新查询递增，迟到结果发布前校验（B-07）。 */
    private val queryGeneration = AtomicLong(0L)
    private val proxyDelayCache = ConcurrentHashMap<DelayCacheKey, DelayCacheEntry>()
    private val pendingGroupsRefreshJob =
        java.util.concurrent.atomic.AtomicReference<Job?>(null)
    private val pendingGroupRefreshJobs = ConcurrentHashMap<String, Job>()
    @Volatile
    private var lastProxyGroupsHash: Int = 0
    @Volatile
    private var lastRawGroupsHash: Int = 0
    /** B-06: 哨兵初值区分「从未成功查询」与 native 版本恒 0。 */
    @Volatile
    private var lastProxyGroupVersion = Long.MIN_VALUE
    @Volatile
    private var lastDelayCacheScope: String? = null
    private val _proxyGroups = MutableStateFlow<List<ProxyGroupInfo>>(emptyList())
    /** B-01/B-05: 选择串行化互斥 + 每组最新/已生效选择序号。 */
    private val selectMutex = Mutex()
    private val selectSeq = AtomicLong(0L)
    private val latestSelectionByGroup = ConcurrentHashMap<String, SelectionRequest>()
    private val appliedSelectionByGroup = ConcurrentHashMap<String, SelectionRequest>()
    private val appliedSelectionSeq = AtomicLong(0L)
    private val selectAttemptSeq = AtomicLong(0L)
    private val correctedAbandonedAttempts = ConcurrentHashMap.newKeySet<Long>()
    /**
     * B-56: 延迟测试活跃计数（非布尔）——并发测速先完成者不提前解除，
     * 轮询刷新在全部测速结束前持续跳过。
     */
    private val delayTestActiveCount = AtomicInteger(0)
    val isDelayTestActive: Boolean
        get() = delayTestActiveCount.get() > 0

    fun markDelayTestActive(active: Boolean) {
        if (active) {
            delayTestActiveCount.incrementAndGet()
        } else {
            delayTestActiveCount.updateAndGet { current -> maxOf(0, current - 1) }
        }
    }
    val proxyGroups: StateFlow<List<ProxyGroupInfo>> = _proxyGroups.asStateFlow()
    private val _resolvedPrimaryNode = MutableStateFlow<Proxy?>(null)
    val resolvedPrimaryNode: StateFlow<Proxy?> = _resolvedPrimaryNode.asStateFlow()
    suspend fun refreshProxyGroups(
        appContext: android.content.Context,
        snapshot: RuntimeSnapshot,
        isRootSessionActive: () -> Boolean,
        connectCurrentBackend: suspend () -> Unit,
        force: Boolean = false,
    ) {
        refreshProxyGroupsInner(appContext, snapshot, isRootSessionActive, connectCurrentBackend, force)
    }
    private suspend fun refreshProxyGroupsInner(
        appContext: android.content.Context,
        snapshot: RuntimeSnapshot,
        isRootSessionActive: () -> Boolean,
        connectCurrentBackend: suspend () -> Unit,
        force: Boolean,
    ) {
        // B-06: 版本门控只读不消费——查询成功发布后才记下版本号；
        // 查询被跳过/失败/超时都不消费，下轮轮询仍会重试。
        // 版本为 0 视为未知（native 未上报），不据此跳过。
        var pendingVersion: Long? = null
        // native 版本号只反映本地内核；root/remote 后端不走此门控，避免拿旧本地版本误判。
        if (snapshot.running && snapshot.owner == RuntimeOwner.LocalTun) {
            val version = runCatching { Bridge.requireReady().nativeQueryProxyGroupVersion() }
                .getOrNull()
            if (!force && _proxyGroups.value.isNotEmpty() &&
                version != null && version != 0L && version == lastProxyGroupVersion
            ) {
                return
            }
            pendingVersion = version
        }
        // B-07: 查询门由实际 job 持有到原生返回；被占（含遗弃 job 未结束）直接跳过本轮。
        if (!queryGate.tryAcquire()) {
            Timber.d("refreshProxyGroupsInner: query already in flight, skipping")
            return
        }
        val generation = queryGeneration.incrementAndGet()
        val appliedSeqAtStart = appliedSelectionSeq.get()
        val groups = try {
            withAbandonableTimeout(
                PROXY_GROUP_QUERY_TIMEOUT_MS,
                "refreshProxyGroupsInner",
                onJobFinished = { _, _ -> queryGate.release() },
            ) {
                withContext(Dispatchers.IO) {
                    try {
                        if (!snapshot.running) {
                            return@withContext queryPreviewProxyGroups(appContext, connectCurrentBackend)
                        }
                        if (snapshot.owner == RuntimeOwner.RootTun && !isRootSessionActive()) {
                            error("RootTun runtime not ready")
                        }
                        if (snapshot.owner == RuntimeOwner.RootTun) {
                            RootTunController.queryAllProxyGroups(
                                    context = appContext,
                                    excludeNotSelectable = false,
                                )
                                .let(::toProxyGroupInfos)
                        } else {
                            connectCurrentBackend()
                            ServiceClient.clash()
                                .queryAllProxyGroups(excludeNotSelectable = false)
                                .let(::toProxyGroupInfos)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (error: Exception) {
                        Timber.e(error, "Failed to refresh proxy groups")
                        null
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        }
        // B-07: 迟到结果发布前校验代次与快照，停代理/切后端后的旧查询不复活分组。
        if (generation != queryGeneration.get() || isSnapshotStale(snapshot)) {
            Timber.d("refreshProxyGroupsInner: discarding stale query result")
            return
        }
        refreshProxyGroupsMutex.withLock {
            if (generation != queryGeneration.get() || isSnapshotStale(snapshot)) {
                Timber.d("refreshProxyGroupsInner: discarding stale query result before publish")
                return@withLock
            }
            if (groups != null && (groups.isNotEmpty() || snapshot.running)) {
                // B-05: 查询期间生效的选择不被查询开始前的旧 now 覆盖。
                publishProxyGroups(
                    mergeAppliedSelections(groups, appliedSeqAtStart),
                    cacheForPreview = true,
                    snapshot = snapshot,
                )
                // B-06: 查询成功后才消费版本号。
                pendingVersion?.let { lastProxyGroupVersion = it }
            } else if (!snapshot.running) {
                val cached = previewCacheFallback(
                    phase = snapshot.phase,
                    profile = previewProfile,
                    excludeNotSelectable = false,
                )
                if (!cached.isNullOrEmpty()) {
                    publishProxyGroups(cached, cacheForPreview = false, snapshot = snapshot)
                } else if (snapshot.phase == RuntimePhase.Idle || snapshot.phase == RuntimePhase.Failed) {
                    // B-10: 无归属匹配的预览缓存时清空，不展示上一配置的分组。
                    publishProxyGroups(emptyList(), cacheForPreview = false, snapshot = snapshot)
                }
            }
            // 查询失败（groups == null 且运行中）保留旧数据，版本号未消费，下轮重试。
        }
    }

    /** 快照是否已被更新的会话取代（代次/后端/profile/运行态任一变化）。 */
    private fun isSnapshotStale(snapshot: RuntimeSnapshot): Boolean {
        val current = snapshotProvider()
        if (current.generation != snapshot.generation) return true
        if (current.owner != snapshot.owner) return true
        if (current.running != snapshot.running) return true
        val capturedProfile = snapshot.profileUuid
        val currentProfile = current.profileUuid
        if (capturedProfile != null && currentProfile != null && capturedProfile != currentProfile) {
            return true
        }
        return false
    }

    /** B-05: 把查询开始后生效的选择合并进查询结果，避免乐观选择被旧快照回退。 */
    private fun mergeAppliedSelections(
        groups: List<ProxyGroupInfo>,
        appliedSeqAtStart: Long,
    ): List<ProxyGroupInfo> {
        if (appliedSelectionSeq.get() <= appliedSeqAtStart) return groups
        return groups.map { group ->
            val applied = appliedSelectionByGroup[group.name]
            if (applied == null || applied.seq <= appliedSeqAtStart) {
                group
            } else {
                val desired = applied.proxyName.trim()
                group.copy(
                    now = desired.ifEmpty { group.now },
                    fixed = if (applied.force) desired else group.fixed,
                )
            }
        }
    }

    /**
     * 用于UI触发刷新的非阻塞变体。
     * B-07: 等待超时只放弃等待、不取消刷新本身，迟到结果仍可发布（代次/快照校验把关），
     * 不再像 withTimeoutOrNull 包裹那样把查询变成只占线程的遗弃 job。
     */
    suspend fun refreshProxyGroupsNonBlocking(
        appContext: android.content.Context,
        snapshot: RuntimeSnapshot,
        isRootSessionActive: () -> Boolean,
        connectCurrentBackend: suspend () -> Unit,
    ) {
        val deferred = scope.async {
            refreshProxyGroupsInner(appContext, snapshot, isRootSessionActive, connectCurrentBackend, force = true)
        }
        val completed = withTimeoutOrNull(500L) { deferred.await() }
        if (completed == null) {
            Timber.d("refreshProxyGroupsNonBlocking: still running after 500ms, refresh continues in background")
        }
    }
    /**
     * 用于后台同步的尝试变体。queryGate 已在 refreshProxyGroupsInner 内部，
     * 防止并发 JNI 调用，mutex 仅保护快速状态更新，无需外部 tryLock 包装。
     */
    suspend fun refreshProxyGroupsTryLock(
        appContext: android.content.Context,
        snapshot: RuntimeSnapshot,
        isRootSessionActive: () -> Boolean,
        connectCurrentBackend: suspend () -> Unit,
    ) {
        refreshProxyGroupsInner(appContext, snapshot, isRootSessionActive, connectCurrentBackend, force = false)
    }
    suspend fun refreshProxyGroup(
        appContext: android.content.Context,
        name: String,
        sort: ProxySort = ProxySort.Default,
        snapshot: RuntimeSnapshot,
        isRootSessionActive: () -> Boolean,
        connectCurrentBackend: suspend () -> Unit,
    ) {
        if (!snapshot.running) {
            // 即使未运行，若组不在缓存中，也应尝试刷新。
            // 这样可以防止从长时间后台恢复后，过时数据阻塞界面。
            if (_proxyGroups.value.isEmpty() || _proxyGroups.value.none { it.name == name }) {
                refreshProxyGroups(appContext, snapshot, isRootSessionActive, connectCurrentBackend)
            }
            return
        }
        if (!queryGate.tryAcquire()) {
            Timber.d("refreshProxyGroup: query already in flight, skipping group=%s", name)
            return
        }
        val generation = queryGeneration.incrementAndGet()
        val appliedSeqAtStart = appliedSelectionSeq.get()
        val updatedGroup =
            try {
                withAbandonableTimeout(
                    PROXY_GROUP_QUERY_TIMEOUT_MS,
                    "refreshProxyGroup",
                    onJobFinished = { _, _ -> queryGate.release() },
                ) {
                    withContext(Dispatchers.IO) {
                        try {
                            if (snapshot.owner == RuntimeOwner.RootTun && !isRootSessionActive()) {
                                error("RootTun runtime not ready")
                            }
                            if (snapshot.owner == RuntimeOwner.RootTun) {
                                toProxyGroupInfo(
                                    RootTunController.queryProxyGroup(appContext, name, sort)
                                )
                            } else {
                                connectCurrentBackend()
                                toProxyGroupInfo(ServiceClient.clash().queryProxyGroup(name, sort))
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (error: Exception) {
                            Timber.e(error, "Failed to refresh proxy group: %s", name)
                            null
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } ?: return
        if (generation != queryGeneration.get() || isSnapshotStale(snapshot)) {
            Timber.d("refreshProxyGroup: discarding stale query result group=%s", name)
            return
        }
        refreshProxyGroupsMutex.withLock {
            if (generation != queryGeneration.get() || isSnapshotStale(snapshot)) {
                return@withLock
            }
            val merged = mergeAppliedSelections(listOf(updatedGroup), appliedSeqAtStart).first()
            val updatedGroups = attachChainPaths(updateCachedProxyGroup(merged))
            publishProxyGroups(updatedGroups, cacheForPreview = true, snapshot = snapshot)
        }
    }
    /**
     * [refreshProxyGroup] 的非阻塞变体，用于 UI 触发的单组刷新。
     * B-07: 同 refreshProxyGroupsNonBlocking，等待超时不取消刷新本身。
     */
    suspend fun refreshProxyGroupNonBlocking(
        appContext: android.content.Context,
        name: String,
        sort: ProxySort = ProxySort.Default,
        snapshot: RuntimeSnapshot,
        isRootSessionActive: () -> Boolean,
        connectCurrentBackend: suspend () -> Unit,
    ) {
        val deferred = scope.async {
            refreshProxyGroup(appContext, name, sort, snapshot, isRootSessionActive, connectCurrentBackend)
        }
        val completed = withTimeoutOrNull(300L) { deferred.await() }
        if (completed == null) {
            Timber.d("refreshProxyGroupNonBlocking: still running after 300ms, refresh continues in background")
        }
    }
    /**
     * 发布分组。调用方必须持有 refreshProxyGroupsMutex（B-05 读-改-写互斥）。
     * [snapshot] 用于延迟缓存作用域与预览缓存归属校验，缺省取当前快照。
     */
    fun publishProxyGroups(
        groups: List<ProxyGroupInfo>,
        cacheForPreview: Boolean,
        snapshot: RuntimeSnapshot? = null,
    ) {
        val effectiveSnapshot = snapshot ?: snapshotProvider()
        val delayScope = delayCacheScope(effectiveSnapshot)
        // Quick structural check: skip expensive enrich if raw groups haven't changed.
        // B-03: 作用域变化（切 profile/后端）时即使内容相同也重新 enrich，不复用旧作用域延迟。
        val rawHash = hashProxyGroups(groups)
        val normalizedGroups = if (rawHash == lastRawGroupsHash &&
            delayScope == lastDelayCacheScope && _proxyGroups.value.isNotEmpty()
        ) {
            _proxyGroups.value
        } else {
            enrichProxyGroupDelays(groups, delayScope)
        }
        lastRawGroupsHash = rawHash
        lastDelayCacheScope = delayScope
        val hash = hashProxyGroups(normalizedGroups)
        if (hash != lastProxyGroupsHash) {
            _proxyGroups.value = normalizedGroups
            lastProxyGroupsHash = hash
        }
        if (cacheForPreview && normalizedGroups.isNotEmpty()) {
            previewProfile?.let { profile ->
                // B-10: 只把与当前会话 profile 一致的分组存入预览缓存。
                val sessionProfileUuid = effectiveSnapshot.profileUuid
                if (sessionProfileUuid == null || sessionProfileUuid == profile.uuid.toString()) {
                    previewCacheStore(
                        profile = profile,
                        excludeNotSelectable = false,
                        groups = normalizedGroups,
                    )
                }
            }
        }
        onProxyGroupsPublished(normalizedGroups)
    }

    /** B-03: 延迟缓存作用域 = 后端 + profile + 配置指纹，任一变化即隔离。 */
    private fun delayCacheScope(snapshot: RuntimeSnapshot): String {
        val profileId = snapshot.profileUuid ?: previewProfile?.uuid?.toString() ?: "unknown"
        return "${snapshot.owner}|$profileId|${snapshot.effectiveFingerprint.orEmpty()}"
    }
    fun updateResolvedPrimaryNode(snapshot: RuntimeSnapshot, groups: List<ProxyGroupInfo>) {
        if (snapshot.phase != RuntimePhase.Running || groups.isEmpty()) {
            _resolvedPrimaryNode.value = null
            return
        }
        val mainGroup = groups.find { it.name.equals("Proxy", ignoreCase = true) } ?: groups.firstOrNull()
        val targetNode = mainGroup?.now?.trim().orEmpty()
        _resolvedPrimaryNode.value = targetNode.takeIf(String::isNotEmpty)?.let { resolveProxyNode(it, groups) }
    }
    fun clearGroups() {
        // B-07: 递增代次使在途查询的迟到结果被丢弃，不复活已清空的分组。
        queryGeneration.incrementAndGet()
        _proxyGroups.value = emptyList()
        lastProxyGroupsHash = 0
        lastRawGroupsHash = 0
        lastProxyGroupVersion = Long.MIN_VALUE
        lastDelayCacheScope = null
        _resolvedPrimaryNode.value = null
    }
    fun scheduleRuntimeGroupRefresh(
        scope: CoroutineScope,
        groupName: String,
        delayMillis: Long = 0L,
        refreshAction: suspend (String) -> Unit,
    ) {
        if (groupName.isBlank()) return
        // B-09: LAZY 启动确保登记先于执行；结束时按 job 身份移除，
        // 旧 job 的 finally 不会删掉新 job 的登记，被取消的 job 也会清理登记。
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (delayMillis > 0L) delay(delayMillis)
                refreshAction(groupName)
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                Timber.d(error, "Deferred proxy group refresh skipped: %s", groupName)
            } finally {
                pendingGroupRefreshJobs.remove(groupName, currentCoroutineContext()[Job])
            }
        }
        pendingGroupRefreshJobs.put(groupName, job)?.cancel()
        job.start()
    }
    fun scheduleRuntimeProxyGroupsRefresh(
        scope: CoroutineScope,
        delayMillis: Long = 0L,
        refreshAction: suspend () -> Unit,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (delayMillis > 0L) delay(delayMillis)
                refreshAction()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                Timber.d(error, "Deferred proxy groups refresh skipped")
            } finally {
                pendingGroupsRefreshJob.compareAndSet(currentCoroutineContext()[Job], null)
            }
        }
        pendingGroupsRefreshJob.getAndSet(job)?.cancel()
        job.start()
    }

    /**
     * B-56/B-09: 选择/测速完成后的组刷新统一走可合并调度——
     * 同组连续触发只保留最后一次（每次重置静默期），不再逐个 launch 形成刷新风暴，
     * 取消也不被 runCatching 吞掉。
     */
    private fun scheduleCoalescedGroupRefresh(groupName: String, delayMillis: Long) {
        scheduleRuntimeGroupRefresh(scope, groupName, delayMillis) { group ->
            refreshGroupDirect(group, ProxySort.Default)
            onScheduleFullRefresh(PROXY_SELECT_FULL_REFRESH_DELAY_MS)
        }
    }
    private suspend fun queryPreviewProxyGroups(
        appContext: android.content.Context,
        connectCurrentBackend: suspend () -> Unit,
    ): List<ProxyGroupInfo> {
        connectCurrentBackend()
        val groups = ServiceClient.clash()
            .queryProfileProxyGroups(excludeNotSelectable = false)
            .let(::toProxyGroupInfos)
        return groups
    }
    private fun enrichProxyGroupDelays(groups: List<ProxyGroupInfo>, scope: String): List<ProxyGroupInfo> {
        if (groups.isEmpty()) {
            return groups
        }
        val now = System.currentTimeMillis()
        // B-03: 有效延迟才入缓存；失败/未测（0、负数、65535 等超限哨兵）清掉旧值，
        // 死节点不再靠 TTL 内的旧延迟续命。
        val validNames = HashSet<String>()
        for (group in groups) {
            for (proxy in group.proxies) {
                if (proxy.delay in 1..MAX_VALID_DELAY_MS) {
                    validNames += proxy.name
                    proxyDelayCache[DelayCacheKey(scope, group.name, proxy.name)] =
                        DelayCacheEntry(delay = proxy.delay, updatedAt = now)
                }
            }
        }
        for (group in groups) {
            for (proxy in group.proxies) {
                // 同名节点在其他组有有效延迟时不清除（组间报告可能不一致）。
                if (proxy.delay !in 1..MAX_VALID_DELAY_MS && proxy.name !in validNames) {
                    proxyDelayCache.remove(DelayCacheKey(scope, group.name, proxy.name))
                }
            }
        }
        // 清理过期条目（所有作用域），避免切配置后旧条目长期驻留。
        proxyDelayCache.entries.removeAll { (_, entry) -> now - entry.updatedAt > PROXY_DELAY_CACHE_TTL_MS }
        // 本作用域内按节点名取最新有效延迟（链式组推导用）。
        val validDelayMap = HashMap<String, DelayCacheEntry>()
        for ((key, entry) in proxyDelayCache) {
            if (key.scope != scope) continue
            val existing = validDelayMap[key.proxyName]
            if (existing == null || entry.updatedAt > existing.updatedAt) {
                validDelayMap[key.proxyName] = entry
            }
        }
        val delayByName = validDelayMap.mapValues { (_, entry) -> entry.delay }
        val groupNowMap = groups.associate { group -> group.name to group.now.trim() }
        return groups.map { group ->
            val enrichedProxies = group.proxies.map { proxy ->
                // 哨兵/超限延迟归一为 0（未测速），不展示、不参与组延迟推导。
                val baseDelay = if (proxy.delay in 1..MAX_VALID_DELAY_MS) proxy.delay else 0
                val effectiveDelay = resolveEffectiveDelay(
                    name = proxy.name,
                    delayMap = delayByName,
                    groupNowMap = groupNowMap,
                    visited = mutableSetOf(),
                )
                val finalDelay = effectiveDelay ?: baseDelay
                if (finalDelay != proxy.delay) proxy.copy(delay = finalDelay) else proxy
            }
            group.copy(proxies = enrichedProxies)
        }
    }
    private fun resolveEffectiveDelay(
        name: String,
        delayMap: Map<String, Int>,
        groupNowMap: Map<String, String>,
        visited: MutableSet<String>,
    ): Int? {
        if (!visited.add(name)) return null
        val selectedChild = groupNowMap[name].orEmpty()
        if (selectedChild.isNotEmpty()) {
            val childDelay = resolveEffectiveDelay(
                name = selectedChild,
                delayMap = delayMap,
                groupNowMap = groupNowMap,
                visited = visited,
            )
            if (childDelay != null && childDelay in 1..MAX_VALID_DELAY_MS) {
                return childDelay
            }
        }
        return delayMap[name]?.takeIf { it in 1..MAX_VALID_DELAY_MS }
    }
    private fun toProxyGroupInfo(group: ProxyGroup): ProxyGroupInfo {
        return ProxyGroupInfo(
            name = group.name,
            type = group.type,
            proxies = group.proxies,
            now = group.now.trim(),
            icon = group.icon,
            hidden = group.hidden,
            fixed = group.fixed.trim(),
            chainPath = emptyList(),
        )
    }
    private fun toProxyGroupInfos(groups: List<ProxyGroup>): List<ProxyGroupInfo> {
        return attachChainPaths(groups.map(::toProxyGroupInfo))
    }
    private fun attachChainPaths(groups: List<ProxyGroupInfo>): List<ProxyGroupInfo> {
        if (groups.isEmpty()) return groups
        return groups.map { group ->
            if (!Proxy.Type.isGroupType(group.type) || group.now.isBlank()) {
                group.copy(chainPath = emptyList())
            } else {
                group.copy(
                    chainPath = ProxyChainResolver.buildChainPath(group.name, groups),
                )
            }
        }
    }
    private fun updateCachedProxyGroup(updated: ProxyGroupInfo): List<ProxyGroupInfo> {
        val currentGroups = _proxyGroups.value
        if (currentGroups.isEmpty()) return listOf(updated)
        if (currentGroups.none { it.name == updated.name }) {
            return currentGroups + updated
        }
        return currentGroups.map { group -> if (group.name == updated.name) updated else group }
    }
    private fun hashProxyGroups(groups: List<ProxyGroupInfo>): Int {
        var hash = groups.size
        for (group in groups) {
            hash = hash * 31 + group.name.hashCode()
            hash = hash * 31 + group.type.hashCode()
            hash = hash * 31 + group.now.hashCode()
            hash = hash * 31 + group.hidden.hashCode()
            // B-04: fixed/icon/chainPath 等展示字段进 hash，变化不再被吞。
            hash = hash * 31 + group.fixed.hashCode()
            hash = hash * 31 + (group.icon?.hashCode() ?: 0)
            hash = hash * 31 + group.chainPath.size
            for (pathNode in group.chainPath) {
                hash = hash * 31 + pathNode.hashCode()
            }
            hash = hash * 31 + group.proxies.size
            for (proxy in group.proxies) {
                hash = hash * 31 + proxy.name.hashCode()
                hash = hash * 31 + proxy.type.hashCode()
                hash = hash * 31 + proxy.title.hashCode()
                hash = hash * 31 + proxy.subtitle.hashCode()
                hash = hash * 31 + proxy.isGroup.hashCode()
                hash = hash * 31 + proxy.delay
            }
        }
        return hash
    }
    private fun resolveProxyNode(
        nodeName: String,
        groups: List<ProxyGroupInfo>,
        visited: MutableSet<String> = linkedSetOf(),
    ): Proxy? {
        if (!visited.add(nodeName)) {
            return null
        }
        val group = groups.firstOrNull { it.name == nodeName }
        if (group != null) {
            val groupNow = group.now.trim()
            return groupNow
                .takeIf { it.isNotEmpty() }
                ?.let { resolveProxyNode(it, groups, visited) }
        }
        groups.forEach { proxyGroup ->
            val proxy = proxyGroup.proxies.firstOrNull { it.name == nodeName } ?: return@forEach
            if (Proxy.Type.isGroupType(proxy.type)) {
                val nextGroup = groups.firstOrNull { it.name == proxy.name } ?: return null
                val nextNode = nextGroup.now.trim()
                return nextNode
                    .takeIf { it.isNotEmpty() }
                    ?.let { resolveProxyNode(it, groups, visited) }
            }
            return proxy
        }
        return null
    }

    // ── Inlined ProxyGroupPreviewCache ──────────────────────────────────

    private fun previewCacheStore(
        profile: Profile,
        excludeNotSelectable: Boolean,
        groups: List<ProxyGroupInfo>,
    ) {
        previewCacheEntry = PreviewCacheEntry(
            key = previewCacheKey(profile, excludeNotSelectable),
            groups = groups,
        )
    }

    private fun previewCacheFallback(
        phase: RuntimePhase,
        profile: Profile?,
        excludeNotSelectable: Boolean,
    ): List<ProxyGroupInfo>? {
        if (phase == RuntimePhase.Running) return null
        val cached = previewCacheEntry ?: return null
        // B-10: profile 为 null 时不无条件返回旧缓存——无法校验归属即视为失效。
        if (profile == null) return null
        return cached
            .takeIf { it.key == previewCacheKey(profile, excludeNotSelectable) }
            ?.groups
    }

    private fun previewCacheKey(
        profile: Profile,
        excludeNotSelectable: Boolean,
    ): PreviewCacheKey {
        return PreviewCacheKey(
            profileId = profile.uuid,
            profileUpdatedAt = profile.updatedAt,
            excludeNotSelectable = excludeNotSelectable,
            overrideSignature = previewOverrideSignature(profile),
        )
    }

    /**
     * B-10: 覆写签名不再恒空——由 profile 来源/名称与当前配置指纹构成，
     * 覆写或来源变化即使 updatedAt 不变也会使缓存键变化。
     * 指纹在存入（运行中）与回退（已停止）时若不一致，缓存自然失效并重新查询，宁缺毋滥。
     */
    private fun previewOverrideSignature(profile: Profile): String {
        val fingerprint = snapshotProvider().effectiveFingerprint.orEmpty()
        val material = "${profile.source}|${profile.name}|${profile.type}|$fingerprint"
        return material.hashCode().toString(16)
    }

    // ── Inlined ProxyGroupInteraction ───────────────────────────────────

    /** B-11: router 未注入时明确失败，不再 router!! 强解包 NPE。 */
    private fun requireRouter(): RuntimeBackendRouter =
        router ?: error("ProxyGroupManager router not configured")

    suspend fun queryProxyGroupNames(excludeNotSelectable: Boolean = false): List<String> {
        return requireRouter().dispatch(
            onRoot = { RootTunController.queryProxyGroupNames(it, excludeNotSelectable) },
            onLocal = { ServiceClient.clash().queryProxyGroupNames(excludeNotSelectable) },
        )
    }

    suspend fun queryProfileProxyGroups(excludeNotSelectable: Boolean = false): List<ProxyGroup> {
        // B-11: 按后端分发。profile 预览分组只有本地/远程网关能提供；
        // RootTun 后端无此接口，明确失败而不是拿本地分组冒充 root 内核分组。
        return requireRouter().dispatch(
            onRoot = {
                error("queryProfileProxyGroups is not supported on RootTun backend; use queryAllProxyGroups")
            },
            onRemote = { ServiceClient.clash().queryProfileProxyGroups(excludeNotSelectable) },
            onLocal = { ServiceClient.clash().queryProfileProxyGroups(excludeNotSelectable) },
        )
    }

    suspend fun queryProxyGroup(name: String, sort: ProxySort = ProxySort.Default): ProxyGroup {
        return requireRouter().dispatch(
            onRoot = { RootTunController.queryProxyGroup(it, name, sort) },
            onLocal = { ServiceClient.clash().queryProxyGroup(name, sort) },
        )
    }

    suspend fun selectProxy(group: String, proxyName: String): Boolean {
        Timber.d("Select proxy: group=$group proxy=$proxyName")
        return performSelection(group, proxyName, force = false)
    }

    suspend fun forceSelectProxy(group: String, proxyName: String): Boolean {
        Timber.d("Force select proxy: group=$group proxy=$proxyName")
        return performSelection(group, proxyName, force = true)
    }

    /**
     * B-01/B-05: 选择串行化 + 序号守卫。
     * - 入口即登记每组最新序号，selectMutex 保证 dispatch 顺序与点击顺序一致；
     * - 已被更新选择取代的旧选择不再重试、不做乐观更新；
     * - 被超时遗弃的旧选择若在新选择生效后迟到成功，由 onSelectAttemptFinished 纠正回最新选择，
     *   其落记忆也随之被最新选择覆盖，最终状态以用户最后一次选择为准。
     * 被取代的旧选择返回 true（意图已被更新选择接管），避免 UI 误报失败。
     */
    private suspend fun performSelection(group: String, proxyName: String, force: Boolean): Boolean {
        requireRouter()
        val request = SelectionRequest(
            seq = selectSeq.incrementAndGet(),
            group = group,
            proxyName = proxyName,
            force = force,
        )
        latestSelectionByGroup.merge(group, request) { old, new ->
            if (new.seq > old.seq) new else old
        }
        return selectMutex.withLock {
            if (isSuperseded(request)) {
                Timber.d("Selection superseded before dispatch: group=%s proxy=%s", group, proxyName)
                return@withLock true
            }
            val ok = dispatchSelectWithRecovery(request)
            if (ok) {
                appliedSelectionByGroup[group] = request
                appliedSelectionSeq.updateAndGet { current -> maxOf(current, request.seq) }
                if (!isSuperseded(request)) {
                    applyLocalSelection(request)
                }
            }
            // 无论成功失败都调度刷新——配置文件切换后节点名可能已变，失败时也需要刷新以同步 UI 到实际后端状态。
            scheduleCoalescedGroupRefresh(group, if (ok) 200L else 0L)
            ok
        }
    }

    private fun isSuperseded(request: SelectionRequest): Boolean {
        val latest = latestSelectionByGroup[request.group] ?: return false
        return latest.seq > request.seq
    }

    private suspend fun dispatchSelection(request: SelectionRequest): Boolean {
        return requireRouter().dispatch(
            requireRunning = true,
            defaultIfNotRunning = { false },
            onRoot = { ctx ->
                if (request.force) {
                    RootTunController.patchForceSelector(ctx, request.group, request.proxyName)
                } else {
                    RootTunController.patchSelector(ctx, request.group, request.proxyName)
                }
            },
            onLocal = {
                if (request.force) {
                    ServiceClient.clash().patchForceSelector(request.group, request.proxyName)
                } else {
                    ServiceClient.clash().patchSelector(request.group, request.proxyName)
                }
            },
        )
    }

    /**
     * B-01: 遗弃的选择尝试迟到成功且更新的选择已生效时，重新下发最新选择纠正覆盖。
     * 每个尝试只纠正一次；纠正本身走同一序号通道，若再被更新选择覆盖会再次触发纠正。
     */
    private fun onSelectAttemptFinished(
        request: SelectionRequest,
        attemptId: Long,
        result: Boolean?,
    ) {
        // 遗弃 job 已被 cancel，原生调用迟到返回时 Deferred 呈取消态，
        // 故以 withAbandonableTimeout 捕获的真实结果为准。
        if (result != true) return
        val appliedSeq = appliedSelectionByGroup[request.group]?.seq ?: return
        if (appliedSeq <= request.seq) return
        if (correctedAbandonedAttempts.size > 256) correctedAbandonedAttempts.clear()
        if (!correctedAbandonedAttempts.add(attemptId)) return
        Timber.w(
            "Abandoned selection completed late and may override newer selection: group=%s proxy=%s, re-applying latest",
            request.group,
            request.proxyName,
        )
        scope.launch {
            selectMutex.withLock {
                val latest = latestSelectionByGroup[request.group] ?: return@withLock
                if (latest.seq <= request.seq) return@withLock
                if (appliedSelectionByGroup[request.group]?.seq != latest.seq) return@withLock
                val ok = runCatching { dispatchSelectWithRecovery(latest) }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        Timber.e(error, "Failed to re-apply latest selection: group=%s", request.group)
                    }
                    .getOrDefault(false)
                if (ok && !isSuperseded(latest)) {
                    applyLocalSelection(latest)
                }
                scheduleCoalescedGroupRefresh(request.group, 200L)
            }
        }
    }

    /**
     * 带超时与控制链恢复的选择调用。
     * 返回值是内核的真实结果：`true` 切换成功；`false` 表示内核拒绝（如节点不存在），不重试。
     * 本次尝试超时或抛错时，先恢复控制链再试；全部尝试仍被阻塞则抛 [ProxySelectTimeoutException]，供 UI 区分「切换超时」与「切换失败」。
     * B-01: 已被更新选择取代时不再重试（返回 true，意图由新选择接管）。
     *
     * 关于「100% 可达」：已经进入原生层的 CGO 调用无法从 Kotlin 取消。超时只是遗弃该调用（见 [withAbandonableTimeout]），新发起的调用会在另一个 IO 线程独立完成，因此「超时 → 恢复 → 重试」在实践中可做到几乎必达。真正把原生层打死只剩进程级死锁，那需要重启内核进程，不宜由单次切节点触发。
     */
    private suspend fun dispatchSelectWithRecovery(request: SelectionRequest): Boolean {
        val label = if (request.force) "forceSelectProxy" else "selectProxy"
        repeat(SELECT_MAX_ATTEMPTS) { attempt ->
            if (isSuperseded(request)) {
                Timber.d("%s superseded, skipping retry: group=%s", label, request.group)
                return true
            }
            val attemptId = selectAttemptSeq.incrementAndGet()
            val result = withAbandonableTimeout(
                SELECT_TIMEOUT_MS,
                label,
                onJobFinished = { _, result ->
                    onSelectAttemptFinished(request, attemptId, result)
                },
            ) {
                dispatchSelection(request)
            }
            when (result) {
                true -> return true
                false -> return false
                null -> {
                    Timber.w("%s attempt %d blocked or failed, recovering JNI control chain", label, attempt + 1)
                    recoverControlChain()
                }
            }
        }
        Timber.e("%s blocked on all %d attempts", label, SELECT_MAX_ATTEMPTS)
        throw ProxySelectTimeoutException()
    }

    /**
     * 对阻塞型 JNI/CGO 调用真正有效的超时。
     * `withTimeoutOrNull { block() }` 对阻塞 JNI 是无效的：超时只能取消协程，取消不了已经进入原生层的阻塞调用，block() 挂住不返回则超时永不触发，调用方既收不到结果也收不到异常（表现为「点了没反应、没有 toast」，以及 queryLock 永不释放）。
     * 这里把 block 丢进独立 [async]，用 `await()` 接超时：`await()` 可被取消，超时立即返回 `null` 并遗弃该 job（底层阻塞调用会继续跑完，但结果被丢弃；占用一个 IO 线程直到返回）。
     * [onJobFinished] 在 job 真正结束时回调（含遗弃后迟到结束、启动前被取消），
     * 供查询门释放（B-07）与选择迟到纠正（B-01）使用。
     * @return 内核返回值；超时或抛错返回 `null`。
     */
    private suspend fun <T> withAbandonableTimeout(
        timeoutMs: Long,
        label: String,
        onJobFinished: (Deferred<T>, T?) -> Unit = { _, _ -> },
        block: suspend () -> T,
    ): T? {
        // 捕获 block 的真实返回值：遗弃 job 被 cancel 后 Deferred 结果丢失，
        // 但原生调用迟到返回的值仍需供迟到纠正判断（B-01）。
        val capturedResult = java.util.concurrent.atomic.AtomicReference<Any?>(UNSET_RESULT)
        val job = scope.async(Dispatchers.IO) {
            val result = block()
            capturedResult.set(result)
            result
        }
        job.invokeOnCompletion {
            val captured = capturedResult.get()
            @Suppress("UNCHECKED_CAST")
            onJobFinished(job, if (captured === UNSET_RESULT) null else captured as T?)
        }
        return try {
            withTimeoutOrNull(timeoutMs) { job.await() }
        } catch (e: CancellationException) {
            job.cancel()
            throw e
        } catch (e: Throwable) {
            Timber.e(e, "%s abandonable call threw", label)
            null
        }.also { result ->
            if (result == null && !job.isCompleted) {
                Timber.w("%s abandonable call timed out after %dms, abandoning job (native call may still be running)", label, timeoutMs)
                job.cancel()
            }
        }
    }

    /**
     * 重置 UI↔core 控制链的软件层状态，让下一次 patchSelector 走全新 gateway。
     * 原生库与 Go 运行时保持不动（webdashboard 证明 core 健康）；只丢弃 Kotlin 侧可能持有陈旧句柄的 gateway 包装。
     * release 非阻塞 + closeConnByGroup 异步 + OnLeave 限流保证了新调用不会再被事件风暴拖住。
     */
    private suspend fun recoverControlChain() {
        val ctx = appContext ?: return
        try {
            ServiceClient.disconnect()
            ServiceClient.connect(ctx)
        } catch (e: CancellationException) {
            throw e
        } catch (error: Throwable) {
            Timber.e(error, "Control chain recovery failed")
        }
    }

    suspend fun healthCheck(group: String) {
        requireRouter()
        Timber.d("Health check request: group=%s", group)
        // B-08: 单组测速设上限，本地 healthCheck 不回调时不再无限挂起。
        val result = withAbandonableTimeout(HEALTH_CHECK_TIMEOUT_MS, "healthCheck") {
            requireRouter().dispatch(
                onRoot = { RootTunController.healthCheck(it, group) },
                onLocal = { ServiceClient.clash().healthCheck(group) },
            )
        }
        if (result == null) {
            Timber.w("Health check timed out or failed: group=%s", group)
        } else {
            Timber.d("Health check dispatched: group=%s", group)
        }
        // 刷新由调用方（ProxyHealthCheckUseCase）统一调度，此处不再重复安排。
    }

    suspend fun healthCheckAll() {
        Timber.d("Health check all request")
        // B-08: root/remote 逐组测速改为限流并发 + 总预算 + 单组失败隔离；
        // 本地 healthCheckAll 同样设上限遗弃，不无限挂。
        requireRouter().dispatch(
            onRoot = { ctx ->
                val groupNames = withAbandonableTimeout(2_000L, "healthCheckAll:queryGroups") {
                    RootTunController.queryAllProxyGroups(ctx, excludeNotSelectable = false)
                        .map { it.name }
                }
                if (groupNames == null) {
                    Timber.w("healthCheckAll: failed to query root groups")
                } else {
                    // 组名查询已占预算，逐组测速预算相应收紧，总时长仍在调用方 5s 内。
                    healthCheckAllGroups(groupNames, budgetMs = 3_500L) { groupName ->
                        RootTunController.healthCheck(ctx, groupName)
                    }
                }
            },
            onRemote = {
                val groupNames = proxyGroups.value.map { it.name }
                healthCheckAllGroups(groupNames) { groupName ->
                    ServiceClient.clash().healthCheck(groupName)
                }
            },
            onLocal = {
                val result = withAbandonableTimeout(HEALTH_CHECK_ALL_TIMEOUT_MS, "healthCheckAll") {
                    Clash.healthCheckAll()
                }
                if (result == null) {
                    Timber.w("healthCheckAll timed out or failed (local)")
                }
            },
        )
        // 刷新由调用方（ProxyHealthCheckUseCase）统一调度，此处不再重复安排。
    }

    /**
     * B-08: 限流并发逐组测速。许可在实际调用 job 内持有，遗弃的阻塞调用
     * 未返回前不释放许可；总预算到期返回已完成部分，不抛错中断调用方刷新。
     */
    private suspend fun healthCheckAllGroups(
        groupNames: List<String>,
        budgetMs: Long = HEALTH_CHECK_ALL_TIMEOUT_MS,
        action: suspend (String) -> Unit,
    ) {
        if (groupNames.isEmpty()) return
        val semaphore = Semaphore(HEALTH_CHECK_ALL_CONCURRENCY)
        val completed = withTimeoutOrNull(budgetMs) {
            supervisorScope {
                groupNames.map { groupName ->
                    async {
                        try {
                            withAbandonableTimeout(HEALTH_CHECK_TIMEOUT_MS, "healthCheckAll:$groupName") {
                                semaphore.withPermit { action(groupName) }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (error: Throwable) {
                            Timber.w(error, "healthCheckAll group failed: %s", groupName)
                        }
                    }
                }.awaitAll()
            }
        }
        if (completed == null) {
            Timber.w(
                "healthCheckAll exceeded %dms budget, returning partial results groups=%d",
                budgetMs,
                groupNames.size,
            )
        }
    }

    suspend fun healthCheckProxy(group: String, proxyName: String): Int {
        requireRouter()
        Timber.d("Health check proxy request: group=%s proxy=%s", group, proxyName)
        // B-56: 自身计入活跃计数，与调用方的 markDelayTestActive 叠加不互相提前解除。
        markDelayTestActive(true)
        try {
            val rawDelay = withAbandonableTimeout(HEALTH_CHECK_PROXY_TIMEOUT_MS, "healthCheckProxy") {
                requireRouter().dispatch(
                    // B-02: root 侧返回 JSON {"delay":N}，用 parseDelayMillis 解析而非 toIntOrNull。
                    onRoot = { parseDelayMillis(RootTunController.healthCheckProxy(it, group, proxyName)) },
                    onLocal = { ServiceClient.clash().healthCheckProxy(group, proxyName) },
                )
            }
            // 超时（null）与测速失败（无效值）区分：超时不清缓存，失败清旧值（B-03）。
            val delay = if (rawDelay != null && rawDelay in 1..MAX_VALID_DELAY_MS) rawDelay else 0
            if (rawDelay != null) {
                val key = DelayCacheKey(delayCacheScope(snapshotProvider()), group, proxyName)
                if (delay != 0) {
                    proxyDelayCache[key] = DelayCacheEntry(delay, System.currentTimeMillis())
                } else {
                    proxyDelayCache.remove(key)
                }
            }
            Timber.d("Health check proxy done: group=%s proxy=%s delay=%s", group, proxyName, delay)
            // B-56: 刷新合并调度，32 并发完成只触发最后一次组刷新 + 全量刷新。
            scheduleCoalescedGroupRefresh(group, DELAY_TEST_REFRESH_COALESCE_MS)
            return delay
        } finally {
            markDelayTestActive(false)
        }
    }

    private suspend fun refreshGroupDirect(name: String, sort: ProxySort) {
        val ctx = appContext ?: return
        refreshProxyGroup(
            appContext = ctx,
            name = name,
            sort = sort,
            snapshot = snapshotProvider(),
            isRootSessionActive = isRootSessionActive,
            connectCurrentBackend = connectCurrentBackend,
        )
    }

    /**
     * B-05: 乐观局部更新持 refreshProxyGroupsMutex 读-改-写；
     * 普通选择只改 now、不写 fixed（不伪装成 force pin），force 选择才写 fixed。
     */
    private suspend fun applyLocalSelection(request: SelectionRequest) {
        val desired = request.proxyName.trim()
        refreshProxyGroupsMutex.withLock {
            val currentGroups = _proxyGroups.value
            if (currentGroups.isEmpty()) return@withLock
            val updatedGroups = currentGroups.map { info ->
                if (info.name != request.group) return@map info
                val nextNow = if (desired.isNotEmpty()) desired else info.now.trim()
                if (request.force) {
                    info.copy(now = nextNow, fixed = desired)
                } else {
                    info.copy(now = nextNow)
                }
            }
            publishProxyGroups(attachChainPaths(updatedGroups), cacheForPreview = true)
        }
    }
}
