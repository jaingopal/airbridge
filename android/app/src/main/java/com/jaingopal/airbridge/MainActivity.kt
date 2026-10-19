package com.jaingopal.airbridge

import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings

/**
 * The app screen. It is now only a window onto the service:
 *   - the status (as plain text),
 *   - Turn on / Turn off,
 *   - Send a file to the Mac,
 *   - the progress line and the log.
 *
 * All the Bluetooth, Wi-Fi and transfer work happens in AirBridgeService / AirBridgeEngine, so it keeps
 * running when this screen is closed. The security code and Accept / Decline are NOT here any more:
 * they are in the notification and in the CodeActivity pop-up.
 */
class MainActivity : AppCompatActivity(), AirBridgeEngine.Listener {

    companion object {
        const val EXTRA_AUTO_START = "auto_start"
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView

    private val logListener: (String) -> Unit = { line ->
        tvLog.append("\n$line")
        scrollLog.post { scrollLog.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (Permissions.allGranted(this)) {
            startIfReady()
        } else {
            Toast.makeText(
                this,
                "AirBridge needs these permissions to work: " +
                    Permissions.missing(this).joinToString { it.substringAfterLast('.') },
                Toast.LENGTH_LONG
            ).show()
        }
    }


    // The system file picker. Works for any file, no storage permission needed.
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult

        val engine = AirBridgeEngine.current
        if (engine == null) {
            Toast.makeText(this, "Turn AirBridge on first", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        // Open the file right away and keep it open (see FileSource).
        val opened = FileSource.open(this, uri)
        if (opened == null) {
            Toast.makeText(this, "Can't read that file (empty, or its size is unknown)", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        val started = engine.offerFile(opened.fd, opened.name, opened.size)
        if (started == null) {
            opened.fd.close()
            Toast.makeText(this, "No Mac is connected, or another transfer is running", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        val peer = AirBridgeEngine.status.peerName ?: "the Mac"
        startActivity(CodeActivity.sendIntent(this, started.sessionId, started.code, peer, opened.name, opened.size))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvProgress = findViewById(R.id.tvProgress)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)

        findViewById<Button>(R.id.btnOn).setOnClickListener { turnOn() }
        findViewById<Button>(R.id.btnOff).setOnClickListener { AirBridgeService.stop(this) }
        findViewById<Button>(R.id.btnSend).setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        if (savedInstanceState == null) handleAutoStart(intent)
    }

    override fun onStart() {
        super.onStart()
        AirBridgeEngine.addListener(this)
        AirBridgeLog.addListener(logListener)

        // Show what happened while the screen was closed.
        tvLog.text = AirBridgeLog.snapshot().joinToString("\n")
        scrollLog.post { scrollLog.fullScroll(ScrollView.FOCUS_DOWN) }
        render(AirBridgeEngine.status)
    }

    override fun onStop() {
        AirBridgeEngine.removeListener(this)
        AirBridgeLog.removeListener(logListener)
        super.onStop()
    }

    override fun onStatusChanged(status: AirBridgeEngine.Status) = render(status)

    override fun onProgress(text: String) {
        tvProgress.text = text
    }

    private fun turnOn() {
        val missing = Permissions.missing(this)
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray()) else startIfReady()
    }

    private fun startIfReady() {
        if (!Permissions.bluetoothEnabled(this)) {
            Toast.makeText(this, "Turn on Bluetooth first", Toast.LENGTH_LONG).show()
            return
        }
        AirBridgeService.start(this)
        offerToHideIdleNotification()
    }

    /** Opens the "AirBridge idle" channel settings once, so the user can switch it off. */
    private fun offerToHideIdleNotification() {
        if (Prefs.askedHideIdle(this)) return
        Notifications.createChannels(this)          // make sure the channel exists
        val manager = getSystemService(NotificationManager::class.java)
        val blocked = manager.getNotificationChannel(Notifications.CH_IDLE)?.importance ==
            NotificationManager.IMPORTANCE_NONE
        if (blocked) return
        Prefs.setAskedHideIdle(this)
        Toast.makeText(this, "Switch off \"AirBridge idle\" to hide the idle notification", Toast.LENGTH_LONG).show()
        startActivity(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, Notifications.CH_IDLE)
        )
    }


    private fun render(status: AirBridgeEngine.Status) {
        tvStatus.text = when (status.state) {
            AirBridgeEngine.State.OFF -> "AirBridge is off"
            AirBridgeEngine.State.STARTING -> "Starting..."
            AirBridgeEngine.State.ADVERTISING -> "On. Waiting for a Mac to connect"
            AirBridgeEngine.State.CONNECTED -> "Connected to ${status.peerName ?: "a Mac"}"
            AirBridgeEngine.State.BLUETOOTH_OFF -> "On, but Bluetooth is off. Turn it on."
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoStart(intent)
    }

    /** The tile opened the app: do the same as the "Turn on" button. */
    private fun handleAutoStart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) != true) return
        intent.removeExtra(EXTRA_AUTO_START)      // so it only runs once
        turnOn()
    }
    
}