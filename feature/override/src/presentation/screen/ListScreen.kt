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

package com.suanran.dreambox.feature.override.presentation.screen

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.feature.override.presentation.component.OverrideAnimatedFab
import com.suanran.dreambox.feature.override.presentation.viewmodel.OverrideConfigViewModel
import com.suanran.dreambox.feature.override.presentation.component.rememberOverrideFabController
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.card.Card
import com.suanran.dreambox.presentation.component.dialog.AppActionBottomSheet
import com.suanran.dreambox.presentation.component.dialog.AppBottomSheetCloseAction
import com.suanran.dreambox.presentation.component.dialog.AppBottomSheetConfirmAction
import com.suanran.dreambox.presentation.component.dialog.AppDialog
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.CenteredText
import com.suanran.dreambox.presentation.component.misc.Title
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.BadgePlus
import com.suanran.dreambox.presentation.icon.flycat.Delete
import com.suanran.dreambox.presentation.icon.flycat.Copy
import com.suanran.dreambox.presentation.icon.flycat.Edit
import com.suanran.dreambox.presentation.icon.flycat.Share
import com.suanran.dreambox.presentation.icon.flycat.ShieldCheck
import com.suanran.dreambox.presentation.icon.flycat.ShieldMinus
import com.suanran.dreambox.presentation.theme.AnimationSpecs
import com.suanran.dreambox.presentation.theme.Spacing
import com.suanran.dreambox.presentation.theme.UiDp
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.WindowSpinnerPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import com.suanran.dreambox.presentation.component.help.ModuleHelpAction
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.misc.BocchiSectionTitle
import com.suanran.dreambox.presentation.component.misc.BocchiStickerButton
import com.suanran.dreambox.presentation.component.misc.BocchiCircleButton
import com.suanran.dreambox.presentation.component.misc.BocchiPink
import com.suanran.dreambox.presentation.component.misc.BocchiPinkBg
import com.suanran.dreambox.presentation.component.misc.BocchiBlueBg
import com.suanran.dreambox.presentation.component.misc.BocchiBlueFg
import com.suanran.dreambox.presentation.component.misc.BocchiStar
import com.suanran.dreambox.presentation.component.misc.BocchiTextDark
import com.suanran.dreambox.presentation.component.misc.BocchiTextGray

private val overrideConfigItemGap = Spacing().space12

// ED-05 (defence in depth): the module aggregate override is managed by
// ModuleOverrideBridge; if it ever leaks into either list it must not be
// shown with edit/delete/apply actions, so it is filtered out here as well
// as in the ViewModel/store.
private const val AGGREGATE_OVERRIDE_ID = "dreambox-modules"

@Composable
fun OverrideListScreen(onNavigateBack: () -> Unit, onOpenCodeEditor: (OverrideConfig) -> Unit) {
    val viewModel: OverrideConfigViewModel = koinViewModel()
    val userConfigs by viewModel.userConfigs.collectAsStateWithLifecycle()
    val builtInConfigs by viewModel.builtInConfigs.collectAsStateWithLifecycle()
    val usageCountMap by viewModel.usageCountMap.collectAsStateWithLifecycle()
    val pendingRevealConfigId by viewModel.pendingRevealConfigId.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val visibleUserConfigs =
        remember(userConfigs) { userConfigs.filterNot { it.id == AGGREGATE_OVERRIDE_ID } }
    val visibleBuiltInConfigs =
        remember(builtInConfigs) { builtInConfigs.filterNot { it.id == AGGREGATE_OVERRIDE_ID } }
    var isDuplicating by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    val scrollBehavior = MiuixScrollBehavior()

    val showCreateDialog = remember { mutableStateOf(false) }
    var createDialogMode by remember { mutableStateOf(OverrideConfigInputMode.CreateNew) }
    // 自带 / 导入 双栏页（2026-11-03 用户点单）
    var tabIndex by remember { mutableIntStateOf(0) }
    val showDeleteDialog = remember { mutableStateOf(false) }
    val deleteTargetConfig = remember { mutableStateOf<OverrideConfig?>(null) }
    val exportTargetConfig = remember { mutableStateOf<OverrideConfig?>(null) }
    val applyTargetConfig = remember { mutableStateOf<OverrideConfig?>(null) }

    val listState = rememberLazyListState()
    val createFabController = rememberOverrideFabController()
    val configItems =
        remember(visibleUserConfigs, usageCountMap) {
            visibleUserConfigs.map { config ->
                OverrideConfigListItem(
                    config = config,
                    isInUse = (usageCountMap[config.id] ?: 0) > 0,
                )
            }
        }
    val reorderState =
        rememberReorderableLazyListState(listState) { from, to ->
            // ED-15: LazyColumn item 0 is the tab bar, cards start at 1, so
            // convert to userConfigs indices before reordering. The reorder
            // also syncs every profile binding chain to the new order and
            // reapplies the active profile (see OverrideCrudUseCase), so
            // dragging changes the runtime apply priority, not just the list.
            if (from.index < 1 || to.index < 1) return@rememberReorderableLazyListState
            scope.launch {
                viewModel
                    .reorderUserConfigs(from.index - 1, to.index - 1)
                    .onFailure { context.toast(FlyTxt.Override.Error.ReorderFailed) }
            }
        }

    // ED-04: built-ins cannot be edited in place (saving one always failed);
    // copy to a user-owned override and open the copy in the editor instead.
    // User configs get the same copy entry point.
    fun duplicateAndEdit(config: OverrideConfig) {
        if (isDuplicating) return
        isDuplicating = true
        scope.launch {
            viewModel
                .duplicateConfig(config.id)
                .onSuccess { copy ->
                    tabIndex = 1
                    onOpenCodeEditor(copy)
                }
                .onFailure { context.toast(FlyTxt.Override.Error.CopyFailed) }
            isDuplicating = false
        }
    }

    val exportConfigLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val uri = result.data?.data
            val targetConfig = exportTargetConfig.value
            if (uri == null || targetConfig == null) {
                exportTargetConfig.value = null
                return@rememberLauncherForActivityResult
            }

            // ED-19: export the latest stored content (not the list
            // snapshot) and do the stream write on IO, not the main thread.
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val latestContent =
                            viewModel.getConfigContent(targetConfig.id)
                                ?: error("Override content unavailable")
                        context.contentResolver.openOutputStream(uri)?.use { output ->
                            output.write(latestContent.toByteArray())
                            output.flush()
                        } ?: error("Cannot open export destination")
                    }
                    context.toast(FlyTxt.Override.Export.Success.format(targetConfig.name))
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    context.toast(FlyTxt.Override.Export.Failed.format(targetConfig.name))
                } finally {
                    exportTargetConfig.value = null
                }
            }
        }

    fun launchExport(config: OverrideConfig) {
        exportTargetConfig.value = config
        exportConfigLauncher.launch(
            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = config.contentType.exportMimeType
                // ED-19: imported names can contain '/' etc.; sanitize so
                // EXTRA_TITLE is always a legal file name.
                putExtra(Intent.EXTRA_TITLE, sanitizeExportFileName(config))
            },
        )
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(configItems, pendingRevealConfigId) {
        val targetId = pendingRevealConfigId ?: return@LaunchedEffect
        tabIndex = 1
        val targetIndex = configItems.indexOfFirst { it.config.id == targetId }
        if (targetIndex < 0) return@LaunchedEffect
        listState.animateScrollToItem(targetIndex + 1) // +1: item 0 is the tab bar
        viewModel.consumePendingRevealConfig(targetId)
    }

    Scaffold(
        floatingActionButton = {
            OverrideAnimatedFab(
                controller = createFabController,
                visible = !showCreateDialog.value && tabIndex == 1,
                imageVector = FlyCat.BadgePlus,
                contentDescription = FlyTxt.Override.Action.Create,
                onClick = {
                    createDialogMode = OverrideConfigInputMode.CreateNew
                    showCreateDialog.value = true
                },
            )
        },
        topBar = { TopBar(title = FlyTxt.Override.Title, scrollBehavior = scrollBehavior, navigationIconPadding = 0.dp, navigationIcon = { NavigationBackIcon(onNavigateBack = onNavigateBack) }, actions = { ModuleHelpAction("override") }) },
    ) { paddingValues ->
        val mainLikePadding = rememberStandalonePageMainPadding()
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(paddingValues, mainLikePadding),
            lazyListState = listState,
            onScrollDirectionChanged = createFabController::onScrollDirectionChanged,
        ) {
            item(key = "override-tabs", contentType = "override-tabs") {
                OverrideTabBar(selected = tabIndex, onSelect = { tabIndex = it })
            }
            when {
                visibleUserConfigs.isEmpty() && visibleBuiltInConfigs.isEmpty() -> {
                    item(key = "override-empty", contentType = "override-empty") {
                        CenteredText(
                            firstLine = FlyTxt.Override.Empty.Title,
                            secondLine = FlyTxt.Override.Empty.Hint,
                            modifier = Modifier.fillParentMaxSize(),
                            showEmptyResourceIllustration = true,
                        )
                    }
                }

                tabIndex == 0 -> {
                    items(
                        items = visibleBuiltInConfigs,
                        key = { it.id },
                        contentType = { "builtin-override-card" },
                    ) { config ->
                        OverrideBuiltInConfigCard(
                            config = config,
                            onExport = { launchExport(config) },
                            onApply = { applyTargetConfig.value = config },
                            onDuplicate = { duplicateAndEdit(config) },
                        )
                    }
                }

                else -> {
                    if (configItems.isEmpty()) {
                        item(key = "user-empty", contentType = "user-empty") {
                            CenteredText(
                                firstLine = FlyTxt.Override.Empty.UserTitle,
                                secondLine = FlyTxt.Override.Empty.UserHint,
                                modifier = Modifier.fillParentMaxSize(),
                            )
                        }
                    } else {
                        items(
                            items = configItems,
                            key = { it.config.id },
                            contentType = { "override-config-card" },
                        ) { item ->
                            val config = item.config
                            ReorderableItem(state = reorderState, key = config.id) { isDragging ->
                                OverrideConfigCard(
                                    config = config,
                                    isDragging = isDragging,
                                    isInUse = item.isInUse,
                                    onExport = { launchExport(config) },
                                    onDuplicate = { duplicateAndEdit(config) },
                                    onDelete = {
                                        deleteTargetConfig.value = config
                                        showDeleteDialog.value = true
                                    },
                                    onApply = { applyTargetConfig.value = config },
                                    onEdit = { onOpenCodeEditor(config) },
                                )
                            }
                        }
                    }
                }
            }
        }

        CreateConfigDialog(
            show = showCreateDialog,
            initialMode = createDialogMode,
            onConfirmCreate = { name, contentType ->
                viewModel
                    .createConfig(name = name, contentType = contentType)
                    .onFailure { context.toast(FlyTxt.Override.Error.CreateFailed) }
                    .isSuccess
            },
            onConfirmImport = { content, sourceName ->
                viewModel
                    .importConfig(content, sourceName)
                    .onFailure {
                        // ED-22: never surface raw error.message (it may embed
                        // a credential-bearing URL or file path).
                        context.toast(
                            FlyTxt.Override.Import.Failed.format(FlyTxt.Util.Error.UnknownError)
                        )
                    }
                    .isSuccess
            },
            onConfirmNetworkImport = viewModel::importConfigFromUrl,
            onDismiss = { showCreateDialog.value = false },
        )

        DeleteConfirmDialog(
            show = showDeleteDialog,
            config = deleteTargetConfig.value,
            viewModel = viewModel,
            onConfirm = {
                // ED-16: only close on confirmed deletion; failure (including
                // a false result from the store) stays visible to the user.
                val targetId = deleteTargetConfig.value?.id
                if (targetId != null && !isDeleting) {
                    isDeleting = true
                    scope.launch {
                        viewModel
                            .deleteConfig(targetId)
                            .onSuccess {
                                deleteTargetConfig.value = null
                                showDeleteDialog.value = false
                            }
                            .onFailure { context.toast(FlyTxt.Override.Error.DeleteFailed) }
                        isDeleting = false
                    }
                }
            },
            onDismiss = {
                deleteTargetConfig.value = null
                showDeleteDialog.value = false
            },
        )

        OverrideApplyToProfilesSheet(
            target = applyTargetConfig.value,
            viewModel = viewModel,
            onDismiss = { applyTargetConfig.value = null },
        )
    }
}

@Composable
private fun ReorderableCollectionItemScope.OverrideConfigCard(
    config: OverrideConfig,
    isDragging: Boolean,
    isInUse: Boolean,
    onExport: () -> Unit,
    onDuplicate: () -> Unit,
    onApply: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    BocchiCard(
        modifier =
            Modifier.fillMaxWidth()
                .padding(vertical = overrideConfigItemGap / 2)
                .longPressDraggableHandle()
                .alpha(if (isDragging) 0.92f else 1f),
        insideMargin = PaddingValues(horizontal = UiDp.dp14, vertical = UiDp.dp12),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiDp.dp12),
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = config.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = BocchiTextDark,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = config.contentType.label,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = BocchiTextGray,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OverrideConfigStateIndicator(inUse = isInUse, modifier = Modifier.size(30.dp))
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = UiDp.dp10),
            thickness = UiDp.dp0_5,
            color = BocchiPink.copy(alpha = 0.35f),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp8)) {
                BocchiCircleButton(
                    pink = false,
                    onClick = onExport,
                ) {
                    Icon(
                        imageVector = FlyCat.Share,
                        contentDescription = FlyTxt.Override.Card.Export,
                        tint = Color.White,
                        modifier = Modifier.size(UiDp.dp18),
                    )
                }
                BocchiCircleButton(
                    pink = false,
                    onClick = onDuplicate,
                ) {
                    Icon(
                        imageVector = FlyCat.Copy,
                        contentDescription = FlyTxt.Override.Card.Copy,
                        tint = Color.White,
                        modifier = Modifier.size(UiDp.dp18),
                    )
                }
                BocchiCircleButton(
                    pink = false,
                    onClick = onDelete,
                ) {
                    Icon(
                        imageVector = FlyCat.Delete,
                        contentDescription = FlyTxt.Override.Card.Delete,
                        tint = Color.White,
                        modifier = Modifier.size(UiDp.dp18),
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            BocchiStickerButton(
                text = FlyTxt.Override.Card.ApplyButton,
                onClick = onApply,
                pink = false,
                modifier = Modifier.padding(end = UiDp.dp8),
            )
            BocchiStickerButton(
                text = FlyTxt.Override.Card.EditButton,
                onClick = onEdit,
                pink = true,
            )
        }
    }
}

@Composable
private fun OverrideConfigStateIndicator(inUse: Boolean, modifier: Modifier = Modifier) {
    val tint = if (inUse) BocchiBlueFg else BocchiTextGray
    Box(
        modifier =
            modifier
                .size(30.dp)
                .background(
                    color = if (inUse) BocchiBlueBg else BocchiPinkBg,
                    shape = CircleShape,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (inUse) FlyCat.ShieldCheck else FlyCat.ShieldMinus,
            contentDescription =
                if (inUse) FlyTxt.Override.Status.InUse else FlyTxt.Override.Status.NotInUse,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun OverrideBuiltInConfigCard(
    config: OverrideConfig,
    onExport: () -> Unit,
    onApply: () -> Unit,
    onDuplicate: () -> Unit,
) {
    BocchiCard(
        modifier = Modifier.fillMaxWidth().padding(vertical = overrideConfigItemGap / 2),
        insideMargin = PaddingValues(horizontal = UiDp.dp14, vertical = UiDp.dp12),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiDp.dp12),
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = config.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = BocchiTextDark,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = config.contentType.label,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = BocchiTextGray,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OverrideBuiltInIndicator()
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = UiDp.dp10),
            thickness = UiDp.dp0_5,
            color = BocchiPink.copy(alpha = 0.35f),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            BocchiCircleButton(
                pink = false,
                onClick = onExport,
            ) {
                Icon(
                    imageVector = FlyCat.Share,
                    contentDescription = FlyTxt.Override.Card.Export,
                    tint = Color.White,
                    modifier = Modifier.size(UiDp.dp18),
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            BocchiStickerButton(
                text = FlyTxt.Override.Card.ApplyButton,
                onClick = onApply,
                pink = false,
                modifier = Modifier.padding(end = UiDp.dp8),
            )
            // ED-04: no direct edit for built-ins (it could never save);
            // copy to "my overrides" and edit the copy.
            BocchiStickerButton(
                text = FlyTxt.Override.Card.Copy,
                onClick = onDuplicate,
                pink = true,
            )
        }
    }
}

@Composable
private fun OverrideBuiltInIndicator() {
    Box(
        modifier =
            Modifier.size(30.dp)
                .background(color = BocchiPinkBg, shape = CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = FlyCat.ShieldCheck,
            contentDescription = FlyTxt.Override.Status.BuiltIn,
            tint = BocchiStar,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun CreateConfigDialog(
    show: MutableState<Boolean>,
    initialMode: OverrideConfigInputMode,
    // Return true only once the create/import actually succeeded, so the
    // dialog stays open (with a toast) on failure instead of closing first.
    onConfirmCreate: suspend (String, OverrideContentType) -> Boolean,
    onConfirmImport: suspend (String, String) -> Boolean,
    onConfirmNetworkImport: suspend (String) -> Result<OverrideConfig>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var inputMode by remember(show.value, initialMode) { mutableStateOf(initialMode) }
    val nameTextFieldValueState = remember(show.value) { mutableStateOf(TextFieldValue()) }
    var contentType by remember(show.value) { mutableStateOf(OverrideContentType.Yaml) }
    var selectedImportUri by remember(show.value) { mutableStateOf<Uri?>(null) }
    var selectedImportFileName by remember(show.value) { mutableStateOf("") }
    var networkImportUrl by remember(show.value) { mutableStateOf("") }
    var isBusy by remember(show.value) { mutableStateOf(false) }
    var stableContentHeightPx by remember(show.value) { mutableStateOf(0) }
    val canConfirm =
        when (inputMode) {
            OverrideConfigInputMode.CreateNew -> nameTextFieldValueState.value.text.isNotBlank()
            OverrideConfigInputMode.LocalFile ->
                selectedImportUri != null && selectedImportFileName.isNotBlank()
            OverrideConfigInputMode.NetworkUrl -> networkImportUrl.isNotBlank() && !isBusy
        }
    val stableContentHeight =
        remember(stableContentHeightPx, density) {
            if (stableContentHeightPx <= 0) {
                UiDp.dp0
            } else {
                with(density) { stableContentHeightPx.toDp() }
            }
        }
    val importConfigLauncher =
        rememberLauncherForActivityResult(contract = ActivityResultContracts.GetContent()) { uri ->
            selectedImportUri = uri
            selectedImportFileName = ""
            if (uri == null) return@rememberLauncherForActivityResult
            // ED-07: ContentResolver query is IPC/IO; keep it off the main thread.
            scope.launch {
                selectedImportFileName =
                    withContext(Dispatchers.IO) {
                        context.contentResolver
                            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { cursor ->
                                val columnIndex =
                                    cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (cursor.moveToFirst() && columnIndex >= 0) {
                                    cursor.getString(columnIndex)
                                } else {
                                    ""
                                }
                            }
                            .orEmpty()
                            .ifBlank {
                                uri.lastPathSegment
                                    ?.substringAfterLast('/')
                                    ?.substringAfterLast('\\')
                                    .orEmpty()
                            }
                    }
            }
        }

    AppActionBottomSheet(
        show = show.value,
        title = FlyTxt.Override.Dialog.Create.Title,
        startAction = { AppBottomSheetCloseAction(onClick = onDismiss) },
        endAction = {
            AppBottomSheetConfirmAction(
                enabled = canConfirm && !isBusy,
                contentDescription = FlyTxt.Override.Action.Create,
                onClick = {
                    if (!canConfirm || isBusy) return@AppBottomSheetConfirmAction
                    keyboardController?.hide()
                    when (inputMode) {
                        OverrideConfigInputMode.CreateNew -> {
                            val name = nameTextFieldValueState.value.text
                            scope.launch {
                                isBusy = true
                                if (onConfirmCreate(name, contentType)) show.value = false
                                isBusy = false
                            }
                        }

                        OverrideConfigInputMode.LocalFile -> {
                            val importUri = selectedImportUri ?: return@AppBottomSheetConfirmAction
                            val fileName = selectedImportFileName
                            scope.launch {
                                isBusy = true
                                // ED-07: read the picked file on IO, not main.
                                val content =
                                    try {
                                        withContext(Dispatchers.IO) {
                                            context.contentResolver
                                                .openInputStream(importUri)
                                                ?.bufferedReader()
                                                ?.use { reader -> reader.readText() }
                                        }
                                    } catch (error: CancellationException) {
                                        throw error
                                    } catch (_: Exception) {
                                        null
                                    }
                                if (content == null) {
                                    // ED-22: fixed text, no raw error.message.
                                    context.toast(
                                        FlyTxt.Override.Import.FileError.format(
                                            FlyTxt.Util.Error.UnknownError
                                        )
                                    )
                                } else if (onConfirmImport(content, fileName)) {
                                    show.value = false
                                }
                                isBusy = false
                            }
                        }

                        OverrideConfigInputMode.NetworkUrl -> {
                            val url = networkImportUrl.trim()
                            scope.launch {
                                isBusy = true
                                // ED-07: ViewModel/use case run the fetch on IO.
                                // ED-22: fixed text; error.message may embed a
                                // credential-bearing URL.
                                onConfirmNetworkImport(url)
                                    .onSuccess { show.value = false }
                                    .onFailure {
                                        context.toast(
                                            FlyTxt.Override.Import.NetworkError.format(
                                                FlyTxt.Util.Error.UnknownError
                                            )
                                        )
                                    }
                                isBusy = false
                            }
                        }
                    }
                },
            )
        },
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().wrapContentHeight().padding(bottom = UiDp.dp16),
            verticalArrangement = Arrangement.spacedBy(UiDp.dp16),
        ) {
            OverrideInputModeSelector(
                selectedMode = inputMode,
                onSelectedModeChange = { inputMode = it },
            )
            if (inputMode == OverrideConfigInputMode.CreateNew) {
                OverrideTypeSelector(
                    selectedType = contentType,
                    onSelectedTypeChange = { contentType = it },
                )
            }
            Box(modifier = Modifier.fillMaxWidth().heightIn(min = stableContentHeight)) {
                Crossfade(
                    targetState = inputMode,
                    animationSpec = tween(AnimationSpecs.DURATION_CROSSFADE),
                    label = "OverrideInputModeContent",
                ) { currentInputMode ->
                    when (currentInputMode) {
                        OverrideConfigInputMode.CreateNew -> {
                            Column(
                                modifier =
                                    Modifier.fillMaxWidth().onSizeChanged {
                                        stableContentHeightPx =
                                            maxOf(stableContentHeightPx, it.height)
                                    },
                                verticalArrangement = Arrangement.spacedBy(UiDp.dp16),
                            ) {
                                TextField(
                                    value = nameTextFieldValueState.value,
                                    onValueChange = { updatedTextFieldValue ->
                                        nameTextFieldValueState.value = updatedTextFieldValue
                                    },
                                    label = FlyTxt.Override.Dialog.Create.Name,
                                    useLabelAsPlaceholder = true,
                                )
                            }
                        }

                        OverrideConfigInputMode.LocalFile -> {
                            ImportOverrideFileContent(
                                modifier =
                                    Modifier.fillMaxWidth().onSizeChanged {
                                        stableContentHeightPx =
                                            maxOf(stableContentHeightPx, it.height)
                                    },
                                fileName = selectedImportFileName,
                                onPickFile = { importConfigLauncher.launch("*/*") },
                            )
                        }

                        OverrideConfigInputMode.NetworkUrl -> {
                            ImportOverrideNetworkContent(
                                modifier =
                                    Modifier.fillMaxWidth().onSizeChanged {
                                        stableContentHeightPx =
                                            maxOf(stableContentHeightPx, it.height)
                                    },
                                url = networkImportUrl,
                                enabled = !isBusy,
                                onUrlChange = { networkImportUrl = it },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverrideInputModeSelector(
    selectedMode: OverrideConfigInputMode,
    onSelectedModeChange: (OverrideConfigInputMode) -> Unit,
) {
    val inputModeOptions = remember { OverrideConfigInputMode.entries.toList() }
    val selectedModeIndex = inputModeOptions.indexOf(selectedMode).coerceAtLeast(0)
    val inputModeItems = remember { inputModeOptions.map { inputMode -> DropdownItem(title = inputMode.label) } }

    top.yukonga.miuix.kmp.basic.Card {
        WindowSpinnerPreference(
            title = FlyTxt.ProfilesPage.Type.Title,
            items = inputModeItems,
            selectedIndex = selectedModeIndex,
            onSelectedIndexChange = { index ->
                inputModeOptions.getOrNull(index)?.let(onSelectedModeChange)
            },
        )
    }
}

@Composable
private fun OverrideTypeSelector(
    selectedType: OverrideContentType,
    onSelectedTypeChange: (OverrideContentType) -> Unit,
) {
    val contentTypeOptions = remember { OverrideContentType.entries.toList() }
    val selectedTypeIndex = contentTypeOptions.indexOf(selectedType).coerceAtLeast(0)
    val contentTypeItems = remember { contentTypeOptions.map { contentType -> DropdownItem(title = contentType.label) } }

    top.yukonga.miuix.kmp.basic.Card {
        WindowSpinnerPreference(
            title = FlyTxt.Override.Dialog.Create.Type,
            items = contentTypeItems,
            selectedIndex = selectedTypeIndex,
            onSelectedIndexChange = { index ->
                contentTypeOptions.getOrNull(index)?.let(onSelectedTypeChange)
            },
        )
    }
}

@Composable
private fun ImportOverrideFileContent(
    modifier: Modifier = Modifier,
    fileName: String,
    onPickFile: () -> Unit,
) {
    Box(
        modifier =
            modifier.clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onPickFile,
            )
    ) {
        TextField(
            value = fileName,
            onValueChange = {},
            label = FlyTxt.ProfilesPage.Input.SelectFile,
            useLabelAsPlaceholder = true,
            readOnly = true,
            enabled = false,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ImportOverrideNetworkContent(
    modifier: Modifier = Modifier,
    url: String,
    enabled: Boolean,
    onUrlChange: (String) -> Unit,
) {
    TextField(
        value = url,
        onValueChange = onUrlChange,
        label = FlyTxt.Override.Dialog.Create.Url,
        useLabelAsPlaceholder = true,
        singleLine = true,
        enabled = enabled,
        modifier = modifier,
    )
}

@Composable
private fun DeleteConfirmDialog(
    show: MutableState<Boolean>,
    config: OverrideConfig?,
    viewModel: OverrideConfigViewModel,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var isInUse by remember { mutableStateOf(false) }

    LaunchedEffect(show.value, config?.id) {
        isInUse = if (show.value && config != null) viewModel.isConfigInUse(config.id) else false
    }

    val summary =
        when {
            config == null -> ""
            isInUse -> FlyTxt.Override.Dialog.Delete.InUseMessage.format(config.name)
            else -> FlyTxt.Override.Dialog.Delete.Message.format(config.name)
        }

    AppDialog(
        show = show.value,
        title = FlyTxt.Override.Dialog.Delete.Title,
        summary = summary,
        onDismissRequest = onDismiss,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp12)) {
            Button(modifier = Modifier.weight(1f), onClick = onDismiss) {
                Text(FlyTxt.Override.Dialog.Button.Cancel)
            }
            Button(
                modifier = Modifier.weight(1f),
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(text = FlyTxt.Override.Dialog.Button.Delete, color = colorScheme.onPrimary)
            }
        }
    }
}

private data class OverrideConfigListItem(
    val config: OverrideConfig,
    val isInUse: Boolean,
)

private enum class OverrideConfigInputMode {
    CreateNew,
    LocalFile,
    NetworkUrl,
}

/**
 * ED-19: config names (especially imported ones) may contain path separators
 * or other characters that are illegal in a file name; replace them so the
 * document picker gets a usable EXTRA_TITLE.
 */
private fun sanitizeExportFileName(config: OverrideConfig): String {
    val sanitized =
        config.name
            .map { char ->
                if (char in "\\/:*?\"<>|" || char.isISOControl()) '_' else char
            }
            .joinToString("")
            .trim()
            .trimEnd('.', ' ')
            .take(100)
            .trimEnd('.', ' ')
            .ifBlank { "override" }
    return "$sanitized.${config.contentType.extension}"
}

private val OverrideContentType.label: String
    get() =
        when (this) {
            OverrideContentType.Yaml -> "YAML"
            OverrideContentType.JavaScript -> "JavaScript"
        }

private val OverrideContentType.exportMimeType: String
    get() = when (this) {
        OverrideContentType.Yaml -> "application/x-yaml"
        OverrideContentType.JavaScript -> "application/javascript"
    }

private val OverrideConfigInputMode.label: String
    get() =
        when (this) {
            OverrideConfigInputMode.CreateNew -> FlyTxt.Override.Action.New
            OverrideConfigInputMode.LocalFile -> FlyTxt.ProfilesPage.Type.LocalFile
            OverrideConfigInputMode.NetworkUrl -> FlyTxt.Override.Action.NetworkImport
        }


@Composable
private fun OverrideTabBar(selected: Int, onSelect: (Int) -> Unit) {
    val labels = listOf(FlyTxt.Override.Section.BuiltIn, FlyTxt.Override.Section.User)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(BocchiPinkBg)
            .padding(4.dp),
    ) {
        labels.forEachIndexed { index, label ->
            val isSel = index == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(50))
                    .background(if (isSel) BocchiPink else Color.Transparent)
                    .clickable { onSelect(index) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 14.sp,
                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSel) Color.White else BocchiTextDark,
                )
            }
        }
    }
}
