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

package com.suanran.dreambox.runtime.service.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 取消 scope 并在当前线程阻塞等待其协程收尾，上限 [timeoutMs]。
 *
 * D-14：此前名为 Blocking 实为起守护线程异步 join 1.5s 后放弃，服务
 * scope 内协程（通知/隔离下发等）会在服务销毁后继续跑并与新实例竞写。
 * 现在真正阻塞等待；超时仍未收尾（多为 NonCancellable 段或等主线程的
 * 子协程）则记录日志后放行，避免 onDestroy 无限阻塞主线程触发 ANR。
 * 调用方须知：最坏阻塞 [timeoutMs]，不得在时延敏感路径调用。
 */
fun CoroutineScope.cancelAndJoinBlocking(timeoutMs: Long = CANCEL_JOIN_TIMEOUT_MS) {
    val job = coroutineContext.job
    job.cancel()
    val joined = runBlocking {
        withTimeoutOrNull(timeoutMs) { job.join() }
    }
    if (joined == null && !job.isCompleted) {
        Log.w(
            "cancelAndJoinBlocking: scope did not finish within ${timeoutMs}ms; " +
                "remaining coroutines continue in background",
        )
    }
}

private const val CANCEL_JOIN_TIMEOUT_MS = 1_500L
