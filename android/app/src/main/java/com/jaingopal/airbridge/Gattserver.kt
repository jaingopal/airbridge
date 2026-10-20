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
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * GATT server (the phone is the BLE peripheral). PROTOCOL v2 version (encryption).
 *
 *  - WRITE characteristic  ("Control In"):  the Mac writes messages here.
 *  - NOTIFY characteristic ("Control Out"): the phone pushes messages to the Mac here.
 *
 * Messages are JSON, split into chunks (PROTOCOL.md section 3.6).
 *
 * Flow: Mac connects -> subscribes -> Mac sends HELLO (with its P-256 key) -> phone replies HELLO
 * (with its own key). After that EITHER side can send an OFFER. Both sides then derive the session
 * keys and the 6-digit verification code (section 9.3, 9.4). The receiver answers ACCEPT or REJECT.
 * When an offer is accepted (in either direction), [onLinkNeeded] fires on the PHONE, because the
 * phone always hosts the Wi-Fi link. The activity starts the hotspot and the TCP server, builds a
 * FrameCoder from the keys it was given, and calls [sendHotspot] (or [sendLinkError]).
 *
 * State is kept PER CONNECTION, because several Macs could connect.
 *
 * @param onIncomingOffer  the Mac offers a file: show a prompt WITH the code, then call respond().
 * @param onOfferCancelled an offer we are showing a prompt for went away: dismiss the prompt.
 * @param onLinkNeeded     an offer was accepted (either direction): start the hotspot and the transfer.
 *                         [keys] are the session keys for the TCP frames. On the phone use
 *                         sendKey = keys.dataPhoneToMac, recvKey = keys.dataMacToPhone.
 */
class GattServer(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onIncomingOffer: (sessionId: String, peerName: String, files: List<OfferFile>, code: String) -> Unit,
    private val onOfferCancelled: () -> Unit,
    private val onLinkNeeded: (
        sessionId: String,
        weAreSender: Boolean,
        files: List<OfferFile>,
        keys: AirBridgeCrypto.SessionKeys
    ) -> Unit,
    private val onLinkCancelled: (sessionId: String) -> Unit,
    private val onPeerState: (connected: Boolean, name: String?) -> Unit,
    private val onPairRequest: (address: String, name: String) -> Unit,
    private val onPairEnded: () -> Unit,
    private val onClipboardText: (peerName: String, text: String) -> Unit
) {
    companion object {
        // Must match PROTOCOL.md and the Mac app exactly.
        val SERVICE_UUID: UUID = UUID.fromString("2404E667-EF4A-494D-9C62-45DE662E15DC")
        val WRITE_UUID: UUID = UUID.fromString("FC77AB21-A670-445B-A584-5F7B4687145D")   // Control In
        val NOTIFY_UUID: UUID = UUID.fromString("7A0783EE-0089-4B4D-889A-BBA43330B3E4")  // Control Out
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // [TEST] true = force tiny 18-byte chunks (BLE worst case). The sealed "hotspot" message is
        // about 250 bytes, so with true it takes ~14 chunks. Set to false for normal use.
        const val FORCE_SMALL_CHUNKS = false

        const val MAX_MESSAGE = 8192
        
        const val MAX_CLIP_BYTES = 4000

        // PROTOCOL.md section 10: the sender gives up after 30 s without an answer.
        const val OFFER_TIMEOUT_MS = 30_000L
        // Safety net for the receiver, in case the sender's cancel message never arrives.
        const val RECEIVER_EXPIRY_MS = 45_000L

        const val PAIR_TIMEOUT_MS = 15_000L

        private val SESSION_ID_REGEX = Regex("^[0-9a-f]{32}$")
    }

    /** Returned by [offer] so the UI can show the verification code on the sender's screen. */
    data class OfferStarted(val sessionId: String, val code: String)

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

    /** One file offer that is waiting for an answer. Holds the keys derived for it. */
    private class Session(
        val id: String,
        val weAreSender: Boolean,
        val files: List<OfferFile>,
        val keys: AirBridgeCrypto.SessionKeys
    ) {
        val fileName: String get() = if (files.size == 1) files[0].name else "${files.size} files"
        val fileSize: Long get() = files.sumOf { it.size }
    }

    private class Conn(val device: BluetoothDevice) {
        var mtu = 23                      // BLE default until the Mac negotiates more
        var subscribed = false            // has the Mac turned on notifications?
        var gotHello = false              // has the Mac introduced itself?
        var peerName = "Mac"
        val reassembler = Reassembler()
        val queue = ArrayDeque<ByteArray>()   // chunks waiting to be notified
        var sending = false
        var nextMsgId = 0

        /** [NEW v2] Our ephemeral P-256 key for THIS BLE connection (section 9.2). */
        val ownKey: AirBridgeCrypto.EphemeralKey = AirBridgeCrypto.EphemeralKey.generate()
        /** [NEW v2] The Mac's public key from its hello. Fixed for the whole connection. */
        var peerPub: ByteArray? = null

        var session: Session? = null      // null = idle (READY): an offer waiting for an answer
        var timeout: Runnable? = null

        /** The session whose Wi-Fi link is being set up. Used to find this connection again later. */
        var linkSessionId: String? = null
        /** [NEW v2] The keys of that session (needed to seal the hotspot message). */
        var linkKeys: AirBridgeCrypto.SessionKeys? = null

        var peerDeviceId: String? = null
        var pairing = false
        var pairTimeout: Runnable? = null
    }

    private val conns = HashMap<String, Conn>()   // key = device address

    private fun conn(device: BluetoothDevice): Conn? =
        synchronized(conns) { conns[device.address] }

    /** Tells the service whether any Mac is connected, and the name of the first one that said hello. */
    private fun reportPeers() {
        val named = synchronized(conns) { conns.values.firstOrNull { it.gotHello } }
        onPeerState(named != null, named?.peerName)
    }

    fun connectedDeviceId(): String? =
        synchronized(conns) { conns.values.firstOrNull { it.gotHello }?.peerDeviceId }

    // ---------------------------------------------------------------- server

    private var server: BluetoothGattServer? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var onReady: (() -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun start(ready: () -> Unit) {
        if (stopping) {
            onLog("Still stopping. Wait a second and press Start again.")
            return
        }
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

    fun activeLinkSessionIds(): List<String> =
        synchronized(conns) { conns.values.mapNotNull { it.linkSessionId } }

    @Volatile private var stopping = false

    @SuppressLint("MissingPermission")
    fun stop() {
        val s = server
        if (s == null || stopping) {
            onLog("GATT server is not running")
            return
        }
        stopping = true
        handler.removeCallbacksAndMessages(null)

        val all = synchronized(conns) { conns.values.toList() }
        onLog("Stopping GATT server (${all.size} connection(s))")

        all.forEach { c ->
            synchronized(c) {
                val hadSession = c.session != null
                c.session = null
                c.timeout = null
                if (c.pairing) { c.pairing = false; c.pairTimeout = null; onPairEnded() }
                c.linkKeys = null
                c.linkSessionId = null
                if (hadSession) onOfferCancelled()
                // Tell the Mac in our own protocol, so it does not depend on the Bluetooth stack.
                if (c.subscribed) sendError(c, "", "GOODBYE", "The phone stopped AirBridge")
            }
        }

        // Let the goodbye go out, then drop the link, then close the server.
        handler.postDelayed({
            all.forEach { c -> try { s.cancelConnection(c.device) } catch (_: Exception) {} }
            synchronized(conns) { conns.clear() }
            handler.postDelayed({
                try { s.close() } catch (_: Exception) {}
                if (server === s) { server = null; notifyChar = null }
                stopping = false
                onLog("GATT server stopped")
            }, 300)
        }, 800)
    }


    /** Call when Bluetooth was switched off. Connections are gone and the server object is dead. */
    fun handleBluetoothOff() {
        if (server == null && synchronized(conns) { conns.isEmpty() }) return   // already handled
        stopping = false
        handler.removeCallbacksAndMessages(null)
        val all = synchronized(conns) { conns.values.toList().also { conns.clear() } }
        all.forEach { c ->
            synchronized(c) {
                val session = c.session
                c.session = null
                c.timeout = null
                if (c.pairing) { c.pairing = false; c.pairTimeout = null; onPairEnded() }
                c.linkKeys = null
                c.linkSessionId = null
                if (session != null) onOfferCancelled()
            }
        }
        try { server?.close() } catch (_: Exception) {}
        server = null          // so start() builds a fresh server when Bluetooth is back
        notifyChar = null
        onLog("Bluetooth turned off: all connections lost")
    }

    /** Drops a BLE connection after a short delay, so a just-sent error can still reach the Mac. */
    @SuppressLint("MissingPermission")
    private fun dropConnection(conn: Conn) {
        handler.postDelayed({
            try { server?.cancelConnection(conn.device) } catch (_: Exception) {}
        }, 500)
    }

    fun disconnectAll() {
        val all = synchronized(conns) { conns.values.toList() }
        all.forEach { c ->
            synchronized(c) { if (c.subscribed) sendError(c, "", "GOODBYE", "The phone disconnected") }
            dropConnection(c)          // drops after 500 ms so the goodbye can go out
        }
    }

    fun pairingName(address: String): String? =
        synchronized(conns) { conns[address]?.takeIf { it.pairing }?.peerName }

    // ---------------------------------------------------------------- callbacks

    private val callback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            onLog("GATT service added (status $status)")
            if (status == BluetoothGatt.GATT_SUCCESS) onReady?.invoke()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // A new Conn means a NEW ephemeral key pair for this BLE connection.
                    synchronized(conns) { conns[device.address] = Conn(device) }
                    onLog("Mac connected: ${device.address}")
                    reportPeers()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val gone = synchronized(conns) { conns.remove(device.address) }
                    onLog("Mac disconnected: ${device.address}")
                    if (gone != null) {
                        synchronized(gone) {
                            val s = gone.session
                            cancelTimeout(gone)
                            gone.session = null
                            if (gone.pairing) {                                   // NEW
                                gone.pairing = false
                                gone.pairTimeout?.let { handler.removeCallbacks(it) }
                                gone.pairTimeout = null
                                onPairEnded()
                            }
                            val link = gone.linkSessionId
                            if (link != null) onLog("Bluetooth lost while link $link is active (a running transfer continues over Wi-Fi)")
                            gone.linkSessionId = null
                            gone.linkKeys = null
                            if (s != null) {
                                onOfferCancelled()   // close the prompt
                                onLog("Offer \"${s.fileName}\" dropped because the Mac disconnected")
                            }
                        }
                    }
                    reportPeers()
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
            "clip" -> onClip(conn, json)
            else -> onLog("RX unknown message: $text")
        }
    }

    private fun onHello(conn: Conn, json: JSONObject, size: Int, chunkCount: Int) {
        

        // 2. The public key must be a valid P-256 point (section 9.2).
        val pub = try {
            Base64.decode(json.optString("pub"), Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            ByteArray(0)
        }
        if (!AirBridgeCrypto.isValidPublicKey(pub)) {
            onLog("RX HELLO with an invalid public key. Dropping.")
            sendError(conn, "", "BAD_STATE", "Invalid public key")
            dropConnection(conn)
            return
        }

        val deviceId = json.optString("device_id", "")
        if (deviceId.isEmpty()) {
            sendError(conn, "", "BAD_STATE", "Missing device_id")
            dropConnection(conn)
            return
        }
        synchronized(conn) {
            val existing = conn.peerPub
            if (existing != null) {
                if (!existing.contentEquals(pub)) {
                    onLog("RX HELLO with a DIFFERENT key on the same connection. Dropping.")
                    sendError(conn, "", "BAD_STATE", "Public key changed")
                    dropConnection(conn)
                }
                return          // duplicate HELLO: ignore
            }
            conn.peerPub = pub
            conn.peerName = json.optString("name", "Mac")
            conn.peerDeviceId = deviceId
        }
        onLog("RX HELLO from ${conn.peerName} ($deviceId)")
        if (KnownMacs.contains(context, deviceId)) trust(conn) else startPairing(conn)

    }

    private fun trust(conn: Conn) {
        synchronized(conn) {
            conn.peerDeviceId?.let { KnownMacs.add(context, it, conn.peerName) }   // also refreshes the name
            conn.pairing = false
            conn.gotHello = true
        }
        reportPeers()
        sendHello(conn)
    }

    private fun startPairing(conn: Conn) {
        synchronized(conn) {
            conn.pairing = true
            val r = Runnable { declinePairing(conn, "timeout") }
            conn.pairTimeout = r
            handler.postDelayed(r, PAIR_TIMEOUT_MS)
        }
        onLog("Unknown Mac ${conn.peerName}: waiting for you to accept")
        onPairRequest(conn.device.address, conn.peerName)
    }

    private fun declinePairing(conn: Conn, reason: String) {
        synchronized(conn) {
            if (!conn.pairing) return
            conn.pairing = false
            conn.pairTimeout?.let { handler.removeCallbacks(it) }
            conn.pairTimeout = null
        }
        sendJson(conn, JSONObject().put("t", "reject").put("session_id", "").put("reason", "pair_$reason"))
        dropConnection(conn)
        onPairEnded()
    }

    fun respondPair(address: String, accept: Boolean) {
        val conn = synchronized(conns) { conns[address] } ?: return
        if (!accept) { declinePairing(conn, "declined"); return }
        synchronized(conn) {
            if (!conn.pairing) return
            conn.pairTimeout?.let { handler.removeCallbacks(it) }
            conn.pairTimeout = null
        }
        trust(conn)
        onPairEnded()
    }

    /** The Mac offers us a file. */
    private fun onOffer(conn: Conn, json: JSONObject) {
        val sid = json.optString("session_id")

        synchronized(conn) {
            val peerPub = conn.peerPub
            if (!conn.gotHello || peerPub == null) {
                sendError(conn, sid, "BAD_STATE", "Send HELLO first")
                return
            }
            if (conn.session != null) {
                onLog("RX OFFER while a session is active, answering BUSY")
                sendError(conn, sid, "BUSY", "A session is already active")
                return
            }
            if (!SESSION_ID_REGEX.matches(sid)) {
                sendError(conn, sid, "BAD_SESSION", "session_id must be 32 lowercase hex characters")
                return
            }
            val files = parseFiles(json)
            if (files == null) {
                sendError(conn, sid, "BAD_OFFER", "An offer must list 1 to ${Limits.MAX_FILES} files, each with a name and a size")
                return
            }
            val keys = try {
                AirBridgeCrypto.deriveSession(sid, conn.ownKey, peerPub, weAreMac = false)
            } catch (e: Exception) {
                onLog("Key derivation failed: ${e.message}")
                sendError(conn, sid, "BAD_SESSION", "Key derivation failed")
                return
            }
            conn.session = Session(sid, false, files, keys)
            armTimeout(conn, sid, RECEIVER_EXPIRY_MS, weAreSender = false)
            onLog("RX OFFER from ${conn.peerName}: ${files.size} file(s), ${files.sumOf { it.size }} bytes, code ${keys.code}")
            onIncomingOffer(sid, conn.peerName, files, keys.code)
        }
    }

    private fun parseFiles(json: JSONObject): List<OfferFile>? {
        val arr = json.optJSONArray("files") ?: return null
        if (arr.length() !in 1..Limits.MAX_FILES) return null
        val out = ArrayList<OfferFile>()
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: return null
            val name = f.optString("n", "")
            val size = f.optLong("s", -1)
            if (name.isEmpty() || size < 0 || size > Limits.MAX_FILE_SIZE) return null
            out += OfferFile(name.take(120), size)
        }
        return out
    }

    /** The Mac accepted the file WE offered, so we are the sender and must set up the link. */
    private fun onAccept(conn: Conn, json: JSONObject) {
        val sid = json.optString("session_id")
        var accepted: Session? = null
        synchronized(conn) {
            val s = conn.session
            if (s != null && s.weAreSender && s.id == sid) {
                cancelTimeout(conn)
                conn.session = null
                conn.linkSessionId = s.id
                conn.linkKeys = s.keys
                onLog("ACCEPTED by ${conn.peerName}: \"${s.fileName}\"")
                accepted = s
            } else {
                onLog("Ignoring ACCEPT for an unknown session")
            }
        }
        accepted?.let { onLinkNeeded(it.id, it.weAreSender, it.files, it.keys) }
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
                onOfferCancelled()
            } else {
                onLog("The sender cancelled the offer (reason: $reason)")
                onOfferCancelled()    // close the prompt
            }
        }
    }

    private fun onError(conn: Conn, json: JSONObject) {
        val sid = json.optString("session_id")
        onLog("RX ERROR ${json.optString("code")}: ${json.optString("msg")}")

        if (json.optString("code") == "CANCELLED") {
            val cancelled = synchronized(conn) {
                if (conn.linkSessionId == sid) {
                    conn.linkSessionId = null
                    conn.linkKeys = null
                    sid
                } else null
            }
            if (cancelled != null) onLinkCancelled(cancelled)
            return
        }

        synchronized(conn) {
            val s = conn.session
            if (s != null && s.id == sid) {
                cancelTimeout(conn)
                conn.session = null
                onOfferCancelled()
            }
        }
    }

    // ---------------------------------------------------------------- actions called from the UI

    /**
     * Offer a file to the first Mac that is connected and ready. Name and size come from the real file.
     * Returns the session id and the verification code to show on this screen, or null if not possible.
     */
    fun offer(files: List<OfferFile>): OfferStarted? {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.subscribed && it.gotHello } }
        if (conn == null) {
            onLog("Can't offer: no Mac is connected and ready")
            return null
        }
        return synchronized(conn) {
            val peerPub = conn.peerPub
            if (conn.session != null || peerPub == null) {
                onLog("Can't offer: a session is already active")
                return@synchronized null
            }
            val id = newSessionId()
            val keys = try {
                AirBridgeCrypto.deriveSession(id, conn.ownKey, peerPub, weAreMac = false)
            } catch (e: Exception) {
                onLog("Key derivation failed: ${e.message}")
                return@synchronized null
            }
            conn.session = Session(id, true, files, keys)
            armTimeout(conn, id, OFFER_TIMEOUT_MS, weAreSender = true)
            onLog("TX OFFER to ${conn.peerName}: ${files.size} file(s), code ${keys.code}. Waiting up to 30 s...")
            val list = JSONArray().apply { files.forEach { put(JSONObject().put("n", it.name).put("s", it.size)) } }
            sendJson(conn, JSONObject().put("t", "offer").put("session_id", id).put("files", list))
            OfferStarted(id, keys.code)
        }
    }

    /** The user answered the prompt for an incoming offer. Accepting makes us the RECEIVER. */
    fun respond(sessionId: String, accept: Boolean) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.session?.id == sessionId } }
        if (conn == null) {
            onLog("That offer is no longer active")
            return
        }
        var accepted: Session? = null
        synchronized(conn) {
            val s = conn.session
            if (s == null || s.id != sessionId || s.weAreSender) {
                onLog("That offer is no longer active")
                return
            }
            cancelTimeout(conn)
            conn.session = null
            if (accept) {
                conn.linkSessionId = sessionId
                conn.linkKeys = s.keys
                sendJson(conn, JSONObject().put("t", "accept").put("session_id", sessionId))
                onLog("You ACCEPTED \"${s.fileName}\"")
                accepted = s
            } else {
                sendJson(
                    conn,
                    JSONObject().put("t", "reject").put("session_id", sessionId).put("reason", "declined")
                )
                onLog("You DECLINED \"${s.fileName}\"")
            }
        }
        accepted?.let { onLinkNeeded(it.id, it.weAreSender, it.files, it.keys) }
    }

    /** The user cancelled an offer THIS phone made, before the Mac answered. */
    fun cancelOffer(sessionId: String) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.session?.id == sessionId } } ?: return
        synchronized(conn) {
            val s = conn.session
            if (s == null || !s.weAreSender || s.id != sessionId) return
            cancelTimeout(conn)
            conn.session = null
            sendJson(conn, JSONObject().put("t", "reject").put("session_id", sessionId).put("reason", "cancelled"))
            onLog("You cancelled the offer \"${s.fileName}\"")
        }
    }

    /**
     * Tell the Mac which Wi-Fi network to join and which port to connect to.
     * Call this only AFTER the hotspot is up and the TCP port is listening.
     * [host] may be null; the Mac then uses its default gateway.
     * The details are SEALED with k_ctrl_p2m (PROTOCOL.md section 9.6).
     */
    fun sendHotspot(sessionId: String, ssid: String, password: String, host: String?, port: Int) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.linkSessionId == sessionId } }
        val keys = conn?.linkKeys
        if (conn == null || keys == null) {
            onLog("Can't send the Wi-Fi details: the Mac is no longer connected")
            return
        }
        val plaintext = JSONObject()
            .put("ssid", ssid)
            .put("password", password)
            .put("host", host ?: "")
            .put("port", port)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val sealed = try {
            AirBridgeCrypto.sealMessage(
                keys.ctrlPhoneToMac,
                AirBridgeCrypto.hotspotAad(sessionId),
                plaintext
            )
        } catch (e: Exception) {
            onLog("Could not seal the Wi-Fi details: ${e.message}")
            sendError(conn, sessionId, "HOTSPOT_FAILED", "Encryption failed")
            return
        }

        sendJson(
            conn,
            JSONObject()
                .put("t", "hotspot")
                .put("session_id", sessionId)
                .put("sealed", Base64.encodeToString(sealed, Base64.NO_WRAP))
        )
        onLog("TX sealed Wi-Fi details to ${conn.peerName} (network $ssid, port $port)")
    }

    /** Tell the Mac that the link could not be set up, so it stops waiting. */
    fun sendLinkError(sessionId: String, message: String) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.linkSessionId == sessionId } } ?: return
        sendError(conn, sessionId, "HOTSPOT_FAILED", message)
    }
    /** Tell the Mac that the phone cancelled the running transfer. */
    fun sendCancelled(sessionId: String) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.linkSessionId == sessionId } } ?: return
        sendError(conn, sessionId, "CANCELLED", "The phone cancelled the transfer")
    }

    /** Call when the transfer has ended (success or failure) so the session keys are forgotten. */
    fun finishLink(sessionId: String) {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.linkSessionId == sessionId } } ?: return
        synchronized(conn) {
            conn.linkSessionId = null
            conn.linkKeys = null
        }
    }

    // ---------------------------------------------------------------- timeouts

    /** The Mac sent clipboard text. Only accepted from a Mac that was trusted (gotHello). */
    private fun onClip(conn: Conn, json: JSONObject) {
        val peerPub: ByteArray
        synchronized(conn) {
            if (!conn.gotHello) return
            peerPub = conn.peerPub ?: return
        }
        val id = json.optString("id")
        if (!SESSION_ID_REGEX.matches(id)) return
        try {
            val sealed = Base64.decode(json.optString("sealed"), Base64.DEFAULT)
            val keys = AirBridgeCrypto.deriveSession(id, conn.ownKey, peerPub, weAreMac = false)
            val aad = AirBridgeCrypto.hexToBytes(id) + "clip".toByteArray(Charsets.US_ASCII)
            val plain = AirBridgeCrypto.openMessage(keys.ctrlPhoneToMac, aad, sealed)
            val text = String(plain, Charsets.UTF_8)
            if (text.isNotEmpty()) onClipboardText(conn.peerName, text)
        } catch (e: Exception) {
            onLog("RX clipboard text could not be decrypted. Ignored.")
        }
    }

    /** Sends text to the connected Mac. Returns null on success, otherwise a message for the user. */
    fun sendClip(text: String): String? {
        val conn = synchronized(conns) { conns.values.firstOrNull { it.subscribed && it.gotHello } }
            ?: return "No Mac is connected"
        val peerPub = conn.peerPub ?: return "No Mac is connected"
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) return "Nothing to send"
        if (bytes.size > MAX_CLIP_BYTES) return "Text is too long (limit $MAX_CLIP_BYTES bytes)"
        return try {
            val id = newSessionId()
            val keys = AirBridgeCrypto.deriveSession(id, conn.ownKey, peerPub, weAreMac = false)
            val aad = AirBridgeCrypto.hexToBytes(id) + "clip".toByteArray(Charsets.US_ASCII)
            val sealed = AirBridgeCrypto.sealMessage(keys.ctrlPhoneToMac, aad, bytes)
            sendJson(
                conn,
                JSONObject().put("t", "clip").put("id", id)
                    .put("sealed", Base64.encodeToString(sealed, Base64.NO_WRAP))
            )
            onLog("TX clipboard text (${bytes.size} bytes) to ${conn.peerName}")
            null
        } catch (e: Exception) {
            "Could not send: ${e.message}"
        }
    }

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
                        onOfferCancelled()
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
        sendJson(
            conn,
            JSONObject()
                .put("t", "hello")
                .put("device_id", deviceId())
                .put("name", Build.MODEL)
                .put("platform", "android")
                .put("pub", Base64.encodeToString(conn.ownKey.publicBytes, Base64.NO_WRAP))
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