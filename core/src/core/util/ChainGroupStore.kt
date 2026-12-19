package com.suanran.dreambox.core.util

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 一条链式组定义：手机先连入口节点，再经入口拨号到出口节点出网
 * （mihomo dialer-proxy）。
 *
 * 1.276 起入口/出口可来自不同配置（她的香港与圣何塞本就是两个独立
 * 配置，1.275 只从当前配置选节点、真机直接建不了）。定义只存
 * 来源配置标识（uuid+配置名快照）与节点名，不存节点凭据：编译注入时
 * 从来源配置最新文件现读节点定义克隆，来源订阅更新换凭据后自动用
 * 新定义。entryProfileUuid 为空是 1.275 旧定义，按当前配置解析。
 */
data class ChainGroup(
    val id: String,
    /** 策略组名（用户在代理页看到并手动选的组）。 */
    val name: String,
    val entryName: String,
    val exitName: String,
    val entryProfileUuid: String = "",
    val entryProfileName: String = "",
    val exitProfileUuid: String = "",
    val exitProfileName: String = "",
    val enabled: Boolean = true,
    val createdAt: Long = 0L,
) {
    /** 克隆出的链式节点名（组内第一项）。 */
    val chainProxyName: String get() = "$name·链路"

    /** 跨配置克隆的入口直连节点内部名（组内第三项）。 */
    val entryDirectName: String get() = "$name·入口直连"

    /** 跨配置克隆的出口直连节点内部名（组内第二项）。 */
    val exitDirectName: String get() = "$name·出口直连"

    val entryKey: String get() = ChainGroupLogic.nodeKey(entryProfileUuid, entryName)
    val exitKey: String get() = ChainGroupLogic.nodeKey(exitProfileUuid, exitName)
}

/** 链式组纯逻辑：校验、智能预选、失效判定。无 Android 依赖，可单测。 */
object ChainGroupLogic {
    /** 出口是这些 UDP 类协议时，入口必须支持 UDP 转发才拨得通。 */
    val UDP_EXIT_TYPES = setOf("hysteria", "hysteria2", "tuic", "wireguard", "masque")

    /** 不许当入口/出口的内部节点（MITM 拦截代理等）。 */
    val RESERVED_NODE_NAMES = setOf("dreambox-mitm", "dreambox-mitm-out")

    /** 内置伪节点类型，不算真实节点。 */
    val BUILTIN_TYPES = setOf(
        "direct", "reject", "reject-drop", "compatible", "pass", "dns", "pass-rule",
        "selector", "url-test", "fallback", "load-balance", "relay",
    )

    /**
     * 一个可选节点：来自哪个配置（uuid+配置名）+ 节点名 + 协议。
     * 跨配置同名节点靠 key 区分，视为不同节点。
     */
    data class Candidate(
        val name: String,
        val type: String,
        val profileUuid: String = "",
        val profileName: String = "",
        val hasDialerProxy: Boolean = false,
    ) {
        val key: String get() = nodeKey(profileUuid, name)
        val display: String
            get() = if (profileName.isBlank()) name else "$profileName · $name"
    }

    fun nodeKey(profileUuid: String, nodeName: String): String =
        "${profileUuid.trim()}|${nodeName.trim()}"

    fun isUdpExitType(type: String): Boolean =
        type.trim().lowercase().replace("-", "").replace("_", "") in
            UDP_EXIT_TYPES.map { it.replace("-", "") }

    fun defaultName(entryName: String, exitName: String): String =
        "链式·$entryName→$exitName"

    /** 同名冲突自动改名：name、name 2、name 3…（与已有节点/组/链式组都不撞）。 */
    fun uniqueName(desired: String, taken: Set<String>): String {
        val base = desired.trim().ifBlank { "链式组" }
        if (base !in taken) return base
        var i = 2
        while ("$base $i" in taken) i++
        return "$base $i"
    }

    /**
     * 智能预选（跨全部配置找）：名字或配置名含香港/hk 的当入口，
     * 含圣何塞/cn2 的当出口；同类多个时优先 VLESS（TCP 链最稳）。
     * 找不到就退回前两个不同节点；不足两个返回 null。
     */
    fun smartPreselect(candidates: List<Candidate>): Pair<Candidate, Candidate>? {
        if (candidates.size < 2) return null
        fun matches(c: Candidate, keys: List<String>): Boolean {
            val n = (c.profileName + " " + c.name).lowercase()
            return keys.any { it in n }
        }
        fun preferTcp(list: List<Candidate>): Candidate? =
            list.firstOrNull { it.type.equals("vless", ignoreCase = true) }
                ?: list.firstOrNull { !isUdpExitType(it.type) }
                ?: list.firstOrNull()
        val entry = preferTcp(
            candidates.filter { matches(it, listOf("香港", "hk", "hongkong", "hong kong")) },
        )
        val exit = preferTcp(
            candidates.filter {
                it.key != entry?.key &&
                    matches(it, listOf("圣何塞", "cn2", "san jose", "sanjose"))
            },
        ) ?: preferTcp(
            candidates.filter {
                it.key != entry?.key && matches(it, listOf("美国", "us-", "usa"))
            },
        )
        val e = entry ?: candidates.firstOrNull { it.key != exit?.key } ?: return null
        val x = exit ?: candidates.firstOrNull { it.key != e.key } ?: return null
        if (e.key == x.key) return null
        return e to x
    }

    /**
     * 创建校验。返回 null 表示可建；否则是给用户看的拦截原因。
     * 入口/出口按 key 判同（跨配置同名是不同节点，可建）；
     * 已有链式组/链式节点不许当入口出口（链套链成环）。
     */
    fun validate(
        name: String,
        entry: Candidate?,
        exit: Candidate?,
        existingChains: List<ChainGroup>,
    ): String? {
        if (name.isBlank()) return "链式组名字不能为空"
        if (entry == null || exit == null) return "先选入口节点和出口节点"
        if (entry.key == exit.key) return "入口和出口不能是同一个节点"
        if (entry.name in RESERVED_NODE_NAMES || exit.name in RESERVED_NODE_NAMES) {
            return "梦盒内部节点不能当入口或出口"
        }
        if (entry.hasDialerProxy || exit.hasDialerProxy) {
            return "入口/出口本身已是链式节点（带 dialer-proxy），禁止链套链成环"
        }
        val chainNames = existingChains.flatMap {
            listOf(it.name, it.chainProxyName, it.entryDirectName, it.exitDirectName)
        }.toSet()
        if (entry.name in chainNames || exit.name in chainNames) {
            return "入口/出口不能是已有链式组或链式节点（禁止链套链成环）"
        }
        if (existingChains.any { it.entryName == name || it.exitName == name }) {
            return "已有链式组引用了这个名字，换个名字避免成环"
        }
        return null
    }

    /** 出口 UDP 类警告（不拦截）：入口不支持 UDP 转发时链式握手会超时。 */
    fun udpExitWarning(exitType: String): String? =
        if (isUdpExitType(exitType)) {
            "出口是 $exitType（UDP 类）：入口节点必须支持 UDP 转发才拨得通，" +
                "不通就换 TCP 类出口（如 VLESS/Trojan/SS）"
        } else {
            null
        }

    /**
     * 失效判定：按来源配置逐项查，给出具体原因（哪个配置哪个节点没了），
     * null 表示正常。[profileNames] 是现存配置 uuid→配置名，
     * [profileErrors] 是配置 uuid→解析失败说明，[candidates] 是全部现存节点。
     */
    fun invalidReason(
        chain: ChainGroup,
        candidates: List<Candidate>,
        profileNames: Map<String, String>,
        profileErrors: Map<String, String> = emptyMap(),
    ): String? {
        val keys = candidates.map { it.key }.toSet()
        val names = candidates.map { it.name }.toSet()
        val problems = mutableListOf<String>()
        fun checkSide(label: String, profileUuid: String, profileName: String, nodeName: String) {
            when {
                profileUuid.isBlank() -> {
                    // 1.275 旧定义：只存节点名，任何配置里都找不到才算失效。
                    if (nodeName !in names) {
                        problems += "${label}「$nodeName」在所有配置里都找不到（改名或已删除）"
                    }
                }
                profileUuid !in profileNames -> {
                    val shown = profileName.ifBlank { profileUuid }
                    problems += "${label}来源配置「$shown」已被删除"
                }
                profileUuid in profileErrors -> {
                    val shown = profileNames[profileUuid] ?: profileName
                    problems += "${label}来源配置「$shown」解析失败：${profileErrors[profileUuid]}"
                }
                nodeKey(profileUuid, nodeName) !in keys -> {
                    val shown = profileNames[profileUuid] ?: profileName
                    problems += "${label}节点「$nodeName」不在配置「$shown」里（订阅改名或已删除）"
                }
            }
        }
        checkSide("入口", chain.entryProfileUuid, chain.entryProfileName, chain.entryName)
        checkSide("出口", chain.exitProfileUuid, chain.exitProfileName, chain.exitName)
        if (problems.isEmpty()) return null
        return problems.joinToString("；") +
            "。链式组已失效，组内首项 REJECT，不会静默走别的节点"
    }
}

/**
 * 跨配置节点目录：枚举全部已导入配置 config.yaml 的 proxies 段，
 * 供选择器分组显示；也供编译注入时按来源配置现读节点定义。
 * 只读文件、不打日志，凭据不出设备。
 */
object ChainNodeCatalog {
    data class ProfileRef(val uuid: String, val name: String)

    data class Scan(
        val candidates: List<ChainGroupLogic.Candidate> = emptyList(),
        val profileNames: Map<String, String> = emptyMap(),
        val profileErrors: Map<String, String> = emptyMap(),
    )

    /** 节点定义读取结果：定义 map 或具体失败原因。 */
    sealed interface NodeDefResult {
        data class Found(val def: Map<String, Any?>) : NodeDefResult
        data class Missing(val reason: String) : NodeDefResult
    }

    private fun configFile(filesDir: File, profileUuid: String): File =
        filesDir.resolve("imported").resolve(profileUuid).resolve("config.yaml")

    /** 读某个配置的 proxies 段（list of map）；文件缺失/解析失败抛异常由调用方归类。 */
    private fun readProxies(filesDir: File, profileUuid: String): List<Map<String, Any?>> {
        val file = configFile(filesDir, profileUuid)
        if (!file.isFile) throw IllegalStateException("配置文件不存在")
        val root = YamlCodec.loadMap(file.readText())
        val proxies = root["proxies"] as? List<*> ?: return emptyList()
        return proxies.mapNotNull { item ->
            (item as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v }
        }
    }

    fun scan(filesDir: File, profiles: List<ProfileRef>): Scan {
        val candidates = mutableListOf<ChainGroupLogic.Candidate>()
        val errors = mutableMapOf<String, String>()
        for (profile in profiles) {
            val proxies = try {
                readProxies(filesDir, profile.uuid)
            } catch (e: Exception) {
                errors[profile.uuid] = e.message?.take(80) ?: "读取失败"
                continue
            }
            for (proxy in proxies) {
                val name = (proxy["name"] as? String)?.trim().orEmpty()
                val type = (proxy["type"] as? String)?.trim().orEmpty()
                if (name.isBlank() || type.isBlank()) continue
                if (type.lowercase() in ChainGroupLogic.BUILTIN_TYPES) continue
                if (name in ChainGroupLogic.RESERVED_NODE_NAMES) continue
                val dialer = (proxy["dialer-proxy"] as? String)?.trim().orEmpty()
                candidates += ChainGroupLogic.Candidate(
                    name = name,
                    type = type,
                    profileUuid = profile.uuid,
                    profileName = profile.name,
                    hasDialerProxy = dialer.isNotEmpty(),
                )
            }
        }
        return Scan(
            candidates = candidates.distinctBy { it.key },
            profileNames = profiles.associate { it.uuid to it.name },
            profileErrors = errors,
        )
    }

    /** 按来源配置+节点名现读完整节点定义（编译注入克隆用）。 */
    fun readNodeDef(filesDir: File, profileUuid: String, nodeName: String): NodeDefResult {
        val proxies = runCatching { readProxies(filesDir, profileUuid) }
            .getOrElse { e ->
                return NodeDefResult.Missing(e.message?.take(80) ?: "来源配置读取失败")
            }
        val def = proxies.firstOrNull {
            (it["name"] as? String)?.trim() == nodeName.trim()
        } ?: return NodeDefResult.Missing("节点「$nodeName」不在来源配置里")
        return NodeDefResult.Found(def)
    }
}

/**
 * 全局存储：`chain-groups.json` 放 app files 目录，UI 进程与 runtime
 * 编译进程读同一份（与 AppBindingStore 同一口径）。
 */
object ChainGroupStore {
    const val FILE_NAME = "chain-groups.json"

    @Serializable
    private data class Payload(val chains: List<Entry> = emptyList())

    @Serializable
    private data class Entry(
        val id: String = "",
        val name: String = "",
        val entryName: String = "",
        val exitName: String = "",
        val entryProfileUuid: String = "",
        val entryProfileName: String = "",
        val exitProfileUuid: String = "",
        val exitProfileName: String = "",
        val enabled: Boolean = true,
        val createdAt: Long = 0L,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun load(filesDir: File): List<ChainGroup> {
        val file = filesDir.resolve(FILE_NAME)
        if (!file.isFile) return emptyList()
        return runCatching {
            val payload = json.decodeFromString(Payload.serializer(), file.readText())
            sanitize(
                payload.chains.map {
                    ChainGroup(
                        id = it.id.trim(),
                        name = it.name.trim(),
                        entryName = it.entryName.trim(),
                        exitName = it.exitName.trim(),
                        entryProfileUuid = it.entryProfileUuid.trim(),
                        entryProfileName = it.entryProfileName.trim(),
                        exitProfileUuid = it.exitProfileUuid.trim(),
                        exitProfileName = it.exitProfileName.trim(),
                        enabled = it.enabled,
                        createdAt = it.createdAt,
                    )
                },
            )
        }.getOrDefault(emptyList())
    }

    fun save(filesDir: File, chains: List<ChainGroup>) {
        filesDir.mkdirs()
        val payload = Payload(
            chains = sanitize(chains).map {
                Entry(
                    it.id, it.name, it.entryName, it.exitName,
                    it.entryProfileUuid, it.entryProfileName,
                    it.exitProfileUuid, it.exitProfileName,
                    it.enabled, it.createdAt,
                )
            },
        )
        val target = filesDir.resolve(FILE_NAME)
        val tmp = filesDir.resolve("$FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(Payload.serializer(), payload))
        if (!tmp.renameTo(target)) {
            target.writeText(json.encodeToString(Payload.serializer(), payload))
            tmp.delete()
        }
    }

    /** 丢掉残缺条目；同 id/同名只留最后一条。入口出口按 key 判同。 */
    private fun sanitize(chains: List<ChainGroup>): List<ChainGroup> =
        chains
            .filter {
                it.id.isNotBlank() && it.name.isNotBlank() &&
                    it.entryName.isNotBlank() && it.exitName.isNotBlank() &&
                    it.entryKey != it.exitKey
            }
            .associateBy { it.id }
            .values
            .associateBy { it.name }
            .values
            .sortedBy { it.createdAt }
}
