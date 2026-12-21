package com.suanran.dreambox.runtime.service.records

import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.runtime.service.records.Selection
import com.suanran.dreambox.runtime.service.util.Log
import java.util.UUID
import kotlinx.coroutines.delay

object SelectionDao {
    private const val PIN_KEY_PREFIX = "pin_"

    private val selectionLock = Any()

    /**
     * Serializes selection read-modify-write across the app and root processes so a
     * concurrent write cannot silently drop a manual selection.
     */
    private fun withSelectionLock(block: () -> Unit) {
        synchronized(selectionLock) {
            val channel =
                runCatching {
                    java.io.RandomAccessFile(
                        java.io.File(com.tencent.mmkv.MMKV.getRootDir(), "selections.lock"),
                        "rw",
                    ).channel
                }.getOrNull()
            val lock = channel?.let { runCatching { it.lock() }.getOrNull() }
            try {
                block()
            } finally {
                runCatching { lock?.release() }
                runCatching { channel?.close() }
            }
        }
    }

    fun persistForcePinnedSelection(
        profileUUID: UUID?,
        proxyGroup: String,
        requestedNode: String,
        patched: Boolean,
        supportsPinnedSelection: Boolean,
    ) {
        val uuid = profileUUID ?: return
        // 1.206：强制选择没点上也不删 pin——失败不等于用户改主意了。
        if (!patched) {
            return
        }
        if (!supportsPinnedSelection) {
            return
        }
        if (requestedNode.isBlank()) {
            removePinned(uuid, proxyGroup)
        } else {
            setPinned(uuid, proxyGroup, requestedNode)
        }
    }

    fun migrateLegacyIfNeeded() {
        // The migration rewrites selections and prunes legacy scope keys, so
        // it must not race a concurrent write from the other process.
        withSelectionLock {
            ProfileStore.migrateLegacySelectionMemoryIfNeeded()
        }
    }

    fun queryAll(): List<Selection> {
        migrateLegacyIfNeeded()
        return ProfileStore.loadSelections()
    }

    fun querySelections(profileUUID: UUID): List<Selection> {
        return queryAll().filter { it.uuid == profileUUID }
    }

    fun queryRestorableSelections(profileUUID: UUID): List<Selection> {
        return querySelections(profileUUID)
    }

    fun upsertManualSelection(profileUUID: UUID, groupName: String, selectedProxy: String) {
        upsertManualSelection(
            Selection(
                uuid = profileUUID,
                proxy = groupName,
                selected = selectedProxy,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    fun upsertManualSelection(selection: Selection) {
        migrateLegacyIfNeeded()
        // Group/node names are stored byte-exact: a real node name may carry
        // leading/trailing spaces, and a trimmed copy can never be patched
        // back onto the core. Only blank records are rejected.
        val normalized =
            selection.copy(
                updatedAt =
                    if (selection.updatedAt > 0L) selection.updatedAt
                    else System.currentTimeMillis(),
            )
        if (normalized.proxy.isBlank() || normalized.selected.isBlank()) {
            return
        }
        withSelectionLock {
            val list = ProfileStore.loadSelections().toMutableList()
            // Match a legacy trimmed copy of the same group as well, so the
            // exact-name record replaces it instead of duplicating it.
            val index =
                list.indexOfFirst {
                    it.uuid == normalized.uuid && it.proxy.trim() == normalized.proxy.trim()
                }
            if (index >= 0) {
                list[index] = normalized
            } else {
                list.add(normalized)
            }
            ProfileStore.saveSelections(list)
        }
        recordSimSelectionIfEnabled(normalized)
    }

    /**
     * 双卡按卡记忆（1.220）：手动点选时同步写一份当前数据卡作用域的副本，
     * 切卡回来时按卡恢复，不覆盖全局手动记忆。双卡自动切未开时不写。
     */
    private fun recordSimSelectionIfEnabled(selection: Selection) {
        runCatching {
            val mmkv =
                com.tencent.mmkv.MMKV.mmkvWithID(
                    "network_settings",
                    com.tencent.mmkv.MMKV.MULTI_PROCESS_MODE,
                )
            if (!mmkv.decodeBool("simAutomationEnabled", false)) return@runCatching
            val subscriptionId =
                com.suanran.dreambox.runtime.service.sim.SimDataObserver
                    .currentDataSubscriptionId(com.suanran.dreambox.core.Global.application)
            if (subscriptionId < 0) return@runCatching
            withSelectionLock {
                ProfileStore.setSelectionScopeValue(
                    makeSimKey(subscriptionId, selection.uuid, selection.proxy),
                    selection.selected,
                )
            }
        }
    }

    /** 某张数据卡在某配置下记过的手动选择（组名 → 节点名），无记录返回空。 */
    fun querySimSelections(profileUUID: UUID, subscriptionId: Int): Map<String, String> {
        if (subscriptionId < 0) return emptyMap()
        val prefix = makeSimKeyPrefix(subscriptionId, profileUUID)
        return ProfileStore.querySelectionScopeValues(prefix)
            .mapNotNull { (key, value) ->
                val group = key.removePrefix(prefix)
                val node = value
                if (group.isBlank() || node.isBlank()) null else group to node
            }
            .toMap()
    }

    private fun makeSimKey(subscriptionId: Int, profileUUID: UUID, proxyGroup: String): String {
        return "${makeSimKeyPrefix(subscriptionId, profileUUID)}$proxyGroup"
    }

    private fun makeSimKeyPrefix(subscriptionId: Int, profileUUID: UUID): String {
        return "sim_${subscriptionId}_${profileUUID}_"
    }

    fun clear(profileUUID: UUID) {
        migrateLegacyIfNeeded()
        withSelectionLock {
            val list = ProfileStore.loadSelections().toMutableList()
            if (list.removeAll { it.uuid == profileUUID }) {
                ProfileStore.saveSelections(list)
            }
            removeAllPinsLocked(profileUUID)
            removeAllSimSelectionsLocked(profileUUID)
        }
    }

    fun remove(profileUUID: UUID, proxy: String) {
        migrateLegacyIfNeeded()
        withSelectionLock {
            val list = ProfileStore.loadSelections().toMutableList()
            // Also match a legacy trimmed copy of the group name.
            if (list.removeAll {
                    it.uuid == profileUUID && it.proxy.trim() == proxy.trim()
                }
            ) {
                ProfileStore.saveSelections(list)
            }
        }
    }

    fun setPinned(profileUUID: UUID, proxyGroup: String, pinnedNode: String) {
        if (proxyGroup.isBlank() || pinnedNode.isBlank()) return
        withSelectionLock {
            ProfileStore.setSelectionScopeValue(makePinKey(profileUUID, proxyGroup), pinnedNode)
        }
    }

    fun getPinned(profileUUID: UUID, proxyGroup: String): String? {
        if (proxyGroup.isBlank()) return null
        return (
            ProfileStore.getSelectionScopeValue(makePinKey(profileUUID, proxyGroup))
                // Legacy pins were stored under the trimmed group name.
                ?: ProfileStore.getSelectionScopeValue(makePinKey(profileUUID, proxyGroup.trim()))
            )?.takeIf { it.isNotBlank() }
    }

    fun removePinned(profileUUID: UUID, proxyGroup: String) {
        if (proxyGroup.isBlank()) return
        withSelectionLock {
            ProfileStore.removeSelectionScopeValue(makePinKey(profileUUID, proxyGroup))
            // Legacy pins were stored under the trimmed group name.
            val trimmedKey = makePinKey(profileUUID, proxyGroup.trim())
            if (trimmedKey != makePinKey(profileUUID, proxyGroup)) {
                ProfileStore.removeSelectionScopeValue(trimmedKey)
            }
        }
    }

    fun getAllPins(profileUUID: UUID): Map<String, String> {
        val prefix = makePinKeyPrefix(profileUUID)
        return ProfileStore.querySelectionScopeValues(prefix)
            .mapNotNull { (key, value) ->
                val group = key.removePrefix(prefix)
                val node = value
                if (group.isBlank() || node.isBlank()) null else group to node
            }
            .toMap()
    }

    /** Caller must hold the selection lock (nested file locks are unsafe). */
    private fun removeAllPinsLocked(profileUUID: UUID) {
        val prefix = makePinKeyPrefix(profileUUID)
        val keys = ProfileStore.querySelectionScopeValues(prefix).keys
        keys.forEach { scopedKey ->
            ProfileStore.removeSelectionScopeValue(scopedKey)
        }
    }

    /** Caller must hold the selection lock. Drops every per-SIM memory of this profile. */
    private fun removeAllSimSelectionsLocked(profileUUID: UUID) {
        // Keys are sim_<subscriptionId>_<uuid>_<group>; the subscription id
        // varies, so scan the sim_ namespace and match the uuid segment.
        val keys =
            ProfileStore.querySelectionScopeValues("sim_").keys.filter { scopedKey ->
                val rest = scopedKey.removePrefix("sim_")
                val afterSubscription = rest.substringAfter('_', missingDelimiterValue = "")
                afterSubscription.startsWith("${profileUUID}_")
            }
        keys.forEach { scopedKey ->
            ProfileStore.removeSelectionScopeValue(scopedKey)
        }
    }

    private fun makePinKey(profileUUID: UUID, proxyGroup: String): String {
        return "${PIN_KEY_PREFIX}${profileUUID}_$proxyGroup"
    }

    private fun makePinKeyPrefix(profileUUID: UUID): String {
        return "${PIN_KEY_PREFIX}${profileUUID}_"
    }
}

internal object SelectionRestoreExecutor {
    private const val queryRetryCount = 3
    private const val queryRetryDelayMs = 150L

    suspend fun restore(
        profileUuid: UUID,
        selections: List<Selection>,
        pins: Map<String, String>,
        runtimeGroups: List<ProxyGroup>,
        tag: String,
    ) {
        val selectorGroups = runtimeGroups.associateBy { it.name }
        // Legacy memories were stored trimmed while a real group/node name
        // may carry leading/trailing spaces. Match exact first, then by
        // trimmed name, and always patch with the runtime's exact name.
        val selectorGroupsByTrimmedName =
            runtimeGroups.associateBy { it.name.trim() }
        fun findGroup(name: String): ProxyGroup? =
            selectorGroups[name] ?: selectorGroupsByTrimmedName[name.trim()]
        fun findNode(group: ProxyGroup, node: String): String? =
            group.proxies.firstOrNull { it.name == node }?.name
                ?: group.proxies.firstOrNull { it.name.trim() == node.trim() }?.name
        // 1.206（用户原话：选哪个节点、切回来还要是那个节点，哪怕它炸了）：
        // 手动记忆是用户的选择，程序永远不删、不改、不覆盖。只有用户自己点选别的节点
        // 才会更新记忆。组暂时不在列表、节点暂时不在列表（改名、订阅更新、provider
        // 未拉完、节点下线），一律只保留记忆跳过本轮，绝不按“已失效”删除。
        // 唯一还删的情况：记录本身就是空的（无意义的脏数据）。
        // 节点不在当前列表、但组里已有直连节点时，本轮临时顶一个延迟最低的直连节点
        // 上去（不记下来），节点回来后下次恢复还会选回它；组里一个直连节点都没有时
        // （provider 未拉完）则什么都不做。
        val survivingGroups = mutableSetOf<String>()
        selections.forEach { selection ->
            val groupName = selection.proxy.trim()
            val group = findGroup(selection.proxy)
            if (group == null) {
                Log.w(
                    "$tag keep selector memory: profile=$profileUuid group=${selection.proxy} " +
                        "node=${selection.selected} (group missing)"
                )
                survivingGroups.add(groupName)
                return@forEach
            }
            if (Proxy.Type.canonicalGroupType(group.type) != Proxy.Type.Selector) {
                Log.w(
                    "$tag keep selector memory: profile=$profileUuid group=${selection.proxy} " +
                        "node=${selection.selected} (group not selector)"
                )
                survivingGroups.add(groupName)
                return@forEach
            }

            if (selection.selected.isBlank()) {
                removeSelection(profileUuid, selection, tag, "empty selection")
                return@forEach
            }
            val targetNode = findNode(group, selection.selected)
            if (targetNode == null) {
                if (!hasDirectNode(group)) {
                    Log.w(
                        "$tag keep selector memory: profile=$profileUuid group=${selection.proxy} " +
                            "node=${selection.selected} (provider not loaded yet)"
                    )
                    survivingGroups.add(groupName)
                    return@forEach
                }
                Log.w(
                    "$tag keep selector memory: profile=$profileUuid group=${selection.proxy} " +
                        "node=${selection.selected} (node missing, fallback without recording)"
                )
                survivingGroups.add(groupName)
                // Keep the memory only; never let the program replace the user's
                // manual selection with a fallback node.
                return@forEach
            }

            survivingGroups.add(groupName)
            if (!patchSelectorWithRetry(group.name, targetNode)) {
                Log.w(
                    "$tag restore selector patch failed: profile=$profileUuid group=${group.name} node=$targetNode"
                )
            }
        }

        pins.forEach { (groupName, pinnedNode) ->
            val group = findGroup(groupName)
            if (group == null) {
                Log.w(
                    "$tag keep pin: profile=$profileUuid group=$groupName " +
                        "node=$pinnedNode (group missing)"
                )
                return@forEach
            }
            if (!group.type.supportsPinnedSelection()) {
                Log.w(
                    "$tag keep pin: profile=$profileUuid group=$groupName " +
                        "node=$pinnedNode (group does not support pin)"
                )
                return@forEach
            }
            if (pinnedNode.isBlank()) {
                removePinned(profileUuid, groupName, pinnedNode, tag, "empty pin")
                return@forEach
            }
            val targetNode = findNode(group, pinnedNode)
            if (targetNode == null) {
                Log.w(
                    "$tag keep pin: profile=$profileUuid group=$groupName " +
                        "node=$pinnedNode (node missing)"
                )
                return@forEach
            }
            if (!patchForceSelectorWithRetry(group.name, targetNode)) {
                Log.w("$tag restore pin patch failed: profile=$profileUuid group=${group.name} node=$targetNode")
            }
        }

        // DreamBox 1.203：切换节点不要默认 Auto。
        // 订阅模板常把 Auto（url-test 组）放 Proxy 组首位；mihomo 在没有手动记忆时
        // 默认选中首位，于是流量走 Auto、每 300 秒主动探测全部节点，弱协议节点
        // 会在探测中暴露（yuphy 2026-11-20）。启动/重载恢复选择后，对没有手动
        // 记忆、当前又停在 url-test/fallback 组上的选择器组，改选直连节点；
        // 这只是程序的临时兜底，绝不写成手动记忆，否则一次自动选择会变成
        // 永久粘性、订阅变更后仍钉死在旧节点上。
        // 已手动选过的组一律不动（包括用户自己点过 Auto 的组）。
        // 其他组（如 Steam/Emby）首位是 Proxy 选择器组，不受影响。
        // 1.205：兜底不再只取列表第一个——老订阅的 Proxy 顺序常把 CF 放直连前面，
        // 取第一个会落到 CF 上（2026-11-21 香港配置实测）。改取已测速里延迟最低的
        // 直连节点；都没测速时才按列表顺序取第一个。
        val storedGroups = survivingGroups
        selectorGroups.values.forEach { group ->
            if (Proxy.Type.canonicalGroupType(group.type) != Proxy.Type.Selector) return@forEach
            if (group.name.trim() in storedGroups) return@forEach
            val current = group.now.trim()
            val currentGroup = current.takeIf { it.isNotEmpty() }?.let { findGroup(it) }
            val sitsOnAutoProbe = current.isEmpty() ||
                (currentGroup != null &&
                    (Proxy.Type.canonicalGroupType(currentGroup.type) in
                        setOf(Proxy.Type.URLTest, Proxy.Type.Fallback)))
            if (!sitsOnAutoProbe) return@forEach
            val defaultDirect = defaultDirectNode(group)
            if (defaultDirect.isEmpty()) return@forEach
            if (patchSelectorWithRetry(group.name, defaultDirect)) {
                Log.w(
                    "$tag default direct node: profile=$profileUuid group=${group.name} " +
                        "node=$defaultDirect (was ${current.ifEmpty { "<empty>" }}, not recorded)"
                )
            } else {
                Log.w(
                    "$tag default direct node patch failed: profile=$profileUuid group=${group.name} node=$defaultDirect"
                )
            }
        }
    }

    /** 组内直连节点（排除组引用与 DIRECT/REJECT 类伪节点），保持订阅里的列表顺序。 */
    private fun directNodes(group: ProxyGroup): List<Proxy> {
        return group.proxies.filter { proxy ->
            !proxy.isGroup &&
                proxy.type != Proxy.Type.Direct &&
                proxy.type != Proxy.Type.Reject &&
                proxy.type != Proxy.Type.RejectDrop
        }
    }

    /**
     * 组里是否已有直连节点。订阅节点是远程拉取的，切配置后组名先出来、节点后到；
     * 组里一个直连节点都没有时，说明 provider 还没拉完，不能据此认定记忆里的节点已失效。
     */
    private fun hasDirectNode(group: ProxyGroup): Boolean {
        return directNodes(group).isNotEmpty()
    }

    /**
     * 1.205 默认直连节点：优先取已测速（delay > 0）里延迟最低的直连节点；
     * 都没测速时才按列表顺序取第一个。只取列表第一个会在老订阅上落到 CF
     *（香港配置 Proxy 顺序是 [Auto、香港CF、直连v6]，CF 在直连前面）。
     */
    private fun defaultDirectNode(group: ProxyGroup): String {
        val direct = directNodes(group)
        val fastest = direct.filter { it.delay > 0 }.minByOrNull { it.delay }
        // Exact runtime name: trimming would make the patch miss a node
        // whose real name carries leading/trailing spaces.
        return (fastest ?: direct.firstOrNull())?.name.orEmpty()
    }

    private suspend fun patchSelectorWithRetry(group: String, node: String): Boolean {
        repeat(queryRetryCount) { attempt ->
            if (Clash.patchSelector(group, node) && verifyPatched(group, node, force = false)) {
                return true
            }
            if (attempt < queryRetryCount - 1) {
                delay(queryRetryDelayMs)
            }
        }
        return false
    }

    private suspend fun patchForceSelectorWithRetry(group: String, node: String): Boolean {
        repeat(queryRetryCount) { attempt ->
            if (Clash.patchForceSelector(group, node) && verifyPatched(group, node, force = true)) {
                return true
            }
            if (attempt < queryRetryCount - 1) {
                delay(queryRetryDelayMs)
            }
        }
        return false
    }

    /**
     * Read the group back after a patch instead of trusting the patch return
     * value alone. A mismatch retries the patch; if the group cannot be
     * queried at all (core restarting) the patch result stands, since
     * reporting failure would only churn the same patch again next restore.
     */
    private fun verifyPatched(group: String, node: String, force: Boolean): Boolean {
        val current =
            runCatching { Clash.queryGroup(group, ProxySort.Default) }.getOrNull()
                ?: return true
        if (current.name.isEmpty() && current.now.isEmpty() && current.fixed.isEmpty()) {
            // queryGroup's empty fallback for an unknown group: unverifiable.
            return true
        }
        val matched =
            current.now == node || current.now.trim() == node.trim() ||
                (force && (current.fixed == node || current.fixed.trim() == node.trim()))
        if (!matched) {
            Log.w(
                "patch readback mismatch: group=$group want=$node " +
                    "now=${current.now} fixed=${current.fixed}",
            )
        }
        return matched
    }

    private fun removeSelection(
        profileUuid: UUID,
        selection: Selection,
        tag: String,
        reason: String,
    ) {
        Log.w(
            "$tag remove invalid selector memory: profile=$profileUuid group=${selection.proxy} " +
                "node=${selection.selected} reason=$reason"
        )
        SelectionDao.remove(profileUuid, selection.proxy)
    }

    private fun removePinned(profileUuid: UUID, group: String, node: String, tag: String, reason: String) {
        Log.w(
            "$tag remove invalid pin memory: profile=$profileUuid group=$group node=$node reason=$reason",
        )
        SelectionDao.removePinned(profileUuid, group)
    }

    private fun String.supportsPinnedSelection(): Boolean {
        return this == Proxy.Type.URLTest || this == Proxy.Type.Fallback
    }
}
