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
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import java.io.File
import java.io.RandomAccessFile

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
 *
 * The binder is pushed to the app process through [RootTunBinderProvider] (uid 0 bypasses
 * the provider's exported=false gate) and also registered with ServiceManager as a
 * fallback lookup path.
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
            if (!acquireSingleInstanceLock(context)) {
                log.append("ROOT_TUN root-main: another instance holds the lock, exiting")
                return
            }
            log.append("ROOT_TUN root-main: context ok uid=$uid pid=${Process.myPid()}")
            File(context.filesDir, "root_tun.pid").writeText(Process.myPid().toString())
            RootTunRootService.expectedClientUid = uid
            preloadNativeLibraries(context, log)
            val service = RootTunRootService()
            attachBaseContext(service, context)
            log.append("ROOT_TUN root-main: attached")
            service.onCreate()
            log.append("ROOT_TUN root-main: onCreate done")
            val binder = service.onBind(Intent())
            runCatching { addService(serviceName(uid), binder) }
                .onFailure { log.append("ROOT_TUN root-main: addService failed ${it.message}") }
            pushBinderToApp(uid, binder, log)
            log.append("ROOT_TUN root-main: binder published")
        } catch (error: Throwable) {
            runCatching { error.printStackTrace() }
            runCatching {
                val context = createPackageContext(uid)
                RuntimeStartupLogStore(context, RuntimeStartupLogStore.Scope.ROOT_TUN)
                    .append("ROOT_TUN root-main: fatal ${error.javaClass.name}: ${error.message}")
            }
            Process.killProcess(Process.myPid())
            return
        }
        Looper.loop()
    }

    @Volatile private var lockChannel: java.nio.channels.FileChannel? = null

    @Volatile private var instanceLock: java.nio.channels.FileLock? = null

    private fun acquireSingleInstanceLock(context: Context): Boolean {
        val lockFile = File(context.filesDir, "root_tun.lock")
        val channel = RandomAccessFile(lockFile, "rw").channel
        val lock = runCatching { channel.tryLock() }.getOrNull() ?: return false
        // Retain channel and lock for the process lifetime; an unreferenced channel
        // can be GC-closed, which would silently release the lock.
        lockChannel = channel
        instanceLock = lock
        return true
    }

    private fun preloadNativeLibraries(context: Context, log: RuntimeStartupLogStore) {
        val candidates =
            listOfNotNull(
                context.applicationInfo.nativeLibraryDir?.let { File(it, "libmmkv.so") },
            )
        for (candidate in candidates) {
            if (candidate.isFile) {
                runCatching { System.load(candidate.absolutePath) }
                    .onFailure { log.append("ROOT_TUN root-main: mmkv preload failed ${it.message}") }
            }
        }
    }

    private fun pushBinderToApp(uid: Int, binder: IBinder, log: RuntimeStartupLogStore) {
        runCatching {
            val activityManagerClass = Class.forName("android.app.IActivityManager")
            val activityManager =
                Class.forName("android.app.ActivityManager")
                    .getMethod("getService")
                    .invoke(null)
            val holder =
                activityManagerClass
                    .getMethod(
                        "getContentProviderExternal",
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        IBinder::class.java,
                        String::class.java,
                    )
                    .invoke(activityManager, RootTunBinderProvider.AUTHORITY, uid / 100000, Binder(), "roottun")
            val provider =
                holder.javaClass.getField("provider").get(holder)
                    ?: error("provider holder empty")
            val extras = Bundle()
            extras.putBinder(RootTunBinderProvider.KEY_BINDER, binder)
            val attributionSourceClass = Class.forName("android.content.AttributionSource")
            val attributionSource =
                runCatching {
                    val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                    val builder =
                        builderClass
                            .getConstructor(Int::class.javaPrimitiveType)
                            .newInstance(Process.myUid())
                    builderClass
                        .getMethod("setPackageName", String::class.java)
                        .invoke(builder, "com.suanran.dreambox2")
                    builderClass.getMethod("build").invoke(builder)
                }.getOrNull()
            // Resolve call() through the public IContentProvider interface: the runtime
            // object is the package-private ContentProviderProxy, and reflective access
            // is checked against the method's declaring class.
            val providerInterface = Class.forName("android.content.IContentProvider")
            fun lookupCall(vararg types: Class<*>): java.lang.reflect.Method? =
                runCatching {
                    providerInterface.getMethod("call", *types).apply { isAccessible = true }
                }.getOrNull()
                    ?: runCatching {
                        provider.javaClass.getMethod("call", *types).apply { isAccessible = true }
                    }.getOrNull()
            var lastError: Throwable? = null
            var delivered = false
            if (attributionSource != null) {
                val modernCall =
                    lookupCall(
                        attributionSourceClass,
                        String::class.java,
                        String::class.java,
                        String::class.java,
                        Bundle::class.java,
                    )
                if (modernCall != null) {
                    runCatching {
                        modernCall.invoke(
                            provider,
                            attributionSource,
                            RootTunBinderProvider.AUTHORITY,
                            RootTunBinderProvider.METHOD_DELIVER,
                            serviceName(uid),
                            extras,
                        )
                    }.onSuccess { delivered = true }.onFailure { lastError = it }
                }
            }
            if (!delivered) {
                val legacyCall =
                    lookupCall(
                        String::class.java,
                        String::class.java,
                        String::class.java,
                        String::class.java,
                        String::class.java,
                        Bundle::class.java,
                    )
                if (legacyCall != null) {
                    runCatching {
                        legacyCall.invoke(
                            provider,
                            "com.suanran.dreambox2",
                            null,
                            RootTunBinderProvider.AUTHORITY,
                            RootTunBinderProvider.METHOD_DELIVER,
                            serviceName(uid),
                            extras,
                        )
                    }.onSuccess { delivered = true }.onFailure { lastError = it }
                }
            }
            if (!delivered) {
                val oldCall =
                    lookupCall(
                        String::class.java,
                        String::class.java,
                        String::class.java,
                        String::class.java,
                        Bundle::class.java,
                    )
                if (oldCall != null) {
                    runCatching {
                        oldCall.invoke(
                            provider,
                            "com.suanran.dreambox2",
                            null,
                            RootTunBinderProvider.METHOD_DELIVER,
                            serviceName(uid),
                            extras,
                        )
                    }.onSuccess { delivered = true }.onFailure { lastError = it }
                }
            }
            if (!delivered) {
                throw lastError ?: NoSuchMethodException("IContentProvider.call")
            }
            log.append("ROOT_TUN root-main: binder pushed via provider")
        }.onFailure {
            log.append("ROOT_TUN root-main: provider push failed ${it.javaClass.simpleName}: ${it.message}")
        }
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
