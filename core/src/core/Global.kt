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

package com.suanran.dreambox.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import java.io.File
import kotlin.coroutines.CoroutineContext

/**
 * Global application-level [CoroutineScope].
 *
 * Uses [Dispatchers.Main.immediate] so that coroutines launched here execute on the main thread without an extra dispatch when already on the main thread. This is intentional for UI-related initialization work (e.g. applying user settings, starting update checks).
 *
 * **Do not** launch long-running or blocking I/O operations on this scope — use [Dispatchers.IO] or [Dispatchers.Default] explicitly for those workloads.
 */
object Global : CoroutineScope {
    private val jobLock = Any()

    @Volatile
    private var job = SupervisorJob()

    /**
     * Recreated after [destroy]: a cancelled [SupervisorJob] can never be
     * reused, so resolving the context per access (instead of capturing one
     * job forever) keeps `Global.launch {}` working after a destroy/init
     * cycle instead of silently cancelling every coroutine.
     */
    override val coroutineContext: CoroutineContext
        get() = Dispatchers.Main.immediate + currentJob()

    private fun currentJob(): Job {
        val current = job
        if (current.isActive) return current
        return synchronized(jobLock) {
            if (job.isActive) job else SupervisorJob().also { job = it }
        }
    }

    val application: Context
        get() = _application ?: throw IllegalStateException("Global.init() must be called before accessing application context")

    @Volatile
    private var _application: Context? = null

    fun init(application: Context) {
        // Ensure a live job even when the context was already set (e.g.
        // destroy() ran between two init() calls).
        currentJob()
        if (_application != null) return
        _application = application.applicationContext ?: application
    }

    fun destroy() {
        synchronized(jobLock) {
            job.cancel()
        }
    }
}

interface FirstRunInitializer { fun initialize() }

val Context.appContextOrSelf: Context
    get() = applicationContext ?: this

val Context.importedDir: File
    get() = filesDir.resolve("imported")
