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
import android.widget.TextView
import android.widget.Toast

/**
 * The pop-up that shows the SECURITY CODE. It is a small window on its own, not part of the app
 * screen, and it can show over the lock screen.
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
        private const val EXTRA_FILE = "file"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_CODE = "code"
        private const val MODE_RECEIVE = "receive"
        private const val MODE_SEND = "send"

        private val CARD = Color.parseColor("#1F242D")
        private val CODE_BG = Color.parseColor("#14203A")
        private val TEXT = Color.parseColor("#E8EAED")
        private val MUTED = Color.parseColor("#9AA0A6")
        private val ACCENT = Color.parseColor("#4C8DFF")
        private val GREEN = Color.parseColor("#27AE60")
        private val RED = Color.parseColor("#EB5757")

        /** Opened from the notification when the user taps Accept (or the notification itself). */
        fun receiveIntent(context: Context, offer: AirBridgeEngine.PendingOffer): Intent =
            base(context, MODE_RECEIVE, offer.sessionId, offer.peerName, offer.fileName, offer.fileSize, offer.code)

        /** Opened right after the phone made an offer. */
        fun sendIntent(
            context: Context, sessionId: String, code: String, peerName: String, fileName: String, size: Long
        ): Intent = base(context, MODE_SEND, sessionId, peerName, fileName, size, code)

        private fun base(
            context: Context, mode: String, sessionId: String, peer: String, file: String, size: Long, code: String
        ): Intent = Intent(context, CodeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_MODE, mode)
            .putExtra(EXTRA_SESSION, sessionId)
            .putExtra(EXTRA_PEER, peer)
            .putExtra(EXTRA_FILE, file)
            .putExtra(EXTRA_SIZE, size)
            .putExtra(EXTRA_CODE, code)
    }

    private var sessionId = ""
    private var isReceiveMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)                 // visible on the lock screen
        setFinishOnTouchOutside(false)          // a stray tap must not dismiss it
        AirBridgeEngine.addListener(this)
        render(intent)
    }

    // The activity is reused (singleTask), so a new offer arrives here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render(intent)
    }

    override fun onOfferEnded(sessionId: String) {
        if (sessionId == this.sessionId) runOnUiThread { finish() }
    }

    override fun onDestroy() {
        // Left the screen without answering (back button, swipe away)? The offer is still pending,
        // so bring the notification back. If it was answered or ended, pendingOffer is already null
        // and this does nothing.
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
        val file = i.getStringExtra(EXTRA_FILE) ?: "file"
        val size = i.getLongExtra(EXTRA_SIZE, 0)
        val code = i.getStringExtra(EXTRA_CODE) ?: "------"

        // Nothing to show if AirBridge was turned off, or the offer has already ended.
        if (engine == null || (mode == MODE_RECEIVE && !engine.hasPendingOffer(sessionId))) {
            Toast.makeText(this, "That request is no longer active", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val isReceive = mode == MODE_RECEIVE
        isReceiveMode = isReceive
        if (isReceive) engine.dismissOfferNotification(sessionId)
        val sizeText = Formatter.formatFileSize(this, size)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(26), dp(24), dp(22))
        }

        // Heading
        root.addView(label(if (isReceive) "INCOMING FILE" else "SENDING FILE", 12f, ACCENT, bold = true, spacing = 0.15f))
        root.addView(label(peer, 22f, TEXT, bold = true).apply { setPadding(0, dp(4), 0, dp(16)) })

        // File card
        val fileCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(CARD, 14)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        fileCard.addView(
            label(file, 15f, TEXT, bold = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
        )
        fileCard.addView(label(sizeText, 13f, MUTED).apply { setPadding(0, dp(2), 0, 0) })
        root.addView(fileCard, LinearLayout.LayoutParams(match, wrap))

        // Security code
        root.addView(
            label("SECURITY CODE", 11f, MUTED, bold = true, spacing = 0.15f).apply { setPadding(0, dp(18), 0, dp(8)) }
        )
        val codeCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = rounded(CODE_BG, 16, ACCENT)
            setPadding(dp(12), dp(16), dp(12), dp(16))
        }
        codeCard.addView(label(code, 44f, TEXT, bold = true, spacing = 0.12f, mono = true))
        root.addView(codeCard, LinearLayout.LayoutParams(match, wrap))

        // Hint
        val hint = if (isReceive) {
            "Accept only if $peer shows exactly the same code."
        } else {
            "$peer must show the same code.\nWaiting for it to accept..."
        }
        root.addView(label(hint, 14f, MUTED).apply { setPadding(0, dp(14), 0, dp(20)) })

        // Buttons
        if (isReceive) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(
                pill("Decline", Color.TRANSPARENT, RED, RED) {
                    engine.respond(sessionId, false)
                    finish()
                },
                LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
            )
            row.addView(
                pill("Accept", GREEN, Color.WHITE, null) {
                    engine.respond(sessionId, true)
                    finish()
                },
                LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(6) }
            )
            root.addView(row, LinearLayout.LayoutParams(match, wrap))
        } else {
            root.addView(
                pill("Cancel", Color.TRANSPARENT, RED, RED) {
                    engine.cancelOutgoing(sessionId)
                    finish()
                },
                LinearLayout.LayoutParams(match, dp(52))
            )
        }
        setContentView(root)
    }

    // ------------------------------------------------------------------ small helpers

    private fun label(
        value: String, sp: Float, color: Int,
        bold: Boolean = false, spacing: Float = 0f, mono: Boolean = false
    ) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        gravity = Gravity.CENTER
        letterSpacing = spacing
        typeface = when {
            mono -> Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun pill(title: String, fill: Int, textColor: Int, stroke: Int?, onClick: () -> Unit) =
        Button(this).apply {
            text = title
            isAllCaps = false
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            stateListAnimator = null
            background = RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
                rounded(fill, 14, stroke),
                null
            )
            setOnClickListener { onClick() }
        }

    private fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}