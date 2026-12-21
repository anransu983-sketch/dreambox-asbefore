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

package com.suanran.dreambox.core.model

enum class AccessControlMode {
    ALLOW_ALL,
    ALLOW_SPECIFIC,
    DENY_SPECIFIC,

    /**
     * D-27：拒绝全部（只有隔离绑定应用进 TUN）。旧版以 RejectAll 存
     * 在 MMKV 里，core 此前无此枚举，UI 读回时回退 ALLOW_ALL 假回显；
     * 运行时 ServiceStore 已认 "REJECT_ALL" 并映射其 RejectAll。
     */
    REJECT_ALL,
}
