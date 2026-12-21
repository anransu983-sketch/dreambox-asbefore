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

@file:Suppress("FunctionName")

package com.suanran.dreambox.feature.override.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.DpSize
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.feature.override.presentation.viewmodel.OverrideConfigViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.card.Card
import com.suanran.dreambox.presentation.component.dialog.AppActionBottomSheet
import com.suanran.dreambox.presentation.component.dialog.AppBottomSheetCloseAction
import com.suanran.dreambox.presentation.component.dialog.AppBottomSheetConfirmAction
import com.suanran.dreambox.presentation.theme.AppTheme
import com.suanran.dreambox.presentation.theme.UiDp
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

private sealed interface ApplyUi {
    data object Loading : ApplyUi

    data class Ready(val profiles: List<ProfileSnapshot>, val selected: Set<String>) : ApplyUi

    // ED-01: snapshot load failed. Confirm must stay disabled in this state:
    // treating the failure as "nothing selected" would unbind the override
    // from every profile when the user taps confirm.
    data class Failed(val message: String) : ApplyUi
}

internal data class ProfileSnapshot(val uuid: String, val name: String)

@Composable
internal fun OverrideApplyToProfilesSheet(
    target: OverrideConfig?,
    viewModel: OverrideConfigViewModel,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val componentSizes = AppTheme.sizes

    var ui by remember { mutableStateOf<ApplyUi>(ApplyUi.Loading) }
    var isSaving by remember { mutableStateOf(false) }
    // ED-17: track the latest target so a save callback for a previous
    // override cannot dismiss/toast over a sheet now showing another one.
    val currentTarget by rememberUpdatedState(target)

    LaunchedEffect(target?.id) {
        val config = target ?: return@LaunchedEffect
        ui = ApplyUi.Loading
        isSaving = false
        viewModel.loadApplySnapshot(config.id).onSuccess { snapshot ->
            ui = ApplyUi.Ready(
                profiles = snapshot.profiles.map { ProfileSnapshot(it.uuid.toString(), it.name) },
                selected = snapshot.selectedProfileIds,
            )
        }
        .onFailure { error ->
            val message = error.message ?: FlyTxt.Util.Error.UnknownError
            context.toast(FlyTxt.Override.ApplySheet.Failed.format(message))
            // Keep the existing bindings untouched: no Ready state, so the
            // confirm action stays disabled and saveSelection() is a no-op.
            ui = ApplyUi.Failed(message)
        }
    }

    val saveSelection = {
        val config = target
        val ready = ui as? ApplyUi.Ready
        if (!isSaving && config != null && ready != null) {
            val savedForId = config.id
            scope.launch {
                isSaving = true
                // ED-17: pass the snapshot's profile ids so profiles added
                // while the sheet was open are not treated as unselected.
                viewModel.applyOverrideToProfiles(
                    savedForId,
                    ready.selected,
                    knownProfileIds = ready.profiles.map { it.uuid }.toSet(),
                ).onSuccess {
                    if (currentTarget?.id == savedForId) {
                        context.toast(FlyTxt.Override.ApplySheet.Success)
                        onDismiss()
                    }
                }
                .onFailure { error ->
                    if (currentTarget?.id == savedForId) {
                        context.toast(
                            FlyTxt.Override.ApplySheet.Failed.format(
                                error.message ?: FlyTxt.Util.Error.UnknownError
                            )
                        )
                    }
                }
                isSaving = false
            }
        }
    }

    AppActionBottomSheet(
        show = target != null,
        title = FlyTxt.Override.ApplySheet.Title,
        startAction = {
            AppBottomSheetCloseAction(
                // ED-17: cannot close (and open another sheet) mid-save.
                enabled = !isSaving,
                onClick = onDismiss,
                contentDescription = FlyTxt.Override.ApplySheet.Button.Cancel,
            )
        },
        endAction = {
            AppBottomSheetConfirmAction(
                enabled = !isSaving && ui is ApplyUi.Ready,
                onClick = saveSelection,
                contentDescription = FlyTxt.Override.ApplySheet.Button.Confirm,
            )
        },
        onDismissRequest = { if (!isSaving) onDismiss() },
        insideMargin = DpSize(UiDp.dp12, UiDp.dp16),
        enableNestedScroll = true,
    ) {
        Column(modifier = Modifier.fillMaxWidth().wrapContentHeight().padding(bottom = UiDp.dp16), verticalArrangement = Arrangement.spacedBy(UiDp.dp16)) {
            when (val state = ui) {
                ApplyUi.Loading -> { Spacer(modifier = Modifier.height(UiDp.dp24)) }

                is ApplyUi.Failed -> {
                    Text(
                        text = FlyTxt.Override.ApplySheet.Failed.format(state.message),
                        color = colorScheme.onSurfaceVariantSummary,
                    )
                }

                is ApplyUi.Ready -> {
                    if (state.profiles.isEmpty()) { Text(text = FlyTxt.Override.ApplySheet.Empty, color = colorScheme.onSurfaceVariantSummary) } else {
                        Card(applyHorizontalPadding = false) {
                            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = componentSizes.profileSettingsListMaxHeight)) {
                                items(items = state.profiles, key = { it.uuid }) { profile ->
                                    val isSelected = profile.uuid in state.selected
                                    SwitchPreference(
                                        title = profile.name,
                                        checked = isSelected,
                                        onCheckedChange = { checked ->
                                            if (isSaving) return@SwitchPreference
                                            val current = ui as? ApplyUi.Ready ?: return@SwitchPreference
                                            ui = current.copy(
                                                selected = if (checked) {
                                                    current.selected + profile.uuid
                                                } else {
                                                    current.selected - profile.uuid
                                                },
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
