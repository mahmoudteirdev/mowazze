package com.mowazze3.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import com.mowazze3.data.root.RootNetworkManager
import com.mowazze3.data.root.RootTetherHelper
import com.mowazze3.domain.Client
import com.mowazze3.domain.ClientKind
import com.mowazze3.domain.EngineEvent
import com.mowazze3.domain.FailReason
import com.mowazze3.domain.NetworkConfig
import com.mowazze3.domain.NetworkControl
import com.mowazze3.domain.ShareEngine
import com.mowazze3.domain.StartResult
import com.mowazze3.domain.defaultNetwork
import com.mowazze3.domain.megabitsPerSecond
import com.mowazze3.domain.tetherFailureReason
import com.mowazze3.domain.tetherHasUpstream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Native Wi-Fi hotspot engine running with root privileges.
 * Starts/stops system tethering via [RootTetherHelper] (trying uid=0 `"android"` then `--as-shell` uid=2000),
 * with `cmd wifi start-softap` fallback on Android 11+.
 */
class RootShareEngine(context: Context) : ShareEngine {
    private val context = context.applicationContext

    override val networkControl: NetworkControl =
        if (Build.VERSION.SDK_INT >= 30) NetworkControl.READ_ONLY else NetworkControl.NONE

    override val tracksUsage: Boolean = true

    override suspend fun start(config: NetworkConfig?): StartResult = withContext(Dispatchers.IO) {
        if (!RootNetworkManager.isRootAvailable()) {
            return@withContext StartResult.Failed(
                FailReason.ROOT_DENIED,
                "Root binary (su) denied or unavailable. Grant superuser access in Magisk / KernelSU / APatch.",
            )
        }

        // Try direct uid=0 helper ("android"), then uid=2000 shell helper ("com.android.shell")
        val primary = runHelper("start")
        val primaryCode = parseResultCode(primary)
        if (primary.success && primaryCode == 0) {
            return@withContext StartResult.Started
        }

        val shellRes = runHelper("--as-shell start")
        val shellCode = parseResultCode(shellRes)
        if (shellRes.success && shellCode == 0) {
            return@withContext StartResult.Started
        }

        val reportedCode = shellCode ?: primaryCode
        if (reportedCode != null && reportedCode != -1) {
            return@withContext StartResult.Failed(
                tetherFailureReason(reportedCode, wifiConnected()),
                "Tethering error code $reportedCode",
            )
        }

        // Fallback on Android 11+ if app_process cannot talk to TetheringService on this OEM ROM:
        var cmdError = ""
        if (Build.VERSION.SDK_INT >= 30) {
            val effective = config?.takeIf { it.ssid.isNotBlank() } ?: defaultNetwork()
            val safeSsid = shellSingleQuote(effective.ssid)
            val safePass = shellSingleQuote(effective.password)
            val cmd = if (effective.password.length >= 8) {
                "cmd wifi start-softap $safeSsid wpa2 $safePass"
            } else {
                "cmd wifi start-softap $safeSsid open"
            }
            val cmdRes = RootNetworkManager.runSuCommand(cmd)
            if (cmdRes.success) return@withContext StartResult.Started
            cmdError = (cmdRes.error + " " + cmdRes.output).trim()
        }

        val helperErr = (shellRes.error + " " + primary.error).trim().take(160)
        StartResult.Failed(
            FailReason.UNKNOWN,
            buildString {
                if (helperErr.isNotEmpty()) append("helper: $helperErr")
                if (cmdError.isNotEmpty()) {
                    if (isNotEmpty()) append(" | ")
                    append("cmd wifi: ${cmdError.take(120)}")
                }
                if (isEmpty()) append("Root hotspot start returned no error details")
            },
        )
    }

    private fun parseResultCode(res: RootNetworkManager.CommandResult): Int? =
        res.output.lineSequence()
            .firstOrNull { it.startsWith("RESULT=") }
            ?.substringAfter("=")
            ?.trim()
            ?.toIntOrNull()

    override suspend fun stop() = withContext(Dispatchers.IO) {
        val res = runHelper("stop")
        if (!res.success) {
            val shellRes = runHelper("--as-shell stop")
            if (!shellRes.success && Build.VERSION.SDK_INT >= 30) {
                RootNetworkManager.runSuCommand("cmd wifi stop-softap")
            }
        }
        Unit
    }

    override suspend fun isRunning(): Boolean = wifiTetherIface(context) != null

    override suspend fun applyPolicies(
        blockedIds: Set<String>,
        blockedIps: Set<String>,
        speedLimitsByIp: Map<String, Int>,
        maxDevices: Int?,
    ) {
        RootNetworkManager.syncBlockedClients(blockedIds)
        RootNetworkManager.syncSpeedLimits(speedLimitsByIp)
    }

    override suspend fun readNetwork(): NetworkConfig? = withContext(Dispatchers.IO) {
        val res = runHelper("read").let { if (it.success) it else runHelper("--as-shell read") }
        val line = res.output.lineSequence().firstOrNull { it.startsWith("CONFIG=") } ?: return@withContext null
        val parts = line.removePrefix("CONFIG=").split("\t")
        if (parts.size < 2) return@withContext null
        runCatching {
            val ssid = String(Base64.decode(parts[0], Base64.NO_WRAP), Charsets.UTF_8)
            val pass = String(Base64.decode(parts[1], Base64.NO_WRAP), Charsets.UTF_8)
            NetworkConfig(ssid, pass)
        }.getOrNull()
    }

    override val events: Flow<EngineEvent> = flow {
        var seenRunning = false
        var waitedTicks = 0
        var baselineBytes: Long? = null
        var lastTx: Long? = null
        var lastTime = 0L

        while (true) {
            val iface = wifiTetherIface(context)
            if (iface == null) {
                if (seenRunning) {
                    emit(EngineEvent.Stopped(null))
                    return@flow
                }
                if (++waitedTicks >= MAX_STARTUP_TICKS) {
                    emit(EngineEvent.Stopped(FailReason.UNKNOWN, "Hotspot interface did not come up within 20s"))
                    return@flow
                }
            } else {
                seenRunning = true
                val (tx, rx) = readCounters(iface)
                val total = tx + rx
                val base = baselineBytes ?: total.also { baselineBytes = it }
                val now = SystemClock.elapsedRealtime()

                val neighLines = RootNetworkManager.runSuCommand("ip neigh show").output.lines()
                val rawClients = clientsFromNeighbours(context, neighLines, iface)
                val hostnamesByMac = readDhcpHostnames()
                val clients = rawClients.map { client ->
                    val host = hostnamesByMac[client.id.lowercase()]
                    if (host != null) {
                        client.copy(name = host, kind = guessClientKind(host))
                    } else {
                        client
                    }
                }

                val tetherDump = RootNetworkManager.runSuCommand("dumpsys tethering").output.lines()
                val hasUpstream = tetherHasUpstream(tetherDump) ?: true

                emit(
                    EngineEvent.Snapshot(
                        clients = clients,
                        hasInternet = hasUpstream && hasValidatedNetwork(context),
                        downMbps = megabitsPerSecond(lastTx, tx, now - lastTime),
                        sessionBytes = (total - base).coerceAtLeast(0),
                    ),
                )
                lastTx = tx
                lastTime = now
            }
            delay(POLL_MILLIS)
        }
    }.flowOn(Dispatchers.IO)

    private fun readCounters(iface: String): Pair<Long, Long> {
        if (!RootNetworkManager.isValidIface(iface)) return 0L to 0L
        val res = RootNetworkManager.runSuCommand(
            "cat /sys/class/net/$iface/statistics/tx_bytes /sys/class/net/$iface/statistics/rx_bytes 2>/dev/null",
        )
        if (!res.success) return 0L to 0L
        val nums = res.output.trim().lines().mapNotNull { it.trim().toLongOrNull() }
        return (nums.getOrNull(0) ?: 0L) to (nums.getOrNull(1) ?: 0L)
    }

    private fun readDhcpHostnames(): Map<String, String> {
        val res = RootNetworkManager.runSuCommand(
            "cat /data/misc/apexdata/com.android.tethering/dnsmasq.leases /data/misc/dhcp/dnsmasq.leases 2>/dev/null",
        )
        if (!res.success) return emptyMap()
        val result = mutableMapOf<String, String>()
        res.output.lineSequence().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 4) {
                val mac = parts[1].lowercase()
                val hostname = parts[3]
                if (hostname != "*" && hostname.isNotBlank() && RootNetworkManager.isValidMac(mac)) {
                    result[mac] = hostname
                }
            }
        }
        return result
    }

    private fun guessClientKind(hostname: String): ClientKind {
        val lower = hostname.lowercase()
        return when {
            "desktop" in lower || "laptop" in lower || "macbook" in lower || "pc" in lower || "thinkpad" in lower || "windows" in lower ->
                ClientKind.LAPTOP
            "ipad" in lower || "tab" in lower -> ClientKind.TABLET
            else -> ClientKind.PHONE
        }
    }

    private fun runHelper(args: String): RootNetworkManager.CommandResult {
        val apkPath = shellSingleQuote(context.packageCodePath)
        val className = RootTetherHelper::class.java.name
        return RootNetworkManager.runSuCommand("CLASSPATH=$apkPath /system/bin/app_process /system/bin $className $args")
    }

    private fun wifiConnected(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun shellSingleQuote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

    private companion object {
        const val POLL_MILLIS = 2_000L
        const val MAX_STARTUP_TICKS = 10
    }
}
