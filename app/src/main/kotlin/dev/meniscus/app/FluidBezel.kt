package dev.meniscus.app

import android.content.Context
import android.content.res.Configuration
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

/**
 * The bezel overlay: [Shaders.create] renderer (AGSL on API 33+, GLES30 below) driven by [FluidEngine].
 * Idle = engine stopped = no frames = 0 FPS. Every rendered frame is counted for the HUD.
 */
class FluidBezel(context: Context, private val side: Int = 1) : FrameLayout(context) {   // side 1 = right edge, 0 = left

    private val inner: MercuryRenderer = Shaders.create(context)
    private val counting = object : MercuryRenderer {
        override val view: View get() = inner.view
        override fun render(s: FluidState) { Telemetry.onFrame(); inner.render(s) }
    }
    val engine = FluidEngine(counting)

    init {
        Prefs.init(context)
        addView(inner.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w > 0 && h > 0) {
            val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            engine.configure(w, h, side, resources.displayMetrics.density, land, 0.5f)   // docked on the chosen edge, ball at mid-height
        }
    }

    /** The service owns all touch handling; children never see events. */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    override fun onDetachedFromWindow() { engine.stop(); super.onDetachedFromWindow() }
}
