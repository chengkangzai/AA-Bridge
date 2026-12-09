package dev.caraalink

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.util.Log
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.service.UsbLinkForegroundService

/**
 * Invisible target for the car's USB_ACCESSORY_ATTACHED intent: starts the car
 * session in the background and closes, so plugging in doesn't put AA Bridge's
 * screen over whatever the phone was showing. Being briefly in the foreground
 * is what lets it start the microphone-type foreground service.
 *
 * Falls back to [MainActivity] while setup is unfinished (no mic permission),
 * since the driver has to see the setup screen then.
 */
class UsbAttachActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent, savedInstanceState != null)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent, false)
        finish()
    }

    private fun handle(intent: Intent?, recreated: Boolean) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "setup unfinished, opening the app")
            startActivity(Intent(intent).setClass(this, MainActivity::class.java))
            return
        }
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (dev.caraalink.ui.isRepeatedAttach(recreated || fromRecents, ConnectionStateHolder.snapshot)) return
        @Suppress("DEPRECATION")
        val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        Log.i(TAG, "car attached, starting the session in the background")
        startForegroundService(
            Intent(this, UsbLinkForegroundService::class.java)
                .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
                .putExtra(UsbManager.EXTRA_ACCESSORY, accessory),
        )
    }

    private companion object {
        const val TAG = "UsbAttachActivity"
    }
}
