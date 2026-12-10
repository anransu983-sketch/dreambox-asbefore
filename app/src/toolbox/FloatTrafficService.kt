package com.suanran.dreambox.toolbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.suanran.dreambox.core.util.ToolboxPrefs
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import kotlin.math.abs

/**
 * 实时浮窗（1.254，Surge 工具页 DOWNLOAD/UPLOAD/REQUESTS 悬浮窗的借鉴）。
 *
 * 一块可拖动的黑色小条，悬在所有应用上面，每秒刷新：
 * 下行速度、上行速度、当前活跃请求数。代理没开时显示“代理未运行”。
 *
 * 做法照抄桌面宠物（DesktopPetService 已验过的悬浮窗路子）：
 * TYPE_APPLICATION_OVERLAY + 前台服务 specialUse。数据直接读本地
 * mihomo external-controller（127.0.0.1:9090）的 /traffic 与
 * /connections，本配置没开控制器时只显示“代理未运行”，不编数字。
 * 拖动搬家，长按 600ms 收起浮窗（同时关掉工具箱里的开关）。
 */
class FloatTrafficService : Service() {

    companion object {
        const val ACTION_STOP = "com.suanran.dreambox.toolbox.FLOAT_STOP"
        private const val CHANNEL_ID = "float_traffic"
        private const val NOTIF_ID = 4202
        private const val TICK_MS = 1000L
        private const val LONG_PRESS_MS = 600L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: TextView? = null
    private lateinit var lp: WindowManager.LayoutParams

    private var downX = 0f
    private var downY = 0f
    private var startLpX = 0
    private var startLpY = 0
    private var moved = false
    private var longPressed = false

    private val longPressRun = Runnable {
        if (!moved) {
            longPressed = true
            stopFloatWindow()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            updateText()
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        if (!buildOverlay()) {
            stopSelf()
            return
        }
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !ToolboxPrefs.isFloatWindowEnabled(this)) {
            ToolboxPrefs.setFloatWindowEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try {
            root?.let { wm?.removeViewImmediate(it) }
        } catch (_: Exception) {
        }
        root = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopFloatWindow() {
        ToolboxPrefs.setFloatWindowEnabled(this, false)
        stopSelf()
    }

    private fun buildOverlay(): Boolean {
        wm = getSystemService(WindowManager::class.java) ?: return false
        val tv = TextView(this).apply {
            text = "梦盒浮窗 · 读取中…"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            val pad = dp(10f)
            setPadding(pad, dp(7f), pad, dp(7f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18f).toFloat()
                setColor(Color.argb(204, 0, 0, 0))
            }
        }
        root = tv
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16f)
            y = (resources.displayMetrics.heightPixels * 0.25f).toInt()
        }
        tv.setOnTouchListener { _, ev -> onTouch(ev) }
        return try {
            wm?.addView(tv, lp)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun onTouch(ev: MotionEvent): Boolean {
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                startLpX = lp.x
                startLpY = lp.y
                moved = false
                longPressed = false
                handler.postDelayed(longPressRun, LONG_PRESS_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (!moved && (abs(dx) > dp(8f) || abs(dy) > dp(8f))) {
                    moved = true
                    handler.removeCallbacks(longPressRun)
                }
                if (moved) {
                    lp.x = startLpX + dx.toInt()
                    lp.y = startLpY + dy.toInt()
                    try {
                        wm?.updateViewLayout(root, lp)
                    } catch (_: Exception) {
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRun)
            }
        }
        return true
    }

    /** 读本地控制器：/traffic 取上下行速度，/connections 取活跃请求数。 */
    private fun updateText() {
        Thread {
            val (down, up) = readTraffic()
            val count = readConnectionCount()
            val text = if (down == null || up == null) {
                "代理未运行"
            } else {
                "↓ ${formatSpeed(down)} ↑ ${formatSpeed(up)} · $count 请求"
            }
            handler.post { root?.text = text }
        }.start()
    }

    private fun readTraffic(): Pair<Long?, Long?> {
        return runCatching {
            val conn = URL("http://127.0.0.1:9090/traffic").openConnection() as HttpURLConnection
            conn.connectTimeout = 800
            conn.readTimeout = 800
            // /traffic 是流式接口：读第一行 JSON 就够，立刻断开。
            val line = conn.inputStream.bufferedReader().readLine() ?: return null to null
            conn.disconnect()
            val json = JSONObject(line)
            json.optLong("down") to json.optLong("up")
        }.getOrDefault(null to null)
    }

    private fun readConnectionCount(): Int {
        return runCatching {
            val conn = URL("http://127.0.0.1:9090/connections").openConnection() as HttpURLConnection
            conn.connectTimeout = 800
            conn.readTimeout = 800
            val text = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            JSONObject(text).optJSONArray("connections")?.length() ?: 0
        }.getOrDefault(0)
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        return when {
            bytesPerSecond < 1024 -> "$bytesPerSecond B/s"
            bytesPerSecond < 1024 * 1024 -> "%.1f KB/s".format(bytesPerSecond / 1024.0)
            else -> "%.1f MB/s".format(bytesPerSecond / (1024.0 * 1024.0))
        }
    }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics,
        ).toInt()

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "实时浮窗", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent ?: Intent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, FloatTrafficService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("梦盒实时浮窗")
            .setContentText("下行 / 上行 / 请求数，长按浮窗可收起")
            .setSmallIcon(applicationInfo.icon)
            .setContentIntent(openPi)
            .addAction(0, "收起浮窗", stopPi)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }
}
