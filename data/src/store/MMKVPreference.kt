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

package com.suanran.dreambox.data.store

import com.suanran.dreambox.core.contract.Preference
import com.suanran.dreambox.core.util.KeyVaultStore
import com.suanran.dreambox.core.util.enumByNameOrNull
import com.tencent.mmkv.MMKV
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import timber.log.Timber
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

/**
 * Base class for MMKV-based preference storage with process-local reactive StateFlow support.
 *
 * This class provides a type-safe property delegation pattern for storing and observing preferences
 * using MMKV (a fast key-value storage library).
 *
 * ## Features
 * - **Type-safe delegates**: `boolFlow`, `strFlow`, `intFlow`, `longFlow`, `floatFlow`, `enumFlow`,
 *   etc.
 * - **Reactive updates**: All `*Flow` delegates expose [Preference] with [StateFlow] for in-process
 *   observation
 * - **Multi-process storage compatibility**: Uses `MMKV.MULTI_PROCESS_MODE` so app and service can
 *   safely read/write the same store
 * - **JSON serialization**: Support for complex types via `jsonListFlow`
 *
 * ## Usage Example
 *
 * ### 1. Define Storage Class
 *
 * ```kotlin
 * class AppSettingsStore(mmkv: MMKV) : MMKVPreference(externalMmkv = mmkv) {
 *     // Boolean preference with default false
 *     val darkModeEnabled by boolFlow(false)
 *
 *     // String preference
 *     val userName by strFlow("")
 *
 *     // Enum preference
 *     val theme by enumFlow(ThemeMode.Auto)
 *
 *     // Integer preference
 *     val notificationCount by intFlow(0)
 *
 *     // Complex type (JSON serialization)
 *     val recentSearches by stringListFlow(emptyList())
 * }
 * ```
 *
 * ### 2. Expose from Store
 *
 * ```kotlin
 * class AppSettingsStore(private val storage: AppSettingsStore) {
 *     val darkModeEnabled: Preference<Boolean> = storage.darkModeEnabled
 *     val userName: Preference<String> = storage.userName
 * }
 * ```
 *
 * ### 3. Use in ViewModel
 *
 * ```kotlin
 * class SettingsViewModel(private val store: AppSettingsStore) : ViewModel() {
 *     // Collect as StateFlow
 *     val darkModeState: StateFlow<Boolean> = store.darkModeEnabled.state
 *
 *     fun toggleDarkMode() {
 *         // Update value
 *         store.darkModeEnabled.set(!store.darkModeEnabled.value)
 *     }
 * }
 * ```
 *
 * ### 4. Use in Composable
 *
 * ```kotlin
 * @Composable
 * fun SettingsScreen(viewModel: SettingsViewModel) {
 *     val darkMode by viewModel.darkModeState.collectAsState()
 *
 *     Switch(
 *         checked = darkMode,
 *         onCheckedChange = { viewModel.toggleDarkMode() }
 *     )
 * }
 * ```
 *
 * ## Property Delegates Available
 *
 * ### Simple (non-reactive):
 * - `bool(default)` → Boolean
 * - `str(default)` → String
 * - `int(default)` → Int
 * - `long(default)` → Long
 * - `float(default)` → Float
 * - `double(default)` → Double
 * - `enum<T>(default)` → T (where T : Enum<T>)
 * - `byteArray(default)` → ByteArray
 * - `stringSet(default)` → Set<String>
 *
 * ### Reactive (StateFlow):
 * - `boolFlow(default)` → Preference<Boolean>
 * - `strFlow(default)` → Preference<String>
 * - `intFlow(default)` → Preference<Int>
 * - `longFlow(default)` → Preference<Long>
 * - `floatFlow(default)` → Preference<Float>
 * - `doubleFlow(default)` → Preference<Double>
 * - `enumFlow<T>(default)` → Preference<T>
 * - `stringSetFlow(default)` → Preference<Set<String>>
 * - `stringListFlow(default)` → Preference<List<String>>
 * - `intListFlow(default)` → Preference<List<Int>>
 * - `jsonListFlow<T>(...)` → Preference<List<T>>
 *
 * ## Performance Notes
 * - MMKV is extremely fast (mmap-based, zero-copy)
 * - `MULTI_PROCESS_MODE` required for IPC between app and VPN service process
 * - StateFlow updates are efficient (only notifies on value change)
 * - JSON serialization has overhead but acceptable for small lists
 *
 * ## Cross-Process Behavior
 * `MULTI_PROCESS_MODE` keeps storage access compatible across processes. MMKV has no change
 * listener, so [Preference.state] re-reads the persisted value whenever `state.value` is accessed
 * and polls while it is being collected; [Preference.refresh] forces an immediate re-read.
 * Storage keys default to the property name for compatibility with existing installs; pass an
 * explicit `key` to new delegates so future property renames do not orphan stored values.
 *
 * The storage mode ensures safe access when:
 * - Main app UI reads/writes preferences
 * - Background VPN service reads/writes preferences
 * - Both processes access same MMKV storage simultaneously
 *
 * @param mmkvID Optional MMKV instance ID (null = default)
 * @param externalMmkv Optional external MMKV instance (overrides mmkvID)
 */
abstract class MMKVPreference(
    mmkvID: String? = null,
    externalMmkv: MMKV? = null,
) {
    @PublishedApi
    internal val mmkv: MMKV =
        externalMmkv
            ?: mmkvID?.let { MMKV.mmkvWithID(it, MMKV.MULTI_PROCESS_MODE) }
            ?: MMKV.defaultMMKV()

    protected fun bool(default: Boolean = false) =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeBool(key, def) },
            setter = { key, value -> mmkv.encode(key, value) },
        )

    protected fun str(default: String = "") =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeString(key) ?: def },
            setter = { key, value -> mmkv.encode(key, value) },
        )

    protected fun int(default: Int = 0) =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeInt(key, def) },
            setter = { key, value -> mmkv.encode(key, value) },
        )

    protected fun long(default: Long = 0L) =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeLong(key, def) },
            setter = { key, value -> mmkv.encode(key, value) },
        )

    protected fun float(default: Float = 0f) =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeFloat(key, def) },
            setter = { key, value -> mmkv.encode(key, value) },
        )

    protected fun double(default: Double = 0.0) =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeDouble(key, def) },
            setter = { key, value -> mmkv.encode(key, value) },
        )

    protected inline fun <reified T : Enum<T>> enum(default: T) =
        MMKVProperty(
            default = default,
            getter = { key, def -> enumByNameOrNull<T>(mmkv.decodeString(key)) ?: def },
            setter = { key, value -> mmkv.encode(key, value.name) },
        )

    protected fun byteArray(default: ByteArray = ByteArray(0)) =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeBytes(key) ?: def },
            setter = { key, value -> mmkv.encode(key, value) },
        )

    protected fun stringSet(default: Set<String> = emptySet()) =
        MMKVProperty(
            default = default,
            getter = { key, def -> mmkv.decodeStringSet(key) ?: def },
            setter = { key, value -> mmkv.encode(key, value) },
            skipEqualityCheck = true,
        )

    protected fun stringList(default: List<String> = emptyList()) =
        jsonList(
            default = default,
            decode = { str -> decodeFromString<List<String>>(str) },
            encode = { value -> encodeToString(value) },
        )

    protected fun intList(default: List<Int> = emptyList()) =
        jsonList(
            default = default,
            decode = { str -> decodeFromString<List<Int>>(str) },
            encode = { value -> encodeToString(value) },
        )

    private val json = Json { ignoreUnknownKeys = true }

    protected fun <T> jsonList(
        default: List<T> = emptyList(),
        decode: Json.(String) -> List<T>,
        encode: Json.(List<T>) -> String,
    ) =
        MMKVProperty(
            default = default,
            getter = { key, def ->
                runCatching { mmkv.decodeString(key)?.let { json.decode(it) } ?: def }
                    .getOrDefault(def)
            },
            setter = { key, value -> mmkv.encode(key, json.encode(value)) },
        )

    protected fun boolFlow(default: Boolean = false, key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> mmkv.decodeBool(k, def) },
            setter = { k, value -> mmkv.encode(k, value) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected fun strFlow(default: String = "", key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> mmkv.decodeString(k) ?: def },
            setter = { k, value -> mmkv.encode(k, value) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    /**
     * C-03: string preference encrypted at rest with the AndroidKeyStore AES-GCM key behind
     * [KeyVaultStore]. Stored as `enc:v1:<base64>` under the same key as before, so existing
     * plaintext values are read transparently and migrated to ciphertext on first read.
     * If encryption is unavailable the value is kept (plaintext fallback, logged without the
     * value) rather than lost, and migration is retried on the next read. If decryption fails
     * (key lost) the default is returned and the ciphertext is left untouched.
     */
    protected fun encryptedStrFlow(default: String = "", key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> readSecret(k) ?: def },
            setter = { k, value -> writeSecret(k, value) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    /** C-03: [jsonListFlow] variant whose whole JSON payload is encrypted at rest. */
    protected fun <T> encryptedJsonListFlow(
        default: List<T> = emptyList(),
        decode: Json.(String) -> List<T>,
        encode: Json.(List<T>) -> String,
        key: String? = null,
    ) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def ->
                runCatching { readSecret(k)?.takeIf { it.isNotEmpty() }?.let { json.decode(it) } ?: def }
                    .getOrDefault(def)
            },
            setter = { k, value -> writeSecret(k, json.encode(value)) },
            skipEqualityCheck = true,
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    private fun readSecret(key: String): String? {
        val raw = mmkv.decodeString(key) ?: return null
        if (raw.isEmpty()) return ""
        if (raw.startsWith(SECRET_PREFIX)) {
            val plain = KeyVaultStore.decrypt(raw.removePrefix(SECRET_PREFIX))
            if (plain == null) {
                Timber.w("MMKVPreference: cannot decrypt secret for key=%s; keeping ciphertext", key)
            }
            return plain
        }
        // Legacy plaintext: migrate in place; on any failure keep and return the plaintext.
        runCatching { mmkv.encode(key, SECRET_PREFIX + KeyVaultStore.encrypt(raw)) }
            .onFailure { Timber.w(it, "MMKVPreference: secret migration deferred for key=%s", key) }
        return raw
    }

    private fun writeSecret(key: String, plain: String): Boolean {
        if (plain.isEmpty()) return mmkv.encode(key, "")
        val encoded =
            runCatching { SECRET_PREFIX + KeyVaultStore.encrypt(plain) }
                .getOrElse { error ->
                    Timber.w(error, "MMKVPreference: encryption unavailable for key=%s; storing plaintext fallback", key)
                    plain
                }
        return mmkv.encode(key, encoded)
    }

    /**
     * C-21: boolean that reads as false once its last `set(true)` is older than [ttlMs].
     * For session/attachment flags that must not survive process death as a stale `true`;
     * callers that stay attached re-assert `set(true)` periodically (watchdog) to refresh it.
     * Legacy plain-boolean values have no timestamp and are treated as already expired.
     */
    protected fun expiringBoolFlow(ttlMs: Long, key: String? = null) =
        MMKVFlowProperty(
            default = false,
            getter = { k, _ ->
                val raw = mmkv.decodeString(k)
                val assertedAt = raw?.substringAfter('@', "")?.toLongOrNull()
                raw != null && raw.startsWith("true@") && assertedAt != null &&
                    kotlin.math.abs(System.currentTimeMillis() - assertedAt) <= ttlMs
            },
            setter = { k, value ->
                mmkv.encode(k, if (value) "true@${System.currentTimeMillis()}" else "false@0")
            },
            skipEqualityCheck = true,
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    /** Escape hatch for preferences backed by a custom encoding of a single MMKV key. */
    protected fun <T> customFlow(
        default: T,
        getter: (key: String, default: T) -> T,
        setter: (key: String, value: T) -> Boolean,
        key: String? = null,
    ) =
        MMKVFlowProperty(
            default = default,
            getter = getter,
            setter = setter,
            skipEqualityCheck = true,
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected fun intFlow(default: Int = 0, key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> mmkv.decodeInt(k, def) },
            setter = { k, value -> mmkv.encode(k, value) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected fun longFlow(default: Long = 0L, key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> mmkv.decodeLong(k, def) },
            setter = { k, value -> mmkv.encode(k, value) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected fun floatFlow(default: Float = 0f, key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> mmkv.decodeFloat(k, def) },
            setter = { k, value -> mmkv.encode(k, value) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected fun doubleFlow(default: Double = 0.0, key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> mmkv.decodeDouble(k, def) },
            setter = { k, value -> mmkv.encode(k, value) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected inline fun <reified T : Enum<T>> enumFlow(default: T, key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> enumByNameOrNull<T>(mmkv.decodeString(k)) ?: def },
            setter = { k, value -> mmkv.encode(k, value.name) },
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected fun stringSetFlow(default: Set<String> = emptySet(), key: String? = null) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def -> mmkv.decodeStringSet(k) ?: def },
            setter = { k, value -> mmkv.encode(k, value) },
            skipEqualityCheck = true,
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected fun stringListFlow(default: List<String> = emptyList(), key: String? = null) =
        jsonListFlow(
            default = default,
            decode = { str -> decodeFromString<List<String>>(str) },
            encode = { value -> encodeToString(value) },
            key = key,
        )

    protected fun intListFlow(default: List<Int> = emptyList(), key: String? = null) =
        jsonListFlow(
            default = default,
            decode = { str -> decodeFromString<List<Int>>(str) },
            encode = { value -> encodeToString(value) },
            key = key,
        )

    protected fun <T> jsonListFlow(
        default: List<T> = emptyList(),
        decode: Json.(String) -> List<T>,
        encode: Json.(List<T>) -> String,
        key: String? = null,
    ) =
        MMKVFlowProperty(
            default = default,
            getter = { k, def ->
                runCatching { mmkv.decodeString(k)?.let { json.decode(it) } ?: def }
                    .getOrDefault(def)
            },
            setter = { k, value -> mmkv.encode(k, json.encode(value)) },
            skipEqualityCheck = true,
            explicitKey = key,
            ownerMmkv = mmkv,
        )

    protected class MMKVProperty<T>(
        private val default: T,
        private val getter: (key: String, default: T) -> T,
        private val setter: (key: String, value: T) -> Boolean,
        private val skipEqualityCheck: Boolean = false,
    ) : ReadOnlyProperty<Any?, T> {
        override fun getValue(thisRef: Any?, property: KProperty<*>): T =
            getter(property.name, default)

        operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            if (!skipEqualityCheck && value == getter(property.name, default)) return
            if (!setter(property.name, value)) {
                Timber.w("MMKVPreference: encode failed for key=%s", property.name)
            }
        }
    }

    protected class MMKVFlowProperty<T>(
        private val default: T,
        private val getter: (key: String, default: T) -> T,
        private val setter: (key: String, value: T) -> Boolean,
        private val skipEqualityCheck: Boolean = false,
        private val explicitKey: String? = null,
        private val ownerMmkv: MMKV? = null,
    ) : ReadOnlyProperty<Any?, Preference<T>> {
        @Volatile
        private var cached: Preference<T>? = null
        private val lock = Any()

        override fun getValue(thisRef: Any?, property: KProperty<*>): Preference<T> {
            cached?.let { return it }
            return synchronized(lock) {
                cached?.let { return@synchronized it }
                val key = explicitKey ?: property.name
                val flow = MutableStateFlow(getter(key, default))
                val refreshState: () -> Unit = {
                    synchronized(lock) {
                        val latest = getter(key, default)
                        if (skipEqualityCheck || latest != flow.value) {
                            flow.value = latest
                        }
                    }
                }
                Preference(
                        state = RefreshingStateFlow(flow, refreshState),
                        update = { value ->
                            // Serialized read-compare-write so concurrent in-process writers
                            // cannot interleave; a failed encode must not publish a value
                            // that was never persisted (C-12).
                            synchronized(lock) {
                                val current = getter(key, default)
                                if (skipEqualityCheck || value != current) {
                                    if (setter(key, value)) {
                                        flow.value = value
                                    } else {
                                        Timber.w(
                                            "MMKVPreference: encode failed for key=%s; keeping persisted value",
                                            key,
                                        )
                                        flow.value = current
                                    }
                                } else {
                                    flow.value = value
                                }
                            }
                        },
                        get = { getter(key, default) },
                        refreshState = refreshState,
                    )
                    .also { created ->
                        cached = created
                        ownerMmkv?.let { MMKVPreferenceRegistry.register(it, created) }
                    }
            }
        }
    }

    private companion object {
        const val SECRET_PREFIX = "enc:v1:"
    }
}

/**
 * C-12: MMKV offers no cross-process change callback, so this StateFlow re-reads the persisted
 * value on `value` access and polls at a low rate only while collected. That keeps UI state
 * converging with writes made by the service process without a permanent background thread.
 */
private class RefreshingStateFlow<T>(
    private val inner: MutableStateFlow<T>,
    private val refresh: () -> Unit,
) : StateFlow<T> {
    override val value: T
        get() {
            runCatching { refresh() }
            return inner.value
        }

    override val replayCache: List<T>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing =
        coroutineScope {
            launch {
                while (isActive) {
                    delay(REFRESH_INTERVAL_MS)
                    runCatching { refresh() }
                }
            }
            inner.collect(collector)
        }

    private companion object {
        const val REFRESH_INTERVAL_MS = 1_500L
    }
}

/**
 * C-26: registry of live [Preference]s per MMKV instance so bulk clears can refresh their
 * StateFlow caches instead of leaving stale values on screen. Weak references only; entries
 * die with their owning store.
 */
internal object MMKVPreferenceRegistry {
    private val byStore =
        Collections.synchronizedMap(WeakHashMap<MMKV, MutableSet<WeakReference<Preference<*>>>>())

    fun register(mmkv: MMKV, preference: Preference<*>) {
        synchronized(byStore) {
            byStore.getOrPut(mmkv) { mutableSetOf() }.add(WeakReference(preference))
        }
    }

    fun refreshStore(mmkv: MMKV) {
        val refs = synchronized(byStore) {
            val set = byStore[mmkv] ?: return
            set.removeAll { it.get() == null }
            set.toList()
        }
        refs.forEach { it.get()?.refresh() }
    }
}

typealias Preference<T> = com.suanran.dreambox.core.contract.Preference<T>
