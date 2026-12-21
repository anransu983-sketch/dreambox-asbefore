package com.suanran.dreambox.feature.settings.presentation.module

import android.content.Context
import android.util.Log
import com.suanran.dreambox.core.bridge.Bridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 轻模块的本地仓库：下载、安装、更新、卸载都在应用私有目录 modules/<id>/ 下完成。
 *
 * 和 PackStore 的区别：这里装的是纯规则 JSON，不含 dex、不走 PackHostActivity，
 * 开关也不只是“从页面隐藏”，而是真的进/出流量规则（见 ModuleOverrideBridge）。
 *
 * 远程索引挂在 packs Release 上；拉不到时用内置种子兜底。
 *
 * 本轮修复要点：
 * - A-07/A-22：所有状态读-改-写走全局 Mutex 串行化；落盘走 tmp+rename 原子写，
 *   并保留 .bak；state.json 损坏时先尝试 .bak，仍坏则抛错，绝不静默清零后写回。
 * - A-14：URL 安装只认 https，且只负责拉取+解析（fetchFromUrl），
 *   是否安装/启用由 UI 权限预览确认后决定，不再装完自动启用。
 * - A-20：更新/重装防降级，保留用户参数值、来源与开关状态。
 * - A-21/A-25：索引与模块下载限大小（流式读，超限即断）。
 * - A-37：dirOf 校验 id 格式，路径穿越 id 直接拒绝。
 */
class ModuleStore(context: Context) {
    private val modulesRoot = File(context.applicationContext.filesDir, "modules")
    private val stateFile = File(modulesRoot, "state.json")
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class InstalledModule(val def: ModuleDef, val enabled: Boolean)

    // ── 原子写与备份（A-22）──

    private fun writeAtomically(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (file.isFile) {
            // 保留上一版备份：新内容写坏/进程被杀时还能回滚。
            runCatching { file.copyTo(File(file.parentFile, file.name + ".bak"), overwrite = true) }
        }
        if (!tmp.renameTo(file)) {
            // rename 失败极端情况回退直写，并清理 tmp。
            file.writeText(text)
            tmp.delete()
        }
    }

    /**
     * module.json 落盘：argumentValues 加密（ModuleDef.toJson 默认）。
     * writeAtomically 会把上一版留作 .bak——若上一版参数还是存量明文，
     * .bak 就成了明文副本，故写后检查并把含明文参数的 .bak 换成新密文版。
     */
    private fun writeModuleDef(dir: File, def: ModuleDef) {
        val text = def.toJson().toString(2)
        writeAtomically(File(dir, "module.json"), text)
        val bak = File(dir, "module.json.bak")
        if (bak.isFile) {
            runCatching {
                if (ModuleDef.hasPlaintextArgumentValues(JSONObject(bak.readText()))) {
                    bak.writeText(text)
                }
            }
        }
    }

    /**
     * 存量明文参数迁移：读到 module.json 里还有明文 argumentValues 就
     * 加密回写。拿不到串行锁（正有保存/安装在进行）或回写失败时跳过，
     * 原文件不动、明文不丢，下次读/保存再迁。日志不带参数值。
     */
    private fun migratePlaintextArguments(dir: File, def: ModuleDef, rawText: String) {
        val needsMigration = runCatching {
            ModuleDef.hasPlaintextArgumentValues(JSONObject(rawText))
        }.getOrDefault(false)
        if (!needsMigration) return
        if (!stateMutex.tryLock()) return
        try {
            // 锁内复读：期间可能已被保存路径写成密文，避免旧快照覆盖新值。
            val marker = File(dir, "module.json")
            val currentText = runCatching { marker.readText() }.getOrNull() ?: return
            val currentDef = runCatching { ModuleDef.parseText(currentText) }.getOrNull() ?: return
            if (ModuleDef.hasPlaintextArgumentValues(JSONObject(currentText))) {
                writeModuleDef(dir, currentDef)
                Log.d(TAG, "模块 ${def.id} 参数已迁移加密")
            }
        } catch (e: Exception) {
            Log.w(TAG, "模块 ${def.id} 参数迁移加密失败，下次再试：${e.javaClass.simpleName}")
        } finally {
            stateMutex.unlock()
        }
    }

    private fun readJsonWithBackup(file: File): JSONObject? {
        if (!file.isFile) return null
        runCatching { return JSONObject(file.readText()) }
        val bak = File(file.parentFile, file.name + ".bak")
        if (bak.isFile) {
            val restored = runCatching { JSONObject(bak.readText()) }.getOrNull()
            if (restored != null) {
                Log.w(TAG, "${file.name} 损坏，已用 .bak 恢复")
                return restored
            }
        }
        return null
    }

    /**
     * 开关状态存在 state.json，不写进 module.json（那是远端原样内容）。
     * 文件不存在=空状态；文件存在但主备都损坏=抛错，调用方必须把失败报给用户，
     * 不能把空状态写回去把全部开关抹掉（A-22）。
     */
    private fun loadState(): JSONObject {
        if (!stateFile.isFile) return JSONObject()
        return readJsonWithBackup(stateFile)
            ?: throw IllegalStateException("模块开关状态文件损坏，已保留原文件，请勿继续拨动开关")
    }

    private fun saveState(state: JSONObject) {
        modulesRoot.mkdirs()
        writeAtomically(stateFile, state.toString())
    }

    private fun enabledIds(state: JSONObject): MutableSet<String> {
        val set = mutableSetOf<String>()
        val arr = state.optJSONArray("enabled")
        if (arr != null) {
            for (i in 0 until arr.length()) set += arr.optString(i)
            return set
        }
        // 兼容旧版写坏的格式：{"enabled":"[tracking]"}（字符串，不是数组）。
        val raw = state.optString("enabled").trim()
        if (raw.startsWith("[") && raw.endsWith("]")) {
            raw.removePrefix("[").removeSuffix("]").split(",")
                .map { it.trim() }.filter { it.isNotEmpty() }.forEach { set += it }
        }
        return set
    }

    /** 安装顺序（A-26 规则冲突裁决依据）：state.json 的 order 数组，先装优先。 */
    private fun installOrder(state: JSONObject): List<String> {
        val arr = state.optJSONArray("order") ?: return emptyList()
        return List(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }
    }

    private fun putEnabled(state: JSONObject, enabled: Set<String>) {
        // 必须显式包 JSONArray：put 不会包装 List，toString 会把它写成 "[tracking]" 字符串。
        state.put("enabled", JSONArray(enabled.toList()))
    }

    /** A-37：id 必须符合模块 id 格式，拒绝 ../ 等路径穿越。 */
    fun dirOf(id: String): File {
        require(ID_REGEX.matches(id)) { "模块 id 不合法：$id" }
        return File(modulesRoot, id)
    }

    fun listInstalled(): List<InstalledModule> {
        if (!modulesRoot.isDirectory) return emptyList()
        val state = loadState()
        val enabled = enabledIds(state)
        val order = installOrder(state)
        val installed = modulesRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                val marker = File(dir, "module.json")
                if (!marker.isFile) return@mapNotNull null
                val rawText = runCatching { marker.readText() }.getOrNull()
                val def = rawText?.let { text ->
                    runCatching { ModuleDef.parseText(text) }
                        .onFailure {
                            // A-22：解析失败不再静默消失，留日志；文件保留不动。
                            Log.w(TAG, "模块定义解析失败，跳过 ${dir.name}：${it.message}")
                        }
                        .getOrNull()
                        ?.also { migratePlaintextArguments(dir, it, text) }
                }
                def?.let { InstalledModule(it, it.id in enabled) }
            }
            ?: emptyList()
        // A-26：按安装顺序排（先装优先），无记录的老模块按 id 兜底，
        // 不再纯按 id 字母序裁决规则冲突。
        return installed.sortedWith(
            compareBy<InstalledModule> {
                order.indexOf(it.def.id).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE
            }.thenBy { it.def.id },
        )
    }

    fun isInstalled(id: String): Boolean =
        runCatching { File(dirOf(id), "module.json").isFile }.getOrDefault(false)

    fun isEnabled(id: String): Boolean = id in enabledIds(loadState())

    /** 已装定义（不存在返回 null），供更新/删除回滚快照用。 */
    fun installedDef(id: String): ModuleDef? {
        val marker = runCatching { File(dirOf(id), "module.json") }.getOrNull() ?: return null
        if (!marker.isFile) return null
        val rawText = runCatching { marker.readText() }.getOrNull() ?: return null
        return runCatching { ModuleDef.parseText(rawText) }.getOrNull()
            ?.also { migratePlaintextArguments(marker.parentFile ?: return@also, it, rawText) }
    }

    /** 流式限大小读响应体（A-21/A-25）：超限立即抛错，不全量进内存。 */
    private fun readBodyLimited(body: ResponseBody, maxBytes: Long, what: String): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= maxBytes) { "$what 超过大小上限（${maxBytes / 1024}KB）" }
                out.write(buffer, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** 拉远程索引，失败就回内置种子。返回（列表，是否来自远端）。 */
    suspend fun fetchMarket(): Pair<List<ModuleDef>, Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(MODULES_INDEX_URL).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                val body = readBodyLimited(
                    response.body ?: throw IllegalStateException("响应体为空"),
                    MAX_INDEX_BYTES,
                    "模块索引",
                )
                ModuleDef.parseIndex(body) to true
            }
        }.onFailure { Log.w(TAG, "远程模块索引拉取失败，回落种子：${it.message}") }
            .getOrElse { SeedModules.ALL to false }
    }

    /**
     * 安装定义落盘（不自动启用，A-14）。已装同 id 时按更新语义：
     * 防降级、保留参数值/来源/开关。返回实际落盘的定义。
     */
    suspend fun install(def: ModuleDef): ModuleDef = withContext(Dispatchers.IO) {
        stateMutex.withLock { installLocked(def) }
    }

    private fun installLocked(def: ModuleDef): ModuleDef {
        val existing = installedDef(def.id)
        val merged = if (existing != null) {
            require(ModuleDef.compareVersions(def.version, existing.version) >= 0) {
                "拒绝降级：已装 v${existing.version}，新包 v${def.version}"
            }
            def.copy(
                argumentValues = existing.argumentValues
                    .filterKeys { key -> def.arguments.any { it.key == key } },
                sourceUrl = def.sourceUrl.ifBlank { existing.sourceUrl },
            )
        } else {
            def
        }
        val dir = dirOf(merged.id)
        dir.mkdirs()
        writeModuleDef(dir, merged)
        // 记录安装顺序（新装追加，已装保留原位）。
        val state = loadState()
        val order = installOrder(state).toMutableList()
        if (merged.id !in order) {
            order += merged.id
            state.put("order", JSONArray(order))
            saveState(state)
        }
        return merged
    }

    /**
     * 从 URL 拉取并解析模块（不落盘、不启用，A-14）：
     * UI 拿返回值做权限预览，用户确认后才 install + setEnabled。
     * 只认 https：http 模块可被中间人整包替换。
     */
    suspend fun fetchFromUrl(rawUrl: String): ModuleDef = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        require(url.startsWith("https://")) { "只支持 https 链接（http 可被中间人替换模块内容）" }
        require(url.length <= 2048 && url.none { it.isWhitespace() }) { "链接不合法" }
        val request = Request.Builder().url(url).build()
        val text = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("下载失败（HTTP ${response.code}）")
            readBodyLimited(
                response.body ?: throw IllegalStateException("响应体为空"),
                MAX_MODULE_BYTES,
                "模块文件",
            )
        }
        val def = if (text.trimStart().startsWith("{")) {
            ModuleDef.parseText(text)
        } else {
            // 已知跟进：直调 native 改走 Bridge.requireReady() 门控。
            val converted = Bridge.requireReady().nativeImportModule(text, url)
            val json = JSONObject(converted)
            json.optString("error").takeIf { it.isNotEmpty() }?.let {
                throw IllegalArgumentException("导入失败：$it")
            }
            ModuleDef.parse(json)
        }
        def.copy(sourceUrl = url)
    }

    /** 保存模块定义（参数值等），开关状态保持不变。 */
    suspend fun saveDef(def: ModuleDef): ModuleDef = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val dir = dirOf(def.id)
            dir.mkdirs()
            writeModuleDef(dir, def)
            def
        }
    }

    /**
     * 更新：防降级（A-20），保留用户参数值与来源，开关状态保持不变。
     * 市场版本不比已装新时直接抛错，不做无意义覆盖。
     */
    suspend fun update(def: ModuleDef): ModuleDef = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val existing = installedDef(def.id)
                ?: throw IllegalStateException("模块 ${def.id} 未安装，不能更新")
            require(ModuleDef.compareVersions(def.version, existing.version) > 0) {
                "市场版本 v${def.version} 不比已装 v${existing.version} 新，已跳过（防降级）"
            }
            installLocked(def)
        }
    }

    /** 回滚恢复：把定义与开关写回快照（同步失败时用）。 */
    suspend fun restore(def: ModuleDef, enabled: Boolean) = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val dir = dirOf(def.id)
            dir.mkdirs()
            writeModuleDef(dir, def)
            setEnabledLocked(def.id, enabled)
        }
    }

    suspend fun uninstall(id: String) = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val dir = dirOf(id)
            check(!dir.exists() || dir.deleteRecursively()) { "删除模块目录失败：$id" }
            val state = loadState()
            val enabled = enabledIds(state)
            val order = installOrder(state).toMutableList()
            var dirty = false
            if (enabled.remove(id)) {
                putEnabled(state, enabled)
                dirty = true
            }
            if (order.remove(id)) {
                state.put("order", JSONArray(order))
                dirty = true
            }
            if (dirty) saveState(state)
        }
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        stateMutex.withLock { setEnabledLocked(id, enabled) }
    }

    private fun setEnabledLocked(id: String, enabled: Boolean) {
        require(ID_REGEX.matches(id)) { "模块 id 不合法：$id" }
        val state = loadState()
        val set = enabledIds(state)
        if (enabled) set += id else set -= id
        putEnabled(state, set)
        saveState(state)
        // A-30：不再把完整 state 内容打进日志。
        Log.d(TAG, "setEnabled id=$id enabled=$enabled")
    }

    companion object {
        private const val TAG = "ModuleStore"
        private val ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]*$")

        /** A-07：跨实例共享的串行锁（页面一份、syncFromDisk 一份），防读-改-写丢更新。 */
        private val stateMutex = Mutex()

        private const val MAX_INDEX_BYTES = 2L * 1024 * 1024
        private const val MAX_MODULE_BYTES = 4L * 1024 * 1024

        /** 远程索引地址（packs Release）。拉不到时 fetchMarket 回落内置种子。 */
        const val MODULES_INDEX_URL =
            "https://github.com/anransu983-sketch/dreambox-asbefore/releases/download/packs/modules.json"
    }
}
