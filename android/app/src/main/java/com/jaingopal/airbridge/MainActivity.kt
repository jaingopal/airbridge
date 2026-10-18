package com.jaingopal.airbridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import android.text.format.Formatter
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import android.net.Uri
import android.provider.OpenableColumns
import java.util.Locale
import android.bluetooth.BluetoothAdapter

class MainActivity : AppCompatActivity() {

    companion object {
        private const val P2P_SSID = "DIRECT-Airbridge"  // must start with "DIRECT-"
        private const val P2P_PASS = "12345678"           // min 8 characters
    }

    // LocalOnlyHotspot (Android 8–9, API 26–28)
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null

    // Wi-Fi Direct (Android 10+, API 29+)
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null

    @Volatile private var isHotspotOn = false

    private lateinit var btnToggle: Button
    private lateinit var tvSsid: TextView
    private lateinit var tvPassword: TextView
    private lateinit var tvBand: TextView

    // for tcp server 
    private lateinit var tvLog: TextView
    private val tcpServer = TcpTestServer { msg ->
        runOnUiThread { tvLog.append("\n$msg") }
    }
    private fun localIps(): String =
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { ni ->
                ni.inetAddresses.toList()
                    .filter { !it.isLoopbackAddress && it is java.net.Inet4Address }
                    .map { "${ni.name}: ${it.hostAddress}" }
            }.joinToString("\n")

    // for hello sending 
    private fun startAll() { gattServer.start { bleAdvertiser.start() } }
    private fun stopAll()  { bleAdvertiser.stop(); gattServer.stop() }
    private fun stopEverything() {
        val sid = activeSessionId
        tvLog.append("\nStop pressed (active link: ${sid ?: "none"})")
        activeSessionId = null
        offeredUri = null
        dismissOfferPrompt()
        tvProgress.text = ""
        if (sid != null) gattServer.finishLink(sid)

        // Say goodbye over TCP first; the hotspot is stopped only after that.
        fileTransfer.abort("The phone stopped the transfer") {
            runOnUiThread {
                if (hotspot.isActive) hotspot.stop()
                if (sid != null) tvLog.append("\nTransfer stopped")
            }
        }
        stopAll()
    }

    // for offer accept and reject 
    private var offerDialog: AlertDialog? = null

    // [v2] The session whose link/transfer is running now. Used to forget its keys afterwards.
    @Volatile private var activeSessionId: String? = null

    private val hotspot by lazy {
        Hotspot(this).also { it.onLog = { msg -> runOnUiThread { tvLog.append("\n$msg") } } }
    }

    /** [v2] Tells the Mac the link failed and forgets the session keys. */
    private fun failLink(sessionId: String, message: String) {
        gattServer.sendLinkError(sessionId, message)
        gattServer.finishLink(sessionId)
        if (activeSessionId == sessionId) activeSessionId = null
    }

    private var bluetoothOffHandled = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> runOnUiThread {
                    if (bluetoothOffHandled) return@runOnUiThread     // TURNING_OFF already did the work
                    bluetoothOffHandled = true

                    try { bleAdvertiser.stop() } catch (_: Exception) {}
                    gattServer.handleBluetoothOff()
                    dismissOfferPrompt()
                    tvProgress.text = ""
                    if (activeSessionId != null) {
                        tvLog.append("\nBluetooth is off, but the transfer continues over Wi-Fi")
                    }
                    tvLog.append("\nBluetooth is off. Turn it on and press Start again.")
                }
                BluetoothAdapter.STATE_ON -> runOnUiThread {
                    bluetoothOffHandled = false                        // ready for the next time it is switched off
                    tvLog.append("\nBluetooth is on again. Press Start to advertise.")
                }
            }
        }
    }

    private fun startLinkFor(
        sessionId: String,
        weAreSender: Boolean,
        fileName: String,
        fileSize: Long,
        keys: AirBridgeCrypto.SessionKeys          // [v2] new
    ) {
        runOnUiThread {
            if (weAreSender) dismissOfferPrompt() 
            tvLog.append("\nStarting the link for the transfer...")
            tvProgress.text = ""

            if (!hotspot.hasPermission()) {
                failLink(sessionId, "The phone is missing the Wi-Fi permission")
                return@runOnUiThread
            }
            if (weAreSender && offeredUri == null) {
                failLink(sessionId, "No file is selected on the phone")
                return@runOnUiThread
            }
            if (hotspot.isActive) hotspot.stop()

            activeSessionId = sessionId

            // Open the listening port BEFORE the Mac can possibly connect.
            // [v2] FileTransfer gets the session keys so it can build its FrameCoder.
            val port = fileTransfer.start(
                FileTransfer.Expected(
                    sessionId, weAreSender, fileName, fileSize,
                    if (weAreSender) offeredUri else null,
                    keys
                )
            )
            if (port < 0) {
                failLink(sessionId, "The phone could not open a port")
                return@runOnUiThread
            }

            hotspot.start { result ->
                result.onSuccess { info ->
                    tvLog.append("\nHotspot ready: ${info.ssid} (${info.band}), port $port")
                    // [v2] GattServer seals these details before sending them over Bluetooth.
                    gattServer.sendHotspot(sessionId, info.ssid, info.password, info.host, port)
                }
                result.onFailure { e ->
                    tvLog.append("\nHotspot failed: ${e.message}")
                    val problem = (e as? Hotspot.HotspotException)?.problem
                    if (problem == Hotspot.Problem.WIFI_OFF && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        openWifiSettings()
                    }
                    fileTransfer.stop()
                    failLink(sessionId, e.message ?: "Hotspot failed")
                }
            }
        }
    }

    private fun cancelLinkFromMac(sessionId: String) {
    if (activeSessionId != sessionId) return
    tvLog.append("\nThe Mac cancelled the transfer")
    activeSessionId = null
    offeredUri = null
    tvProgress.text = ""
    // abort() closes the TCP port; onFinished is not called, so stop the hotspot here.
    fileTransfer.abort("The Mac cancelled") {
        runOnUiThread { if (hotspot.isActive) hotspot.stop() }
    }
}

    private val gattServer by lazy {
        GattServer(
            context = this,
            onLog = { msg -> runOnUiThread { tvLog.append("\n$msg") } },
            // [v2] the verification code is now passed in
            onIncomingOffer = { sessionId, peerName, fileName, size, code ->
                showOfferPrompt(sessionId, peerName, fileName, size, code)
            },
            onOfferCancelled = { dismissOfferPrompt() },
            // [v2] the session keys are now passed in
            onLinkNeeded = { sessionId, weAreSender, fileName, fileSize, keys ->
                startLinkFor(sessionId, weAreSender, fileName, fileSize, keys)
            },
            onLinkCancelled = { sid -> runOnUiThread { cancelLinkFromMac(sid) } }
        )
    }

    private fun showSecurityCode(sessionId: String, peerName: String, code: String){
        runOnUiThread {
            offerDialog?.dismiss()
            offerDialog = AlertDialog.Builder(this)
                .setTitle("SECURITY CODE")
                .setMessage(
                    "$code\n\n" +
                        "Accept only if the $peerName screen shows the same code."
                )
                .setCancelable(false)
                .setPositiveButton("Accept") { _, _ -> gattServer.respond(sessionId, true) }
                .setNegativeButton("Decline") { _, _ -> gattServer.respond(sessionId, false) }
                .show()
        }
    }

    private fun showSenderCode(code: String) {
        runOnUiThread {
            offerDialog?.dismiss()
            offerDialog = AlertDialog.Builder(this)
                .setTitle("SECURITY CODE")
                .setMessage("$code\n\nThe Mac must show the same code.\nWaiting for the Mac to accept or decline...")
                .setCancelable(false)
                .show()
        }
    }

    private fun showOfferPrompt(sessionId: String, peerName: String, fileName: String, size: Long, code: String) {
        runOnUiThread {
            offerDialog?.dismiss()
            offerDialog = AlertDialog.Builder(this)
                .setTitle("Incoming file")
                .setMessage(
                    "$peerName wants to send\n$fileName (${Formatter.formatFileSize(this, size)})\n\n"
                )
                .setCancelable(false)
                .setPositiveButton("Accept") { _, _ -> showSecurityCode(sessionId, peerName, code) }
                .setNegativeButton("Decline") { _, _ -> gattServer.respond(sessionId, false) }
                .show()
        }
    }

    private fun dismissOfferPrompt() {
        runOnUiThread {
            offerDialog?.dismiss()
            offerDialog = null
        }
    }

    // ─── Wi-Fi state monitor ──────────────────────────────────────────────────
    // PERMISSIONS.md §1.4: Wi-Fi must be ON for Wi-Fi Direct. If the user turns
    // it off while the P2P group is running, the group dies silently on some
    // devices. Force-stop the hotspot and inform the user.
    private val wifiStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
            val state = intent.getIntExtra(
                WifiManager.EXTRA_WIFI_STATE,
                WifiManager.WIFI_STATE_UNKNOWN
            )
            if (state == WifiManager.WIFI_STATE_DISABLED && isHotspotOn &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && p2pManager != null
            ) {
                // Wi-Fi turned off while P2P group was active.
                // The P2P stack is already gone — removeGroup() will fail, so
                // skip it and directly reset local state instead.
                runOnUiThread {
                    teardownP2pState()
                    Toast.makeText(
                        this@MainActivity,
                        "Wi-Fi was turned off — hotspot stopped.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun bandName(value: Int): String = when (value) {
        SoftApConfiguration.BAND_2GHZ -> "2.4 GHz"
        SoftApConfiguration.BAND_5GHZ -> "5 GHz"
        SoftApConfiguration.BAND_6GHZ -> "6 GHz"
        SoftApConfiguration.BAND_60GHZ -> "60 GHz"
        else -> "Mixed ($value)"
    }

    /** Converts a Wi-Fi channel frequency in MHz to a human-readable band name. */
    private fun frequencyToBandName(freqMhz: Int): String = when {
        freqMhz in 2400..2499 -> "2.4 GHz"
        freqMhz in 4900..5899 -> "5 GHz"
        freqMhz in 5900..7125 -> "6 GHz"
        freqMhz > 45000       -> "60 GHz"
        freqMhz > 0           -> "$freqMhz MHz"
        else                  -> "Unknown"
    }

    // Android 13+ needs NEARBY_WIFI_DEVICES, older versions need fine location
    private val requiredPermission: String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.NEARBY_WIFI_DEVICES
        else
            Manifest.permission.ACCESS_FINE_LOCATION

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, requiredPermission) ==
                PackageManager.PERMISSION_GRANTED

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (!isGranted) {
            Toast.makeText(this, "Permission required for Hotspot", Toast.LENGTH_SHORT).show()
        }
    }

    // ─── Preflight helpers (PERMISSIONS.md §4) ────────────────────────────────

    private fun isWifiEnabled(): Boolean =
        (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled

    /** Opens the Wi-Fi quick-settings panel. API 29+ only (can't silently enable Wi-Fi). */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun openWifiSettings() {
        startActivity(Intent(Settings.Panel.ACTION_WIFI))
    }

    // ─── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnToggle = findViewById(R.id.btnToggleHotspot)
        tvSsid = findViewById(R.id.tvSsid)
        tvPassword = findViewById(R.id.tvPassword)
        tvBand = findViewById(R.id.tvBand)
        tvLog = findViewById(R.id.tvLog)

        if (!hasPermission()) {
            requestPermissionLauncher.launch(requiredPermission)
        }

        // Register Wi-Fi state monitor
        registerReceiver(
            wifiStateReceiver,
            IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
        )

        //Register Bluetooth state monitor
        registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))

        // This button is only the manual hotspot test (no session involved), so no finishLink here.
        btnToggle.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!isHotspotOn) {
                    startHotspot()
                } else {
                    stopHotspot()
                }
            } else {
                Toast.makeText(
                    this,
                    "Local hotspot requires Android 8.0 or higher",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        findViewById<Button>(R.id.btnStartServer).setOnClickListener {
            tvLog.append("\nStart pressed")
            tcpServer.start(47800)
            tvLog.append("\nIPs:\n${localIps()}")
        }

        findViewById<Button>(R.id.btnScan).setOnClickListener {
            if (hasAdvPermissions()) startAll()
            else advPermissionLauncher.launch(advPermissions)
        }
        findViewById<Button>(R.id.btnStopScan).setOnClickListener { stopEverything() }

        findViewById<Button>(R.id.btnOffer).setOnClickListener {
            pickFile.launch(arrayOf("*/*"))
        }
    }

    override fun onDestroy() {
        unregisterReceiver(wifiStateReceiver)
        hotspotReservation?.close()
        hotspotReservation = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            p2pChannel?.close()
            p2pChannel = null
        }
        fileTransfer.stop()
        unregisterReceiver(bluetoothStateReceiver)
        stopAll()
        super.onDestroy()
    }

    //for ble advertising 
    private val bleAdvertiser by lazy {
        BleAdvertiser(this) { msg -> runOnUiThread { tvLog.append("\n$msg") } }
    }

    private val advPermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        else
            emptyArray()

    private fun hasAdvPermissions() = advPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private val advPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) startAll()
        else tvLog.append("\nBluetooth permission denied")
    }

    // ─── Start / stop dispatch ────────────────────────────────────────────────

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private fun startHotspot() {
        if (!hasPermission()) {
            requestPermissionLauncher.launch(requiredPermission)
            return
        }

        btnToggle.isEnabled = false
        btnToggle.text = "Starting..."

        // Android 10+ (API 29+): Wi-Fi Direct → forces 5 GHz
        // Android 8–9 (API 26–28): LocalOnlyHotspot → system picks band
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // PERMISSIONS.md §1.4: Wi-Fi must be on for Wi-Fi Direct.
            // API 29+ cannot silently enable Wi-Fi → send user to settings panel.
            if (!isWifiEnabled()) {
                btnToggle.isEnabled = true
                btnToggle.text = "Start Hotspot"
                Toast.makeText(
                    this,
                    "Turn on Wi-Fi. You don't need to connect to a network.",
                    Toast.LENGTH_LONG
                ).show()
                openWifiSettings()
                return
            }
            startP2pHotspot()
        } else {
            startLocalOnlyHotspot()
        }
    }

    private fun stopHotspot() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && p2pManager != null) {
            stopP2pHotspot()
        } else {
            stopLocalOnlyHotspot()
        }
    }

    // ─── LocalOnlyHotspot path (Android 8–9, API 26–28) ─────────────────────

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private fun startLocalOnlyHotspot() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {

                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    super.onStarted(reservation)
                    hotspotReservation = reservation
                    isHotspotOn = true

                    var ssid = "Unknown SSID"
                    var pass = "Open Network"
                    var band = "Not Available"

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val config = reservation.softApConfiguration
                        ssid = config.ssid ?: ssid
                        pass = config.passphrase ?: pass

                        // Band block goes here, inside the R branch
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val channels = config.channels
                            val names = (0 until channels.size()).map { bandName(channels.keyAt(it)) }
                            if (names.isNotEmpty()) band = names.joinToString(", ")
                        } else {
                            // Hidden API on Android 11-12L, so use reflection (may fail on some phones)
                            val bandVal = try {
                                config.javaClass.getMethod("getBand").invoke(config) as? Int
                            } catch (_: Exception) {
                                null
                            }
                            if (bandVal != null) band = bandName(bandVal)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val wc = reservation.wifiConfiguration
                        ssid = wc?.SSID?.trim('"') ?: ssid
                        pass = wc?.preSharedKey?.trim('"') ?: pass
                    }

                    runOnUiThread {
                        btnToggle.isEnabled = true
                        btnToggle.text = "Stop Hotspot"
                        tvSsid.text = "SSID: $ssid"
                        tvPassword.text = "Password: $pass"
                        tvBand.text = "Band: $band"
                    }
                }

                override fun onStopped() {
                    super.onStopped()
                    // Hotspot was stopped by the system or another app
                    hotspotReservation?.close()
                    hotspotReservation = null
                    runOnUiThread { resetUi() }
                }

                override fun onFailed(reason: Int) {
                    super.onFailed(reason)
                    val message = when (reason) {
                        ERROR_NO_CHANNEL -> "No channel available"
                        ERROR_GENERIC -> "Generic error"
                        // PERMISSIONS.md §5: "Turn off your phone's hotspot and try again."
                        ERROR_INCOMPATIBLE_MODE -> "Turn off your phone's hotspot/tethering and try again"
                        ERROR_TETHERING_DISALLOWED -> "Tethering disallowed by device or policy"
                        else -> "Unknown error"
                    }
                    runOnUiThread {
                        btnToggle.isEnabled = true
                        btnToggle.text = "Start Hotspot"
                        Toast.makeText(
                            this@MainActivity,
                            "Failed ($reason): $message",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: SecurityException) {
            resetUi()
            Toast.makeText(this, "Permission denied: ${e.message}", Toast.LENGTH_LONG).show()
        } catch (e: IllegalStateException) {
            resetUi()
            Toast.makeText(this, "Hotspot error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopLocalOnlyHotspot() {
        hotspotReservation?.close()
        hotspotReservation = null
        isHotspotOn = false

        btnToggle.isEnabled = true
        btnToggle.text = "Start Hotspot"
        tvSsid.text = "SSID: Stopped"
        tvPassword.text = "Password: Stopped"
        tvBand.text = "Band: Stopped"
    }

    // ─── Wi-Fi Direct path (Android 10+, API 29+) ────────────────────────────

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun startP2pHotspot() {
        val manager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        val channel = manager.initialize(this, mainLooper, null)
        p2pManager = manager
        p2pChannel = channel

        val config = WifiP2pConfig.Builder()
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
            .setNetworkName(P2P_SSID)
            .setPassphrase(P2P_PASS)
            .build()

        manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                isHotspotOn = true
                // Read the actual band granted by the hardware — we requested 5 GHz
                // but the system may have picked differently.
                manager.requestGroupInfo(channel) { group ->
                    val freqMhz = group?.frequency ?: 0
                    val band = if (freqMhz > 0)
                        "${frequencyToBandName(freqMhz)} (Wi-Fi Direct)"
                    else
                        "Wi-Fi Direct"
                    runOnUiThread {
                        btnToggle.isEnabled = true
                        btnToggle.text = "Stop Hotspot"
                        tvSsid.text = "SSID: $P2P_SSID"
                        tvPassword.text = "Password: $P2P_PASS"
                        tvBand.text = "Band: $band"
                    }
                }
            }

            override fun onFailure(reason: Int) {
                when (reason) {
                    // PERMISSIONS.md §5: "This phone doesn't support the fast link.
                    // Using the standard link." → fall back to LocalOnlyHotspot.
                    WifiP2pManager.P2P_UNSUPPORTED -> {
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                "This phone doesn't support Wi-Fi Direct. Using standard link.",
                                Toast.LENGTH_LONG
                            ).show()
                            startLocalOnlyHotspot()
                        }
                    }

                    // PERMISSIONS.md §5: "Wi-Fi Direct is busy. Retry in a moment."
                    // Call removeGroup first to clear any stale state.
                    WifiP2pManager.BUSY -> {
                        manager.removeGroup(channel, null)
                        runOnUiThread {
                            resetUi()
                            Toast.makeText(
                                this@MainActivity,
                                "Wi-Fi Direct is busy. Tap again to retry.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }

                    else -> {
                        val msg = when (reason) {
                            WifiP2pManager.ERROR -> "Generic error"
                            else -> "Unknown error ($reason)"
                        }
                        runOnUiThread {
                            resetUi()
                            Toast.makeText(
                                this@MainActivity,
                                "Wi-Fi Direct failed: $msg",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        })
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun stopP2pHotspot() {
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return

        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                p2pManager = null
                p2pChannel?.close()
                p2pChannel = null
                isHotspotOn = false
                runOnUiThread {
                    btnToggle.isEnabled = true
                    btnToggle.text = "Start Hotspot"
                    tvSsid.text = "SSID: Stopped"
                    tvPassword.text = "Password: Stopped"
                    tvBand.text = "Band: Stopped"
                }
            }

            override fun onFailure(reason: Int) {
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "Failed to stop Wi-Fi Direct group",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    /**
     * Cleans up P2P state WITHOUT calling removeGroup().
     * Use this when the Wi-Fi stack is already gone (e.g. Wi-Fi turned off)
     * so that removeGroup() doesn't fail and produce a spurious error toast.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun teardownP2pState() {
        p2pManager = null
        p2pChannel?.close()
        p2pChannel = null
        isHotspotOn = false
        btnToggle.isEnabled = true
        btnToggle.text = "Start Hotspot"
        tvSsid.text = "SSID: Stopped"
        tvPassword.text = "Password: Stopped"
        tvBand.text = "Band: Stopped"
    }



    //file transfer 
    private val tvProgress: TextView by lazy { findViewById(R.id.tvProgress) }
    private var offeredUri: Uri? = null      // the file the user picked, while the phone is the sender

    private val fileTransfer by lazy {
        FileTransfer(
            context = this,
            onLog = { msg -> runOnUiThread { tvLog.append("\n$msg") } },
            onProgress = { done, total, bytesPerSecond ->
                runOnUiThread {
                    val percent = if (total > 0) done * 100 / total else 0
                    tvProgress.text = String.format(
                        Locale.US, "%d%%   %.1f / %.1f MB   %.1f MB/s (%.0f Mbit/s)",
                        percent, done / 1e6, total / 1e6, bytesPerSecond / 1e6, bytesPerSecond * 8 / 1e6
                    )
                }
            },
            onFinished = { _, success, message ->
                runOnUiThread {
                    tvLog.append("\n${if (success) "TRANSFER OK" else "TRANSFER FAILED"}: $message")
                    hotspot.stop()          // shut the network down, so the Mac can go back to its own Wi-Fi
                    offeredUri = null
                    // [v2] forget the session keys now that the transfer is over
                    activeSessionId?.let { gattServer.finishLink(it) }
                    activeSessionId = null
                }
            }
        )
    }

    // The system file picker. Works for any file, no storage permission needed.
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult

        var name = "file"
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameCol = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                if (nameCol >= 0) name = c.getString(nameCol) ?: name
                if (sizeCol >= 0 && !c.isNull(sizeCol)) size = c.getLong(sizeCol)
            }
        }
        if (size <= 0) {
            size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }
        if (size <= 0) {
            tvLog.append("\nCan't offer: the file is empty or its size is unknown")
            return@registerForActivityResult
        }
        offeredUri = uri

        // [v2] offer() now returns the verification code to show on the sender's screen.
        val started = gattServer.offer(name, size)
        if (started == null) {
            offeredUri = null
            tvLog.append("\nCould not start the offer")
            return@registerForActivityResult
        }

        showSenderCode(started.code)

        tvLog.append("\nSecurity code for this offer: ${started.code}")
    }

    // ─── Common helpers ───────────────────────────────────────────────────────

    private fun resetUi() {
        hotspotReservation?.close()
        hotspotReservation = null
        isHotspotOn = false
        btnToggle.isEnabled = true
        btnToggle.text = "Start Hotspot"
        tvSsid.text = "SSID: Not Started"
        tvPassword.text = "Password: Not Started"
        tvBand.text = "Band: Not Started"
    }
}