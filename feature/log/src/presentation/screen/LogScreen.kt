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

package com.suanran.dreambox.feature.log.presentation.screen

import android.os.FileObserver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.model.LogEntry
import com.suanran.dreambox.core.model.LogFileInfo
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.feature.log.domain.LogSanitizer
import com.suanran.dreambox.feature.log.presentation.viewmodel.LogViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.dialog.DialogButtonRow
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.misc.CenteredText
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.Play
import com.suanran.dreambox.presentation.icon.flycat.Square
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.navigation.Route
import com.suanran.dreambox.presentation.theme.AnimationSpecs
import com.suanran.dreambox.presentation.util.toast
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import androidx.compose.ui.graphics.Color
import com.suanran.dreambox.presentation.component.misc.BocchiCircleButton
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Download
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.utils.pressable
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.utils.SinkFeedback

@Composable
fun LogScreen(navigator: Navigator) {
    val viewModel = koinViewModel<LogViewModel>()
    val scrollBehavior = MiuixScrollBehavior()

    val isRecording by viewModel.isRecording.collectAsStateWithLifecycle()
    val logFiles by viewModel.logFiles.collectAsStateWithLifecycle()

    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    // HOME-41/44：导出与清空都先确认，不再一键原样外发/一键删光。
    var showExportConfirm by remember { mutableStateOf(false) }
    var showDeleteAllConfirm by remember { mutableStateOf(false) }
    val saveRecentLogsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { targetUri ->
        if (targetUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val success = viewModel.exportRecentLogsToUri(context, targetUri)
            if (success) {
                context.toast(FlyTxt.Log.Message.RecentLogSaved)
            } else {
                context.toast(FlyTxt.Log.Message.SaveFailed.format(FlyTxt.Util.Error.UnknownError))
            }
        }
    }

    // 文件列表：FileObserver 监听日志目录变化，替代 1s 轮询
    val logDirChangeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    DisposableEffect(viewModel.logDir) {
        val observer = object : FileObserver(
            viewModel.logDir.absolutePath,
            CREATE or DELETE or MOVED_TO or MOVED_FROM or MODIFY or CLOSE_WRITE
        ) {
            override fun onEvent(event: Int, path: String?) {
                logDirChangeChannel.trySend(Unit)
            }
        }
        observer.startWatching()
        onDispose { observer.stopWatching() }
    }
    var logScreenResumed by remember { mutableStateOf(false) }
    LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        logScreenResumed = true
        viewModel.setLogScreenVisible(true)
    }
    LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
        logScreenResumed = false
        viewModel.setLogScreenVisible(false)
    }
    DisposableEffect(Unit) {
        onDispose { viewModel.setLogScreenVisible(false) }
    }
    LaunchedEffect(logScreenResumed) {
        if (!logScreenResumed) return@LaunchedEffect
        viewModel.refreshLogFiles()
        // HOME-45：FileObserver 在部分机型/轮转场景会丢事件，
        // 前台期间 2 秒轮询兜底，录制中大小与新文件不靠运气刷新。
        launch {
            while (true) {
                delay(2000)
                viewModel.refreshLogFiles()
            }
        }
        for (change in logDirChangeChannel) {
            viewModel.refreshLogFiles()
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = FlyTxt.Log.Title,
                scrollBehavior = scrollBehavior,
                navigationIcon = { NavigationBackIcon(navigator = navigator, extraStartPadding = 0.dp) },
                actions = { com.suanran.dreambox.presentation.component.help.ModuleHelpAction("log") },
            )
        },
        floatingActionButton = {
            Column(
                modifier = Modifier.padding(end = 20.dp, bottom = 85.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.End,
            ) {
                BocchiCircleButton(
                    pink = false,
                    onClick = { showExportConfirm = true },
                ) {
                    Icon(
                        imageVector = MiuixIcons.Download,
                        contentDescription = FlyTxt.Log.Action.SaveRecentLogs,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
                BocchiCircleButton(
                    pink = true,
                    onClick = {
                        if (isRecording) {
                            viewModel.stopRecording()
                        } else {
                            viewModel.startRecording()
                        }
                    },
                ) {
                    Icon(
                        imageVector = if (isRecording) FlyCat.Square else FlyCat.Play,
                        contentDescription =
                            if (isRecording) FlyTxt.Log.Action.StopRecording else FlyTxt.Log.Action.StartRecording,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
                BocchiCircleButton(
                    pink = false,
                    onClick = { showDeleteAllConfirm = true },
                ) {
                    Icon(
                        imageVector = MiuixIcons.Delete,
                        contentDescription = FlyTxt.Log.Action.ClearLogs,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        },
    ) { innerPadding ->
        if (logFiles.isEmpty()) {
            CenteredText(
                firstLine = FlyTxt.Log.Empty.NoLogs,
                secondLine = FlyTxt.Log.Empty.StartRecordingHint,
            )
        } else {
            ScreenLazyColumn(
                scrollBehavior = scrollBehavior,
                innerPadding = innerPadding,
                topPadding = 20.dp,
            ) {
                items(logFiles.size, key = { idx -> logFiles[idx].name }) { index ->
                    LogFileItem(
                        fileInfo = logFiles[index],
                        index = index,
                        onClick = {
                            navigator.push(Route.LogDetail(fileName = logFiles[index].name))
                        },
                    )
                }
            }
        }
    }
    if (showExportConfirm) {
        LogConfirmDialog(
            title = FlyTxt.Log.Action.SaveRecentLogs,
            message = "导出的日志会先脱敏（IP、URL 凭据、密码/令牌等会被掩码），但仍可能包含节点名、域名等信息。确认导出前请自行检查，勿随意转发。",
            confirmText = FlyTxt.Log.Action.Save,
            onDismiss = { showExportConfirm = false },
            onConfirm = {
                showExportConfirm = false
                val ts = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                saveRecentLogsLauncher.launch("flycat_log_$ts.log")
            },
        )
    }
    if (showDeleteAllConfirm) {
        LogConfirmDialog(
            title = FlyTxt.Log.Action.ClearLogs,
            message = if (isRecording) {
                "将删除全部日志文件。正在录制，清空后会自动恢复录制到新文件。此操作不可恢复。"
            } else {
                "将删除全部日志文件，此操作不可恢复。"
            },
            confirmText = FlyTxt.Log.Action.Delete,
            onDismiss = { showDeleteAllConfirm = false },
            onConfirm = {
                showDeleteAllConfirm = false
                viewModel.deleteAllLogs { success ->
                    context.toast(
                        if (success) "日志已清空" else "清空失败，仍有日志文件残留",
                    )
                }
            },
        )
    }
}

@Composable
fun LogDetailScreen(
    navigator: Navigator,
    fileName: String,
) {
    val viewModel = koinViewModel<LogViewModel>()
    val scrollBehavior = MiuixScrollBehavior()
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var showExportConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { targetUri ->
        if (targetUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val success = viewModel.exportLogToUri(context, fileName, targetUri)
            if (success) {
                context.toast(FlyTxt.Log.Message.Saved.format(fileName))
            } else {
                context.toast(FlyTxt.Log.Message.SaveFailed.format(FlyTxt.Util.Error.UnknownError))
            }
        }
    }
    val isRecording by viewModel.isRecording.collectAsStateWithLifecycle()
    val isCurrentFileRecording = viewModel.isCurrentFileRecording(fileName) && isRecording
    var logEntries by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    // HOME-45：监听日志目录而非具体文件，轮转换 inode 后仍能收到事件；
    // 只关心当前文件名的事件（path 为空时保守刷新）。
    val fileChangeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    DisposableEffect(isCurrentFileRecording, fileName) {
        if (!isCurrentFileRecording) return@DisposableEffect onDispose {}
        val observer = object : FileObserver(
            viewModel.logDir.absolutePath,
            MODIFY or CLOSE_WRITE or CREATE or DELETE or MOVED_TO or MOVED_FROM,
        ) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || path == fileName) {
                    fileChangeChannel.trySend(Unit)
                }
            }
        }
        observer.startWatching()
        onDispose { observer.stopWatching() }
    }
    var detailResumed by remember { mutableStateOf(false) }
    LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        detailResumed = true
        viewModel.setLogDetailVisible(fileName, true)
    }
    LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
        detailResumed = false
        viewModel.setLogDetailVisible(fileName, false)
    }
    DisposableEffect(fileName) {
        onDispose { viewModel.setLogDetailVisible(fileName, false) }
    }
    // HOME-43：首读与增量在同一协程顺序执行，增量结果不会被较旧的首读覆盖；
    // 首读同时给增量读取器播种 offset。录制/前台状态变化时重跑并重新尾读。
    LaunchedEffect(isCurrentFileRecording, fileName, detailResumed) {
        logEntries = viewModel.readLogContent(fileName).asReversed()
        isLoading = false
        if (!isCurrentFileRecording || !detailResumed) return@LaunchedEffect
        // 代际守卫：轮询与文件事件两路增量结果不倒序覆盖。
        val generation = java.util.concurrent.atomic.AtomicLong(0)
        suspend fun refreshIncremental() {
            val entries = viewModel.readLogContentIncremental(fileName)
            // 读完后在主线程原子地领代际并赋值，赋值序即读完成序。
            val mine = generation.incrementAndGet()
            if (generation.get() == mine) {
                logEntries = entries
            }
        }
        launch {
            // HOME-45：观察者丢事件时 2 秒轮询兜底，不假装实时却停更。
            while (true) {
                delay(2000)
                refreshIncremental()
            }
        }
        for (change in fileChangeChannel) {
            refreshIncremental()
        }
    }
    Scaffold(
        topBar = {
            TopBar(
                title = if (isCurrentFileRecording) FlyTxt.Log.Detail.RealTimeLog else fileName,
                scrollBehavior = scrollBehavior,
                navigationIcon = { NavigationBackIcon(navigator = navigator, extraStartPadding = 0.dp) },
            )
        },
        floatingActionButton = {
            Column(
                modifier = Modifier.padding(end = 20.dp, bottom = 85.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.End,
            ) {
                if (isCurrentFileRecording) {
                    BocchiCircleButton(
                        pink = true,
                        onClick = { viewModel.stopRecording() },
                    ) {
                        Icon(
                            imageVector = FlyCat.Square,
                            contentDescription = FlyTxt.Log.Action.Pause,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                BocchiCircleButton(
                    pink = false,
                    onClick = { showExportConfirm = true },
                ) { Icon(imageVector = MiuixIcons.Download, contentDescription = FlyTxt.Log.Action.Save, tint = Color.White, modifier = Modifier.size(20.dp)) }
                BocchiCircleButton(pink = false, onClick = { showDeleteConfirm = true }) { Icon(imageVector = MiuixIcons.Delete, contentDescription = FlyTxt.Log.Action.Delete, tint = Color.White, modifier = Modifier.size(20.dp)) }
            }
        },
    ) { innerPadding ->
        when {
            isLoading -> { CenteredText(firstLine = FlyTxt.Log.Detail.Loading, secondLine = "") }
            logEntries.isEmpty() -> { CenteredText(firstLine = if (isCurrentFileRecording) FlyTxt.Log.Detail.WaitingLog else FlyTxt.Log.Detail.LogEmpty, secondLine = if (isCurrentFileRecording) { FlyTxt.Log.Detail.WillShowWhenGenerated } else { FlyTxt.Log.Detail.NoLogContent }) }
            else -> {
                ScreenLazyColumn(scrollBehavior = scrollBehavior, innerPadding = innerPadding, topPadding = 20.dp) { items(logEntries.size, key = { idx -> "${logEntries[idx].time}_${logEntries[idx].level}_${idx}" }) { index -> LogEntryCard(entry = logEntries[index], index = index, isNewEntry = isCurrentFileRecording && index < 3) } }
            }
        }
    }
    if (showExportConfirm) {
        LogConfirmDialog(
            title = FlyTxt.Log.Action.Save,
            message = "导出的日志会先脱敏（IP、URL 凭据、密码/令牌等会被掩码），但仍可能包含节点名、域名等信息。确认导出前请自行检查，勿随意转发。",
            confirmText = FlyTxt.Log.Action.Save,
            onDismiss = { showExportConfirm = false },
            onConfirm = {
                showExportConfirm = false
                val ts = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                val baseName = fileName.removeSuffix(".log")
                exportLauncher.launch("${baseName}_$ts.log")
            },
        )
    }
    if (showDeleteConfirm) {
        LogConfirmDialog(
            title = FlyTxt.Log.Action.Delete,
            message = if (isCurrentFileRecording) {
                "该文件正在录制，删除后会自动恢复录制到新文件。此操作不可恢复。"
            } else {
                "将删除该日志文件，此操作不可恢复。"
            },
            confirmText = FlyTxt.Log.Action.Delete,
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                // HOME-44：等删除结果再返回，失败留在本页并提示。
                viewModel.deleteLogFile(fileName) { success ->
                    if (success) {
                        navigator.navigateUp()
                    } else {
                        context.toast("删除失败，文件可能仍在被占用")
                    }
                }
            },
        )
    }
}

@Composable
private fun LogConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WindowDialog(
        show = true,
        title = title,
        titleColor = DialogDefaults.titleColor(),
        summary = null,
        summaryColor = DialogDefaults.summaryColor(),
        backgroundColor = DialogDefaults.backgroundColor(),
        enableWindowDim = true,
        onDismissRequest = onDismiss,
        outsideMargin = DialogDefaults.outsideMargin,
        insideMargin = DialogDefaults.insideMargin,
        defaultWindowInsetsPadding = true,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(text = message, style = MiuixTheme.textStyles.body1)
            Spacer(modifier = Modifier.size(12.dp))
            DialogButtonRow(
                onCancel = onDismiss,
                onConfirm = onConfirm,
                confirmText = confirmText,
            )
        }
    }
}

@Composable
private fun LogEntryCard(entry: LogEntry, index: Int = 0, isNewEntry: Boolean = false) {
    val levelColor =
        when (entry.level) {
            LogMessage.Level.Debug -> MiuixTheme.colorScheme.onSurfaceVariantSummary
            LogMessage.Level.Info -> MiuixTheme.colorScheme.primary
            LogMessage.Level.Warning -> androidx.compose.ui.graphics.Color(0xFFFF9800)
            LogMessage.Level.Error -> androidx.compose.ui.graphics.Color(0xFFF44336)
            LogMessage.Level.Silent,
            LogMessage.Level.Unknown,
                -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        }
    var visible by remember { mutableStateOf(!isNewEntry) }
    LaunchedEffect(Unit) {
        if (isNewEntry) {
            delay(index * 50L)
            visible = true
        }
    }
    AnimatedVisibility(visible = visible, enter = fadeIn(animationSpec = tween(AnimationSpecs.DURATION_INSTANT)) + slideInVertically(animationSpec = tween(AnimationSpecs.DURATION_INSTANT), initialOffsetY = { -it / 2 })) {
        BocchiCard(modifier = Modifier.padding(vertical = 4.dp, horizontal = 12.dp)) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = entry.time, style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp, fontFamily = FontFamily.Monospace), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    Text(text = entry.level.name.uppercase().take(1), style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp, fontFamily = FontFamily.Monospace), color = levelColor)
                }
                Spacer(modifier = Modifier.size(6.dp))
                Text(text = LogSanitizer.sanitize(entry.message), style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp, fontFamily = FontFamily.Monospace), color = MiuixTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun LogFileItem(fileInfo: LogFileInfo, index: Int, onClick: () -> Unit) {
    val dateFormat = remember { java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss") }
    val interactionSource = remember { MutableInteractionSource() }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {delay(index * 50L); visible = true }
    val animatedSize by animateFloatAsState(targetValue = fileInfo.size.toFloat(), animationSpec = tween(AnimationSpecs.DURATION_NORMAL), label = "log_file_size_animation")
    val sizeText = formatFileSize(if (fileInfo.isRecording) animatedSize.toLong() else fileInfo.size)
    val summary = "${java.time.Instant.ofEpochMilli(fileInfo.createdAt).atZone(java.time.ZoneId.systemDefault()).format(dateFormat)}  ·  $sizeText"
    AnimatedVisibility(visible = visible, enter = fadeIn(animationSpec = tween(AnimationSpecs.DURATION_NORMAL)) + slideInVertically(animationSpec = tween(AnimationSpecs.DURATION_NORMAL), initialOffsetY = { -it / 2 })) {
        BocchiCard(modifier = Modifier.padding(vertical = 4.dp).pressable(interactionSource = interactionSource, indication = SinkFeedback()).clickable(interactionSource = interactionSource, indication = null, onClick = onClick)) {
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {Text(text = fileInfo.name, style = MiuixTheme.textStyles.body1, color = MiuixTheme.colorScheme.onSurface); Spacer(modifier = Modifier.size(4.dp)); Text(text = summary, style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp), color = MiuixTheme.colorScheme.onSurfaceVariantSummary) }
                if (fileInfo.isRecording) { Text(text = FlyTxt.Log.Status.Recording, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.primary, modifier = Modifier.padding(start = 8.dp)) }
            }
        }
    }
}

private fun formatFileSize(size: Long): String {
    return when {
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "${size / 1024} KB"
        else -> String.format(Locale.getDefault(), "%.2f MB", size / (1024.0 * 1024.0))
    }
}
