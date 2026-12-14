package com.suanran.dreambox.feature.settings.presentation.module

import android.content.Context
import android.util.Log
import com.suanran.dreambox.core.bridge.Bridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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

    fun caCertFile(context: Context): File = File(modulesRoot(context), "mitm-ca-cert.pem")

    private fun caKeyFile(context: Context): File = File(modulesRoot(context), "mitm-ca-key.pem")

    fun hasCa(context: Context): Boolean =
        caCertFile(context).isFile && caKeyFile(context).isFile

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
        val script = """
            set -e
            Z=${'$'}(pidof zygote64 || pidof zygote)
            if nsenter -t ${'$'}Z -m -- ls /apex/com.android.conscrypt/cacerts/$CA_HASH_NAME >/dev/null 2>&1; then
              echo CA_ALREADY
              exit 0
            fi
            D=/data/local/tmp/dreambox-ca
            rm -rf ${'$'}D; mkdir -p ${'$'}D
            cp /apex/com.android.conscrypt/cacerts/* ${'$'}D/ 2>/dev/null || cp /system/etc/security/cacerts/* ${'$'}D/
            cp $certPath ${'$'}D/$CA_HASH_NAME
            chmod 644 ${'$'}D/*
            chcon -R u:object_r:system_file:s0 ${'$'}D 2>/dev/null || true
            nsenter -t ${'$'}Z -m -- mount --bind ${'$'}D /apex/com.android.conscrypt/cacerts
            nsenter -t ${'$'}Z -m -- mount --bind ${'$'}D /system/etc/security/cacerts 2>/dev/null || true
            nsenter -t ${'$'}Z -m -- ls /apex/com.android.conscrypt/cacerts/$CA_HASH_NAME >/dev/null && echo CA_MOUNT_OK
        """.trimIndent()
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        val result = com.topjohnwu.superuser.Shell.cmd(script).to(stdout, stderr).exec()
        val out = (stdout + stderr).joinToString("\n")
        return when {
            out.contains("CA_ALREADY") -> "CA 已在系统证书库里，不用重复装"
            out.contains("CA_MOUNT_OK") -> "CA 已装进系统证书库，强停目标 App 后重开生效（重启后需重装）"
            !result.isSuccess -> "装 CA 失败（root 没授权或挂载被拒）：${out.take(200)}"
            else -> "装 CA 结果未知：${out.take(200)}"
        }
    }

    /** 没有 CA 就生成一份。返回证书 PEM（给用户装系统证书用）。 */
    fun ensureCa(context: Context): String {
        val certFile = caCertFile(context)
        val keyFile = caKeyFile(context)
        if (certFile.isFile && keyFile.isFile) return certFile.readText()
        val result = JSONObject(Bridge.nativeMitmGenerateCa())
        result.optString("error").takeIf { it.isNotEmpty() }?.let {
            throw IllegalStateException("生成 MITM CA 失败：$it")
        }
        modulesRoot(context).mkdirs()
        certFile.writeText(result.getString("certPem"))
        keyFile.writeText(result.getString("keyPem"))
        return certFile.readText()
    }

    /**
     * 按已启用模块同步引擎：有脚本就（重）启动，没有就停。
     * 返回状态 JSON 文本（running/connections/scriptRuns/lastError）。
     */
    fun sync(context: Context, enabled: List<ModuleDef>): String {
        val withScripts = enabled.filter { it.scriptings.isNotEmpty() }
        if (withScripts.isEmpty()) {
            Bridge.nativeMitmStop()
            return Bridge.nativeMitmStatus()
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
                        .put("argument", def.renderArgument(scripting.argument))
                        .put("binaryBody", scripting.binaryBody)
                        .put("bodyRequired", scripting.bodyRequired)
                        .put("timeoutSecs", scripting.timeoutSecs),
                )
            }
        }
        val config = JSONObject()
            .put("caCertPem", caCertFile(context).readText())
            .put("caKeyPem", caKeyFile(context).readText())
            .put("hostnamesInclude", JSONArray(includes.toList()))
            .put("hostnamesExclude", JSONArray(excludes.toList()))
            .put("scripts", scripts)
            .put("storeDir", modulesRoot(context).absolutePath)
        val status = Bridge.nativeMitmStart(config.toString())
        Log.d("MitmManager", "sync modules=${withScripts.map { it.id }} status=$status")
        return status
    }

    fun status(): String = Bridge.nativeMitmStatus()

    /** 详情卡状态行：引擎计数一句话，定位「广告还在」是没拦截还是脚本没跑。 */
    fun statusText(): String = runCatching {
        val json = JSONObject(status())
        val running = json.optBoolean("running")
        val connections = json.optLong("connections")
        val intercepted = json.optLong("intercepted")
        val scriptRuns = json.optLong("scriptRuns")
        val scriptErrors = json.optLong("scriptErrors")
        val lastError = json.optString("lastError")
        buildString {
            append(if (running) "MITM 引擎运行中" else "MITM 引擎未运行")
            append(" · 连接 $connections · 解密 $intercepted · 脚本跑 $scriptRuns 次")
            if (scriptErrors > 0) append(" · 脚本错 $scriptErrors 次")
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
                    .filter { it.contains("reload") || it.contains("failed") }
                    .takeLast(4)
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
