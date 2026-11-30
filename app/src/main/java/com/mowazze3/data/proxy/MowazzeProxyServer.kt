package com.mowazze3.data.proxy

import android.util.Log
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

private const val TAG = "MowazzeProxy"
private const val BUFFER_SIZE = 16 * 1024
private const val DEFAULT_PORT = 8245
private const val SOCKET_TIMEOUT_MILLIS = 30_000
private const val CLIENT_EXPIRY_MILLIS = 120_000L

/**
 * Lightweight embedded HTTP/HTTPS (CONNECT) + SOCKS5 proxy server that routes traffic from
 * connected Wi-Fi Direct clients to the phone's active upstream connection (e.g. Wi-Fi).
 * Also serves `/proxy.pac`, tracks per-client byte counts, and enforces IP blocklists,
 * per-client bandwidth throttling, and maximum simultaneous client limits.
 */
class MowazzeProxyServer(
    val port: Int = DEFAULT_PORT,
    private val bindAddress: InetAddress? = null,
) {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

    private val _totalBytes = AtomicLong(0L)
    val totalBytes: Long get() = _totalBytes.get()

    val actualPort: Int get() = serverSocket?.localPort ?: port

    private val clientBytes = ConcurrentHashMap<String, AtomicLong>()
    private val recentClients = ConcurrentHashMap<String, Long>()

    @Volatile
    var blockedIps: Set<String> = emptySet()

    @Volatile
    var maxClients: Int? = null

    /** Maps client IP -> speed cap in Mbps (e.g. 2 for "2 Mb/s"). */
    @Volatile
    var speedLimitsMbps: Map<String, Int> = emptyMap()

    fun clientUsageSnapshot(): Map<String, Long> =
        clientBytes.mapValues { it.value.get() }

    fun activeClientIps(): Set<String> {
        val cutoff = System.currentTimeMillis() - CLIENT_EXPIRY_MILLIS
        recentClients.entries.removeIf { it.value < cutoff }
        return recentClients.keys.toSet()
    }

    fun start(): Int {
        if (running.getAndSet(true)) return actualPort
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val server = ServerSocket()
            server.reuseAddress = true
            val address = if (bindAddress != null) InetSocketAddress(bindAddress, port) else InetSocketAddress(port)
            server.bind(address)
            serverSocket = server
            val boundPort = server.localPort

            scope.launch {
                while (isActive && running.get()) {
                    try {
                        val clientSocket = server.accept()
                        clientSocket.soTimeout = SOCKET_TIMEOUT_MILLIS
                        activeSockets.add(clientSocket)
                        launch {
                            try {
                                handleClient(clientSocket)
                            } catch (e: Exception) {
                                if (running.get() && e !is SocketTimeoutException) {
                                    Log.d(TAG, "Connection error: ${e.message}")
                                }
                            } finally {
                                closeQuietly(clientSocket)
                                activeSockets.remove(clientSocket)
                            }
                        }
                    } catch (e: Exception) {
                        if (!running.get()) break
                        Log.w(TAG, "Server accept error", e)
                    }
                }
            }
            Log.i(TAG, "Proxy server listening on port $boundPort")
            return boundPort
        } catch (e: Exception) {
            running.set(false)
            Log.e(TAG, "Failed to start proxy server on port $port", e)
            throw e
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        activeSockets.forEach { closeQuietly(it) }
        activeSockets.clear()
        clientBytes.clear()
        recentClients.clear()
        scope.cancel()
        Log.i(TAG, "Proxy server stopped")
    }

    private suspend fun handleClient(client: Socket) {
        val clientIp = client.inetAddress?.hostAddress ?: "unknown"
        if (clientIp in blockedIps) {
            closeQuietly(client)
            return
        }

        val pushIn = PushbackInputStream(BufferedInputStream(client.getInputStream()), 1)
        val clientOut = client.getOutputStream()

        val firstByte = pushIn.read()
        if (firstByte == -1) return
        pushIn.unread(firstByte)

        if (firstByte == SOCKS5_VERSION) {
            if (!admitClient(clientIp)) {
                clientOut.write(byteArrayOf(0x05, 0x02)) // Reject unpermitted client
                clientOut.flush()
                return
            }
            handleSocks5(client, pushIn, clientOut, clientIp)
        } else {
            handleHttp(client, pushIn, clientOut, clientIp)
        }
    }

    private fun admitClient(clientIp: String): Boolean {
        if (clientIp in blockedIps) return false
        val now = System.currentTimeMillis()
        val cutoff = now - CLIENT_EXPIRY_MILLIS
        recentClients.entries.removeIf { it.value < cutoff }

        val limit = maxClients
        if (limit != null && !recentClients.containsKey(clientIp) && recentClients.size >= limit) {
            return false
        }
        recentClients[clientIp] = now
        return true
    }

    private suspend fun handleHttp(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        clientIp: String,
    ) {
        val initialLine = readLine(clientIn) ?: return
        val parts = initialLine.trim().split(" ")
        if (parts.size < 2) return

        val method = parts[0].uppercase()
        val targetUri = parts[1]

        // Serve PAC auto-config file even before admission limit applies
        if (method == "GET" && (targetUri.endsWith("/proxy.pac") || targetUri.endsWith("/pac"))) {
            servePacFile(clientOut)
            return
        }

        if (!admitClient(clientIp)) {
            clientOut.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            clientOut.flush()
            return
        }

        if (method == "CONNECT") {
            handleConnect(client, clientIn, clientOut, targetUri, clientIp)
        } else {
            handlePlainHttp(client, clientIn, clientOut, initialLine, targetUri, clientIp)
        }
    }

    /** SOCKS5 (RFC 1928) TCP CONNECT tunneling */
    private suspend fun handleSocks5(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        clientIp: String,
    ) {
        val ver = readExactByte(clientIn)
        val nMethods = readExactByte(clientIn)
        if (ver != SOCKS5_VERSION || nMethods <= 0) return

        val methods = readExactBytes(clientIn, nMethods)
        if (0x00.toByte() !in methods) {
            clientOut.write(byteArrayOf(0x05, 0xFF.toByte()))
            clientOut.flush()
            return
        }
        clientOut.write(byteArrayOf(0x05, 0x00))
        clientOut.flush()

        val header = readExactBytes(clientIn, 4)
        val reqVer = header[0].toInt() and 0xFF
        val cmd = header[1].toInt() and 0xFF
        val atyp = header[3].toInt() and 0xFF
        if (reqVer != SOCKS5_VERSION) return

        val host = when (atyp) {
            0x01 -> InetAddress.getByAddress(readExactBytes(clientIn, 4)).hostAddress.orEmpty()
            0x03 -> {
                val len = readExactByte(clientIn)
                String(readExactBytes(clientIn, len), Charsets.UTF_8)
            }
            0x04 -> InetAddress.getByAddress(readExactBytes(clientIn, 16)).hostAddress.orEmpty()
            else -> {
                clientOut.write(socks5Reply(0x08))
                clientOut.flush()
                return
            }
        }
        val portBytes = readExactBytes(clientIn, 2)
        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)

        if (cmd != 0x01) {
            clientOut.write(socks5Reply(0x07))
            clientOut.flush()
            return
        }

        val targetSocket = try {
            Socket().apply {
                soTimeout = SOCKET_TIMEOUT_MILLIS
                connect(InetSocketAddress(host, port), 10_000)
            }
        } catch (_: Exception) {
            clientOut.write(socks5Reply(0x05))
            clientOut.flush()
            return
        }

        activeSockets.add(targetSocket)
        try {
            clientOut.write(socks5Reply(0x00))
            clientOut.flush()
            relayBidirectional(client, targetSocket, clientIp)
        } finally {
            closeQuietly(targetSocket)
            activeSockets.remove(targetSocket)
        }
    }

    private fun socks5Reply(rep: Int): ByteArray =
        byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0)

    /** HTTPS tunneling through HTTP CONNECT (supports IPv4, domains, and bracketed IPv6 literals). */
    private suspend fun handleConnect(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        targetUri: String,
        clientIp: String,
    ) {
        val colonIdx = targetUri.lastIndexOf(':')
        val rawHost = if (colonIdx > 0) targetUri.substring(0, colonIdx) else targetUri
        val host = rawHost.removeSurrounding("[", "]")
        val port = if (colonIdx > 0) targetUri.substring(colonIdx + 1).toIntOrNull() ?: 443 else 443

        while (true) {
            val line = readLine(clientIn) ?: break
            if (line.isEmpty() || line == "\r") break
        }

        val targetSocket = try {
            Socket().apply {
                soTimeout = SOCKET_TIMEOUT_MILLIS
                connect(InetSocketAddress(host, port), 10_000)
            }
        } catch (_: Exception) {
            clientOut.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
            clientOut.flush()
            return
        }

        activeSockets.add(targetSocket)
        try {
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            clientOut.flush()
            relayBidirectional(client, targetSocket, clientIp)
        } finally {
            closeQuietly(targetSocket)
            activeSockets.remove(targetSocket)
        }
    }

    /** Plain HTTP proxy forwarding */
    private suspend fun handlePlainHttp(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        initialLine: String,
        targetUri: String,
        clientIp: String,
    ) {
        var host = ""
        var port = 80
        val headers = mutableListOf<String>()

        if (targetUri.startsWith("http://", ignoreCase = true)) {
            val noScheme = targetUri.substring(7)
            val hostPart = noScheme.substringBefore("/")
            val parsed = parseHostPort(hostPart, 80)
            host = parsed.first
            port = parsed.second
        }

        while (true) {
            val line = readLine(clientIn) ?: break
            if (line.isEmpty() || line == "\r") break
            if (host.isEmpty() && line.startsWith("Host:", ignoreCase = true)) {
                val hostHeader = line.substringAfter(":").trim()
                val parsed = parseHostPort(hostHeader, 80)
                host = parsed.first
                port = parsed.second
            }
            if (!line.startsWith("Proxy-Connection:", ignoreCase = true)) {
                headers.add(line)
            }
        }

        if (host.isEmpty()) return

        val targetSocket = try {
            Socket().apply {
                soTimeout = SOCKET_TIMEOUT_MILLIS
                connect(InetSocketAddress(host, port), 10_000)
            }
        } catch (_: Exception) {
            clientOut.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
            clientOut.flush()
            return
        }

        activeSockets.add(targetSocket)
        try {
            val targetOut = targetSocket.getOutputStream()
            val rewrittenPath = if (targetUri.startsWith("http://", ignoreCase = true)) {
                val path = targetUri.substring(7).substringAfter("/", "/")
                if (path.startsWith("/")) path else "/$path"
            } else {
                targetUri
            }

            val requestBuilder = StringBuilder()
            requestBuilder.append(initialLine.substringBefore(" ")).append(" ").append(rewrittenPath).append(" HTTP/1.1\r\n")
            for (header in headers) {
                requestBuilder.append(header).append("\r\n")
            }
            requestBuilder.append("Connection: close\r\n\r\n")

            val headerBytes = requestBuilder.toString().toByteArray()
            targetOut.write(headerBytes)
            targetOut.flush()
            recordBytes(clientIp, headerBytes.size.toLong())

            relayBidirectional(client, targetSocket, clientIp)
        } finally {
            closeQuietly(targetSocket)
            activeSockets.remove(targetSocket)
        }
    }

    private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
        return if (authority.startsWith("[")) {
            val endBracket = authority.indexOf(']')
            if (endBracket != -1) {
                val host = authority.substring(1, endBracket)
                val rest = authority.substring(endBracket + 1)
                val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: defaultPort else defaultPort
                host to port
            } else {
                authority to defaultPort
            }
        } else if (":" in authority) {
            authority.substringBefore(":") to (authority.substringAfter(":").toIntOrNull() ?: defaultPort)
        } else {
            authority to defaultPort
        }
    }

    private suspend fun relayBidirectional(client: Socket, target: Socket, clientIp: String) = coroutineScope {
        val up = launch {
            pipe(
                input = client.getInputStream(),
                output = target.getOutputStream(),
                clientIp = clientIp,
                peerSocket = client,
                halfCloseTarget = target,
                limitLookup = null,
            )
        }
        val down = launch {
            pipe(
                input = target.getInputStream(),
                output = client.getOutputStream(),
                clientIp = clientIp,
                peerSocket = target,
                halfCloseTarget = client,
                limitLookup = { speedLimitsMbps[clientIp] },
            )
        }
        joinAll(up, down)
    }

    private suspend fun pipe(
        input: InputStream,
        output: OutputStream,
        clientIp: String,
        peerSocket: Socket,
        halfCloseTarget: Socket,
        limitLookup: (() -> Int?)?,
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        var windowStartNs = System.nanoTime()
        var bytesInWindow = 0L

        try {
            while (running.get() && clientIp !in blockedIps) {
                val read = input.read(buffer)
                if (read <= 0) {
                    runCatching { halfCloseTarget.shutdownOutput() }
                    break
                }
                recordBytes(clientIp, read.toLong())
                output.write(buffer, 0, read)
                output.flush()

                val mbps = limitLookup?.invoke()
                if (mbps != null && mbps > 0) {
                    val sliceBytes = ((mbps * 125_000L) / 10L).coerceAtLeast(1024L)
                    bytesInWindow += read
                    if (bytesInWindow >= sliceBytes) {
                        val elapsedMs = (System.nanoTime() - windowStartNs) / 1_000_000L
                        if (elapsedMs < 100L) {
                            delay(100L - elapsedMs)
                        }
                        windowStartNs = System.nanoTime()
                        bytesInWindow = 0L
                    }
                }
            }
        } catch (_: Exception) {
            closeQuietly(peerSocket)
            closeQuietly(halfCloseTarget)
        }
    }

    private fun recordBytes(clientIp: String, count: Long) {
        _totalBytes.addAndGet(count)
        clientBytes.computeIfAbsent(clientIp) { AtomicLong(0L) }.addAndGet(count)
        recentClients[clientIp] = System.currentTimeMillis()
    }

    private fun servePacFile(clientOut: OutputStream) {
        val boundPort = actualPort
        val pacContent = """
            function FindProxyForURL(url, host) {
                return "PROXY 192.168.49.1:$boundPort; DIRECT";
            }
        """.trimIndent()

        val response = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/x-ns-proxy-autoconfig\r\n" +
            "Content-Length: ${pacContent.toByteArray().size}\r\n" +
            "Connection: close\r\n\r\n" +
            pacContent

        clientOut.write(response.toByteArray())
        clientOut.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sb.isNotEmpty()) sb.toString() else null
            }
            val c = b.toChar()
            if (c == '\n') break
            if (c != '\r') sb.append(c)
        }
        return sb.toString()
    }

    private fun readExactByte(input: InputStream): Int {
        val b = input.read()
        if (b == -1) throw EOFException("Unexpected end of stream")
        return b
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read == -1) throw EOFException("Unexpected end of stream")
            offset += read
        }
        return buf
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {}
    }

    private companion object {
        const val SOCKS5_VERSION = 0x05
    }
}
