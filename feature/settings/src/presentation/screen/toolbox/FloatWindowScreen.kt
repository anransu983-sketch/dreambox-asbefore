package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.util.ToolboxPrefs
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 实时浮窗（1.254，Surge 工具页 DOWNLOAD/UPLOAD/REQUESTS 悬浮窗的借鉴）。
 *
 * 开关 + 说明页：浮窗每秒刷新下行 / 上行 / 活跃请求数，悬在所有应用上面；
 * 拖动搬家，长按 600ms 收起。悬浮窗权限没开时先跳系统设置去开。
 * 数据读本地控制器，代理没开时浮窗只显示“代理未运行”，不编数字。
 */
@Composable
fun FloatWindowScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(ToolboxPrefs.isFloatWindowEnabled(context)) }
    var message by remember { mutableStateOf("") }
    // TB-A18：去系统设置授权后回来，要刷新状态并给提示，不能开关假装没事。
    var pendingPermission by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                enabled = ToolboxPrefs.isFloatWindowEnabled(context)
                if (pendingPermission) {
                    pendingPermission = false
                    message = if (Settings.canDrawOverlays(context)) {
                        "已授权悬浮窗权限，再打开上面的开关即可"
                    } else {
                        "仍未授权悬浮窗权限，浮窗未开启"
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun serviceIntent() = Intent().setClassName(
        context.packageName,
        "com.suanran.dreambox.toolbox.FloatTrafficService",
    )

    Scaffold(
        topBar = {
            TopBar(
                title = "实时浮窗",
                scrollBehavior = scrollBehavior,
                navigationIcon = { NavigationBackIcon(navigator = navigator) },
            )
        },
    ) { innerPadding ->
        val mainLikePadding = rememberStandalonePageMainPadding()
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(innerPadding, mainLikePadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "一块悬在所有应用上面的小黑条，每秒刷新下行 / 上行 / 活跃请求数。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "实时浮窗")
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "拖动搬家，长按 600ms 收起；代理没开时显示“代理未运行”",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = { want ->
                                if (want) {
                                    if (!Settings.canDrawOverlays(context)) {
                                        pendingPermission = true
                                        message = "需要先在系统设置里授权悬浮窗权限，授权后回来再打开开关"
                                        val permIntent = Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + context.packageName),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        runCatching { context.startActivity(permIntent) }
                                            .onFailure { message = "打不开系统悬浮窗设置页，请手动去设置里授权" }
                                    } else {
                                        // TB-A18：先启动、成功才写偏好；启动被拒回滚开关，不崩。
                                        val started = runCatching {
                                            androidx.core.content.ContextCompat.startForegroundService(
                                                context, serviceIntent(),
                                            )
                                        }
                                        if (started.isSuccess) {
                                            ToolboxPrefs.setFloatWindowEnabled(context, true)
                                            enabled = true
                                            message = ""
                                        } else {
                                            ToolboxPrefs.setFloatWindowEnabled(context, false)
                                            enabled = false
                                            message = "浮窗服务启动失败，开关已回滚（可能被系统后台限制）"
                                        }
                                    }
                                } else {
                                    ToolboxPrefs.setFloatWindowEnabled(context, false)
                                    enabled = false
                                    runCatching { context.stopService(serviceIntent()) }
                                }
                            },
                        )
                    }
                }
            }
            if (message.isNotBlank()) {
                item {
                    BocchiCard {
                        Text(
                            text = message,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Text(text = "浮窗内容")
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "↓ 下行速度 · ↑ 上行速度 · 当前活跃请求数\n" +
                                "例：↓ 1.2 MB/s ↑ 34 KB/s · 17 请求\n" +
                                "请求数是控制器里当前活跃连接数，不是今日累计。\n" +
                                "注：后台浮窗服务当前仅读取 /traffic 与 /connections 计数，暂不提供“最近请求明细”模式。",
                            style = MiuixTheme.textStyles.body1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}
