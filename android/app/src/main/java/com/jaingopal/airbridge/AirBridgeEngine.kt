package com.jaingopal.airbridge

import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import android.text.format.Formatter
import android.os.PowerManager
import android.content.ClipData
import android.content.ClipboardManager

/**
 * Everything that used to live in MainActivity: the GATT server, advertising, the hotspot and the
 * file transfer. It is created and owned by [AirBridgeService], so it keeps working when the app
 * screen is closed.
 *
 * Threading: BLE and transfer callbacks arrive on background threads. Every one of them is moved to
 * the main thread (via [main]) before it touches engine state. Public functions may be called from
 * the main thread.
 *
 * Battery: while ON and no Mac is connected the phone advertises. As soon as a Mac connects,
 * advertising STOPS (the state stays CONNECTED). When the Mac disconnects, advertising resumes.
 */
class AirBridgeEngine private constructor(private val app: Context) {

    enum class State { OFF, STARTING, ADVERTISING, CONNECTED, BLUETOOTH_OFF }

    /** What the tile, the notification and the app screen show. */
    data class Status(val state: State, val peerName: String?)

    interface Listener {
        fun onStatusChanged(status: Status) {}
        fun onProgress(text: String) {}
        /** The offer with this session id is over (answered, cancelled, expired). Close its screen. */
        fun onOfferEnded(sessionId: String) {}
    }

    /** An offer from the Mac that waits for the user. */
    class PendingOffer(
        val sessionId: String,
        val peerName: String,
        val files: List<OfferFile>,
        val code: String
    ) {
        val title: String get() = if (files.size == 1) files[0].name else "${files.size} files"
        val totalSize: Long get() = files.sumOf { it.size }
    }

    /** The phone's own offer. The files are held OPEN so that they can be read after the Mac accepts. */
    private class Outgoing(
        val sessionId: String,
        val fds: List<ParcelFileDescriptor>,
        val files: List<OfferFile>
    ) {
        val title: String get() = if (files.size == 1) files[0].name else "${files.size} files"
    }

    companion object {
        @Volatile var current: AirBridgeEngine? = null
            internal set

        @Volatile var status: Status = Status(State.OFF, null)
            internal set

        @Volatile var progressText: String = ""
            internal set

        private val listeners = CopyOnWriteArrayList<Listener>()

        fun create(context: Context): AirBridgeEngine = AirBridgeEngine(context.applicationContext)
        fun addListener(listener: Listener) { listeners.addIfAbsent(listener) }
        fun removeListener(listener: Listener) { listeners.remove(listener) }
    }

    private val main = Handler(Looper.getMainLooper())

    private var wanted = false                  // true between start() and stop()
    private var peerName: String? = null
    private var bluetoothOffHandled = false

    @Volatile private var activeSessionId: String? = null    // the session whose link/transfer is running
    private var pendingOffer: PendingOffer? = null           // phone is receiver, waiting for the user
    private var outgoing: Outgoing? = null                   // phone is sender
    private var progressPercent = -1
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var progressDetail = ""                 // "120 MB of 450 MB · 18 MB/s", for the notification
    private var lastNotificationUpdate = 0L

    // ------------------------------------------------------------------ the parts

    private val hotspot = Hotspot(app).also { it.onLog = { message -> log(message) } }

    private val bleAdvertiser = BleAdvertiser(app) { message -> log(message) }

    private val gattServer = GattServer(
        context = app,
        onLog = { message -> log(message) },
        onIncomingOffer = { sessionId, peerName, files, code ->
            main.post { onIncomingOffer(PendingOffer(sessionId, peerName, files, code)) }
        },
        onOfferCancelled = { main.post { onOfferCancelled() } },
        onLinkNeeded = { sessionId, weAreSender, files, keys ->
            main.post { startLinkFor(sessionId, weAreSender, files, keys) }
        },
        onLinkCancelled = { sessionId -> main.post { cancelLinkFromMac(sessionId) } },
        onPeerState = { connected, name -> main.post { onPeerState(connected, name) } },
        onPairRequest = { address, name -> main.post { Notifications.showPairRequest(app, address, name) } },
        onPairEnded = { main.post { Notifications.cancelPair(app) } },
        onClipboardText = { name, text -> main.post { onClipboardReceived(name, text) } }
    )

    private val fileTransfer = FileTransfer(
        context = app,
        onLog = { message -> log(message) },
        onProgress = { done, total, bytesPerSecond -> onTransferProgress(done, total, bytesPerSecond) },
        onFinished = { _, success, message -> main.post { onTransferFinished(success, message) } }
    )

    private fun log(message: String) = AirBridgeLog.add(message)

    /** Keeps the CPU and the Wi-Fi radio awake while a transfer runs. */
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        releaseLocks()
        try {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airbridge:transfer").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)                 // safety timeout: 1 hour
            }
            val wm = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "airbridge:transfer").apply {
                setReferenceCounted(false)
                acquire()
            }
            log("Wake lock and Wi-Fi lock held for the transfer")
        } catch (e: Exception) {
            log("Could not take the locks: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    fun sendClipboard(text: String): String? {
        if (!wanted) return "AirBridge is off"
        return gattServer.sendClip(text)
    }

    private fun onClipboardReceived(name: String, text: String) {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AirBridge", text))
        log("Clipboard text received from $name (${text.length} characters)")
        Notifications.showResult(app, "Copied from $name", "The text is on your clipboard.")
    }

    // ------------------------------------------------------------------ on / off

    fun start() {
        if (wanted) return
        wanted = true
        current = this
        registerReceivers()
        log("AirBridge turned on")

        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            log("Bluetooth is off. AirBridge cannot start.")
            wanted = false
            current = null
            unregisterReceivers()
            return
        }
        publish(State.STARTING)
        beginBle()
    }

    /** Starts the GATT server, and advertising once the server is ready. */
    private fun beginBle() {
        gattServer.start {
            // This callback comes from a Bluetooth thread.
            main.post {
                if (!wanted) return@post
                bleAdvertiser.start()
                publish(State.ADVERTISING)
            }
        }
    }

    fun respondPair(address: String, accept: Boolean) {
        main.post { Notifications.cancelPair(app); gattServer.respondPair(address, accept) }
    }
    fun isConnectedTo(deviceId: String) = gattServer.connectedDeviceId() == deviceId

    /** Turns everything off: aborts a running transfer, stops advertising and the GATT server. */
    fun stop() {
        if (!wanted) return
        wanted = false
        unregisterReceivers()

        val sessionId = activeSessionId
        log("AirBridge turned off (active link: ${sessionId ?: "none"})")
        activeSessionId = null
        releaseLocks() 
        pendingOffer?.let { closeOfferUi(it.sessionId) }
        closeOutgoing()
        progressPercent = -1
        publishProgress("")
        Notifications.cancelTransfer(app)
        if (sessionId != null) gattServer.finishLink(sessionId)

        // Say goodbye over TCP first; the hotspot is stopped only after that.
        fileTransfer.abort("The phone stopped the transfer") {
            main.post { if (hotspot.isActive) hotspot.stop() }
        }
        bleAdvertiser.stop()
        gattServer.stop()

        ShareTargets.sync(app, null)
        peerName = null
        current = null
        val off = Status(State.OFF, null)
        status = off
        listeners.forEach { it.onStatusChanged(off) }
        AirBridgeTileService.refresh()
    }

    fun disconnectMac() {
        main.post {
            if (activeSessionId != null) { log("Cancel the transfer first"); return@post }
            gattServer.disconnectAll()
        }
    }

    // ------------------------------------------------------------------ connection state

    private fun onPeerState(connected: Boolean, name: String?) {
        if (!wanted || bluetoothOffHandled) return
        peerName = name
        if (connected) {
            bleAdvertiser.stop()                    // a Mac is connected: advertising is no longer needed
            publish(State.CONNECTED)
        } else {
            log("The Mac disconnected. Advertising again.")
            bleAdvertiser.stop()
            bleAdvertiser.start()
            publish(State.ADVERTISING)
        }
    }

    private fun publish(state: State) {
        val newStatus = Status(state, if (state == State.CONNECTED) peerName else null)
        status = newStatus
        listeners.forEach { it.onStatusChanged(newStatus) }
        AirBridgeTileService.refresh()
        updateNotification()
        ShareTargets.sync(app, gattServer.connectedDeviceId())
    }

    private fun publishProgress(text: String) {
        progressText = text
        listeners.forEach { it.onProgress(text) }      // must NOT call publishProgress here
    }

    private fun updateNotification() {
        if (!wanted) return
        val manager = app.getSystemService(NotificationManager::class.java)
        if (activeSessionId != null) {
            val title = if (progressPercent >= 0) "Transferring · $progressPercent%" else "Transferring..."
            val detail = if (progressPercent >= 0) progressDetail else "Setting up the connection..."
            manager.notify(Notifications.ID_TRANSFER, Notifications.transfer(app, title, detail, progressPercent))
        } else {
            Notifications.cancelTransfer(app)    // transfer ended: remove the progress notification
        }
    }

    /** The user pressed "Cancel transfer" in the notification. */
    fun cancelTransfer() {
        main.post {
            val sessionId = activeSessionId ?: return@post
            log("You cancelled the transfer")
            gattServer.sendCancelled(sessionId)         // tell the Mac over Bluetooth
            activeSessionId = null
            releaseLocks() 
            closeOutgoing()
            progressPercent = -1
            publishProgress("")
            // abort() sends ABORT over TCP and does NOT call onFinished, so stop the hotspot here.
            // stop() is called unconditionally so a hotspot that is still starting is also cancelled.
            fileTransfer.abort("The phone cancelled the transfer") { main.post { hotspot.stop() } }
            gattServer.finishLink(sessionId)
            Notifications.showResult(app, "Transfer cancelled", "You cancelled the transfer.")
            updateNotification()                        // back to the quiet idle notification
        }
    }

    // ------------------------------------------------------------------ Bluetooth and Wi-Fi switches

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> main.post { onBluetoothOff() }
            }
        }
    }

    private val wifiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
            val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
            if (state == WifiManager.WIFI_STATE_DISABLED) main.post {
                if (hotspot.isActive) {
                    // The Wi-Fi stack is gone, so asking it to remove the group would just fail.
                    log("Wi-Fi was switched off while the hotspot was running")
                    hotspot.reset()
                }
            }
        }
    }

    private fun registerReceivers() {
        // Both are protected system broadcasts, so RECEIVER_EXPORTED is safe: apps cannot fake them.
        ContextCompat.registerReceiver(
            app, bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED
        )
        ContextCompat.registerReceiver(
            app, wifiReceiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun unregisterReceivers() {
        try { app.unregisterReceiver(bluetoothReceiver) } catch (_: Exception) {}
        try { app.unregisterReceiver(wifiReceiver) } catch (_: Exception) {}
    }

    private fun onBluetoothOff() {
        if (!wanted || bluetoothOffHandled) return      // TURNING_OFF and OFF both arrive
        bluetoothOffHandled = true
        log("Bluetooth was turned off. Stopping AirBridge.")
        try { bleAdvertiser.stop() } catch (_: Exception) {}
        gattServer.handleBluetoothOff()                 // the server object is already dead
        Notifications.showResult(app, "AirBridge turned off", "Bluetooth was turned off.")
        AirBridgeService.stop(app)                      // engine.stop() + removes the notification + Prefs=false
    }


    // ------------------------------------------------------------------ receiving an offer

    private fun onIncomingOffer(offer: PendingOffer) {
        pendingOffer = offer
        log("Incoming file \"${offer.title}\" from ${offer.peerName}. Waiting for you in the notification.")
        Notifications.showIncomingOffer(app, offer)
    }

    fun hasPendingOffer(sessionId: String): Boolean = pendingOffer?.sessionId == sessionId

    /** The security-code screen is showing: the "wants to send a file" notification is no longer needed. */
    fun dismissOfferNotification(sessionId: String) {
        main.post {
            if (pendingOffer?.sessionId == sessionId) Notifications.cancelOffer(app)
        }
    }

    /** The code screen was left without an answer: the offer is still pending, so show the notification again. */
    fun restoreOfferNotification(sessionId: String) {
        main.post {
            pendingOffer?.takeIf { it.sessionId == sessionId }?.let { Notifications.showIncomingOffer(app, it) }
        }
    }

    /** The user answered. Accepting makes the phone the receiver and starts the link. */
    fun respond(sessionId: String, accept: Boolean) {
        main.post {
            if (pendingOffer?.sessionId == sessionId) closeOfferUi(sessionId)
            gattServer.respond(sessionId, accept)
        }
    }

    private fun closeOfferUi(sessionId: String) {
        if (pendingOffer?.sessionId == sessionId) pendingOffer = null
        Notifications.cancelOffer(app)
        notifyOfferEnded(sessionId)
    }

    private fun notifyOfferEnded(sessionId: String) {
        listeners.forEach { it.onOfferEnded(sessionId) }
    }

    /** An offer went away: the sender cancelled, it expired, the Mac disconnected, or the Mac declined ours. */
    private fun onOfferCancelled() {
        val pending = pendingOffer
        if (pending != null) {
            log("The offer from ${pending.peerName} is over")
            closeOfferUi(pending.sessionId)
            return
        }
        val out = outgoing
        if (out != null && activeSessionId != out.sessionId) {
            log("Your offer \"${out.title}\" was declined, cancelled or timed out")
            Notifications.showResult(app, "Offer not accepted", "\"${out.title}\" was not accepted.")
            notifyOfferEnded(out.sessionId)
            closeOutgoing()
        }
    }

    fun restorePair(address: String) {
        main.post { gattServer.pairingName(address)?.let { Notifications.showPairRequest(app, address, it) } }
    }

    fun connectedDeviceId(): String? = gattServer.connectedDeviceId()

    // ------------------------------------------------------------------ sending an offer

    /**
     * Offer a file to the connected Mac. [fd] must already be open (see FileSource): it is read later,
     * after the Mac accepts. Returns the session id and the code to show, or null if not possible
     * (the caller must then close [fd]).
     */
    fun offerFiles(opened: List<FileSource.Opened>): GattServer.OfferStarted? {
        if (!wanted) return null
        if (outgoing != null || activeSessionId != null || pendingOffer != null) {
            log("Can't offer: another transfer is in progress")
            return null
        }
        val files = opened.map { it.toOfferFile() }
        val started = gattServer.offer(files) ?: return null
        outgoing = Outgoing(started.sessionId, opened.map { it.fd }, files)
        return started
    }


    /** The user cancelled their own offer before the Mac answered. */
    fun cancelOutgoing(sessionId: String) {
        main.post {
            val out = outgoing ?: return@post
            if (out.sessionId != sessionId || activeSessionId == sessionId) return@post
            gattServer.cancelOffer(sessionId)
            notifyOfferEnded(sessionId)
            closeOutgoing()
        }
    }

    private fun closeOutgoing() {
        outgoing?.fds?.forEach { try { it.close() } catch (_: Exception) {} }
        outgoing = null
    }

    // ------------------------------------------------------------------ the link and the transfer

    private fun startLinkFor(
        sessionId: String, 
        weAreSender: Boolean, 
        files: List<OfferFile>, 
        keys: AirBridgeCrypto.SessionKeys
    ) {
        if (!wanted) return
        notifyOfferEnded(sessionId)                 // closes the security-code screen
        log("Starting the link for the transfer...")
        progressPercent = -1
        publishProgress("")

        if (!hotspot.hasPermission()) {
            failLink(sessionId, "The phone is missing the Wi-Fi permission")
            return
        }
        val source = outgoing?.takeIf { it.sessionId == sessionId }
        if (weAreSender && source == null) {
            failLink(sessionId, "No file is selected on the phone")
            return
        }
        if (hotspot.isActive) hotspot.stop()

        activeSessionId = sessionId
        acquireLocks()
        publishProgress("Setting up the connection...")
        updateNotification()

        // Open the listening port BEFORE the Mac can possibly connect.
        val port = fileTransfer.start(
            FileTransfer.Expected(sessionId, weAreSender, files, source?.fds, keys)
        )

        if (port < 0) {
            failLink(sessionId, "The phone could not open a port")
            return
        }

        hotspot.start { result ->
            result.onSuccess { info ->
                log("Hotspot ready: ${info.ssid} (${info.band}), port $port")
                // GattServer seals these details before sending them over Bluetooth.
                gattServer.sendHotspot(sessionId, info.ssid, info.password, info.host, port)
            }
            result.onFailure { e ->
                log("Hotspot failed: ${e.message}")
                val problem = (e as? Hotspot.HotspotException)?.problem
                fileTransfer.stop()
                if (problem == Hotspot.Problem.WIFI_OFF) {
                    Notifications.showResult(
                        app, "Turn on Wi-Fi",
                        "AirBridge needs the Wi-Fi switch on (you do not need to connect to a network). Tap to open Wi-Fi settings.",
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    )
                }
                failLink(sessionId, e.message ?: "Hotspot failed")
            }
        }
    }

    /** Tells the Mac the link failed and forgets the session keys. */
    private fun failLink(sessionId: String, message: String) {
        releaseLocks() 
        gattServer.sendLinkError(sessionId, message)
        gattServer.finishLink(sessionId)
        if (activeSessionId == sessionId) activeSessionId = null
        publishProgress("")
        closeOutgoing()
        Notifications.showResult(app, "Transfer could not start", message)
        updateNotification()
    }

    /** The Mac told us (over Bluetooth) that it cancelled. */
    private fun cancelLinkFromMac(sessionId: String) {
        if (activeSessionId != sessionId) return
        log("The Mac cancelled the transfer")
        val who = peerName ?: "The Mac"
        activeSessionId = null
        releaseLocks() 
        closeOutgoing()
        progressPercent = -1
        publishProgress("")
        // abort() closes the TCP port. onFinished is not called, so stop the hotspot here.
        fileTransfer.abort("The Mac cancelled") {
            main.post { if (hotspot.isActive) hotspot.stop() }
        }
        Notifications.showResult(app, "Transfer cancelled", "$who cancelled the transfer.")   // <-- new
        updateNotification()      // removes the progress notification
    }

    private fun onTransferProgress(done: Long, total: Long, bytesPerSecond: Double) {
        val percent = if (total > 0) (done * 100 / total).toInt() else 0
        val text = String.format(
            Locale.US, "%d%%   %.1f / %.1f MB   %.1f MB/s (%.0f Mbit/s)",
            percent, done / 1e6, total / 1e6, bytesPerSecond / 1e6, bytesPerSecond * 8 / 1e6
        )
        val detail = "${Formatter.formatFileSize(app, done)} of ${Formatter.formatFileSize(app, total)}" +
            " · ${Formatter.formatFileSize(app, bytesPerSecond.toLong())}/s"
        main.post {
            if (activeSessionId == null) return@post
            progressPercent = percent
            progressDetail = detail
            publishProgress(text)
            val now = SystemClock.elapsedRealtime()
            if (now - lastNotificationUpdate > 1000) {
                lastNotificationUpdate = now
                updateNotification()
            }
        }
    }

    private fun onTransferFinished(success: Boolean, message: String) {
        releaseLocks() 
        log((if (success) "TRANSFER OK: " else "TRANSFER FAILED: ") + message)
        hotspot.stop()                          // the Mac can now go back to its own Wi-Fi
        activeSessionId?.let { gattServer.finishLink(it) }
        activeSessionId = null
        closeOutgoing()
        progressPercent = -1
        publishProgress("")
        Notifications.showResult(app, if (success) "Transfer complete" else "Transfer failed", message)
        updateNotification()
    }
}