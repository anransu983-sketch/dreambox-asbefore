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

package com.suanran.dreambox.presentation.screen

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.core.util.ChainGroupStore
import com.suanran.dreambox.core.util.NodeVisibilityStore
import org.koin.compose.koinInject
import com.suanran.dreambox.feature.profiles.presentation.screen.MoreProfilesSection
import com.suanran.dreambox.feature.settings.presentation.screen.MoreSettingsModulesSection
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.dialog.AppConfirmDialog
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.navigation.LocalDetailNavigator
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Route
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 更多（底栏第 4 项，Surge 6 式紧凑分组布局）：
 * 画布走 colorScheme.background（PM-18 与配置/设置节统一口径）、16dp 水平边距。
 */
@Composable
fun MorePager(mainInnerPadding: PaddingValues) {
    val scrollBehavior = MiuixScrollBehavior()
    val rootNavigator = LocalNavigator.current
    val detailNavigator = LocalDetailNavigator.current
    val openSecondary: (Route) -> Unit = { route ->
        if (detailNavigator != null) {
            detailNavigator.replaceAll(listOf(route))
        } else {
            rootNavigator.push(route)
        }
    }
    // PM-18：不再按 background 亮度判深浅+浅色硬编码 #F2F2F7，画布直接用主题角色，
    // 与配置节/设置节的 surface 卡片同属一套 colorScheme，自定义主题下不脱节。
    val canvasBg = MiuixTheme.colorScheme.background

    Scaffold(
        topBar = { TopBar(title = FlyTxt.Component.BottomBar.More, scrollBehavior = scrollBehavior) },
    ) { innerPadding ->
        ScreenLazyColumn(
            modifier = Modifier.fillMaxSize().background(canvasBg),
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(innerPadding, mainInnerPadding),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "more_binding_corrupt") { AppBindingCorruptCard() }
            item(key = "more_override_metadata_corrupt") {
                OverrideMetadataCorruptCard(onOpenOverride = { openSecondary(Route.Override) })
            }
            item(key = "more_node_filter_corrupt") { NodeFilterCorruptCard() }
            item(key = "more_chain_group_corrupt") { ChainGroupCorruptCard() }
            item(key = "more_profiles") { MoreProfilesSection() }
            item(key = "more_settings") { MoreSettingsModulesSection(onOpen = openSecondary) }
        }
    }
}

/**
 * 应用隔离绑定文件损坏时的提示+恢复入口（core C-01 的 UI 半边）。
 * 落点选「更多」页顶部：绑定抽屉在代理页（并行改动中），且损坏时用户未必会去代理页；
 * 更多页是设置总入口，卡片仅损坏时出现。恢复必须经确认弹窗，core 侧先备份再删。
 */
@Composable
private fun AppBindingCorruptCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var corrupt by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        corrupt = withContext(Dispatchers.IO) {
            AppBindingStore.hasCorruptPayload(context.filesDir)
        }
    }
    if (!corrupt) return
    val txt = FlyTxt.Settings.AppBindingCorrupt
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MiuixTheme.colorScheme.surface)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = txt.Title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.error,
        )
        Text(
            text = txt.Summary,
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = txt.Action,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.error,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { showConfirm = true }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }
    AppConfirmDialog(
        show = showConfirm,
        title = txt.ConfirmTitle,
        message = txt.ConfirmMessage,
        confirmText = txt.Action,
        onDismissRequest = { showConfirm = false },
        onConfirm = {
            showConfirm = false
            scope.launch {
                val discarded = withContext(Dispatchers.IO) {
                    AppBindingStore.discardCorruptPayload(context.filesDir)
                }
                if (discarded) corrupt = false
                Toast.makeText(
                    context,
                    if (discarded) txt.Discarded else txt.DiscardFailed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
    )
}

/**
 * A-28 覆写 metadata 损坏提示+一键重建：损坏状态与重建都走 core
 * contract（OverrideConfigRepository），不再靠备份文件时间戳猜。
 * 重建先备份损坏原文件、按 configs/ 文件重建索引、尽量抢救绑定链；
 * 抢救不了时结果文案明说绑定链已清空。确认弹窗后才执行。
 */
@Composable
private fun OverrideMetadataCorruptCard(onOpenOverride: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val overrideRepository: OverrideConfigRepository = koinInject()
    var corrupt by remember { mutableStateOf(false) }
    var checkTick by remember { mutableStateOf(0) }
    var showRebuildConfirm by remember { mutableStateOf(false) }
    var rebuilding by remember { mutableStateOf(false) }
    LaunchedEffect(checkTick) {
        val detected = runCatching {
            overrideRepository.isOverrideMetadataCorrupt()
        }.getOrDefault(false)
        if (checkTick > 0) {
            Toast.makeText(
                context,
                if (detected) {
                    FlyTxt.Settings.OverrideMetadataCorrupt.StillCorrupt
                } else {
                    FlyTxt.Settings.OverrideMetadataCorrupt.Recovered
                },
                Toast.LENGTH_LONG,
            ).show()
        }
        corrupt = detected
    }
    if (!corrupt) return
    val txt = FlyTxt.Settings.OverrideMetadataCorrupt
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MiuixTheme.colorScheme.surface)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = txt.Title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.error,
        )
        Text(
            text = txt.Summary,
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = txt.Rebuild,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.error,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(enabled = !rebuilding) { showRebuildConfirm = true }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
        Text(
            text = txt.Action,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.primary,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { onOpenOverride() }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
        Text(
            text = txt.Recheck,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.primary,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { checkTick++ }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }
    AppConfirmDialog(
        show = showRebuildConfirm,
        title = txt.RebuildConfirmTitle,
        message = txt.RebuildConfirmMessage,
        confirmText = txt.Rebuild,
        onDismissRequest = { showRebuildConfirm = false },
        onConfirm = {
            showRebuildConfirm = false
            if (rebuilding) return@AppConfirmDialog
            rebuilding = true
            scope.launch {
                val result = runCatching {
                    overrideRepository.rebuildOverrideMetadataIndex()
                }.getOrNull()
                rebuilding = false
                if (result?.success == true) corrupt = false
                Toast.makeText(
                    context,
                    result?.message ?: txt.StillCorrupt,
                    Toast.LENGTH_LONG,
                ).show()
            }
        },
    )
}

/**
 * NodeFilter（节点隐藏/删除）损坏提示+恢复入口：逐个配置目录查
 * node-visibility.json，任一损坏即出卡。运行时对损坏是 fail-closed
 * （拒绝编译配置防已删节点复活），不处理代理起不来；恢复经确认后
 * 对每个损坏文件 discardCorruptPayload（core 先备份再删），隐藏/
 * 已删除恢复为空、节点重新出现，文案里明说。
 */
@Composable
private fun NodeFilterCorruptCard() {
    val context = LocalContext.current
    val txt = FlyTxt.Settings.NodeFilterCorrupt
    CorruptStoreCard(
        title = txt.Title,
        summary = txt.Summary,
        action = txt.Action,
        confirmTitle = txt.ConfirmTitle,
        confirmMessage = txt.ConfirmMessage,
        discardedText = txt.Discarded,
        discardFailedText = txt.DiscardFailed,
        checkCorrupt = {
            corruptNodeFilterDirs(context).isNotEmpty()
        },
        discardCorrupt = {
            val dirs = corruptNodeFilterDirs(context)
            dirs.isNotEmpty() && dirs.all { NodeVisibilityStore.discardCorruptPayload(it) }
        },
    )
}

/** imported/ 下 node-visibility.json 已损坏的配置目录（IO 线程调用）。 */
private fun corruptNodeFilterDirs(context: android.content.Context): List<java.io.File> =
    context.importedDir.listFiles()
        ?.filter { it.isDirectory && NodeVisibilityStore.hasCorruptPayload(it) }
        .orEmpty()

/**
 * ChainGroup 损坏提示+恢复入口：chain-groups.json 损坏时链式组不可用、
 * 运行时拒绝编译；确认后 discardCorruptPayload（先备份再删），
 * 链式组恢复为空需重建，文案里明说。
 */
@Composable
private fun ChainGroupCorruptCard() {
    val context = LocalContext.current
    val txt = FlyTxt.Settings.ChainGroupCorrupt
    CorruptStoreCard(
        title = txt.Title,
        summary = txt.Summary,
        action = txt.Action,
        confirmTitle = txt.ConfirmTitle,
        confirmMessage = txt.ConfirmMessage,
        discardedText = txt.Discarded,
        discardFailedText = txt.DiscardFailed,
        checkCorrupt = { ChainGroupStore.hasCorruptPayload(context.filesDir) },
        discardCorrupt = { ChainGroupStore.discardCorruptPayload(context.filesDir) },
    )
}

/** 损坏 store 通用卡（与 AppBindingCorruptCard 同模式）：仅损坏时出现，恢复须确认。 */
@Composable
private fun CorruptStoreCard(
    title: String,
    summary: String,
    action: String,
    confirmTitle: String,
    confirmMessage: String,
    discardedText: String,
    discardFailedText: String,
    checkCorrupt: () -> Boolean,
    discardCorrupt: () -> Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var corrupt by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        corrupt = withContext(Dispatchers.IO) { checkCorrupt() }
    }
    if (!corrupt) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MiuixTheme.colorScheme.surface)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.error,
        )
        Text(
            text = summary,
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = action,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.error,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { showConfirm = true }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }
    AppConfirmDialog(
        show = showConfirm,
        title = confirmTitle,
        message = confirmMessage,
        confirmText = action,
        onDismissRequest = { showConfirm = false },
        onConfirm = {
            showConfirm = false
            scope.launch {
                val discarded = withContext(Dispatchers.IO) { discardCorrupt() }
                if (discarded) corrupt = false
                Toast.makeText(
                    context,
                    if (discarded) discardedText else discardFailedText,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
    )
}
