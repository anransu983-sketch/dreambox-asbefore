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
