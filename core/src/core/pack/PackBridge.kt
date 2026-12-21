package com.suanran.dreambox.core.pack

import android.app.Activity
import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicReference

/**
 * 功能包原生桥契约（宿主侧定义，包内 dex 实现）。
 *
 * 宿主只提供通用能力：WebView 容器、Capacitor 桥协议分发、包的下载/安装/删除。
 * 具体功能（例如芷湘的 HttpBridge / Playback / LocalMusic）全部在包内实现，
 * 通过 [dispatch] 以 JSON 进出；删掉包目录后，包的代码与数据一并消失。
 */
fun interface PackCallback {
    fun onResult(success: Boolean, dataJson: String?, error: String?)
}

/** 给包内 Java 代码用的单值回调（SAM 接口，Java 侧可直接用 lambda）。 */
fun interface PackStringCallback {
    fun onDone(value: String)
}

interface PackBridgeDispatcher {
    /** [emit] 供包向网页推事件（对应 Capacitor 的 notifyListeners）。 */
    fun init(context: Context, emit: (pluginId: String, eventName: String, dataJson: String) -> Unit)

    /** 返回 true 表示该调用已被包接管（同步或异步回调）；false 表示包不处理这个插件/方法。 */
    fun dispatch(pluginId: String, method: String, optionsJson: String, callback: PackCallback): Boolean

    fun release() {}
}

/**
 * 通用网页授权总线：包内代码需要打开一个网页登录/授权页时，经宿主预声明的
 * PackAuthActivity 打开，完成后把该页面的 Cookie 字符串回给包。
 * 包本身没有任何 Activity，这层是宿主给所有包共用的壳。
 */
object PackAuthBus {
    const val ACTIVITY_CLASS = "com.suanran.dreambox.presentation.pack.PackAuthActivity"
    const val EXTRA_URL = "pack_auth_url"
    const val EXTRA_TITLE = "pack_auth_title"
    const val EXTRA_TOKEN = "pack_auth_token"

    private class Pending(val token: String, val done: (String) -> Unit)

    private val pending = AtomicReference<Pending?>(null)

    /**
     * C-20：只许 https 公网登录页（拒 http/file/intent、拒 localhost/
     * 私网/链路本地字面量与 pack.local）；已有未完成请求时新请求直接
     * 以空结果失败，不覆盖先前请求方的回调。
     */
    fun request(activityContext: Context, url: String, title: String, done: (String) -> Unit) {
        if (!isAllowedAuthUrl(url)) {
            done("")
            return
        }
        val token = java.util.UUID.randomUUID().toString()
        val mine = Pending(token, done)
        if (!pending.compareAndSet(null, mine)) {
            done("")
            return
        }
        val intent = Intent().apply {
            setClassName(activityContext.packageName, ACTIVITY_CLASS)
            putExtra(EXTRA_URL, url)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_TOKEN, token)
            if (activityContext !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { activityContext.startActivity(intent) }.onFailure {
            pending.compareAndSet(mine, null)
            done("")
        }
    }

    /** Java 友好版：包内代码经此发起网页授权。 */
    fun requestJava(activityContext: Context, url: String, title: String, done: PackStringCallback) {
        request(activityContext, url, title) { done.onDone(it) }
    }

    /**
     * 只有持有本次请求一次性 token 的授权壳能完成回调；进程内其它代码
     * （含功能包 dex）无 token 调不进来。token 用后即废。
     */
    fun complete(token: String?, cookies: String) {
        val current = pending.get() ?: return
        if (token.isNullOrBlank() || token != current.token) return
        if (pending.compareAndSet(current, null)) {
            current.done(cookies)
        }
    }

    fun isAllowedAuthUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".localhost")) return false
        // IP 字面量只许公网地址：私网/回环/链路本地/组播一律拒。
        val ip = parseIpLiteral(host) ?: return true // 域名交给 TLS 与系统解析
        return !ip.isLoopbackAddress && !ip.isSiteLocalAddress &&
            !ip.isLinkLocalAddress && !ip.isMulticastAddress && !ip.isAnyLocalAddress
    }

    private fun parseIpLiteral(host: String): java.net.InetAddress? {
        val isV4 = host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        val isV6 = host.contains(':')
        if (!isV4 && !isV6) return null
        return runCatching { java.net.InetAddress.getByName(host) }.getOrNull()
    }
}
