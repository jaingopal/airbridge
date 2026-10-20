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
import android.net.Uri
import android.provider.OpenableColumns 
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.PickVisualMediaRequest
import android.widget.LinearLayout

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
    private lateinit var savedMacsSection: View
    private lateinit var savedMacsList: LinearLayout     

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
    private val picked = ArrayList<Uri>()

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        for (u in uris) if (u !in picked) picked.add(u)
        if (picked.isNotEmpty()) showPickedDialog()
    }

    // NEW: right below pickFiles
    private val pickMedia = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(Limits.MAX_FILES)
    ) { uris ->
        for (u in uris) if (u !in picked && picked.size < Limits.MAX_FILES) picked.add(u)
        if (picked.isNotEmpty()) showPickedDialog()
    }

    private fun displayName(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) { null } ?: (uri.lastPathSegment ?: "file")

    private fun showPickedDialog() {
        val names = picked.joinToString("\n") { "• " + displayName(it) }
        val canAddMore = picked.size < Limits.MAX_FILES
        val builder = AlertDialog.Builder(this)
            .setTitle("${picked.size} of ${Limits.MAX_FILES} files selected")
            .setMessage(names)
            .setCancelable(false)
            .setPositiveButton("Send") { _, _ ->
                val list = ArrayList(picked)
                picked.clear()
                FileSource.offer(this, list)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("Cancel") { _, _ -> picked.clear() }
        if (canAddMore) builder.setNeutralButton("Add more") { _, _ -> chooseSource() }
        builder.show()
    }

    private fun chooseSource() {
        AlertDialog.Builder(this)
            .setItems(arrayOf("Photos and videos", "Other files")) { _, which ->
                if (which == 0) {
                    pickMedia.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                    )
                } else {
                    pickFiles.launch(arrayOf("*/*"))
                }
            }
            .show()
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
        savedMacsSection = findViewById(R.id.savedMacsSection)
        savedMacsList = findViewById(R.id.savedMacsList)

        swPower.setOnClickListener {
            if (swPower.isChecked) turnOn() else AirBridgeService.stop(this)
        }

        btnSend.setOnClickListener {
            picked.clear()
            chooseSource()
        }
        btnCancelTransfer.setOnClickListener { AirBridgeEngine.current?.cancelTransfer() }
        findViewById<Button>(R.id.btnHideIdle).setOnClickListener { openIdleNotificationSettings() }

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

    private fun renderSavedMacs() {
        val engine = AirBridgeEngine.current
        val connectedId = engine?.connectedDeviceId()
        val macs = KnownMacs.all(this).toList().sortedByDescending { it.first == connectedId }
        savedMacsSection.visibility = if (macs.isEmpty()) View.GONE else View.VISIBLE
        savedMacsList.removeAllViews()
        for ((id, name) in macs) {
            val connected = id == connectedId
            val row = layoutInflater.inflate(R.layout.item_saved_mac, savedMacsList, false)
            row.findViewById<TextView>(R.id.tvMacName).apply {
                text = name
                setTextColor(getColor(if (connected) R.color.ab_accent else R.color.ab_muted))
            }
            row.findViewById<Button>(R.id.btnDisconnectMac).apply {
                isEnabled = connected && !transferring
                alpha = if (isEnabled) 1f else 0.4f
                setOnClickListener { AirBridgeEngine.current?.disconnectMac() }
            }
            row.findViewById<Button>(R.id.btnForget).apply {
                isEnabled = !connected
                setOnClickListener {
                    KnownMacs.remove(this@MainActivity, id)
                    ShareTargets.sync(this@MainActivity, AirBridgeEngine.current?.connectedDeviceId())
                    renderSavedMacs()
                }
            }
            savedMacsList.addView(row)
        }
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
        renderSavedMacs() 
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

    /** First start only: opens the channel settings once. */
    private fun offerToHideIdleNotification() {
        if (Prefs.askedHideIdle(this)) return
        Notifications.createChannels(this)
        val manager = getSystemService(NotificationManager::class.java)
        val blocked = manager.getNotificationChannel(Notifications.CH_IDLE)?.importance ==
            NotificationManager.IMPORTANCE_NONE
        if (blocked) return
        Prefs.setAskedHideIdle(this)
        Toast.makeText(this, "Switch off \"AirBridge idle\" to hide the idle notification", Toast.LENGTH_LONG).show()
        openIdleNotificationSettings()
    }

    /** Opens the "AirBridge idle" notification settings, any time. */
    private fun openIdleNotificationSettings() {
        Notifications.createChannels(this)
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
        renderSavedMacs()
    }

    /** "Send a file" works only when a Mac is connected and no transfer is running. */
    private fun updateSendButton(status: AirBridgeEngine.Status) {
        btnSend.isEnabled = status.state == AirBridgeEngine.State.CONNECTED && !transferring
    }
}