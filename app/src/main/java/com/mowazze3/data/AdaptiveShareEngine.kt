package com.mowazze3.data

import android.content.Context
import android.os.Build
import com.mowazze3.domain.EngineEvent
import com.mowazze3.domain.NetworkConfig
import com.mowazze3.domain.NetworkControl
import com.mowazze3.domain.PermissionLevel
import com.mowazze3.domain.SettingsStore
import com.mowazze3.domain.ShareEngine
import com.mowazze3.domain.StartResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Dynamically delegates to the appropriate engine for the saved [PermissionLevel]:
 * - [PermissionLevel.ROOT]: [RootShareEngine] using `su` native hotspot control & kernel stats.
 * - [PermissionLevel.SHIZUKU]: [ShizukuShareEngine] on Android 11+ or [Android10ShareEngine] on Android 8–10.
 * - [PermissionLevel.NO_ROOT] (or unconfigured): [WifiDirectShareEngine] (Wi-Fi Direct + Proxy repeater).
 */
class AdaptiveShareEngine(
    private val context: Context,
    private val store: SettingsStore,
    private val fake: ShareEngine? = null,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : ShareEngine {
    val wifiDirect by lazy { WifiDirectShareEngine(context) }
    private val shizuku by lazy {
        if (Build.VERSION.SDK_INT >= 30) ShizukuShareEngine(context, store)
        else Android10ShareEngine(context, store)
    }
    private val root by lazy { RootShareEngine(context) }

    @Volatile
    private var cachedLevel: PermissionLevel? = null

    init {
        scope.launch {
            store.settings.collect { cachedLevel = it.level }
        }
    }

    private fun activeEngineSync(): ShareEngine {
        if (fake != null) return fake
        val level = cachedLevel ?: runBlocking(Dispatchers.IO) { store.settings.first().level }.also {
            cachedLevel = it
        }
        return engineFor(level)
    }

    private suspend fun currentEngine(): ShareEngine {
        if (fake != null) return fake
        val level = store.settings.first().level
        cachedLevel = level
        return engineFor(level)
    }

    private fun engineFor(level: PermissionLevel?): ShareEngine = when (level) {
        PermissionLevel.ROOT -> root
        PermissionLevel.SHIZUKU -> shizuku
        PermissionLevel.NO_ROOT, null -> wifiDirect
    }

    override val networkControl: NetworkControl
        get() = activeEngineSync().networkControl

    override val tracksUsage: Boolean
        get() = activeEngineSync().tracksUsage

    val proxyPort: Int get() = wifiDirect.activeProxyPort

    override suspend fun start(config: NetworkConfig?): StartResult = currentEngine().start(config)

    override suspend fun stop() {
        if (fake != null) {
            fake.stop()
            return
        }
        val active = currentEngine()
        runCatching { active.stop() }
        // Also ensure P2P repeater is stopped if the user switched levels before stopping.
        if (active !== wifiDirect) {
            runCatching { wifiDirect.stop() }
        }
    }

    override suspend fun isRunning(): Boolean = currentEngine().isRunning()

    override suspend fun readNetwork(): NetworkConfig? = currentEngine().readNetwork()

    override suspend fun applyPolicies(
        blockedIds: Set<String>,
        blockedIps: Set<String>,
        speedLimitsByIp: Map<String, Int>,
        maxDevices: Int?,
    ) {
        currentEngine().applyPolicies(blockedIds, blockedIps, speedLimitsByIp, maxDevices)
    }

    override val events: Flow<EngineEvent> = flow {
        val engine = currentEngine()
        engine.events.collect { emit(it) }
    }
}
