package com.suanran.dreambox.feature.settings.presentation.module

import com.suanran.dreambox.core.contract.OverrideApplier
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.contract.ProfileBindingReader
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.profile.ProfileBinding

/**
 * 轻模块 ↔ 流量规则的桥：已启用的模块聚合成一份覆写。
 *
 * 本轮修复要点：
 * - A-04：模块开关是全局语义，聚合覆写绑到**全部配置**（不再只绑同步当刻的
 *   活动配置），切配置/重启后路由都在链里；全部禁用时从全部配置解绑（A-28）。
 * - A-05：重应用返回值不再丢弃——有活动配置且重应用失败直接抛错，
 *   调用方回滚开关，不再假成功。无活动配置时绑定照做、重应用跳过并在
 *   返回值里标明（SyncResult.reapplied=false），不冒充已生效。
 * - A-09：聚合覆写钉在绑定链尾：后置覆写的 rules-start 前插不到 MITM 规则
 *   之前，同名 proxies/proxy-groups 去重保留最后一份也保住 dreambox-mitm。
 * - A-28：聚合覆写是系统托管内容，每次同步强制 name/description/contentType，
 *   用户在覆写页改类型/改内容不会让它静默失效（覆写页侧已隐藏该条目）。
 */
class ModuleOverrideBridge(
    private val configRepo: OverrideConfigRepository,
    private val bindingReader: ProfileBindingReader,
    private val applier: OverrideApplier,
    private val queryActiveProfile: suspend () -> Profile?,
    private val queryAllProfiles: suspend () -> List<Profile> = { emptyList() },
    /**
     * 18098/18099 回环认证凭据来源（MitmManager.credentials）。
     * 必填且无默认值：渲染 MITM 路由时取不到凭据就抛错让调用方回滚，
     * 绝不生成无认证的 dreambox-mitm 出站/入站。
     */
    private val mitmCredentials: () -> Pair<String, String>,
) {
    /** 同步结果：reapplied=false 表示无活动配置、规则已落盘绑定但尚未进核心。 */
    data class SyncResult(val reapplied: Boolean, val boundProfiles: Int)

    /**
     * 按当前已启用模块重算聚合覆写并重应用。
     * enabled 为空时删掉聚合覆写、从全部配置解绑并重应用，等于全部停用。
     * 失败抛异常，调用方负责回滚开关/文件（A-06）。
     */
    suspend fun syncEnabled(enabled: List<ModuleDef>): SyncResult {
        val now = System.currentTimeMillis()
        val existing = configRepo.getById(AGGREGATE_ID)
        if (enabled.isEmpty()) {
            var bound = 0
            for (profile in allProfiles()) {
                val binding = bindingReader.getBinding(profile.uuid.toString()) ?: continue
                if (AGGREGATE_ID in binding.overrideIds) {
                    bindingReader.setBinding(binding.removeOverride(AGGREGATE_ID))
                    bound++
                }
            }
            if (existing != null) {
                check(configRepo.delete(AGGREGATE_ID)) { "删除聚合覆写失败" }
            }
            val active = queryActiveProfile()
            if (active == null) return SyncResult(reapplied = false, boundProfiles = bound)
            check(applier.reapplyActiveProfileOverride()) {
                "模块已全部关闭，但重应用当前配置失败，旧规则可能仍在核心里"
            }
            return SyncResult(reapplied = true, boundProfiles = bound)
        }
        val content = renderContent(enabled)
        val config = OverrideConfig(
            id = AGGREGATE_ID,
            name = "模块市场",
            description = "已启用的轻模块聚合规则，排在配置自带规则之前（系统托管，勿手动编辑）",
            contentType = OverrideContentType.Yaml,
            content = content,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
        configRepo.save(config)
        // A-04/A-09：绑全部配置并钉链尾。
        var bound = 0
        for (profile in allProfiles()) {
            val binding = bindingReader.getBinding(profile.uuid.toString())
                ?: ProfileBinding.disabled(profile.uuid.toString())
            val pinned = binding.copy(
                overrideIds = binding.overrideIds.filter { it != AGGREGATE_ID } + AGGREGATE_ID,
            )
            if (pinned != binding) bindingReader.setBinding(pinned)
            bound++
        }
        val active = queryActiveProfile()
            ?: return SyncResult(reapplied = false, boundProfiles = bound)
        check(applier.reapplyActiveProfileIfUsingOverride(AGGREGATE_ID)) {
            "聚合覆写重应用失败，模块规则未进核心"
        }
        return SyncResult(reapplied = true, boundProfiles = bound)
    }

    private suspend fun allProfiles(): List<Profile> {
        val all = runCatching { queryAllProfiles() }.getOrDefault(emptyList())
        if (all.isNotEmpty()) return all
        return listOfNotNull(queryActiveProfile())
    }

    /** 自检：聚合覆写在不在、内容有没有 MITM 路由、绑没绑到当前活动配置及链位置。 */
    suspend fun selfCheck(): String {
        val existing = configRepo.getById(AGGREGATE_ID)
        val profile = queryActiveProfile()
        val binding = profile?.let { bindingReader.getBinding(it.uuid.toString()) }
        val chain = binding?.overrideIds ?: emptyList()
        return buildString {
            append("聚合覆写：").append(if (existing != null) "存在" else "不存在").append("\n")
            append("含 MITM 路由：")
                .append(if (existing?.content?.contains("dreambox-mitm") == true) "是" else "否")
                .append("\n")
            // 升级前生成的存量聚合覆写没有认证字段：引擎已要求认证时
            // MITM 流量会被 407 拒（fail-closed），拨动一次模块开关
            // 重同步即带凭据，这里明示而不是让用户对着连接 0 猜。
            val existingContent = existing?.content.orEmpty()
            val hasAuth = existingContent.contains("username:") &&
                existingContent.contains("users:")
            append("含 MITM 回环认证：")
                .append(
                    when {
                        existing == null -> "无聚合覆写"
                        hasAuth -> "是"
                        else -> "否（旧覆写，拨动一次模块开关重同步）"
                    },
                )
                .append("\n")
            append("活动配置：").append(profile?.name ?: "无").append("\n")
            append("已绑定：")
                .append(if (AGGREGATE_ID in chain) "是" else "否")
                .append("\n")
            append("链位置：")
                .append(
                    when {
                        AGGREGATE_ID !in chain -> "未绑定"
                        chain.lastOrNull() == AGGREGATE_ID -> "链尾（正确）"
                        else -> "非链尾（后置覆写可能抢先，拨动一次模块开关可修复）"
                    },
                )
                .append("\n")
            append("绑定链：").append(chain.joinToString(",").ifEmpty { "无" })
        }
    }

    private fun renderContent(enabled: List<ModuleDef>): String {
        val sb = StringBuilder()
        sb.append("# 梦盒模块市场聚合规则（rules-start = 排在配置规则之前）\n")
        // 导出面明示：含 MITM 路由时本文件带本机回环认证凭据明文，
        // 不要分享/导出这份内容；泄露后删 mitm-auth.txt 并重同步轮换。
        sb.append("# 注意：含本机 MITM 回环认证凭据，勿分享此覆写内容\n")
        // A-03：注释行净化（parse 层已拒绝控制字符，这里再兜一层，绝不裸拼换行）。
        sb.append("# 已启用：")
        sb.append(
            enabled.joinToString("、") {
                "${commentSafe(it.name)} v${commentSafe(it.version)}"
            },
        )
        sb.append("\n")
        // 远程规则源：必须用 rule-providers-merge 并入订阅自带 provider 表。
        // provider 名带长度前缀的模块命名空间（A-11），拼接唯一不碰撞。
        val withProviders = enabled.filter { it.ruleProviders.isNotEmpty() }
        if (withProviders.isNotEmpty()) {
            sb.append("rule-providers-merge:\n")
            for (def in withProviders) {
                for ((providerName, provider) in def.ruleProviders) {
                    sb.append("  ")
                        .append(yamlDoubleQuoted(providerNamespace(def.id) + providerName))
                        .append(":\n")
                    sb.append("    type: ").append(yamlDoubleQuoted(provider.type)).append("\n")
                    sb.append("    url: ").append(yamlDoubleQuoted(provider.url)).append("\n")
                    sb.append("    behavior: ")
                        .append(yamlDoubleQuoted(provider.behavior)).append("\n")
                    sb.append("    format: ").append(yamlDoubleQuoted(provider.format)).append("\n")
                    sb.append("    interval: ").append(provider.interval).append("\n")
                }
            }
        }
        // MITM 路由：有脚本的模块把声明域名送进本机拦截代理（18099），
        // 引擎解密跑完脚本后经专用 socks 入站（18098）回 mihomo，
        // IN-NAME 规则让回程流量走 dreambox-mitm-out 出口组而不是再进拦截代理成环。
        // UDP/443（QUIC）对这些域名直接 REJECT，逼客户端回落 TCP 才能解密。
        // A-12：排除域名用 AND+NOT 逻辑规则表达，被排除域名不进代理、QUIC 不被 REJECT。
        data class MitmRoute(val host: String, val excludes: List<String>)
        val mitmRoutes = enabled
            .filter { it.scriptings.isNotEmpty() }
            .flatMap { def -> def.mitmIncludes.map { MitmRoute(it, def.mitmExcludes) } }
            .distinct()
        val mitmHosts = mitmRoutes.map { it.host }.distinct()
        val needsProxyGroup = enabled.any { def ->
            def.rules.any { rule ->
                rule.split(",").lastOrNull()?.trim()?.uppercase() == "PROXY" ||
                    rule.split(",").getOrNull(2)?.trim()?.uppercase() == "PROXY"
            }
        }
        if (mitmHosts.isNotEmpty() || needsProxyGroup) {
            if (mitmHosts.isNotEmpty()) {
                // 回环认证：Android 上任意本机应用都能连 127.0.0.1，
                // 18099/18098 无认证等于免费代理。同一对随机凭据
                // （MitmManager.credentials 持久化）写进出站与入站，
                // 引擎侧校验/出示见 mitm.rs。字段口径证据：http 出站
                // username/password 与手动节点表单 ManualNodeForm 的
                // HTTP 协议一致；socks 入站 users:[{username,password}]
                // 与探针监听 AppBindingOverride 的生成形状一致。
                // 待真机验：mihomo http 出站对 CONNECT 与明文 HTTP 是
                // 预先发 Proxy-Authorization 还是等 407 挑战后重试
                // （本仓无 mihomo 源码可证，引擎两种都接、失败 407
                // fail-closed，不静默放行）。
                val (authUsername, authPassword) = mitmCredentials()
                sb.append("proxies-merge:\n")
                sb.append("  - name: ").append(yamlDoubleQuoted(MitmManager.PROXY_NAME)).append("\n")
                sb.append("    type: \"http\"\n")
                sb.append("    server: \"127.0.0.1\"\n")
                sb.append("    port: ").append(MitmManager.PROXY_PORT).append("\n")
                sb.append("    username: ").append(yamlDoubleQuoted(authUsername)).append("\n")
                sb.append("    password: ").append(yamlDoubleQuoted(authPassword)).append("\n")
                // A-27：listeners 无同名去重语义，订阅若已有同名 listener 核心可能拒整份
                // 配置；名字已带 dreambox 前缀，碰撞概率低，暂保留（真机项）。
                sb.append("listeners-start:\n")
                sb.append("  - name: ")
                    .append(yamlDoubleQuoted(MitmManager.UPSTREAM_NAME)).append("\n")
                sb.append("    type: \"socks\"\n")
                sb.append("    port: ").append(MitmManager.UPSTREAM_PORT).append("\n")
                sb.append("    listen: \"127.0.0.1\"\n")
                sb.append("    udp: false\n")
                sb.append("    users:\n")
                sb.append("      - username: ").append(yamlDoubleQuoted(authUsername)).append("\n")
                sb.append("        password: ").append(yamlDoubleQuoted(authPassword)).append("\n")
            }
            // 出口组：只含真实出口、不含 dreambox-mitm 本身，避免自环。
            // A-13：模块规则的 PROXY 策略改写到本组，保证组一定存在，
            // 不再假设订阅里有名为 PROXY 的组。A-27：include-all 的初始选中
            // 由成员顺序决定、不跟随 GLOBAL 当前选择，覆写层无从表达，属真机/产品项。
            sb.append("proxy-groups-merge:\n")
            sb.append("  - name: \"dreambox-mitm-out\"\n")
            sb.append("    type: \"select\"\n")
            sb.append("    include-all: true\n")
            sb.append("    exclude-filter: \"^dreambox-mitm$\"\n")
            if (mitmHosts.isNotEmpty()) {
                // A-10：sniffer 子键用 -merge 追加语义，force-domain/ports 并入订阅
                // 原有名单而不是整表冲掉；标量 enable 等仍强制开启（MITM 前提）。
                // skip-domain 冲突：覆写补丁语言无“删单个条目”语义，
                // 不整表清空订阅的 skip 名单；force-domain 命中域名在 mihomo
                // 嗅探里优先于 skip 的实际表现列真机验证项。
                sb.append("sniffer:\n")
                sb.append("  enable: true\n")
                sb.append("  force-dns-mapping: true\n")
                sb.append("  parse-pure-ip: true\n")
                sb.append("  sniff:\n")
                sb.append("    TLS:\n")
                sb.append("      ports-merge: [443]\n")
                sb.append("    HTTP:\n")
                sb.append("      ports-merge: [80]\n")
                sb.append("  force-domain-merge:\n")
                for (host in mitmHosts) {
                    val domain =
                        if (host.startsWith("*.")) "+." + host.removePrefix("*.") else host
                    sb.append("    - ").append(yamlDoubleQuoted(domain)).append("\n")
                }
            }
        }
        sb.append("rules-start:\n")
        if (mitmRoutes.isNotEmpty()) {
            sb.append("  - ")
                .append(yamlDoubleQuoted("IN-NAME,${MitmManager.UPSTREAM_NAME},dreambox-mitm-out"))
                .append("\n")
            for (route in mitmRoutes) {
                val cond = hostCondition(route.host)
                val match = if (route.excludes.isEmpty()) {
                    cond
                } else {
                    val excludeOr = route.excludes.joinToString(",") { "(${hostCondition(it)})" }
                    "AND,(($cond),(NOT,((OR,($excludeOr)))))"
                }
                val udpRule = if (route.excludes.isEmpty()) {
                    "AND,(($cond),(NETWORK,UDP)),REJECT"
                } else {
                    "$match,REJECT".replace(
                        "AND,(($cond),",
                        "AND,(($cond),(NETWORK,UDP),",
                    )
                }
                sb.append("  - ").append(yamlDoubleQuoted(udpRule)).append("\n")
                val routeRule = if (route.excludes.isEmpty()) {
                    "$cond,${MitmManager.PROXY_NAME}"
                } else {
                    "$match,${MitmManager.PROXY_NAME}"
                }
                sb.append("  - ").append(yamlDoubleQuoted(routeRule)).append("\n")
            }
        }
        // A-26：冲突裁决按 enabled 顺序（安装顺序，先装优先）：
        // 同类型+同值不同策略只保留先到的一条，被丢弃的写进注释可查。
        val seen = LinkedHashSet<String>()
        val seenTargets = HashMap<String, String>()
        val droppedConflicts = mutableListOf<String>()
        for (def in enabled) {
            for (rule in def.rules) {
                val rendered = rewriteProxyStrategy(namespaceRuleLine(def.id, rule))
                if (!seen.add(rendered)) continue
                val conflictKey = ruleConflictKey(rendered)
                val previous = conflictKey?.let { seenTargets[it] }
                if (conflictKey != null && previous != null && previous != rendered) {
                    droppedConflicts += "${def.id}: $rendered（与先装模块冲突，已丢弃）"
                    continue
                }
                if (conflictKey != null) seenTargets[conflictKey] = rendered
                sb.append("  - ").append(yamlDoubleQuoted(rendered)).append("\n")
            }
        }
        for (dropped in droppedConflicts) {
            sb.append("# 规则冲突丢弃：").append(commentSafe(dropped)).append("\n")
        }
        return sb.toString()
    }

    private fun hostCondition(host: String): String =
        if (host.startsWith("*.")) {
            "DOMAIN-SUFFIX,${host.removePrefix("*.")}"
        } else {
            "DOMAIN,$host"
        }

    /** 冲突键：类型+值（策略不同才算冲突）；复合/正则类不参与裁决。 */
    private fun ruleConflictKey(rule: String): String? {
        val parts = rule.split(",")
        if (parts.size < 3) return null
        val type = parts[0].trim().uppercase()
        if (type in setOf("DOMAIN-REGEX", "URL-REGEX", "USER-AGENT", "PROCESS-NAME")) return null
        return "$type,${parts[1].trim().lowercase()}"
    }

    /** A-13：PROXY 策略改写到保证存在的 dreambox-mitm-out 组。 */
    private fun rewriteProxyStrategy(rule: String): String {
        val parts = rule.split(",").toMutableList()
        // 常规规则策略在第 3 段；值含逗号的正则类策略在末段。
        val type = parts.firstOrNull()?.trim()?.uppercase()
        val index = if (type in setOf("DOMAIN-REGEX", "URL-REGEX", "USER-AGENT", "PROCESS-NAME")) {
            parts.lastIndex
        } else {
            2
        }
        if (index in parts.indices && parts[index].trim().uppercase() == "PROXY") {
            parts[index] = "dreambox-mitm-out"
        }
        return parts.joinToString(",")
    }

    companion object {
        const val AGGREGATE_ID = "dreambox-modules"

        /**
         * A-11：长度前缀命名空间，拼接唯一：
         * 模块 a_b 的 provider c 与模块 a 的 provider b_c 不再同名。
         */
        fun providerNamespace(moduleId: String): String = "mod_${moduleId.length}_${moduleId}_"

        /** RULE-SET 行第二段换成带命名空间的 provider 名，其余行原样。 */
        fun namespaceRuleLine(moduleId: String, rule: String): String {
            val parts = rule.split(",")
            if (parts.size < 3 || parts[0].trim().uppercase() != "RULE-SET") return rule
            val renamed = parts.toMutableList()
            renamed[1] = providerNamespace(moduleId) + parts[1].trim()
            return renamed.joinToString(",")
        }

        /** 注释行净化：控制字符（含换行）一律换空格，防 YAML 注入（A-03）。 */
        fun commentSafe(value: String): String =
            value.map { if (it.code < 0x20 || it.code == 0x7F) ' ' else it }
                .joinToString("")
                .trim()

        /**
         * YAML 双引号标量转义。模块内容是外部输入，裸拼就是 YAML 注入；
         * 旧写法把引号直接删掉会弄坏 DOMAIN-REGEX 这类带引号/反斜杠的规则。
         */
        fun yamlDoubleQuoted(value: String): String {
            val sb = StringBuilder(value.length + 2)
            sb.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20 || ch.code == 0x7F) {
                            sb.append("\\x").append(ch.code.toString(16).padStart(2, '0'))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}
