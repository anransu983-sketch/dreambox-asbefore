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

package com.suanran.dreambox.runtime.service.session.spec

import java.util.Collections

/**
 * Service-process holder for the compiled config's `tun.include-package` / `tun.exclude-package`
 * lists.
 *
 * Single writer: [CompiledConfigPipeline] publishes via [update] after a successful native
 * compile-and-load whose generation is still the desired one, and [SessionRuntime] clears via
 * [clear] on core teardown so a stale profile's lists never leak into the next session.
 *
 * Reader contract (audit A-31): the intended reader is VpnTunTransport at
 * `VpnService.Builder.establish()` time. Readers MUST take one [snapshot] and use its two lists
 * together; reading [includePackages] and [excludePackages] separately can pair lists from two
 * different compiles. [Snapshot.generation] increases on every publish/clear, so a reader can
 * detect that the lists changed while it was establishing. A running VPN session is not
 * re-established on reload, so lists published mid-session only take effect at the next TUN
 * establish. If both lists are non-empty the reader must pick one side (Android's Builder does
 * not allow mixing allowed/disallowed applications); include taking precedence and logging the
 * conflict is the recommended resolution.
 *
 * This state is deliberately kept in-process (service process only) and NOT in the multi-process
 * ServiceStore MMKV: the compiled config is loaded and consumed in the same process, and the lists
 * must always mirror the currently loaded config, not a persisted snapshot.
 */
object CompiledTunPackages {
    /** Immutable, internally consistent pair of package lists from a single compile. */
    data class Snapshot(
        val includePackages: List<String>,
        val excludePackages: List<String>,
        val generation: Long,
    )

    private val emptySnapshot = Snapshot(emptyList(), emptyList(), generation = 0L)

    @Volatile
    private var current: Snapshot = emptySnapshot

    /** The current pair, read atomically. Lists are unmodifiable defensive copies. */
    fun snapshot(): Snapshot = current

    /** Convenience view of [snapshot]; do not pair with a separate [excludePackages] read. */
    val includePackages: List<String>
        get() = current.includePackages

    /** Convenience view of [snapshot]; do not pair with a separate [includePackages] read. */
    val excludePackages: List<String>
        get() = current.excludePackages

    /** Publishes the compiled lists as one snapshot; returns true when either list changed. */
    @Synchronized
    fun update(include: List<String>, exclude: List<String>): Boolean {
        val nextInclude = Collections.unmodifiableList(ArrayList(include))
        val nextExclude = Collections.unmodifiableList(ArrayList(exclude))
        val changed =
            nextInclude != current.includePackages || nextExclude != current.excludePackages
        current =
            Snapshot(
                includePackages = nextInclude,
                excludePackages = nextExclude,
                generation = current.generation + 1,
            )
        return changed
    }

    @Synchronized
    fun clear() {
        current =
            Snapshot(
                includePackages = emptyList(),
                excludePackages = emptyList(),
                generation = current.generation + 1,
            )
    }
}
