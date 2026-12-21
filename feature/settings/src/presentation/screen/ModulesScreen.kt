package com.suanran.dreambox.feature.settings.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.misc.PreferenceSwitchItem
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.feature.settings.presentation.pack.PACKS_VISIBILITY_SCOPE
import com.suanran.dreambox.feature.settings.presentation.pack.PackStore
import com.suanran.dreambox.presentation.component.sortable.loadHiddenSections
import com.suanran.dreambox.presentation.component.sortable.saveHiddenSections
import com.suanran.dreambox.presentation.navigation.Navigator
import com.tencent.mmkv.MMKV
import org.koin.compose.koinInject
import org.koin.core.qualifier.named
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class ModuleToggle(val key: String, val title: String, val summary: String)

// PM-19：只列「更多」页设置节真实存在的入口。覆写/Meta/实验室已移入工具页且
// 工具页入口不读隐藏集，旧版在此列三者的开关是拨了无效果的死开关，已移除。
private val MAIN_MODULES = listOf(
    ModuleToggle("app", "应用", "应用设置入口"),
    ModuleToggle("network", "网络", "网络设置入口"),
    ModuleToggle("log", "日志", "日志入口"),
    ModuleToggle("about", "关于", "关于入口"),
)

private val LAB_MODULES = listOf(
    ModuleToggle("theme", "主题", "浏览、安装和管理主题"),
    ModuleToggle("packs", "插件", "重型功能按需下载，删掉腾空间"),
    ModuleToggle("hidden", "已隐藏的模块", "管理所有隐藏的功能模块"),
)

// PM-19：隐藏集读写统一走 SettingsModuleVisibility（可观察），不再自维护一份。
/**
 * 模块：各页面的功能模块开关。与既有的「隐藏模块」是同一套存储：
 * 在这里关掉的模块会从对应页面隐藏，也能在「已隐藏的模块」页恢复。
 */
@Composable
fun ModulesScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val mmkv: MMKV = koinInject(named("settings"))
    var mainHidden by remember { mutableStateOf(SettingsModuleVisibility.current(mmkv)) }
    var labHidden by remember { mutableStateOf(loadHiddenSections(mmkv, "lab")) }
    var packHidden by remember { mutableStateOf(loadHiddenSections(mmkv, PACKS_VISIBILITY_SCOPE)) }

    // A-32：从「已隐藏的模块」页改完返回时回读隐藏集，开关不陈旧。
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                mainHidden = SettingsModuleVisibility.current(mmkv)
                labHidden = loadHiddenSections(mmkv, "lab")
                packHidden = loadHiddenSections(mmkv, PACKS_VISIBILITY_SCOPE)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "模块",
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
                    text = FlyTxt.Settings.MoreSection.ToolsEntriesNote,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                // A-32：说清开关语义——只隐藏入口，不停用/不卸载已装功能包与模块。
                Text(
                    text = "这里的开关只隐藏入口：关掉不会停用或删除已安装的功能包/模块，" +
                        "它们的数据与开关状态都保留，重新打开即可恢复入口。" +
                        "要真正停用模块，去插件页拨模块开关；要删功能包，去插件页删除。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                Text(
                    text = "设置主页模块",
                    style = MiuixTheme.textStyles.title4,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item {
                BocchiCard(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        MAIN_MODULES.forEach { module ->
                            PreferenceSwitchItem(
                                title = module.title,
                                summary = module.summary,
                                checked = module.key !in mainHidden,
                                onCheckedChange = { on ->
                                    mainHidden = if (on) mainHidden - module.key else mainHidden + module.key
                                    SettingsModuleVisibility.save(mmkv, mainHidden)
                                },
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    text = "实验室模块",
                    style = MiuixTheme.textStyles.title4,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item {
                BocchiCard(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        LAB_MODULES.forEach { module ->
                            PreferenceSwitchItem(
                                title = module.title,
                                summary = module.summary,
                                checked = module.key !in labHidden,
                                onCheckedChange = { on ->
                                    labHidden = if (on) labHidden - module.key else labHidden + module.key
                                    saveHiddenSections(mmkv, "lab", labHidden)
                                },
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    text = "插件模块",
                    style = MiuixTheme.textStyles.title4,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item {
                BocchiCard(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        PackStore.REGISTRY.forEach { def ->
                            PreferenceSwitchItem(
                                title = def.name,
                                summary = "插件页里的这个包",
                                checked = def.id !in packHidden,
                                onCheckedChange = { on ->
                                    packHidden = if (on) packHidden - def.id else packHidden + def.id
                                    saveHiddenSections(mmkv, PACKS_VISIBILITY_SCOPE, packHidden)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
