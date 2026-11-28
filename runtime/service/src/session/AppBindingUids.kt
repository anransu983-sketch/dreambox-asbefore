package com.suanran.dreambox.runtime.service.session

import android.content.Context
import android.os.Process
import com.suanran.dreambox.core.util.AppBinding

/** 多用户 UID 解析：绑定按包名存，用户实例在 [AppBinding.userIds] 里，UID = userId*100000 + appId。 */
internal object AppBindingUids {

    fun currentUserId(): Int = Process.myUid() / 100000

    fun userIdsOf(binding: AppBinding): List<Int> =
        binding.userIds.ifEmpty { listOf(currentUserId()) }

    fun resolveUids(context: Context, binding: AppBinding): List<Int> {
        val appId =
            runCatching { context.packageManager.getPackageUid(binding.packageName, 0) % 100000 }
                .getOrNull()
                ?: return emptyList()
        return userIdsOf(binding).map { userId -> userId * 100000 + appId }
    }

    fun resolveBoundUids(context: Context, bindings: List<AppBinding>): List<Int> =
        bindings.filter { it.enabled }.flatMap { resolveUids(context, it) }.distinct().sorted()
}
