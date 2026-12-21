package com.suanran.dreambox.runtime.client

import android.content.Context
import android.net.Uri
import android.os.IInterface
import com.suanran.dreambox.runtime.api.contract.LocalRuntimePhase
import com.suanran.dreambox.runtime.api.contract.LocalRuntimeServiceContract
import com.suanran.dreambox.runtime.api.contract.LocalRuntimeStatusContract
import com.suanran.dreambox.runtime.api.contract.ProxyServiceContracts
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.RuntimeServiceContractRegistry
import com.suanran.dreambox.runtime.api.contract.RuntimeTargetMode
import com.suanran.dreambox.runtime.api.root.RootAccessStatus
import com.suanran.dreambox.runtime.api.root.RootAccessSupportContract
import com.suanran.dreambox.runtime.api.root.RootPackageQueryContract
import com.suanran.dreambox.runtime.api.root.RootTunForegroundServiceContract
import com.suanran.dreambox.runtime.api.root.RootTunRuntimeRecoveryContract
import com.suanran.dreambox.runtime.api.root.RootTunStateStoreContract
import com.suanran.dreambox.runtime.api.root.RootTunStateStoreFactoryContract
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.client.remote.ServiceClient
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal object RuntimeContractResolver {
    // B-33: reflection fallback must use fully-qualified names; bare names always
    // throw ClassNotFoundException. Verified against runtime/service sources:
    // - RuntimeServiceLauncher: object in ...runtime.service.session
    // - StatusProvider: ContentProvider class in ...runtime.service whose
    //   companion object implements LocalRuntimeStatusContract
    // - RootTunService: class in ...runtime.service.android whose companion
    //   object implements RootTunForegroundServiceContract
    // - RootTunRuntimeRecovery / RootTunStateStoreFactory: objects in
    //   ...runtime.service.root
    private object ReflectionClassNames {
        const val RUNTIME_SERVICE_LAUNCHER =
            "com.suanran.dreambox.runtime.service.session.RuntimeServiceLauncher"
        const val STATUS_PROVIDER =
            "com.suanran.dreambox.runtime.service.StatusProvider"
        const val ROOT_TUN_SERVICE =
            "com.suanran.dreambox.runtime.service.android.RootTunService"
        const val ROOT_TUN_RUNTIME_RECOVERY =
            "com.suanran.dreambox.runtime.service.root.RootTunRuntimeRecovery"
        const val ROOT_TUN_STATE_STORE_FACTORY =
            "com.suanran.dreambox.runtime.service.root.RootTunStateStoreFactory"
    }

    private val warmUpDone = AtomicBoolean(false)
    private val reflectionFallbackAttempts = ConcurrentHashMap<String, AtomicInteger>()
    private val reflectionFallbackFailures = ConcurrentHashMap<String, AtomicInteger>()
    private val reflectionFallbackWarned = ConcurrentHashMap.newKeySet<String>()
    private val reflectionFailureWarned = ConcurrentHashMap.newKeySet<String>()

    private object UnavailableLocalRuntimeService : LocalRuntimeServiceContract {
        override fun start(
            context: Context,
            mode: RuntimeTargetMode,
            source: String,
        ) {
            // B-33: fail explicitly instead of silently no-oping, so the caller
            // surfaces an error instead of leaving the UI stuck in Starting.
            Timber.e(
                "Local runtime launcher unavailable: cannot start runtime " +
                    "(mode=$mode, source=$source)"
            )
            throw IllegalStateException(
                "Local runtime launcher unavailable (mode=$mode, source=$source)"
            )
        }
        override fun stop(context: Context, clashRequestStopAction: String) {
            context.sendBroadcast(
                ProxyServiceContracts.intentSelf(
                    action = clashRequestStopAction,
                    packageName = context.packageName,
                ),
            )
        }
    }

    private object UnavailableRootAccessSupport : RootAccessSupportContract {
        override fun evaluate(context: Context): RootAccessStatus {
            return RootAccessStatus(
                rootAccessGranted = false,
                blockedMessage = "Root access support unavailable",
            )
        }
        override suspend fun evaluateAsync(context: Context): RootAccessStatus {
            return evaluate(context)
        }
        override suspend fun requireRootTunAccess(context: Context): RootAccessStatus {
            return evaluate(context).also { status ->
                check(status.canStartRootTun) { status.rootTunBlockedMessage() }
            }
        }
    }

    private object UnavailableLocalRuntimeStatus : LocalRuntimeStatusContract {
        override val serviceRunning: Boolean
            get() = false
        override fun reconcilePersistedRuntimeState() = Unit
        override fun clearLegacyStateFiles() = Unit
        override fun isRuntimeActive(mode: RuntimeTargetMode): Boolean = false
        override fun queryRuntimePhase(mode: RuntimeTargetMode): LocalRuntimePhase {
            return LocalRuntimePhase.Idle
        }
        override fun queryRuntimeStartedAt(mode: RuntimeTargetMode): Long? = null
        override fun isLocalRuntimeServiceAlive(mode: RuntimeTargetMode): Boolean = false
        override fun markRuntimeIdle(mode: RuntimeTargetMode) = Unit
    }

    private object NoOpRootTunForegroundService : RootTunForegroundServiceContract {
        // B-33/B-40: starting the foreground service is load-bearing for a
        // RootTun session; fail explicitly so the caller can roll back
        // instead of running without a foreground service.
        override fun start(context: Context) {
            throw IllegalStateException("RootTun foreground service unavailable")
        }
        override fun stop(context: Context) = Unit
    }

    private object NoOpRootTunRuntimeRecovery : RootTunRuntimeRecoveryContract {
        override fun isBinderAlive(service: IInterface?): Boolean = false
        override fun isBinderConnectionFailure(error: Throwable): Boolean = false
        override fun binderFailureReason(error: Throwable): String {
            return error.message ?: "RootTun IPC disconnected"
        }
        override fun handleBinderGone(context: Context, reason: String?) = Unit
    }

    private object NoOpRootTunStateStore : RootTunStateStoreContract {
        override fun snapshot(): RootTunStatus = RootTunStatus()
        override fun isRunning(): Boolean = false
        override fun updateStatus(status: RootTunStatus) = Unit
        override fun markIdle(error: String?) = Unit
        override fun clear() = Unit
    }

    private object NoOpRootTunStateStoreFactory : RootTunStateStoreFactoryContract {
        override fun create(context: Context): RootTunStateStoreContract = NoOpRootTunStateStore
    }

    private object NoOpRootPackageQuery : RootPackageQueryContract {
        override fun hasRootAccess(): Boolean = false
        override fun queryInstalledPackageNames(): Set<String>? = null
    }

    // B-34: warm-up is only done once all three core contracts are registered;
    // a partial registration must not latch warmUpDone, and a failed call must
    // leave warmUp retryable on the next invocation.
    private fun coreContractsReady(): Boolean =
        RuntimeServiceContractRegistry.localRuntimeStatus != null &&
            RuntimeServiceContractRegistry.localRuntimeService != null &&
            RuntimeServiceContractRegistry.rootTunForegroundService != null

    fun warmUp(context: Context) {
        if (warmUpDone.get()) return
        if (coreContractsReady()) {
            warmUpDone.set(true)
            return
        }
        runCatching {
            val uri = Uri.parse("content://${context.packageName}.status")
            context.contentResolver.call(uri, "currentProfile", null, null)
        }.onFailure {
            Timber.d(it, "RuntimeContractResolver warm-up via StatusProvider skipped")
        }
        if (coreContractsReady()) {
            warmUpDone.set(true)
        } else {
            Timber.w(
                "RuntimeContractResolver warm-up incomplete: " +
                    "localRuntimeStatus=${RuntimeServiceContractRegistry.localRuntimeStatus != null}, " +
                    "localRuntimeService=${RuntimeServiceContractRegistry.localRuntimeService != null}, " +
                    "rootTunForegroundService=${RuntimeServiceContractRegistry.rootTunForegroundService != null}; " +
                    "will retry on next warmUp"
            )
        }
    }

    /**
     * B-33: a contract slot never permanently caches the unavailable sentinel.
     * Every access first consults the registry (so a late registration is
     * picked up immediately), then a successfully reflected real instance
     * (cached), and only then falls back to the unavailable implementation for
     * this single access. Reflection failures back off briefly so hot polling
     * paths do not spin on Class.forName while registration is pending.
     */
    private class ContractSlot<T>(
        private val fromRegistry: () -> T?,
        private val reflectionClassName: String?,
        private val loadReflected: (String) -> T?,
        private val unavailable: T,
    ) {
        @Volatile private var reflected: T? = null
        @Volatile private var lastReflectionFailureAtMs: Long = 0L

        fun get(): T {
            fromRegistry()?.let { return it }
            reflected?.let { return it }
            val className = reflectionClassName ?: return unavailable
            val now = System.currentTimeMillis()
            if (now - lastReflectionFailureAtMs < REFLECTION_RETRY_BACKOFF_MS) {
                return unavailable
            }
            val loaded = loadReflected(className)
            if (loaded != null) {
                reflected = loaded
                return loaded
            }
            lastReflectionFailureAtMs = now
            return unavailable
        }

        private companion object {
            const val REFLECTION_RETRY_BACKOFF_MS = 1_000L
        }
    }

    private val localRuntimeServiceSlot = ContractSlot(
        fromRegistry = { RuntimeServiceContractRegistry.localRuntimeService },
        reflectionClassName = ReflectionClassNames.RUNTIME_SERVICE_LAUNCHER,
        loadReflected = { loadObject<LocalRuntimeServiceContract>(it) },
        unavailable = UnavailableLocalRuntimeService,
    )
    private val rootAccessSupportSlot = ContractSlot(
        fromRegistry = { RuntimeServiceContractRegistry.rootAccessSupport },
        reflectionClassName = null,
        loadReflected = { null },
        unavailable = UnavailableRootAccessSupport,
    )
    private val localRuntimeStatusSlot = ContractSlot(
        fromRegistry = { RuntimeServiceContractRegistry.localRuntimeStatus },
        reflectionClassName = ReflectionClassNames.STATUS_PROVIDER,
        loadReflected = { loadObject<LocalRuntimeStatusContract>(it) },
        unavailable = UnavailableLocalRuntimeStatus,
    )
    private val rootTunForegroundServiceSlot = ContractSlot(
        fromRegistry = { RuntimeServiceContractRegistry.rootTunForegroundService },
        reflectionClassName = ReflectionClassNames.ROOT_TUN_SERVICE,
        loadReflected = { loadObject<RootTunForegroundServiceContract>(it) },
        unavailable = NoOpRootTunForegroundService,
    )
    private val rootTunRuntimeRecoverySlot = ContractSlot(
        fromRegistry = { RuntimeServiceContractRegistry.rootTunRuntimeRecovery },
        reflectionClassName = ReflectionClassNames.ROOT_TUN_RUNTIME_RECOVERY,
        loadReflected = { loadObject<RootTunRuntimeRecoveryContract>(it) },
        unavailable = NoOpRootTunRuntimeRecovery,
    )
    private val rootTunStateStoreFactorySlot = ContractSlot(
        fromRegistry = { RuntimeServiceContractRegistry.rootTunStateStoreFactory },
        reflectionClassName = ReflectionClassNames.ROOT_TUN_STATE_STORE_FACTORY,
        loadReflected = { loadObject<RootTunStateStoreFactoryContract>(it) },
        unavailable = NoOpRootTunStateStoreFactory,
    )
    private val rootPackageQuerySlot = ContractSlot(
        fromRegistry = { RuntimeServiceContractRegistry.rootPackageQuery },
        reflectionClassName = null,
        loadReflected = { null },
        unavailable = NoOpRootPackageQuery,
    )

    val localRuntimeService: LocalRuntimeServiceContract get() = localRuntimeServiceSlot.get()
    val rootAccessSupport: RootAccessSupportContract get() = rootAccessSupportSlot.get()
    val localRuntimeStatus: LocalRuntimeStatusContract get() = localRuntimeStatusSlot.get()
    val rootTunForegroundService: RootTunForegroundServiceContract
        get() = rootTunForegroundServiceSlot.get()
    val rootTunRuntimeRecovery: RootTunRuntimeRecoveryContract
        get() = rootTunRuntimeRecoverySlot.get()
    val rootTunStateStoreFactory: RootTunStateStoreFactoryContract
        get() = rootTunStateStoreFactorySlot.get()
    val rootPackageQuery: RootPackageQueryContract get() = rootPackageQuerySlot.get()

    fun rootTunStateStore(context: Context): RootTunStateStoreContract {
        return rootTunStateStoreFactory.create(context)
    }

    private inline fun <reified T> loadObject(className: String): T? {
        val attempt = reflectionFallbackAttempts
            .computeIfAbsent(className) { AtomicInteger(0) }
            .incrementAndGet()
        if (reflectionFallbackWarned.add(className)) {
            Timber.w("RuntimeContractResolver using reflection fallback for %s (attempt=%d)", className, attempt)
        }
        return runCatching {
            val clazz = Class.forName(className)
            val instance = runCatching { clazz.getField("INSTANCE").get(null) }
                .getOrElse { clazz.getField("Companion").get(null) }
            instance as? T
        }.onFailure {
            val failures = reflectionFallbackFailures
                .computeIfAbsent(className) { AtomicInteger(0) }
                .incrementAndGet()
            if (reflectionFailureWarned.add(className)) {
                Timber.w(
                    it,
                    "RuntimeContractResolver reflection fallback failed for %s (attempt=%d, failures=%d)",
                    className,
                    attempt,
                    failures,
                )
            }
        }.getOrNull()
    }
}

internal class RuntimeBackendRouter(
    private val appContext: Context,
    private val ownerProvider: () -> RuntimeOwner,
    private val runningProvider: () -> Boolean,
) {
    val owner: RuntimeOwner get() = ownerProvider()
    val running: Boolean get() = runningProvider()
    val isRootTun: Boolean get() = ownerProvider() == RuntimeOwner.RootTun
    suspend fun <T> dispatch(
        requireRunning: Boolean = false,
        defaultIfNotRunning: () -> T = { error("Runtime is not running") },
        onRoot: suspend (Context) -> T,
        onRemote: (suspend () -> T)? = null,
        onLocal: suspend () -> T,
    ): T {
        if (requireRunning && !runningProvider()) return defaultIfNotRunning()
        return when (ownerProvider()) {
            RuntimeOwner.RootTun -> onRoot(appContext)
            RuntimeOwner.RemoteController -> {
                ServiceClient.connect(appContext)
                (onRemote ?: onLocal)()
            }
            else -> {
                ServiceClient.connect(appContext)
                onLocal()
            }
        }
    }
    suspend fun ensureLocalConnected() {
        if (ownerProvider() != RuntimeOwner.RootTun) {
            ServiceClient.connect(appContext)
        }
    }
}
