package com.suanran.dreambox.feature.settings.presentation.pack

import android.content.Context
import com.suanran.dreambox.core.pack.PackTrust
import com.suanran.dreambox.core.pack.PackTrustEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** 功能包显示开关的作用域：模块页开关与已隐藏页恢复共用 section_hidden_packs 存储。 */
const val PACKS_VISIBILITY_SCOPE = "packs"

/** 一个可下载功能包的定义。包内容与本体完全分离：本体只认识这份元数据和通用宿主。 */
data class PackDef(
    val id: String,
    val name: String,
    val summary: String,
    val version: String,
    val sizeText: String,
    val downloadUrl: String,
    /** 包内桥入口类名（实现 core 的 PackBridgeDispatcher），由宿主用 DexClassLoader 加载。 */
    val entryClass: String,
    /**
     * zip 的 SHA-256（兼容字段，非空时安装前必须匹配）。
     * 审计 C-02/A-02：整包完整性的权威钉死值在 core 信任表
     * [PackTrustEntry.zipSha256]（CI 实算回填，禁手填）；信任表哈希
     * 为空/格式不对时安装直接拒绝，不再有「留空=不校验」的静默放行。
     * 发版顺序必须是先跑包 CI 回填哈希、再发 App，否则插件页装不了包
     * （loud 失败，属预期 fail-closed，与宿主 dex 校验口径一致）。
     */
    val sha256: String = "",
)

/**
 * 功能包仓库：下载、解压、删除都在应用私有目录 packs/<id>/ 下完成。
 * 已安装判据：pack.json 的 id/version（字符串型）与注册表一致，且
 * plugins.dex / index.html 存在非空、pack.json 带格式正确的 dexSha256
 * （审计 A-18：残缺包不再显示「已安装」；dex 哈希实算复核在安装时与
 * 宿主加载时各做一次，这里不重复算，避免 UI 线程读大文件）。
 * 旧版已装包没有 dexSha256，会被判未安装并提示更新，与宿主
 * fail-closed 拒绝加载旧包的口径一致。
 */
class PackStore(context: Context) {
    private val packsRoot = File(context.applicationContext.filesDir, "packs")
    private val cacheDir = File(context.applicationContext.cacheDir, "pack-downloads")

    // C-10/A-17：只许 https，且禁止 https->http 降级重定向
    // （GitHub Release 的 https->https 跳转不受影响）。
    private val http = OkHttpClient.Builder()
        .followSslRedirects(false)
        .build()

    /** A-37（包侧）：id 必须符合注册表 id 格式，拒绝 ../ 等路径穿越。 */
    fun dirOf(id: String): File {
        require(ID_REGEX.matches(id)) { "功能包 id 不合法：$id" }
        return File(packsRoot, id)
    }

    fun isInstalled(def: PackDef): Boolean {
        val dir = runCatching { dirOf(def.id) }.getOrNull() ?: return false
        val marker = File(dir, "pack.json")
        if (!marker.isFile) return false
        return runCatching {
            val json = JSONObject(marker.readText())
            // A-18：id/version 必须是 JSON 字符串，数字型不许 optString 强转蒙混。
            (json.opt("id") as? String) == def.id &&
                (json.opt("version") as? String) == def.version &&
                SHA256_REGEX.matches((json.opt("dexSha256") as? String)?.trim()?.lowercase().orEmpty()) &&
                File(dir, "plugins.dex").let { it.isFile && it.length() > 0L } &&
                File(dir, "index.html").let { it.isFile && it.length() > 0L }
        }.getOrDefault(false)
    }

    /** 已安装包占用的磁盘大小（字节），未安装返回 0。 */
    fun installedSize(id: String): Long {
        val dir = runCatching { dirOf(id) }.getOrNull() ?: return 0L
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /**
     * 下载并安装；[onProgress] 回调 0..1，未知总长时为 -1。
     * 失败抛异常：半成品 zip / staging 一律清掉，旧版本在新包校验
     * 全部通过前不动（A-18 两头落空修复，见 swap 段）。
     */
    suspend fun install(def: PackDef, onProgress: (Float) -> Unit): Unit = withContext(Dispatchers.IO) {
        // C-02/A-34/A-19 安装侧：注册表条目必须与 core 信任表登记一致，
        // 未登记者（kernel 等）即使被加进注册表也装不进来。
        val trust = PackTrust.entryOf(def.id)
            ?: throw IllegalStateException("插件「${def.name}」未在宿主信任表登记，已拒绝安装")
        if (trust.version != def.version || trust.entryClass != def.entryClass) {
            throw IllegalStateException("插件「${def.name}」注册表与宿主信任表不一致，已拒绝安装")
        }
        // C-02：整包哈希为空/格式不对 = 未完成完整性登记，明确拒绝，
        // 不把空值当通过。先跑包 CI 回填 zipSha256 再发 App（见 PackDef.sha256 注释）。
        val pinnedZipSha = trust.zipSha256.trim().lowercase()
        if (!SHA256_REGEX.matches(pinnedZipSha)) {
            throw IllegalStateException(
                "插件「${def.name}」尚未完成完整性登记（缺少整包 SHA-256），已拒绝安装；请更新应用后再试",
            )
        }
        if (!def.downloadUrl.startsWith("https://", ignoreCase = true)) {
            throw IllegalStateException("插件「${def.name}」下载地址不是 https，已拒绝安装")
        }

        packsRoot.mkdirs()
        cacheDir.mkdirs()
        val zipFile = File(cacheDir, "${def.id}.zip.part")
        val target = dirOf(def.id)
        val staging = File(packsRoot, "${def.id}.staging")
        val backup = File(packsRoot, "${def.id}.old")
        try {
            healLeftover(target, staging, backup)
            downloadLimited(def, zipFile, onProgress)

            // 整包校验：信任表钉死哈希必须匹配；注册表兼容字段非空时同样必须匹配。
            val actualZipSha = sha256Hex(zipFile)
            if (actualZipSha != pinnedZipSha) {
                throw IllegalStateException("插件包 SHA-256 与宿主信任表不符，已拒绝安装")
            }
            if (def.sha256.isNotBlank() && !actualZipSha.equals(def.sha256.trim(), ignoreCase = true)) {
                throw IllegalStateException("插件包 SHA-256 不符，已拒绝安装")
            }

            staging.mkdirs()
            unzipSafely(zipFile, staging)
            verifyStaging(def, trust, staging)

            // A-18：先把旧包 rename 到 .old 备份，再把 staging 换上；
            // 换入失败时把备份 rename 回来，旧包不丢。进程被杀留下的
            // .old 由下次 install 的 healLeftover 自愈。
            if (target.exists()) {
                backup.deleteRecursively()
                if (!target.renameTo(backup)) {
                    throw IllegalStateException("插件更新失败：旧包无法暂存，已保留原版本")
                }
            }
            if (!staging.renameTo(target)) {
                val restored = !backup.exists() || backup.renameTo(target)
                throw IllegalStateException(
                    if (restored) "插件装入失败，已保留原版本"
                    else "插件装入失败且原版本恢复失败，备份保留在 ${backup.name}，请重试安装",
                )
            }
            backup.deleteRecursively()
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        } finally {
            // C-10/A-17：下载段抛错/超限中止也不留半成品 zip。
            zipFile.delete()
        }
    }

    /**
     * 卸载（含 staging/.old 残留）。返回是否真的删干净，
     * 调用方据此提示，不再无条件报「已删除」（A-18）。
     */
    fun uninstall(id: String): Boolean {
        val dir = runCatching { dirOf(id) }.getOrNull() ?: return false
        val staging = File(packsRoot, "$id.staging")
        val backup = File(packsRoot, "$id.old")
        staging.deleteRecursively()
        backup.deleteRecursively()
        val removed = !dir.exists() || dir.deleteRecursively()
        return removed && !dir.exists() && !staging.exists() && !backup.exists()
    }

    /** 上次安装被杀/失败的残留自愈：target 缺失但 .old 在 = 恢复旧包；两者都在 = 删 .old。 */
    private fun healLeftover(target: File, staging: File, backup: File) {
        staging.deleteRecursively()
        if (backup.exists()) {
            if (!target.exists()) {
                backup.renameTo(target)
            } else {
                backup.deleteRecursively()
            }
        }
    }

    /**
     * C-10/A-17：边下边限 20MiB。contentLength 预检 + 流式计数，
     * 超限立即中止（partial 由 install 的 finally 删除），不再全量落盘后才查。
     */
    private fun downloadLimited(def: PackDef, zipFile: File, onProgress: (Float) -> Unit) {
        val request = Request.Builder().url(def.downloadUrl).build()
        http.newCall(request).execute().use { response ->
            if (!response.request.url.isHttps) {
                throw IllegalStateException("插件下载被重定向到非 https 地址，已中止")
            }
            if (!response.isSuccessful) throw IllegalStateException("下载失败（HTTP ${response.code}）")
            val body = response.body ?: throw IllegalStateException("下载内容为空")
            val total = body.contentLength()
            if (total > MAX_PACK_BYTES) throw IllegalStateException("插件包超过上限（20MB），已中止下载")
            var done = 0L
            body.byteStream().use { input ->
                FileOutputStream(zipFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        done += read
                        if (done > MAX_PACK_BYTES) {
                            throw IllegalStateException("插件包超过上限（20MB），已中止下载")
                        }
                        output.write(buffer, 0, read)
                        onProgress(if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else -1f)
                    }
                }
            }
            if (done == 0L) throw IllegalStateException("下载内容为空")
        }
    }

    /**
     * 解压后、换入前的整包核对（A-18/A-34 安装侧）：
     * id/version 字符串型且与注册表一致；pack.json 自声明的 host* 特权、
     * permissions、pluginHeaders 方法面必须是信任表子集，多声明即拒绝
     * （宿主运行时同样只认信任表，这里提前 loud 失败）；关键文件齐全；
     * dexSha256 声明与实算一致（信任表钉死 dex 哈希存在时还须与之相符，
     * 为空时整包 zip 哈希已传递钉死 dex，见 install）。
     */
    private fun verifyStaging(def: PackDef, trust: PackTrustEntry, staging: File) {
        val marker = File(staging, "pack.json")
        if (!marker.isFile) throw IllegalStateException("插件缺少 pack.json")
        val json = runCatching { JSONObject(marker.readText()) }.getOrElse {
            throw IllegalStateException("插件 pack.json 无法解析")
        }
        val markerId = json.opt("id") as? String
        val markerVersion = json.opt("version") as? String
        if (markerId != def.id || markerVersion != def.version) {
            throw IllegalStateException("插件包与注册表不符：$markerId v$markerVersion")
        }

        for ((flag, hostPlugin) in HOST_FLAGS) {
            if (json.optBoolean(flag, false) && !trust.allowsHostPlugin(hostPlugin)) {
                throw IllegalStateException("插件声明了未被宿主授予的特权 $flag，已拒绝安装")
            }
        }

        if (json.has("permissions")) {
            val permissions = json.optJSONArray("permissions")
                ?: throw IllegalStateException("插件 pack.json permissions 格式不对，已拒绝安装")
            for (i in 0 until permissions.length()) {
                val permission = permissions.opt(i) as? String
                if (permission == null || permission !in trust.permissions) {
                    throw IllegalStateException("插件声明了未被宿主授予的权限 $permission，已拒绝安装")
                }
            }
        }

        if (json.has("pluginHeaders")) {
            val headers = json.optJSONArray("pluginHeaders")
                ?: throw IllegalStateException("插件 pack.json pluginHeaders 格式不对，已拒绝安装")
            for (i in 0 until headers.length()) {
                val header = headers.optJSONObject(i)
                    ?: throw IllegalStateException("插件 pack.json pluginHeaders 格式不对，已拒绝安装")
                val pluginId = header.opt("name") as? String
                val allowedMethods = pluginId?.let { trust.pluginMethods[it] }
                    ?: throw IllegalStateException("插件声明了未被宿主授予的桥 $pluginId，已拒绝安装")
                val methods = header.optJSONArray("methods")
                    ?: throw IllegalStateException("插件 pack.json pluginHeaders 格式不对，已拒绝安装")
                for (j in 0 until methods.length()) {
                    val method = methods.optJSONObject(j)?.opt("name") as? String
                    if (method == null || method !in allowedMethods) {
                        throw IllegalStateException("插件声明了未被宿主授予的桥方法 $pluginId.$method，已拒绝安装")
                    }
                }
            }
        }

        val dex = File(staging, "plugins.dex")
        val index = File(staging, "index.html")
        if (!dex.isFile || dex.length() == 0L) throw IllegalStateException("插件缺少 plugins.dex，已拒绝安装")
        if (!index.isFile || index.length() == 0L) throw IllegalStateException("插件缺少 index.html，已拒绝安装")

        val declaredDexSha = (json.opt("dexSha256") as? String)?.trim()?.lowercase().orEmpty()
        if (!SHA256_REGEX.matches(declaredDexSha)) {
            throw IllegalStateException("插件缺少 dexSha256 完整性声明，已拒绝安装")
        }
        val actualDexSha = sha256Hex(dex)
        if (actualDexSha != declaredDexSha) {
            throw IllegalStateException("插件 plugins.dex SHA-256 与 pack.json 声明不符，已拒绝安装")
        }
        val pinnedDexSha = trust.dexSha256.trim().lowercase()
        if (pinnedDexSha.isNotEmpty() && actualDexSha != pinnedDexSha) {
            throw IllegalStateException("插件 plugins.dex SHA-256 与宿主信任表不符，已拒绝安装")
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /**
     * C-10/A-17：解压上限（条目数/单文件/总大小，按实际写出字节计数，
     * 不信 zip 头声明）+ 条目名消毒 + canonical 前缀（带分隔符）防穿越。
     * 重复条目名拒绝（防后写条目覆盖先写的 pack.json/dex 混淆校验）。
     * ZipInputStream 不物化符号链接，链接条目只会落成普通文件。
     */
    private fun unzipSafely(zipFile: File, destDir: File) {
        val destCanonical = destDir.canonicalPath
        val seen = HashSet<String>()
        var entryCount = 0
        var totalBytes = 0L
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw IllegalStateException("插件文件条目过多（>$MAX_ZIP_ENTRIES），已拒绝安装")
                }
                val normalized = sanitizeEntryName(entry.name)
                if (!seen.add(normalized)) {
                    throw IllegalStateException("插件包含重复文件条目：$normalized，已拒绝安装")
                }
                val outFile = File(destDir, normalized)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith(destCanonical + File.separator)) {
                    throw IllegalStateException("插件包含非法路径：${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    var entryBytes = 0L
                    FileOutputStream(outFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            entryBytes += read
                            totalBytes += read
                            if (entryBytes > MAX_ZIP_ENTRY_BYTES) {
                                throw IllegalStateException("插件单文件过大：$normalized，已拒绝安装")
                            }
                            if (totalBytes > MAX_UNZIPPED_BYTES) {
                                throw IllegalStateException("插件解压后超过上限（64MB），已拒绝安装")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        if (entryCount == 0) throw IllegalStateException("插件包是空的，已拒绝安装")
    }

    /** 条目名消毒：拒绝对路径、反斜杠、控制字符与 ./../空段；返回规范相对路径。 */
    private fun sanitizeEntryName(rawName: String): String {
        var name = rawName
        while (name.startsWith("./")) name = name.removePrefix("./")
        if (name.isBlank() || name.startsWith("/") || name.contains('\\') ||
            name.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            throw IllegalStateException("插件包含非法文件条目：$rawName，已拒绝安装")
        }
        val segments = name.trimEnd('/').split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) {
            throw IllegalStateException("插件包含非法文件条目：$rawName，已拒绝安装")
        }
        return segments.joinToString("/")
    }

    companion object {
        /** 下载 zip 上限 20MiB，边下边限（C-10/A-17）。现有最大包约 1.3MB。 */
        const val MAX_PACK_BYTES = 20L * 1024L * 1024L

        /** 解压后总大小上限 64MiB / 单文件 32MiB / 条目数 512，防 zip 炸弹（C-10/A-17）。 */
        const val MAX_UNZIPPED_BYTES = 64L * 1024L * 1024L
        const val MAX_ZIP_ENTRY_BYTES = 32L * 1024L * 1024L
        const val MAX_ZIP_ENTRIES = 512

        private val ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]*$")
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        /** pack.json 特权声明字段 -> 信任表宿主桥名（A-34 安装侧核对）。 */
        private val HOST_FLAGS = listOf(
            "hostBackup" to "HostBackup",
            "hostKernel" to "HostKernel",
            "hostSect" to "HostSect",
            "hostRebirth" to "HostRebirth",
        )
        /**
         * 注册表：新增功能包只加一条定义，本体代码不用改。
         * 芷湘包已于 2026-11-02 按用户决定下架（包内网易云播不了，用户拍板删）；
         * 一键节点包同日立项接棒（SSH 全自动部署 s-ui + VLESS+Reality）。
         */
        val REGISTRY: List<PackDef> = listOf(
            PackDef(
                id = "nodeforge",
                name = "一键节点",
                summary = "填服务器 IP 与 root 密码，一键部署多协议节点（VLESS+Reality 主协议，可加 Hysteria2、TUIC、Shadowsocks 2022 与 Tsubasa 抗丢包隧道）。双引擎：s-ui 面板版（订阅链接、面板绑回环防爆破）或 sing-box 无面板版（无网址，配置直接在终端里看），并按防 DNS/WebRTC 泄露模板生成梦盒配置；可选填 SSH 公钥（可多行全装），装完自动写入并可关闭密码登录；插件自带部署钥匙，密码已关的机器也能连上部署",
                version = "32",
                sizeText = "约 300 KB",
                downloadUrl = "https://github.com/anransu983-sketch/dreambox-asbefore/releases/download/packs/nodeforge-pack-v32.zip",
                entryClass = "com.suanran.pack.nodeforge.NodeForgePackEntry",
            ),
            PackDef(
                id = "iptest",
                name = "IP 测试",
                summary = "IP 查询与纯净度检测：13 个常用检测站经当前代理出口一键打开",
                version = "1",
                sizeText = "约 30 KB",
                downloadUrl = "https://github.com/anransu983-sketch/dreambox-asbefore/releases/download/packs/iptest-pack-v1.zip",
                entryClass = "com.suanran.pack.iptest.IpTestPackEntry",
            ),
            PackDef(
                id = "unlock",
                name = "流媒体解锁",
                summary = "经当前节点出口检测 Netflix / Disney+ / YouTube Premium 的解锁情况与地区；平台判定逻辑放插件里，改版漂移只更新插件不用发版",
                version = "1",
                sizeText = "约 60 KB",
                downloadUrl = "https://github.com/anransu983-sketch/dreambox-asbefore/releases/download/packs/unlock-pack-v1.zip",
                entryClass = "com.suanran.pack.unlock.UnlockPackEntry",
            ),
            PackDef(
                id = "webdav",
                name = "WebDAV 云备份",
                summary = "把全量备份（配置/订阅/设置）存到自己的 WebDAV 网盘：备份包由本体生成与恢复，本插件只管传输；账号密码加密保存在本机",
                version = "1",
                sizeText = "约 120 KB",
                downloadUrl = "https://github.com/anransu983-sketch/dreambox-asbefore/releases/download/packs/webdav-pack-v1.zip",
                entryClass = "com.suanran.pack.webdav.WebDavPackEntry",
            ),
            PackDef(
                id = "sshtty",
                name = "VPS 终端",
                summary = "JuiceSSH 式 SSH 终端：服务器 IP/密码/私钥输一次加密保存，下次点一下直接进终端（xterm + 功能键条）；支持私钥登录，密钥可在插件里生成；另带一键 TQ 测速、一键融合怪、一键 IP 体检（报告默认给 IP 打码）、一键 NodeQuality 全家桶（硬件/IP/网络/回程四合一）（跑完报告链接都自动提取成卡，可复制可直接打开，日志自动洗掉颜色码）与一键调优（Tcpfit 审计版，哈希校验＋可回滚）；迁移备份：口令加密导出/导入全部服务器与私钥，卸载重装/换机可恢复；本机存档解不开时自动隔离自愈；v18：迁移包口令迭代升至 60 万、导入覆盖本机记录会明示计数、构建依赖钉哈希；含 v17 指纹校验前置到认证之前（exec 通道同样受检）、存档原子写、重连竞态修复；含 v16 端口一并隐藏（只剩 user@***）；含 v15 全隐藏 IP 与 v14 仓鼠全家福（随机过日子＋全按钮仓鼠图标、霓虹夜航）；v19：一键 CF（Emby 反代套 Cloudflare＋VLESS+WS 节点共用 443，跑完节点订阅自动导入梦盒）；v20：一键 CF 改纯节点版，不做反代，只出 VLESS+WS 节点（node-hk 走 CF、443，跑完订阅自动导入梦盒）；v21：切到别的软件再回来时终端自动重绘，不再白屏；v22：迁移包导出改为文件存入系统 Download 目录，换机直接选文件导入",
                version = "22",
                sizeText = "约 1.3 MB",
                downloadUrl = "https://github.com/anransu983-sketch/dreambox-asbefore/releases/download/packs/sshtty-pack-v22.zip",
                entryClass = "com.suanran.pack.sshtty.SshTermPackEntry",
            ),
        )
    }
}
