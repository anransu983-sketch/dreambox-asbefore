/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 */

@file:Suppress("FunctionName")

package com.suanran.dreambox.presentation.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.decompose.extensions.compose.stack.Children
import com.arkivanov.decompose.extensions.compose.stack.animation.StackAnimation
import com.arkivanov.decompose.extensions.compose.subscribeAsState
import com.arkivanov.decompose.router.stack.childStack
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.navigation.Navigator

@Composable
fun SecondaryDetailHost(navigator: Navigator, placeholderContent: (@Composable () -> Unit)? = null) {
    val componentContext = remember { DefaultComponentContext(LifecycleRegistry()) }
    val childStack = remember(componentContext, navigator) {
        componentContext.childStack(
            source = navigator.navigation,
            initialConfiguration = Route.About,
            serializer = null,
            handleBackButton = false,
        ) { rawRoute, _ ->
            DetailRouteChild(rawRoute as Route, navigator)
        }
    }
    val stack by childStack.subscribeAsState()
    // 详情栈自己的系统返回：多级时逐级 pop；单级非占位页时退回占位页；
    // 占位页本身不拦截，交给主界面（切回首页/退出）。
    val detailTop = navigator.backStack.lastOrNull()
    BackHandler(enabled = navigator.backStack.size > 1 || (detailTop != null && detailTop !is Route.About)) {
        if (!navigator.pop()) {
            navigator.replaceAll(listOf(Route.About))
        }
    }
    val animation: StackAnimation<Any, DetailRouteChild> = remember { flyStackAnimation() }
    Children(
        stack = stack,
        modifier = Modifier.fillMaxSize(),
        animation = animation,
    ) { child ->
        val content = placeholderContent
        if (child.configuration is Route.About && content != null) {
            content()
        } else {
            child.instance.Content()
        }
    }
}

private class DetailRouteChild(private val route: Route, private val navigator: Navigator) {
    @Composable
    fun Content() {
        CompositionLocalProvider(LocalNavigator provides navigator) {
            RouteContent(route, navigator)
        }
    }
}
