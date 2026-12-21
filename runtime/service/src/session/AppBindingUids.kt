package com.suanran.dreambox.runtime.service.session

import android.content.Context
import android.os.Process
import com.suanran.dreambox.core.util.AppBinding
import java.util.concurrent.ConcurrentHashMap
import timber.log.Timber

/** 多用户 UID 解析：绑定按包名存，用户实例在 [AppBinding.userIds] 里，UID = userId*100000 + appId。 */
internal object AppBindingUids {

    // Largest userId whose UID computation cannot overflow Int (userId * 100000 + appId).
    private const val MAX_USER_ID = Int.MAX_VALUE / 100000 - 1

    // A-52: last successfully resolved appId per package. A transient PackageManager failure
    // (package mid-update/reinstall) must not read as "unbound": callers diff the resolved
    // set against resident UIDs and would tear down isolation firewall rules for the window.
    // Process-lifetime only; a cold process with an unresolvable package still returns empty
    // (and logs), which callers outside this file must not treat as an unbind.
    private val lastKnownAppIds = ConcurrentHashMap<String, Int>()
    private val warnedSharedUidPackages = ConcurrentHashMap.newKeySet<String>()

    fun currentUserId(): Int = Process.myUid() / 100000

    fun userIdsOf(binding: AppBinding): List<Int> {
        val valid = binding.userIds.filter { it in 0..MAX_USER_ID }.distinct().sorted()
        if (valid.size != binding.userIds.distinct().size) {
            Timber.w(
                "AppBindingUids: dropping invalid userIds %s for %s",
                binding.userIds,
                binding.packageName,
            )
        }
        return valid.ifEmpty { listOf(currentUserId()) }
    }

    fun resolveUids(context: Context, binding: AppBinding): List<Int> {
        val resolvedUid =
            runCatching { context.packageManager.getPackageUid(binding.packageName, 0) }
                .onFailure {
                    Timber.w(it, "AppBindingUids: getPackageUid failed for %s", binding.packageName)
                }
                .getOrNull()
        val appId =
            if (resolvedUid != null && resolvedUid >= 0) {
                val id = resolvedUid % 100000
                lastKnownAppIds[binding.packageName] = id
                warnIfSharedUid(context, binding.packageName, resolvedUid)
                id
            } else {
                lastKnownAppIds[binding.packageName]?.also {
                    Timber.w("AppBindingUids: using last known appId %d for %s", it, binding.packageName)
                } ?: return emptyList()
            }
        return userIdsOf(binding).map { userId -> userId * 100000 + appId }
    }

    /**
     * UID-level resident rules cannot distinguish sharedUserId apps: binding one also
     * captures its UID-mates. That is inherent to the mechanism (blocking the binding would
     * fail open instead), so surface it in the log once per package rather than silently.
     */
    private fun warnIfSharedUid(context: Context, packageName: String, uid: Int) {
        if (packageName in warnedSharedUidPackages) return
        val packages = runCatching { context.packageManager.getPackagesForUid(uid) }.getOrNull()
        if (packages != null && packages.size > 1) {
            warnedSharedUidPackages += packageName
            Timber.w(
                "AppBindingUids: %s shares uid %d with %s; resident rules apply to all of them",
                packageName,
                uid,
                packages.joinToString(),
            )
        }
    }

    fun resolveBoundUids(context: Context, bindings: List<AppBinding>): List<Int> =
        bindings.filter { it.enabled }.flatMap { resolveUids(context, it) }.distinct().sorted()
}
