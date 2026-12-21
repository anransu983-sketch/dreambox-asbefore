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

package com.suanran.dreambox.runtime.service.profile

import android.content.Context
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.model.profile.Imported
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.runtime.api.remote.IFetchObserver
import com.suanran.dreambox.runtime.api.remote.IProfileManager
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.profile.ProfileProcessor
import com.suanran.dreambox.runtime.service.records.ImportedDao
import com.suanran.dreambox.runtime.service.records.ProfileStore
import com.suanran.dreambox.runtime.service.util.generateProfileUUID
import com.suanran.dreambox.runtime.service.util.sendProfileChanged
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProfileManager(private val context: Context) :
    IProfileManager, CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.IO) {
    private val store = ServiceStore()

    init {
        launch { context.importedDir.mkdirs() }
    }

    override suspend fun create(
        type: Profile.Type,
        name: String, source: String,
        ageSecretKey: String,
        interval: Long,
    ): UUID =
        ProfileProcessor.withProfileLock {
            val uuid = generateProfileUUID()
            val normalizedName = name.trim().ifBlank { "New Profile" }
            val now = System.currentTimeMillis()
            val imported =
                Imported(
                    uuid = uuid,
                    name = normalizedName,
                    type = type,
                    source = source,
                    interval = ProfileProcessor.AutoUpdate.clampInterval(interval),
                    upload = 0,
                    total = 0,
                    download = 0,
                    expire = 0,
                    createdAt = now,
                    ageSecretKey = normalizeAgeSecretKey(ageSecretKey).orEmpty(),
                )
            check(ImportedDao.insert(imported) == 1L) { "profile $uuid already exists" }
            // An interval typed at creation is a user choice: the first
            // fetch's profile-update-interval header must not overwrite it
            // (audit 04 A-01). Zero means "not set", header may fill it in.
            if (imported.interval > 0) {
                ProfileStore.setIntervalUserSet(uuid, true)
            }
            ProfileProcessor.AutoUpdate.reschedule(context)
            uuid
        }

    override suspend fun clone(uuid: UUID): UUID =
        // Under the profile lock so a concurrent update swap cannot leave us
        // copying the .bak or a half-moved directory.
        ProfileProcessor.withProfileLock {
            val newUUID = generateProfileUUID()
            val imported = ImportedDao.queryByUUID(uuid) ?: throw FileNotFoundException("profile $uuid not found")
            val now = System.currentTimeMillis()
            // A clone is a local File snapshot: it must not keep the source
            // subscription's URL (a later update would silently re-fetch
            // instead of validating the local copy, audit 04 A-07) nor its
            // subscription info, which would keep showing the original
            // subscription's usage/expiry forever (audit 04 A-16).
            val newImported =
                Imported(
                    uuid = newUUID,
                    name = imported.name,
                    type = Profile.Type.File,
                    source = "",
                    interval = 0,
                    upload = 0,
                    total = 0,
                    download = 0,
                    expire = 0,
                    createdAt = now,
                    ageSecretKey = imported.ageSecretKey,
                    updatedAt = imported.updatedAt,
                )
            val sourceDir = context.importedDir.resolve(uuid.toString())
            val targetDir = context.importedDir.resolve(newUUID.toString())
            if (!sourceDir.exists()) throw FileNotFoundException("profile $uuid not found")
            targetDir.deleteRecursively()
            try {
                if (!sourceDir.copyRecursively(targetDir)) {
                    throw java.io.IOException("failed to clone profile $uuid")
                }
                check(ImportedDao.insert(newImported) == 1L) {
                    "profile $newUUID already exists"
                }
            } catch (error: Exception) {
                // Never leave a half-copied clone directory behind.
                targetDir.deleteRecursively()
                throw error
            }
            newUUID
        }

    override suspend fun patch(
        uuid: UUID,
        name: String,
        source: String,
        interval: Long,
        ageSecretKey: String?,
    ) {
        // Read-modify-write under the profile lock: an update committing at
        // the same moment merges against this edit instead of overwriting it.
        ProfileProcessor.withProfileLock {
            val imported = ImportedDao.queryByUUID(uuid) ?: throw FileNotFoundException("profile $uuid not found")
            val newSource = source.trim()
            val sourceChanged = newSource != imported.source
            val newInterval = ProfileProcessor.AutoUpdate.clampInterval(interval)
            val updated =
                imported.copy(
                    name = name.trim().ifBlank { imported.name },
                    source = newSource,
                    interval = newInterval,
                    // Pointing the profile at a different subscription must
                    // not keep showing the old one's usage/expiry (audit 04
                    // A-16). Clearing updatedAt also makes the new source
                    // due for auto-update instead of waiting out the old
                    // anchor; the next successful update repopulates both.
                    upload = if (sourceChanged) 0 else imported.upload,
                    download = if (sourceChanged) 0 else imported.download,
                    total = if (sourceChanged) 0 else imported.total,
                    expire = if (sourceChanged) 0 else imported.expire,
                    updatedAt = if (sourceChanged) 0 else imported.updatedAt,
                    ageSecretKey =
                        if (ageSecretKey != null) {
                            normalizeAgeSecretKey(ageSecretKey).orEmpty()
                        } else {
                            imported.ageSecretKey
                        },
                )
            ImportedDao.update(updated)
            // Only an actual interval change marks it user-set (audit 04
            // A-01): patch always carries the current value, so marking on
            // every save would freeze header-driven intervals after any
            // rename. Changing it (including to 0 = disable) records the
            // marker so later headers cannot overwrite/re-enable it.
            if (newInterval != imported.interval) {
                ProfileStore.setIntervalUserSet(uuid, true)
            }
            ProfileProcessor.AutoUpdate.reschedule(context)
            context.sendProfileChanged(uuid)
        }
    }

    override suspend fun update(uuid: UUID, callback: IFetchObserver?) {
        ProfileProcessor.update(context, uuid, callback)
    }

    override suspend fun delete(uuid: UUID) {
        ProfileProcessor.delete(context, uuid)
        ProfileProcessor.AutoUpdate.reschedule(context)
    }

    override suspend fun queryByUUID(uuid: UUID): Profile? = resolveProfile(uuid)

    override suspend fun queryAll(): List<Profile> {
        val uuids = withContext(Dispatchers.IO) { ImportedDao.queryAllUUIDs() }
        val orderIndex = ProfileStore.loadProfileOrder().withIndex().associate { it.value to it.index }
        return uuids
            .mapNotNull { resolveProfile(it) }
            .sortedBy { orderIndex[it.uuid] ?: Int.MAX_VALUE }
    }

    override suspend fun queryActive(): Profile? {
        val active = store.activeProfile ?: return null
        return if (ImportedDao.exists(active)) {
            resolveProfile(active)
        } else {
            store.activeProfile = null
            StatusProvider.currentProfile = null
            null
        }
    }

    override suspend fun setActive(profile: Profile) {
        ProfileProcessor.withProfileLock {
            val imported =
                ImportedDao.queryByUUID(profile.uuid)
                    ?: throw FileNotFoundException("profile ${profile.uuid} not found")
            store.activeProfile = profile.uuid
            // StatusProvider exposes this as the profile *name*; storing the
            // whole Profile.toString() leaked the source/age fields' shape
            // (redacted, but still not a name) to status consumers.
            StatusProvider.currentProfile =
                ProfileNameUtils.resolveDisplayName(imported.name, imported.source)
            context.sendProfileChanged(profile.uuid)
        }
    }

    override suspend fun clearActive(profile: Profile) {
        ProfileProcessor.withProfileLock {
            // Only clear when this profile is actually the active one, so a
            // stale clear cannot deactivate a different profile.
            if (store.activeProfile == profile.uuid) {
                store.activeProfile = null
                StatusProvider.currentProfile = null
            }
            context.sendProfileChanged(profile.uuid)
        }
    }

    override suspend fun reorder(uuids: List<UUID>) {
        ProfileProcessor.withProfileLock {
            val existing = ImportedDao.queryAllUUIDs()
            val existingSet = existing.toSet()
            val normalized = buildList {
                uuids.forEach { uuid -> if (uuid in existingSet && uuid !in this) add(uuid) }
                existing.forEach { uuid -> if (uuid !in this) add(uuid) }
            }
            ProfileStore.saveProfileOrder(normalized)
        }
    }

    private suspend fun resolveProfile(uuid: UUID): Profile? {
        val imported = ImportedDao.queryByUUID(uuid) ?: return null
        val active = store.activeProfile
        val name = ProfileNameUtils.resolveDisplayName(imported.name, imported.source)
        return Profile(
            uuid,
            name,
            imported.type,
            imported.source,
            active != null && imported.uuid == active,
            imported.interval,
            imported.upload,
            imported.download,
            imported.total,
            imported.expire,
            imported.updatedAt,
            imported.ageSecretKey,
        )
    }

    private fun normalizeAgeSecretKey(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }

    fun close() {
        cancel()
    }
}
