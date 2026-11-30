package com.mowazze3.data.proxy

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MowazzeProxyServerTest {

    @Test
    fun `server starts and serves PAC auto config`() {
        val server = MowazzeProxyServer(port = 0)
        val port = server.start()
        assertTrue(port > 0)

        try {
            Socket("127.0.0.1", port).use { socket ->
                val writer = OutputStreamWriter(socket.getOutputStream())
                writer.write("GET /proxy.pac HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                writer.flush()

                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val statusLine = reader.readLine()
                assertEquals("HTTP/1.1 200 OK", statusLine)

                val response = StringBuilder()
                var line = reader.readLine()
                while (line != null) {
                    response.append(line).append("\n")
                    line = reader.readLine()
                }

                assertTrue(response.contains("FindProxyForURL"))
                assertTrue(response.contains("PROXY 192.168.49.1:$port"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `stop terminates the server cleanly`() {
        val server = MowazzeProxyServer(port = 0)
        val port = server.start()
        assertTrue(port > 0)
        server.stop()

        val newPort = server.start()
        assertTrue(newPort > 0)
        server.stop()
    }

    @Test
    fun `socks5 handshake tunnels tcp traffic and records per-client usage`() {
        val echoServer = ServerSocket(0)
        val echoThread = thread {
            runCatching {
                echoServer.accept().use { client ->
                    val data = client.getInputStream().readNBytes(5)
                    client.getOutputStream().write(data)
                    client.getOutputStream().flush()
                }
            }
        }

        val proxy = MowazzeProxyServer(port = 0)
        val proxyPort = proxy.start()

        try {
            Socket("127.0.0.1", proxyPort).use { sock ->
                sock.soTimeout = 3_000
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()

                // Greeting: VER=5, NMETHODS=1, METHOD=0 (No Auth)
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val greetingReply = inp.readNBytes(2)
                assertEquals(0x05.toByte(), greetingReply[0])
                assertEquals(0x00.toByte(), greetingReply[1])

                // Request: VER=5, CMD=1 (CONNECT), RSV=0, ATYP=1 (IPv4 127.0.0.1), PORT=echoServer.localPort
                val targetPort = echoServer.localPort
                out.write(
                    byteArrayOf(
                        0x05, 0x01, 0x00, 0x01,
                        127, 0, 0, 1,
                        ((targetPort ushr 8) and 0xFF).toByte(),
                        (targetPort and 0xFF).toByte(),
                    ),
                )
                out.flush()
                val reqReply = inp.readNBytes(10)
                assertEquals(0x05.toByte(), reqReply[0])
                assertEquals(0x00.toByte(), reqReply[1])

                out.write("HELLO".toByteArray())
                out.flush()
                val echoed = String(inp.readNBytes(5))
                assertEquals("HELLO", echoed)
            }

            assertTrue((proxy.clientUsageSnapshot()["127.0.0.1"] ?: 0L) >= 10L)
        } finally {
            proxy.stop()
            echoServer.close()
            echoThread.join(1_000)
        }
    }

    @Test
    fun `blocked IP is disconnected immediately`() {
        val proxy = MowazzeProxyServer(port = 0)
        proxy.blockedIps = setOf("127.0.0.1")
        val port = proxy.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val writer = OutputStreamWriter(socket.getOutputStream())
                runCatching {
                    writer.write("GET /proxy.pac HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                    writer.flush()
                }
                val read = socket.getInputStream().read()
                assertEquals(-1, read)
            }
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun `max clients zero rejects proxied http request with 403`() {
        val proxy = MowazzeProxyServer(port = 0)
        proxy.maxClients = 0
        val port = proxy.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val writer = OutputStreamWriter(socket.getOutputStream())
                writer.write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                writer.flush()

                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val statusLine = reader.readLine()
                assertEquals("HTTP/1.1 403 Forbidden", statusLine)
            }
        } finally {
            proxy.stop()
        }
    }
}
