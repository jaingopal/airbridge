package com.jaingopal.airbridge

import java.net.ServerSocket
import java.net.Socket

/**
 * Test-only TCP server. Accepts one connection at a time, reads one message,
 * logs it, and replies "OK: got N bytes".
 */
class TcpTestServer(private val onLog: (String) -> Unit) {

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null

    fun start(port: Int) {
        if (running) return
        running = true
        Thread {
            try {
                val server = ServerSocket(port)   // listens on all interfaces
                serverSocket = server
                onLog("TCP server listening on port ${server.localPort}")
                while (running) {
                    val client = server.accept()  // blocks until the Mac connects
                    onLog("Client connected: ${client.inetAddress.hostAddress}")
                    handle(client)
                }
            } catch (e: Exception) {
                if (running) onLog("TCP server error: ${e.message}")
            } finally {
                running = false
                onLog("TCP server stopped")
            }
        }.start()
    }

    private fun handle(client: Socket) {
        try {
            client.use { socket ->
                val buffer = ByteArray(4096)
                val n = socket.getInputStream().read(buffer)
                if (n > 0) {
                    val text = String(buffer, 0, n, Charsets.UTF_8)
                    onLog("Received $n bytes: $text")
                    val out = socket.getOutputStream()
                    out.write("OK: got $n bytes".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        } catch (e: Exception) {
            onLog("Client error: ${e.message}")
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
    }
}