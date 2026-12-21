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

package com.suanran.dreambox.core.model.proxy

import android.os.Parcel
import android.os.Parcelable
import com.suanran.dreambox.core.util.serialization.SliceListResult
import com.suanran.dreambox.core.util.serialization.createListFromParcelSliceWithStatus
import com.suanran.dreambox.core.util.serialization.writeToParcelSlice
import kotlinx.serialization.Serializable
import timber.log.Timber

@Serializable
data class ProxyGroup(
    val name: String = "",
    val type: String,
    val proxies: List<Proxy>,
    val now: String,
    val icon: String? = null,
    val hidden: Boolean = false,
    val fixed: String = "",
) : Parcelable {
    /**
     * Member list transferred in Binder slices. When the peer dies mid-transfer
     * the list is a prefix of the real members: [isTruncated] (and a log line)
     * makes that observable instead of silently presenting a partial group;
     * [expectedCount] is how many members the peer originally announced.
     */
    class SliceProxyList private constructor(
        proxies: List<Proxy>,
        val expectedCount: Int,
        val isTruncated: Boolean,
    ) : List<Proxy> by proxies, Parcelable {
        constructor(proxies: List<Proxy>) : this(proxies, proxies.size, false)

        private constructor(result: SliceListResult<Proxy>) :
            this(result.items, result.expectedCount, result.isTruncated)

        constructor(parcel: Parcel) :
            this(Proxy.createListFromParcelSliceWithStatus(parcel, 0, 50))

        override fun describeContents(): Int = 0

        override fun writeToParcel(dest: Parcel, flags: Int) {
            if (isTruncated) {
                Timber.tag("ProxyGroup").w(
                    "Re-parcelling truncated member list: %d/%d members",
                    size,
                    expectedCount,
                )
            }
            writeToParcelSlice(dest, flags)
        }

        companion object CREATOR : Parcelable.Creator<SliceProxyList> {
            override fun createFromParcel(parcel: Parcel): SliceProxyList = SliceProxyList(parcel)

            override fun newArray(size: Int): Array<SliceProxyList?> = arrayOfNulls(size)
        }
    }

    constructor(
        parcel: Parcel
    ) : this(
        type = parcel.readString().orEmpty(),
        proxies = SliceProxyList(parcel),
        now = parcel.readString().orEmpty(),
        icon = parcel.readString(),
        name = if (parcel.dataAvail() > 0) parcel.readString().orEmpty() else "",
        hidden = if (parcel.dataAvail() > 0) parcel.readByte().toInt() != 0 else false,
        fixed = if (parcel.dataAvail() > 0) parcel.readString().orEmpty() else "",
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(type)
        SliceProxyList(proxies).writeToParcel(parcel, 0)
        parcel.writeString(now)
        parcel.writeString(icon)
        parcel.writeString(name)
        parcel.writeByte(if (hidden) 1.toByte() else 0.toByte())
        parcel.writeString(fixed)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<ProxyGroup> {
        override fun createFromParcel(parcel: Parcel): ProxyGroup = ProxyGroup(parcel)

        override fun newArray(size: Int): Array<ProxyGroup?> = arrayOfNulls(size)
    }
}

val ProxyGroup.isSelectable: Boolean
    get() = type.isManuallySelectable

val ProxyGroup.isProxyGroup: Boolean
    get() = Proxy.Type.isGroupType(type) || now.isNotBlank() || proxies.isNotEmpty()

/** True when [ProxyGroup.proxies] arrived truncated (peer died mid-transfer). */
val ProxyGroup.isMemberListTruncated: Boolean
    get() = (proxies as? ProxyGroup.SliceProxyList)?.isTruncated == true
