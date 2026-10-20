package com.jaingopal.airbridge

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Opened by a long press on the Quick Settings tile. Modelled on the system Bluetooth dialog:
 * big title, one rounded panel (switch, saved Macs, Open app / Done). Tapping anywhere outside
 * the panel closes it. It redraws live while it is open.
 */
class SavedMacsActivity : Activity(), AirBridgeEngine.Listener {

    private lateinit var panel: LinearLayout

    private val PANEL = Color.parseColor("#202124")
    private val DIVIDER = Color.parseColor("#34373D")
    private val WHITE = Color.parseColor("#F1F3F4")
    private val GREY = Color.parseColor("#9AA0A6")
    private val BLUE = Color.parseColor("#4C8DFF")
    private val RED = Color.parseColor("#EB5757")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(PANEL); cornerRadius = dp(36).toFloat() }
            isClickable = true                      // taps on the panel must not close the window
        }

        val title = TextView(this).apply {
            text = "AirBridge"
            textSize = 36f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(36))
        }

        // Centered on screen, like the Bluetooth dialog. Taps on empty space close the window.
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(40), dp(20), dp(40))
            setOnClickListener { finish() }
            addView(title)
            addView(panel, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setOnClickListener { finish() }
            addView(column, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#E6000000"))     // dimmed background
            setOnClickListener { finish() }
            addView(scroll)
        })
    }

    override fun onStart() {
        super.onStart()
        AirBridgeEngine.addListener(this)
        render()
    }

    override fun onStop() {
        AirBridgeEngine.removeListener(this)
        super.onStop()
    }

    override fun onStatusChanged(status: AirBridgeEngine.Status) { runOnUiThread { render() } }
    override fun onProgress(text: String) { runOnUiThread { render() } }

    // ------------------------------------------------------------------ drawing

    private fun render() {
        panel.removeAllViews()
        val status = AirBridgeEngine.status
        val connectedId = AirBridgeEngine.current?.connectedDeviceId()
        val transferring = AirBridgeEngine.progressText.isNotEmpty()
        val isOn = status.state != AirBridgeEngine.State.OFF && status.state != AirBridgeEngine.State.BLUETOOTH_OFF

        val statusText = when (status.state) {
            AirBridgeEngine.State.OFF, AirBridgeEngine.State.BLUETOOTH_OFF -> "Off"
            AirBridgeEngine.State.STARTING -> "Starting..."
            AirBridgeEngine.State.ADVERTISING -> "On"
            AirBridgeEngine.State.CONNECTED -> "On"
        }
        val subText = when (status.state) {
            AirBridgeEngine.State.ADVERTISING -> "Waiting for a Mac"
            AirBridgeEngine.State.CONNECTED -> "Connected to ${status.peerName ?: "a Mac"}"
            else -> null
        }

        // Header: status and the on/off switch
        val power = Switch(this).apply {
            thumbDrawable = getDrawable(R.drawable.switch_thumb)
            trackDrawable = getDrawable(R.drawable.switch_track)
            showText = false
            isChecked = isOn
            setOnClickListener { togglePower(isOn) }
        }
        val headerText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(statusText, 24f, WHITE, bold = true))
            if (subText != null) {
                addView(label(subText, 14f, if (connectedId != null) BLUE else GREY).apply { setPadding(0, dp(2), 0, 0) })
            }
        }
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(26), dp(28), dp(22))
            addView(headerText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(power)
        })
        panel.addView(divider(dp(28)))

        // Saved Macs
        panel.addView(label("Saved Macs", 15f, GREY, bold = true).apply { setPadding(dp(28), dp(22), dp(28), dp(8)) })
        val macs = KnownMacs.all(this).toList().sortedByDescending { it.first == connectedId }
        if (macs.isEmpty()) {
            panel.addView(label("No saved Macs yet.\nA Mac is saved after you accept it.", 15f, GREY)
                .apply { setPadding(dp(28), dp(8), dp(28), dp(24)) })
        }
        for ((id, name) in macs) panel.addView(macRow(id, name, id == connectedId, transferring))

        // Bottom buttons
        panel.addView(View(this).apply { setPadding(0, dp(8), 0, 0) })
        panel.addView(divider(0))
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(bottomButton("Open app") {
                startActivity(Intent(this@SavedMacsActivity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                finish()
            }, LinearLayout.LayoutParams(0, dp(72), 1f))
            addView(View(context).apply { setBackgroundColor(DIVIDER) }, LinearLayout.LayoutParams(1, dp(30)))
            addView(bottomButton("Done") { finish() }, LinearLayout.LayoutParams(0, dp(72), 1f))
        })
    }

    private fun macRow(id: String, name: String, connected: Boolean, transferring: Boolean): View {
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_laptop)
            setColorFilter(if (connected) Color.WHITE else GREY)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (connected) BLUE else Color.parseColor("#2E3138"))
            }
        }
        val labels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(name, 20f, if (connected) BLUE else WHITE).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (connected) {
                addView(label(if (transferring) "Transferring..." else "Connected. Tap to disconnect", 14f, GREY)
                    .apply { setPadding(0, dp(2), 0, 0) })
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(76)
            setPadding(dp(28), dp(10), dp(24), dp(10))
            addView(icon, LinearLayout.LayoutParams(dp(46), dp(46)))
            addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(18)
            })
            if (connected) {
                isClickable = true
                setOnClickListener {
                    if (transferring) {
                        Toast.makeText(context, "A transfer is running. Cancel it first.", Toast.LENGTH_SHORT).show()
                    } else {
                        AirBridgeEngine.current?.disconnectMac()
                    }
                }
            } else {
                addView(label("Forget", 15f, RED, bold = true).apply {
                    setPadding(dp(14), dp(12), dp(4), dp(12))
                    setOnClickListener {
                        KnownMacs.remove(this@SavedMacsActivity, id)
                        ShareTargets.sync(this@SavedMacsActivity, AirBridgeEngine.current?.connectedDeviceId())
                        render()
                    }
                })
            }
        }
    }

    private fun togglePower(wasOn: Boolean) {
        if (wasOn) { AirBridgeService.stop(this); return }
        if (!Permissions.allGranted(this) || !Permissions.bluetoothEnabled(this)) {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_AUTO_START, true))
            finish()
        } else {
            AirBridgeService.start(this)
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun label(value: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun bottomButton(text: String, onClick: () -> Unit) = label(text, 20f, WHITE, bold = true).apply {
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun divider(inset: Int) = View(this).apply {
        setBackgroundColor(DIVIDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            marginStart = inset
            marginEnd = inset
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}