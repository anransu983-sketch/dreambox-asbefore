package com.suanran.dreambox.core.util

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.InetAddress
import java.util.UUID

/**
 * 临时规则：排查「这个站走错路了」时，不改配置、不加覆写，临时把某域名/IP/应用
 * 指到直连、代理（Proxy 组）或拒绝，设个过期时间自动失效。
 *
 * 语义（与 AppBindingStore 同款文件共享）：
 * - 存 `temp-rules.json`（filesDir），UI 进程与运行时进程读同一份文件；
 * - 只认未过期的规则：[load] 永远只返回未过期条目，过期条目由 [prune] 清掉；
 * - 应用重启自动清掉：App.onCreate（主进程分支）调 [clear]，见 App.kt；
 *   代理重启不清除——规则在过期前随下一次 (re)start/reload 重新编译进配置。
 * - 生效方式：TempRuleOverride（runtime/service）把规则编译成 JS 覆写，
 *   置顶插到 profile.rules 最前面，下次代理启动/重载生效；改规则后 UI 调
 *   NetworkSettingsController.requestRestartIfRunning() 触发重载。
 */
enum class TempRuleKind {
    DOMAIN,
    IP,
    APP,
}

enum class TempRuleAction {
    DIRECT,
    PROXY,
    REJECT,

    /** 指向某个具体节点/策略组（1.255 吞吐测速选节点用），名字放 [TempRule.targetName]。 */
    NODE,
}

data class TempRule(
    val id: String = UUID.randomUUID().toString(),
    val target: String,
    val kind: TempRuleKind,
    val action: TempRuleAction,
    val expiresAtMillis: Long,
    val createdAtMillis: Long = System.currentTimeMillis(),
    /** action=NODE 时的节点/策略组名；其余动作为空。 */
    val targetName: String = "",
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean =
        nowMillis >= expiresAtMillis

    fun remainingMillis(nowMillis: Long = System.currentTimeMillis()): Long =
        (expiresAtMillis - nowMillis).coerceAtLeast(0L)
}

object TempRuleStore {
    const val FILE_NAME = "temp-rules.json"

    @Serializable
    private data class Payload(val rules: List<Entry> = emptyList())

    @Serializable
    private data class Entry(
        val id: String = "",
        val target: String = "",
        val kind: String = "",
        val action: String = "",
        val expiresAtMillis: Long = 0L,
        val createdAtMillis: Long = 0L,
        val targetName: String = "",
    )

    private val json = Json { ignoreUnknownKeys = true }

    private val DOMAIN_REGEX = Regex("^(\\*\\.)?[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$")

    /** target 是否合法：无逗号/空白/换行；域名、IP/CIDR、包名各按自家格式校验。 */
    fun isValidTarget(target: String, kind: TempRuleKind): Boolean {
        val t = target.trim()
        if (t.isEmpty() || t.any { it == ',' || it.isWhitespace() }) return false
        return when (kind) {
            TempRuleKind.DOMAIN -> DOMAIN_REGEX.matches(t.removePrefix("*.")) && t.contains('.')
            TempRuleKind.IP -> isValidIpOrCidr(t)
            TempRuleKind.APP -> AppBindingStore.isValidPackageName(t)
        }
    }

    /**
     * NODE 动作的节点名是否可安全写进 mihomo 规则：规则按逗号分段，名字里
     * 有逗号/换行会把规则拆坏（重载可能整份配置被拒），一律拒绝；空格和
     * emoji 在规则目标段里没问题，允许。
     */
    fun isValidTargetName(name: String): Boolean {
        val n = name.trim()
        return n.isNotEmpty() && n.length <= 128 && n.none { it == ',' || it == '\n' || it == '\r' }
    }

    private fun isValidIpOrCidr(value: String): Boolean {
        val host = value.substringBefore('/')
        val prefix = value.substringAfter('/', "")
        if (runCatching { InetAddress.getByName(host) }.getOrNull() == null) return false
        if (prefix.isEmpty()) return true
        val bits = prefix.toIntOrNull() ?: return false
        val max = if (host.contains(':')) 128 else 32
        return bits in 0..max
    }

    fun load(filesDir: File): List<TempRule> {
        val file = filesDir.resolve(FILE_NAME)
        if (!file.isFile) return emptyList()
        val now = System.currentTimeMillis()
        return runCatching {
            json.decodeFromString(Payload.serializer(), file.readText()).rules.mapNotNull { e ->
                val kind = runCatching { TempRuleKind.valueOf(e.kind) }.getOrNull() ?: return@mapNotNull null
                val action = runCatching { TempRuleAction.valueOf(e.action) }.getOrNull() ?: return@mapNotNull null
                if (e.id.isBlank() || e.expiresAtMillis <= 0L) return@mapNotNull null
                val rule = TempRule(
                    id = e.id,
                    target = e.target.trim(),
                    kind = kind,
                    action = action,
                    expiresAtMillis = e.expiresAtMillis,
                    createdAtMillis = e.createdAtMillis,
                    targetName = e.targetName.trim(),
                )
                val nameOk = action != TempRuleAction.NODE || isValidTargetName(rule.targetName)
                if (!isValidTarget(rule.target, kind) || !nameOk || rule.isExpired(now)) null else rule
            }.sortedBy { it.expiresAtMillis }
        }.getOrDefault(emptyList())
    }

    fun save(filesDir: File, rules: List<TempRule>) {
        val now = System.currentTimeMillis()
        val payload = Payload(
            rules.filter {
                    !it.isExpired(now) && isValidTarget(it.target, it.kind) &&
                        (it.action != TempRuleAction.NODE || isValidTargetName(it.targetName))
                }
                .distinctBy { Triple(it.kind, it.target.lowercase(), it.action to it.targetName.trim()) }
                .map {
                    Entry(
                        id = it.id,
                        target = it.target.trim(),
                        kind = it.kind.name,
                        action = it.action.name,
                        expiresAtMillis = it.expiresAtMillis,
                        createdAtMillis = it.createdAtMillis,
                        targetName = it.targetName.trim(),
                    )
                },
        )
        filesDir.mkdirs()
        val target = filesDir.resolve(FILE_NAME)
        val tmp = filesDir.resolve("$FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(Payload.serializer(), payload))
        if (!tmp.renameTo(target)) {
            target.writeText(json.encodeToString(Payload.serializer(), payload))
            tmp.delete()
        }
    }

    fun add(filesDir: File, rule: TempRule) {
        save(filesDir, load(filesDir) + rule)
    }

    fun remove(filesDir: File, id: String) {
        save(filesDir, load(filesDir).filter { it.id != id })
    }

    /** 删掉已过期条目；无剩余时文件留空列表，不删文件本身。 */
    fun prune(filesDir: File) {
        save(filesDir, load(filesDir))
    }

    fun clear(filesDir: File) {
        runCatching { filesDir.resolve(FILE_NAME).delete() }
        runCatching { filesDir.resolve("$FILE_NAME.tmp").delete() }
    }
}
