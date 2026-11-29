package dev.meniscus.app

import android.accessibilityservice.AccessibilityService
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.provider.MediaStore
import android.view.Display
import java.nio.IntBuffer
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Lock-free telemetry: fixed rings of atomics, no locks, no allocation on the write path. */
object Telemetry {
    private const val LAT_SIZE = 64
    private const val FRAME_SIZE = 128
    private val lat = AtomicLongArray(LAT_SIZE)
    private val latIdx = AtomicInteger()
    private val frameTs = AtomicLongArray(FRAME_SIZE)
    private val frameIdx = AtomicInteger()
    val mode = AtomicInteger(Prefs.RENDER_3D)

    private const val TAG = "MeniscusTelemetry"

    fun recordLatency(ns: Long) {
        lat.set(latIdx.getAndIncrement() and (LAT_SIZE - 1), ns)
        // Off by default (zero cost). verify_release.sh enables it with `setprop log.tag.MeniscusTelemetry DEBUG`
        // to timestamp "frame captured" against the injected touch.
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "capture_ns=$ns")
    }

    /** Called once per rendered frame (FluidBezel). Engine idle => no frames => 0.0 FPS. */
    fun onFrame() { frameTs.set(frameIdx.getAndIncrement() and (FRAME_SIZE - 1), System.nanoTime()) }

    fun fps(): Float {
        val now = System.nanoTime()
        var n = 0
        for (i in 0 until FRAME_SIZE) {
            val t = frameTs.get(i)
            if (t != 0L && now - t <= 1_000_000_000L) n++
        }
        return n.toFloat()
    }

    /** Returns [p50Ms, p95Ms] or null if nothing captured yet. */
    fun latencyMs(): FloatArray? {
        val tmp = LongArray(LAT_SIZE)
        var n = 0
        for (i in 0 until LAT_SIZE) { val v = lat.get(i); if (v > 0) tmp[n++] = v }
        if (n == 0) return null
        Arrays.sort(tmp, 0, n)
        return floatArrayOf(tmp[(n - 1) * 50 / 100] / 1e6f, tmp[(n - 1) * 95 / 100] / 1e6f)
    }
}

/** Fixed-size circular buffer of burst frames (slot order == capture order). */
class FrameRing(private val size: Int = 3) {
    private val slots = arrayOfNulls<ImagePipeline.Frame>(size)
    private var writes = 0

    fun put(f: ImagePipeline.Frame?) {
        val i = writes % size
        slots[i]?.bitmap?.recycle()
        slots[i] = f
        writes++
    }

    fun snapshot(): List<ImagePipeline.Frame?> {
        val n = min(writes, size)
        val start = if (writes >= size) writes % size else 0
        return List(n) { slots[(start + it) % size] }
    }

    fun clear() = clearExcept(null)

    /** Recycles and empties every slot except [keep], whose ownership moves to the caller. */
    fun clearExcept(keep: ImagePipeline.Frame?) {
        for (i in 0 until size) {
            val f = slots[i]
            if (f != null && f !== keep) f.bitmap.recycle()
            slots[i] = null
        }
        writes = 0
    }
}

class ImagePipeline(private val ctx: Context) {

    class Frame(val bitmap: Bitmap, val latencyNs: Long)

    // Single worker: GPU buffer wrap, pixel analysis and encoding never run concurrently.
    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "meniscus-pipeline").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private var pixels: IntBuffer? = null // only touched from exec

    fun shutdown() = exec.shutdownNow()

    // ---------------------------------------------------------------- capture

    /** cb is invoked on the pipeline thread; null means the system refused/throttled the screenshot. */
    fun capture(svc: AccessibilityService, cb: (Frame?) -> Unit) {
        val t0 = SystemClock.elapsedRealtimeNanos()
        svc.takeScreenshot(Display.DEFAULT_DISPLAY, exec, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                val hb = r.hardwareBuffer
                var frame: Frame? = null
                try {
                    val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                    val sw = hw?.copy(Bitmap.Config.ARGB_8888, false) // CPU copy for analysis/encode
                    hw?.recycle()
                    if (sw != null) {
                        val ns = SystemClock.elapsedRealtimeNanos() - t0
                        Telemetry.recordLatency(ns)
                        frame = Frame(sw, ns)
                    }
                } finally {
                    hb.close() // release the GPU buffer immediately (memory hygiene)
                }
                cb(frame)
            }

            override fun onFailure(errorCode: Int) = cb(null)
        })
    }

    fun buildThumbs(frames: List<Frame?>, widthPx: Int, done: (List<Bitmap?>) -> Unit) {
        exec.execute {
            done(frames.map { f ->
                f?.let {
                    val h = max(1, widthPx * it.bitmap.height / it.bitmap.width)
                    Bitmap.createScaledBitmap(it.bitmap, widthPx, h, true)
                }
            })
        }
    }

    // ---------------------------------------------------------------- process + save

    fun saveAsync(frame: Frame, autoCrop: Boolean, subtitle: Boolean, done: (Uri?) -> Unit) {
        exec.execute {
            val uri = try {
                val b = frame.bitmap
                val a = load(b).array()
                var rect: Rect? = null
                if (subtitle) rect = detectSubtitle(a, b.width, b.height)
                if (rect == null && autoCrop) rect = detectLetterbox(a, b.width, b.height)
                savePng(b, rect)
            } catch (t: Throwable) {
                null
            } finally {
                frame.bitmap.recycle()
            }
            done(uri)
        }
    }

    private fun load(b: Bitmap): IntBuffer {
        val n = b.width * b.height
        var buf = pixels
        if (buf == null || buf.capacity() < n) { buf = IntBuffer.allocate(n); pixels = buf }
        buf!!.clear()
        b.copyPixelsToBuffer(buf)
        buf.rewind()
        return buf
    }

    private fun savePng(src: Bitmap, rect: Rect?): Uri? {
        val name = "Meniscus_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Meniscus")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        // Insert first: if it fails there is nothing allocated yet, so nothing can leak.
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        var out: Bitmap? = null
        return try {
            val o = if (rect == null) src else Bitmap.createBitmap(src, rect.left, rect.top, rect.width(), rect.height())
            out = o
            cr.openOutputStream(uri)?.use { o.compress(Bitmap.CompressFormat.PNG, 100, it) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            cr.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            cr.delete(uri, null, null)
            null
        } finally {
            if (out != null && out !== src) out.recycle()
        }
    }

    // ---------------------------------------------------------------- detectors

    private companion object {
        const val EDGE_STRONG = 56      // luma step counted as a "strong" subtitle edge

        // ABGR in a little-endian int (ARGB_8888 memory order R,G,B,A)
        fun luma(p: Int): Int = CropMath.luma(p)
    }

    /** Letterbox / pillarbox detector (pure math lives in [CropMath]; this only wraps the result in a Rect). */
    fun detectLetterbox(px: IntArray, w: Int, h: Int): Rect? =
        CropMath.detectLetterbox(px, w, h)?.let { Rect(it[0], it[1], it[2], it[3]) }

    /**
     * Row-wise strong-edge density over the lower band; the lowest contiguous run (gap-tolerant, so
     * two-line subtitles merge) with plausible text height is the subtitle ROI. Full width, padded.
     */
    fun detectSubtitle(px: IntArray, w: Int, h: Int): Rect? {
        val y0 = (h * 0.55f).toInt()
        val y1 = (h * 0.96f).toInt()
        val sy = 2; val sx = 2
        val rows = (y1 - y0) / sy
        val nx = (w - 1) / sx
        if (rows < 16 || nx < 16) return null
        val dens = FloatArray(rows)
        for (ri in 0 until rows) {
            val base = (y0 + ri * sy) * w
            var strong = 0
            for (xi in 0 until nx) {
                val i = base + xi * sx
                if (abs(luma(px[i + sx]) - luma(px[i])) >= EDGE_STRONG) strong++
            }
            dens[ri] = strong.toFloat() / nx
        }
        val sorted = dens.copyOf().also { Arrays.sort(it) }
        val thr = max(0.025f, sorted[rows / 2] * 3f)
        val minH = (h * 0.012f).toInt()
        val maxH = (h * 0.12f).toInt()
        val gapMax = max(3, (h * 0.012f / sy).toInt())
        var best: IntArray? = null
        var i = 0
        while (i < rows) {
            if (dens[i] < thr) { i++; continue }
            var j = i; var gap = 0; var last = i
            while (j < rows) {
                if (dens[j] >= thr) { last = j; gap = 0 } else if (++gap > gapMax) break
                j++
            }
            val top = y0 + i * sy
            val bot = y0 + (last + 1) * sy
            if (bot - top in minH..maxH) best = intArrayOf(top, bot) // later (lower) runs win
            i = last + 1
        }
        val r = best ?: return null
        val pad = (r[1] - r[0]) / 2
        return Rect(0, max(0, r[0] - pad) and 1.inv(), w, min(h, r[1] + pad))
    }
}
