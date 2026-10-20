package com.jaingopal.airbridge

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/** Target of the long-press shortcuts. No screen: it disconnects the Mac and closes. */
class ShortcutActivity : Activity() {
    companion object { const val EXTRA_ID = "mac_id" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID)
        val engine = AirBridgeEngine.current
        val message = when {
            id == null || engine == null || !engine.isConnectedTo(id) -> "Not connected"
            AirBridgeEngine.progressText.isNotEmpty() -> "A transfer is running. Cancel it first."
            else -> { engine.disconnectMac(); "Disconnecting..." }
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        finish()
    }
}