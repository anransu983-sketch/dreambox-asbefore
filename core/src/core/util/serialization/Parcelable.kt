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

package com.suanran.dreambox.core.util.serialization

import android.os.Binder
import android.os.Parcel
import android.os.Parcelable
import timber.log.Timber

private class SliceParcelableListBpBinder(
    val items: List<Parcelable>,
    val flags: Int,
) : Binder() {
    override fun onTransact(
        code: Int,
        request: Parcel,
        reply: Parcel?,
        transactionFlags: Int,
    ): Boolean {
        when (code) {
            TRANSACTION_GET_ITEMS -> {
                reply ?: return false

                val offset = request.readInt()
                val chunk = request.readInt()
                if (offset < 0 || chunk <= 0) return false

                val start = offset.coerceAtMost(items.size)
                val end = (start + chunk.coerceAtMost(MAX_CHUNK)).coerceAtMost(items.size)

                reply.writeInt(end - start)

                for (i in start until end) {
                    items[i].writeToParcel(reply, flags)
                }

                return true
            }
        }

        return super.onTransact(code, request, reply, transactionFlags)
    }

    companion object {
        const val TRANSACTION_GET_ITEMS = 10
        const val MAX_CHUNK = 1000
    }
}

fun <T : Parcelable> List<T>.writeToParcelSlice(parcel: Parcel, flags: Int) {
    val bp = SliceParcelableListBpBinder(this, flags)

    parcel.writeInt(size)
    parcel.writeStrongBinder(bp)
}

/**
 * Result of a sliced list transfer. [isTruncated] is true when the peer died,
 * refused a transaction, or sent an inconsistent slice before all
 * [expectedCount] items arrived; [items] then holds only the prefix received.
 * Truncation is also logged — it must never pass silently as a complete list.
 */
class SliceListResult<T>(
    val items: List<T>,
    val expectedCount: Int,
    val isTruncated: Boolean,
)

private const val MAX_SLICE_ITEMS = 100_000

fun <T : Parcelable> Parcelable.Creator<T>.createListFromParcelSliceWithStatus(
    parcel: Parcel,
    flags: Int,
    chunk: Int,
): SliceListResult<T> {
    val total = parcel.readInt()
    val remote = parcel.readStrongBinder()
    if (total < 0 || total > MAX_SLICE_ITEMS) {
        Timber.tag("ParcelSlice").w("Invalid sliced list size %d, dropping list", total)
        return SliceListResult(emptyList(), total.coerceAtLeast(0), isTruncated = true)
    }
    if (total == 0) return SliceListResult(emptyList(), 0, isTruncated = false)
    if (remote == null) {
        Timber.tag("ParcelSlice").w("Sliced list binder missing, 0/%d items received", total)
        return SliceListResult(emptyList(), total, isTruncated = true)
    }
    val safeChunk = chunk.coerceIn(1, SliceParcelableListBpBinder.MAX_CHUNK)
    val result = ArrayList<T>(total)
    var truncated = false

    while (result.size < total) {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInt(result.size)
            request.writeInt(safeChunk)

            if (
                !remote.transact(
                    SliceParcelableListBpBinder.TRANSACTION_GET_ITEMS,
                    request,
                    reply,
                    flags,
                )
            ) {
                truncated = true
                break
            }

            val size = reply.readInt()
            if (size <= 0 || size > safeChunk || result.size + size > total) {
                truncated = true
                break
            }
            repeat(size) { result.add(createFromParcel(reply)) }
        } catch (error: Exception) {
            // DeadObjectException / RemoteException when the peer process dies
            // mid-transfer, or a corrupt slice: keep the prefix, but say so.
            Timber.tag("ParcelSlice").w(
                error,
                "Sliced list transfer failed at %d/%d items",
                result.size,
                total,
            )
            truncated = true
            break
        } finally {
            request.recycle()
            reply.recycle()
        }
    }

    if (truncated || result.size < total) {
        Timber.tag("ParcelSlice").w(
            "Sliced list truncated: %d/%d items received",
            result.size,
            total,
        )
        return SliceListResult(result, total, isTruncated = true)
    }
    return SliceListResult(result, total, isTruncated = false)
}

fun <T : Parcelable> Parcelable.Creator<T>.createListFromParcelSlice(
    parcel: Parcel,
    flags: Int,
    chunk: Int,
): List<T> = createListFromParcelSliceWithStatus(parcel, flags, chunk).items
