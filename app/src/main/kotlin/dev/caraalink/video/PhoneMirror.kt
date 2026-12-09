package dev.caraalink.video

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Surface

/**
 * The phone's screen, captured with the driver's consent, drawn into the car display's mirror
 * view. One virtual display per projection (Android 14 refuses a second), so a new car surface
 * is swapped in rather than the display recreated. Keeps the phone screen on meanwhile: a
 * screen that turns off captures black.
 */
class PhoneMirror(
    context: Context,
    private val projection: MediaProjection,
    private val onEnded: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var display: VirtualDisplay? = null
    private var stopped = false

    @Suppress("DEPRECATION")
    private val screenOn = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "AABridge:mirror")
        .apply { setReferenceCounted(false) }

    init {
        // Android 14 requires a callback before the first virtual display.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (stopped) return
                release()
                onEnded()
            }
        }, main)
        screenOn.acquire(MAX_SCREEN_ON_MS)
    }

    /** The car view's surface came or went; [w]x[h] is its size in car pixels. */
    fun attach(surface: Surface?, w: Int, h: Int) {
        if (stopped) return
        val existing = display
        when {
            existing != null -> {
                if (surface != null) existing.resize(w, h, dpi(w, h))
                existing.surface = surface
            }
            surface != null -> display = projection.createVirtualDisplay(
                "AABridgeMirror", w, h, dpi(w, h),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, main,
            )
        }
    }

    fun stop() {
        if (stopped) return
        release()
        runCatching { projection.stop() }
    }

    private fun release() {
        stopped = true
        display?.release()
        display = null
        if (screenOn.isHeld) screenOn.release()
    }

    private fun dpi(w: Int, h: Int) = (minOf(w, h) / 720f * 213).toInt().coerceIn(120, 320)

    private companion object {
        /** A wake lock should never be unbounded; a parked video break is well under this. */
        const val MAX_SCREEN_ON_MS = 4 * 60 * 60 * 1000L
    }
}
