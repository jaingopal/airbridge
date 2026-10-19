package com.jaingopal.airbridge

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * Makes "AirBridge" appear in the Share menu of other apps (Gallery, Files, ...).
 *
 * It has no screen of its own (see the transparent theme in the manifest). It opens the shared file
 * at once, hands it to the engine to offer to the connected Mac, shows the security-code window, and
 * closes.
 */
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        finish()
    }

    private fun handle(intent: Intent) {
        val uri = sharedUri(intent)
        if (uri == null) {
            toast("There is no file to send")
            return
        }

        val engine = AirBridgeEngine.current
        if (engine == null) {
            toast("AirBridge is off. Turn it on from Quick Settings or the app.")
            return
        }

        // Open the file NOW. The permission to read a shared file ends when this screen closes.
        val opened = FileSource.open(this, uri)
        if (opened == null) {
            toast("Can't read that file")
            return
        }

        val started = engine.offerFile(opened.fd, opened.name, opened.size)
        if (started == null) {
            opened.fd.close()
            toast("No Mac is connected, or another transfer is running")
            return
        }

        val peer = AirBridgeEngine.status.peerName ?: "the Mac"
        startActivity(CodeActivity.sendIntent(this, started.sessionId, started.code, peer, opened.name, opened.size))
    }

    private fun sharedUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}