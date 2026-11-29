package dev.meniscus.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin (no android.*) crop mathematics, extracted verbatim from ImagePipeline so it can be proven on a
 * plain JVM. Pixels are ABGR ints (ARGB_8888 memory order R,G,B,A on little-endian).
 */
internal object CropMath {
    const val S = 4                 // sampling stride for letterbox detector
    const val DARK_LUMA = 28        // bar rows must be near-black
    const val ENERGY_CAP = 2        // avg |dL| per sample; bars are flat, even grainy dark scenes exceed this

    fun luma(p: Int): Int = ((p and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + ((p shr 16) and 0xFF) * 29) shr 8

    /**
     * Single pass over a stride-S sample grid: horizontal 1D Sobel-style gradient accumulated into both
     * per-row and per-column energy, plus mean luma. Otsu (minimum intra-class variance) splits
     * flat vs. detailed lines; a line is a bar only if it is flat AND dark AND under an absolute
     * energy cap, so dark-but-textured scenes are never cropped.
     */
    fun detectLetterbox(px: IntArray, w: Int, h: Int): IntArray? {
        val nx = (w - 1) / S
        val ny = h / S
        if (nx < 8 || ny < 8) return null
        val rowE = IntArray(ny); val rowL = IntArray(ny)
        val colE = IntArray(nx); val colL = IntArray(nx)
        for (yi in 0 until ny) {
            val base = yi * S * w
            for (xi in 0 until nx) {
                val i = base + xi * S
                val l0 = luma(px[i])
                val g = abs(luma(px[i + S]) - l0)
                rowE[yi] += g; rowL[yi] += l0
                colE[xi] += g; colL[xi] += l0
            }
        }
        for (i in 0 until ny) { rowE[i] = rowE[i] * 4 / nx; rowL[i] /= nx }
        for (i in 0 until nx) { colE[i] = colE[i] * 4 / ny; colL[i] /= ny }

        val r = contentRange(rowE, rowL, ny) ?: return null
        val c = contentRange(colE, colL, nx) ?: return null
        val x0 = (c[0] * S) and 1.inv()
        val x1 = if (c[1] >= nx - 1) w else min(w, (c[1] + 1) * S)
        val y0 = (r[0] * S) and 1.inv()
        val y1 = if (r[1] >= ny - 1) h else min(h, (r[1] + 1) * S)
        if (x0 == 0 && y0 == 0 && x1 == w && y1 == h) return null
        return intArrayOf(x0, y0, x1, y1)
    }

    private fun contentRange(e: IntArray, l: IntArray, n: Int): IntArray? {
        val t = min(otsu(e, n), ENERGY_CAP * 4)
        fun bar(i: Int) = e[i] <= t && l[i] <= DARK_LUMA
        var a = 0
        while (a < n && bar(a)) a++
        var b = n - 1
        while (b > a && bar(b)) b--
        if (a >= b) return null                       // all-dark frame: refuse to crop
        val minBar = max(2, n / 50)                   // ignore slivers (<2%)
        if (a < minBar) a = 0
        if (n - 1 - b < minBar) b = n - 1
        if ((b - a + 1) * 10 < n * 4) return null     // never keep less than 40%
        return intArrayOf(a, b)
    }

    /** Otsu via prefix sums: picks t minimizing w0*var0 + w1*var1 (intra-class variance). */
    private fun otsu(v: IntArray, n: Int): Int {
        val hist = IntArray(256)
        for (i in 0 until n) hist[min(255, v[i])]++
        var tw = 0.0; var ts = 0.0; var tq = 0.0
        for (k in 0 until 256) { val c = hist[k].toDouble(); tw += c; ts += c * k; tq += c * k * k }
        var w0 = 0.0; var s0 = 0.0; var q0 = 0.0
        var best = Double.MAX_VALUE; var bestT = 0
        for (t in 0 until 255) {
            val c = hist[t].toDouble()
            w0 += c; s0 += c * t; q0 += c * t * t
            val w1 = tw - w0
            if (w0 == 0.0 || w1 == 0.0) continue
            val var0 = q0 / w0 - (s0 / w0) * (s0 / w0)
            val var1 = (tq - q0) / w1 - ((ts - s0) / w1) * ((ts - s0) / w1)
            val intra = w0 * var0 + w1 * var1
            if (intra < best) { best = intra; bestT = t }
        }
        return bestT
    }
}
