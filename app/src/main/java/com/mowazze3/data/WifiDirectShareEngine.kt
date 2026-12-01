package com.mowazze3.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.mowazze3.data.proxy.MowazzeProxyServer
import com.mowazze3.domain.Client
import com.mowazze3.domain.ClientKind
import com.mowazze3.domain.EngineEvent
import com.mowazze3.domain.FailReason
import com.mowazze3.domain.NetworkConfig
import com.mowazze3.domain.NetworkControl
import com.mowazze3.domain.ShareEngine
import com.mowazze3.domain.StartResult
import com.mowazze3.domain.megabitsPerSecond
import com.mowazze3.domain.parseNeighbours
import java.net.BindException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val TAG = "WifiDirectShareEngine"
private const val POLL_MILLIS = 2_000L
private const val DEFAULT_PROXY_PORT = 8245
private const val GROUP_POLL_ATTEMPTS = 12
private const val GROUP_POLL_DELAY_MS = 250L

/**
 * Wi-Fi Direct (P2P) + Embedded HTTP/SOCKS5 Proxy sharing engine.
 *
 * Solves two critical Android limitations:
 * 1. Enables sharing without root on Android 11+, which blocks ordinary apps from standard tethering.
 * 2. Allows sharing an active Wi-Fi connection without turning Wi-Fi off, working as a software repeater
 *    even on devices without hardware STA+AP dual-concurrency (like Samsung phones without Wi-Fi Sharing).
 */
class WifiDirectShareEngine(context: Context) : ShareEngine {
    private val context = context.applicationContext

    override val networkControl: NetworkControl =
        if (Build.VERSION.SDK_INT >= 29) NetworkControl.READ_WRITE else NetworkControl.READ_ONLY

    override val tracksUsage: Boolean = true

    private val p2pManager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private var channel: WifiP2pManager.Channel? = null
    private var proxyServer: MowazzeProxyServer? = null
    private var activeGroup: WifiP2pGroup? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    val activeProxyPort: Int get() = proxyServer?.actualPort ?: DEFAULT_PROXY_PORT

    private sealed interface GroupCreateResult {
        data object Success : GroupCreateResult
        data class Failure(val code: Int, val note: String? = null) : GroupCreateResult
    }

    private fun ensureChannel(): WifiP2pManager.Channel? {
        val manager = p2pManager ?: return null
        if (channel == null) {
            channel = manager.initialize(context, Looper.getMainLooper(), null)
        }
        return channel
    }

    private fun hasP2pPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun isLocationEnabled(): Boolean {
        val lm = locationManager ?: return true
        return LocationManagerCompat.isLocationEnabled(lm)
    }

    override suspend fun start(config: NetworkConfig?): StartResult = withContext(Dispatchers.IO) {
        val manager = p2pManager ?: return@withContext StartResult.Failed(
            FailReason.UNSUPPORTED,
            "Wi-Fi Direct (P2P) hardware service is unavailable on this device",
        )
        if (wifiManager?.isWifiEnabled == false) {
            return@withContext StartResult.Failed(
                FailReason.WIFI_OFF,
                "Wi-Fi is turned off; enable Wi-Fi before starting Wi-Fi Direct sharing",
            )
        }
        if (!hasP2pPermission()) {
            return@withContext StartResult.Failed(
                FailReason.NEEDS_WIFI_PERMISSIONS,
                if (Build.VERSION.SDK_INT >= 33) {
                    "Nearby Wi-Fi Devices permission was denied"
                } else {
                    "Location permission was denied (required for Wi-Fi Direct below Android 13)"
                },
            )
        }
        val chan = ensureChannel() ?: return@withContext StartResult.Failed(
            FailReason.UNKNOWN,
            "Could not initialize WifiP2pManager channel",
        )

        try {
            stopPeerDiscoverySync(manager, chan)
            if (requestGroupInfoSync(manager, chan) != null) {
                removeGroupSync(manager, chan)
                delay(350)
            }

            val proxy = startProxyWithFallback()
            proxyServer = proxy

            var result = createP2pGroup(manager, chan, config)
            if (result is GroupCreateResult.Failure &&
                (result.code == WifiP2pManager.BUSY || result.code == WifiP2pManager.ERROR)
            ) {
                Log.w(TAG, "Initial createGroup failed (${result.code}), cleaning P2P state and retrying")
                stopPeerDiscoverySync(manager, chan)
                removeGroupSync(manager, chan)
                delay(600)
                result = createDefaultGroup(manager, chan)
            }

            if (result is GroupCreateResult.Failure) {
                proxy.stop()
                proxyServer = null
                return@withContext mapCreateFailure(result)
            }

            // On Samsung OneUI and many Android 11+ builds, requestGroupInfo returns null briefly right after onSuccess.
            var group: WifiP2pGroup? = null
            repeat(GROUP_POLL_ATTEMPTS) { attempt ->
                group = requestGroupInfoSync(manager, chan)
                if (group != null) return@repeat
                if (attempt < GROUP_POLL_ATTEMPTS - 1) delay(GROUP_POLL_DELAY_MS)
            }

            activeGroup = group
            if (group == null) {
                proxy.stop()
                proxyServer = null
                return@withContext StartResult.Failed(
                    FailReason.UNKNOWN,
                    "P2P group succeeded but group credentials remained null after ${GROUP_POLL_ATTEMPTS * GROUP_POLL_DELAY_MS}ms",
                )
            }

            acquireLocks()
            Log.i(TAG, "Wi-Fi Direct group created: ${group?.networkName}, proxy on port ${proxy.actualPort}")
            StartResult.Started
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Wi-Fi Direct sharing", e)
            releaseLocks()
            proxyServer?.stop()
            proxyServer = null
            StartResult.Failed(FailReason.UNKNOWN, "${e::class.simpleName}: ${e.message}")
        }
    }

    private fun mapCreateFailure(failure: GroupCreateResult.Failure): StartResult.Failed {
        val label = p2pFailureLabel(failure.code)
        val noteSuffix = failure.note?.let { " ($it)" }.orEmpty()
        if (failure.code == WifiP2pManager.P2P_UNSUPPORTED) {
            return StartResult.Failed(FailReason.UNSUPPORTED, "WifiP2pManager: $label$noteSuffix")
        }
        if (!isLocationEnabled()) {
            return StartResult.Failed(
                FailReason.LOCATION_DISABLED,
                "Location toggle is off; Android/Samsung requires Location ON for Wi-Fi Direct ($label)$noteSuffix",
            )
        }
        return StartResult.Failed(FailReason.UNKNOWN, "WifiP2pManager.createGroup: $label (code ${failure.code})$noteSuffix")
    }

    private fun p2pFailureLabel(code: Int): String = when (code) {
        WifiP2pManager.ERROR -> "ERROR"
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED"
        WifiP2pManager.BUSY -> "BUSY"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS"
        else -> "CODE_$code"
    }

    private fun startProxyWithFallback(): MowazzeProxyServer {
        val primary = MowazzeProxyServer(port = DEFAULT_PROXY_PORT)
        return try {
            primary.start()
            primary
        } catch (e: BindException) {
            Log.w(TAG, "Port $DEFAULT_PROXY_PORT busy, falling back to ephemeral port", e)
            primary.stop()
            MowazzeProxyServer(port = 0).also { it.start() }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        runCatching {
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            if (wifiLock == null) {
                wifiLock = wifiManager?.createWifiLock(mode, "mowazze:p2p_lock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        }
        runCatching {
            if (wakeLock == null) {
                wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mowazze:proxy_wake")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
    }

    override suspend fun stop(): Unit = withContext(Dispatchers.IO) {
        val manager = p2pManager
        val chan = channel
        if (manager != null && chan != null) {
            removeGroupSync(manager, chan)
        }
        activeGroup = null
        proxyServer?.stop()
        proxyServer = null
        releaseLocks()
        Log.i(TAG, "Wi-Fi Direct sharing stopped")
    }

    override suspend fun applyPolicies(
        blockedIds: Set<String>,
        blockedIps: Set<String>,
        speedLimitsByIp: Map<String, Int>,
        maxDevices: Int?,
    ) {
        val proxy = proxyServer ?: return
        proxy.blockedIps = blockedIps
        proxy.speedLimitsMbps = speedLimitsByIp
        proxy.maxClients = maxDevices
    }

    override suspend fun isRunning(): Boolean = withContext(Dispatchers.IO) {
        val manager = p2pManager ?: return@withContext false
        val chan = ensureChannel() ?: return@withContext false
        val group = requestGroupInfoSync(manager, chan)
        activeGroup = group
        group != null
    }

    override suspend fun readNetwork(): NetworkConfig? = withContext(Dispatchers.IO) {
        val manager = p2pManager ?: return@withContext null
        val chan = ensureChannel() ?: return@withContext null
        val group = activeGroup ?: requestGroupInfoSync(manager, chan)
        activeGroup = group
        if (group != null && !group.networkName.isNullOrBlank()) {
            NetworkConfig(group.networkName, group.passphrase.orEmpty())
        } else {
            null
        }
    }

    override val events: Flow<EngineEvent> = flow {
        var seenRunning = false
        var missingGroupTicks = 0
        var lastBytes: Long = 0
        var lastTime = SystemClock.elapsedRealtime()

        while (true) {
            val manager = p2pManager
            val chan = channel
            val group = if (manager != null && chan != null) requestGroupInfoSync(manager, chan) else null
            activeGroup = group

            if (group == null) {
                if (seenRunning && ++missingGroupTicks >= 2) {
                    emit(EngineEvent.Stopped(null))
                    return@flow
                }
            } else {
                seenRunning = true
                missingGroupTicks = 0
                val now = SystemClock.elapsedRealtime()
                val currentBytes = proxyServer?.totalBytes ?: 0L
                val elapsed = now - lastTime
                val speed = megabitsPerSecond(lastBytes, currentBytes, elapsed)
                lastBytes = currentBytes
                lastTime = now

                val clients = clientsFromGroup(group)
                val online = hasValidatedNetwork(context)

                emit(
                    EngineEvent.Snapshot(
                        clients = clients,
                        hasInternet = online,
                        downMbps = speed,
                        sessionBytes = currentBytes,
                    ),
                )
            }
            delay(POLL_MILLIS)
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun createP2pGroup(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        config: NetworkConfig?,
    ): GroupCreateResult {
        if (Build.VERSION.SDK_INT >= 29 && config != null && config.ssid.isNotBlank()) {
            val configured = tryCreateWithConfig(manager, channel, config)
            if (configured is GroupCreateResult.Success) return configured
        }
        return createDefaultGroup(manager, channel)
    }

    @SuppressLint("MissingPermission")
    private suspend fun createDefaultGroup(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
    ): GroupCreateResult = suspendCancellableCoroutine { continuation ->
        try {
            manager.createGroup(
                channel,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (continuation.isActive) continuation.resume(GroupCreateResult.Success)
                    }

                    override fun onFailure(reason: Int) {
                        Log.w(TAG, "createGroup failed with reason: $reason")
                        if (continuation.isActive) continuation.resume(GroupCreateResult.Failure(reason))
                    }
                },
            )
        } catch (e: SecurityException) {
            if (continuation.isActive) continuation.resume(GroupCreateResult.Failure(WifiP2pManager.ERROR, e.message))
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    private suspend fun tryCreateWithConfig(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        config: NetworkConfig,
    ): GroupCreateResult = suspendCancellableCoroutine { continuation ->
        try {
            val validSsid = sanitizeP2pSsid(config.ssid)
            val validPassword = if (config.password.length >= 8) config.password.take(63) else "12345678"

            val p2pConfig = WifiP2pConfig.Builder()
                .setNetworkName(validSsid)
                .setPassphrase(validPassword)
                .build()

            manager.createGroup(
                channel,
                p2pConfig,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (continuation.isActive) continuation.resume(GroupCreateResult.Success)
                    }

                    override fun onFailure(reason: Int) {
                        Log.w(TAG, "createGroup with config failed with reason: $reason, falling back")
                        if (continuation.isActive) continuation.resume(GroupCreateResult.Failure(reason))
                    }
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Exception during createGroup with config", e)
            if (continuation.isActive) continuation.resume(GroupCreateResult.Failure(WifiP2pManager.ERROR, e.message))
        }
    }

    /**
     * Enforces Android's strict WifiP2pConfig SSID contract: `^DIRECT-[A-Za-z0-9]{2}.*` and <= 32 UTF-8 bytes.
     */
    private fun sanitizeP2pSsid(raw: String): String {
        val trimmed = raw.trim()
        val withPrefix = if (Regex("^DIRECT-[A-Za-z0-9]{2}.*").matches(trimmed)) {
            trimmed
        } else {
            val cleanBody = trimmed.replace(Regex("^(?i)DIRECT-"), "").ifBlank { "Mowazze" }
            "DIRECT-mz-$cleanBody"
        }
        val sb = StringBuilder()
        var byteCount = 0
        for (ch in withPrefix) {
            val charBytes = ch.toString().toByteArray(Charsets.UTF_8).size
            if (byteCount + charBytes > 32) break
            sb.append(ch)
            byteCount += charBytes
        }
        val truncated = sb.toString()
        return if (truncated.length >= 10) truncated else "DIRECT-mz-Mowazze"
    }

    @SuppressLint("MissingPermission")
    private suspend fun stopPeerDiscoverySync(manager: WifiP2pManager, channel: WifiP2pManager.Channel) =
        suspendCancellableCoroutine { continuation ->
            runCatching {
                manager.stopPeerDiscovery(
                    channel,
                    object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onFailure(reason: Int) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    },
                )
            }.onFailure {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }

    @SuppressLint("MissingPermission")
    private suspend fun removeGroupSync(manager: WifiP2pManager, channel: WifiP2pManager.Channel) =
        suspendCancellableCoroutine { continuation ->
            runCatching {
                manager.removeGroup(
                    channel,
                    object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onFailure(reason: Int) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    },
                )
            }.onFailure {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }

    @SuppressLint("MissingPermission")
    private suspend fun requestGroupInfoSync(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
    ): WifiP2pGroup? = suspendCancellableCoroutine { continuation ->
        try {
            manager.requestGroupInfo(channel) { group ->
                if (continuation.isActive) continuation.resume(group)
            }
        } catch (_: Exception) {
            if (continuation.isActive) continuation.resume(null)
        }
    }

    private fun clientsFromGroup(group: WifiP2pGroup): List<Client> {
        val groupIface = group.`interface`.orEmpty()
        val ipByMac = readNeighboursMap(groupIface)
        val proxyUsage = proxyServer?.clientUsageSnapshot().orEmpty()
        val p2pClients = group.clientList.orEmpty()

        val soleProxyIp = proxyUsage.keys.firstOrNull { it != "127.0.0.1" && it != "::1" }

        return p2pClients.map { device ->
            val name = device.deviceName?.takeIf { it.isNotBlank() } ?: device.deviceAddress
            val macLower = device.deviceAddress.orEmpty().lowercase()
            val resolvedIp = ipByMac[macLower]
                ?: if (p2pClients.size == 1 && proxyUsage.size <= 1) soleProxyIp.orEmpty() else ""
            val bytes = if (resolvedIp.isNotEmpty()) proxyUsage[resolvedIp] ?: 0L else 0L

            Client(
                id = device.deviceAddress,
                name = name,
                ip = resolvedIp,
                usageBytesToday = bytes,
                kind = clientKind(device),
            )
        }
    }

    private fun readNeighboursMap(iface: String): Map<String, String> {
        if (iface.isBlank()) return emptyMap()
        val lines = runCatching {
            val process = ProcessBuilder("ip", "neigh", "show").redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().use { it.readLines() }
            process.waitFor(1, TimeUnit.SECONDS)
            out
        }.getOrDefault(emptyList())
        return parseNeighbours(lines, iface).associate { it.mac.lowercase() to it.ip }
    }

    private fun clientKind(device: WifiP2pDevice): ClientKind {
        val type = device.primaryDeviceType.orEmpty().lowercase()
        return when {
            "pc" in type || "laptop" in type || "computer" in type -> ClientKind.LAPTOP
            "tablet" in type -> ClientKind.TABLET
            else -> ClientKind.PHONE
        }
    }
}
