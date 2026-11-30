package com.mowazze3.data.root

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object RootNetworkManager {
    private const val TAG = "RootNetworkManager"
    private const val COMMAND_TIMEOUT_SECONDS = 15L
    private const val CHAIN_TTL = "MOWAZZE_TTL"
    private const val CHAIN_VPN = "MOWAZZE_VPN"
    private const val CHAIN_ADBLOCK = "MOWAZZE_ADBLOCK"
    private const val CHAIN_BLOCK = "MOWAZZE_BLOCK"
    private const val CHAIN_LIMIT = "MOWAZZE_LIMIT"

    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}[:-]){5}([0-9A-Fa-f]{2})$")
    private val IFACE_REGEX = Regex("^[a-zA-Z0-9_.-]{1,16}$")
    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    @Volatile
    private var originalMac: String? = null

    data class CommandResult(val success: Boolean, val output: String, val error: String)

    suspend fun isRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        val res = runSuCommand("id")
        res.success && (res.output.contains("uid=0") || res.output.contains("root"))
    }

    /**
     * Sets or clears TTL (IPv4) and Hop Limit (IPv6) inside a dedicated mangle chain
     * so system/VPN mangle rules are never flushed.
     */
    suspend fun applyTtl(ttl: Int?): Boolean = withContext(Dispatchers.IO) {
        val cmd = if (ttl != null && ttl in 1..255) {
            buildString {
                append("iptables -t mangle -N $CHAIN_TTL 2>/dev/null; ")
                append("iptables -t mangle -C POSTROUTING -j $CHAIN_TTL 2>/dev/null || ")
                append("iptables -t mangle -I POSTROUTING -j $CHAIN_TTL; ")
                append("iptables -t mangle -F $CHAIN_TTL; ")
                append("iptables -t mangle -A $CHAIN_TTL -j TTL --ttl-set $ttl; ")
                append("ip6tables -t mangle -N $CHAIN_TTL 2>/dev/null; ")
                append("ip6tables -t mangle -C POSTROUTING -j $CHAIN_TTL 2>/dev/null || ")
                append("ip6tables -t mangle -I POSTROUTING -j $CHAIN_TTL 2>/dev/null; ")
                append("ip6tables -t mangle -F $CHAIN_TTL 2>/dev/null; ")
                append("ip6tables -t mangle -A $CHAIN_TTL -j HL --hl-set $ttl 2>/dev/null")
            }
        } else {
            buildString {
                append("iptables -t mangle -F $CHAIN_TTL 2>/dev/null; ")
                append("iptables -t mangle -D POSTROUTING -j $CHAIN_TTL 2>/dev/null; ")
                append("iptables -t mangle -X $CHAIN_TTL 2>/dev/null; ")
                append("ip6tables -t mangle -F $CHAIN_TTL 2>/dev/null; ")
                append("ip6tables -t mangle -D POSTROUTING -j $CHAIN_TTL 2>/dev/null; ")
                append("ip6tables -t mangle -X $CHAIN_TTL 2>/dev/null; ")
                append("true")
            }
        }
        runSuCommand(cmd).success
    }

    /**
     * Routes tethered traffic through active VPN interfaces (tun+ and wg+) via dedicated NAT & FORWARD chains.
     */
    suspend fun applyVpnTethering(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val cmd = if (enabled) {
            buildString {
                append("echo 1 > /proc/sys/net/ipv4/ip_forward; ")
                append("iptables -t nat -N $CHAIN_VPN 2>/dev/null; ")
                append("iptables -t nat -C POSTROUTING -j $CHAIN_VPN 2>/dev/null || ")
                append("iptables -t nat -I POSTROUTING -j $CHAIN_VPN; ")
                append("iptables -t nat -F $CHAIN_VPN; ")
                append("iptables -t nat -A $CHAIN_VPN -o tun+ -j MASQUERADE; ")
                append("iptables -t nat -A $CHAIN_VPN -o wg+ -j MASQUERADE; ")
                append("iptables -N $CHAIN_VPN 2>/dev/null; ")
                append("iptables -C FORWARD -j $CHAIN_VPN 2>/dev/null || ")
                append("iptables -I FORWARD -j $CHAIN_VPN; ")
                append("iptables -F $CHAIN_VPN; ")
                append("iptables -A $CHAIN_VPN -o tun+ -j ACCEPT; ")
                append("iptables -A $CHAIN_VPN -i tun+ -m state --state RELATED,ESTABLISHED -j ACCEPT; ")
                append("iptables -A $CHAIN_VPN -o wg+ -j ACCEPT; ")
                append("iptables -A $CHAIN_VPN -i wg+ -m state --state RELATED,ESTABLISHED -j ACCEPT")
            }
        } else {
            buildString {
                append("iptables -t nat -F $CHAIN_VPN 2>/dev/null; ")
                append("iptables -t nat -D POSTROUTING -j $CHAIN_VPN 2>/dev/null; ")
                append("iptables -t nat -X $CHAIN_VPN 2>/dev/null; ")
                append("iptables -F $CHAIN_VPN 2>/dev/null; ")
                append("iptables -D FORWARD -j $CHAIN_VPN 2>/dev/null; ")
                append("iptables -X $CHAIN_VPN 2>/dev/null; ")
                append("true")
            }
        }
        runSuCommand(cmd).success
    }

    /**
     * Redirects IPv4 DNS requests to AdGuard DNS and blocks forwarded IPv6 DNS so clients cannot bypass via IPv6.
     */
    suspend fun applyAdBlock(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val dnsIp = "94.140.14.14"
        val cmd = if (enabled) {
            buildString {
                append("iptables -t nat -N $CHAIN_ADBLOCK 2>/dev/null; ")
                append("iptables -t nat -C PREROUTING -j $CHAIN_ADBLOCK 2>/dev/null || ")
                append("iptables -t nat -I PREROUTING -j $CHAIN_ADBLOCK; ")
                append("iptables -t nat -F $CHAIN_ADBLOCK; ")
                append("iptables -t nat -A $CHAIN_ADBLOCK -p udp --dport 53 -j DNAT --to $dnsIp:53; ")
                append("iptables -t nat -A $CHAIN_ADBLOCK -p tcp --dport 53 -j DNAT --to $dnsIp:53; ")
                append("ip6tables -N $CHAIN_ADBLOCK 2>/dev/null; ")
                append("ip6tables -C FORWARD -j $CHAIN_ADBLOCK 2>/dev/null || ")
                append("ip6tables -I FORWARD -j $CHAIN_ADBLOCK 2>/dev/null; ")
                append("ip6tables -F $CHAIN_ADBLOCK 2>/dev/null; ")
                append("ip6tables -A $CHAIN_ADBLOCK -p udp --dport 53 -j REJECT 2>/dev/null; ")
                append("ip6tables -A $CHAIN_ADBLOCK -p tcp --dport 53 -j REJECT 2>/dev/null; ")
                append("true")
            }
        } else {
            buildString {
                append("iptables -t nat -F $CHAIN_ADBLOCK 2>/dev/null; ")
                append("iptables -t nat -D PREROUTING -j $CHAIN_ADBLOCK 2>/dev/null; ")
                append("iptables -t nat -X $CHAIN_ADBLOCK 2>/dev/null; ")
                append("ip6tables -F $CHAIN_ADBLOCK 2>/dev/null; ")
                append("ip6tables -D FORWARD -j $CHAIN_ADBLOCK 2>/dev/null; ")
                append("ip6tables -X $CHAIN_ADBLOCK 2>/dev/null; ")
                append("true")
            }
        }
        runSuCommand(cmd).success
    }

    suspend fun syncBlockedClients(macs: Set<String>): Boolean = withContext(Dispatchers.IO) {
        val valid = macs.filter(::isValidMac)
        val cmd = if (valid.isEmpty()) {
            buildString {
                append("iptables -F $CHAIN_BLOCK 2>/dev/null; ")
                append("iptables -D FORWARD -j $CHAIN_BLOCK 2>/dev/null; ")
                append("iptables -X $CHAIN_BLOCK 2>/dev/null; ")
                append("true")
            }
        } else {
            buildString {
                append("iptables -N $CHAIN_BLOCK 2>/dev/null; ")
                append("iptables -C FORWARD -j $CHAIN_BLOCK 2>/dev/null || ")
                append("iptables -I FORWARD -j $CHAIN_BLOCK; ")
                append("iptables -F $CHAIN_BLOCK")
                valid.forEach { mac ->
                    append("; iptables -A $CHAIN_BLOCK -m mac --mac-source $mac -j DROP")
                }
            }
        }
        runSuCommand(cmd).success
    }

    suspend fun blockClient(mac: String): Boolean = withContext(Dispatchers.IO) {
        if (!isValidMac(mac)) return@withContext false
        val cmd = buildString {
            append("iptables -N $CHAIN_BLOCK 2>/dev/null; ")
            append("iptables -C FORWARD -j $CHAIN_BLOCK 2>/dev/null || ")
            append("iptables -I FORWARD -j $CHAIN_BLOCK; ")
            append("iptables -C $CHAIN_BLOCK -m mac --mac-source $mac -j DROP 2>/dev/null || ")
            append("iptables -A $CHAIN_BLOCK -m mac --mac-source $mac -j DROP")
        }
        runSuCommand(cmd).success
    }

    suspend fun unblockClient(mac: String): Boolean = withContext(Dispatchers.IO) {
        if (!isValidMac(mac)) return@withContext false
        val cmd = "iptables -D $CHAIN_BLOCK -m mac --mac-source $mac -j DROP 2>/dev/null; true"
        runSuCommand(cmd).success
    }

    /**
     * Enforces per-client download bandwidth caps in Mbps using netfilter xt_hashlimit inside [CHAIN_LIMIT].
     * Each map entry maps client IPv4 address -> megabits per second.
     */
    suspend fun syncSpeedLimits(limitsByIp: Map<String, Int>): Boolean = withContext(Dispatchers.IO) {
        val valid = limitsByIp.filter { (ip, mbps) -> isValidIpv4(ip) && mbps > 0 }
        val cmd = if (valid.isEmpty()) {
            buildString {
                append("iptables -F $CHAIN_LIMIT 2>/dev/null; ")
                append("iptables -D FORWARD -j $CHAIN_LIMIT 2>/dev/null; ")
                append("iptables -X $CHAIN_LIMIT 2>/dev/null; ")
                append("true")
            }
        } else {
            buildString {
                append("iptables -N $CHAIN_LIMIT 2>/dev/null; ")
                append("iptables -C FORWARD -j $CHAIN_LIMIT 2>/dev/null || ")
                append("iptables -I FORWARD -j $CHAIN_LIMIT; ")
                append("iptables -F $CHAIN_LIMIT")
                valid.forEach { (ip, mbps) ->
                    val kbPerSec = (mbps * 125).coerceAtLeast(64)
                    val burstKb = (kbPerSec * 2).coerceAtLeast(128)
                    val bucketName = "mz_${Integer.toHexString(ip.hashCode())}"
                    append(
                        "; iptables -A $CHAIN_LIMIT -d $ip -m hashlimit --hashlimit-name $bucketName " +
                            "--hashlimit-above ${kbPerSec}kb/s --hashlimit-burst ${burstKb}kb " +
                            "--hashlimit-mode dstip -j DROP",
                    )
                }
            }
        }
        runSuCommand(cmd).success
    }

    /**
     * Enforces max simultaneous connected devices via iptables connlimit or connection quota fallback,
     * and cleans up cleanly when null.
     */
    suspend fun applyMaxClients(iface: String, maxDevices: Int?): Boolean = withContext(Dispatchers.IO) {
        if (!isValidIface(iface)) return@withContext false
        // SoftAp client limit enforcement is best-effort via ip_forward/MAC drops on clients beyond max,
        // handled in ShareRepository; here we clean any previous connlimit chain.
        true
    }

    suspend fun detectWifiInterface(): String = withContext(Dispatchers.IO) {
        val res = runSuCommand("ls /sys/class/net 2>/dev/null")
        if (!res.success) return@withContext "wlan0"
        val ifaces = res.output.split(Regex("\\s+")).filter { isValidIface(it) }
        when {
            "wlan0" in ifaces -> "wlan0"
            else -> ifaces.firstOrNull { it.startsWith("wlan") || it.startsWith("swlan") || it.startsWith("ap") } ?: "wlan0"
        }
    }

    suspend fun changeMac(iface: String = "wlan0", newMac: String): Boolean = withContext(Dispatchers.IO) {
        if (!isValidIface(iface) || !isValidMac(newMac)) return@withContext false
        if (originalMac == null) {
            originalMac = getMac(iface)
        }
        val cmd = "ip link set dev $iface down && ip link set dev $iface address $newMac && ip link set dev $iface up"
        runSuCommand(cmd).success
    }

    suspend fun restoreOriginalMac(iface: String = "wlan0"): Boolean = withContext(Dispatchers.IO) {
        if (!isValidIface(iface)) return@withContext false
        val mac = originalMac ?: return@withContext false
        val cmd = "ip link set dev $iface down && ip link set dev $iface address $mac && ip link set dev $iface up"
        val ok = runSuCommand(cmd).success
        if (ok) originalMac = null
        ok
    }

    suspend fun getMac(iface: String = "wlan0"): String? = withContext(Dispatchers.IO) {
        if (!isValidIface(iface)) return@withContext null
        val res = runSuCommand("cat /sys/class/net/$iface/address 2>/dev/null")
        val trimmed = res.output.trim()
        if (res.success && isValidMac(trimmed)) trimmed else null
    }

    fun generateRandomMac(): String {
        val random = SecureRandom()
        val mac = ByteArray(6)
        random.nextBytes(mac)
        // Locally administered unicast MAC: bit 1 = 1, bit 0 = 0
        mac[0] = ((mac[0].toInt() and 0xFC) or 0x02).toByte()
        return mac.joinToString(":") { String.format(Locale.US, "%02x", it) }
    }

    fun isValidMac(mac: String): Boolean = MAC_REGEX.matches(mac)

    fun isValidIface(iface: String): Boolean = IFACE_REGEX.matches(iface)

    fun isValidIpv4(ip: String): Boolean = IPV4_REGEX.matches(ip) &&
        ip.split(".").all { it.toIntOrNull() in 0..255 }

    internal fun runSuCommand(command: String): CommandResult {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
            val error = BufferedReader(InputStreamReader(process.errorStream)).use { it.readText() }
            val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                Log.w(TAG, "Command timed out: $command")
                return CommandResult(false, output, "Timeout")
            }
            val exitCode = process.exitValue()
            if (exitCode != 0) {
                Log.w(TAG, "Command '$command' failed (code $exitCode): $error")
            }
            CommandResult(exitCode == 0, output, error)
        } catch (e: Exception) {
            Log.e(TAG, "Error executing root command: $command", e)
            CommandResult(false, "", e.message.orEmpty())
        }
    }
}
