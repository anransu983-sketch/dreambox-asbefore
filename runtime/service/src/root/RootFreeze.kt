package com.suanran.dreambox.runtime.service.root

import com.suanran.dreambox.core.util.AppBindingStore
import com.topjohnwu.superuser.Shell
import timber.log.Timber

/**
 * 墓碑式冻结（root）：给绑定应用的进程发 SIGSTOP 冻结、SIGCONT 解冻。
 * 进程留在内存里停住，不再跑网络与后台任务；没有 root 时返回 false，调用方回落待机压制。
 */
internal object RootFreeze {

    fun setFrozen(packageName: String, frozen: Boolean): Boolean {
        if (!AppBindingStore.isValidPackageName(packageName)) return false
        return runCatching {
                val pids = findPids(packageName)
                if (pids.isEmpty()) return@runCatching false
                val signal = if (frozen) "STOP" else "CONT"
                // D-04：shell 超时按失败处理，不无限阻塞调用方。
                val result =
                    RootPrivilegedActions.execShellWithTimeout("freeze-kill") {
                        Shell.cmd("kill -$signal ${pids.joinToString(" ")}").exec()
                    } ?: return@runCatching false
                Timber.i(
                    "RootFreeze $packageName ${if (frozen) "frozen" else "thawed"} pids=$pids ok=${result.isSuccess}",
                )
                result.isSuccess
            }
            .onFailure { error -> Timber.w(error, "RootFreeze failed for $packageName") }
            .getOrDefault(false)
    }

    private fun findPids(packageName: String): List<Int> {
        val stdout = mutableListOf<String>()
        val result =
            RootPrivilegedActions.execShellWithTimeout("freeze-ps") {
                Shell.cmd("ps -A -o PID,NAME").to(stdout).exec()
            } ?: return emptyList()
        if (!result.isSuccess) return emptyList()
        return stdout.mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size < 2) return@mapNotNull null
            val pid = parts[0].toIntOrNull() ?: return@mapNotNull null
            val name = parts[1].trim()
            if (name == packageName || name.startsWith("$packageName:")) pid else null
        }
    }
}
