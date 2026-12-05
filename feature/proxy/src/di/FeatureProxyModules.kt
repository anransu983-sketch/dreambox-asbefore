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

package com.suanran.dreambox.feature.proxy.di

import com.suanran.dreambox.feature.proxy.domain.ProxyHealthCheckUseCase
import com.suanran.dreambox.feature.proxy.presentation.viewmodel.ProvidersViewModel
import com.suanran.dreambox.feature.proxy.presentation.viewmodel.ProxyViewModel
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

val featureProxyDomainModule = module {
    single { ProxyHealthCheckUseCase(get(), get()) }
}

val featureProxyViewModelModule = module {
    viewModel { ProxyViewModel(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), androidContext()) }
    viewModel { ProvidersViewModel(get(), get()) }
}

val featureProxyModules = listOf(featureProxyDomainModule, featureProxyViewModelModule)
