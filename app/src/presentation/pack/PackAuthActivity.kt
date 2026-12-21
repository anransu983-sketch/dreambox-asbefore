package com.suanran.dreambox.presentation.pack

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.suanran.dreambox.core.pack.PackAuthBus

/**
 * 通用网页授权壳（宿主预声明，给所有功能包共用）：
 * 打开包指定的登录页，用户完成登录后点「完成」，把该站 Cookie 回给包。
 *
 * C-20 加固：只打开 https 公网地址（PackAuthBus.isAllowedAuthUrl）；
 * 顶部明示目标域名防钓鱼壳；导航只许 https；完成时若页面已跳到与
 * 目标无关的域名，先向用户确认再回传目标站 Cookie；回调带一次性
 * token，只有本壳能完成。
 */
class PackAuthActivity : Activity() {

    private lateinit var webView: WebView
    private var targetUrl: String = ""
    private var token: String? = null
    private var finished = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetUrl = intent.getStringExtra(PackAuthBus.EXTRA_URL).orEmpty()
        token = intent.getStringExtra(PackAuthBus.EXTRA_TOKEN)
        val titleText = intent.getStringExtra(PackAuthBus.EXTRA_TITLE) ?: "登录"
        if (!PackAuthBus.isAllowedAuthUrl(targetUrl) || token.isNullOrBlank()) {
            PackAuthBus.complete(token, "")
            finish()
            return
        }
        val targetHost = Uri.parse(targetUrl).host.orEmpty()
        title = titleText

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val hostLabel = TextView(this).apply {
            text = "登录站点：$targetHost（请确认域名无误再输入凭据）"
            setPadding(32, 24, 32, 8)
        }
        root.addView(hostLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val doneButton = Button(this).apply {
            text = "完成"
            setOnClickListener { complete() }
        }
        root.addView(doneButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        webView = WebView(this)
        root.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { gravity = Gravity.FILL })
        setContentView(root)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                // 授权流程只许 https 跳转；http/intent/file 等一律吞掉。
                return uri.scheme != "https"
            }
        }
        // 不开第三方 Cookie：登录站自身的 Cookie 不需要第三方放行。
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        webView.loadUrl(targetUrl)
    }

    private fun complete() {
        if (finished) return
        val targetHost = Uri.parse(targetUrl).host.orEmpty()
        val currentHost = webView.url?.let { Uri.parse(it).host }.orEmpty()
        val related = currentHost == targetHost ||
            currentHost.endsWith(".$targetHost") || targetHost.endsWith(".$currentHost")
        if (!related && currentHost.isNotBlank()) {
            AlertDialog.Builder(this)
                .setTitle("页面已跳转")
                .setMessage("当前页面在 $currentHost，与登录站点 $targetHost 不同。仍要把 $targetHost 的登录状态返回给插件吗？")
                .setPositiveButton("返回") { _, _ -> finishWithCookies() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        finishWithCookies()
    }

    private fun finishWithCookies() {
        if (finished) return
        finished = true
        CookieManager.getInstance().flush()
        val cookies = CookieManager.getInstance().getCookie(targetUrl).orEmpty()
        PackAuthBus.complete(token, cookies)
        finish()
    }

    override fun onDestroy() {
        if (!finished) {
            finished = true
            PackAuthBus.complete(token, "")
        }
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
