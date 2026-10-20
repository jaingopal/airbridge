package com.jaingopal.airbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * The pop-up that shows the SECURITY CODE. Small window of its own, can show over the lock screen.
 *
 *  - RECEIVE mode: code + Decline / Accept. "Accept" is the real acceptance.
 *  - SEND mode: code + Cancel, while the phone waits for the Mac to answer.
 *
 * It closes by itself when the offer ends (see Listener.onOfferEnded).
 */
class CodeActivity : Activity(), AirBridgeEngine.Listener {

    companion object {
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_SESSION = "session"
        private const val EXTRA_PEER = "peer"
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_SIZES = "sizes"
        private const val EXTRA_CODE = "code"
        private const val MODE_RECEIVE = "receive"
        private const val MODE_SEND = "send"

        private val TEXT = Color.parseColor("#F2F2F2")
        private val MUTED = Color.parseColor("#9A9A9F")
        private val SOFT_FILL = Color.parseColor("#1FFFFFFF")     // translucent white
        private val CODE_FILL = Color.parseColor("#12FFFFFF")
        private val WHITE_FILL = Color.parseColor("#F2F2F2")
        private val INK = Color.parseColor("#0E0E10")
        private val AMBER = Color.parseColor("#F5A623")

        fun receiveIntent(context: Context, offer: AirBridgeEngine.PendingOffer): Intent =
            base(context, MODE_RECEIVE, offer.sessionId, offer.peerName, offer.files, offer.code)

        fun sendIntent(
            context: Context, sessionId: String, code: String, peerName: String, files: List<OfferFile>
        ): Intent = base(context, MODE_SEND, sessionId, peerName, files, code)

        private fun base(
            context: Context, mode: String, sessionId: String, peer: String, files: List<OfferFile>, code: String
        ): Intent = Intent(context, CodeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_MODE, mode)
            .putExtra(EXTRA_SESSION, sessionId)
            .putExtra(EXTRA_PEER, peer)
            .putExtra(EXTRA_NAMES, files.map { it.name }.toTypedArray())
            .putExtra(EXTRA_SIZES, files.map { it.size }.toLongArray())
            .putExtra(EXTRA_CODE, code)
    }

    private var sessionId = ""
    private var isReceiveMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setFinishOnTouchOutside(false)
        AirBridgeEngine.addListener(this)
        render(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render(intent)
    }

    override fun onOfferEnded(sessionId: String) {
        if (sessionId == this.sessionId) runOnUiThread { finish() }
    }

    override fun onDestroy() {
        if (isReceiveMode && !isChangingConfigurations) {
            AirBridgeEngine.current?.restoreOfferNotification(sessionId)
        }
        AirBridgeEngine.removeListener(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ the window

    private fun render(i: Intent) {
        val engine = AirBridgeEngine.current
        sessionId = i.getStringExtra(EXTRA_SESSION) ?: ""
        val mode = i.getStringExtra(EXTRA_MODE) ?: MODE_RECEIVE
        val peer = i.getStringExtra(EXTRA_PEER) ?: "the other device"
        val names = i.getStringArrayExtra(EXTRA_NAMES) ?: emptyArray()
        val sizes = i.getLongArrayExtra(EXTRA_SIZES) ?: LongArray(0)
        val files = names.indices.map { OfferFile(names[it], sizes.getOrElse(it) { 0L }) }
        val code = i.getStringExtra(EXTRA_CODE) ?: "------"

        if (engine == null || (mode == MODE_RECEIVE && !engine.hasPendingOffer(sessionId))) {
            Toast.makeText(this, "That request is no longer active", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val isReceive = mode == MODE_RECEIVE
        isReceiveMode = isReceive
        if (isReceive) engine.dismissOfferNotification(sessionId)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(32), dp(28), dp(26))
        }

        // Who, and what
        root.addView(label(if (isReceive) "$peer wants to send you" else "Sending to $peer", 14f, MUTED))

        val total = Formatter.formatFileSize(this, files.sumOf { it.size })
        val headline = if (files.size == 1) files[0].name else "${files.size} files"
        root.addView(
            label(headline, 21f, TEXT, family = "sans-serif-medium").apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(10), 0, dp(2))
            }
        )
        root.addView(label(total, 14f, MUTED))
        if (files.size > 1) {
            val shown = files.take(4)
            shown.forEach {
                root.addView(label(it.name, 13f, MUTED).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, dp(6), 0, 0)
                })
            }
            if (files.size > shown.size) {
                root.addView(label("+ ${files.size - shown.size} more", 13f, MUTED).apply { setPadding(0, dp(6), 0, 0) })
            }
        }

        // Security code
        root.addView(
            label("Security code", 12f, MUTED).apply {
                letterSpacing = 0.06f
                setPadding(0, dp(30), 0, dp(10))
            }
        )
        root.addView(
            label(code, 42f, TEXT, family = "monospace").apply {
                letterSpacing = 0.1f
                background = rounded(CODE_FILL, 20)
                setPadding(dp(12), dp(20), dp(12), dp(20))
            },
            LinearLayout.LayoutParams(match, wrap)
        )

        val vpnOn = VpnCheck.active(this)

        root.addView(
            label(
                if (isReceive) "Only accept if $peer shows the same code." else "Waiting for $peer to accept...",
                13f, MUTED
            ).apply { setPadding(dp(8), dp(16), dp(8), if (vpnOn) dp(10) else dp(24)) }
        )

        if (vpnOn) {
            root.addView(
                label("A VPN is running on this phone and may interrupt the transfer. Turn it off first.", 12f, AMBER)
                    .apply { setPadding(dp(8), 0, dp(8), dp(22)) }
            )
        }

        // Buttons
        if (isReceive) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(
                pill("Decline", SOFT_FILL, TEXT) { engine.respond(sessionId, false); finish() },
                LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(5) }
            )
            row.addView(
                pill("Accept", WHITE_FILL, INK, bold = true) { engine.respond(sessionId, true); finish() },
                LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(5) }
            )
            root.addView(row, LinearLayout.LayoutParams(match, wrap))
        } else {
            root.addView(
                pill("Cancel", SOFT_FILL, TEXT) { engine.cancelOutgoing(sessionId); finish() },
                LinearLayout.LayoutParams(match, dp(52))
            )
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    // ------------------------------------------------------------------ small helpers

    private fun label(value: String, sp: Float, color: Int, family: String = "sans-serif") = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        gravity = Gravity.CENTER
        typeface = Typeface.create(family, Typeface.NORMAL)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun pill(title: String, fill: Int, textColor: Int, bold: Boolean = false, onClick: () -> Unit) =
        Button(this).apply {
            text = title
            isAllCaps = false
            textSize = 16f
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            setTextColor(textColor)
            stateListAnimator = null
            background = RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#33808080")),
                rounded(fill, 26),
                null
            )
            setOnClickListener { onClick() }
        }

    private fun rounded(fill: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}