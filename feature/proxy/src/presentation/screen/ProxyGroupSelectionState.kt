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

package com.suanran.dreambox.feature.proxy.presentation.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import kotlinx.coroutines.delay

data class ProxyGroupSelectionState(
    val selectedGroupName: String?,
    val selectedGroup: ProxyGroupInfo?,
    val displayGroup: ProxyGroupInfo?,
    val selectGroup: (ProxyGroupInfo) -> Unit,
    val clearSelection: () -> Unit,
)

@Composable
fun rememberProxyGroupSelectionState(
    proxyGroups: List<ProxyGroupInfo>,
    onRefreshGroup: (String) -> Unit,
    retainLastKnownGroup: Boolean,
    /** When non-null, selection is controlled by the caller (e.g. shared ViewModel for dual-pane). */
    controlledSelectedGroupName: String? = null,
    onControlledSelectedGroupNameChange: ((String?) -> Unit)? = null,
): ProxyGroupSelectionState {
    val uncontrolledNameState = rememberSaveable { mutableStateOf<String?>(null) }
    val controlledSetter = onControlledSelectedGroupNameChange
    val selectedGroupName = if (controlledSetter != null) controlledSelectedGroupName else uncontrolledNameState.value
    val selectedGroupSnapshotState = remember { mutableStateOf<ProxyGroupInfo?>(null) }
    val selectGroup = remember(controlledSetter) {
        { group: ProxyGroupInfo ->
            if (controlledSetter != null) {
                controlledSetter(group.name)
            } else {
                uncontrolledNameState.value = group.name
            }
        }
    }
    val clearSelection = remember(controlledSetter) {
        {
            if (controlledSetter != null) {
                controlledSetter(null)
            } else {
                uncontrolledNameState.value = null
            }
        }
    }
    val selectedGroup = remember(selectedGroupName, proxyGroups) {
        selectedGroupName?.let { groupName ->
            proxyGroups.firstOrNull { group -> group.name == groupName }
        }
    }
    val displayGroup = remember(
        selectedGroup,
        selectedGroupName,
        selectedGroupSnapshotState.value,
        retainLastKnownGroup,
    ) {
        // HP-10：快照只在与当前选中组同名时才可回退展示，
        // 避免切组/配置切换后把上一个组的快照顶到新组名下。
        selectedGroup ?: selectedGroupSnapshotState.value.takeIf {
            retainLastKnownGroup && it?.name == selectedGroupName
        }
    }

    LaunchedEffect(selectedGroup, retainLastKnownGroup) {
        if (retainLastKnownGroup) {
            selectedGroup?.let { selectedGroupSnapshotState.value = it }
        }
    }

    // HP-10 失效出口：retain 的目的是切组/刷新瞬时 null 时防闪烁，
    // 但组持续缺失（切换配置/停内核/改名）时旧快照会变幽灵列表，点选测速全对着不存在的组。
    // 取舍：连续缺失满 5 秒才清选择+快照（回组列表/空态），瞬时 null 不受影响；
    // 代价是真消失后最多多看 5 秒旧列表，且内核重启注入若超过 5 秒且期间组列表为空，
    // 选择会被清掉需重新进组（待真机确认重启时长）。
    // 冷启动恢复选中组时组列表还没加载（为空且无快照）不算消失，别把恢复的选择清掉。
    val selectedGroupMissing = selectedGroupName != null && selectedGroup == null &&
        (proxyGroups.isNotEmpty() || selectedGroupSnapshotState.value != null)
    LaunchedEffect(selectedGroupName, selectedGroupMissing, retainLastKnownGroup, controlledSetter) {
        if (!retainLastKnownGroup || !selectedGroupMissing) return@LaunchedEffect
        delay(5_000L)
        selectedGroupSnapshotState.value = null
        if (controlledSetter != null) {
            controlledSetter(null)
        } else {
            uncontrolledNameState.value = null
        }
    }

    LaunchedEffect(selectedGroupName, selectedGroup, retainLastKnownGroup, controlledSetter) {
        if (!retainLastKnownGroup && selectedGroupName != null && selectedGroup == null) {
            if (controlledSetter != null) {
                controlledSetter(null)
            } else {
                uncontrolledNameState.value = null
            }
        }
    }

    LaunchedEffect(selectedGroupName) { selectedGroupName?.let(onRefreshGroup) }

    return remember(selectedGroupName, selectedGroup, displayGroup, selectGroup, clearSelection) {
        ProxyGroupSelectionState(
            selectedGroupName = selectedGroupName,
            selectedGroup = selectedGroup,
            displayGroup = displayGroup,
            selectGroup = selectGroup,
            clearSelection = clearSelection,
        )
    }
}
