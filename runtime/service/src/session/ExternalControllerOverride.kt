package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.tencent.mmkv.MMKV
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/**
 * 本地控制器覆写（1.253）：编译运行配置时，若配置本身没写
 * external-controller，就补一个 127.0.0.1:9090（仅本机回环），让工具箱
 * 的规则命中诊断与连接查看能读到本地控制器；配置自带控制器时不动。
 *
 * 动机：1.252 真机反馈规则命中一直报未核——用户订阅配置里没开控制器，
 * 诊断页只能读 9090。补在编译层而不是改用户订阅：用户配置原样不动，
 * 下次订阅更新也不会被冲掉；关代理即失效，不留常驻端口。
 *
 * A-14 安全收紧：Android 上任意本机应用都能连 loopback，无 secret 的
 * 9090 等于把连接列表/规则命中/切节点/关连接开放给所有应用。因此：
 * - 本地补的 9090 必须带 secret。secret 随机生成一次、持久化在 MMKV
 *   （[SECRET_STORE_ID]/[SECRET_KEY]，多进程模式），不进日志；诊断等
 *   本机消费者应读同一键并带 `Authorization: Bearer <secret>` 请求。
 * - 订阅自带非回环监听（如 0.0.0.0:9090）且无 secret 时，改写为
 *   127.0.0.1 同端口并补 secret，绝不原样暴露到局域网；自带 secret 的
 *   非回环监听视为用户显式配置（局域网面板），保留不动。
 * - 订阅自带回环监听但无 secret 时同样补 secret。
 * - 配置只有 external-controller-unix / -tls 时不再额外补 TCP 9090，
 *   不平白多开监听面（A-45）；已存在的 TCP/TLS 监听仍按上面规则收紧。
 *
 * 注意：生成的脚本文件内嵌 secret，位于 profileDir；导出/备份配置目录
 * 会一并带走，泄露后应清除 MMKV 中的 secret 键以轮换（下次 materialize
 * 重新生成）。
 */
object ExternalControllerOverride {
    const val FILE_NAME = "__external_controller__.js"
    const val CONTROLLER = "127.0.0.1:9090"

    /** 本机消费者读取本地控制器 secret 的 MMKV 位置（与诊断页约定）。 */
    const val SECRET_STORE_ID = "settings"
    const val SECRET_KEY = "localControllerSecret"

    private val secretLock = Any()

    fun materialize(profileDir: File): OverrideSpec {
        profileDir.mkdirs()
        val file = File(profileDir, FILE_NAME)
        writeAtomically(file, buildScript(localControllerSecret()))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    /**
     * 读取（或首次生成并持久化）本地控制器 secret。生成后回读校验，
     * 写失败直接抛错而不是生成一份消费者读不到的 secret 静默断诊断。
     * 不记录 secret 本身到任何日志。
     */
    fun localControllerSecret(): String = synchronized(secretLock) {
        val store = MMKV.mmkvWithID(SECRET_STORE_ID, MMKV.MULTI_PROCESS_MODE)
        val existing = store.decodeString(SECRET_KEY, "").orEmpty().trim()
        if (existing.isNotEmpty()) return@synchronized existing
        val generated = ByteArray(24).also(SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it) }
        store.encode(SECRET_KEY, generated)
        check(store.decodeString(SECRET_KEY, "").orEmpty() == generated) {
            "failed to persist local controller secret"
        }
        generated
    }

    fun buildScript(secret: String): String {
        // secret 为本机生成的 hex；仍做转义防调用方传入异常字符拆坏脚本。
        val escaped = secret.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
        |function main(profile) {
        |  var localSecret = "$escaped";
        |  function isLoopbackHost(host) {
        |    host = String(host || "").trim().toLowerCase();
        |    if (host.charAt(0) === "[" && host.charAt(host.length - 1) === "]") {
        |      host = host.slice(1, -1);
        |    }
        |    return host === "localhost" || host === "::1" || host.indexOf("127.") === 0;
        |  }
        |  // 解析 "host:port" / "[v6]:port" / 裸端口；解析不出返回 null。
        |  function parseController(value) {
        |    var text = String(value).trim();
        |    if (!text) return null;
        |    var host = "";
        |    var portText = "";
        |    if (text.charAt(0) === "[") {
        |      var close = text.indexOf("]");
        |      if (close < 0 || text.charAt(close + 1) !== ":") return null;
        |      host = text.slice(0, close + 1);
        |      portText = text.slice(close + 2);
        |    } else {
        |      var colon = text.lastIndexOf(":");
        |      if (colon < 0) { host = ""; portText = text; }
        |      else { host = text.slice(0, colon); portText = text.slice(colon + 1); }
        |    }
        |    var port = parseInt(portText, 10);
        |    if (!(port >= 1 && port <= 65535) || String(port) !== portText.trim()) return null;
        |    return { host: host, port: port };
        |  }
        |  var hasSecret = typeof profile.secret === "string" && profile.secret.trim() !== "";
        |  // 收紧一个已存在的监听：无 secret 的非回环监听改回环并补 secret；
        |  // 无 secret 的回环监听只补 secret；带 secret 的原样保留（用户显式配置）。
        |  function tighten(key) {
        |    var value = profile[key];
        |    if (!value) return false;
        |    if (hasSecret) return true;
        |    var parsed = parseController(value);
        |    if (!parsed) {
        |      // 解析不出的监听地址不可信：回环 9090 + secret 兜底，不原样放行。
        |      profile[key] = "127.0.0.1:9090";
        |    } else if (!isLoopbackHost(parsed.host)) {
        |      profile[key] = "127.0.0.1:" + parsed.port;
        |    }
        |    profile.secret = localSecret;
        |    hasSecret = true;
        |    return true;
        |  }
        |  var hasTcp = tighten("external-controller");
        |  var hasTls = tighten("external-controller-tls");
        |  var hasUnix = !!profile["external-controller-unix"];
        |  if (!hasTcp && !hasTls && !hasUnix) {
        |    profile["external-controller"] = "127.0.0.1:9090";
        |    if (!hasSecret) profile.secret = localSecret;
        |  }
        |  return profile;
        |}
        """.trimMargin()
    }

    /** tmp+rename 原子写，避免并发编译读到半截脚本（A-17）。 */
    private fun writeAtomically(file: File, text: String) {
        val dir = file.parentFile
        dir?.mkdirs()
        val tmp = File.createTempFile(file.name + ".", ".tmp", dir)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) throw IOException("atomic rename failed for ${file.name}")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
