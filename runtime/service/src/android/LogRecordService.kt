/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.runtime.service.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.suanran.dreambox.core.util.PollingTimerSpecs
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.service.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class LogRecordService : Service() {
    companion object {
        private const val TAG = "LogRecordService"
        private const val NOTIFICATION_ID = 2001
        private const val CHANNEL_ID = "log_record_channel"
        private const val CHANNEL_NAME = "日志记录"
        private const val LOG_BUFFER_FLUSH_THRESHOLD_CHARS = 8 * 1024
        // D-41: hard caps so long-running recording cannot fill filesDir.
        private const val MAX_LOG_FILE_BYTES = 10L * 1024 * 1024
        private const val MAX_LOG_FILES = 5
        // Pending in-memory buffer cap; beyond this lines are dropped and
        // counted (a marker is written on the next successful flush).
        private const val MAX_PENDING_BUFFER_CHARS = 256 * 1024
        private const val ACTION_START = "com.suanran.dreambox.LOG_START"
        private const val ACTION_STOP = "com.suanran.dreambox.LOG_STOP"

        const val LOG_DIR = "logs"
        const val LOG_PREFIX = ""
        const val LOG_SUFFIX = ".log"

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        var currentLogFileName: String? = null
            private set

        @Volatile
        private var instance: LogRecordService? = null

        fun start(context: Context) {
            val intent =
                Intent(context, LogRecordService::class.java).apply { action = ACTION_START }
            // D-41: background FGS-start restrictions can throw here; do not
            // crash the caller, and do not pretend recording started.
            runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                }
                .onFailure { error -> Timber.tag(TAG).w(error, "Log recording start rejected") }
        }

        fun stop(context: Context) {
            // D-41: the service is same-process (exported=false); stopping via
            // startService can silently fail under background restrictions
            // and leave recording running. Prefer the direct instance path.
            val running = instance
            if (running != null) {
                running.stopRecording()
                return
            }
            val stopped =
                runCatching {
                        context.stopService(Intent(context, LogRecordService::class.java))
                    }
                    .getOrDefault(false)
            if (!stopped) {
                Timber.tag(TAG).w("Log recording stop: no live instance and stopService failed")
            }
        }

        fun getLogDir(context: Context): File {
            return File(context.filesDir, LOG_DIR).apply { mkdirs() }
        }

        @JvmStatic
        fun writeLog(logLine: String) {
            instance?.writeLogInternal(logLine)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var logWriter: BufferedWriter? = null
    private var flushJob: Job? = null
    private var logFile: File? = null
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val writerLock = Any()
    private val pendingLogBuffer = StringBuilder()
    private var droppedLineCount = 0L
    private var rotationSequence = 0
    private val flushSignal = Channel<Unit>(Channel.CONFLATED)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_STOP -> stopRecording()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        flushJob?.cancel()
        flushJob = null
        closeLogWriter()
        serviceScope.cancel()
        isRecording = false
        currentLogFileName = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun writeLogInternal(logLine: String) {
        if (!isRecording) return
        runCatching {
            appendLogLine(logLine + "\n")
        }.onFailure { e ->
            Timber.tag(TAG).e(e, "Runtime app log write failed")
        }
    }

    private fun startRecording() {
        if (isRecording) return

        runCatching {
                val logDir = getLogDir(applicationContext)
                val fileName = newLogFileName(logDir)
                // D-41: foreground first. If startForeground throws, no writer
                // or flush job exists yet to leak; if opening the writer
                // throws after that, the failure path below tears everything
                // down (previously writer/flushJob were left running).
                currentLogFileName = fileName
                startForeground(NOTIFICATION_ID, createNotification())
                synchronized(writerLock) {
                    logFile = File(logDir, fileName)
                    logWriter = BufferedWriter(FileWriter(logFile, true))
                    pruneLogFilesLocked()
                }
                isRecording = true
                startFlushLoop()
                flushSignal.trySend(Unit)
            }
            .onFailure { error ->
                Timber.tag(TAG).e(error, "Log recording start failed")
                flushJob?.cancel()
                flushJob = null
                closeLogWriter()
                isRecording = false
                currentLogFileName = null
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
    }

    private fun newLogFileName(logDir: File): String {
        val timestamp =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").format(LocalDateTime.now())
        var candidate = "$LOG_PREFIX$timestamp$LOG_SUFFIX"
        // Rotation can land in the same second as the previous file.
        while (File(logDir, candidate).exists()) {
            candidate = "$LOG_PREFIX${timestamp}_${++rotationSequence}$LOG_SUFFIX"
        }
        return candidate
    }

    private fun updateNotification() {
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return
        runCatching { manager.notify(NOTIFICATION_ID, createNotification()) }
    }

    private fun stopRecording() {
        flushJob?.cancel()
        flushJob = null
        // Mark not-recording first so writeLog callers stop appending while
        // the final flush runs.
        isRecording = false
        closeLogWriter()
        currentLogFileName = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun closeLogWriter() {
        runCatching {
                synchronized(writerLock) {
                    flushPendingBufferLocked(allowRotation = false)
                    logWriter?.flush()
                    logWriter?.close()
                    logWriter = null
                    logFile = null
                }
            }
            .onFailure { error -> Timber.tag(TAG).e(error, "Log writer close failed") }
        }

    private fun startFlushLoop() {
        flushJob?.cancel()
        flushJob = serviceScope.launch {
            while (flushSignal.tryReceive().isSuccess) {
            }
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            while (isActive) {
                flushSignal.receive()
                // D-41: all file IO happens here (Dispatchers.IO), never on
                // the writeLog caller's thread. A full buffer flushes
                // immediately; otherwise batch for the polling interval.
                if (!isBufferAtFlushThreshold()) {
                    val isInteractive = pm?.isInteractive != false
                    delay(if (isInteractive) PollingTimerSpecs.LogFlush.FOREGROUND_INTERVAL_MS else PollingTimerSpecs.LogFlush.SCREEN_OFF_INTERVAL_MS)
                }
                flushPendingBuffer()
            }
        }
    }

    private fun isBufferAtFlushThreshold(): Boolean =
        synchronized(writerLock) {
            pendingLogBuffer.length >= LOG_BUFFER_FLUSH_THRESHOLD_CHARS
        }

    private fun appendLogLine(line: String) {
        synchronized(writerLock) {
            if (pendingLogBuffer.length + line.length > MAX_PENDING_BUFFER_CHARS) {
                // Bounded memory under a log flood; the drop is counted and
                // marked in the file, never silent.
                droppedLineCount++
                return
            }
            val wasBufferEmpty = pendingLogBuffer.isEmpty()
            pendingLogBuffer.append(line)
            if (wasBufferEmpty || pendingLogBuffer.length >= LOG_BUFFER_FLUSH_THRESHOLD_CHARS) {
                flushSignal.trySend(Unit)
            }
        }
    }

    private fun flushPendingBuffer() {
        val rotated =
            synchronized(writerLock) { flushPendingBufferLocked(allowRotation = true) }
        if (rotated) updateNotification()
    }

    /** Returns true if the log file was rotated. Caller must hold [writerLock]. */
    private fun flushPendingBufferLocked(allowRotation: Boolean): Boolean {
        if (pendingLogBuffer.isEmpty() && droppedLineCount == 0L) return false
        val writer = logWriter
        if (writer == null) {
            // D-41: previously the buffer was cleared here, silently losing
            // logs. Retain it (bounded by MAX_PENDING_BUFFER_CHARS) so the
            // next recording session flushes it, and say so in logcat.
            Timber.tag(TAG).w(
                "Log writer unavailable; retaining ${pendingLogBuffer.length} chars " +
                    "for next session instead of dropping"
            )
            return false
        }
        if (droppedLineCount > 0) {
            writer.write("[LogRecordService] dropped $droppedLineCount log lines (buffer full)\n")
            droppedLineCount = 0
        }
        writer.write(pendingLogBuffer.toString())
        writer.flush()
        pendingLogBuffer.setLength(0)
        if (allowRotation && (logFile?.length() ?: 0L) >= MAX_LOG_FILE_BYTES) {
            return rotateLogFileLocked()
        }
        return false
    }

    /** Caller must hold [writerLock]. */
    private fun rotateLogFileLocked(): Boolean =
        runCatching {
                val logDir = getLogDir(applicationContext)
                logWriter?.flush()
                logWriter?.close()
                val fileName = newLogFileName(logDir)
                logFile = File(logDir, fileName)
                logWriter = BufferedWriter(FileWriter(logFile, true))
                currentLogFileName = fileName
                pruneLogFilesLocked()
                Timber.tag(TAG).i("Log file rotated to $fileName")
                true
            }
            .getOrElse { error ->
                Timber.tag(TAG).e(error, "Log rotation failed")
                // Writer may be closed now; null it so the next flush retains
                // the buffer instead of writing to a closed writer. Recording
                // state is left as-is for the user to stop/start.
                logWriter = null
                false
            }

    /** Keep at most [MAX_LOG_FILES] newest log files. Caller must hold [writerLock]. */
    private fun pruneLogFilesLocked() {
        val logDir = getLogDir(applicationContext)
        val current = logFile
        val files =
            logDir
                .listFiles { file -> file.isFile && file.name.endsWith(LOG_SUFFIX) }
                ?.sortedByDescending { it.lastModified() }
                ?: return
        files.drop(MAX_LOG_FILES).forEach { file ->
            if (file != current && !file.delete()) {
                Timber.tag(TAG).w("Failed to prune old log file ${file.name}")
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW)
                    .apply {
                        description = "日志记录服务通知"
                        setShowBadge(false)
                    }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val intent = Intent().setComponent(Components.MAIN_ACTIVITY)
        val pendingIntent =
            PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val stopIntent = Intent(this, LogRecordService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent =
            PendingIntent.getService(
                this,
                1,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("正在记录日志")
            .setContentText(currentLogFileName ?: "日志记录中...")
            .setSmallIcon(R.drawable.ic_logo_service)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPendingIntent)
            .build()
    }
}
