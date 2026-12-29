package com.suanran.dreambox.core.util

import com.suanran.dreambox.core.model.override.OverrideMetadata
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber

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
    /**
     * 成员名唯一后缀（C-11）：旧短名只含一侧节点名（「链路·出口」），
     * 同出口不同入口（或同入口不同出口）的多条链必撞名，注入 JS 用
     * unique() 把后到者改名加 ` 2`，但 UI/自检按原名查找，测到的是
     * 第一条链、三段结论张冠李戴。现把链 id 编进成员名：id 由
     * sanitize 保证全表唯一，成员名随之确定性唯一，JS 不再需要改名，
     * UI 按前缀（「链路·」等）或全名查找都命中本链成员。
     * 存量迁移：定义只存 id/入口/出口，成员名是派生值，升级后下次
     * 编译自动换新名，无需改存量文件；组内选中项按名记忆时可能重置
     * 到首项（链式节点本就是首项）；若用户曾把应用隔离绑定到旧成员
     * 名，绑定会按 fail-closed 口径 REJECT，需重新绑定到新名。
     * id 为空只可能出现在未落盘的临时构造，退回入口→出口组合保唯一性
     * 尽量不撞（落盘 sanitize 会丢弃空 id 条目）。
     */
    private val memberSuffix: String
        get() = id.trim().ifBlank { "$entryName→$exitName" }

    /**
     * 克隆出的链式节点名（组内第一项）。角色前缀在最前（卡片截断时
     * 仍可辨，1.277 短名教训），末尾带链 id 保唯一（C-11）。
     */
    val chainProxyName: String get() = "链路·$exitName·$memberSuffix"

    /** 跨配置克隆的入口直连节点内部名（组内第三项）。 */
    val entryDirectName: String get() = "入口直连·$entryName·$memberSuffix"

    /** 跨配置克隆的出口直连节点内部名（组内第二项）。 */
    val exitDirectName: String get() = "出口直连·$exitName·$memberSuffix"

    /** 三个成员名（校验/去重/摘除残留共用）。 */
    val memberNames: List<String>
        get() = listOf(chainProxyName, entryDirectName, exitDirectName)

    /**
     * 旧成员名，注入时一并摘除防升级残留：1.276 及以前的长名
     * （「组名·链路」）+ C-11 修复前的短名（「链路·出口」）。
     * 注意残余风险（C-12 同族）：订阅里若真有节点恰叫旧短名，JS 的
     * stripNames 仍会把它摘掉；runtime 侧应考虑只摘「上一轮注入
     * 残留」而非无条件按名摘除，core 侧只能提供名单。
     */
    val legacyMemberNames: List<String>
        get() = listOf(
            "$name·链路", "$name·入口直连", "$name·出口直连",
            "链路·$exitName", "入口直连·$entryName", "出口直连·$exitName",
        )

    val entryKey: String get() = ChainGroupLogic.nodeKey(entryProfileUuid, entryName)
    val exitKey: String get() = ChainGroupLogic.nodeKey(exitProfileUuid, exitName)
}

/** 链式组纯逻辑：校验、智能预选、失效判定。无 Android 依赖，可单测。 */
object ChainGroupLogic {
    /** 出口是这些 UDP 类协议时，入口必须支持 UDP 转发才拨得通。 */
    val UDP_EXIT_TYPES = setOf("hysteria", "hysteria2", "tuic", "wireguard", "masque", "tsubasa")

    /** 不许当入口/出口的内部节点（MITM 拦截代理等）。 */
    val RESERVED_NODE_NAMES = setOf("dreambox-mitm", "dreambox-mitm-out")

    /**
     * mihomo 内置名，链式组不许占用（C-12）：组名叫 GLOBAL/DIRECT 等时
     * 注入 JS 按名摘组会把内置组/节点摘掉或与之重名，规则引用悬空。
     */
    val RESERVED_GROUP_NAMES = setOf(
        "GLOBAL", "DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE",
        "dreambox-mitm", "dreambox-mitm-out",
    )

    /**
     * 注入 JS 用普通对象做 stripNames/taken/proxyByName 字典，
     * 这些名字赋值/查找行为异常（__proto__ 赋值改原型而非加键），
     * 组名与入口/出口名都不许用（C-12 同族）。
     */
    val JS_UNSAFE_NAMES = setOf("__proto__", "constructor", "prototype")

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
        /** 节点 server 字段（地址族警告判定用，不展示凭据）。 */
        val server: String = "",
    ) {
        val key: String get() = nodeKey(profileUuid, name)
        val display: String
            get() = if (profileName.isBlank()) name else "$profileName · $name"
    }

    /**
     * 节点 key：uuid 是标识符可 trim，节点名必须原样保留（C-13）——
     * 带首尾空格的合法节点名（引号包裹）trim 后与配置里的原名对不上，
     * current 模式按名精确查找必 miss、链式组误报失效走 REJECT。
     */
    fun nodeKey(profileUuid: String, nodeName: String): String =
        "${profileUuid.trim()}|$nodeName"

    /**
     * 作用域（1.278，真机教训：1.277 把链式组注入所有配置，香港配置
     * 的 Proxy 里冒出与香港无关的「圣何塞→4837」链式组，用户原话
     * 「hk快乐鸡不应该只有hk的链式吗」）：一条链式组只属于入口来源
     * 配置 + 出口来源配置，只在这些配置里注入。入口出口同配置时只有
     * 该配置。两侧 uuid 都空是 1.275 旧定义（不知来源配置），按旧
     * 口径全配置解析兼容；一侧为空时作用域取另一侧。
     */
    fun scopeProfileUuids(chain: ChainGroup): List<String> =
        listOf(chain.entryProfileUuid, chain.exitProfileUuid)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /** 该链式组是否应注入 [activeProfileUuid] 配置。 */
    fun appliesToProfile(chain: ChainGroup, activeProfileUuid: String): Boolean {
        val scope = scopeProfileUuids(chain)
        return scope.isEmpty() || activeProfileUuid.trim() in scope
    }

    /** 作用域配置名展示（管理抽屉标注用）：优先现存配置名，退回快照名。 */
    fun scopeLabel(
        chain: ChainGroup,
        profileNames: Map<String, String> = emptyMap(),
    ): String {
        val sides = listOf(
            chain.entryProfileUuid to chain.entryProfileName,
            chain.exitProfileUuid to chain.exitProfileName,
        )
        val names = sides.mapNotNull { (uuid, snapshot) ->
            val shown = profileNames[uuid.trim()] ?: snapshot.trim()
            shown.ifBlank { null }
        }.distinct()
        return if (names.isEmpty()) {
            "作用域：全部配置（旧定义）"
        } else {
            "作用域：${names.joinToString("、")}（只在这些配置出现）"
        }
    }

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
     * 智能预选（跨全部配置找）。排序规则（1.277，真机教训：泛「香港」
     * 关键词把纯 v6 的「香港直连v6」挑成了入口，其服务器可能无 v4
     * 出口、拨不到 v4 出口，链路测速超时）：
     * 入口档位：①节点名含 hk（hk-v6快乐这类新香港机）②含香港/
     * hongkong ③hk 但带纯 v6 标记（直连v6/纯v6/v6直连）④香港带
     * 纯 v6 标记。同档优先 VLESS，其次非 UDP 类，再按目录顺序。
     * 出口档位：①圣何塞/cn2 ②san jose ③美国/us。同档规则同上。
     * 找不到就退回前两个不同节点；不足两个返回 null。
     */
    fun smartPreselect(candidates: List<Candidate>): Pair<Candidate, Candidate>? {
        if (candidates.size < 2) return null
        fun haystack(c: Candidate): String = (c.profileName + " " + c.name).lowercase()
        fun pureV6(c: Candidate): Boolean {
            val n = c.name.lowercase()
            return "直连v6" in n || "纯v6" in n || "v6直连" in n || "ipv6only" in n
        }
        fun typeRank(c: Candidate): Int = when {
            c.type.equals("vless", ignoreCase = true) -> 0
            !isUdpExitType(c.type) -> 1
            else -> 2
        }
        fun entryRank(c: Candidate): Int {
            val name = c.name.lowercase()
            val all = haystack(c)
            val hk = "hk" in name || "hk" in c.profileName.lowercase()
            val hkWord = "香港" in all || "hongkong" in all || "hong kong" in all
            return when {
                hk && !pureV6(c) -> 0
                hkWord && !pureV6(c) -> 1
                hk && pureV6(c) -> 2
                hkWord && pureV6(c) -> 3
                else -> 9
            }
        }
        fun exitRank(c: Candidate): Int {
            val all = haystack(c)
            return when {
                "圣何塞" in all || "cn2" in all -> 0
                "san jose" in all || "sanjose" in all -> 1
                "美国" in all || "us-" in all || "usa" in all -> 2
                else -> 9
            }
        }
        fun pick(rank: (Candidate) -> Int, excludeKey: String?): Candidate? =
            candidates.withIndex()
                .filter { it.value.key != excludeKey && rank(it.value) < 9 }
                .minWithOrNull(
                    compareBy<IndexedValue<Candidate>> { rank(it.value) }
                        .thenBy { typeRank(it.value) }
                        .thenBy { it.index },
                )?.value
        val entry = pick(::entryRank, null)
        val exit = pick(::exitRank, entry?.key)
        val e = entry ?: candidates.firstOrNull { it.key != exit?.key } ?: return null
        val x = exit ?: candidates.firstOrNull { it.key != e.key } ?: return null
        if (e.key == x.key) return null
        return e to x
    }

    /**
     * 创建校验。返回 null 表示可建；否则是给用户看的拦截原因。
     * 入口/出口按 key 判同（跨配置同名是不同节点，可建）；
     * 已有链式组/链式节点不许当入口出口（链套链成环）。
     *
     * C-12：[externalNames] 是当前配置已有的策略组名+节点名集合。
     * 旧 validate 不接收它，用户把链式组命名为 Proxy/GLOBAL 等订阅
     * 已有组名时，注入 JS 先按名把订阅原组 filter 掉再 push 链式组，
     * 主策略组被整组替换且无提示；成员名与订阅节点撞名同理摘节点。
     * 现在组名/成员名与 [externalNames] 撞名直接拦截。
     * 参数带默认值，旧调用点（ChainGroupSheets/ProxyViewModel）不传
     * 仍可编译、行为不变；但要真正生效，调用方需传入现存组/节点名
     * （Proxy.kt 已算好 takenNames 并传到抽屉/ViewModel）。
     * 注意与自动改名的关系：ProxyViewModel.createChainGroup 现在是
     * 先 validate 再 uniqueName 自动改名；若直接把 takenNames 传进
     * 本方法，撞名会从「自动改名」变成「报错拦截」。推荐调用方顺序
     * 改为先 uniqueName 定名、再 validate(定名, ..., externalNames)
     * 做最后把关，保留改名体验的同时堵住成员名/保留名冲突。
     * [newChainId] 是即将分配的链 id（成员名含 id，见 C-11），
     * 不传时用占位 id 估算成员名做冲突检查。
     */
    fun validate(
        name: String,
        entry: Candidate?,
        exit: Candidate?,
        existingChains: List<ChainGroup>,
        externalNames: Set<String> = emptySet(),
        newChainId: String = "",
    ): String? {
        val trimmedName = name.trim()
        if (trimmedName.isBlank()) return "链式组名字不能为空"
        if (entry == null || exit == null) return "先选入口节点和出口节点"
        if (entry.key == exit.key) return "入口和出口不能是同一个节点"
        if (entry.name in RESERVED_NODE_NAMES || exit.name in RESERVED_NODE_NAMES) {
            return "梦盒内部节点不能当入口或出口"
        }
        if (entry.hasDialerProxy || exit.hasDialerProxy) {
            return "入口/出口本身已是链式节点（带 dialer-proxy），禁止链套链成环"
        }
        if (trimmedName in RESERVED_GROUP_NAMES) {
            return "「$trimmedName」是内置策略组/节点名，链式组不能占用，换个名字"
        }
        if (trimmedName in JS_UNSAFE_NAMES ||
            entry.name in JS_UNSAFE_NAMES || exit.name in JS_UNSAFE_NAMES
        ) {
            return "名字不能是 __proto__/constructor/prototype（注入脚本按名索引会失效）"
        }
        val chainNames = existingChains.flatMap { listOf(it.name) + it.memberNames }
            .toSet()
        if (entry.name in chainNames || exit.name in chainNames) {
            return "入口/出口不能是已有链式组或链式节点（禁止链套链成环）"
        }
        if (existingChains.any { it.entryName == trimmedName || it.exitName == trimmedName }) {
            return "已有链式组引用了这个名字，换个名字避免成环"
        }
        // 组名与入口/出口节点同名：mihomo 里组与节点同名空间，注入后
        // 按名查找会串到组或节点，必须拦（与 externalNames 无关恒查）。
        if (trimmedName == entry.name || trimmedName == exit.name) {
            return "链式组名字不能与入口/出口节点同名，换个名字"
        }
        // 与已有链式组同名不在此拦截：创建流程有 uniqueName 自动改名
        // （name 2、name 3…），落盘 sanitize 也按名去重；在此报错会
        // 破坏既有自动改名体验。与已有成员名撞名则由下方成员检查拦截。
        // C-12：与当前配置已有组/节点撞名。成员名按新链 id 派生估算。
        val prospective = ChainGroup(
            id = newChainId.trim().ifBlank { "__new_chain__" },
            name = trimmedName,
            entryName = entry.name,
            exitName = exit.name,
        )
        if (trimmedName in externalNames) {
            return "当前配置已有策略组/节点叫「$trimmedName」，同名注入会摘掉原组，换个名字"
        }
        val memberCollision = prospective.memberNames.firstOrNull { it in externalNames }
        if (memberCollision != null) {
            return "链式成员名「$memberCollision」与当前配置已有节点撞名，换入口/出口或改名重试"
        }
        val memberChainCollision =
            prospective.memberNames.firstOrNull { it in chainNames }
        if (memberChainCollision != null) {
            return "链式成员名「$memberChainCollision」与已有链式组撞名，换个名字重试"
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

    /** server 地址族：v6 字面 / v4 字面 / 域名（或未知）。 */
    fun serverFamily(server: String): String {
        val s = server.trim().removeSurrounding("[", "]")
        if (s.isBlank()) return "unknown"
        if (':' in s) return "v6"
        val parts = s.split(".")
        if (parts.size == 4 && parts.all { part ->
                part.isNotEmpty() && part.all { it.isDigit() } &&
                    (part.toIntOrNull() ?: 999) in 0..255
            }
        ) {
            return "v4"
        }
        return "domain"
    }

    /**
     * 地址族警告（不拦截）：入口 server 是 IPv6 字面地址、出口 server
     * 是 IPv4 字面地址时，入口服务器可能没有 IPv4 出口、拨不到出口
     * （真机证据：圣何塞入口链 4837 204ms 通、香港直连v6 入口超时，机制本身正常，问题在纯 v6 入口服务器的 v4 出口；只警告不硬拦）。
     */
    fun addressFamilyWarning(entry: Candidate?, exit: Candidate?): String? {
        if (entry == null || exit == null) return null
        if (serverFamily(entry.server) != "v6") return null
        if (serverFamily(exit.server) != "v4") return null
        return "入口「${entry.name}」是 IPv6 地址、出口「${exit.name}」是 IPv4 地址：" +
            "入口服务器若无 IPv4 出口将拨不到 IPv4 出口节点、链路会超时；" +
            "双栈入口（如 hk-v6快乐所在机器）不受影响。能建，超时就换双栈入口"
    }

    /**
     * 自检一段的结果：delayMs 为 null 或 <=0 表示超时/失败。
     *
     * C-35：旧 ok 限定 1..10000，>10s 的成功测速被判超时、三段结论
     * 误报；现去掉上限，只认「有正延迟且无错误」。
     * 0ms 仍判失败是有意保留：现调用方（ProxyHealthCheckUseCase.
     * runProxyHealthCheckDelay + ProxyViewModel 自检）把超时/异常/
     * <=0 统一折叠成 0 返回，0 在这条链路上是失败哨兵而非「极快
     * 成功」；若 core 把 0 改判成功，所有超时段都会误报全通。
     * 要支持真 0ms 成功，需调用方先改哨兵（失败返回 -1/null 并带
     * error），届时这里再放行 delayMs >= 0。
     */
    data class SegmentResult(
        val label: String,
        val proxyName: String,
        val delayMs: Int?,
        val error: String? = null,
    ) {
        val ok: Boolean get() = error == null && (delayMs ?: 0) > 0
        val display: String
            get() = when {
                error != null -> "$label：$error"
                ok -> "$label：${delayMs}ms"
                else -> "$label：超时"
            }
    }

    /**
     * 自检结论：由入口直连/出口直连/链路三段结果指出哪一段断。
     * 入口通+出口通+链路超时 → 入口服务器拨不到出口地址（地址族等）。
     */
    fun selfCheckConclusion(
        entry: SegmentResult,
        exit: SegmentResult,
        chain: SegmentResult,
    ): String = when {
        chain.ok && entry.ok && exit.ok ->
            "结论：三段全通，链路 ${chain.delayMs}ms，可以用"
        chain.ok ->
            "结论：链路通（${chain.delayMs}ms），以链路为准；直连段异常不影响链式使用"
        !entry.ok && exit.ok ->
            "结论：入口段断——手机连不上入口节点，先换入口或查入口节点本身"
        entry.ok && !exit.ok ->
            "结论：出口段断——手机直连出口都不通，先查出口节点/订阅，链式救不了"
        entry.ok && exit.ok && !chain.ok ->
            "结论：入口、出口单独都通，链路超时——入口服务器拨不到出口地址" +
                "（入口若无 IPv4 出口就拨不到 IPv4 出口节点；双栈入口如 hk-v6快乐" +
                "所在机器不受影响）。换双栈入口再试"
        else ->
            "结论：入口和出口都测不通，先确认代理在运行、两个节点单独能用，再查链式"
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
        // C-13：profileUuid -> 该配置内同名多份定义的节点名（Scan.duplicateNodeNames）。
        // 带默认值，旧调用点不传仍可编译；传了才能给出具体失效原因，
        // 不传时注入侧 readNodeDef 仍会 fail-closed 拒绝克隆。
        duplicateNames: Map<String, Set<String>> = emptyMap(),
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
                nodeName in duplicateNames[profileUuid].orEmpty() -> {
                    val shown = profileNames[profileUuid] ?: profileName
                    problems += "${label}节点「$nodeName」在配置「$shown」里有同名多份" +
                        "不同定义，无法确定克隆哪一份（防出口串号）"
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
 * 跨配置节点目录：枚举全部已导入配置 config.yaml 的节点，
 * 供选择器分组显示；也供编译注入时按来源配置现读节点定义。
 * 只读文件、不打日志，凭据不出设备。
 *
 * C-13 修复口径：
 * - 除顶层 `proxies` 外，也读 `proxy-providers` 的内联 `payload`
 *   节点，以及 provider `path` 指向的、位于该 profile 目录内的
 *   本地文件（其 `proxies`/`payload` 列表）；path 越出 profile
 *   目录一律不读（配置是外部输入，不许借此读任意文件）。
 *   provider 只有 url 无本地缓存文件时节点仍不可见——下载缓存的
 *   实际落盘位置需真机核对后才能补齐。
 * - name/type/server 为数字/布尔标量（如 `name: 123`）时转字符串
 *   入库，不再整节点跳过；节点名原样保留不 trim（首尾空格是名字
 *   的一部分，trim 后按名精确查找必 miss）。
 * - 同名多份不同定义不再静默取第一份（出口串号）：scan 记录到
 *   [Scan.duplicateNodeNames]，readNodeDef 直接判 Missing 让注入
 *   fail-closed 走 REJECT；同名且定义完全相同则视为同一节点。
 */
object ChainNodeCatalog {
    data class ProfileRef(val uuid: String, val name: String)

    data class Scan(
        val candidates: List<ChainGroupLogic.Candidate> = emptyList(),
        val profileNames: Map<String, String> = emptyMap(),
        val profileErrors: Map<String, String> = emptyMap(),
        /** profileUuid -> 同名多份不同定义的节点名集合（C-13）。 */
        val duplicateNodeNames: Map<String, Set<String>> = emptyMap(),
    )

    /** 节点定义读取结果：定义 map 或具体失败原因。 */
    sealed interface NodeDefResult {
        data class Found(val def: Map<String, Any?>) : NodeDefResult
        data class Missing(val reason: String) : NodeDefResult
    }

    private fun profileDir(filesDir: File, profileUuid: String): File {
        // C-34: profileUuid comes from stored chain definitions / profile
        // metadata and is spliced into a path; an imported `../../…` uuid
        // must fail closed (scan records it as a profile error, readNodeDef
        // as Missing) instead of reading config.yaml outside imported/.
        require(OverrideMetadata.isSafeId(profileUuid)) {
            "Unsafe profileUuid: refusing to resolve it as a file path"
        }
        return filesDir.resolve("imported").resolve(profileUuid)
    }

    private fun configFile(filesDir: File, profileUuid: String): File =
        profileDir(filesDir, profileUuid).resolve("config.yaml")

    /** 标量转字符串：字符串原样，数字/布尔转文本，其余（map/list/null）为 null。 */
    private fun scalarString(value: Any?): String? =
        when (value) {
            is String -> value
            is Number, is Boolean -> value.toString()
            else -> null
        }

    private fun asStringKeyedMap(item: Any?): Map<String, Any?>? =
        (item as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v }

    private fun proxyList(value: Any?, section: String): List<Map<String, Any?>> =
        when (value) {
            null -> emptyList()
            is List<*> -> value.mapNotNull { asStringKeyedMap(it) }
            else -> throw IllegalStateException("$section 不是列表，配置格式异常")
        }

    /**
     * 读某个配置的全部节点定义：顶层 proxies + proxy-providers 内联
     * payload + provider 本地 path 文件。文件缺失/解析失败抛异常由
     * 调用方归类。返回列表保留同名多份，由调用方做重名判定。
     */
    private fun readProxies(filesDir: File, profileUuid: String): List<Map<String, Any?>> {
        val file = configFile(filesDir, profileUuid)
        if (!file.isFile) throw IllegalStateException("配置文件不存在")
        // loadMap 对非 map 根抛错（C-07）：坏配置记为解析失败，
        // 不再当「无节点」静默放行。
        val root = YamlCodec.loadMap(file.readText())
        val proxies = proxyList(root["proxies"], "proxies").toMutableList()
        val providers = root["proxy-providers"]
        if (providers != null) {
            val providerMap = providers as? Map<*, *>
                ?: throw IllegalStateException("proxy-providers 不是 map，配置格式异常")
            for ((_, providerValue) in providerMap) {
                val provider = asStringKeyedMap(providerValue) ?: continue
                proxies += proxyList(provider["payload"], "proxy-providers.payload")
                val path = scalarString(provider["path"])?.trim().orEmpty()
                if (path.isNotEmpty()) {
                    proxies += readProviderFile(profileDir(filesDir, profileUuid), path)
                }
            }
        }
        return proxies
    }

    /**
     * 读 provider 的本地缓存文件。只允许 profile 目录内的相对/绝对
     * 路径（canonical 校验防 `../` 穿越读任意文件）；文件不存在或
     * 读不出时返回空（provider 尚未下载是正常状态，不算配置损坏）。
     * 文件根可以是含 proxies/payload 的 map，也可以是节点列表本身。
     */
    private fun readProviderFile(dir: File, path: String): List<Map<String, Any?>> {
        val candidate = if (File(path).isAbsolute) File(path) else dir.resolve(path)
        val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return emptyList()
        val canonicalFile =
            runCatching { candidate.canonicalFile }.getOrNull() ?: return emptyList()
        if (!canonicalFile.path.startsWith(canonicalDir.path + File.separator)) {
            return emptyList()
        }
        if (!canonicalFile.isFile) return emptyList()
        val loaded = runCatching { YamlCodec.loadValue(canonicalFile.readText()) }
            .getOrNull() ?: return emptyList()
        return when (loaded) {
            is Map<*, *> -> {
                val root = asStringKeyedMap(loaded).orEmpty()
                runCatching {
                    proxyList(root["proxies"], "proxies") +
                        proxyList(root["payload"], "payload")
                }.getOrDefault(emptyList())
            }
            is List<*> -> loaded.mapNotNull { asStringKeyedMap(it) }
            else -> emptyList()
        }
    }

    fun scan(filesDir: File, profiles: List<ProfileRef>): Scan {
        val candidates = mutableListOf<ChainGroupLogic.Candidate>()
        val errors = mutableMapOf<String, String>()
        val duplicates = mutableMapOf<String, Set<String>>()
        for (profile in profiles) {
            val proxies = try {
                readProxies(filesDir, profile.uuid)
            } catch (e: Exception) {
                errors[profile.uuid] = e.message?.take(80) ?: "读取失败"
                continue
            }
            val duplicateNames = duplicateNodeNamesOf(proxies)
            if (duplicateNames.isNotEmpty()) duplicates[profile.uuid] = duplicateNames
            // 同名多份：候选只留一份供选择器显示（key 唯一），但
            // hasDialerProxy 取「任一为真」保守拦截，且 duplicateNames
            // 已记录，创建后 invalidReason/readNodeDef 会 fail-closed。
            val byName = proxies.groupBy { scalarString(it["name"]).orEmpty() }
            for ((name, defs) in byName) {
                if (name.isBlank()) continue
                val first = defs.first()
                val type = scalarString(first["type"])?.trim().orEmpty()
                if (type.isBlank()) continue
                if (type.lowercase() in ChainGroupLogic.BUILTIN_TYPES) continue
                if (name in ChainGroupLogic.RESERVED_NODE_NAMES) continue
                val hasDialerProxy = defs.any {
                    scalarString(it["dialer-proxy"])?.trim().orEmpty().isNotEmpty()
                }
                candidates += ChainGroupLogic.Candidate(
                    // name 原样保留不 trim（C-13）。
                    name = name,
                    type = type,
                    profileUuid = profile.uuid,
                    profileName = profile.name,
                    hasDialerProxy = hasDialerProxy,
                    server = scalarString(first["server"])?.trim().orEmpty(),
                )
            }
        }
        return Scan(
            candidates = candidates.distinctBy { it.key },
            profileNames = profiles.associate { it.uuid to it.name },
            profileErrors = errors,
            duplicateNodeNames = duplicates,
        )
    }

    /** 同名且定义不完全相同的节点名（完全相同的重复定义不算冲突）。 */
    private fun duplicateNodeNamesOf(proxies: List<Map<String, Any?>>): Set<String> =
        proxies
            .groupBy { scalarString(it["name"]).orEmpty() }
            .filter { (name, defs) -> name.isNotBlank() && defs.distinct().size > 1 }
            .keys

    /** 按来源配置+节点名现读完整节点定义（编译注入克隆用）。 */
    fun readNodeDef(filesDir: File, profileUuid: String, nodeName: String): NodeDefResult {
        val proxies = runCatching { readProxies(filesDir, profileUuid) }
            .getOrElse { e ->
                return NodeDefResult.Missing(e.message?.take(80) ?: "来源配置读取失败")
            }
        // 先精确匹配（节点名含首尾空格时也命中原名）。
        val exact = proxies.filter { scalarString(it["name"]) == nodeName }
        val matches = exact.ifEmpty {
            // 兼容旧存量：旧版本入库时 trim 过节点名，存量链的
            // entryName/exitName 可能已被 trim。精确 miss 时退回
            // trim 等价匹配，但仅当结果唯一确定时才用，多义判失效。
            proxies.filter {
                scalarString(it["name"])?.trim() == nodeName.trim()
            }
        }
        if (matches.isEmpty()) {
            return NodeDefResult.Missing("节点「$nodeName」不在来源配置里")
        }
        val distinctDefs = matches.distinct()
        if (distinctDefs.size > 1) {
            // C-13：同名不同凭据只取第一份会出口串号，宁可失效走 REJECT。
            return NodeDefResult.Missing(
                "节点「$nodeName」在来源配置里有同名多份不同定义，" +
                    "无法确定克隆哪一份",
            )
        }
        return NodeDefResult.Found(distinctDefs.first())
    }
}

/**
 * 全局存储：`chain-groups.json` 放 app files 目录，UI 进程与 runtime
 * 编译进程读同一份（与 AppBindingStore 同一口径）。
 *
 * C-14：唯一 tmp 名 + fsync + 原子 rename（旧固定 tmp 跨进程同写互踩，
 * rename 失败回退截断写、崩溃即损坏）；进程内锁 + 跨进程文件锁串行化
 * 读-改-写；损坏时日志 + 原文件留底备份 + 拒绝覆盖写（旧实现损坏即
 * 空表且下一次保存把空表写实，链式组整表永久丢失）。
 * [load] 损坏时仍返回空表保持 API 兼容，但 [hasCorruptPayload] 为
 * true，UI/runtime 应据此提示/fail-closed，而不是当作「没有链式组」。
 */
object ChainGroupStore {
    const val FILE_NAME = "chain-groups.json"

    /** 损坏原文件的备份名：损坏时先把原内容原样留底，绝不直接覆盖。 */
    const val CORRUPT_BACKUP_FILE_NAME = "chain-groups.json.corrupt.bak"

    private const val LOCK_FILE_NAME = "$FILE_NAME.lock"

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

    /** 进程内锁；跨进程靠 [withStoreLock] 的文件锁（UI 与 runtime 两进程同写）。 */
    private val processLock = Any()

    private sealed interface ReadResult {
        data object Missing : ReadResult
        data class Ok(val payload: Payload) : ReadResult
        data class Corrupt(val error: Throwable) : ReadResult
    }

    fun load(filesDir: File): List<ChainGroup> =
        withStoreLock(filesDir, createDir = false) {
            when (val result = readResultLocked(filesDir)) {
                is ReadResult.Ok ->
                    sanitize(
                        result.payload.chains.map {
                            ChainGroup(
                                id = it.id.trim(),
                                // 组名/入口/出口名原样保留不 trim（C-13）：
                                // 带首尾空格的合法节点名 trim 后按名查找必 miss。
                                name = it.name,
                                entryName = it.entryName,
                                exitName = it.exitName,
                                entryProfileUuid = it.entryProfileUuid.trim(),
                                entryProfileName = it.entryProfileName,
                                exitProfileUuid = it.exitProfileUuid.trim(),
                                exitProfileName = it.exitProfileName,
                                enabled = it.enabled,
                                createdAt = it.createdAt,
                            )
                        },
                    )
                // Missing 是真空；Corrupt 也返回空表保持 API 兼容，但已
                // 打日志+留底备份，调用方必须用 hasCorruptPayload 区分。
                ReadResult.Missing, is ReadResult.Corrupt -> emptyList()
            }
        }

    /** 文件是否存在但已损坏（读不出/解析失败）。true 时 load() 的空表不可信。 */
    fun hasCorruptPayload(filesDir: File): Boolean =
        withStoreLock(filesDir, createDir = false) {
            readResultLocked(filesDir) is ReadResult.Corrupt
        }

    /**
     * 保存；原文件损坏时拒绝覆盖并返回 false，写入失败同样返回 false。
     * 旧签名返回 Unit，改 Boolean 后忽略返回值的旧调用点仍可编译，
     * 但 UI 应据此提示保存失败（否则 reload 后链式组「建了又消失」）。
     */
    fun save(filesDir: File, chains: List<ChainGroup>): Boolean =
        withStoreLock(filesDir, createDir = true) {
            if (readResultLocked(filesDir) is ReadResult.Corrupt) {
                Timber.e("ChainGroupStore: refusing to overwrite corrupt $FILE_NAME")
                return@withStoreLock false
            }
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
            writeAtomicallyLocked(
                filesDir,
                FILE_NAME,
                json.encodeToString(Payload.serializer(), payload)
                    .toByteArray(Charsets.UTF_8),
            )
        }

    /**
     * 用户确认放弃损坏文件后的恢复入口（供 UI 在提示后调用）：先备份再
     * 删除原文件，此后 store 回到真空状态可正常写入。文件未损坏时不做
     * 任何事并返回 false。
     */
    fun discardCorruptPayload(filesDir: File): Boolean =
        withStoreLock(filesDir, createDir = false) {
            if (readResultLocked(filesDir) !is ReadResult.Corrupt) {
                return@withStoreLock false
            }
            backupCorruptFileLocked(filesDir)
            val deleted =
                runCatching { filesDir.resolve(FILE_NAME).delete() }.getOrDefault(false)
            if (deleted) Timber.w("ChainGroupStore: corrupt payload discarded after backup")
            deleted
        }

    /** 调用方必须已持有 [withStoreLock]。 */
    private fun readResultLocked(filesDir: File): ReadResult {
        val file = filesDir.resolve(FILE_NAME)
        if (!file.isFile) return ReadResult.Missing
        return runCatching {
                ReadResult.Ok(json.decodeFromString(Payload.serializer(), file.readText()))
            }
            .getOrElse { error ->
                Timber.e(error, "ChainGroupStore: $FILE_NAME unreadable/corrupt")
                backupCorruptFileLocked(filesDir)
                ReadResult.Corrupt(error)
            }
    }

    /** 把损坏原文件原样备份一份（内容未变不重复写）；失败只记日志，不动原文件。 */
    private fun backupCorruptFileLocked(filesDir: File) {
        runCatching {
            val source = filesDir.resolve(FILE_NAME)
            if (!source.isFile) return
            val backup = filesDir.resolve(CORRUPT_BACKUP_FILE_NAME)
            val bytes = source.readBytes()
            if (backup.isFile && backup.readBytes().contentEquals(bytes)) return
            if (writeAtomicallyLocked(filesDir, CORRUPT_BACKUP_FILE_NAME, bytes)) {
                Timber.e("ChainGroupStore: corrupt payload backed up to ${backup.name}")
            }
        }.onFailure { error ->
            Timber.e(error, "ChainGroupStore: failed to back up corrupt payload")
        }
    }

    /**
     * 丢掉残缺条目；同 id/同名只留最后一条。入口出口按 key 判同。
     * C-11：成员名含链 id 后正常不会撞；手工改文件构造出成员名冲突时
     * 只留最后一条并打日志，避免注入时两条链成员串名、自检张冠李戴。
     */
    private fun sanitize(chains: List<ChainGroup>): List<ChainGroup> {
        val deduped = chains
            .filter {
                it.id.isNotBlank() && it.name.isNotBlank() &&
                    it.entryName.isNotBlank() && it.exitName.isNotBlank() &&
                    it.entryKey != it.exitKey
            }
            .associateBy { it.id.trim() }
            .values
            .associateBy { it.name }
            .values
        val seenMemberNames = mutableSetOf<String>()
        val kept = mutableListOf<ChainGroup>()
        // 倒序遍历实现「冲突时留最后一条」，再翻回原序。
        for (chain in deduped.reversed()) {
            if (chain.memberNames.any { it in seenMemberNames }) {
                Timber.w(
                    "ChainGroupStore: dropping chain ${chain.id} " +
                        "with colliding member names ${chain.memberNames}",
                )
                continue
            }
            seenMemberNames += chain.memberNames
            kept += chain
        }
        return kept.reversed().sortedBy { it.createdAt }
    }

    /**
     * C-14 原子写：唯一 tmp 名 + 写后 fsync + 原子 rename。rename 失败
     * 不再回退 `target.writeText`（先截断再写，崩溃即损坏），报错
     * 返回 false、原文件保持完好。
     */
    private fun writeAtomicallyLocked(dir: File, fileName: String, bytes: ByteArray): Boolean {
        var tmp: File? = null
        return try {
            dir.mkdirs()
            val created = File.createTempFile("$fileName.", ".tmp", dir)
            tmp = created
            FileOutputStream(created).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            val target = dir.resolve(fileName)
            try {
                Files.move(
                    created.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(
                    created.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            syncDirectoryQuietly(dir)
            true
        } catch (e: Exception) {
            Timber.e(e, "ChainGroupStore: failed to write $fileName atomically")
            false
        } finally {
            tmp?.let { if (it.exists()) it.delete() }
        }
    }

    private fun syncDirectoryQuietly(dir: File) {
        // rename 后 fsync 目录，断电时目录项才落盘；部分文件系统不支持，忽略。
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use {
                it.force(true)
            }
        }
    }

    /**
     * 进程内 synchronized + 跨进程文件锁。文件锁拿不到（超时/不支持）时
     * 记日志后继续：原子 rename 仍保证不写坏文件，只是退化为
     * last-writer-wins，好过链式组整表不可用。
     */
    private fun <T> withStoreLock(dir: File, createDir: Boolean, block: () -> T): T =
        synchronized(processLock) {
            var lockFile: RandomAccessFile? = null
            var fileLock: FileLock? = null
            try {
                runCatching {
                    // 只读路径不创建目录，避免 load 把已删目录复活成空目录。
                    if (createDir) dir.mkdirs()
                    if (!dir.isDirectory) return@runCatching
                    val raf = RandomAccessFile(dir.resolve(LOCK_FILE_NAME), "rw")
                    lockFile = raf
                    fileLock = acquireFileLock(raf)
                }.onFailure { error ->
                    Timber.w(
                        error,
                        "ChainGroupStore: file lock unavailable, " +
                            "falling back to in-process lock only",
                    )
                }
                block()
            } finally {
                runCatching { fileLock?.release() }
                runCatching { lockFile?.close() }
            }
        }

    private fun acquireFileLock(raf: RandomAccessFile): FileLock? {
        val deadline = System.currentTimeMillis() + LOCK_TIMEOUT_MS
        while (true) {
            try {
                raf.channel.tryLock()?.let { return it }
            } catch (e: OverlappingFileLockException) {
                // 同进程另一 channel 已持有（不应发生，processLock 已串行化）。
                return null
            }
            if (System.currentTimeMillis() >= deadline) {
                Timber.w(
                    "ChainGroupStore: file lock timeout after ${LOCK_TIMEOUT_MS}ms, " +
                        "proceeding without cross-process lock",
                )
                return null
            }
            Thread.sleep(LOCK_RETRY_MS)
        }
    }

    private const val LOCK_TIMEOUT_MS = 3_000L
    private const val LOCK_RETRY_MS = 50L
}
