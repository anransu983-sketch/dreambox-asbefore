package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 工具箱共用选项芯片（1.253 UI 整容）。
 *
 * 教训：裸 Miuix Button 默认是浅灰底 + 白字，十个工具箱页全是这副样子，
 * 真机上看着像一排点不了的禁用按钮（1.252 配置版本页截图实测）。规则：
 * - 主操作 Button 加 colors = ButtonDefaults.buttonColorsPrimary()；
 * - 次操作 Button 把字色从 onPrimary 改成 onSurface（深字配浅灰底）；
 * - 选项类（模式/类型切换）一律用这个芯片：选中实心主色、未选描边，
 *   不再用 Button 冒充选项。临时规则页原有的 ChoiceChip 同款。
 */
@Composable
fun ToolboxChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MiuixTheme.colorScheme.primary
    val shape = RoundedCornerShape(17.dp)
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(shape)
            .background(if (selected) primary else Color.Transparent)
            .then(if (selected) Modifier else Modifier.border(1.dp, primary.copy(alpha = 0.55f), shape))
            // TB-S8：选项芯片带选中态语义，读屏能播报是否选中。
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) Color.White else primary,
        )
    }
}
