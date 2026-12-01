package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

/**
 * CN IP 直连覆写（1.220 借鉴 BoxProxy 的 CNIP 分流）：给编译配置注入 CN IP 规则集
 * 并把 `RULE-SET,__cn_ip__,DIRECT` 顶到规则最前，国内 IP 在核心规则层直接直连，
 * 不再绕代理节点。订阅自带 GEOIP CN 直连时本规则只是同义重复，不改变结果。
 *
 * 顺序保证：本覆写排在 [AppBindingOverride] 之前执行，隔离覆写随后把
 * PROCESS-NAME 绑定规则顶到更前面，绑定应用永远先命中隔离规则，
 * 不会被 CN 直连带出直连出口。
 */
object CnDirectOverride {
    const val FILE_NAME = "__cn_direct__.js"
    private const val PROVIDER_NAME = "__cn_ip__"
    private const val PROVIDER_URL =
        "https://github.com/MetaCubeX/meta-rules-dat/raw/meta/geo/geoip/cn.mrs"

    private val downloading = AtomicBoolean(false)

    /**
     * 1.221：规则集文件不在时绝不在启动路径上同步下载——createSpec 在 RootTun
     * binder 线程里跑，同步下载会把整个启动拖住。文件缺失时本轮跳过 CN 直连并
     * 后台下载，下一次启动/重载文件就位后自动生效；空文件（上次下载中断的残留）
     * 按缺失处理，避免把坏文件喂给核心。
     */
    fun materialize(profileDir: File): OverrideSpec? {
        profileDir.mkdirs()
        val providerFile = File(profileDir, "rule_provider/cn-ip.mrs")
        providerFile.parentFile?.mkdirs()
        if (!providerFile.isFile || providerFile.length() == 0L) {
            if (providerFile.exists()) providerFile.delete()
            startBackgroundDownload(providerFile)
            Timber.i("CnDirectOverride provider missing, skip this start and download in background")
            return null
        }
        val file = File(profileDir, FILE_NAME)
        file.writeText(buildScript(providerFile.absolutePath))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    fun buildScript(providerPath: String): String {
        val escapedPath = providerPath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            |function main(profile) {
            |  var providers = profile["rule-providers"];
            |  if (!providers || typeof providers !== "object") providers = {};
            |  if (!providers["$PROVIDER_NAME"]) {
            |    providers["$PROVIDER_NAME"] = {
            |      type: "http",
            |      behavior: "ipcidr",
            |      format: "mrs",
            |      interval: 86400,
            |      path: "$escapedPath",
            |      url: "$PROVIDER_URL"
            |    };
            |  }
            |  profile["rule-providers"] = providers;
            |  var rule = "RULE-SET,$PROVIDER_NAME,DIRECT";
            |  var rules = Array.isArray(profile.rules) ? profile.rules : [];
            |  if (rules.indexOf(rule) < 0) {
            |    rules.unshift(rule);
            |  }
            |  profile.rules = rules;
            |  return profile;
            |}
            """.trimMargin()
    }

    private fun startBackgroundDownload(target: File) {
        if (!downloading.compareAndSet(false, true)) return
        Thread(
                {
                    try {
                        downloadTo(target)
                    } finally {
                        downloading.set(false)
                    }
                },
                "cn-direct-provider-download",
            )
            .apply {
                isDaemon = true
                start()
            }
    }

    private fun downloadTo(target: File) {
        runCatching {
                val temp = File(target.parentFile, target.name + ".tmp")
                val conn = URL(PROVIDER_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 30_000
                conn.connect()
                if (conn.responseCode != 200) {
                    Timber.w("CnDirectOverride provider download http ${conn.responseCode}")
                    return@runCatching
                }
                conn.inputStream.use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                if (temp.length() == 0L) {
                    temp.delete()
                    return@runCatching
                }
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
                Timber.i("CnDirectOverride provider downloaded bytes=${target.length()}")
            }
            .onFailure { error -> Timber.w(error, "CnDirectOverride provider download failed") }
    }
}
