package dev.meniscus.app

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

// =============================================================== views

/** Reads only lock-free atomics from [Telemetry]; ticks at 2 Hz and never feeds the FPS counter. */
class TelemetryHudView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 11 * d; typeface = android.graphics.Typeface.MONOSPACE }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB0000000.toInt() }
    private var l1 = ""; private var l2 = ""
    private val tick = object : Runnable {
        override fun run() { refresh(); postDelayed(this, 500) }
    }

    private fun refresh() {
        val m = when (Telemetry.mode.get()) { Prefs.RENDER_2D -> "2D"; Prefs.RENDER_OFF -> "OFF"; else -> "3D" }
        l1 = String.format(Locale.US, "%s  %.1f FPS", m, Telemetry.fps())
        val p = Telemetry.latencyMs()
        l2 = if (p == null) "P50 --  P95 --" else String.format(Locale.US, "P50 %.1f  P95 %.1f ms", p[0], p[1])
        requestLayout(); invalidate()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); postDelayed(tick, 500) }
    override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = max(text.measureText(l1), text.measureText(l2)) + 16 * d
        setMeasuredDimension(w.roundToInt(), (text.textSize * 2 + 22 * d).roundToInt())
    }

    override fun onDraw(c: Canvas) {
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 8 * d, 8 * d, bg)
        c.drawText(l1, 8 * d, 8 * d + text.textSize, text)
        c.drawText(l2, 8 * d, 12 * d + text.textSize * 2, text)
    }
}

class FilmstripView(
    context: Context,
    thumbs: List<Bitmap?>,
    labels: List<String>,
    onPick: (Int) -> Unit,
) : LinearLayout(context) {
    init {
        val d = resources.displayMetrics.density
        orientation = HORIZONTAL
        setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
        background = GradientDrawable().apply { setColor(0xE6121212.toInt()); cornerRadius = 18 * d }
        thumbs.forEachIndexed { i, t ->
            val cell = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            val w = (84 * d).toInt()
            val h = if (t != null) w * t.height / t.width else (w * 2.1f).toInt()
            val iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                if (t != null) setImageBitmap(t) else setBackgroundColor(0xFF333333.toInt())
            }
            cell.addView(iv, LayoutParams(w, h))
            cell.addView(TextView(context).apply {
                text = if (t != null) labels[i] else "missed"
                setTextColor(Color.WHITE); textSize = 11f; gravity = Gravity.CENTER
            })
            cell.setOnClickListener { if (t != null) onPick(i) }
            addView(cell, LayoutParams(w, LayoutParams.WRAP_CONTENT).apply { marginEnd = (8 * d).toInt() })
        }
    }
}

// =============================================================== service

class MeniscusService : AccessibilityService() {

    companion object {
        @Volatile var instance: MeniscusService? = null
        private const val DT_MS = 300L
        private const val HOLD_MS = 280L
        private const val DRAG_DP = 18
        private const val STRIP_W = 160
        private const val STRIP_H = 240
        private const val TOUCH_W = 38
        private const val TOUCH_H = 96
        private val BURST_OFFSETS = longArrayOf(0L, 55L, 110L)
        private val BURST_LABELS = listOf("0 ms", "+55 ms", "+110 ms")
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var pipeline: ImagePipeline
    private val ring = FrameRing(3)

    private var bezel: FluidBezel? = null
    private var bezelLp: WindowManager.LayoutParams? = null      // 38x96 dp touch target over the bezel (title MeniscusBezel)
    private var touchView: View? = null
    private var stripLp: WindowManager.LayoutParams? = null       // 160x240 dp non-touchable shader strip (title MeniscusStrip)
    private var hud: TelemetryHudView? = null
    private var filmstrip: FilmstripView? = null
    private var currentPkg: String? = null

    private val imePackages by lazy {
        getSystemService(InputMethodManager::class.java).enabledInputMethodList.map { it.packageName }.toSet()
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> main.post { reevaluate() } }

    // gesture state (main thread only)
    private var gen = 0
    private var armed = false            // a single-tap candidate exists (capture in flight or pending)
    private var pending: ImagePipeline.Frame? = null
    private var windowClosed = false
    private var doubleTap = false
    private var ignoreRest = false
    private var dragging = false
    private var holdFired = false
    private var burstActive = false
    private var burstDone = 0
    private var firstDown = 0L
    private var downRawY = 0f
    private var startY = 0
    private var cooldownUntil = 0L        // uptimeMillis; taps before this belong to a finished double-tap

    // ------------------------------------------------------------ lifecycle

    override fun onServiceConnected() {
        instance = this
        Prefs.init(this)
        wm = getSystemService(WindowManager::class.java)
        pipeline = ImagePipeline(applicationContext)
        serviceInfo = serviceInfo?.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            notificationTimeout = 0
        }
        Prefs.sp(this).registerOnSharedPreferenceChangeListener(prefListener)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        detach()
        pipeline.shutdown()
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == "com.android.systemui" || pkg in imePackages) return          // shade/IME don't change the app
        if (pkg == packageName && e.className?.toString()?.endsWith(".MainActivity") != true) return // own overlays
        if (pkg == currentPkg) return
        currentPkg = pkg
        reevaluate()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        main.post { if (bezel != null) { relayout(); dismissFilmstrip() } }
    }

    // ------------------------------------------------------------ attach / detach

    private fun reevaluate() {
        val pkg = currentPkg
        val should = Prefs.mode(this) != Prefs.RENDER_OFF && pkg != null && pkg in Prefs.whitelist(this)
        if (should) attach() else detach()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attach() {
        if (!Settings.canDrawOverlays(this)) return
        if (bezel == null) {
            val y = anchorY()
            // 1) wide strip that only draws: the metaball can stretch freely, it never intercepts a touch
            val strip = FluidBezel(this)
            val slp = overlayParams(dp(STRIP_W), dp(STRIP_H), Gravity.TOP or Gravity.RIGHT, touchable = false, title = "MeniscusStrip")
            slp.y = stripY(y)
            wm.addView(strip, slp)
            // 2) small invisible touch target over the bezel
            val t = View(this)
            t.setOnTouchListener { _, ev -> onBezelTouch(ev) }
            val tlp = overlayParams(dp(TOUCH_W), dp(TOUCH_H), Gravity.TOP or Gravity.RIGHT, touchable = true, title = "MeniscusBezel")
            tlp.y = y
            wm.addView(t, tlp)
            bezel = strip; stripLp = slp; touchView = t; bezelLp = tlp
        }
        applyLook()
        relayout()
    }

    private fun detach() {
        gen++
        main.removeCallbacksAndMessages(null)
        armed = false; pending?.bitmap?.recycle(); pending = null
        burstActive = false; ring.clear()
        dismissFilmstrip()
        bezel?.engine?.stop()
        bezel?.let { runCatching { wm.removeViewImmediate(it) } }
        touchView?.let { runCatching { wm.removeViewImmediate(it) } }
        hud?.let { runCatching { wm.removeViewImmediate(it) } }
        bezel = null; stripLp = null; touchView = null; bezelLp = null; hud = null
    }

    private fun applyLook() {
        val m = Prefs.mode(this)
        Telemetry.mode.set(m)
        bezel?.engine?.refreshMode()
        if (Prefs.hud(this)) {
            if (hud == null) {
                val v = TelemetryHudView(this)
                val lp = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.LEFT, touchable = false, title = "MeniscusHud")
                lp.x = dp(8); lp.y = dp(56)
                wm.addView(v, lp); hud = v
            }
        } else {
            hud?.let { runCatching { wm.removeViewImmediate(it) } }; hud = null
        }
    }

    private fun relayout() {
        placeAt(anchorY())
    }

    private fun stripY(touchY: Int) = touchY + dp(TOUCH_H) / 2 - dp(STRIP_H) / 2

    /** Moves the touch target and the shader strip together (touchY = top of the touch target). */
    private fun placeAt(touchY: Int) {
        val t = touchView; val tl = bezelLp; val s = bezel; val sl = stripLp
        if (t == null || tl == null || s == null || sl == null) return
        tl.y = touchY; sl.y = stripY(touchY)
        runCatching { wm.updateViewLayout(t, tl) }
        runCatching { wm.updateViewLayout(s, sl) }
    }

    /** Touch-target coordinates -> shader-strip coordinates (the strip is right-docked). */
    private fun stripX(ev: MotionEvent) = ev.rawX - (wm.currentWindowMetrics.bounds.width() - dp(STRIP_W))
    private fun stripYOf(ev: MotionEvent) = ev.rawY - (stripLp?.y ?: 0)

    private fun overlayParams(w: Int, h: Int, grav: Int, touchable: Boolean, title: String): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = grav
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            fitInsetsTypes = 0
            setTitle(title)
        }
    }

    private fun isLandscape() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun anchorY(): Int {
        val dispH = wm.currentWindowMetrics.bounds.height()
        val y = (Prefs.edgeY(isLandscape()) * dispH).toInt() - dp(TOUCH_H) / 2      // fraction = bezel centre
        return y.coerceIn(0, max(0, dispH - dp(TOUCH_H)))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun setOverlayAlpha(a: Float) { bezel?.alpha = a; hud?.alpha = a }

    // ------------------------------------------------------------ gestures

    private val holdRunnable = Runnable {
        if (dragging || ignoreRest) return@Runnable
        holdFired = true
        armed = false
        pending?.bitmap?.recycle(); pending = null
        gen++                                  // orphan the tap capture still in flight
        startBurst()
    }

    private val commitRunnable = Runnable { windowClosed = true; tryCommit() }

    private fun onBezelTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val now = SystemClock.uptimeMillis()
                if (now < cooldownUntil) return true                // 3rd+ tap of a rapid sequence: swallow
                if (armed && now - firstDown <= DT_MS) {            // 2nd tap inside the window
                    doubleTap = true; ignoreRest = true
                    cooldownUntil = now + DT_MS + 50
                    main.removeCallbacks(commitRunnable)
                    tryCommit()
                    return true
                }
                if (burstActive) return true
                dismissFilmstrip()
                gen++
                armed = true; windowClosed = false; doubleTap = false; ignoreRest = false
                dragging = false; holdFired = false
                pending?.bitmap?.recycle(); pending = null
                firstDown = now
                downRawY = ev.rawY
                startY = bezelLp?.y ?: 0
                bezel?.engine?.touchDown(stripX(ev), stripYOf(ev), ev.eventTime * 1_000_000L)
                val g = gen
                captureNow { f ->                                  // tap == ACTION_DOWN, no waiting for ACTION_UP
                    if (g != gen) { f?.bitmap?.recycle(); return@captureNow }
                    if (f == null) { armed = false; toast("Screenshot throttled"); return@captureNow }
                    pending = f
                    tryCommit()
                }
                main.postDelayed(holdRunnable, HOLD_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) bezel?.engine?.touchMove(stripX(ev), stripYOf(ev), ev.eventTime * 1_000_000L)
                if (ignoreRest || holdFired) return true
                val dy = ev.rawY - downRawY
                if (!dragging && abs(dy) > dp(DRAG_DP)) {
                    dragging = true
                    main.removeCallbacks(holdRunnable)
                    gen++; armed = false
                    pending?.bitmap?.recycle(); pending = null
                }
                if (dragging) {
                    val dispH = wm.currentWindowMetrics.bounds.height()
                    placeAt((startY + dy).toInt().coerceIn(0, max(0, dispH - dp(TOUCH_H))))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                bezel?.engine?.touchUp()
                main.removeCallbacks(holdRunnable)
                when {
                    dragging -> bezelLp?.let { Prefs.setEdgeY(isLandscape(), (it.y + dp(TOUCH_H) / 2).toFloat() / wm.currentWindowMetrics.bounds.height()) }
                    holdFired || ignoreRest -> Unit
                    armed -> main.postDelayed(commitRunnable, max(0L, firstDown + DT_MS - SystemClock.uptimeMillis()))
                }
                dragging = false
            }
        }
        return true
    }

    private fun tryCommit() {
        val f = pending ?: return
        if (!armed || !(windowClosed || doubleTap)) return
        armed = false; pending = null
        pipeline.saveAsync(f, Prefs.autoCrop(this), subtitle = doubleTap) { uri ->
            main.post { toast(if (uri != null) "Saved to Pictures/Meniscus" else "Save failed") }
        }
    }

    /** Alpha goes to 0 synchronously, in the same call stack as the screenshot request. */
    private fun captureNow(onFrame: (ImagePipeline.Frame?) -> Unit) {
        setOverlayAlpha(0f)
        pipeline.capture(this) { f ->
            main.post {
                if (!burstActive) setOverlayAlpha(1f)
                onFrame(f)
            }
        }
    }

    // ------------------------------------------------------------ hold burst + filmstrip

    private fun startBurst() {
        burstActive = true; burstDone = 0
        ring.clear()
        val g = gen
        BURST_OFFSETS.forEach { off ->
            main.postDelayed({
                if (g != gen || bezel == null) return@postDelayed
                captureNow { f ->
                    if (g != gen) { f?.bitmap?.recycle(); return@captureNow }
                    ring.put(f)
                    if (++burstDone == BURST_OFFSETS.size) finishBurst()
                }
            }, off)
        }
    }

    private fun finishBurst() {
        burstActive = false
        setOverlayAlpha(1f)
        val frames = ring.snapshot()
        if (frames.none { it != null }) { toast("Burst throttled by the system"); ring.clear(); return }
        pipeline.buildThumbs(frames, dp(84)) { thumbs -> main.post { showFilmstrip(thumbs) } }
    }

    private fun showFilmstrip(thumbs: List<Bitmap?>) {
        if (bezel == null) { ring.clear(); return }
        dismissFilmstrip(keepFrames = true)
        val v = FilmstripView(this, thumbs, BURST_LABELS) { idx ->
            val f = ring.snapshot().getOrNull(idx)
            if (f != null) {
                val keep = f
                ring.clearExcept(keep) // ownership of keep moves to the save path
                pipeline.saveAsync(keep, Prefs.autoCrop(this), subtitle = false) { uri ->
                    main.post { toast(if (uri != null) "Saved to Pictures/Meniscus" else "Save failed") }
                }
            }
            dismissFilmstrip()
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(96); setTitle("MeniscusFilmstrip") }
        v.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_OUTSIDE) { dismissFilmstrip(); true } else false }
        wm.addView(v, lp)
        filmstrip = v
        main.postDelayed({ if (filmstrip === v) dismissFilmstrip() }, 8000)
    }

    private fun dismissFilmstrip(keepFrames: Boolean = false) {
        filmstrip?.let { runCatching { wm.removeViewImmediate(it) } }
        filmstrip = null
        if (!keepFrames) ring.clear()
    }
}
