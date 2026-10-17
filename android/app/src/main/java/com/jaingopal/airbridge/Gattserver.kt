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
 * Messages are JSON, split into chunks (PROTOCOL.md section 3.6):
 *   byte 0 = flags (bit0 FIRST, bit1 LAST), byte 1 = msg_id, rest = payload.
 *
 * Flow: Mac connects -> subscribes to NOTIFY -> Mac writes HELLO -> phone replies HELLO.
 * State is kept PER CONNECTION, because several Macs could connect.
 */
class GattServer(
    private val context: Context,
    private val onLog: (String) -> Unit
) {
    companion object {
        // Must match PROTOCOL.md and the Mac app exactly.
        val SERVICE_UUID: UUID = UUID.fromString("2404E667-EF4A-494D-9C62-45DE662E15DC")
        val WRITE_UUID: UUID = UUID.fromString("FC77AB21-A670-445B-A584-5F7B4687145D")   // Control In
        val NOTIFY_UUID: UUID = UUID.fromString("7A0783EE-0089-4B4D-889A-BBA43330B3E4")  // Control Out
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Set to true to force tiny 18-byte chunks (the BLE worst case) so you can
        // see chunking and reassembly working even when the MTU is large.
        const val FORCE_SMALL_CHUNKS = false

        const val MAX_MESSAGE = 4096
    }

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

    private class Conn(val device: BluetoothDevice) {
        var mtu = 23                      // BLE default until the Mac negotiates more
        var subscribed = false            // has the Mac turned on notifications?
        val reassembler = Reassembler()
        val queue = ArrayDeque<ByteArray>()   // chunks waiting to be notified
        var sending = false
        var nextMsgId = 0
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
                    synchronized(conns) { conns.remove(device.address) }
                    onLog("Mac disconnected: ${device.address}")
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
        try {
            val json = JSONObject(text)
            when (json.optString("t")) {
                "hello" -> {
                    val pub = json.optString("pub")
                    onLog(
                        "RX HELLO from ${json.optString("name")} (${json.optString("platform")}), " +
                            "device_id=${json.optString("device_id")}, pub=${pub.take(16)}..., " +
                            "${bytes.size} bytes in $chunkCount chunk(s)"
                    )
                    sendHello(conn)       // the Mac spoke first, so we answer
                }
                else -> onLog("RX unknown message: $text")
            }
        } catch (e: Exception) {
            onLog("RX bad message (${bytes.size} bytes): ${e.message}")
        }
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
        val json = JSONObject().apply {
            put("t", "hello")
            put("v", 1)
            put("device_id", deviceId())
            put("name", Build.MODEL)
            put("platform", "android")
            put("pub", fakePub)
        }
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
        val chunks = makeChunks(message, conn.nextMsgId, maxPayload)
        conn.nextMsgId = (conn.nextMsgId + 1) and 0xFF
        onLog("TX ${message.size} bytes in ${chunks.size} chunk(s) (mtu ${conn.mtu}, payload $maxPayload/chunk)")

        synchronized(conn) {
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