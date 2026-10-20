package com.jaingopal.airbridge

import android.content.ContentValues
import android.content.Context
import android.os.ParcelFileDescriptor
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
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Locale

/**
 * Moves ONE file over TCP, in either direction. ENCRYPTED (PROTOCOL.md v2, section 8).
 *
 * The phone is always the TCP server (it hosts the Wi-Fi network); the Mac connects.
 * Whether the phone sends or receives depends on [Expected.weAreSender].
 *
 * Frame format:
 *   [4 bytes length N, big-endian][N bytes = AES-256-GCM( [1 byte type][body] ) || 16-byte tag]
 *   The 4 length bytes are the AAD. The nonce is a per-direction frame counter (never sent).
 *
 *   0x01 AUTH    body = session_id as 16 raw bytes (the Mac sends first, the phone answers)
 *   0x02 DATA    body = file bytes (up to 64 KiB)
 *   0x03 END     body = total file size (8 bytes big-endian) || SHA-256 of the file (32 bytes)
 *   0x04 RESULT  body = 1 byte: 0 ok, 1 size mismatch, 2 could not write, 3 hash mismatch
 *   0x05 ABORT   body = optional UTF-8 reason
 *
 * The phone keeps accepting connections until one authenticates or 60 s have passed, so a stranger
 * who reaches the port cannot end the session by connecting first.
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
        val sessionId: String,
        val weAreSender: Boolean,
        val files: List<OfferFile>,                       // names and sizes from the OFFER
        val sourceFds: List<ParcelFileDescriptor>?,       // only when sending: same order, already open
        val keys: AirBridgeCrypto.SessionKeys
    ) {
        val totalSize: Long get() = files.sumOf { it.size }
    }

    private class TransferException(message: String) : Exception(message)

    /** An authenticated connection with its own frame coder (counters start at 0 per connection). */
    private class Link(
        val socket: Socket,
        val input: DataInputStream,
        val output: DataOutputStream,
        val coder: AirBridgeCrypto.FrameCoder
    )

    companion object {
        private const val TYPE_AUTH = 0x01
        private const val TYPE_DATA = 0x02
        private const val TYPE_END = 0x03
        private const val TYPE_RESULT = 0x04
        private const val TYPE_ABORT = 0x05

        private const val RESULT_OK = 0
        private const val RESULT_SIZE_MISMATCH = 1
        private const val RESULT_WRITE_ERROR = 2
        private const val RESULT_HASH_MISMATCH = 3

        private const val CHUNK_SIZE = 64 * 1024
        // length field = 1 (type) + up to 64 KiB (data) + 16 (GCM tag)
        private const val MAX_FRAME = CHUNK_SIZE + 1 + AirBridgeCrypto.TAG_BYTES
        private const val MIN_FRAME = 1 + AirBridgeCrypto.TAG_BYTES
        private const val BUFFER = 256 * 1024

        private const val ACCEPT_TIMEOUT_MS = 60_000L    // how long we wait for the Mac to authenticate
        private const val AUTH_TIMEOUT_MS = 5_000L       // how long one connection may take to send AUTH
        private const val IDLE_TIMEOUT_MS = 20_000       // PROTOCOL.md section 10
    }

    @Volatile private var generation = 0
    private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var activeLink: Link? = null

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
        activeLink = null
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
            onLog("TCP: waiting for the Mac on port ${server.localPort}...")
            val link = acceptAuthenticated(server, exp)
            activeLink = link
            onLog("TCP: Mac authenticated from ${link.socket.inetAddress.hostAddress}")

            message = if (exp.weAreSender) sendFiles(exp, link) else receiveFiles(exp, link)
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

    /**
     * Keeps accepting connections until one sends a valid AUTH, or [ACCEPT_TIMEOUT_MS] have passed.
     * A connection that fails (no key, wrong session id, bad frame, too slow) is closed and ignored.
     * Throws SocketTimeoutException when the time is up.
     */
    private fun acceptAuthenticated(server: ServerSocket, exp: Expected): Link {
        val sessionBytes = sessionBytes(exp.sessionId)
        val deadline = System.currentTimeMillis() + ACCEPT_TIMEOUT_MS

        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw SocketTimeoutException("No authenticated connection in time")
            server.soTimeout = remaining.toInt()
            val candidate = server.accept()      // throws SocketTimeoutException at the deadline
            client = candidate

            try {
                candidate.tcpNoDelay = true
                candidate.soTimeout = minOf(AUTH_TIMEOUT_MS, maxOf(remaining, 1L)).toInt()
                try {
                    candidate.receiveBufferSize = BUFFER
                    candidate.sendBufferSize = BUFFER
                } catch (_: Exception) {
                }

                val input = DataInputStream(BufferedInputStream(candidate.getInputStream(), BUFFER))
                val output = DataOutputStream(BufferedOutputStream(candidate.getOutputStream(), BUFFER))
                // A NEW coder for every connection: counters must start at 0.
                val coder = AirBridgeCrypto.FrameCoder(
                    sendKey = exp.keys.dataPhoneToMac,
                    recvKey = exp.keys.dataMacToPhone
                )

                // The Mac sends AUTH first. It must decrypt AND carry our session id.
                val (type, body) = readFrame(input, coder)
                if (type != TYPE_AUTH || !body.contentEquals(sessionBytes)) {
                    throw TransferException("wrong AUTH")
                }
                writeFrame(output, coder, TYPE_AUTH, sessionBytes)
                output.flush()

                candidate.soTimeout = IDLE_TIMEOUT_MS
                return Link(candidate, input, output, coder)
            } catch (e: Exception) {
                onLog("TCP: ignored a connection that did not authenticate (${e.javaClass.simpleName})")
                try { candidate.close() } catch (_: Exception) {}
                client = null
            }
        }
    }

    // ------------------------------------------------------------------ phone SENDS

    private fun sendFiles(exp: Expected, link: Link): String {
        val fds = exp.sourceFds?.takeIf { it.size == exp.files.size }
            ?: throw TransferException("No files were selected on the phone")
        val output = link.output
        val coder = link.coder
        val meter = Meter(exp.totalSize)
        val buffer = ByteArray(CHUNK_SIZE)
        var sent = 0L

        exp.files.forEachIndexed { i, file ->
            val digest = MessageDigest.getInstance("SHA-256")
            var fileTotal = 0L
            ParcelFileDescriptor.AutoCloseInputStream(fds[i]).use { stream ->
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buffer, 0, n)
                    writeFrame(output, coder, TYPE_DATA, buffer, 0, n)
                    fileTotal += n
                    sent += n
                    meter.update(sent)
                }
            }
            if (fileTotal != file.size) {
                try {
                    writeFrame(output, coder, TYPE_ABORT, "file size changed".toByteArray())
                    output.flush()
                } catch (_: Exception) {}
                throw TransferException("\"${file.name}\" changed while sending: read $fileTotal bytes, expected ${file.size}")
            }
            // END = this file's size (8 bytes) || its SHA-256 (32 bytes)
            writeFrame(output, coder, TYPE_END, ByteBuffer.allocate(40).putLong(fileTotal).put(digest.digest()).array())
        }
        output.flush()
        val summary = meter.finish(sent)

        val (type, body) = readFrame(link.input, coder)
        if (type != TYPE_RESULT || body.isEmpty()) throw TransferException("The Mac sent no result")
        return when (body[0].toInt()) {
            RESULT_OK -> "Sent ${exp.files.size} file(s): $summary"
            RESULT_SIZE_MISMATCH -> throw TransferException("The Mac's size check failed")
            RESULT_HASH_MISMATCH -> throw TransferException("The Mac's integrity check (SHA-256) failed")
            else -> throw TransferException("The Mac could not save a file")
        }
    }

    // ------------------------------------------------------------------ phone RECEIVES

    private fun receiveFiles(exp: Expected, link: Link): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw TransferException("Receiving files needs Android 10 or newer")
        }
        val meter = Meter(exp.totalSize)
        var received = 0L
        for (file in exp.files) {
            received += receiveOne(link, file, meter, received)
        }
        writeFrame(link.output, link.coder, TYPE_RESULT, byteArrayOf(RESULT_OK.toByte()))
        link.output.flush()
        return "Received ${exp.files.size} file(s) into Downloads/AirBridge: ${meter.finish(received)}"
    }

    /** ONE file: DATA frames until END, then the size and SHA-256 checks. Returns the bytes received. */
    private fun receiveOne(link: Link, file: OfferFile, meter: Meter, base: Long): Long {
        val input = link.input
        val output = link.output
        val coder = link.coder
        val resolver = context.contentResolver
        val name = sanitizeFileName(file.name)

        // MediaStore renames the file ("name (1).ext") if it already exists, so nothing is overwritten.
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, guessMime(name))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AirBridge")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw TransferException("Could not create \"$name\" in Downloads")

        var success = false
        try {
            val raw = resolver.openOutputStream(uri) ?: throw TransferException("Could not open the file for writing")
            val digest = MessageDigest.getInstance("SHA-256")
            var got = 0L
            var endSize = -1L
            var endHash: ByteArray? = null

            BufferedOutputStream(raw, BUFFER).use { out ->
                while (true) {
                    val (type, body) = readFrame(input, coder)
                    when (type) {
                        TYPE_DATA -> {
                            got += body.size
                            if (got > file.size) throw TransferException("The Mac sent more data than it offered for \"$name\"")
                            out.write(body)
                            digest.update(body)
                            meter.update(base + got)
                        }
                        TYPE_END -> {
                            if (body.size != 40) throw TransferException("Bad END frame (${body.size} bytes)")
                            endSize = ByteBuffer.wrap(body, 0, 8).long
                            endHash = body.copyOfRange(8, 40)
                            break
                        }
                        TYPE_ABORT -> throw TransferException("The Mac aborted: ${String(body)}")
                        else -> throw TransferException("Unexpected frame type $type")
                    }
                }
            }

            if (got != file.size || endSize != got) {
                writeFrame(output, coder, TYPE_RESULT, byteArrayOf(RESULT_SIZE_MISMATCH.toByte()))
                output.flush()
                throw TransferException("Size check failed on \"$name\": received $got bytes, expected ${file.size}")
            }
            val expectedHash = endHash
            if (expectedHash == null || !MessageDigest.isEqual(digest.digest(), expectedHash)) {
                writeFrame(output, coder, TYPE_RESULT, byteArrayOf(RESULT_HASH_MISMATCH.toByte()))
                output.flush()
                throw TransferException("Integrity check failed on \"$name\"")
            }

            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            success = true
            return got
        } catch (e: java.io.IOException) {
            if (e !is SocketTimeoutException && e !is EOFException) {
                try {
                    writeFrame(output, coder, TYPE_RESULT, byteArrayOf(RESULT_WRITE_ERROR.toByte()))
                    output.flush()
                } catch (_: Exception) {}
            }
            throw e
        } finally {
            if (!success) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}   // never keep a partial file
            }
        }
    }

    // ------------------------------------------------------------------ frames (encrypted)

    private fun writeFrame(
        out: DataOutputStream, coder: AirBridgeCrypto.FrameCoder, type: Int,
        body: ByteArray, off: Int = 0, len: Int = body.size
    ) {
        val plain = ByteArray(1 + len)
        plain[0] = type.toByte()
        System.arraycopy(body, off, plain, 1, len)
        synchronized(out) {
            val lengthBytes = ByteBuffer.allocate(4).putInt(plain.size + AirBridgeCrypto.TAG_BYTES).array()
            val sealed = coder.seal(plain, lengthBytes)
            out.write(lengthBytes)
            out.write(sealed)
        }
    }

    private fun readFrame(input: DataInputStream, coder: AirBridgeCrypto.FrameCoder): Pair<Int, ByteArray> {
        val t0 = System.nanoTime()
        val lengthBytes = ByteArray(4)
        input.readFully(lengthBytes)
        val waitedMs = (System.nanoTime() - t0) / 1_000_000
        if (waitedMs > 1500) onLog("TCP: waited ${waitedMs} ms for the next frame")
        val length = ByteBuffer.wrap(lengthBytes).int
        if (length < MIN_FRAME || length > MAX_FRAME) throw TransferException("Bad frame length $length")

        val sealed = ByteArray(length)
        input.readFully(sealed)

        val plain = try {
            coder.open(sealed, lengthBytes)
        } catch (e: GeneralSecurityException) {          // includes AEADBadTagException
            throw TransferException("A frame failed authentication")
        }
        return Pair(plain[0].toInt() and 0xFF, plain.copyOfRange(1, plain.size))
    }

    private fun sessionBytes(hex: String): ByteArray {
        val bytes = try {
            AirBridgeCrypto.hexToBytes(hex)
        } catch (e: Exception) {
            throw TransferException("Bad session id")
        }
        if (bytes.size != 16) throw TransferException("Bad session id")
        return bytes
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
        private var lastDone = 0L
        private var smoothed = 0.0

        fun update(done: Long) {
            val now = System.nanoTime()
            if (now - lastReport < 250_000_000L) return
            val since = if (lastReport == 0L) start else lastReport
            val dt = (now - since) / 1e9
            val instant = if (dt > 0) (done - lastDone) / dt else 0.0
            smoothed = if (smoothed == 0.0) instant else smoothed * 0.7 + instant * 0.3
            lastReport = now
            lastDone = done
            onProgress(done, total, smoothed)          // current speed, not the average
        }

        fun finish(done: Long): String {
            val now = System.nanoTime()
            val seconds = (now - start) / 1e9
            val avg = if (seconds > 0) done / seconds else 0.0
            onProgress(done, total, smoothed)
            return String.format(
                Locale.US, "%.1f MB in %.1f s = %.1f MB/s average (%.0f Mbit/s)",
                done / 1e6, seconds, avg / 1e6, avg * 8 / 1e6
            )
        }
    }

    fun abort(reason: String, done: () -> Unit = {}) {
    val link = activeLink
    generation++                              // the worker's own onFinished must not fire
    if (link == null) { closeQuietly(); done(); return }

    Thread {
        // If the write blocks (Mac not reading), closing the socket after 1.5 s unblocks it.
        val watchdog = Thread {
            try { Thread.sleep(1500); closeQuietly() } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; start() }
        try {
            synchronized(link.output) {
                writeFrame(link.output, link.coder, TYPE_ABORT, reason.toByteArray())
                link.output.flush()
            }
        } catch (_: Exception) {
        }
        watchdog.interrupt()
        try { Thread.sleep(300) } catch (_: InterruptedException) {}   // let the frame leave before the network goes
        closeQuietly()
        done()
    }.apply { isDaemon = true }.start()
}
}
