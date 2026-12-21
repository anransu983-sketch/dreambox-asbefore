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

package com.suanran.dreambox.runtime.service.session.transport

import com.suanran.dreambox.runtime.api.session.RuntimeSpec

/**
 * Contract (SessionRuntime relies on all of it):
 * - [stop] is idempotent and unconditional: it may be called repeatedly, after a failed or
 *   partial [start], and without any prior [start]. Implementations must not assume start
 *   succeeded, and each sub-listener/device cleanup must be attempted independently — one
 *   failing cleanup must never skip the rest.
 * - [start] failure must leave the transport stoppable: any listener/fd acquired before the
 *   failure is either released by start itself or by a subsequent [stop].
 * - Calls are serialized by the session lock, but [stop] may run on a different thread than
 *   [start]; implementations must not rely on thread identity.
 */
interface RuntimeTransport {
    fun prepare(spec: RuntimeSpec) {}

    fun start(spec: RuntimeSpec)

    fun stop()

    fun onNetworkChanged() {}
}
