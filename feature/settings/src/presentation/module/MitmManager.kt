package com.suanran.dreambox.feature.settings.presentation.module

import android.content.Context
import android.util.Log
import com.suanran.dreambox.core.bridge.Bridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * MITM 引擎的 Kotlin 侧：管 CA 文件、把已启用模块的脚本/MITM 名单聚合成
 * Rust 引擎配置、启停本地拦截代理（127.0.0.1:18099）。
 *
 * 流量怎么进来：ModuleOverrideBridge 在聚合覆写里把 MITM 域名路由到
 * dreambox-mitm 这个 http 出站（指向本机 18099），引擎解密跑脚本后经
 * dreambox-mitm-up socks 入站回 mihomo 按 IN-NAME 规则走出口组。
 *
 * CA 只在本机生成、只存应用私有目录；装进系统证书库要用户自己确认
 * （root 挂载或系统设置导入），这里不偷偷装。
 */
object MitmManager {
    const val PROXY_PORT = 18099
    const val UPSTREAM_PORT = 18098
    const val PROXY_NAME = "dreambox-mitm"
    const val UPSTREAM_NAME = "dreambox-mitm-up"

    private fun modulesRoot(context: Context): File =
        File(context.applicationContext.filesDir, "modules")

    /**
     * A-16：CA 私钥不再与模块数据同目录，单独放 filesDir/mitm-ca/，
     * 私钥文件收紧为仅属主可读写。旧位置文件首次访问时迁移过来。
     * 18098/18099 回环认证凭据（[credentials]）也放同一目录。
     */
    private fun caDir(context: Context): File =
        File(context.applicationContext.filesDir, "mitm-ca")

    fun caCertFile(context: Context): File {
        migrateLegacyCa(context)
        return File(caDir(context), "mitm-ca-cert.pem")
    }

    private fun caKeyFile(context: Context): File {
        migrateLegacyCa(context)
        return File(caDir(context), "mitm-ca-key.pem")
    }

    private fun migrateLegacyCa(context: Context) {
        val legacyCert = File(modulesRoot(context), "mitm-ca-cert.pem")
        val legacyKey = File(modulesRoot(context), "mitm-ca-key.pem")
        if (!legacyCert.isFile && !legacyKey.isFile) return
        val dir = caDir(context)
        dir.mkdirs()
        runCatching {
            if (legacyCert.isFile && !File(dir, "mitm-ca-cert.pem").isFile) {
                legacyCert.copyTo(File(dir, "mitm-ca-cert.pem"))
            }
            if (legacyKey.isFile && !File(dir, "mitm-ca-key.pem").isFile) {
                legacyKey.copyTo(File(dir, "mitm-ca-key.pem"))
            }
            // 迁移成功后删旧位置，私钥不再留在模块目录。
            if (File(dir, "mitm-ca-cert.pem").isFile) legacyCert.delete()
            if (File(dir, "mitm-ca-key.pem").isFile) legacyKey.delete()
            restrictKeyFile(File(dir, "mitm-ca-key.pem"))
        }.onFailure { Log.w("MitmManager", "CA 迁移失败", it) }
    }

    private val credentialsLock = Any()

    /**
     * 18098/18099 回环认证凭据（仿探针凭据 AppBindingOverride.probeCredentials）：
     * 随机生成一次、持久化在应用私有目录 mitm-ca/mitm-auth.txt（仅属主可读写），
     * 进程内+跨进程文件锁串行、原子写+回读校验。落盘失败直接抛错——返回一份
     * 没落盘的凭据会让覆写/引擎/核心三方各拿一份，MITM 永久 407 还查不出原因。
     *
     * 同一对凭据三处共用：聚合覆写里 dreambox-mitm 出站的 username/password
     * （mihomo 以 Proxy-Authorization 呈现给 18099）、dreambox-mitm-up 入站的
     * users（引擎回拨 18098 时走 RFC1929）、sync() 下发给引擎校验。
     * 凭据不进任何日志。注意导出面：聚合覆写内容与编译后的核心配置里是明文
     * （与探针/控制器 secret 同口径）；聚合覆写在覆写页隐藏且不可复制，但若
     * 备份/分享带走了配置目录，泄露后删掉 mitm-auth.txt 并拨动一次模块开关
     * 重同步即轮换（引擎与覆写同读这一份文件）。
     */
    fun credentials(context: Context): Pair<String, String> =
        synchronized(credentialsLock) {
            val dir = caDir(context)
            dir.mkdirs()
            val file = File(dir, AUTH_FILE)
            RandomAccessFile(File(dir, "$AUTH_FILE.lock"), "rw").use { lockFile ->
                lockFile.channel.lock().use {
                    val existing = runCatching { file.readText().trim() }.getOrNull()
                    val parts = existing?.split(":").orEmpty()
                    if (parts.size == 2 &&
                        parts.all { part -> part.isNotEmpty() && part.none { it.isWhitespace() } }
                    ) {
                        restrictKeyFile(file)
                        parts[0] to parts[1]
                    } else {
                        val random = SecureRandom()
                        fun hex(bytes: Int): String =
                            ByteArray(bytes).also(random::nextBytes)
                                .joinToString("") { "%02x".format(it) }
                        val generated = "mitm" + hex(4) to hex(16)
                        writeAtomically(file, "${generated.first}:${generated.second}")
                        restrictKeyFile(file)
                        val persisted = runCatching { file.readText().trim() }.getOrNull()
                        check(persisted == "${generated.first}:${generated.second}") {
                            "MITM 认证凭据落盘失败"
                        }
                        generated
                    }
                }
            }
        }

    private const val AUTH_FILE = "mitm-auth.txt"

    private fun restrictKeyFile(file: File) {
        if (!file.isFile) return
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    /**
     * A-15：CA 不只看文件存在——解析证书、验有效期、解析私钥。
     * 任一不过都视为无 CA，ensureCa 会备份坏文件后重新生成。
     */
    fun hasCa(context: Context): Boolean = isValidCaPair(caCertFile(context), caKeyFile(context))

    private fun isValidCaPair(certFile: File, keyFile: File): Boolean {
        if (!certFile.isFile || !keyFile.isFile) return false
        return runCatching {
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                as X509Certificate
            cert.checkValidity()
            val keyPem = keyFile.readText()
            val der = Base64.getMimeDecoder().decode(
                keyPem.replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replace("-----BEGIN EC PRIVATE KEY-----", "")
                    .replace("-----END EC PRIVATE KEY-----", "")
                    .trim(),
            )
            // 私钥能被任一常见算法解析即视为结构完整（配对性由引擎启动校验兜底，
            // 启动失败现在会抛错回滚，不再假成功）。
            listOf("EC", "RSA", "Ed25519").any { algo ->
                runCatching {
                    KeyFactory.getInstance(algo).generatePrivate(PKCS8EncodedKeySpec(der))
                }.isSuccess
            }
        }.getOrDefault(false)
    }

    // CA 的 subject 固定（CN=Dreambox Module MITM CA, O=Dreambox），
    // subject_hash_old 只取决于 subject，每台机器生成都一样。
    private const val CA_HASH_NAME = "24682e55.0"

    /**
     * 用户点按钮才走：经 libsu root shell 把 CA 挂进系统证书库。
     * Android 14+ 系统 CA 在 APEX conscrypt，App 进程从 zygote 继承挂载，
     * 所以 bind mount 要进 zygote 的挂载命名空间，只挂自己进程没用。
     * 原有系统证书先全量拷贝再加我们的，绝不让系统 CA 消失。
     * 挂载重启即失效（临时 root 同理），重启后点一次按钮重挂。
     * 返回给用户看的结果文本。
     */
    fun installCaToSystemStore(context: Context): String {
        ensureCa(context)
        val certPath = caCertFile(context).absolutePath
        // A-15：同 hash 名不等于同一张证书（subject 固定、密钥可换），
        // 先比 sha256 指纹，相同才算已装，不同就重新挂载覆盖。
        // A-40：zygote64 与 zygote 两个命名空间都挂；挂前数系统 CA 总数，
        // 拷贝后校验数量不减少才挂载，拷贝残缺直接失败不挂残缺集合。
        // certPath 单引号包裹防空格/特殊字符拼 shell。
        val quotedCertPath = "'" + certPath.replace("'", "'\\''") + "'"
        val script = """
            set -e
            SRC=/apex/com.android.conscrypt/cacerts
            [ -d ${'$'}SRC ] || SRC=/system/etc/security/cacerts
            BEFORE=${'$'}(ls ${'$'}SRC | wc -l)
            SUM=${'$'}(sha256sum $quotedCertPath | cut -d' ' -f1)
            ALREADY=1
            for Z in ${'$'}(pidof zygote64) ${'$'}(pidof zygote); do
              EXIST=${'$'}(nsenter -t ${'$'}Z -m -- sha256sum ${'$'}SRC/$CA_HASH_NAME 2>/dev/null | cut -d' ' -f1 || true)
              [ "${'$'}EXIST" = "${'$'}SUM" ] || ALREADY=0
            done
            if [ ${'$'}ALREADY = 1 ]; then
              echo CA_ALREADY
              exit 0
            fi
            D=/data/local/tmp/dreambox-ca
            rm -rf ${'$'}D; mkdir -p ${'$'}D
            cp ${'$'}SRC/* ${'$'}D/
            cp $quotedCertPath ${'$'}D/$CA_HASH_NAME
            AFTER=${'$'}(ls ${'$'}D | wc -l)
            if [ ${'$'}AFTER -lt ${'$'}BEFORE ]; then
              echo CA_COPY_INCOMPLETE before=${'$'}BEFORE after=${'$'}AFTER
              exit 1
            fi
            chmod 644 ${'$'}D/*
            chcon -R u:object_r:system_file:s0 ${'$'}D 2>/dev/null || true
            for Z in ${'$'}(pidof zygote64) ${'$'}(pidof zygote); do
              nsenter -t ${'$'}Z -m -- mount --bind ${'$'}D /apex/com.android.conscrypt/cacerts 2>/dev/null || true
              nsenter -t ${'$'}Z -m -- mount --bind ${'$'}D /system/etc/security/cacerts 2>/dev/null || true
            done
            for Z in ${'$'}(pidof zygote64) ${'$'}(pidof zygote); do
              NOW=${'$'}(nsenter -t ${'$'}Z -m -- sha256sum ${'$'}SRC/$CA_HASH_NAME 2>/dev/null | cut -d' ' -f1 || true)
              [ "${'$'}NOW" = "${'$'}SUM" ] || { echo CA_VERIFY_FAIL; exit 1; }
            done
            echo CA_MOUNT_OK
        """.trimIndent()
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        val result = com.topjohnwu.superuser.Shell.cmd(script).to(stdout, stderr).exec()
        val out = (stdout + stderr).joinToString("\n")
        return when {
            out.contains("CA_ALREADY") -> "CA 已在系统证书库里（指纹一致），不用重复装"
            out.contains("CA_MOUNT_OK") ->
                "CA 已装进系统证书库，强停目标 App 后重开生效（重启后需重装）"
            out.contains("CA_COPY_INCOMPLETE") ->
                "装 CA 失败：系统证书拷贝不完整，已中止挂载（系统 CA 未受影响）"
            !result.isSuccess -> "装 CA 失败（root 没授权或挂载被拒）：${out.take(200)}"
            else -> "装 CA 结果未知：${out.take(200)}"
        }
    }

    /** 没有 CA（或现有 CA 损坏/过期/不配对）就生成一份。返回证书 PEM。 */
    fun ensureCa(context: Context): String {
        val certFile = caCertFile(context)
        val keyFile = caKeyFile(context)
        if (isValidCaPair(certFile, keyFile)) return certFile.readText()
        // A-15：坏 CA 先改名保留（可排查），再重新生成，不静默覆盖。
        val stamp = System.currentTimeMillis()
        if (certFile.isFile) {
            runCatching { certFile.renameTo(File(certFile.parentFile, "mitm-ca-cert.pem.invalid-$stamp")) }
        }
        if (keyFile.isFile) {
            runCatching { keyFile.renameTo(File(keyFile.parentFile, "mitm-ca-key.pem.invalid-$stamp")) }
        }
        // 已知跟进：直调 native 改走 Bridge.requireReady() 门控。
        val result = JSONObject(Bridge.requireReady().nativeMitmGenerateCa())
        result.optString("error").takeIf { it.isNotEmpty() }?.let {
            throw IllegalStateException("生成 MITM CA 失败：$it")
        }
        caDir(context).mkdirs()
        writeAtomically(certFile, result.getString("certPem"))
        writeAtomically(keyFile, result.getString("keyPem"))
        restrictKeyFile(keyFile)
        check(isValidCaPair(certFile, keyFile)) { "生成的 MITM CA 校验不通过" }
        return certFile.readText()
    }

    private fun writeAtomically(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    /**
     * 按已启用模块同步引擎：有脚本就（重）启动，没有就停。
     * 返回状态 JSON 文本（running/connections/scriptRuns/lastError）。
     */
    fun sync(context: Context, enabled: List<ModuleDef>): String {
        val withScripts = enabled.filter { it.scriptings.isNotEmpty() }
        if (withScripts.isEmpty()) {
            Bridge.requireReady().nativeMitmStop()
            return Bridge.requireReady().nativeMitmStatus()
        }
        ensureCa(context)
        val scripts = JSONArray()
        val includes = LinkedHashSet<String>()
        val excludes = LinkedHashSet<String>()
        for (def in withScripts) {
            includes += def.mitmIncludes
            excludes += def.mitmExcludes
            for (scripting in def.scriptings) {
                scripts.put(
                    JSONObject()
                        .put("moduleId", def.id)
                        .put("name", scripting.name)
                        .put("phase", scripting.phase)
                        .put("matchRegex", scripting.match)
                        .put("script", scripting.script)
                        .put("scriptUrl", scripting.scriptUrl)
                        // B-09：下发期望哈希，空串引擎跳过校验（serde
                        // camelCase 对应 Rust script_sha256）。
                        .put("scriptSha256", scripting.scriptSha256)
                        .put("argument", def.renderArgument(scripting.argument))
                        .put("binaryBody", scripting.binaryBody)
                        .put("bodyRequired", scripting.bodyRequired)
                        .put("timeoutSecs", scripting.timeoutSecs),
                )
            }
        }
        // 回环认证：引擎校验 18099 的 Proxy-Authorization、回拨 18098 时
        // 出示同一对凭据。凭据取不到/落盘失败抛错，调用方回滚开关，
        // 不启动无认证引擎。凭据本身不进日志（下方日志只打 running）。
        val (authUsername, authPassword) = credentials(context)
        val config = JSONObject()
            .put("caCertPem", caCertFile(context).readText())
            .put("caKeyPem", caKeyFile(context).readText())
            .put("hostnamesInclude", JSONArray(includes.toList()))
            .put("hostnamesExclude", JSONArray(excludes.toList()))
            .put("scripts", scripts)
            .put("storeDir", modulesRoot(context).absolutePath)
            .put("authUsername", authUsername)
            .put("authPassword", authPassword)
        val status = Bridge.requireReady().nativeMitmStart(config.toString())
        // A-05：引擎没跑起来就抛错，调用方回滚开关，不再报“已启用”假成功。
        // A-30：日志不再打完整 status。
        val statusJson = runCatching { JSONObject(status) }.getOrNull()
        Log.d(
            "MitmManager",
            "sync modules=${withScripts.map { it.id }} running=${statusJson?.optBoolean("running")}",
        )
        if (statusJson?.optBoolean("running") != true) {
            val error = statusJson?.optString("lastError")?.takeIf { it.isNotEmpty() }
            throw IllegalStateException("MITM 引擎启动失败${error?.let { "：$it" } ?: ""}")
        }
        return status
    }

    fun status(): String = Bridge.requireReady().nativeMitmStatus()

    /** 详情卡状态行：引擎计数一句话，定位「广告还在」是没拦截还是脚本没跑。 */
    fun statusText(): String = runCatching {
        val json = JSONObject(status())
        val running = json.optBoolean("running")
        val connections = json.optLong("connections")
        val intercepted = json.optLong("intercepted")
        val scriptRuns = json.optLong("scriptRuns")
        val scriptErrors = json.optLong("scriptErrors")
        val authRejected = json.optLong("authRejected")
        val lastError = json.optString("lastError")
        buildString {
            append(if (running) "MITM 引擎运行中" else "MITM 引擎未运行")
            append(" · 连接 $connections · 解密 $intercepted · 脚本跑 $scriptRuns 次")
            if (scriptErrors > 0) append(" · 脚本错 $scriptErrors 次")
            if (authRejected > 0) {
                append(" · 认证拒 $authRejected 次（旧覆写未带凭据时拨动一次模块开关重同步）")
            }
            if (lastError.isNotEmpty()) append("\n最近错误：$lastError")
        }
    }.getOrElse { "MITM 状态读取失败：${it.message}" }

    /** 自检补充：引擎状态 + 18099 端口 + 启动日志里的 reload 结果。 */
    fun selfCheck(context: Context): String {
        val portOk = runCatching {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", PROXY_PORT), 1500)
                true
            }
        }.getOrDefault(false)
        val reloadLines = listOf(
            "local_tun_startup.log",
            "local_http_startup.log",
            "root_tun_startup.log",
        ).flatMap { name ->
            val file = File(context.filesDir, name)
            if (!file.exists()) {
                emptyList()
            } else {
                runCatching { file.readLines() }.getOrDefault(emptyList())
                    .takeLast(6)
                    .map { "$name: $it" }
            }
        }
        return statusText() + "\n18099 端口：" + if (portOk) "通" else "不通" +
            "\n重载日志：\n" + if (reloadLines.isEmpty()) "（无）" else reloadLines.joinToString("\n")
    }

    /** mitm.log 尾部（给用户复制发回来定位）。 */
    fun logTail(context: Context): String {
        val file = File(modulesRoot(context), "mitm.log")
        if (!file.isFile) return "（暂无 mitm.log）"
        val text = file.readText()
        return if (text.length > 8000) text.takeLast(8000) else text
    }

    /** App 启动时按磁盘上的开关状态恢复引擎（覆写规则还在，引擎不能缺席）。 */
    fun syncFromDisk(context: Context) {
        runCatching {
            val enabled = ModuleStore(context).listInstalled()
                .filter { it.enabled }
                .map { it.def }
            sync(context, enabled)
        }.onFailure { Log.w("MitmManager", "syncFromDisk failed", it) }
    }
}
