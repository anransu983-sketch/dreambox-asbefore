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

@file:UseSerializers(UUIDSerializer::class)

package com.suanran.dreambox.runtime.service.records

import com.suanran.dreambox.core.contract.ProfileStoreReader
import com.suanran.dreambox.core.model.profile.Imported
import com.suanran.dreambox.core.util.serialization.UUIDSerializer
import com.suanran.dreambox.runtime.service.records.Selection
import com.tencent.mmkv.MMKV
import java.util.UUID
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import timber.log.Timber

object ProfileStore : ProfileStoreReader {
    private const val IMPORTED_KEY = "imported"
    private const val SELECTIONS_KEY = "selections"
    private const val PROFILE_ORDER_KEY = "profile_order"
    private const val SELECTION_SCOPE_KEY_PREFIX = "selection_scope_key:"
    private const val SELECTION_MEMORY_MIGRATION_VERSION_KEY = "selection_memory_migration_version"
    private const val SELECTION_MEMORY_MIGRATION_VERSION = 1
    private const val CORRUPT_BACKUP_SUFFIX = "_corrupt_backup"
    private const val INTERVAL_SECONDS_MIGRATION_VERSION_KEY = "interval_seconds_migration_version"
    private const val INTERVAL_SECONDS_MIGRATION_VERSION = 1
    private const val INTERVAL_USER_SET_KEY = "interval_user_set_uuids"
    private const val EXPIRY_PUSH_KEY = "expiry_push_records"

    /**
     * Legacy `profile-update-interval` values were stored in milliseconds
     * while every consumer reads [Imported.interval] as seconds. The header
     * is whole hours, so an inflated value is always an exact multiple of
     * 3_600_000 (1h in ms) and at least that large. A hand-typed seconds
     * value only matches that signature at 3_600_000s (~41.7 days) and its
     * multiples, far outside normal manual settings (30min..30days), so the
     * signature plus the one-shot version marker below cannot misfire on a
     * normal user value and can never run twice.
     */
    private const val LEGACY_INTERVAL_MS_PER_HOUR = 3_600_000L

    @Volatile
    private var intervalMigrationChecked = false

    private val mmkv by lazy { MMKV.mmkvWithID("profiles", MMKV.MULTI_PROCESS_MODE) }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * A payload that no longer decodes must never be silently treated as
     * "empty": the next save would then persist that empty list over every
     * stored profile/selection. Preserve the raw string under a backup key
     * (kept across later saves, so the data stays recoverable) and log loudly
     * before the caller falls back to an empty list.
     */
    private fun backupCorruptPayload(key: String, raw: String, error: Throwable) {
        Timber.e(
            error,
            "ProfileStore: corrupt payload for key=%s (%d chars), backing up raw value",
            key,
            raw.length,
        )
        runCatching {
            val backupKey = key + CORRUPT_BACKUP_SUFFIX
            if (mmkv.decodeString(backupKey) != raw) {
                mmkv.encode(backupKey, raw)
            }
        }.onFailure { Timber.e(it, "ProfileStore: failed to back up corrupt payload key=%s", key) }
    }

    override fun saveImported(list: List<Imported>) {
        val jsonString = json.encodeToString(ListSerializer(Imported.serializer()), list)
        if (!mmkv.encode(IMPORTED_KEY, jsonString)) {
            Timber.e("ProfileStore: failed to persist imported profiles")
        }
    }

    override fun loadImported(): List<Imported> {
        val jsonString = mmkv.decodeString(IMPORTED_KEY) ?: return emptyList()
        val decoded = try {
            json.decodeFromString(ListSerializer(Imported.serializer()), jsonString)
        } catch (error: Exception) {
            // Corrupt payload: back the raw string up (a later save must not
            // silently zero every profile) and do NOT stamp the migration
            // marker, so a later readable payload still migrates.
            backupCorruptPayload(IMPORTED_KEY, jsonString, error)
            return emptyList()
        }
        return migrateLegacyIntervalMillis(decoded)
    }

    /**
     * One-shot repair of millisecond-inflated intervals (see
     * [LEGACY_INTERVAL_MS_PER_HOUR]). Runs on first load after upgrade —
     * which happens before auto-update scheduling reads intervals
     * (App -> AutoUpdate.scheduleAll -> ImportedDao.queryAll -> here) — then
     * stamps [INTERVAL_SECONDS_MIGRATION_VERSION_KEY] so it never re-runs,
     * including on values the user sets by hand afterwards.
     *
     * The marker is only stamped when an imported payload actually exists:
     * a fresh install that later restores a pre-fix backup (which writes the
     * payload through [saveImported]) still gets migrated on next load.
     * Restoring a pre-fix backup over an already-migrated install is not
     * re-migrated; those intervals self-heal on the next successful manual
     * update, when the header value is stored in seconds.
     */
    private fun migrateLegacyIntervalMillis(list: List<Imported>): List<Imported> {
        if (intervalMigrationChecked) return list
        synchronized(this) {
            if (intervalMigrationChecked) return list
            if (mmkv.decodeInt(INTERVAL_SECONDS_MIGRATION_VERSION_KEY, 0) >=
                INTERVAL_SECONDS_MIGRATION_VERSION
            ) {
                intervalMigrationChecked = true
                return list
            }
            // Re-read inside the lock: another process may have migrated (and
            // stamped the marker) or written newer data since our decode.
            val fresh = mmkv.decodeString(IMPORTED_KEY)?.let { raw ->
                runCatching {
                    json.decodeFromString(ListSerializer(Imported.serializer()), raw)
                }.getOrNull()
            } ?: list
            val migrated = fresh.map { imported ->
                val interval = imported.interval
                if (interval >= LEGACY_INTERVAL_MS_PER_HOUR &&
                    interval % LEGACY_INTERVAL_MS_PER_HOUR == 0L
                ) {
                    imported.copy(interval = interval / 1000L)
                } else {
                    imported
                }
            }
            if (migrated != fresh) {
                saveImported(migrated)
            }
            mmkv.encode(INTERVAL_SECONDS_MIGRATION_VERSION_KEY, INTERVAL_SECONDS_MIGRATION_VERSION)
            intervalMigrationChecked = true
            return migrated
        }
    }

    /**
     * Whether the user explicitly set this profile's auto-update interval
     * (audit 04 A-01): a `profile-update-interval` header must not overwrite
     * a hand-set value on every subscription update. The marker lives
     * outside [Imported] so no schema/backup format change is needed.
     *
     * Stock compatibility: profiles created before the marker existed have
     * no entry. Header values are always whole hours (>= 3600s), so a
     * stored positive interval that is not a whole number of hours can only
     * have come from the user and is treated as user-set. A whole-hour or
     * zero stock value is ambiguous and stays header-driven (the previous
     * behavior) until the user next changes the interval in settings,
     * which records the marker. Setting the interval to 0 (disable) via
     * patch also records the marker, so the header cannot re-enable it.
     */
    fun isIntervalUserSet(uuid: UUID, intervalSeconds: Long): Boolean {
        if (intervalSeconds > 0 && intervalSeconds % 3600L != 0L) return true
        return loadIntervalUserSet().contains(uuid)
    }

    fun setIntervalUserSet(uuid: UUID, userSet: Boolean) {
        val current = loadIntervalUserSet()
        val updated = if (userSet) current + uuid else current - uuid
        if (updated == current) return
        runCatching {
            mmkv.encode(
                INTERVAL_USER_SET_KEY,
                json.encodeToString(
                    ListSerializer(UUIDSerializer()),
                    updated.toList(),
                ),
            )
        }.onFailure {
            Timber.e(it, "ProfileStore: failed to persist interval user-set marker")
        }
    }

    private fun loadIntervalUserSet(): Set<UUID> {
        val raw = mmkv.decodeString(INTERVAL_USER_SET_KEY) ?: return emptySet()
        return runCatching {
            json.decodeFromString(ListSerializer(UUIDSerializer()), raw).toSet()
        }.getOrElse { error ->
            backupCorruptPayload(INTERVAL_USER_SET_KEY, raw, error)
            emptySet()
        }
    }

    /**
     * Expiry-push dedupe (audit 04 A-17): records the last pushed
     * "expire:daysLeft" signature per profile so the auto-update worker
     * does not push the same warning on every run. Returns true when this
     * signature was already pushed within [windowMs].
     */
    fun wasExpiryPushed(uuid: UUID, signature: String, windowMs: Long): Boolean {
        val record = loadExpiryPushRecords()[uuid.toString()] ?: return false
        val parts = record.split("|")
        if (parts.size != 2 || parts[0] != signature) return false
        val pushedAt = parts[1].toLongOrNull() ?: return false
        return System.currentTimeMillis() - pushedAt in 0 until windowMs
    }

    fun recordExpiryPushed(uuid: UUID, signature: String) {
        val records = loadExpiryPushRecords().toMutableMap()
        records[uuid.toString()] = "$signature|${System.currentTimeMillis()}"
        runCatching {
            mmkv.encode(
                EXPIRY_PUSH_KEY,
                json.encodeToString(
                    kotlinx.serialization.builtins.MapSerializer(
                        String.serializer(),
                        String.serializer(),
                    ),
                    records,
                ),
            )
        }.onFailure {
            Timber.e(it, "ProfileStore: failed to persist expiry push record")
        }
    }

    private fun loadExpiryPushRecords(): Map<String, String> {
        val raw = mmkv.decodeString(EXPIRY_PUSH_KEY) ?: return emptyMap()
        return runCatching {
            json.decodeFromString(
                kotlinx.serialization.builtins.MapSerializer(
                    String.serializer(),
                    String.serializer(),
                ),
                raw,
            )
        }.getOrElse { error ->
            backupCorruptPayload(EXPIRY_PUSH_KEY, raw, error)
            emptyMap()
        }
    }

    fun saveSelections(list: List<Selection>) {
        val jsonString = json.encodeToString(ListSerializer(Selection.serializer()), list)
        if (!mmkv.encode(SELECTIONS_KEY, jsonString)) {
            Timber.e("ProfileStore: failed to persist selections")
        }
    }

    fun loadSelections(): List<Selection> {
        val jsonString = mmkv.decodeString(SELECTIONS_KEY) ?: return emptyList()
        return try {
            json.decodeFromString(ListSerializer(Selection.serializer()), jsonString)
        } catch (error: Exception) {
            backupCorruptPayload(SELECTIONS_KEY, jsonString, error)
            emptyList()
        }
    }

    /**
     * Removes only scope keys that are not in a current format. Current
     * pin (`pin_<uuid>_<group>`) and per-SIM (`sim_<subId>_<uuid>_<group>`)
     * memories must survive even if the migration version key is lost and
     * this migration re-runs; wiping them would silently drop every pinned
     * and per-SIM selection.
     */
    private fun removeLegacySelectionScopeKeys() {
        val legacyKeys =
            mmkv
                .allKeys()
                .orEmpty()
                .filter { it.startsWith(SELECTION_SCOPE_KEY_PREFIX) }
                .map { it.removePrefix(SELECTION_SCOPE_KEY_PREFIX) }
                .filterNot { scopedKey ->
                    scopedKey.startsWith("pin_") || scopedKey.startsWith("sim_")
                }
        if (legacyKeys.isNotEmpty()) {
            Timber.w(
                "ProfileStore: selection migration removing %d legacy scope keys",
                legacyKeys.size,
            )
            legacyKeys.forEach { removeSelectionScopeValue(it) }
        }
    }

    fun setSelectionScopeValue(scopeKey: String, value: String) {
        mmkv.encode(SELECTION_SCOPE_KEY_PREFIX + scopeKey, value)
    }

    fun getSelectionScopeValue(scopeKey: String): String? {
        return mmkv.decodeString(SELECTION_SCOPE_KEY_PREFIX + scopeKey)
    }

    fun removeSelectionScopeValue(scopeKey: String) {
        mmkv.removeValueForKey(SELECTION_SCOPE_KEY_PREFIX + scopeKey)
    }

    fun querySelectionScopeValues(scopeKeyPrefix: String): Map<String, String> {
        val prefix = SELECTION_SCOPE_KEY_PREFIX + scopeKeyPrefix
        val keys = mmkv.allKeys().orEmpty().filter { it.startsWith(prefix) }
        if (keys.isEmpty()) return emptyMap()
        return buildMap(keys.size) {
            keys.forEach { key ->
                val value = mmkv.decodeString(key) ?: return@forEach
                put(key.removePrefix(SELECTION_SCOPE_KEY_PREFIX), value)
            }
        }
    }

    fun migrateLegacySelectionMemoryIfNeeded() {
        val currentVersion = mmkv.decodeInt(SELECTION_MEMORY_MIGRATION_VERSION_KEY, 0)
        if (currentVersion >= SELECTION_MEMORY_MIGRATION_VERSION) {
            return
        }

        // Keep group/node names byte-exact: a real node name may carry
        // leading/trailing spaces, and trimming here would make the stored
        // memory unpatchable. Only blank records are dropped; duplicates
        // (including legacy trimmed copies of the same group) collapse to
        // the most recently updated entry.
        val migratedSelections =
            loadSelections()
                .asSequence()
                .filter { it.proxy.isNotBlank() && it.selected.isNotBlank() }
                .groupBy { it.uuid to it.proxy.trim() }
                .values
                .mapNotNull { items ->
                    items.maxByOrNull(Selection::updatedAt) ?: items.lastOrNull()
                }

        saveSelections(migratedSelections)
        removeLegacySelectionScopeKeys()
        mmkv.encode(SELECTION_MEMORY_MIGRATION_VERSION_KEY, SELECTION_MEMORY_MIGRATION_VERSION)
    }

    override fun saveProfileOrder(order: List<UUID>) {
        val jsonString = json.encodeToString(ListSerializer(UUIDSerializer()), order)
        mmkv.encode("profile_order", jsonString)
    }

    override fun loadProfileOrder(): List<UUID> {
        val jsonString = mmkv.decodeString(PROFILE_ORDER_KEY) ?: return emptyList()
        return try {
            json.decodeFromString(ListSerializer(UUIDSerializer()), jsonString)
        } catch (error: Exception) {
            backupCorruptPayload(PROFILE_ORDER_KEY, jsonString, error)
            emptyList()
        }
    }

    fun countStoredKeys(): Int {
        var count = 0
        if (mmkv.decodeString(IMPORTED_KEY) != null) count++
        if (mmkv.decodeString(SELECTIONS_KEY) != null) count++
        if (mmkv.decodeString(PROFILE_ORDER_KEY) != null) count++
        return count
    }

    fun clear() {
        mmkv.clearAll()
    }
}
