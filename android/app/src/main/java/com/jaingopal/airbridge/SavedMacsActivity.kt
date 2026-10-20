package com.jaingopal.airbridge

import android.app.Activity
import android.content.Context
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
 * Opened by a long press on the Quick Settings tile. Styled like the system Bluetooth dialog:
 * medium title, one bordered rounded panel (switch, saved Macs, Open app / Done).
 * Tapping outside the panel closes it. It redraws live while it is open.
 */
class SavedMacsActivity : Activity(), AirBridgeEngine.Listener {

    private lateinit var panel: LinearLayout

    private val PANEL = Color.parseColor("#1C1C1E")
    private val BORDER = Color.parseColor("#2E2E31")
    private val DIVIDER = Color.parseColor("#2E2E31")
    private val WHITE = Color.parseColor("#F2F2F2")
    private val GREY = Color.parseColor("#9A9A9F")
    private val BLUE = Color.parseColor("#4C8DFF")
    private val SOFT_RED = Color.parseColor("#E5736F")

    /** A ScrollView that stops growing at [maxPx], so the buttons below it stay on screen. */
    private class MaxHeightScrollView(context: Context, private val maxPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(maxPx, MeasureSpec.AT_MOST)
            )
        }
    }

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
            background = GradientDrawable().apply {
                setColor(PANEL)
                cornerRadius = dp(32).toFloat()
                setStroke(dp(1), BORDER)
            }
            isClickable = true                      // taps on the panel must not close the window
        }

        val title = TextView(this).apply {
            text = "AirBridge"
            textSize = 34f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(32))
        }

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

        val blurOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(if (blurOk) "#B3000000" else "#EB000000"))
            setOnClickListener { finish() }
            addView(scroll)
        })
        if (blurOk) {
            try { window.setBackgroundBlurRadius(60) } catch (_: Exception) {}
        }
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
            else -> "On"
        }
        val subText = when (status.state) {
            AirBridgeEngine.State.ADVERTISING -> "Waiting for a Mac"
            AirBridgeEngine.State.CONNECTED -> "Connected to ${status.peerName ?: "a Mac"}"
            AirBridgeEngine.State.BLUETOOTH_OFF -> "Bluetooth is off"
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
            addView(label(statusText, 20f, WHITE, medium = true))
            if (subText != null) {
                addView(label(subText, 13f, GREY).apply { setPadding(0, dp(2), 0, 0) })
            }
        }
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(20))
            addView(headerText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(power)
        })
        panel.addView(divider(dp(28)))

        // Saved Macs
        panel.addView(label("Saved Macs", 14f, GREY, medium = true).apply { setPadding(dp(28), dp(20), dp(28), dp(6)) })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val macs = KnownMacs.all(this).toList().sortedByDescending { it.first == connectedId }
        if (macs.isEmpty()) {
            list.addView(label("No saved Macs yet.\nA Mac is saved after you accept it.", 14f, GREY)
                .apply { setPadding(dp(28), dp(8), dp(28), dp(20)) })
        }
        for ((id, name) in macs) list.addView(macRow(id, name, id == connectedId, transferring))

        val maxList = (resources.displayMetrics.heightPixels * 0.4f).toInt()
        panel.addView(MaxHeightScrollView(this, maxList).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        })

        // Bottom buttons
        panel.addView(divider(0))
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(bottomButton("Open app") {
                startActivity(Intent(this@SavedMacsActivity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                finish()
            }, LinearLayout.LayoutParams(0, dp(68), 1f))
            addView(View(context).apply { setBackgroundColor(DIVIDER) }, LinearLayout.LayoutParams(1, dp(28)))
            addView(bottomButton("Done") { finish() }, LinearLayout.LayoutParams(0, dp(68), 1f))
        })
    }

    private fun macRow(id: String, name: String, connected: Boolean, transferring: Boolean): View {
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_laptop)
            setColorFilter(if (connected) BLUE else WHITE)
        }
        val labels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(name, 19f, if (connected) BLUE else WHITE).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (connected) {
                addView(label(if (transferring) "Transferring..." else "Connected · Tap to disconnect", 13f, GREY)
                    .apply { setPadding(0, dp(2), 0, 0) })
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(68)
            setPadding(dp(28), dp(8), dp(24), dp(8))
            addView(icon, LinearLayout.LayoutParams(dp(28), dp(28)))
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
                addView(label("Forget", 14f, SOFT_RED, medium = true).apply {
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

    private fun label(value: String, sp: Float, color: Int, medium: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    }

    private fun bottomButton(text: String, onClick: () -> Unit) = label(text, 19f, WHITE, medium = true).apply {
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