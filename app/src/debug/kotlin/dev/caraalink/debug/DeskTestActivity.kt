package dev.caraalink.debug

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.caraalink.service.UsbLinkForegroundService

/** Starts the service's loopback desk test from the foreground, where a foreground-service start is allowed. */
class DeskTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = Intent(this, UsbLinkForegroundService::class.java)
        // Stopping goes through stopService: a startForegroundService() that never calls startForeground()
        // (no session left to stop) crashes the app after the system's timeout.
        if (intent.getBooleanExtra("stop", false)) stopService(service)
        else startForegroundService(service.setAction(UsbLinkForegroundService.ACTION_DESK_TEST))
        finish()
    }
}
