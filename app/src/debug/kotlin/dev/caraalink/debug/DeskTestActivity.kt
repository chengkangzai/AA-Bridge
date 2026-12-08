package dev.caraalink.debug

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.caraalink.service.UsbLinkForegroundService

/** Starts the service's loopback desk test from the foreground, where a foreground-service start is allowed. */
class DeskTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = if (intent.getBooleanExtra("stop", false)) UsbLinkForegroundService.ACTION_STOP
            else UsbLinkForegroundService.ACTION_DESK_TEST
        startForegroundService(Intent(this, UsbLinkForegroundService::class.java).setAction(action))
        finish()
    }
}
