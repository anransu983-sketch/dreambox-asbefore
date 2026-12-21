/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.core.util

import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.common.ScalarStyle

object YamlCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    /**
     * C-08：上限与重复键语义显式设定，不再吃 snakeyaml-engine 默认值。
     * - codePointLimit 默认约 3M，大订阅 config.yaml 会在 Kotlin 侧被误报
     *   解析失败；放宽到 32M（输入字符串本就已全量在内存，真正的膨胀面
     *   由下面的别名上限兜住）。
     * - maxAliasesForCollections 默认 50，合法配置用锚点模板批量生成节点
     *   （每个节点一个集合别名）很容易超；放宽到 1000，仍能挡住
     *   billion-laughs 式展开。
     * - 重复键拒绝（YAML 1.2 要求键唯一，mihomo 的 Go yaml.v3 解码同样
     *   对重复键报错）：旧默认后者静默胜出，会出现「Kotlin 校验通过、
     *   mihomo 加载异常/字段被冲」。
     * - 非标量键/递归键拒绝：本应用的配置模型是字符串键 map，这类键
     *   归一化后只会变成垃圾字符串，宁可明确报错。
     */
    private val loadSettings: LoadSettings =
        LoadSettings.builder()
            .setCodePointLimit(32 * 1024 * 1024)
            .setMaxAliasesForCollections(1000)
            .setAllowDuplicateKeys(false)
            .setAllowNonScalarKeys(false)
            .setAllowRecursiveKeys(false)
            .build()

    /**
     * C-09：splitLines=false。旧设置 width=160 且允许折行，超宽 plain
     * 标量按空格折行、回读时折叠成单个空格，长节点名/密码/URL 含连续
     * 空格时 dump→load 往返被改值。不折行后长标量整行输出，plain
     * 不安全的标量 emitter 仍会自动加引号。
     */
    private val dumpSettings: DumpSettings =
        DumpSettings.builder()
            .setDefaultFlowStyle(FlowStyle.BLOCK)
            .setDefaultScalarStyle(ScalarStyle.PLAIN)
            .setIndent(2)
            .setWidth(160)
            .setSplitLines(false)
            .build()

    // Load/Dump 实例带解析/发射状态，不保证线程安全；settings 不可变可共享，
    // 每次调用新建 Load/Dump，避免 UI 与 runtime 线程并发调用互相踩状态。
    private fun newLoader(): Load = Load(loadSettings)

    private fun newDumper(): Dump = Dump(dumpSettings)

    fun <T> encode(serializer: KSerializer<T>, value: T): String {
        val element = json.encodeToJsonElement(serializer, value)
        val tree = toYamlNode(element)
        return dumpValue(tree)
    }

    fun <T> decode(serializer: KSerializer<T>, content: String): T {
        val loaded = loadValue(content)
        val element = toJsonElement(loaded)
        return json.decodeFromJsonElement(serializer, element)
    }

    fun dumpMap(value: Map<String, Any?>): String = dumpValue(value)

    /**
     * C-07：根不是 map 时明确抛错，不再当空 map。旧行为把截断/写错的
     * 配置（list/标量根）当「无节点」静默放行，链式组目录等问题定位被
     * 误导。空文档（null 根）仍是合法的空配置，返回 emptyMap。
     * 现有调用方均已用 runCatching/异常归类兜住（ChainNodeCatalog 记为
     * 配置解析失败、ProxyFacade 降级空表、自定义路由自检本就期望 map）。
     */
    @Suppress("UNCHECKED_CAST")
    fun loadMap(content: String): Map<String, Any?> {
        val loaded = loadValue(content) ?: return emptyMap()
        return loaded as? Map<String, Any?>
            ?: throw IllegalArgumentException(
                "YAML 根节点必须是 map，实际是 ${loaded.javaClass.simpleName}",
            )
    }

    fun dumpValue(value: Any?): String =
        newDumper().dumpToString(normalizeYamlValue(value, depth = 0))

    fun loadValue(content: String): Any? =
        normalizeYamlValue(newLoader().loadFromString(content), depth = 0)

    /**
     * 校验走与 load 完全相同的路径（含键归一化冲突检查），只跑 loader
     * 查不出 `1: a` 与 `"1": b` 这类归一后撞键。根形状不在此强制
     * （list 根的合法性由具体消费方决定，需要 map 的走 [loadMap]）。
     */
    fun validate(content: String) {
        if (content.isBlank()) return
        loadValue(content)
    }

    private fun toYamlNode(element: JsonElement): Any? =
        when (element) {
            JsonNull -> null
            is JsonObject ->
                LinkedHashMap<String, Any?>().apply {
                    element.forEach { (key, value) -> put(key, toYamlNode(value)) }
                }

            is JsonArray -> element.map(::toYamlNode)
            is JsonPrimitive ->
                when {
                    element.isString -> element.content
                    element.booleanOrNull != null -> element.booleanOrNull
                    element.intOrNull != null -> element.intOrNull
                    element.longOrNull != null -> element.longOrNull
                    element.doubleOrNull != null -> element.doubleOrNull
                    else -> element.content
                }
        }

    /** YAML 解析出的任意值转 JsonElement（链式组跨配置克隆节点定义注入用）。 */
    fun jsonElementOf(value: Any?): JsonElement = toJsonElement(value)

    private fun toJsonElement(value: Any?): JsonElement = toJsonElement(value, depth = 0)

    private fun toJsonElement(value: Any?, depth: Int): JsonElement {
        checkDepth(depth)
        return when (value) {
            null -> JsonNull
            is Map<*, *> ->
                JsonObject(
                    LinkedHashMap<String, JsonElement>().apply {
                        value.forEach { (key, child) ->
                            val normalizedKey = normalizedKey(key)
                            require(normalizedKey !in this) {
                                "YAML 键归一化后冲突：「$normalizedKey」出现多次，" +
                                    "拒绝静默覆盖"
                            }
                            put(normalizedKey, toJsonElement(child, depth + 1))
                        }
                    },
                )

            is Iterable<*> -> JsonArray(value.map { toJsonElement(it, depth + 1) })
            is Array<*> -> JsonArray(value.map { toJsonElement(it, depth + 1) })
            is IntArray -> JsonArray(value.map { JsonPrimitive(it) })
            is LongArray -> JsonArray(value.map { JsonPrimitive(it) })
            is DoubleArray -> JsonArray(value.map { JsonPrimitive(it) })
            is FloatArray -> JsonArray(value.map { JsonPrimitive(it) })
            is BooleanArray -> JsonArray(value.map { JsonPrimitive(it) })
            is Boolean -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            // C-07：!!binary 的 byte[] 旧实现落到 toString() 变成 "[B@…"；
            // Base64 正是 YAML binary 的文本形态，无损可逆。
            is ByteArray -> JsonPrimitive(Base64.getEncoder().encodeToString(value))
            // C-07：BigInteger/BigDecimal 经 toDouble() 丢精度；JsonPrimitive
            // 的 Number 构造保留原始十进制文本，下游按目标类型再解析。
            is BigInteger -> JsonPrimitive(value)
            is BigDecimal -> JsonPrimitive(value)
            is Int -> JsonPrimitive(value)
            is Long -> JsonPrimitive(value)
            is Float -> JsonPrimitive(value)
            is Double -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Date -> JsonPrimitive(Instant.ofEpochMilli(value.time).toString())
            is Instant -> JsonPrimitive(value.toString())
            is LocalDate -> JsonPrimitive(value.toString())
            is LocalDateTime -> JsonPrimitive(value.toString())
            is UUID -> JsonPrimitive(value.toString())
            is Enum<*> -> JsonPrimitive(value.name)
            // 不认识的类型宁可明确报错，也不再 toString() 成垃圾值静默注入。
            else ->
                throw IllegalArgumentException(
                    "不支持的 YAML 值类型：${value.javaClass.name}，拒绝静默转字符串",
                )
        }
    }

    private fun normalizeYamlValue(value: Any?, depth: Int): Any? {
        checkDepth(depth)
        return when (value) {
            null -> null
            is Map<*, *> ->
                LinkedHashMap<String, Any?>().apply {
                    value.forEach { (key, childValue) ->
                        val normalizedKey = normalizedKey(key)
                        // C-07：`1: a` 与 `"1": b`、`true:` 与 `"true":`、
                        // `null:` 与 `"null":` 归一后撞键，旧实现后者静默
                        // 胜出、字段无声丢失。单个非字符串标量键仍按字符串
                        // 归一（合法配置的数字键等不受影响），只拒冲突。
                        require(normalizedKey !in this) {
                            "YAML 键归一化后冲突：「$normalizedKey」出现多次，" +
                                "拒绝静默覆盖"
                        }
                        put(normalizedKey, normalizeYamlValue(childValue, depth + 1))
                    }
                }

            // byte[] 是 Iterable 的误判面之外单独保留：dump 时 emitter 能
            // 原样发 !!binary，jsonElementOf 时走 Base64（见上）。
            is ByteArray -> value
            is Iterable<*> -> value.map { normalizeYamlValue(it, depth + 1) }
            is Array<*> -> value.map { normalizeYamlValue(it, depth + 1) }
            is IntArray -> value.toList()
            is LongArray -> value.toList()
            is DoubleArray -> value.toList()
            is FloatArray -> value.toList()
            is BooleanArray -> value.toList()
            else -> value
        }
    }

    /**
     * 键归一化：字符串键原样保留（含首尾空格，不 trim）；数字/布尔等标量键
     * 转字符串；null 键转 "null"（与字面 "null" 键撞时由上层冲突检查报错）；
     * map/list 等非标量键没有可用的字符串形态，直接报错。
     */
    private fun normalizedKey(key: Any?): String =
        when (key) {
            null -> "null"
            is String -> key
            is Number, is Boolean -> key.toString()
            else ->
                throw IllegalArgumentException(
                    "不支持的 YAML 键类型：${key.javaClass.name}（只接受字符串/数字/布尔键）",
                )
        }

    /**
     * 别名可构造自引用结构（`a: &x {b: *x}`），无深度上限时归一化递归
     * 直接栈溢出。合法配置嵌套远小于此上限。
     */
    private fun checkDepth(depth: Int) {
        require(depth <= MAX_DEPTH) {
            "YAML 嵌套超过 $MAX_DEPTH 层（疑似别名自引用），拒绝解析"
        }
    }

    private const val MAX_DEPTH = 100
}
