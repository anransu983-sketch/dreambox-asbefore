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
 * 做法照抄 QuickRulesStore（data/.../QuickRulesStore.kt）：
 * 一份固定 id 的覆写 + rules-start 置顶 + 首次创建时绑到当前活动配置 +
 * 改完 reapplyActiveProfileIfUsingOverride()。
 *
 * 不给每个模块各建一份覆写：多份覆写的叠加顺序和绑定管理都比一份聚合难验证，
 * v1 先求开关当场生效、删得干净。
 */
class ModuleOverrideBridge(
    private val configRepo: OverrideConfigRepository,
    private val bindingReader: ProfileBindingReader,
    private val applier: OverrideApplier,
    private val queryActiveProfile: suspend () -> Profile?,
) {
    /**
     * 按当前已启用模块重算聚合覆写并重应用。
     * enabled 为空时删掉聚合覆写（如果存在）并重应用，等于全部停用。
     */
    suspend fun syncEnabled(enabled: List<ModuleDef>) {
        val now = System.currentTimeMillis()
        val existing = configRepo.getById(AGGREGATE_ID)
        if (enabled.isEmpty()) {
            if (existing != null) {
                configRepo.delete(AGGREGATE_ID)
                applier.reapplyActiveProfileOverride()
            }
            return
        }
        val content = renderContent(enabled)
        val config = (existing ?: OverrideConfig(
            id = AGGREGATE_ID,
            name = "模块市场",
            description = "已启用的轻模块聚合规则，排在配置自带规则之前",
            contentType = OverrideContentType.Yaml,
            content = content,
            createdAt = now,
            updatedAt = now,
        )).copy(content = content, updatedAt = now)
        configRepo.save(config)
        // 绑定每次都确保：聚合覆写首次创建时绑的是当时的活动配置，
        // 之后切了配置再启用模块，覆写不在新配置的链里就会静默不生效
        // （2026-12-14 YouTube MITM 连接 0 实测）。
        queryActiveProfile()?.let { profile ->
            val binding = bindingReader.getBinding(profile.uuid.toString())
            val updated = (binding ?: ProfileBinding.disabled(profile.uuid.toString()))
                .addOverride(AGGREGATE_ID)
            if (updated != binding) {
                bindingReader.setBinding(updated)
            }
        }
        applier.reapplyActiveProfileIfUsingOverride(AGGREGATE_ID)
    }

    /** 自检：聚合覆写在不在、内容有没有 MITM 路由、绑没绑到当前活动配置。 */
    suspend fun selfCheck(): String {
        val existing = configRepo.getById(AGGREGATE_ID)
        val profile = queryActiveProfile()
        val binding = profile?.let { bindingReader.getBinding(it.uuid.toString()) }
        return buildString {
            append("聚合覆写：").append(if (existing != null) "存在" else "不存在").append("\n")
            append("含 MITM 路由：")
                .append(if (existing?.content?.contains("dreambox-mitm") == true) "是" else "否")
                .append("\n")
            append("活动配置：").append(profile?.name ?: "无").append("\n")
            append("已绑定：")
                .append(if (binding?.overrideIds?.contains(AGGREGATE_ID) == true) "是" else "否")
                .append("\n")
            append("绑定链：").append(binding?.overrideIds?.joinToString(",") ?: "无")
        }
    }

    private fun renderContent(enabled: List<ModuleDef>): String {
        val sb = StringBuilder()
        sb.append("# 梦盒模块市场聚合规则（rules-start = 排在配置规则之前）\n")
        sb.append("# 已启用：")
        sb.append(enabled.joinToString("、") { "${it.name} v${it.version}" })
        sb.append("\n")
        // 远程规则源：必须用 rule-providers-merge 并入订阅自带 provider 表。
        // 裸 rule-providers 在覆写语义里是 Replace，会整表冲掉订阅的 provider
        // （Rust compiler/patch/keys.rs + document.rs 实证）。
        // provider 名加模块命名空间前缀，两个模块都叫 ads 也不会互相覆盖；
        // path 省略，编译层按 URL 哈希自动生成并校验。
        val withProviders = enabled.filter { it.ruleProviders.isNotEmpty() }
        if (withProviders.isNotEmpty()) {
            sb.append("rule-providers-merge:\n")
            for (def in withProviders) {
                for ((providerName, provider) in def.ruleProviders) {
                    sb.append("  ").append(yamlDoubleQuoted(providerNamespace(def.id) + providerName)).append(":\n")
                    sb.append("    type: ").append(yamlDoubleQuoted(provider.type)).append("\n")
                    sb.append("    url: ").append(yamlDoubleQuoted(provider.url)).append("\n")
                    sb.append("    behavior: ").append(yamlDoubleQuoted(provider.behavior)).append("\n")
                    sb.append("    format: ").append(yamlDoubleQuoted(provider.format)).append("\n")
                    sb.append("    interval: ").append(provider.interval).append("\n")
                }
            }
        }
        // MITM 路由：有脚本的模块把声明域名送进本机拦截代理（18099），
        // 引擎解密跑完脚本后经专用 socks 入站（18098）回 mihomo，
        // IN-NAME 规则让回程流量走 GLOBAL 出口组而不是再进拦截代理成环。
        // UDP/443（QUIC）对这些域名直接 REJECT，逼客户端回落 TCP 才能解密。
        val mitmHosts = enabled
            .filter { it.scriptings.isNotEmpty() }
            .flatMap { it.mitmIncludes }
            .distinct()
        if (mitmHosts.isNotEmpty()) {
            sb.append("proxies-merge:\n")
            sb.append("  - name: ").append(yamlDoubleQuoted(MitmManager.PROXY_NAME)).append("\n")
            sb.append("    type: \"http\"\n")
            sb.append("    server: \"127.0.0.1\"\n")
            sb.append("    port: ").append(MitmManager.PROXY_PORT).append("\n")
            sb.append("listeners-start:\n")
            sb.append("  - name: ").append(yamlDoubleQuoted(MitmManager.UPSTREAM_NAME)).append("\n")
            sb.append("    type: \"socks\"\n")
            sb.append("    port: ").append(MitmManager.UPSTREAM_PORT).append("\n")
            sb.append("    listen: \"127.0.0.1\"\n")
            sb.append("    udp: false\n")
            // 回程出口组：只含真实出口、不含 dreambox-mitm 本身，
            // 避免 GLOBAL 里恰好选中 dreambox-mitm 时形成自环。
            sb.append("proxy-groups-merge:\n")
            sb.append("  - name: \"dreambox-mitm-out\"\n")
            sb.append("    type: \"select\"\n")
            sb.append("    include-all: true\n")
            sb.append("    exclude-filter: \"^dreambox-mitm$\"\n")
            // TUN 下 DOMAIN 规则靠嗅探 SNI 才有域名可匹配（非 fake-ip 时），
            // 开嗅探并把 MITM 域名列入 force-domain。
            sb.append("sniffer:\n")
            sb.append("  enable: true\n")
            sb.append("  force-dns-mapping: true\n")
            sb.append("  parse-pure-ip: true\n")
            sb.append("  sniff:\n")
            sb.append("    TLS:\n")
            sb.append("      ports: [443]\n")
            sb.append("    HTTP:\n")
            sb.append("      ports: [80]\n")
            sb.append("  force-domain:\n")
            for (host in mitmHosts) {
                val domain = if (host.startsWith("*.")) "+." + host.removePrefix("*.") else host
                sb.append("    - ").append(yamlDoubleQuoted(domain)).append("\n")
            }
        }
        sb.append("rules-start:\n")
        if (mitmHosts.isNotEmpty()) {
            sb.append("  - ")
                .append(yamlDoubleQuoted("IN-NAME,${MitmManager.UPSTREAM_NAME},dreambox-mitm-out"))
                .append("\n")
            for (host in mitmHosts) {
                val (kind, domain) = if (host.startsWith("*.")) {
                    "DOMAIN-SUFFIX" to host.removePrefix("*.")
                } else {
                    "DOMAIN" to host
                }
                sb.append("  - ")
                    .append(yamlDoubleQuoted("AND,(($kind,$domain),(NETWORK,UDP)),REJECT"))
                    .append("\n")
                sb.append("  - ")
                    .append(yamlDoubleQuoted("$kind,$domain,${MitmManager.PROXY_NAME}"))
                    .append("\n")
            }
        }
        val seen = LinkedHashSet<String>()
        for (def in enabled) {
            for (rule in def.rules) {
                val rendered = namespaceRuleLine(def.id, rule)
                // 去重键用命名空间改写后的行：两个模块各声明同名 provider
                // 但内容不同时，改写后是两条不同规则，都得保留。
                if (seen.add(rendered)) {
                    sb.append("  - ").append(yamlDoubleQuoted(rendered)).append("\n")
                }
            }
        }
        return sb.toString()
    }

    companion object {
        const val AGGREGATE_ID = "dreambox-modules"

        fun providerNamespace(moduleId: String): String = "mod_${moduleId}_"

        /** RULE-SET 行第二段换成带命名空间的 provider 名，其余行原样。 */
        fun namespaceRuleLine(moduleId: String, rule: String): String {
            val parts = rule.split(",")
            if (parts.size < 3 || parts[0].trim().uppercase() != "RULE-SET") return rule
            val renamed = parts.toMutableList()
            renamed[1] = providerNamespace(moduleId) + parts[1].trim()
            return renamed.joinToString(",")
        }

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
