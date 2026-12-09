package dev.caraalink.video

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Car-side view while the phone screen is mirrored (parked only). The capture scales the phone's
 * screen into this view, letterboxed, so a landscape full-screen video fills the car screen.
 * Car touches are not forwarded: an app can't inject touches into other apps.
 */
class MirrorPresentation(
    context: Context,
    display: Display,
    private val onSurface: (Surface?, Int, Int) -> Unit,
) : Presentation(context, display) {

    private var surface: Surface? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val hint = TextView(context).apply {
            setText(dev.caraalink.R.string.car_mirror_starting)
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val texture = TextureView(context)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                st.setDefaultBufferSize(w, h)
                surface = Surface(st)
                onSurface(surface, w, h)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                st.setDefaultBufferSize(w, h)
                onSurface(surface, w, h)
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                onSurface(null, 0, 0)
                surface?.release()
                surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                if (hint.visibility != View.GONE) hint.visibility = View.GONE
            }
        }
        root.addView(texture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(hint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }
}
