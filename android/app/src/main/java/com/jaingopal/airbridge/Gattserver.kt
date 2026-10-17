package com.jaingopal.airbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Test-only GATT server (the phone is the BLE peripheral).
 *
 *  - WRITE characteristic  ("Control In"):  the Mac writes messages here.
 *  - NOTIFY characteristic ("Control Out"): the phone pushes messages to the Mac here.
 *
 * Messages are JSON, split into chunks (PROTOCOL.md section 3.6).
 *
 * Flow: Mac connects -> subscribes -> Mac sends HELLO -> phone replies HELLO.
 * After that EITHER side can send an OFFER; the other side answers ACCEPT or REJECT.
 * State is kept PER CONNECTION, because several Macs could connect.
 *
 * @param onIncomingOffer  called when the Mac offers a file: show a prompt, then call respond().
 * @param onOfferCancelled called when an offer we are showing a prompt for goes away
 *                         (sender cancelled, timed out, or disconnected): dismiss the prompt.
 */
class GattServer(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onIncomingOffer: (sessionId: String, peerName: String, fileName: String, fileSize: Long) -> Unit,
    private val onOfferCancelled: () -> Unit
) {
    companion object {
        // Must match PROTOCOL.md and the Mac app exactly.
        val SERVICE_UUID: UUID = UUID.fromString("2404E667-EF4A-494D-9C62-45DE662E15DC")
        val WRITE_UUID: UUID = UUID.fromString("FC77AB21-A670-445B-A584-5F7B4687145D")   // Control In
        val NOTIFY_UUID: UUID = UUID.fromString("7A0783EE-0089-4B4D-889A-BBA43330B3E4")  // Control Out
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // true = force tiny 18-byte chunks (BLE worst case) so chunking is clearly exercised.
        const val FORCE_SMALL_CHUNKS = true

        const val MAX_MESSAGE = 4096

        // PROTOCOL.md section 10: the sender gives up after 30 s without an answer.
        const val OFFER_TIMEOUT_MS = 30_000L
        // Safety net for the receiver, in case the sender's cancel message never arrives.
        const val RECEIVER_EXPIRY_MS = 45_000L
    }

    private val handler = Handler(Looper.getMainLooper())

    // ---------------------------------------------------------------- per-connection state

    private class Reassembler {
        private val buf = ByteArrayOutputStream()
        private var msgId = -1
        private var lastAt = 0L
        private var chunks = 0

        /** Returns (message bytes, chunk count) once a whole message has arrived, else null. */
        fun feed(chunk: ByteArray): Pair<ByteArray, Int>? {
            if (chunk.size < 2) return null
            val flags = chunk[0].toInt() and 0xFF
            val id = chunk[1].toInt() and 0xFF
            val first = (flags and 0x01) != 0
            val last = (flags and 0x02) != 0
            val now = System.currentTimeMillis()

            if (first) {
                buf.reset(); msgId = id; chunks = 0
            } else if (msgId != id || now - lastAt > 3000) {
                reset()          // stray chunk or stalled message: throw it away
                return null
            }
            lastAt = now
            buf.write(chunk, 2, chunk.size - 2)
            chunks++
            if (buf.size() > GattServer.MAX_MESSAGE) { reset(); return null }
            if (last) {
                val out = buf.toByteArray()
                val n = chunks
                reset()
                return Pair(out, n)
            }
            return null
        }

        private fun reset() { buf.reset(); msgId = -1; chunks = 0 }
    }

    /** One file offer that is waiting for an answer. (After ACCEPT the real transfer will take over later.) */
    private class Session(
        val id: String,
        val weAreSender: Boolean,
        val fileName: String,
        val fileSize: Long
    )

    private class Conn(val device: BluetoothDevice) {
        var mtu = 23                      // BLE default until the Mac negotiates more
        var subscribed = false            // has the Mac turned on notifications?
        var gotHello = false              // has the Mac introduced itself?
        var peerName = "Mac"
        val reassembler = Reassembler()
        val queue = ArrayDeque<ByteArray>()   // chunks waiting to be notified
        var sending = false
        var nextMsgId = 0

        var session: Session? = null      // null = idle (READY)
        var timeout: Runnable? = null
    }

    private val conns = HashMap<String, Conn>()   // key = device address

    private fun conn(device: BluetoothDevice): Conn? =
        synchronized(conns) { conns[device.address] }

    // ---------------------------------------------------------------- server

    private var server: BluetoothGattServer? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var onReady: (() -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun start(ready: () -> Unit) {
        if (server != null) {
            onLog("GATT server already running")
            ready()
            return
        }
        onReady = ready
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val s = manager.openGattServer(context, callback)
        if (s == null) {
            onLog("Could not open GATT server (is Bluetooth on, permission granted?)")
            return
        }
        server = s

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val write = BluetoothGattCharacteristic(
            WRITE_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        val notify = BluetoothGattCharacteristic(
            NOTIFY_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        // The "subscribe" switch the Mac flips. Required for notifications to work.
        notify.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )

        service.addCharacteristic(write)
        service.addCharacteristic(notify)
        notifyChar = notify
        s.addService(service)
        onLog("Adding GATT service...")
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        handler.removeCallbacksAndMessages(null)
        try { server?.close() } catch (_: Exception) {}
        server = null
        notifyChar = null
        synchronized(conns) { conns.clear() }
        onLog("GATT server stopped")
    }

    // ---------------------------------------------------------------- callbacks

    private val callback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            onLog("GATT service added (status $status)")
            if (status == BluetoothGatt.GATT_SUCCESS) onReady?.invoke()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    synchronized(conns) { conns[device.address] = Conn(device) }
                    onLog("Mac connected: ${device.address}")
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val gone = synchronized(conns) { conns.remove(device.address) }
                    onLog("Mac disconnected: ${device.address}")
                    if (gone != null) {
                        synchronized(gone) {
                            val s = gone.session
                            cancelTimeout(gone)
                            gone.session = null
                            if (s != null && !s.weAreSender) onOfferCancelled()   // close the prompt
                            if (s != null) onLog("Offer \"${s.fileName}\" dropped because the Mac disconnected")
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            conn(device)?.mtu = mtu
            onLog("MTU with ${device.address} = $mtu bytes")
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (descriptor.uuid == CCCD_UUID) {
                // 0x01 0x00 = notifications ON, 0x00 0x00 = OFF
                val enabled = value != null && value.isNotEmpty() && (value[0].toInt() and 0x01) != 0
                conn(device)?.subscribed = enabled
                onLog("Mac ${if (enabled) "subscribed to" else "unsubscribed from"} notifications")
            }
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (characteristic.uuid == WRITE_UUID && !preparedWrite) {
                if (responseNeeded) {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                handleIncoming(device, value ?: ByteArray(0))
            } else if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            conn(device)?.let { onNotificationDone(it, status) }
        }
    }

    // ---------------------------------------------------------------- receiving

    private fun handleIncoming(device: BluetoothDevice, chunk: ByteArray) {
        val conn = conn(device) ?: return
        val (bytes, chunkCount) = conn.reassembler.feed(chunk) ?: return

        val text = String(bytes, Charsets.UTF_8)
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            onLog("RX bad message (${bytes.size} bytes): ${e.message}")
            return
        }

        when (json.optString("t")) {
            "hello" -> onHello(conn, json, bytes.size, chunkCount)
            "offer" -> onOffer(conn, json)
            "accept" -> onAccept(conn, json)
            "reject" -> onReject(conn, json)
            "error" -> onError(conn, json)
            else -> onLog("RX unknown message: $text")
        }
    }

    private fun onHello(conn: Conn, json: JSONObject, size: Int, chunkCount: Int) {
        conn.peerName = json.optString("name", "Mac")
        conn.gotHello = true
        onLog(
            "RX HELLO from ${conn.peerName} (${json.optString("platform")}), " +
                "device_id=${json.optString("device_id")}, pub=${json.optString("pub").take(16)}..., " +
                "$size bytes in $chunkCount chunk(s)"
        )
        sendHello(conn)       // the Mac spoke first, so we answer
    }

    /** The Mac offers us a file. */
    private fun onOffer(conn: Conn, json: JSONObject) {
        val sid = json.optString("session_id")
        val fileName = json.optString("file_name", "?").take(120)
        val size = json.optLong("file_size", 0)

        synchronized(conn) {
            if (!conn.gotHello) {
                sendError(conn, sid, "BAD_STATE", "Send HELLO first")
                return
            }
            if (conn.session != null) {
                onLog("RX OFFER while a session is active, answering BUSY")
                sendError(conn, sid, "BUSY", "A session is already active")
                return
            }
            conn.session = Session(sid, false, fileName, size)
            armTimeout(conn, sid, RECEIVER_EXPIRY_MS, weAreSender = false)
        }
        onLog("RX OFFER from ${conn.peerName}: \"$fileName\" ($size bytes)")
        onIncomingOffer(sid, conn.peerName, fileName, size)
    }

    fun send_hotspot_info(info: Hotspot.Info) {
        // 1. Find the connected Mac
        val conn = synchronized(conns) { conns.values.firstOrNull { it.subscribed && it.gotHello } }
        if (conn == null) {
            onLog("Can't send hotspot info: no Mac is connected and ready")
            return
        }

        synchronized(conn) {
            onLog("TX HOTSPOT INFO to ${conn.peerName}. SSID: ${info.ssid}, IP: ${info.host}")
            
            // 2. Pack the Wi-Fi Direct SoftAP credentials into JSON
            val json = JSONObject().apply {
                put("t", "hotspot")          // Tells the Mac: "Here are the network credentials"
                put("ssid", info.ssid)       // The Android SoftAP network name
                put("password", info.password) // The network password
                put("host", info.host)       // The Android device's IP address (usually 192.168.49.1)
                put("band", info.band)       // 2.4GHz or 5GHz info (if needed by your Mac app)
            }

            onLog("ssid is ${info.ssid} and password is ${info.password}")
            
            // 3. Send the chunks over BLE
            sendJson(conn, json)
        }
    }

    /** The Mac accepted the file we offered. */
    private fun onAccept(conn: Conn, json: JSONObject) {
        val sid = json.optString("session_id")
        synchronized(conn) {
            val s = conn.session
            if (s == null || !s.weAreSender || s.id != sid) {
                onLog("Ignoring ACCEPT for an unknown session")
                return
            }
            cancelTimeout(conn)
            conn.session = null   // later steps continue from here: link setup, transfer
            onLog("ACCEPTED by ${conn.peerName}: \"${s.fileName}\". (Link setup comes in the next step.)")  
            val hotspot = Hotspot(context)

            hotspot.start { result ->
                result.onSuccess { info ->
                    send_hotspot_info(info)
                }
                result.onFailure { e ->
                    val problem = (e as? Hotspot.HotspotException)?.problem
                    onLog("Hotspot failed: $problem")
                    // WIFI_OFF, PERMISSION_MISSING, TETHERING_ACTIVE, BUSY, UNSUPPORTED, TIMEOUT, FAILED
                }
            }

            // hotspot.stop()
        }
    }

    /** Either the Mac declined our offer, or the Mac (as sender) cancelled its own offer. */
    private fun onReject(conn: Conn, json: JSONObject) {
        val sid = json.optString("session_id")
        val reason = json.optString("reason", "unknown")
        synchronized(conn) {
            val s = conn.session
            if (s == null || s.id != sid) {
                onLog("Ignoring REJECT for an unknown session")
                return
            }
            cancelTimeout(conn)
            conn.session = null
            if (s.weAreSender) {
                onLog("DECLINED by ${conn.peerName} (reason: $reason): \"${s.fileName}\"")
            } else {
                onLog("The sender cancelled the offer (reason: $reason)")
                onOfferCancelled()    // close the prompt
            }
        }
    }

    private fun onError(conn: Conn, json: JSONObject) {
        val sid = json.optString("session_id")
        onLog("RX ERROR ${json.optString("code")}: ${json.optString("msg")}")
        synchronized(conn) {
            val s = conn.session
            if (s != null && s.id == sid) {
                cancelTimeout(conn)
                conn.session = null
                if (!s.weAreSender) onOfferCancelled()
            }
        }
    }

    // ---------------------------------------------------------------- actions called from the UI

    /** Offer a file to the first Mac that is connected and ready. (No real file yet: name and size only.) */
    fun offer(fileName: String, fileSize: Long) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.subscribed && it.gotHello } }
        if (conn == null) {
            onLog("Can't offer: no Mac is connected and ready")
            return
        }
        synchronized(conn) {
            if (conn.session != null) {
                onLog("Can't offer: a session is already active")
                return
            }
            val id = newSessionId()
            conn.session = Session(id, true, fileName, fileSize)
            armTimeout(conn, id, OFFER_TIMEOUT_MS, weAreSender = true)
            onLog("TX OFFER to ${conn.peerName}: \"$fileName\" ($fileSize bytes). Waiting up to 30 s...")
            sendJson(
                conn,
                JSONObject()
                    .put("t", "offer")
                    .put("session_id", id)
                    .put("file_name", fileName)
                    .put("file_size", fileSize)
            )
        }
    }

    /** The user answered the prompt for an incoming offer. */
    fun respond(sessionId: String, accept: Boolean) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.session?.id == sessionId } }
        if (conn == null) {
            onLog("That offer is no longer active")
            return
        }
        synchronized(conn) {
            val s = conn.session
            if (s == null || s.id != sessionId || s.weAreSender) {
                onLog("That offer is no longer active")
                return
            }
            cancelTimeout(conn)
            conn.session = null   // later steps continue from here on ACCEPT
            if (accept) {
                sendJson(conn, JSONObject().put("t", "accept").put("session_id", sessionId))
                onLog("You ACCEPTED \"${s.fileName}\". (Link setup comes in the next step.)")
                val hotspot = Hotspot(context)

                hotspot.start { result ->
                    result.onSuccess { info ->
                        send_hotspot_info(info)
                    }
                    result.onFailure { e ->
                        val problem = (e as? Hotspot.HotspotException)?.problem
                        onLog("Hotspot failed: $problem")
                        // WIFI_OFF, PERMISSION_MISSING, TETHERING_ACTIVE, BUSY, UNSUPPORTED, TIMEOUT, FAILED
                    }
                }
            } else {
                sendJson(
                    conn,
                    JSONObject().put("t", "reject").put("session_id", sessionId).put("reason", "declined")
                )
                onLog("You DECLINED \"${s.fileName}\"")
            }
        }
    }

    // ---------------------------------------------------------------- timeouts

    /** Call with the connection lock held. */
    private fun armTimeout(conn: Conn, sessionId: String, millis: Long, weAreSender: Boolean) {
        cancelTimeout(conn)
        val r = Runnable {
            synchronized(conn) {
                val s = conn.session
                if (s != null && s.id == sessionId) {
                    conn.session = null
                    conn.timeout = null
                    if (weAreSender) {
                        onLog("No answer after 30 s. Cancelling the offer.")
                        sendJson(
                            conn,
                            JSONObject().put("t", "reject").put("session_id", sessionId).put("reason", "timeout")
                        )
                    } else {
                        onLog("The offer expired.")
                        onOfferCancelled()
                    }
                }
            }
        }
        conn.timeout = r
        handler.postDelayed(r, millis)
    }

    private fun cancelTimeout(conn: Conn) {
        conn.timeout?.let { handler.removeCallbacks(it) }
        conn.timeout = null
    }

    private fun newSessionId(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }   // 32 lowercase hex characters
    }

    // ---------------------------------------------------------------- sending

    private fun deviceId(): String {
        val prefs = context.getSharedPreferences("airbridge", Context.MODE_PRIVATE)
        return prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }

    private fun sendHello(conn: Conn) {
        // PLACEHOLDER public key (65 bytes). Replace with a real P-256 key later.
        val fakePub = Base64.encodeToString(
            ByteArray(65) { (if (it == 0) 4 else it).toByte() },
            Base64.NO_WRAP
        )
        sendJson(
            conn,
            JSONObject()
                .put("t", "hello")
                .put("v", 1)
                .put("device_id", deviceId())
                .put("name", Build.MODEL)
                .put("platform", "android")
                .put("pub", fakePub)
        )
    }

    private fun sendError(conn: Conn, sessionId: String, code: String, msg: String) {
        sendJson(
            conn,
            JSONObject().put("t", "error").put("session_id", sessionId).put("code", code).put("msg", msg)
        )
    }

    private fun sendJson(conn: Conn, json: JSONObject) {
        sendMessage(conn, json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun makeChunks(message: ByteArray, msgId: Int, maxPayload: Int): List<ByteArray> {
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        do {
            val end = minOf(offset + maxPayload, message.size)
            var flags = 0
            if (offset == 0) flags = flags or 0x01          // FIRST
            if (end == message.size) flags = flags or 0x02  // LAST
            val chunk = ByteArray(2 + end - offset)
            chunk[0] = flags.toByte()
            chunk[1] = msgId.toByte()
            System.arraycopy(message, offset, chunk, 2, end - offset)
            chunks.add(chunk)
            offset = end
        } while (offset < message.size)
        return chunks
    }

    private fun sendMessage(conn: Conn, message: ByteArray) {
        if (!conn.subscribed) {
            onLog("Can't send: the Mac has not subscribed to notifications")
            return
        }
        // Payload per chunk = (MTU - 3 byte ATT header) - 2 byte AirBridge header.
        val maxPayload = if (FORCE_SMALL_CHUNKS) 18 else minOf(conn.mtu - 3, 512) - 2
        synchronized(conn) {
            val chunks = makeChunks(message, conn.nextMsgId, maxPayload)
            conn.nextMsgId = (conn.nextMsgId + 1) and 0xFF
            onLog("TX ${message.size} bytes in ${chunks.size} chunk(s) (mtu ${conn.mtu}, payload $maxPayload/chunk)")
            chunks.forEach { conn.queue.addLast(it) }
            if (!conn.sending) pump(conn)
        }
    }

    /** Sends the next queued chunk. Call with the connection lock held. */
    private fun pump(conn: Conn) {
        val next = conn.queue.firstOrNull()
        if (next == null) {
            conn.sending = false
            return
        }
        conn.sending = true
        if (!notify(conn.device, next)) {
            onLog("Notify failed, dropping ${conn.queue.size} queued chunk(s)")
            conn.queue.clear()
            conn.sending = false
        }
    }

    /** Android tells us when a notification has gone out; only then may we send the next one. */
    private fun onNotificationDone(conn: Conn, status: Int) {
        synchronized(conn) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onLog("Notification failed (status $status), dropping the rest")
                conn.queue.clear()
                conn.sending = false
                return
            }
            conn.queue.removeFirstOrNull()
            pump(conn)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun notify(device: BluetoothDevice, value: ByteArray): Boolean {
        val s = server ?: return false
        val c = notifyChar ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            s.notifyCharacteristicChanged(device, c, false, value) == BluetoothStatusCodes.SUCCESS
        } else {
            c.value = value
            s.notifyCharacteristicChanged(device, c, false)
        }
    }
}