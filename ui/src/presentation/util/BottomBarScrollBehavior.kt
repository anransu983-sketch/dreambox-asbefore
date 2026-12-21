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

package com.suanran.dreambox.presentation.util

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlin.math.abs

@Stable
class BottomBarScrollBehavior {
    var isBottomBarVisible by mutableStateOf(true)
        private set

    var isAutoHideEnabled by mutableStateOf(true)

    private val scrollThreshold = 12f
    private val flingThreshold = 120f

    private var lastToggleTime = 0L
    private val toggleDelay = 150L

    private var accumulatedScroll = 0f

    val nestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!isAutoHideEnabled) return Offset.Zero
                if (source != NestedScrollSource.UserInput) return Offset.Zero

                updateVisibilityFromDelta(available.y)
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (!isAutoHideEnabled) return Offset.Zero
                if (source != NestedScrollSource.UserInput) return Offset.Zero

                val delta =
                    when {
                        abs(consumed.y) >= 0.5f -> consumed.y
                        abs(available.y) >= 0.5f -> available.y
                        else -> 0f
                    }
                if (delta == 0f) return Offset.Zero

                updateVisibilityFromDelta(delta)
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (!isAutoHideEnabled) return Velocity.Zero

                accumulatedScroll = 0f
                val velocityY =
                    when {
                        abs(consumed.y) >= flingThreshold -> consumed.y
                        abs(available.y) >= flingThreshold -> available.y
                        else -> 0f
                    }

                when {
                    velocityY < 0f -> hideBottomBar()
                    velocityY > 0f -> showBottomBar()
                }
                return Velocity.Zero
            }
        }

    private fun updateVisibilityFromDelta(deltaY: Float) {
        if (abs(deltaY) < 0.5f) return

        val reversedWhileShowing = accumulatedScroll > 0f && deltaY < 0f
        val reversedWhileHiding = accumulatedScroll < 0f && deltaY > 0f
        if (reversedWhileShowing || reversedWhileHiding) {
            accumulatedScroll = 0f
        }

        accumulatedScroll += deltaY

        if (abs(accumulatedScroll) >= scrollThreshold) {
            if (accumulatedScroll < 0f) hideBottomBar() else showBottomBar()
            accumulatedScroll = 0f
        }
    }

    fun showBottomBar(force: Boolean = false) {
        val currentTime = System.currentTimeMillis()
        if (!isBottomBarVisible && (force || currentTime - lastToggleTime >= toggleDelay)) {
            isBottomBarVisible = true
            lastToggleTime = currentTime
        }
    }

    fun hideBottomBar() {
        val currentTime = System.currentTimeMillis()
        if (isBottomBarVisible && currentTime - lastToggleTime >= toggleDelay) {
            isBottomBarVisible = false
            lastToggleTime = currentTime
        }
    }
}

@Composable
fun rememberBottomBarScrollBehavior(autoHideEnabled: Boolean = true): BottomBarScrollBehavior {
    // 实例保持稳定：开关拨动只更新标志，不重建状态导致可见性被重置。
    val behavior = remember { BottomBarScrollBehavior().apply { isAutoHideEnabled = autoHideEnabled } }
    LaunchedEffect(autoHideEnabled) {
        behavior.isAutoHideEnabled = autoHideEnabled
        if (!autoHideEnabled) behavior.showBottomBar(force = true)
    }
    return behavior
}

@Composable
fun BottomBarScrollBehavior.withLazyListState(listState: LazyListState): BottomBarScrollBehavior {
    val isAtTop by
        remember(listState) {
            derivedStateOf {
                listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            }
        }

    // 只在用户真把列表滚回顶部时才显底栏：预加载的相邻页/详情栏列表
    // 组合时本就在顶部，不能因此把当前页刚藏起的底栏顶回来。
    val isScrollInProgress by remember(listState) {
        derivedStateOf { listState.isScrollInProgress }
    }
    LaunchedEffect(isAtTop, isScrollInProgress) {
        if (isAtTop && isScrollInProgress) {
            showBottomBar()
        }
    }

    return this
}

val LocalBottomBarScrollBehavior = compositionLocalOf<BottomBarScrollBehavior?> { null }
