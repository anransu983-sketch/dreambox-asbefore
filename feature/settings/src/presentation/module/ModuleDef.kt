package com.suanran.dreambox.feature.settings.presentation.module

import org.json.JSONArray
import org.json.JSONObject

/**
 * 轻模块（Loon 式 .plugin 的梦盒版）：一份 JSON 就是一个规则包。
 *
 * v2 支持纯规则 + 远程规则源：[rules] 里的每一行都是一条 mihomo 规则，
 * 策略只允许 DIRECT / REJECT 系列 / PROXY（学 Loon 的限制）；
 * [ruleProviders] 声明 mihomo rule-provider（http 拉取），规则行用
 * `RULE-SET,<provider名>,<策略>` 引用本模块自己声明的 provider。
 * v3 起支持 http-request/http-response 脚本 + MITM 名单（[scriptings] /
 * [mitmIncludes]），由 Rust MITM 引擎执行；参数表 [arguments] 的当前值
 * 存在 [argumentValues]，渲染脚本 argument 时做 {{{key}}} 占位替换。
 * 还不支持的（重写规则、cron 脚本等）在导入器层就报错，不静默丢弃，
 * 避免“装上了却没生效”的假成功。
 *
 * Surge 的 `RULE-SET,<url>,<策略>`（第二段是 URL）不在本 schema 内：
 * 那是 .sgmodule 导入器的活，它负责把 URL 转成 provider 定义 +
 * 改写规则行第二段为 provider 名，再喂给 [parse]。
 */
data class RuleProviderDef(
    /** 只认 http：file/inline 要带本地文件或内联 payload，模块场景用不上。 */
    val type: String = "http",
    val url: String,
    /** domain / ipcidr / classical。 */
    val behavior: String = "domain",
    /** 秒，mihomo 默认 86400。 */
    val interval: Int = 86400,
    /** yaml / text / mrs。 */
    val format: String = "yaml",
    // 故意不含 path：渲染时省略，Rust 编译层 patch_providers 按 URL
    // 哈希自动生成 providers/rules/<hash>.<ext> 并校验路径逃逸。
    // 也不含 proxy：模块不许指定拉取出口，避免借模块把拉取流量
    // 导去任意策略组。
) {
    fun toJson(): JSONObject = JSONObject()
        .put("type", type)
        .put("url", url)
        .put("behavior", behavior)
        .put("interval", interval)
        .put("format", format)
}

/** 面板脚本：Surge/Loon 式 $done({title, content}) 面板，boa 引擎执行。 */
data class PanelDef(
    val id: String,
    val title: String,
    /** 内联脚本，与 [scriptUrl] 二选一。 */
    val script: String = "",
    /** 远程脚本地址（https），运行时拉取。 */
    val scriptUrl: String = "",
    /** 传给脚本的 $argument（字符串形式）。 */
    val argument: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("script", script)
        .put("scriptUrl", scriptUrl)
        .put("argument", argument)
}

private val ARGUMENT_PLACEHOLDER = Regex("""\{\{\{([A-Za-z0-9_.-]+)\}\}\}""")

/** http-request / http-response 脚本：MITM 解密后在 boa 里跑。 */
data class ScriptingDef(
    val name: String,
    /** request / response */
    val phase: String,
    /** URL 正则（Rust regex 语法，(?i:...) 内联标志可用）。 */
    val match: String,
    val script: String = "",
    val scriptUrl: String = "",
    /** argument 模板，可含 {{{key}}} 占位，运行时按参数表替换。 */
    val argument: String = "",
    val binaryBody: Boolean = false,
    val bodyRequired: Boolean = false,
    val timeoutSecs: Int = 20,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("phase", phase)
        .put("match", match)
        .put("script", script)
        .put("scriptUrl", scriptUrl)
        .put("argument", argument)
        .put("binaryBody", binaryBody)
        .put("bodyRequired", bodyRequired)
        .put("timeoutSecs", timeoutSecs)
}

/** 参数表一项：导入模块的 compat_arguments / [Argument]。 */
data class ArgumentDef(
    val key: String,
    val name: String,
    val defaultValue: String = "",
    val options: List<String> = emptyList(),
    val description: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("key", key)
        .put("name", name)
        .put("defaultValue", defaultValue)
        .put("options", JSONArray(options))
        .put("description", description)
}

data class ModuleDef(
    val id: String,
    val name: String,
    val desc: String,
    val author: String,
    val homepage: String,
    val version: String,
    val category: String,
    /** 安装来源：市场填 ""，URL 安装填用户粘贴的地址。 */
    val sourceUrl: String,
    val rules: List<String>,
    /** provider 名 -> 定义。名字只在本模块内有效，渲染时加命名空间前缀。 */
    val ruleProviders: Map<String, RuleProviderDef> = emptyMap(),
    val panels: List<PanelDef> = emptyList(),
    val scriptings: List<ScriptingDef> = emptyList(),
    /** MITM 解密名单：*.example.com 或精确域名。 */
    val mitmIncludes: List<String> = emptyList(),
    val mitmExcludes: List<String> = emptyList(),
    val arguments: List<ArgumentDef> = emptyList(),
    /** 参数当前值（用户改过的），缺省用 ArgumentDef.defaultValue。 */
    val argumentValues: Map<String, String> = emptyMap(),
) {
    /** 参数 key -> 当前值（用户值优先，其次默认值）。 */
    fun resolvedArguments(): Map<String, String> =
        arguments.associate { it.key to (argumentValues[it.key] ?: it.defaultValue) }

    /** 把 argument 模板里的 {{{key}}} 换成参数当前值。 */
    fun renderArgument(template: String): String {
        if (!template.contains("{{{")) return template
        val values = resolvedArguments()
        return ARGUMENT_PLACEHOLDER.replace(template) { match ->
            values[match.groupValues[1]] ?: match.value
        }
    }


    fun toJson(): JSONObject {
        val providers = JSONObject()
        for ((providerName, def) in ruleProviders) {
            providers.put(providerName, def.toJson())
        }
        return JSONObject()
            .put("id", id)
            .put("name", name)
            .put("desc", desc)
            .put("author", author)
            .put("homepage", homepage)
            .put("version", version)
            .put("category", category)
            .put("kind", "rules")
            .put("sourceUrl", sourceUrl)
            .put("rules", JSONArray(rules))
            .put("ruleProviders", providers)
            .put("panels", JSONArray(panels.map { it.toJson() }))
            .put("scriptings", JSONArray(scriptings.map { it.toJson() }))
            .put("mitmIncludes", JSONArray(mitmIncludes))
            .put("mitmExcludes", JSONArray(mitmExcludes))
            .put("arguments", JSONArray(arguments.map { it.toJson() }))
            .put("argumentValues", JSONObject(argumentValues))
    }

    companion object {
        val ALLOWED_STRATEGIES = setOf(
            "DIRECT", "REJECT", "REJECT-DROP", "REJECT-IMG", "REJECT-DICT", "REJECT-ARRAY", "PROXY",
        )

        /** 允许的规则类型：AND/OR/NOT 这类复合规则不在内，写了就拒。 */
        val ALLOWED_TYPES = setOf(
            "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-REGEX",
            "IP-CIDR", "IP-CIDR6", "GEOIP", "IP-ASN",
            "SRC-PORT", "DST-PORT", "USER-AGENT", "URL-REGEX", "PROCESS-NAME",
            "RULE-SET",
        )

        private val ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]*$")
        private val PROVIDER_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]*$")
        private val ALLOWED_BEHAVIORS = setOf("domain", "ipcidr", "classical")
        private val ALLOWED_FORMATS = setOf("yaml", "text", "mrs")

        /** 校验一条规则行，返回 null 表示通过，否则返回原因。 */
        fun validateRule(line: String): String? {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
            val parts = trimmed.split(",")
            if (parts.size < 3) return "规则格式不对：$trimmed"
            val type = parts[0].trim().uppercase()
            if (type !in ALLOWED_TYPES) return "不支持的规则类型：${parts[0].trim()}"
            if (type == "RULE-SET") {
                val providerName = parts[1].trim()
                if (!providerName.matches(PROVIDER_NAME_REGEX)) {
                    return "RULE-SET 引用的 provider 名不合法（Surge 的 URL 形式需先经导入器转换）：$trimmed"
                }
                if (parts.size > 4) return "RULE-SET 规则段数不对：$trimmed"
                if (parts.size == 4 && parts[3].trim().lowercase() != "no-resolve") {
                    return "RULE-SET 只支持 no-resolve 附加参数：$trimmed"
                }
            }
            if (parts[2].trim().uppercase() !in ALLOWED_STRATEGIES) return "只允许 DIRECT / REJECT / PROXY 策略：$trimmed"
            return null
        }

        private fun parseRuleProviders(json: JSONObject): Map<String, RuleProviderDef> {
            json.optJSONArray("ruleProviders")?.let { arr ->
                require(arr.length() == 0) { "ruleProviders 旧数组形式只支持空，新格式是对象" }
                return emptyMap()
            }
            val obj = json.optJSONObject("ruleProviders") ?: return emptyMap()
            val result = LinkedHashMap<String, RuleProviderDef>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val providerName = keys.next()
                require(providerName.matches(PROVIDER_NAME_REGEX)) {
                    "ruleProviders 的 provider 名不合法：$providerName"
                }
                val item = obj.optJSONObject(providerName)
                    ?: throw IllegalArgumentException("ruleProviders.$providerName 必须是对象")
                val type = item.optString("type", "http").trim().lowercase()
                require(type == "http") { "ruleProviders.$providerName 只支持 type=http，不支持 $type" }
                val url = item.optString("url").trim()
                require(url.startsWith("https://") || url.startsWith("http://")) {
                    "ruleProviders.$providerName 的 url 必须是 http/https：$url"
                }
                require(url.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' }) {
                    "ruleProviders.$providerName 的 url 含非法字符：$url"
                }
                val behavior = item.optString("behavior", "domain").trim().lowercase()
                require(behavior in ALLOWED_BEHAVIORS) {
                    "ruleProviders.$providerName 的 behavior 只支持 domain/ipcidr/classical：$behavior"
                }
                val format = item.optString("format", "yaml").trim().lowercase()
                require(format in ALLOWED_FORMATS) {
                    "ruleProviders.$providerName 的 format 只支持 yaml/text/mrs：$format"
                }
                require(!(format == "mrs" && behavior == "classical")) {
                    "ruleProviders.$providerName 的 mrs 格式不支持 classical behavior"
                }
                val interval = item.optInt("interval", 86400)
                require(interval in 60..604800) {
                    "ruleProviders.$providerName 的 interval 须在 60..604800 秒：$interval"
                }
                result[providerName] = RuleProviderDef(
                    type = type,
                    url = url,
                    behavior = behavior,
                    interval = interval,
                    format = format,
                )
            }
            return result
        }

        private fun parsePanels(json: JSONObject): List<PanelDef> {
            val arr = json.optJSONArray("panels") ?: return emptyList()
            require(arr.length() <= 8) { "面板最多 8 个" }
            val result = mutableListOf<PanelDef>()
            val seenIds = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i)
                    ?: throw IllegalArgumentException("panels[$i] 必须是对象")
                val panelId = item.optString("id").trim()
                require(panelId.matches(ID_REGEX)) { "面板 id 不合法：$panelId" }
                require(seenIds.add(panelId)) { "面板 id 重复：$panelId" }
                val title = item.optString("title").trim()
                require(title.isNotEmpty()) { "面板 $panelId 缺少 title" }
                val script = item.optString("script")
                val scriptUrl = item.optString("scriptUrl").trim()
                require(script.isNotEmpty() xor scriptUrl.isNotEmpty()) {
                    "面板 $panelId 的 script 与 scriptUrl 必须二选一"
                }
                require(script.length <= 512 * 1024) { "面板 $panelId 脚本超过 512KB" }
                if (scriptUrl.isNotEmpty()) {
                    require(scriptUrl.startsWith("https://")) {
                        "面板 $panelId 的 scriptUrl 必须是 https：$scriptUrl"
                    }
                }
                result += PanelDef(
                    id = panelId,
                    title = title,
                    script = script,
                    scriptUrl = scriptUrl,
                    argument = item.optString("argument"),
                )
            }
            return result
        }

        private val HOSTNAME_REGEX =
            Regex("""^(\*\.)?[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+$""")

        private fun parseScriptings(json: JSONObject): List<ScriptingDef> {
            val arr = json.optJSONArray("scriptings") ?: return emptyList()
            require(arr.length() <= 32) { "脚本最多 32 条" }
            val result = mutableListOf<ScriptingDef>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i)
                    ?: throw IllegalArgumentException("scriptings[$i] 必须是对象")
                val name = item.optString("name").trim().ifBlank { "script-${i + 1}" }
                val phase = item.optString("phase").trim().lowercase()
                require(phase == "request" || phase == "response") {
                    "脚本 $name 的 phase 只支持 request/response：$phase"
                }
                val match = item.optString("match").trim()
                require(match.isNotEmpty()) { "脚本 $name 缺少 match 正则" }
                val script = item.optString("script")
                val scriptUrl = item.optString("scriptUrl").trim()
                require(script.isNotEmpty() xor scriptUrl.isNotEmpty()) {
                    "脚本 $name 的 script 与 scriptUrl 必须二选一"
                }
                require(script.length <= 1024 * 1024) { "脚本 $name 超过 1MB" }
                if (scriptUrl.isNotEmpty()) {
                    require(scriptUrl.startsWith("https://")) {
                        "脚本 $name 的 scriptUrl 必须是 https：$scriptUrl"
                    }
                }
                val timeoutSecs = item.optInt("timeoutSecs", 20)
                require(timeoutSecs in 1..60) { "脚本 $name 的 timeoutSecs 须在 1..60：$timeoutSecs" }
                result += ScriptingDef(
                    name = name,
                    phase = phase,
                    match = match,
                    script = script,
                    scriptUrl = scriptUrl,
                    argument = item.optString("argument"),
                    binaryBody = item.optBoolean("binaryBody", false),
                    bodyRequired = item.optBoolean("bodyRequired", false),
                    timeoutSecs = timeoutSecs,
                )
            }
            return result
        }

        private fun parseHostnames(json: JSONObject, key: String): List<String> {
            val arr = json.optJSONArray(key) ?: return emptyList()
            val result = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val host = arr.optString(i).trim().lowercase()
                if (host.isEmpty()) continue
                require(host.matches(HOSTNAME_REGEX)) { "$key 域名不合法：$host" }
                if (host !in result) result += host
            }
            return result
        }

        private fun parseArguments(json: JSONObject): List<ArgumentDef> {
            val arr = json.optJSONArray("arguments") ?: return emptyList()
            require(arr.length() <= 64) { "参数最多 64 个" }
            val result = mutableListOf<ArgumentDef>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i)
                    ?: throw IllegalArgumentException("arguments[$i] 必须是对象")
                val key = item.optString("key").trim()
                require(key.matches(Regex("""^[A-Za-z0-9_.-]+$"""))) { "参数 key 不合法：$key" }
                require(seen.add(key)) { "参数 key 重复：$key" }
                val optionsArr = item.optJSONArray("options")
                val options = if (optionsArr == null) {
                    emptyList()
                } else {
                    List(optionsArr.length()) { optionsArr.optString(it) }
                }
                result += ArgumentDef(
                    key = key,
                    name = item.optString("name").trim().ifBlank { key },
                    defaultValue = item.optString("defaultValue"),
                    options = options,
                    description = item.optString("description"),
                )
            }
            return result
        }

        private fun parseArgumentValues(json: JSONObject): Map<String, String> {
            val obj = json.optJSONObject("argumentValues") ?: return emptyMap()
            val result = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                result[key] = obj.optString(key)
            }
            return result
        }

        fun parse(json: JSONObject): ModuleDef {
            val id = json.optString("id").trim()
            require(id.matches(ID_REGEX)) { "模块 id 不合法：$id" }
            val name = json.optString("name").trim()
            require(name.isNotEmpty()) { "模块缺少 name" }
            val version = json.optString("version").trim()
            require(version.isNotEmpty()) { "模块缺少 version" }
            val kind = json.optString("kind", "rules").trim()
            require(kind == "rules") { "只支持 rules 模块，不支持 kind=$kind" }
            val ruleProviders = parseRuleProviders(json)
            val rules = mutableListOf<String>()
            val arr = json.optJSONArray("rules") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val line = arr.optString(i).trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                validateRule(line)?.let { throw IllegalArgumentException(it) }
                val parts = line.split(",")
                if (parts[0].trim().uppercase() == "RULE-SET") {
                    val providerName = parts[1].trim()
                    require(providerName in ruleProviders) {
                        "RULE-SET 引用的 provider 未在本模块 ruleProviders 中声明：$providerName"
                    }
                }
                rules += line
            }
            val panels = parsePanels(json)
            val scriptings = parseScriptings(json)
            val mitmIncludes = parseHostnames(json, "mitmIncludes")
            val mitmExcludes = parseHostnames(json, "mitmExcludes")
            require(scriptings.isEmpty() || mitmIncludes.isNotEmpty()) {
                "有 http 脚本但没声明 MITM 域名（mitmIncludes），脚本永远不会触发"
            }
            require(rules.isNotEmpty() || panels.isNotEmpty() || scriptings.isNotEmpty()) {
                "模块没有可用规则、面板也没有脚本"
            }
            val referenced = rules
                .map { it.split(",") }
                .filter { it[0].trim().uppercase() == "RULE-SET" }
                .map { it[1].trim() }
                .toSet()
            val unreferenced = ruleProviders.keys - referenced
            require(unreferenced.isEmpty()) {
                "ruleProviders 声明了未被 RULE-SET 引用的 provider：${unreferenced.joinToString(",")}"
            }
            return ModuleDef(
                id = id,
                name = name,
                desc = json.optString("desc"),
                author = json.optString("author", "未知"),
                homepage = json.optString("homepage"),
                version = version,
                category = json.optString("category", "其他").ifBlank { "其他" },
                sourceUrl = json.optString("sourceUrl"),
                rules = rules,
                ruleProviders = ruleProviders,
                panels = panels,
                scriptings = scriptings,
                mitmIncludes = mitmIncludes,
                mitmExcludes = mitmExcludes,
                arguments = parseArguments(json),
                argumentValues = parseArgumentValues(json),
            )
        }

        fun parseText(text: String): ModuleDef = parse(JSONObject(text))

        /** 远程索引：{"modules": [...]} 或直接 [...] 两种都认。 */
        fun parseIndex(text: String): List<ModuleDef> {
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                return List(arr.length()) { parse(arr.getJSONObject(it)) }
            }
            val root = JSONObject(trimmed)
            val arr = root.optJSONArray("modules") ?: return emptyList()
            return List(arr.length()) { parse(arr.getJSONObject(it)) }
        }
    }
}
