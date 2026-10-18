package com.jaingopal.airbridge

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Step 8: moves ONE file over TCP, in either direction. UNENCRYPTED for now.
 *
 * The phone is always the TCP server (it hosts the Wi-Fi network); the Mac connects.
 * Whether the phone sends or receives depends on [Expected.weAreSender].
 *
 * Frame format (PROTOCOL.md section 8; encryption will wrap the part after the length later):
 *   [4 bytes length N, big-endian][1 byte type][N-1 bytes body]
 *
 *   0x01 AUTH    body = session_id as 16 raw bytes (both sides send it first)
 *   0x02 DATA    body = file bytes (up to 64 KiB)
 *   0x03 END     body = total file size, 8 bytes big-endian (the SHA-256 hash is added in step 10)
 *   0x04 RESULT  body = 1 byte: 0 ok, 1 size check failed, 2 could not write
 *   0x05 ABORT   body = optional UTF-8 reason
 *
 * Usage:
 *   val port = fileTransfer.start(Expected(...))   // returns the port to tell the Mac, or -1
 *   ... when finished, onFinished() is called exactly once ...
 *   fileTransfer.stop()                             // cancels anything still running
 *
 * Callbacks arrive on a background thread.
 */
class FileTransfer(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onProgress: (done: Long, total: Long, bytesPerSecond: Double) -> Unit,
    private val onFinished: (sessionId: String, success: Boolean, message: String) -> Unit
) {
    class Expected(
        val sessionId: String,          // 32 hex characters
        val weAreSender: Boolean,
        val fileName: String,           // name from the OFFER
        val fileSize: Long,             // size from the OFFER, used for the size check
        val sourceUri: Uri?             // only needed when sending
    )

    private class TransferException(message: String) : Exception(message)

    companion object {
        private const val TYPE_AUTH = 0x01
        private const val TYPE_DATA = 0x02
        private const val TYPE_END = 0x03
        private const val TYPE_RESULT = 0x04
        private const val TYPE_ABORT = 0x05

        private const val RESULT_OK = 0
        private const val RESULT_SIZE_MISMATCH = 1
        private const val RESULT_WRITE_ERROR = 2

        private const val CHUNK_SIZE = 64 * 1024
        private const val MAX_FRAME = CHUNK_SIZE + 1 + 64
        private const val BUFFER = 256 * 1024

        private const val ACCEPT_TIMEOUT_MS = 60_000     // how long we wait for the Mac to connect
        private const val IDLE_TIMEOUT_MS = 20_000       // PROTOCOL.md section 10
    }

    @Volatile private var generation = 0
    private var server: ServerSocket? = null
    private var client: Socket? = null

    // ------------------------------------------------------------------ start / stop

    /** Opens a listening port and waits (in the background) for the Mac. Returns the port, or -1. */
    fun start(expected: Expected): Int {
        stop()
        val gen = ++generation
        val s = try {
            ServerSocket(0)     // 0 = any free port. Listens on all interfaces, so it works before the hotspot exists.
        } catch (e: Exception) {
            onLog("TCP: could not open a port: ${e.message}")
            return -1
        }
        server = s
        Thread { run(gen, s, expected) }.apply { isDaemon = true }.start()
        return s.localPort
    }

    /** Cancels anything still running. The pending onFinished is NOT called. */
    fun stop() {
        generation++
        closeQuietly()
    }

    private fun closeQuietly() {
        try { client?.close() } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        client = null
        server = null
    }

    private fun finish(gen: Int, sessionId: String, ok: Boolean, message: String) {
        if (gen != generation) return           // stop() or a newer start() replaced us
        closeQuietly()
        onFinished(sessionId, ok, message)
    }

    // ------------------------------------------------------------------ the worker

    private fun run(gen: Int, server: ServerSocket, exp: Expected) {
        var ok = false
        var message = "Transfer failed"
        try {
            server.soTimeout = ACCEPT_TIMEOUT_MS
            onLog("TCP: waiting for the Mac on port ${server.localPort}...")
            val sock = server.accept()
            client = sock
            sock.tcpNoDelay = true
            sock.soTimeout = IDLE_TIMEOUT_MS
            try {
                sock.receiveBufferSize = BUFFER
                sock.sendBufferSize = BUFFER
            } catch (_: Exception) {
            }
            onLog("TCP: Mac connected from ${sock.inetAddress.hostAddress}")

            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), BUFFER))
            val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), BUFFER))

            // Handshake: the Mac sends AUTH first, we check the session id and answer with ours.
            val sessionBytes = sessionBytes(exp.sessionId)
            val (type, body) = readFrame(input)
            if (type != TYPE_AUTH || !body.contentEquals(sessionBytes)) {
                throw TransferException("The Mac sent a wrong session id")
            }
            writeFrame(output, TYPE_AUTH, sessionBytes)
            output.flush()

            message = if (exp.weAreSender) sendFile(exp, input, output) else receiveFile(exp, input, output)
            ok = true
        } catch (e: SocketTimeoutException) {
            message = "Timed out: nothing from the Mac for too long"
        } catch (e: EOFException) {
            message = "The Mac closed the connection"
        } catch (e: TransferException) {
            message = e.message ?: "Transfer failed"
        } catch (e: Exception) {
            message = "Transfer error: ${e.message}"
        }
        finish(gen, exp.sessionId, ok, message)
    }

    // ------------------------------------------------------------------ phone SENDS

    private fun sendFile(exp: Expected, input: DataInputStream, output: DataOutputStream): String {
        val uri = exp.sourceUri ?: throw TransferException("No file was selected on the phone")
        val source = context.contentResolver.openInputStream(uri)
            ?: throw TransferException("Could not open the selected file")

        val meter = Meter(exp.fileSize)
        val buffer = ByteArray(CHUNK_SIZE)
        var total = 0L

        source.use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                writeFrame(output, TYPE_DATA, buffer, 0, n)
                total += n
                meter.update(total)
            }
        }

        if (total != exp.fileSize) {
            try {
                writeFrame(output, TYPE_ABORT, "file size changed".toByteArray())
                output.flush()
            } catch (_: Exception) {
            }
            throw TransferException("The file changed while sending: read $total bytes, expected ${exp.fileSize}")
        }

        writeFrame(output, TYPE_END, ByteBuffer.allocate(8).putLong(total).array())
        output.flush()
        val summary = meter.finish(total)

        // The Mac checks the size and tells us the result.
        val (type, body) = readFrame(input)
        if (type != TYPE_RESULT || body.isEmpty()) throw TransferException("The Mac sent no result")
        return when (body[0].toInt()) {
            RESULT_OK -> "Sent \"${exp.fileName}\": $summary"
            RESULT_SIZE_MISMATCH -> throw TransferException("The Mac's size check failed")
            else -> throw TransferException("The Mac could not save the file")
        }
    }

    // ------------------------------------------------------------------ phone RECEIVES

    private fun receiveFile(exp: Expected, input: DataInputStream, output: DataOutputStream): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw TransferException("Receiving files needs Android 10 or newer")
        }
        val resolver = context.contentResolver
        val name = sanitizeFileName(exp.fileName)

        // MediaStore puts the file in Downloads/AirBridge, and renames it ("name (1).ext") if it already exists.
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, guessMime(name))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AirBridge")
            put(MediaStore.Downloads.IS_PENDING, 1)     // hidden from other apps until it is complete
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw TransferException("Could not create the file in Downloads")

        var success = false
        try {
            val raw = resolver.openOutputStream(uri)
                ?: throw TransferException("Could not open the file for writing")
            val meter = Meter(exp.fileSize)
            var received = 0L
            var endCount = -1L

            BufferedOutputStream(raw, BUFFER).use { file ->
                while (true) {
                    val (type, body) = readFrame(input)
                    when (type) {
                        TYPE_DATA -> {
                            received += body.size
                            if (received > exp.fileSize) throw TransferException("The Mac sent more data than it offered")
                            file.write(body)
                            meter.update(received)
                        }
                        TYPE_END -> {
                            endCount = if (body.size >= 8) ByteBuffer.wrap(body).long else -1L
                            break
                        }
                        TYPE_ABORT -> throw TransferException("The Mac aborted: ${String(body)}")
                        else -> throw TransferException("Unexpected frame type $type")
                    }
                }
            }

            // Size check: what arrived must match the OFFER, and the Mac's own count.
            if (received != exp.fileSize || endCount != received) {
                writeFrame(output, TYPE_RESULT, byteArrayOf(RESULT_SIZE_MISMATCH.toByte()))
                output.flush()
                throw TransferException("Size check failed: received $received bytes, expected ${exp.fileSize}")
            }

            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            success = true

            writeFrame(output, TYPE_RESULT, byteArrayOf(RESULT_OK.toByte()))
            output.flush()
            return "Received \"$name\" into Downloads/AirBridge: ${meter.finish(received)}"
        } catch (e: java.io.IOException) {
            if (e !is SocketTimeoutException && e !is EOFException) {
                // Probably the disk or the file, not the network: tell the Mac.
                try {
                    writeFrame(output, TYPE_RESULT, byteArrayOf(RESULT_WRITE_ERROR.toByte()))
                    output.flush()
                } catch (_: Exception) {
                }
            }
            throw e
        } finally {
            if (!success) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}   // never keep a partial file
            }
        }
    }

    // ------------------------------------------------------------------ frames

    private fun writeFrame(out: DataOutputStream, type: Int, body: ByteArray, off: Int = 0, len: Int = body.size) {
        out.writeInt(1 + len)
        out.writeByte(type)
        out.write(body, off, len)
    }

    private fun readFrame(input: DataInputStream): Pair<Int, ByteArray> {
        val length = input.readInt()
        if (length < 1 || length > MAX_FRAME) throw TransferException("Bad frame length $length")
        val type = input.readUnsignedByte()
        val body = ByteArray(length - 1)
        input.readFully(body)
        return Pair(type, body)
    }

    private fun sessionBytes(hex: String): ByteArray {
        if (hex.length != 32) throw TransferException("Bad session id")
        return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    // ------------------------------------------------------------------ helpers

    /** Strips folders, control characters and leading dots (PROTOCOL.md section 9.5). */
    private fun sanitizeFileName(name: String): String {
        val cleaned = name.substringAfterLast('/').substringAfterLast('\\')
            .filter { !it.isISOControl() }
            .trim()
            .trimStart('.')
            .take(120)
        return if (cleaned.isEmpty()) "file" else cleaned
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    /** Reports progress at most 4 times a second and works out the speed. */
    private inner class Meter(private val total: Long) {
        private val start = System.nanoTime()
        private var lastReport = 0L

        fun update(done: Long) {
            val now = System.nanoTime()
            if (now - lastReport < 250_000_000L) return
            lastReport = now
            onProgress(done, total, rate(done, now))
        }

        fun finish(done: Long): String {
            val now = System.nanoTime()
            val r = rate(done, now)
            onProgress(done, total, r)
            val seconds = (now - start) / 1e9
            return String.format(
                Locale.US, "%.1f MB in %.1f s = %.1f MB/s (%.0f Mbit/s)",
                done / 1e6, seconds, r / 1e6, r * 8 / 1e6
            )
        }

        private fun rate(done: Long, now: Long): Double {
            val seconds = (now - start) / 1e9
            return if (seconds > 0) done / seconds else 0.0
        }
    }
}