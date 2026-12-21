package com.suanran.dreambox.feature.proxy.presentation.screen.node

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.model.proxy.DelayTestMode
import com.suanran.dreambox.core.model.proxy.ProxyDisplayMode
import com.suanran.dreambox.core.model.proxy.ProxySortMode
import com.suanran.dreambox.locale.FlyTxt
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.ListPopupDefaults
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.window.WindowListPopup

internal val NodeSortModes =
    listOf(ProxySortMode.DEFAULT, ProxySortMode.BY_NAME, ProxySortMode.BY_LATENCY)

private val NodeDisplayModes: List<Pair<ProxyDisplayMode, String>>
    get() = listOf(
        ProxyDisplayMode.SINGLE_DETAILED to FlyTxt.Proxy.DisplayMode.SingleDetailed,
        ProxyDisplayMode.DOUBLE_DETAILED to FlyTxt.Proxy.DisplayMode.DoubleDetailed,
    )

private val ProxySortMode.displayName: String
    get() = when (this) {
        ProxySortMode.DEFAULT -> FlyTxt.Proxy.SortMode.Default
        ProxySortMode.BY_NAME -> FlyTxt.Proxy.SortMode.ByName
        ProxySortMode.BY_LATENCY -> FlyTxt.Proxy.SortMode.ByLatency
    }

/**
 * 排序菜单：定位当前节点 / 默认顺序 / 按名称排序 / 按延迟排序 / 单列 / 双列。
 * HP-20：displayMode 单/双列在此渲染并接 onDisplayModeSelected（此前无任何入口，
 * 默认双列改不掉）。面板模式下单/双列均不选中，选任一即退出面板回经典列表。
 * 测速方式切换已下线（2026-11-02 用户拍板删「TCP 握手」）：恒用面板测速，
 * 且 ProxyViewModel.delayTestMode 恒映射为 PANEL，渲染 TCP 选项只会是点了没反应的
 * 死控件，故 delayTestMode / onDelayTestModeSelected 仅保留签名兼容，不渲染。
 */
@Composable
internal fun NodeSortPopup(
    show: Boolean,
    onDismiss: () -> Unit,
    displayMode: ProxyDisplayMode = ProxyDisplayMode.SINGLE_DETAILED,
    sortMode: ProxySortMode,
    delayTestMode: DelayTestMode = DelayTestMode.PANEL,
    alignment: PopupPositionProvider.Align = PopupPositionProvider.Align.Start,
    onDisplayModeSelected: (ProxyDisplayMode) -> Unit = {},
    onSortSelected: (ProxySortMode) -> Unit,
    onDelayTestModeSelected: (DelayTestMode) -> Unit = {},
    onLocateCurrentProxy: (() -> Unit)? = null,
) {
    val selectedSortIndex = NodeSortModes.indexOf(sortMode).coerceAtLeast(0)
    WindowListPopup(
        show = show,
        popupPositionProvider = ListPopupDefaults.DropdownPositionProvider,
        alignment = alignment,
        onDismissRequest = onDismiss,
    ) {
        ListPopupColumn {
            if (onLocateCurrentProxy != null) {
                DropdownImpl(
                    text = FlyTxt.Proxy.Action.LocateCurrent,
                    optionSize = 1,
                    isSelected = false,
                    onSelectedIndexChange = {
                        onLocateCurrentProxy()
                        onDismiss()
                    },
                    index = 0,
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
            NodeSortModes.forEachIndexed { index, mode ->
                DropdownImpl(
                    text = mode.displayName,
                    optionSize = NodeSortModes.size,
                    isSelected = selectedSortIndex == index,
                    onSelectedIndexChange = {
                        if (mode != sortMode) onSortSelected(mode)
                        onDismiss()
                    },
                    index = index,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            NodeDisplayModes.forEachIndexed { index, (mode, label) ->
                DropdownImpl(
                    text = label,
                    optionSize = NodeDisplayModes.size,
                    isSelected = displayMode == mode,
                    onSelectedIndexChange = {
                        if (mode != displayMode) onDisplayModeSelected(mode)
                        onDismiss()
                    },
                    index = index,
                )
            }
        }
    }
}
