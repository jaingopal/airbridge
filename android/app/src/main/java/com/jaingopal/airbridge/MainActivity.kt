package com.jaingopal.airbridge

import android.app.NotificationManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

/**
 * The app screen: a window onto the service. Status card, Turn on/off, Send a file,
 * transfer progress, and an optional debug log.
 */
class MainActivity : AppCompatActivity(), AirBridgeEngine.Listener {

    companion object {
        const val EXTRA_AUTO_START = "auto_start"

        private val GREY = Color.parseColor("#888888")
        private val AMBER = Color.parseColor("#F5A623")
        private val BLUE = Color.parseColor("#2F80ED")
        private val GREEN = Color.parseColor("#27AE60")
        private val RED = Color.parseColor("#EB5757")
    }

    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvStatusSub: TextView
    private lateinit var swPower: SwitchCompat
    private lateinit var statusCard: View
    private lateinit var btnSend: Button
    private lateinit var btnCancelTransfer: Button
    private lateinit var progressCard: View
    private lateinit var tvProgress: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var logSection: View
    private lateinit var swLog: SwitchCompat
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView

    private var transferring = false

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
            render(AirBridgeEngine.status)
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

        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        tvStatusSub = findViewById(R.id.tvStatusSub)
        swPower = findViewById(R.id.swPower)
        statusCard = findViewById(R.id.statusCard)
        statusCard.setOnClickListener { swPower.performClick() }
        btnSend = findViewById(R.id.btnSend)
        btnCancelTransfer = findViewById(R.id.btnCancelTransfer)
        progressCard = findViewById(R.id.progressCard)
        tvProgress = findViewById(R.id.tvProgress)
        progressBar = findViewById(R.id.progressBar)
        logSection = findViewById(R.id.logSection)
        swLog = findViewById(R.id.swLog)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)

        swPower.setOnClickListener {
            if (swPower.isChecked) turnOn() else AirBridgeService.stop(this)
        }

        btnSend.setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        btnCancelTransfer.setOnClickListener { AirBridgeEngine.current?.cancelTransfer() }

        setupLogSection()

        if (savedInstanceState == null) handleAutoStart(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoStart(intent)
    }

    override fun onStart() {
        super.onStart()
        AirBridgeEngine.addListener(this)
        if (AirBridgeLog.ENABLED) AirBridgeLog.addListener(logListener)
        refreshLog()
        render(AirBridgeEngine.status)
        renderProgress(AirBridgeEngine.progressText)
    }

    override fun onStop() {
        AirBridgeEngine.removeListener(this)
        AirBridgeLog.removeListener(logListener)
        super.onStop()
    }

    // ------------------------------------------------------------------ debug log

    private fun setupLogSection() {
        if (!AirBridgeLog.ENABLED) {
            logSection.visibility = View.GONE
            return
        }
        swLog.isChecked = Prefs.showLog(this)
        scrollLog.visibility = if (swLog.isChecked) View.VISIBLE else View.GONE
        swLog.setOnCheckedChangeListener { _, checked ->
            Prefs.setShowLog(this, checked)
            scrollLog.visibility = if (checked) View.VISIBLE else View.GONE
            if (checked) refreshLog()
        }
    }

    private fun refreshLog() {
        if (!AirBridgeLog.ENABLED) return
        tvLog.text = AirBridgeLog.snapshot().joinToString("\n")
        scrollLog.post { scrollLog.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    // ------------------------------------------------------------------ engine callbacks

    override fun onStatusChanged(status: AirBridgeEngine.Status) = render(status)

    override fun onProgress(text: String) = renderProgress(text)

    private fun renderProgress(text: String) {
        transferring = text.isNotEmpty()
        progressCard.visibility = if (transferring) View.VISIBLE else View.GONE
        tvProgress.text = text

        // Text like "42%  ..." has a percentage. Anything else ("Setting up...") is shown as a spinner bar.
        val percent = if ('%' in text) text.substringBefore('%').trim().toIntOrNull() else null
        if (percent == null) {
            if (!progressBar.isIndeterminate) progressBar.isIndeterminate = true
        } else {
            if (progressBar.isIndeterminate) progressBar.isIndeterminate = false
            progressBar.progress = percent
        }
        updateSendButton(AirBridgeEngine.status)
    }

    // ------------------------------------------------------------------ actions

    /** The tile opened the app: do the same as the "Turn on" button. */
    private fun handleAutoStart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) != true) return
        intent.removeExtra(EXTRA_AUTO_START)
        turnOn()
    }

    private fun turnOn() {
        val missing = Permissions.missing(this)
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray()) else startIfReady()
    }

    private fun startIfReady() {
        if (!Permissions.bluetoothEnabled(this)) {
            Toast.makeText(this, "Turn on Bluetooth first", Toast.LENGTH_LONG).show()
            render(AirBridgeEngine.status)
            return
        }
        AirBridgeService.start(this)
        offerToHideIdleNotification()
    }

    /** Opens the "AirBridge idle" channel settings once, so the user can switch it off. */
    private fun offerToHideIdleNotification() {
        if (Prefs.askedHideIdle(this)) return
        Notifications.createChannels(this)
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

    /** Card outline lights up in the status colour while AirBridge is on. */
    private fun styleCard(color: Int, on: Boolean) {
        val density = resources.displayMetrics.density
        statusCard.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (on) "#1B2230" else "#181C23"))
            cornerRadius = 20f * density
            setStroke((1.5f * density).toInt(), if (on) color else Color.parseColor("#2C333F"))
        }
    }

    // ------------------------------------------------------------------ drawing

    private fun render(status: AirBridgeEngine.Status) {
        val (color, title, sub) = when (status.state) {
            AirBridgeEngine.State.OFF ->
                Triple(GREY, "AirBridge is off", "Turn on to let your Mac find this phone")
            AirBridgeEngine.State.STARTING ->
                Triple(AMBER, "Starting...", "")
            AirBridgeEngine.State.ADVERTISING ->
                Triple(BLUE, "Waiting for a Mac", "Open AirBridge on your Mac")
            AirBridgeEngine.State.CONNECTED ->
                Triple(GREEN, "Connected", status.peerName ?: "a Mac")
            AirBridgeEngine.State.BLUETOOTH_OFF ->
                Triple(RED, "Bluetooth is off", "Turn it on, then start AirBridge")
        }
        (statusDot.background.mutate() as GradientDrawable).setColor(color)
        styleCard(color, status.state != AirBridgeEngine.State.OFF)
        tvStatus.text = title
        tvStatusSub.text = sub
        tvStatusSub.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE

        swPower.isChecked = status.state != AirBridgeEngine.State.OFF
        updateSendButton(status)
    }

    /** "Send a file" works only when a Mac is connected and no transfer is running. */
    private fun updateSendButton(status: AirBridgeEngine.Status) {
        btnSend.isEnabled = status.state == AirBridgeEngine.State.CONNECTED && !transferring
    }
}