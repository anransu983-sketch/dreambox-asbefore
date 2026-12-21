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

package com.suanran.dreambox.feature.dashboard.domain

import com.suanran.dreambox.core.contract.CustomRoutingInitializer
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.model.override.OverrideInternalConstants
import com.suanran.dreambox.feature.dashboard.presentation.util.buildPresetTemplateYaml
import com.suanran.dreambox.feature.dashboard.presentation.util.defaultOverridePresetTemplateSelection

/**
 * 显式「确保默认内容存在」：仅供 App 启动预置与用户在配置里绑定自定义路由时调用。
 * HOME-38: 自定义路由页面本身不再调用本类（只读加载），看一眼页面不会生成默认
 * YAML 或补元数据把覆写激活进配置链；生成/治愈只发生在上述显式流程。
 */
class CustomRoutingBootstrapper(private val overrideConfigRepository: OverrideConfigRepository) : CustomRoutingInitializer {
    override suspend fun ensureDefaultContent(): String {
        val existingContent = overrideConfigRepository.loadCustomRoutingContent()
        if (!existingContent.isNullOrBlank()) {
            // Content file exists, but its metadata entry may be missing (e.g. content was
            // written without going through save()). The compile pipeline keeps the custom
            // routing override in a profile chain only when the metadata entry exists, so
            // re-save here to heal the metadata when it is absent.
            val hasMetadata =
                overrideConfigRepository.getById(
                    OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID
                ) != null
            if (!hasMetadata) {
                overrideConfigRepository.saveCustomRoutingContent(existingContent)
            }
            return existingContent
        }

        val generatedYaml = buildPresetTemplateYaml(defaultOverridePresetTemplateSelection())
        overrideConfigRepository.saveCustomRoutingContent(generatedYaml)
        return generatedYaml
    }
}
