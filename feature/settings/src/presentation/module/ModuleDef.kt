package com.suanran.dreambox.feature.settings.presentation.module

import com.suanran.dreambox.feature.settings.data.SecretCodec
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
    /**
     * B-09：远程脚本期望 SHA-256（64 位 hex，小写）。模块 JSON/市场索引
     * 带了才有，引擎拉取后校验、不符拒绝执行；空串表示无哈希来源，
     * 引擎跳过校验（只剩 https 完整性），不编造哈希。
     */
    val scriptSha256: String = "",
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
        .put("scriptSha256", scriptSha256)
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
    /**
     * 参数 key -> 当前值（用户值优先，其次默认值）。
     * A-38：声明了 options 的参数，值不在 options 内一律回落默认值，
     * 导入/存盘塞进来的任意值不能直达脚本。
     */
    fun resolvedArguments(): Map<String, String> =
        arguments.associate { arg ->
            val raw = argumentValues[arg.key] ?: arg.defaultValue
            arg.key to if (arg.options.isEmpty() || raw in arg.options) raw else arg.defaultValue
        }

    /**
     * 把 argument 模板里的 {{{key}}} 换成参数当前值。
     * A-38：未知占位符不再原样保留（脚本会拿到字面量 {{{key}}} 静默跑错），
     * 直接抛错让同步失败可见；parse 层也会提前拦截未声明占位符。
     */
    fun renderArgument(template: String): String {
        if (!template.contains("{{{")) return template
        val values = resolvedArguments()
        return ARGUMENT_PLACEHOLDER.replace(template) { match ->
            values[match.groupValues[1]]
                ?: throw IllegalArgumentException("argument 引用了未声明的参数：${match.groupValues[1]}")
        }
    }


    /**
     * 序列化。落盘（module.json）时 [encryptArgumentValues] 为 true（默认）：
     * argumentValues 逐值 enc:v1: 加密（参数常含 token/账号，见 SecretCodec），
     * 空值与已加密值原样。生成远程市场索引等对外 JSON 时传 false，
     * 否则密文绑本机 KeyStore 密钥、其他设备解不开。
     */
    fun toJson(encryptArgumentValues: Boolean = true): JSONObject {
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
            .put(
                "argumentValues",
                JSONObject(
                    if (encryptArgumentValues) {
                        argumentValues.mapValues { (_, value) ->
                            SecretCodec.encodeStored(value, "module_argument")
                        }
                    } else {
                        argumentValues
                    },
                ),
            )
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

        /**
         * 校验一条规则行，返回 null 表示通过，否则返回原因。
         * A-13：段数、值格式都查，坏规则在导入层拒绝，不进聚合覆写毒化整份编译配置。
         * DOMAIN-REGEX/URL-REGEX/USER-AGENT/PROCESS-NAME 的值本身可含逗号，
         * 按「首段=类型、末段=策略、中间拼回=值」解析，不再误切。
         */
        fun validateRule(line: String): String? {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
            if (trimmed.length > 1024) return "规则行过长：${trimmed.take(64)}…"
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return "规则行含控制字符"
            val parts = trimmed.split(",")
            if (parts.size < 3) return "规则格式不对：$trimmed"
            val type = parts[0].trim().uppercase()
            if (type !in ALLOWED_TYPES) return "不支持的规则类型：${parts[0].trim()}"
            val commaValueTypes = setOf("DOMAIN-REGEX", "URL-REGEX", "USER-AGENT", "PROCESS-NAME")
            if (type in commaValueTypes) {
                val strategy = parts.last().trim().uppercase()
                if (strategy !in ALLOWED_STRATEGIES) {
                    return "只允许 DIRECT / REJECT / PROXY 策略：$trimmed"
                }
                val value = parts.subList(1, parts.size - 1).joinToString(",").trim()
                if (value.isEmpty()) return "规则值为空：$trimmed"
                if (type == "DOMAIN-REGEX" || type == "URL-REGEX") {
                    runCatching { Regex(value) }.onFailure {
                        return "规则正则不合法：$trimmed"
                    }
                }
                return null
            }
            if (parts.size > 4) return "规则段数不对：$trimmed"
            if (parts.size == 4) {
                val noResolveTypes = setOf("IP-CIDR", "IP-CIDR6", "GEOIP", "IP-ASN", "RULE-SET")
                if (type !in noResolveTypes || parts[3].trim().lowercase() != "no-resolve") {
                    return "规则只支持 no-resolve 附加参数（且仅 IP/GEOIP/RULE-SET 类）：$trimmed"
                }
            }
            if (parts[2].trim().uppercase() !in ALLOWED_STRATEGIES) {
                return "只允许 DIRECT / REJECT / PROXY 策略：$trimmed"
            }
            val value = parts[1].trim()
            val valueError: String? = when (type) {
                "DOMAIN", "DOMAIN-SUFFIX" -> {
                    val host = value.removePrefix("+.").removePrefix("*.")
                    if (host.matches(HOSTNAME_REGEX)) null else "域名不合法：$value"
                }
                "DOMAIN-KEYWORD" ->
                    if (value.isNotEmpty() && value.length <= 128 && value.none { it.isWhitespace() }) {
                        null
                    } else {
                        "DOMAIN-KEYWORD 值不合法：$value"
                    }
                "IP-CIDR" -> if (isValidIpv4Cidr(value)) null else "IP-CIDR 格式不对：$value"
                "IP-CIDR6" -> if (isValidIpv6Cidr(value)) null else "IP-CIDR6 格式不对：$value"
                "GEOIP" ->
                    if (value.matches(Regex("^[A-Za-z]{2}$")) || value.equals("LAN", true)) {
                        null
                    } else {
                        "GEOIP 代码不合法：$value"
                    }
                "IP-ASN" ->
                    if (value.isNotEmpty() && value.all { it.isDigit() }) null
                    else "IP-ASN 须为数字：$value"
                "SRC-PORT", "DST-PORT" ->
                    if (isValidPortSpec(value)) null else "端口规格不合法：$value"
                "RULE-SET" ->
                    if (value.matches(PROVIDER_NAME_REGEX)) null
                    else "RULE-SET 引用的 provider 名不合法（Surge 的 URL 形式需先经导入器转换）：$trimmed"
                else -> null
            }
            return valueError
        }

        private fun isValidIpv4Cidr(value: String): Boolean {
            val (addr, prefix) = value.split("/", limit = 2).let {
                if (it.size != 2) return false
                it[0] to it[1]
            }
            val prefixLen = prefix.toIntOrNull() ?: return false
            if (prefixLen !in 0..32) return false
            val octets = addr.split(".")
            return octets.size == 4 && octets.all { octet ->
                octet.isNotEmpty() && octet.all { it.isDigit() } &&
                    (octet.toIntOrNull() ?: -1) in 0..255
            }
        }

        private fun isValidIpv6Cidr(value: String): Boolean {
            val parts = value.split("/", limit = 2)
            if (parts.size != 2) return false
            val prefixLen = parts[1].toIntOrNull() ?: return false
            if (prefixLen !in 0..128) return false
            val addr = parts[0]
            return addr.contains(':') &&
                addr.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }

        private fun isValidPortSpec(value: String): Boolean {
            if (value.isEmpty()) return false
            return value.split('/').all { token ->
                val range = token.trim().split('-')
                when (range.size) {
                    1 -> (range[0].toIntOrNull() ?: -1) in 0..65535
                    2 -> {
                        val from = range[0].toIntOrNull() ?: -1
                        val to = range[1].toIntOrNull() ?: -1
                        from in 0..65535 && to in from..65535
                    }
                    else -> false
                }
            }
        }

        private fun parseRuleProviders(json: JSONObject): Map<String, RuleProviderDef> {
            json.optJSONArray("ruleProviders")?.let { arr ->
                require(arr.length() == 0) { "ruleProviders 旧数组形式只支持空，新格式是对象" }
                return emptyMap()
            }
            val obj = json.optJSONObject("ruleProviders") ?: return emptyMap()
            require(obj.length() <= 64) { "ruleProviders 最多 64 个" }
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
                // A-14：http 规则源可被中间人注入域名清单，只认 https。
                require(url.startsWith("https://")) {
                    "ruleProviders.$providerName 的 url 必须是 https：$url"
                }
                require(url.length <= 2048) { "ruleProviders.$providerName 的 url 过长" }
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
                require(title.isNotEmpty() && title.length <= 128 && title.none { it.code < 0x20 }) {
                    "面板 $panelId 的 title 不合法"
                }
                require(item.optString("argument").length <= 8192) {
                    "面板 $panelId 的 argument 过长"
                }
                val script = item.optString("script")
                val scriptUrl = item.optString("scriptUrl").trim()
                require(script.isNotEmpty() xor scriptUrl.isNotEmpty()) {
                    "面板 $panelId 的 script 与 scriptUrl 必须二选一"
                }
                require(script.length <= 512 * 1024) { "面板 $panelId 脚本超过 512KB" }
                if (scriptUrl.isNotEmpty()) {
                    require(scriptUrl.startsWith("https://") && scriptUrl.length <= 2048) {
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
                require(name.length <= 128 && name.none { it.code < 0x20 }) { "脚本 name 不合法" }
                val match = item.optString("match").trim()
                require(match.isNotEmpty() && match.length <= 2048) {
                    "脚本 $name 的 match 正则缺失或过长"
                }
                require(item.optString("argument").length <= 8192) {
                    "脚本 $name 的 argument 过长"
                }
                val script = item.optString("script")
                val scriptUrl = item.optString("scriptUrl").trim()
                require(script.isNotEmpty() xor scriptUrl.isNotEmpty()) {
                    "脚本 $name 的 script 与 scriptUrl 必须二选一"
                }
                require(script.length <= 1024 * 1024) { "脚本 $name 超过 1MB" }
                if (scriptUrl.isNotEmpty()) {
                    require(scriptUrl.startsWith("https://") && scriptUrl.length <= 2048) {
                        "脚本 $name 的 scriptUrl 必须是 https：$scriptUrl"
                    }
                }
                val timeoutSecs = item.optInt("timeoutSecs", 20)
                require(timeoutSecs in 1..60) { "脚本 $name 的 timeoutSecs 须在 1..60：$timeoutSecs" }
                // B-09：导入/市场 JSON 带 scriptSha256（兼容 snake_case
                // 别名）时透传；缺省空串。非空必须是 64 位 hex，格式
                // 不对直接拒导入，不让坏哈希到引擎侧才静默失效。
                val scriptSha256 = item.optString("scriptSha256")
                    .ifBlank { item.optString("script_sha256") }
                    .trim().lowercase()
                require(
                    scriptSha256.isEmpty() ||
                        scriptSha256.matches(Regex("^[0-9a-f]{64}$")),
                ) { "脚本 $name 的 scriptSha256 必须是 64 位 hex 或留空" }
                result += ScriptingDef(
                    name = name,
                    phase = phase,
                    match = match,
                    script = script,
                    scriptUrl = scriptUrl,
                    scriptSha256 = scriptSha256,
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
            require(arr.length() <= 512) { "$key 最多 512 条" }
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
                require((optionsArr?.length() ?: 0) <= 64) { "参数 $key 的 options 最多 64 个" }
                val options = if (optionsArr == null) {
                    emptyList()
                } else {
                    List(optionsArr.length()) { optionsArr.optString(it) }
                }
                require(options.all { it.length <= 1024 }) { "参数 $key 的 options 值过长" }
                val defaultValue = item.optString("defaultValue")
                require(defaultValue.length <= 4096) { "参数 $key 的默认值过长" }
                require(options.isEmpty() || defaultValue in options) {
                    "参数 $key 的默认值不在 options 内"
                }
                result += ArgumentDef(
                    key = key,
                    name = item.optString("name").trim().ifBlank { key }.take(128),
                    defaultValue = defaultValue,
                    options = options,
                    description = item.optString("description").take(1024),
                )
            }
            return result
        }

        /**
         * 参数值解析：enc:v1: 密文解密；存量明文原样兼容读（ModuleStore
         * 读到后迁移回写加密，下次保存也会加密）。密文解不开（换机/丢
         * 密钥/备份恢复到新机）时原样保留密文——不丢、不二次加密，
         * 用户在参数页改填新值即可覆盖。密文比明文长，长度上限放宽，
         * 但解出的明文仍受 4096 上限约束。
         */
        private fun parseArgumentValues(json: JSONObject): Map<String, String> {
            val obj = json.optJSONObject("argumentValues") ?: return emptyMap()
            require(obj.length() <= 64) { "argumentValues 最多 64 个" }
            val result = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val raw = obj.optString(key)
                require(raw.length <= 8192) { "参数 $key 的值过长" }
                val decoded = SecretCodec.decodeStored(raw, "module_argument")
                val value = decoded.plain ?: raw
                require(decoded.decryptFailed || value.length <= 4096) { "参数 $key 的值过长" }
                result[key] = value
            }
            return result
        }

        /** module.json 原文里 argumentValues 是否还有存量明文（待迁移加密）。 */
        fun hasPlaintextArgumentValues(json: JSONObject): Boolean {
            val obj = json.optJSONObject("argumentValues") ?: return false
            val keys = obj.keys()
            while (keys.hasNext()) {
                val value = obj.optString(keys.next())
                if (value.isNotEmpty() && !SecretCodec.isEncrypted(value)) return true
            }
            return false
        }

        /** A-03：name/version 等展示字段拒绝控制字符（含换行），杜绝拼进注释行时 YAML 注入。 */
        private fun requireCleanText(value: String, field: String, maxLength: Int) {
            require(value.length <= maxLength) { "模块 $field 过长" }
            require(value.none { it.code < 0x20 || it.code == 0x7F }) {
                "模块 $field 含控制字符"
            }
        }

        fun parse(json: JSONObject): ModuleDef {
            val id = json.optString("id").trim()
            require(id.matches(ID_REGEX)) { "模块 id 不合法：$id" }
            val name = json.optString("name").trim()
            require(name.isNotEmpty()) { "模块缺少 name" }
            requireCleanText(name, "name", 80)
            val version = json.optString("version").trim()
            require(version.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$"))) {
                "模块 version 不合法：$version"
            }
            requireCleanText(json.optString("desc"), "desc", 1000)
            requireCleanText(json.optString("author", "未知"), "author", 80)
            requireCleanText(json.optString("category", "其他"), "category", 32)
            val homepage = json.optString("homepage").trim()
            require(
                homepage.isEmpty() ||
                    ((homepage.startsWith("https://") || homepage.startsWith("http://")) &&
                        homepage.length <= 512 && homepage.none { it.isWhitespace() }),
            ) { "模块 homepage 不合法" }
            require(json.optString("sourceUrl").length <= 2048) { "模块 sourceUrl 过长" }
            val kind = json.optString("kind", "rules").trim()
            require(kind == "rules") { "只支持 rules 模块，不支持 kind=$kind" }
            val ruleProviders = parseRuleProviders(json)
            val rules = mutableListOf<String>()
            val arr = json.optJSONArray("rules") ?: JSONArray()
            require(arr.length() <= 5000) { "模块规则最多 5000 条" }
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
            // A-39：只有 MITM 名单没有脚本是死配置（不路由不解密），导入层明说，不假装生效。
            require(mitmIncludes.isEmpty() || scriptings.isNotEmpty()) {
                "声明了 MITM 域名但没有 http 脚本，名单不会生效"
            }
            require(mitmExcludes.isEmpty() || mitmIncludes.isNotEmpty()) {
                "声明了 MITM 排除域名但没有包含名单"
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
            val arguments = parseArguments(json)
            // A-38：argumentValues 只保留已声明键；options 外的值回落默认值（resolvedArguments 再兜一层）。
            val declaredKeys = arguments.map { it.key }.toSet()
            val argumentValues = parseArgumentValues(json)
                .filterKeys { it in declaredKeys }
            // A-38：模板占位符必须引用已声明参数，未知占位符导入层拒绝。
            val templates = panels.map { it.argument } + scriptings.map { it.argument }
            for (template in templates) {
                for (match in ARGUMENT_PLACEHOLDER.findAll(template)) {
                    require(match.groupValues[1] in declaredKeys) {
                        "argument 引用了未声明的参数：${match.groupValues[1]}"
                    }
                }
            }
            return ModuleDef(
                id = id,
                name = name,
                desc = json.optString("desc"),
                author = json.optString("author", "未知"),
                homepage = homepage,
                version = version,
                category = json.optString("category", "其他").ifBlank { "其他" },
                sourceUrl = json.optString("sourceUrl"),
                rules = rules,
                ruleProviders = ruleProviders,
                panels = panels,
                scriptings = scriptings,
                mitmIncludes = mitmIncludes,
                mitmExcludes = mitmExcludes,
                arguments = arguments,
                argumentValues = argumentValues,
            )
        }

        fun parseText(text: String): ModuleDef = parse(JSONObject(text))

        /**
         * 远程索引：{"modules": [...]} 或直接 [...] 两种都认。
         * A-21：单条坏条目只跳过该条，不整表回落种子；重复 id 只留第一条，
         * 避免列表重复 key 崩溃。条目数设上限防巨型索引。
         */
        fun parseIndex(text: String): List<ModuleDef> {
            val trimmed = text.trim()
            val arr = if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                JSONObject(trimmed).optJSONArray("modules") ?: return emptyList()
            }
            require(arr.length() <= 200) { "远程索引条目过多" }
            val seen = mutableSetOf<String>()
            return (0 until arr.length()).mapNotNull { i ->
                runCatching { parse(arr.getJSONObject(i)) }.getOrNull()
                    ?.takeIf { seen.add(it.id) }
            }
        }

        /** 版本比较（A-20 防降级）：按数字段比较，非数字段按字符串比。返回 >0 表示 a 更新。 */
        fun compareVersions(a: String, b: String): Int {
            val pa = a.split('.', '-', '_', '+')
            val pb = b.split('.', '-', '_', '+')
            for (i in 0 until maxOf(pa.size, pb.size)) {
                val sa = pa.getOrElse(i) { "0" }
                val sb = pb.getOrElse(i) { "0" }
                val na = sa.toLongOrNull()
                val nb = sb.toLongOrNull()
                val cmp = if (na != null && nb != null) na.compareTo(nb) else sa.compareTo(sb)
                if (cmp != 0) return cmp
            }
            return 0
        }
    }
}
