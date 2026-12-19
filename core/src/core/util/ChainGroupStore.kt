package com.suanran.dreambox.core.util

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 一条链式组定义：手机先连入口节点，再经入口拨号到出口节点出网
 * （mihomo dialer-proxy）。定义只存节点名，不存节点凭据：编译时由
 * ChainGroupOverride 从当前配置的 proxies 里克隆出口节点定义，
 * 订阅更新换了凭据/端口也会自动跟上，不会冻结在创建那一刻。
 *
 * 全局存储、不按配置分：切到没有入口/出口节点的配置时链式组明确失效
 * （组内只剩 REJECT 并在界面显示原因），不静默跟随新配置乱走。
 */
data class ChainGroup(
    val id: String,
    /** 策略组名（用户在代理页看到并手动选的组）。 */
    val name: String,
    val entryName: String,
    val exitName: String,
    val enabled: Boolean = true,
    val createdAt: Long = 0L,
) {
    /** 克隆出的链式节点名（组内第一项）。 */
    val chainProxyName: String get() = "$name·链路"
}

/** 链式组纯逻辑：校验、智能预选、失效判定。无 Android 依赖，可单测。 */
object ChainGroupLogic {
    /** 出口是这些 UDP 类协议时，入口必须支持 UDP 转发才拨得通。 */
    val UDP_EXIT_TYPES = setOf("hysteria", "hysteria2", "tuic", "wireguard", "masque")

    /** 不许当入口/出口的内部节点（MITM 拦截代理等）。 */
    val RESERVED_NODE_NAMES = setOf("dreambox-mitm", "dreambox-mitm-out")

    data class Candidate(val name: String, val type: String)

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
     * 智能预选：名字含香港/hk 的当入口，含圣何塞/cn2/美国/us 的当出口。
     * 找不到就退回前两个不同节点；不足两个返回 null。
     */
    fun smartPreselect(candidates: List<Candidate>): Pair<String, String>? {
        if (candidates.size < 2) return null
        fun matches(c: Candidate, keys: List<String>): Boolean {
            val n = c.name.lowercase()
            return keys.any { it in n }
        }
        val entry = candidates.firstOrNull {
            matches(it, listOf("香港", "hk", "hongkong", "hong kong"))
        }
        val exit = candidates.firstOrNull {
            it.name != entry?.name &&
                matches(it, listOf("圣何塞", "cn2", "美国", "san jose", "sanjose"))
        }
        val e = entry ?: candidates.firstOrNull { it.name != exit?.name } ?: return null
        val x = exit ?: candidates.firstOrNull { it.name != e.name } ?: return null
        if (e.name == x.name) return null
        return e.name to x.name
    }

    /**
     * 创建校验。返回 null 表示可建；否则是给用户看的拦截原因。
     * [existingChains] 用于环检测：新链的入口不能是已有链式节点/组，
     * 出口也不能是已有链式节点（链套链），已有链也不能反过来指回新链。
     */
    fun validate(
        name: String,
        entryName: String,
        exitName: String,
        candidates: List<Candidate>,
        existingChains: List<ChainGroup>,
    ): String? {
        if (name.isBlank()) return "链式组名字不能为空"
        if (entryName.isBlank() || exitName.isBlank()) return "先选入口节点和出口节点"
        if (entryName == exitName) return "入口和出口不能是同一个节点"
        if (entryName in RESERVED_NODE_NAMES || exitName in RESERVED_NODE_NAMES) {
            return "梦盒内部节点不能当入口或出口"
        }
        val names = candidates.map { it.name }.toSet()
        if (entryName !in names) return "入口节点「$entryName」不在当前配置里"
        if (exitName !in names) return "出口节点「$exitName」不在当前配置里"
        val chainNames = existingChains.flatMap { listOf(it.name, it.chainProxyName) }.toSet()
        if (entryName in chainNames || exitName in chainNames) {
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

    /** 失效判定：入口/出口不在当前节点集合里时给出明确原因，null 表示正常。 */
    fun invalidReason(chain: ChainGroup, presentNodeNames: Set<String>): String? {
        val missing = mutableListOf<String>()
        if (chain.entryName !in presentNodeNames) missing += "入口「${chain.entryName}」"
        if (chain.exitName !in presentNodeNames) missing += "出口「${chain.exitName}」"
        if (missing.isEmpty()) return null
        return "${missing.joinToString("、")}不在当前配置里（订阅改名/删除或切了配置），" +
            "链式组已失效，组内只剩 REJECT，不会静默走别的节点"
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
                Entry(it.id, it.name, it.entryName, it.exitName, it.enabled, it.createdAt)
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

    /** 丢掉残缺条目；同 id/同名只留最后一条。 */
    private fun sanitize(chains: List<ChainGroup>): List<ChainGroup> =
        chains
            .filter {
                it.id.isNotBlank() && it.name.isNotBlank() &&
                    it.entryName.isNotBlank() && it.exitName.isNotBlank() &&
                    it.entryName != it.exitName
            }
            .associateBy { it.id }
            .values
            .associateBy { it.name }
            .values
            .sortedBy { it.createdAt }
}
