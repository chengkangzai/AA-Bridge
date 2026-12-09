package dev.caraalink

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import dev.caraalink.link.MirrorState
import dev.caraalink.service.UsbLinkForegroundService

/**
 * Invisible step between the notification's "Watch phone on car" and the mirror: refuses unless
 * the car reports parked, otherwise asks Android for screen-capture consent (each time; Android
 * 14 never reuses it) and hands the result to the service.
 */
class MirrorActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (!MirrorState.parked) {
            Toast.makeText(this, R.string.mirror_only_parked, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // The whole screen, not one app: the video app's full-screen player is what the car should show.
        val consent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(consent, REQUEST_CAPTURE)
    }

    @Deprecated("Activity result API needs androidx.activity; this activity stays a plain one.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            startService(
                Intent(this, UsbLinkForegroundService::class.java)
                    .setAction(UsbLinkForegroundService.ACTION_START_MIRROR)
                    .putExtra(UsbLinkForegroundService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(UsbLinkForegroundService.EXTRA_RESULT_DATA, data),
            )
        }
        finish()
    }

    private companion object {
        const val REQUEST_CAPTURE = 1
    }
}
