package dev.meniscus.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.Arrays
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Meniscus: six pure-JVM mathematical proofs. No device, no emulator, no Robolectric, no runtime dependency.
 *
 *  1. SO(3): |q| = 1 +/- 1e-6 across 10,000 exponential-map steps (+ rotation-matrix orthonormality)
 *  2. curl-noise: div u = 0 (parsed from the shipped AGSL source, not a re-typed copy)
 *  3. 2D FFT capillary-gravity solver: Parseval, dispersion relation, monotone dissipation, composition
 *  4. closed-form oscillator: dt = 100.0f (and far beyond), zero NaN/Inf, exact convergence
 *  5. render_mode = 0 (OFF): every solver snaps synchronously, Choreographer is never touched
 *  6. ImagePipeline Otsu-Sobel cropper on synthetic 1800x2400 dark-cinema frames: exact output resolution
 *
 * android.* is only present as the AGP stub jar with isReturnDefaultValues = true; proof 5 asserts the OFF path
 * never needs more than that.
 */
class FluidPhysicsTest {

    // ======================================================================================================
    // Proof 1 - unit quaternion norm conservation on SO(3)
    // ======================================================================================================

    private fun qNorm(q: FloatArray): Double {
        var s = 0.0
        for (c in q) s += c.toDouble() * c.toDouble()
        return sqrt(s)
    }

    /** Max deviation of R^T R from I and of det R from 1 for a COLUMN-MAJOR 3x3. */
    private fun rotationError(r: FloatArray): Double {
        var worst = 0.0
        for (a in 0..2) for (b in 0..2) {
            var dot = 0.0
            for (k in 0..2) dot += r[3 * a + k].toDouble() * r[3 * b + k].toDouble()
            worst = max(worst, abs(dot - (if (a == b) 1.0 else 0.0)))
        }
        val c0 = doubleArrayOf(r[0].toDouble(), r[1].toDouble(), r[2].toDouble())
        val c1 = doubleArrayOf(r[3].toDouble(), r[4].toDouble(), r[5].toDouble())
        val c2 = doubleArrayOf(r[6].toDouble(), r[7].toDouble(), r[8].toDouble())
        val cx = c1[1] * c2[2] - c1[2] * c2[1]
        val cy = c1[2] * c2[0] - c1[0] * c2[2]
        val cz = c1[0] * c2[1] - c1[1] * c2[0]
        val det = c0[0] * cx + c0[1] * cy + c0[2] * cz
        return max(worst, abs(det - 1.0))
    }

    @Test
    fun `1 unit quaternion norm is conserved over 10000 SO3 exponential-map steps`() {
        val g = GyroSO3()
        val rnd = Random(0xC0FFEE)
        var worstNorm = 0.0
        var worstRot = 0.0
        repeat(10_000) { i ->
            // alternate hard-driven and coasting phases so w sweeps ~0..20 rad/s and the asymmetric-top coupling is exercised
            val amp = if ((i / 250) % 2 == 0) 40f else 0.5f
            g.step(1f / 120f, (rnd.nextFloat() * 2f - 1f) * amp, (rnd.nextFloat() * 2f - 1f) * amp, (rnd.nextFloat() * 2f - 1f) * amp)
            val e = abs(qNorm(g.q) - 1.0)
            worstNorm = max(worstNorm, e)
            assertTrue(e <= 1e-6, "step $i: ||q|| deviates by $e")
            for (v in g.w) assertTrue(v.isFinite(), "step $i: non-finite angular velocity")
            if (i % 50 == 0) worstRot = max(worstRot, rotationError(g.rotMat))
        }
        assertTrue(worstNorm <= 1e-6, "worst |‖q‖-1| = $worstNorm")
        assertTrue(worstRot <= 1e-5, "worst rotation-matrix orthonormality error = $worstRot")
    }

    @Test
    fun `1b norm survives irregular frame times including dt of seconds`() {
        val g = GyroSO3()
        val rnd = Random(7)
        repeat(10_000) { i ->
            val dt = 1f / 240f + rnd.nextFloat() * (1f / 30f - 1f / 240f)
            g.step(dt, rnd.nextFloat() * 20f - 10f, rnd.nextFloat() * 20f - 10f, rnd.nextFloat() * 20f - 10f)
            assertEquals(1.0, qNorm(g.q), 1e-6, "step $i")
        }
        g.step(2f, 5f, -3f, 1f)           // 240 sub-steps in one call
        assertEquals(1.0, qNorm(g.q), 1e-6)
    }

    @Test
    fun `1c exponential map reproduces the analytic rotation about a fixed axis`() {
        // I = identity, no damping, no torque after the first step => constant w = 3 rad/s about x.
        // The first sub-step integrates w first (semi-implicit), so after N sub-steps theta = w * h * N.
        val g = GyroSO3(1f, 1f, 1f)
        g.damping = 0f
        val h = 1f / 120f
        g.step(h, 3f / h, 0f, 0f)         // w becomes exactly 3 rad/s
        repeat(1199) { g.step(h, 0f, 0f, 0f) }
        val theta = 3.0 * (1.0 / 120.0) * 1200.0       // = 30 rad
        assertEquals(sin(theta / 2), g.q[0].toDouble(), 1e-4)
        assertEquals(cos(theta / 2), g.q[3].toDouble(), 1e-4)
        assertEquals(0.0, g.q[1].toDouble(), 1e-5)
        assertEquals(0.0, g.q[2].toDouble(), 1e-5)
        assertEquals(1.0, qNorm(g.q), 1e-6)
    }

    // ======================================================================================================
    // Proof 2 - curl-noise is divergence free
    // ======================================================================================================

    private class CurlTerm(val a: Double, val k: DoubleArray, val omega: Double, val phase: Double, val e: DoubleArray)

    private fun shaderSource(): String {
        val rel = "src/main/kotlin/dev/meniscus/app/Shaders.kt"
        val f = listOf(File(rel), File("app/$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("Shaders.kt not found from cwd=${File(".").absolutePath}")
        return f.readText()
    }

    private fun vec(s: String): DoubleArray = s.split(",").map { it.trim().toDouble() }.toDoubleArray()

    private fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0],
    )

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    /** Pulls the amplitudes / wave-vectors / polarisations / phases straight out of the AGSL `curlNoise` function. */
    private fun parseCurlNoise(): Pair<List<CurlTerm>, Double> {
        val src = shaderSource()
        val start = src.indexOf("float3 curlNoise(float3 x, float t) {")
        if (start < 0) throw AssertionError("curlNoise() not found in Shaders.kt")
        val body = src.substring(start, src.indexOf("\n}", start))
        val term = Regex(
            """u \+= ([0-9.]+) \* cos\(dot\(float3\(([^)]*)\), x\) ([+-]) ([0-9.]+) \* t(?: ([+-]) ([0-9.]+))?\) \* cross\(float3\(([^)]*)\), float3\(([^)]*)\)\);"""
        )
        val terms = term.findAll(body).map { m ->
            val k = vec(m.groupValues[2])
            assertTrue(k.contentEquals(vec(m.groupValues[7])), "phase vector and cross() vector differ")
            val w = (if (m.groupValues[3] == "-") -1.0 else 1.0) * m.groupValues[4].toDouble()
            val ph = if (m.groupValues[6].isEmpty()) 0.0 else (if (m.groupValues[5] == "-") -1.0 else 1.0) * m.groupValues[6].toDouble()
            CurlTerm(m.groupValues[1].toDouble(), k, w, ph, vec(m.groupValues[8]))
        }.toList()
        val scale = Regex("""return u \* ([0-9.]+);""").find(body)?.groupValues?.get(1)?.toDouble()
            ?: throw AssertionError("final scale of curlNoise() not found")
        return terms to scale
    }

    private fun field(terms: List<CurlTerm>, scale: Double, x: DoubleArray, t: Double, solenoidal: Boolean): DoubleArray {
        val u = DoubleArray(3)
        for (tm in terms) {
            val c = Math.cos(dot(tm.k, x) + tm.omega * t + tm.phase)
            val dir = if (solenoidal) cross(tm.k, tm.e) else tm.e            // control: drop the cross product
            for (i in 0..2) u[i] += tm.a * c * dir[i] * scale
        }
        return u
    }

    private fun divergence(terms: List<CurlTerm>, scale: Double, x: DoubleArray, t: Double, solenoidal: Boolean): Double {
        val h = 1e-4
        var d = 0.0
        for (ax in 0..2) {
            val xp = x.copyOf(); xp[ax] += h
            val xm = x.copyOf(); xm[ax] -= h
            d += (field(terms, scale, xp, t, solenoidal)[ax] - field(terms, scale, xm, t, solenoidal)[ax]) / (2 * h)
        }
        return d
    }

    @Test
    fun `2 curl-noise has zero divergence everywhere`() {
        val (terms, scale) = parseCurlNoise()
        assertEquals(4, terms.size, "expected the 4 vortex modes of the shader")

        // exact algebraic identity: k . (k x e) = 0 for every mode  =>  div u = sum a (-sin) k.(k x e) = 0
        for (tm in terms) assertEquals(0.0, dot(tm.k, cross(tm.k, tm.e)), 1e-12)

        val rnd = Random(42)
        var worstDiv = 0.0
        var sumU = 0.0
        var sumCurl = 0.0
        var controlMax = 0.0
        val n = 2_000
        repeat(n) {
            val x = doubleArrayOf(rnd.nextDouble() * 40 - 20, rnd.nextDouble() * 40 - 20, rnd.nextDouble() * 40 - 20)
            val t = rnd.nextDouble() * 100
            worstDiv = max(worstDiv, abs(divergence(terms, scale, x, t, true)))
            controlMax = max(controlMax, abs(divergence(terms, scale, x, t, false)))
            val u = field(terms, scale, x, t, true)
            sumU += sqrt(dot(u, u))
            // |curl u| by central differences: proves the field is genuinely rotational, not just zero
            val h = 1e-4
            val du = Array(3) { ax ->
                val xp = x.copyOf(); xp[ax] += h
                val xm = x.copyOf(); xm[ax] -= h
                val a = field(terms, scale, xp, t, true); val b = field(terms, scale, xm, t, true)
                DoubleArray(3) { (a[it] - b[it]) / (2 * h) }
            }                                                // du[ax][comp] = d u_comp / d x_ax
            val curl = doubleArrayOf(du[1][2] - du[2][1], du[2][0] - du[0][2], du[0][1] - du[1][0])
            sumCurl += sqrt(dot(curl, curl))
        }
        assertTrue(worstDiv <= 1e-6, "max |div u| = $worstDiv (finite-difference noise floor ~1e-7)")
        assertTrue(sumU / n > 0.05, "field is trivially small: mean |u| = ${sumU / n}")
        assertTrue(sumCurl / n > 0.05, "field has no vorticity: mean |curl u| = ${sumCurl / n}")
        assertTrue(controlMax > 0.05, "test is blind: a non-solenoidal control field also reads div ~ 0 ($controlMax)")
    }

    // ======================================================================================================
    // Proof 3 - 2D FFT capillary-gravity solver: Parseval, dispersion, stability
    // ======================================================================================================

    private fun f(o: Any, name: String): FloatArray {
        val fld = o.javaClass.getDeclaredField(name)
        fld.isAccessible = true
        return fld.get(o) as FloatArray
    }

    @Test
    fun `3a Fft32 forward transform has the right sign convention and satisfies Parseval`() {
        val n = Fft32.N
        val m = n * n
        // plane wave exp(+i 2pi (3 c + 5 r) / 32) -> single bin (row 5, col 3) of magnitude 1024
        val re = FloatArray(m); val im = FloatArray(m)
        for (r in 0 until n) for (c in 0 until n) {
            val ph = 2.0 * PI * (3 * c + 5 * r) / n
            re[r * n + c] = cos(ph).toFloat(); im[r * n + c] = sin(ph).toFloat()
        }
        Fft32.fft2(re, im, false)
        for (i in 0 until m) {
            val mag = hypot(re[i].toDouble(), im[i].toDouble())
            if (i == 5 * n + 3) assertEquals(m.toDouble(), mag, 0.05) else assertTrue(mag < 0.05, "leakage $mag in bin $i")
        }

        // Parseval for random complex data: sum |X|^2 = N^2 sum |x|^2 (unscaled transform)
        val rnd = Random(3)
        val xr = FloatArray(m) { rnd.nextFloat() * 2f - 1f }
        val xi = FloatArray(m) { rnd.nextFloat() * 2f - 1f }
        val r0 = xr.copyOf(); val i0 = xi.copyOf()
        var e0 = 0.0
        for (i in 0 until m) e0 += xr[i].toDouble() * xr[i] + xi[i].toDouble() * xi[i]
        Fft32.fft2(xr, xi, false)
        var e1 = 0.0
        for (i in 0 until m) e1 += xr[i].toDouble() * xr[i] + xi[i].toDouble() * xi[i]
        assertEquals(1.0, e1 / (m * e0), 5e-5, "Parseval (forward)")

        // round trip
        Fft32.fft2(xr, xi, true)
        var worst = 0.0
        for (i in 0 until m) worst = max(worst, max(abs(xr[i] / m - r0[i]), abs(xi[i] / m - i0[i])).toDouble())
        assertTrue(worst < 1e-5, "inverse(forward(x))/N^2 differs from x by $worst")
    }

    @Test
    fun `3b spectral energy equals spatial energy (Parseval) for height and slope fields`() {
        val m = Fft32.N * Fft32.N
        // integer kick coordinates keep the spectrum exactly Hermitian (real field), including the Nyquist row/column
        for ((x0, y0) in listOf(16f to 16f, 5f to 9f, 0f to 31f)) {
            for (dt in listOf(0.002f, 0.016f, 0.1f)) {
                val w = SpectralWaves()
                w.kick(x0, y0, 1f, 1.1f)
                w.step(dt)
                w.synth()
                val hr = f(w, "hr"); val hi = f(w, "hi"); val dkx = f(w, "dkx"); val dky = f(w, "dky")
                var sp = 0.0; var spx = 0.0; var spy = 0.0
                for (i in 0 until m) {
                    val p = hr[i].toDouble() * hr[i] + hi[i].toDouble() * hi[i]
                    sp += p; spx += dkx[i].toDouble() * dkx[i] * p; spy += dky[i].toDouble() * dky[i] * p
                }
                var eh = 0.0; var ex = 0.0; var ey = 0.0
                for (i in 0 until m) {
                    eh += w.h[i].toDouble() * w.h[i]; ex += w.hx[i].toDouble() * w.hx[i]; ey += w.hy[i].toDouble() * w.hy[i]
                }
                assertTrue(sp > 0.0, "solver produced no energy")
                assertEquals(1.0, eh / (sp / m), 1e-4, "Parseval h  (kick $x0,$y0 dt $dt)")
                assertEquals(1.0, ex / (spx / m), 1e-4, "Parseval hx (kick $x0,$y0 dt $dt)")
                assertEquals(1.0, ey / (spy / m), 1e-4, "Parseval hy (kick $x0,$y0 dt $dt)")
            }
        }
    }

    @Test
    fun `3c dispersion relation is the capillary-gravity law w2 = g k + (sigma over rho) k3`() {
        val w = SpectralWaves()
        val om = f(w, "om"); val kx = f(w, "kxi"); val ky = f(w, "kyi")
        val m = Fft32.N * Fft32.N
        val kOf = DoubleArray(m); val oOf = DoubleArray(m)
        for (i in 1 until m) {
            val k = hypot(kx[i].toDouble(), ky[i].toDouble()) / 0.002            // rad/m, 2 mm cells
            val expected = sqrt(9.81 * k + 3.6e-5 * k * k * k)                   // mercury sigma/rho = 3.6e-5 m^3/s^2
            assertEquals(1.0, om[i] / expected, 2e-5, "mode $i")
            assertTrue(om[i].toDouble() * om[i] >= 9.81 * k * (1 - 1e-5), "gravity floor")
            assertTrue(om[i].toDouble() * om[i] >= 3.6e-5 * k * k * k * (1 - 1e-5), "capillary floor")
            kOf[i] = k; oOf[i] = om[i].toDouble()
        }
        // monotone: larger |k| => larger omega (no spurious negative-dispersion branch)
        for (i in 1 until m) for (j in 1 until m) if (kOf[i] > kOf[j] * 1.0001) assertTrue(oOf[i] >= oOf[j] * (1 - 1e-5))
    }

    @Test
    fun `3d solver is stable and strictly dissipative at 144 Hz and at absurd dt`() {
        val w = SpectralWaves()
        w.kick(16f, 16f, 1f, 1.1f)
        w.step(1f / 144f)
        var prev = w.activity.toDouble()
        assertTrue(prev > 0.0 && prev.isFinite())
        repeat(3000) { i ->
            w.step(1f / 144f)
            val a = w.activity.toDouble()
            assertTrue(a.isFinite(), "step $i")
            // per mode |h|^2 + |v|^2/w^2 is non-increasing under damping, hence so is the sum
            assertTrue(a <= prev * (1 + 1e-5) + 1e-12, "energy grew at step $i: $prev -> $a")
            prev = a
        }
        val v = SpectralWaves()
        v.kick(16f, 16f, 1f, 1.1f)
        v.step(0.016f)
        val before = v.activity
        for (dt in floatArrayOf(1f, 100f, 1e4f)) {
            v.step(dt)
            assertTrue(v.activity.isFinite() && v.activity <= before * (1 + 1e-5f), "dt=$dt activity=${v.activity}")
            for (name in listOf("hr", "hi", "vr", "vi")) for (x in f(v, name)) assertTrue(x.isFinite(), "$name not finite at dt=$dt")
            v.synth()
            for (x in v.h) assertTrue(x.isFinite())
        }
    }

    @Test
    fun `3e closed-form modes compose exactly - one big step equals many small ones`() {
        fun maxDiff(a: SpectralWaves, b: SpectralWaves): Pair<Double, Double> {
            var d = 0.0; var peak = 0.0
            for (name in listOf("hr", "hi", "vr", "vi")) {
                val x = f(a, name); val y = f(b, name)
                for (i in x.indices) { d = max(d, abs(x[i] - y[i]).toDouble()); peak = max(peak, abs(x[i]).toDouble()) }
            }
            return d to peak
        }
        val a = SpectralWaves(); val b = SpectralWaves()
        a.kick(16f, 16f, 1f, 1.1f); b.kick(16f, 16f, 1f, 1.1f)
        a.step(0.008f); b.step(0.004f); b.step(0.004f)
        val (d1, p1) = maxDiff(a, b)
        assertTrue(d1 <= 2e-4 * p1, "dt 0.008 vs 2x0.004: diff=$d1 peak=$p1")

        val c = SpectralWaves(); val d = SpectralWaves()
        c.kick(5f, 9f, 1f, 1.1f); d.kick(5f, 9f, 1f, 1.1f)
        c.step(0.5f); repeat(10) { d.step(0.05f) }
        val (d2, p2) = maxDiff(c, d)
        assertTrue(d2 <= 2e-4 * p2, "dt 0.5 vs 10x0.05: diff=$d2 peak=$p2")
    }

    // ======================================================================================================
    // Proof 4 - O(1) closed-form oscillator at dt = 100.0f
    // ======================================================================================================

    @Test
    fun `4 closed-form spring converges at dt 100 with zero NaN across every damping regime`() {
        for (w0 in floatArrayOf(4f, 16f, 64f)) {
            for (z in floatArrayOf(0.2f, 0.45f, 0.9f, 0.999f, 1.0f, 1.001f, 1.5f, 4f)) {
                val s = ClosedFormSpring3D(w0, z)
                s.t[0] = 120f; s.t[1] = -35f; s.t[2] = 7f
                s.p[0] = -900f; s.p[1] = 4000f; s.p[2] = 0.5f
                s.v[0] = 2500f; s.v[1] = -8000f; s.v[2] = 1e4f
                s.step(100.0f)
                for (i in 0..2) {
                    assertFalse(s.p[i].isNaN() || s.p[i].isInfinite(), "p[$i] w0=$w0 z=$z -> ${s.p[i]}")
                    assertFalse(s.v[i].isNaN() || s.v[i].isInfinite(), "v[$i] w0=$w0 z=$z -> ${s.v[i]}")
                    assertEquals(s.t[i], s.p[i], 1e-3f, "converged position w0=$w0 z=$z")
                    assertEquals(0f, s.v[i], 1e-3f, "converged velocity w0=$w0 z=$z")
                }
                assertTrue(s.settled(1e-3f, 1e-3f))
            }
        }
        val d = ClosedFormSpring3D()                     // the engine's own defaults (16 rad/s, zeta 0.45)
        d.p[0] = 10f; d.v[0] = 500f; d.t[0] = 3f
        d.step(100.0f)
        assertEquals(3f, d.p[0], 0f)
    }

    @Test
    fun `4b output stays finite and inside the analytic envelope for dt from 1e-6 to 1e4`() {
        for (z in floatArrayOf(0.1f, 0.45f, 0.9f, 0.99f, 1.0f, 1.002f, 2f, 10f)) {
            for (dt in floatArrayOf(1e-6f, 1e-3f, 1f / 144f, 0.5f, 5f, 100f, 1e4f)) {
                val w0 = 16f
                val s = ClosedFormSpring3D(w0, z)
                val e0 = 800f; val v0 = -3000f
                s.p[0] = e0; s.v[0] = v0
                s.step(dt)
                assertTrue(s.p[0].isFinite() && s.v[0].isFinite(), "z=$z dt=$dt")
                // loose but dt-independent envelope: |e| <= 25 (|e0| + |v0|/w0), |v| <= 25 (|v0| + w0 |e0|)
                assertTrue(abs(s.p[0]) <= 25f * (abs(e0) + abs(v0) / w0), "z=$z dt=$dt p=${s.p[0]}")
                assertTrue(abs(s.v[0]) <= 25f * (abs(v0) + w0 * abs(e0)), "z=$z dt=$dt v=${s.v[0]}")
            }
        }
    }

    @Test
    fun `4c one closed-form step equals a thousand tiny steps (dt independence)`() {
        val a = ClosedFormSpring3D(16f, 0.45f); val b = ClosedFormSpring3D(16f, 0.45f)
        a.p[0] = 100f; b.p[0] = 100f
        a.step(0.5f)
        repeat(1000) { b.step(0.0005f) }
        assertEquals(a.p[0], b.p[0], 1e-2f)              // 1e-4 of the 100 px amplitude
        assertEquals(a.v[0], b.v[0], 0.1f)
    }

    // ======================================================================================================
    // Proof 5 - render_mode = 0 (OFF) snaps in 0 frames / ~0 ms
    // ======================================================================================================

    private class CountingRenderer : MercuryRenderer {
        var frames = 0
        override val view: android.view.View get() = throw UnsupportedOperationException("headless test renderer")
        override fun render(s: FluidState) { frames++ }
    }

    /** Prefs.edgeY() needs a SharedPreferences; hand it a stub that answers every getter with its default. */
    private fun installPrefsStub() {
        val handler = InvocationHandler { _, m, a ->
            when (m.name) {
                "getFloat", "getInt", "getLong", "getBoolean", "getString", "getStringSet" -> a!![1]
                else -> null
            }
        }
        val sp = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(android.content.SharedPreferences::class.java), handler)
        val fld = Prefs::class.java.getDeclaredField("store")
        fld.isAccessible = true
        fld.set(Prefs, sp)
    }

    private fun assertIdentityOrientation(s: FluidState) {
        val id = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        assertTrue(s.quat.contentEquals(floatArrayOf(0f, 0f, 0f, 1f)), "quat=${s.quat.contentToString()}")
        assertTrue(s.rotMat.contentEquals(id), "rotMat=${s.rotMat.contentToString()}")
    }

    @Test
    fun `5 render_mode 0 OFF snaps every solver synchronously and never schedules a frame`() {
        installPrefsStub()
        val r = CountingRenderer()
        var mode = Prefs.RENDER_OFF
        val e = FluidEngine(r) { mode }
        e.configure(1080, 2400, 0, 2.75f, false)
        assertEquals(1, r.frames, "configure() must render exactly one static frame")
        val s = e.state
        val restX = 26f * 2.75f * 0.4f
        val restY = 0.5f * 2400f

        // finger down: the ball is AT the target the instant the call returns (0 ms, 0 frames)
        e.touchDown(300f, 900f, 0L)
        assertEquals(2, r.frames)
        assertEquals(Prefs.RENDER_OFF, s.renderMode)
        assertEquals(300f, s.ballX, 1e-3f); assertEquals(900f, s.ballY, 1e-3f); assertEquals(-0.12f * 300f, s.ballZ, 1e-3f)
        assertEquals(0f, s.speed, 0f); assertEquals(0f, s.mobX, 0f); assertEquals(0f, s.mobY, 0f)
        assertIdentityOrientation(s)

        e.touchMove(420f, 1500f, 8_000_000L)
        assertEquals(3, r.frames)
        assertEquals(420f, s.ballX, 1e-3f); assertEquals(1500f, s.ballY, 1e-3f)
        assertEquals(0f, s.speed, 0f)

        // release: no spring-back animation, straight to rest with zero velocity despite the fling
        e.touchUp()
        assertEquals(4, r.frames)
        assertEquals(restX, s.ballX, 1e-3f); assertEquals(restY, s.ballY, 1e-3f); assertEquals(0f, s.ballZ, 1e-6f)
        assertEquals(0f, s.speed, 0f)
        assertIdentityOrientation(s)

        e.setGlass(0.5f)
        assertEquals(5, r.frames)
        assertEquals(0.5f, s.glass, 0f)

        // master kill-switch forces OFF even when prefs ask for 3D; Choreographer would be null here -> NPE if touched
        mode = Prefs.RENDER_3D
        e.killSwitch = true
        e.wake()
        assertEquals(6, r.frames)
        assertEquals(Prefs.RENDER_OFF, s.renderMode)
        e.touchDown(200f, 800f, 16_000_000L)
        e.touchUp()
        assertEquals(8, r.frames)

        val sched = FluidEngine::class.java.getDeclaredField("scheduled").apply { isAccessible = true }
        assertFalse(sched.getBoolean(e), "a Choreographer callback is pending in OFF mode")
    }

    @Test
    fun `5c kill-switch flips an applied 3D engine to OFF in one synchronous snap`() {
        installPrefsStub()
        val r = CountingRenderer()
        val e = FluidEngine(r) { Prefs.RENDER_3D }
        e.configure(1080, 2400, 0, 2.75f, false)         // configure() snaps without Choreographer, so 3D can be applied headlessly
        assertEquals(Prefs.RENDER_3D, e.state.renderMode)
        assertEquals(1, r.frames)
        e.killSwitch = true
        e.wake()                                         // would NPE on the null Choreographer stub if it tried to animate
        assertEquals(Prefs.RENDER_OFF, e.state.renderMode)
        assertEquals(2, r.frames)
        assertIdentityOrientation(e.state)
        assertEquals(0f, e.state.speed, 0f)
    }

    @Test
    fun `5d there is exactly one prefs store with OFF=0 2D=1 3D=2`() {
        assertEquals(0, Prefs.RENDER_OFF); assertEquals(1, Prefs.RENDER_2D); assertEquals(2, Prefs.RENDER_3D)
        assertTrue(runCatching { Class.forName("dev.meniscus.app.MeniscusPrefs") }.isFailure, "legacy MeniscusPrefs must stay deleted")
        assertTrue(runCatching { Class.forName("dev.meniscus.app.EdgeMetaballView") }.isFailure, "legacy Canvas bezel must stay deleted")
    }

    @Test
    fun `5b OFF-mode transitions cost microseconds - median under 1 ms`() {
        installPrefsStub()
        val r = CountingRenderer()
        val e = FluidEngine(r) { Prefs.RENDER_OFF }
        e.configure(1080, 2400, 0, 2.75f, false)
        var t = 0L
        repeat(3000) { t += 8_000_000L; e.touchMove(100f + (it % 400), 500f + (it % 900), t) }       // JIT warm-up
        val n = 2000
        val before = r.frames
        val ns = LongArray(n)
        for (i in 0 until n) {
            t += 8_000_000L
            val t0 = System.nanoTime()
            e.touchMove(100f + (i % 400), 500f + (i % 900), t)
            ns[i] = System.nanoTime() - t0
        }
        assertEquals(n, r.frames - before, "exactly one synchronous render per event")
        Arrays.sort(ns)
        val medianMs = ns[n / 2] / 1e6
        assertTrue(medianMs < 1.0, "median OFF snap took $medianMs ms")
    }

    // ======================================================================================================
    // Proof 6 - Otsu-Sobel letterbox cropper on synthetic 1800 x 2400 dark-cinema frames
    // ======================================================================================================

    private val W = 1800
    private val H = 2400
    private val BLACK = 0xFF000000.toInt()

    private fun hash(x: Int, y: Int): Int {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return h xor (h ushr 16)
    }

    /** Dark, grainy cinema content: luma 12..36 (mean 24 <= the 28 "dark" gate), so only the energy rule can save it. */
    private fun grain(x: Int, y: Int): Int = 12 + (hash(x, y) ushr 4) % 25

    /** Opaque-black frame with the content rectangle [x0,x1) x [y0,y1) filled with dark grain. */
    private fun frame(x0: Int, y0: Int, x1: Int, y1: Int): IntArray {
        val px = IntArray(W * H)
        Arrays.fill(px, BLACK)
        for (y in y0 until y1) for (x in x0 until x1) {
            val v = grain(x, y)
            px[y * W + x] = BLACK or (v shl 16) or (v shl 8) or v
        }
        return px
    }

    private fun assertResolution(r: IntArray?, expectW: Int, expectH: Int, what: String) {
        assertNotNull(r, "$what: expected a crop")
        assertEquals(expectW, r!![2] - r[0], "$what: width")
        assertEquals(expectH, r[3] - r[1], "$what: height")
        assertEquals(0, r[0] % 2, "$what: x0 must stay even (YUV-safe)")
        assertEquals(0, r[1] % 2, "$what: y0 must stay even (YUV-safe)")
    }

    @Test
    fun `6a 16 by 9 cinema in a portrait frame crops to exactly 1800 by 1012`() {
        val r = CropMath.detectLetterbox(frame(0, 692, W, 1704), W, H)
        assertResolution(r, 1800, 1012, "16:9")
        assertTrue(r!!.contentEquals(intArrayOf(0, 692, 1800, 1704)), r.contentToString())
    }

    @Test
    fun `6b asymmetric bars crop to the exact content rectangle`() {
        val r = CropMath.detectLetterbox(frame(0, 612, W, 1712), W, H)
        assertResolution(r, 1800, 1100, "asymmetric")
        assertTrue(r!!.contentEquals(intArrayOf(0, 612, 1800, 1712)), r.contentToString())
    }

    @Test
    fun `6c a single top bar keeps the frame edge and crops only the bar`() {
        val r = CropMath.detectLetterbox(frame(0, 800, W, H), W, H)
        assertResolution(r, 1800, 1600, "top bar only")
        assertTrue(r!!.contentEquals(intArrayOf(0, 800, 1800, 2400)), r.contentToString())
    }

    @Test
    fun `6d window-boxed frame is cropped on both axes within one sample stride`() {
        for ((cx0, cx1) in listOf(200 to 1600, 202 to 1598)) {
            val r = CropMath.detectLetterbox(frame(cx0, 692, cx1, 1704), W, H)
            assertNotNull(r)
            assertEquals(692, r!![1]); assertEquals(1704, r[3])                       // rows are exact
            assertTrue(r[0] in (cx0 - CropMath.S)..cx0, "x0=${r[0]} for content starting at $cx0")   // never crops content
            assertTrue(r[2] in cx1..(cx1 + CropMath.S), "x1=${r[2]} for content ending at $cx1")
            assertEquals(0, r[0] % 2); assertEquals(0, r[1] % 2)
        }
    }

    @Test
    fun `6e dark but textured scene without bars is never cropped`() {
        assertNull(CropMath.detectLetterbox(frame(0, 0, W, H), W, H))
    }

    @Test
    fun `6f slivers under 2 percent and all-black frames are refused`() {
        assertNull(CropMath.detectLetterbox(frame(0, 24, W, H - 24), W, H), "24 px bars are below the 2% floor")
        assertNull(CropMath.detectLetterbox(frame(0, 0, 0, 0), W, H), "all-black frame")
    }

    @Test
    fun `6g ultra-wide content below 40 percent of the frame is refused`() {
        // 2.39:1 in a 1800 px wide portrait frame is only 752 px tall = 31% of 2400 -> the 40% keep-floor applies
        assertNull(CropMath.detectLetterbox(frame(0, 824, W, 1576), W, H))
    }
}
