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
import android.util.JsonReader
import android.util.JsonToken
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.suanran.dreambox.core.util.ToolboxPrefs
import com.suanran.dreambox.runtime.service.session.ExternalControllerOverride
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import org.json.JSONObject

/**
 * 实时浮窗（1.254，Surge 工具页 DOWNLOAD/UPLOAD/REQUESTS 悬浮窗的借鉴）。
 *
 * 一块可拖动的黑色小条，悬在所有应用上面，每秒刷新：
 * 下行速度、上行速度、当前活跃请求数。代理没开时显示“代理未运行”。
 *
 * 数据读本地 mihomo external-controller（127.0.0.1:9090，见
 * [ExternalControllerOverride.CONTROLLER]）的 /traffic 与 /connections，
 * 并带本地控制器 secret（`Authorization: Bearer …`，与编译层补的
 * secret 同源）。订阅自带 secret 时本机 secret 对不上，控制器回 401，
 * 浮窗显示“控制器未授权（需 secret）”，不拿 0 或“未运行”糊弄。
 * 拖动搬家（钳制在屏幕内并持久化），长按 600ms 收起浮窗。
 */
class FloatTrafficService : Service() {

    companion object {
        const val ACTION_STOP = "com.suanran.dreambox.toolbox.FLOAT_STOP"
        private const val TAG = "FloatTrafficService"
        private const val CHANNEL_ID = "float_traffic"
        private const val NOTIF_ID = 4202
        private const val TICK_MS = 1000L
        private const val LONG_PRESS_MS = 600L
        private const val POS_PREFS = "float_traffic_pos"
        private const val KEY_POS_X = "x"
        private const val KEY_POS_Y = "y"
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

    // HOME-58：单飞标记，上一轮没读完不叠新线程；代际号防慢旧结果覆盖新数字。
    private val fetchInFlight = AtomicBoolean(false)
    @Volatile
    private var fetchGeneration = 0L
    @Volatile
    private var destroyed = false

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
        // HOME-59：前台服务起不来就不再建浮窗假装正常——关开关并停服，
        // 免得浮窗挂着却随时被系统杀且无任何提示。
        if (!startAsForeground()) {
            Log.w(TAG, "startForeground failed, stopping float window")
            ToolboxPrefs.setFloatWindowEnabled(this, false)
            stopSelf()
            return
        }
        if (!buildOverlay()) {
            ToolboxPrefs.setFloatWindowEnabled(this, false)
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
        destroyed = true
        fetchGeneration++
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
        // HOME-59：恢复上次拖动位置（钳制后），重启不再重置到默认点。
        val prefs = getSharedPreferences(POS_PREFS, MODE_PRIVATE)
        val savedX = prefs.getInt(KEY_POS_X, dp(16f))
        val savedY = prefs.getInt(
            KEY_POS_Y,
            (resources.displayMetrics.heightPixels * 0.25f).toInt(),
        )
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
        }
        clampPosition()
        tv.setOnTouchListener { _, ev -> onTouch(ev) }
        return try {
            wm?.addView(tv, lp)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** HOME-59：坐标钳制在屏幕内，浮窗拖不出屏幕找不回。 */
    private fun clampPosition() {
        val metrics = resources.displayMetrics
        val viewWidth = root?.measuredWidth?.takeIf { it > 0 } ?: dp(160f)
        val viewHeight = root?.measuredHeight?.takeIf { it > 0 } ?: dp(40f)
        lp.x = lp.x.coerceIn(0, (metrics.widthPixels - viewWidth).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(0, (metrics.heightPixels - viewHeight).coerceAtLeast(0))
    }

    private fun persistPosition() {
        getSharedPreferences(POS_PREFS, MODE_PRIVATE)
            .edit()
            .putInt(KEY_POS_X, lp.x)
            .putInt(KEY_POS_Y, lp.y)
            .apply()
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
                    clampPosition()
                    try {
                        wm?.updateViewLayout(root, lp)
                    } catch (_: Exception) {
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRun)
                if (moved) persistPosition()
            }
        }
        return true
    }

    /** 控制器读取结果：区分未运行/未授权/异常/成功，绝不拿 0 冒充。 */
    private sealed interface ControllerResult<out T> {
        data class Ok<T>(val value: T) : ControllerResult<T>
        data object Unauthorized : ControllerResult<Nothing>
        data object NotRunning : ControllerResult<Nothing>
        data class Error(val message: String) : ControllerResult<Nothing>
    }

    /** 读本地控制器：/traffic 取上下行速度，/connections 取活跃请求数。 */
    private fun updateText() {
        // HOME-58：上一轮未完成直接跳过本轮，不再每秒无条件新起线程堆积。
        if (!fetchInFlight.compareAndSet(false, true)) return
        val generation = ++fetchGeneration
        Thread {
            try {
                val traffic = readTraffic()
                val count = readConnectionCount()
                val text = renderText(traffic, count)
                handler.post {
                    // 慢旧线程后完成时不覆盖更新一轮的数字。
                    if (!destroyed && generation == fetchGeneration) {
                        root?.text = text
                    }
                }
            } finally {
                fetchInFlight.set(false)
            }
        }.start()
    }

    private fun renderText(
        traffic: ControllerResult<Pair<Long, Long>>,
        count: ControllerResult<Int>,
    ): String {
        // HOME-56/57 + secret 跟进：401 明确提示需 secret，
        // 连接失败才说未运行，其它异常如实标注，不显示假 0。
        if (traffic is ControllerResult.Unauthorized ||
            count is ControllerResult.Unauthorized
        ) {
            return "控制器未授权（需 secret）"
        }
        return when (traffic) {
            is ControllerResult.Ok -> {
                val (down, up) = traffic.value
                val countText = when (count) {
                    is ControllerResult.Ok -> "${count.value} 请求"
                    else -> "请求数未知"
                }
                "↓ ${formatSpeed(down)} ↑ ${formatSpeed(up)} · $countText"
            }
            is ControllerResult.NotRunning -> when (count) {
                is ControllerResult.Ok -> "流量未知 · ${count.value} 请求"
                else -> "代理未运行"
            }
            is ControllerResult.Error -> when (count) {
                is ControllerResult.Ok -> "流量未知 · ${count.value} 请求"
                else -> "控制器异常（${traffic.message}）"
            }
            is ControllerResult.Unauthorized -> "控制器未授权（需 secret）"
        }
    }

    private fun openControllerConnection(path: String): HttpURLConnection {
        val conn = URL("http://${ExternalControllerOverride.CONTROLLER}$path")
            .openConnection() as HttpURLConnection
        conn.connectTimeout = 800
        conn.readTimeout = 800
        // 本地控制器已加 secret：带 Bearer 请求。读 secret 失败时不带头，
        // 控制器回 401 后浮窗会如实提示未授权。
        runCatching { ExternalControllerOverride.localControllerSecret() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { secret ->
                conn.setRequestProperty("Authorization", "Bearer $secret")
            }
        return conn
    }

    private fun readTraffic(): ControllerResult<Pair<Long, Long>> {
        var conn: HttpURLConnection? = null
        return try {
            conn = openControllerConnection("/traffic")
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_OK -> Unit
                HttpURLConnection.HTTP_UNAUTHORIZED,
                HttpURLConnection.HTTP_FORBIDDEN,
                -> return ControllerResult.Unauthorized
                else -> return ControllerResult.Error("HTTP $code")
            }
            // /traffic 是流式接口：读第一行 JSON 就够，立刻断开。
            val line = conn.inputStream.bufferedReader().readLine()
                ?: return ControllerResult.Error("无数据")
            val json = JSONObject(line)
            // HOME-56：缺字段是异常不是 0，不再 optLong 默认 0 假装没流量。
            if (!json.has("down") || !json.has("up")) {
                return ControllerResult.Error("数据不完整")
            }
            ControllerResult.Ok(json.getLong("down") to json.getLong("up"))
        } catch (_: ConnectException) {
            ControllerResult.NotRunning
        } catch (_: SocketTimeoutException) {
            ControllerResult.NotRunning
        } catch (e: Exception) {
            ControllerResult.Error(e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private fun readConnectionCount(): ControllerResult<Int> {
        var conn: HttpURLConnection? = null
        return try {
            conn = openControllerConnection("/connections")
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_OK -> Unit
                HttpURLConnection.HTTP_UNAUTHORIZED,
                HttpURLConnection.HTTP_FORBIDDEN,
                -> return ControllerResult.Unauthorized
                else -> return ControllerResult.Error("HTTP $code")
            }
            // HOME-58：流式数 connections 数组长度，不再全量下载拼字符串
            // 再 JSONObject 解析（连接多时每秒全量解析耗电耗内存）。
            val count = countConnectionsStreaming(conn)
                ?: return ControllerResult.Error("数据不完整")
            ControllerResult.Ok(count)
        } catch (_: ConnectException) {
            ControllerResult.NotRunning
        } catch (_: SocketTimeoutException) {
            ControllerResult.NotRunning
        } catch (e: Exception) {
            ControllerResult.Error(e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    /** 用 JsonReader 流式跳过其它字段，只数 connections 数组元素。 */
    private fun countConnectionsStreaming(conn: HttpURLConnection): Int? {
        JsonReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                if (name == "connections") {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                        return null
                    }
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                    reader.beginArray()
                    var count = 0
                    while (reader.hasNext()) {
                        reader.skipValue()
                        count++
                    }
                    reader.endArray()
                    return count
                } else {
                    reader.skipValue()
                }
            }
            reader.endObject()
            return null
        }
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

    /** @return 是否成功进入前台；失败由调用方停服，不静默放弃。 */
    private fun startAsForeground(): Boolean {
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
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (first: Exception) {
            Log.w(TAG, "startForeground with type failed, retrying plain", first)
            try {
                startForeground(NOTIF_ID, notif)
                true
            } catch (second: Exception) {
                Log.w(TAG, "startForeground failed", second)
                false
            }
        }
    }
}
