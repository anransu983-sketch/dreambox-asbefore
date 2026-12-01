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

package com.suanran.dreambox.runtime.service.root

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.IBinder
import android.os.Looper
import android.os.Process
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import java.io.File

/**
 * Root-process entry point launched directly via app_process with the payload dex on
 * CLASSPATH.
 *
 * libsu's RootServerMain cannot be used with the loader packaging: it loads the service
 * class through `createPackageContextAsUser().getClassLoader()`, which only contains
 * base.apk (the loader dex) in an app_process without a bound application, so the payload
 * service class is never found. Here the payload dex is on the system classpath, so this
 * class and [RootTunRootService] load directly; the package context only supplies
 * resources, files and native library locations.
 */
object RootTunMain {
    const val SERVICE_NAME_PREFIX = "dreambox-root-tun-"

    fun serviceName(uid: Int): String = SERVICE_NAME_PREFIX + uid

    @JvmStatic
    fun main(args: Array<String>) {
        val uid = args.firstOrNull()?.toIntOrNull() ?: Process.myUid()
        Looper.prepareMainLooper()
        try {
            val context = createPackageContext(uid)
            val log = RuntimeStartupLogStore(context, RuntimeStartupLogStore.Scope.ROOT_TUN)
            log.append("ROOT_TUN root-main: context ok uid=$uid pid=${Process.myPid()}")
            File(context.filesDir, "root_tun.pid").writeText(Process.myPid().toString())
            val service = RootTunRootService()
            attachBaseContext(service, context)
            service.onCreate()
            val binder = service.onBind(Intent())
            addService(serviceName(uid), binder)
            log.append("ROOT_TUN root-main: binder registered")
        } catch (error: Throwable) {
            runCatching {
                android.util.Log.e("IPC", "Error in RootTunMain", error)
            }
            Process.killProcess(Process.myPid())
            return
        }
        Looper.loop()
    }

    private fun createPackageContext(uid: Int): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread =
            activityThreadClass.getMethod("systemMain").invoke(null)
        val systemContext =
            activityThreadClass.getMethod("getSystemContext").invoke(thread) as Context
        val packageName = "com.suanran.dreambox2"
        val userHandleClass = Class.forName("android.os.UserHandle")
        val userHandle =
            userHandleClass
                .getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, uid / 100000)
        return runCatching {
            systemContext.javaClass
                .getMethod(
                    "createPackageContextAsUser",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    userHandleClass,
                )
                .invoke(systemContext, packageName, 0, userHandle) as Context
        }.getOrElse {
            systemContext.createPackageContext(packageName, 0)
        }
    }

    private fun attachBaseContext(service: RootTunRootService, context: Context) {
        val method =
            ContextWrapper::class.java.getDeclaredMethod(
                "attachBaseContext",
                Context::class.java,
            )
        method.isAccessible = true
        method.invoke(service, context)
    }

    private fun addService(name: String, binder: IBinder) {
        val serviceManager = Class.forName("android.os.ServiceManager")
        serviceManager
            .getMethod("addService", String::class.java, IBinder::class.java)
            .invoke(null, name, binder)
    }
}
