package dev.meniscus.app

import android.view.Choreographer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Time-aware exponential moving-window velocity filter (px/s). */
class VelocityFilter(private val tau: Float = 0.045f) {
    var vx = 0f; private set
    var vy = 0f; private set
    private var lx = 0f
    private var ly = 0f
    private var lt = 0L

    fun reset(x: Float, y: Float, tNs: Long) { vx = 0f; vy = 0f; lx = x; ly = y; lt = tNs }

    fun add(x: Float, y: Float, tNs: Long) {
        val dt = (tNs - lt) * 1e-9f
        if (dt <= 1e-4f) return
        val a = 1f - exp(-dt / tau)
        vx += a * ((x - lx) / dt - vx)
        vy += a * ((y - ly) / dt - vy)
        lx = x; ly = y; lt = tNs
    }

    /** No new samples: let the window decay. */
    fun fade(dt: Float) { val d = exp(-dt / tau); vx *= d; vy *= d }
}

/**
 * Exact O(1) solution of e'' + 2*zeta*w0*e' + w0^2*e = 0 for e = x - target, any dt, any damping.
 * Eigenvalues lambda = -zeta*w0 +/- i*w0*sqrt(1-zeta^2) (underdamped: e(t) = Re[c*e^{lambda t}],
 * written below in real form), two real roots (overdamped), or a double root (critical).
 * Unconditionally stable: cost per frame does not depend on dt.
 */
class ClosedFormSpring3D(var omega0: Float = 16f, var zeta: Float = 0.45f) {
    val p = FloatArray(3)
    val v = FloatArray(3)
    val t = FloatArray(3)

    fun step(dt: Float) {
        val w0 = omega0; val z = zeta; val a = z * w0
        if (z < 0.999f) {
            val wd = w0 * sqrt(1f - z * z)
            val e = exp(-a * dt); val c = cos(wd * dt); val s = sin(wd * dt)
            for (i in 0..2) {
                val e0 = p[i] - t[i]; val v0 = v[i]
                p[i] = t[i] + e * (e0 * c + (v0 + a * e0) / wd * s)
                v[i] = e * (v0 * c - (a * v0 + w0 * w0 * e0) / wd * s)
            }
        } else if (z > 1.001f) {
            val s = w0 * sqrt(z * z - 1f)
            val l1 = -a + s; val l2 = -a - s
            val e1 = exp(l1 * dt); val e2 = exp(l2 * dt)
            for (i in 0..2) {
                val e0 = p[i] - t[i]; val v0 = v[i]
                val ca = (v0 - l2 * e0) / (l1 - l2); val cb = e0 - ca
                p[i] = t[i] + ca * e1 + cb * e2
                v[i] = ca * l1 * e1 + cb * l2 * e2
            }
        } else {
            val e = exp(-w0 * dt)
            for (i in 0..2) {
                val e0 = p[i] - t[i]; val v0 = v[i]
                val b = v0 + w0 * e0
                p[i] = t[i] + e * (e0 + b * dt)
                v[i] = e * (v0 - w0 * b * dt)
            }
        }
    }

    fun snapTo(x: Float, y: Float, z: Float) {
        p[0] = x; p[1] = y; p[2] = z; t[0] = x; t[1] = y; t[2] = z
        v[0] = 0f; v[1] = 0f; v[2] = 0f
    }

    fun settled(posEps: Float = 0.05f, velEps: Float = 0.5f): Boolean {
        for (i in 0..2) if (abs(v[i]) > velEps || abs(p[i] - t[i]) > posEps) return false
        return true
    }
}

/**
 * Rigid-body gyroscope on SO(3). Body angular velocity follows Euler's equations for a body with the
 * diagonal inertia tensor I = diag(Ixx, Iyy, Izz) (asymmetric top, with damping):
 *     I w' = (I w) x w + tau - c I w
 * Orientation advances by the exact exponential map q <- q (x) exp(w dt / 2), so q stays on the unit
 * 3-sphere. [rotMat] is the matching 3x3 rotation, COLUMN-MAJOR (ready for a GLSL/AGSL mat3 uniform).
 */
class GyroSO3(ixx: Float = 1f, iyy: Float = 1.35f, izz: Float = 0.8f) {
    val q = floatArrayOf(0f, 0f, 0f, 1f)   // x y z w
    val w = FloatArray(3)
    /** Column-major 3x3: [r00 r10 r20 | r01 r11 r21 | r02 r12 r22]. */
    val rotMat = FloatArray(9)
    var ixx = ixx.coerceAtLeast(1e-3f); private set
    var iyy = iyy.coerceAtLeast(1e-3f); private set
    var izz = izz.coerceAtLeast(1e-3f); private set
    var damping = 1.8f

    init { updateMat() }

    fun setInertia(xx: Float, yy: Float, zz: Float) {
        ixx = xx.coerceAtLeast(1e-3f); iyy = yy.coerceAtLeast(1e-3f); izz = zz.coerceAtLeast(1e-3f)
    }

    fun step(dt: Float, tx: Float, ty: Float, tz: Float) {
        var rem = dt
        while (rem > 1e-6f) { val h = min(rem, 1f / 120f); rem -= h; sub(h, tx, ty, tz) }
        updateMat()
    }

    private fun sub(h: Float, tx: Float, ty: Float, tz: Float) {
        val wx = w[0]; val wy = w[1]; val wz = w[2]
        w[0] = wx + h * (((iyy - izz) * wy * wz + tx) / ixx - damping * wx)
        w[1] = wy + h * (((izz - ixx) * wz * wx + ty) / iyy - damping * wy)
        w[2] = wz + h * (((ixx - iyy) * wx * wy + tz) / izz - damping * wz)
        val n = sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2])
        if (n < 1e-7f) return
        val half = 0.5f * n * h
        val k = sin(half) / n
        val dx = w[0] * k; val dy = w[1] * k; val dz = w[2] * k; val dw = cos(half)
        val qx = q[0]; val qy = q[1]; val qz = q[2]; val qw = q[3]
        var nx = qw * dx + qx * dw + qy * dz - qz * dy
        var ny = qw * dy - qx * dz + qy * dw + qz * dx
        var nz = qw * dz + qx * dy - qy * dx + qz * dw
        var nw = qw * dw - qx * dx - qy * dy - qz * dz
        val inv = 1f / sqrt(nx * nx + ny * ny + nz * nz + nw * nw)
        nx *= inv; ny *= inv; nz *= inv; nw *= inv
        q[0] = nx; q[1] = ny; q[2] = nz; q[3] = nw
    }

    /** Quaternion -> column-major rotation matrix. */
    fun updateMat() {
        val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        rotMat[0] = 1f - 2f * (yy + zz); rotMat[1] = 2f * (xy + wz);       rotMat[2] = 2f * (xz - wy)
        rotMat[3] = 2f * (xy - wz);       rotMat[4] = 1f - 2f * (xx + zz); rotMat[5] = 2f * (yz + wx)
        rotMat[6] = 2f * (xz + wy);       rotMat[7] = 2f * (yz - wx);       rotMat[8] = 1f - 2f * (xx + yy)
    }

    fun settled() = sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2]) < 0.02f
    fun stop() { w.fill(0f) }

    /** Back to identity orientation, at rest (used by the static OFF mode). */
    fun reset() { w.fill(0f); q[0] = 0f; q[1] = 0f; q[2] = 0f; q[3] = 1f; updateMat() }
}

/** 32-point radix-2 Cooley-Tukey FFT (iterative, bit-reversal + butterflies), applied row/column for 2D. */
object Fft32 {
    const val N = 32
    private val wr = FloatArray(N / 2) { cos(2.0 * PI * it / N).toFloat() }
    private val wi = FloatArray(N / 2) { sin(2.0 * PI * it / N).toFloat() }
    private val rev = IntArray(N) { Integer.reverse(it) ushr (32 - 5) }
    private val xr = FloatArray(N)
    private val xi = FloatArray(N)

    private fun fft1(re: FloatArray, im: FloatArray, off: Int, stride: Int, inverse: Boolean) {
        for (i in 0 until N) { val j = off + rev[i] * stride; xr[i] = re[j]; xi[i] = im[j] }
        var len = 2
        while (len <= N) {
            val half = len / 2; val step = N / len
            var s = 0
            while (s < N) {
                for (k in 0 until half) {
                    val twr = wr[k * step]; val twi = if (inverse) wi[k * step] else -wi[k * step]
                    val a = s + k; val b = a + half
                    val tr = xr[b] * twr - xi[b] * twi
                    val ti = xr[b] * twi + xi[b] * twr
                    xr[b] = xr[a] - tr; xi[b] = xi[a] - ti
                    xr[a] += tr; xi[a] += ti
                }
                s += len
            }
            len *= 2
        }
        for (i in 0 until N) { val j = off + i * stride; re[j] = xr[i]; im[j] = xi[i] }
    }

    /** In place 2D transform of an N x N row-major complex array (inverse is unscaled). */
    fun fft2(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (r in 0 until N) fft1(re, im, r * N, 1, inverse)
        for (c in 0 until N) fft1(re, im, c, N, inverse)
    }
}

/**
 * Spectral capillary-gravity waves on a periodic 32x32 patch (cell = 2 mm, i.e. 64 mm, about a phone width).
 * Every Fourier mode is an independent damped oscillator with the exact dispersion relation
 *     w(k) = sqrt(g k + (sigma/rho) k^3)        (mercury: sigma/rho = 3.6e-5 m^3/s^2)
 * advanced with the closed-form solution, so it is stable and exact for any dt.
 * Impulses are injected analytically (a Gaussian's Fourier transform is a Gaussian), so only inverse FFTs
 * are needed: 3 per frame (h, dh/dx, dh/dy). Periodic wrap is hidden by the window follow + shader fade mask.
 */
class SpectralWaves {
    private val n = Fft32.N
    private val m = n * n
    private val hr = FloatArray(m); private val hi = FloatArray(m)
    private val vr = FloatArray(m); private val vi = FloatArray(m)
    private val om = FloatArray(m); private val gam = FloatArray(m)
    private val kxi = FloatArray(m); private val kyi = FloatArray(m)   // rad per cell
    private val dkx = FloatArray(m); private val dky = FloatArray(m)   // derivative wavenumbers (Nyquist = 0)
    private val tr = FloatArray(m); private val ti = FloatArray(m)
    val h = FloatArray(m); val hx = FloatArray(m); val hy = FloatArray(m)
    var activity = 0f; private set

    init {
        val dxMeters = 0.002
        for (j in 0 until n) for (i in 0 until n) {
            val idx = j * n + i
            val mi = if (i <= n / 2) i else i - n
            val mj = if (j <= n / 2) j else j - n
            kxi[idx] = (2.0 * PI * mi / n).toFloat()
            kyi[idx] = (2.0 * PI * mj / n).toFloat()
            dkx[idx] = if (i == n / 2) 0f else kxi[idx]
            dky[idx] = if (j == n / 2) 0f else kyi[idx]
            val k = hypot(kxi[idx].toDouble(), kyi[idx].toDouble()) / dxMeters   // rad/m
            om[idx] = sqrt(9.81 * k + 3.6e-5 * k * k * k).toFloat()
            gam[idx] = (1.8 + 6e-5 * k * k).toFloat()                              // viscous + background damping
        }
    }

    fun clear() { hr.fill(0f); hi.fill(0f); vr.fill(0f); vi.fill(0f); activity = 0f }

    /** Translate the window by dyCells (shift theorem: multiply modes by e^{+i ky dy}). */
    fun shift(dyCells: Float) {
        if (abs(dyCells) < 1e-4f) return
        for (idx in 1 until m) {
            val th = kyi[idx] * dyCells; val c = cos(th); val s = sin(th)
            var a = hr[idx]; var b = hi[idx]; hr[idx] = a * c - b * s; hi[idx] = a * s + b * c
            a = vr[idx]; b = vi[idx]; vr[idx] = a * c - b * s; vi[idx] = a * s + b * c
        }
    }

    /** Add a Gaussian velocity impulse (peak [amp]) at cell (x0, y0). */
    fun kick(x0: Float, y0: Float, amp: Float, sigma: Float) {
        val s2 = sigma * sigma
        for (idx in 1 until m) {
            val k2 = kxi[idx] * kxi[idx] + kyi[idx] * kyi[idx]
            val g = amp * (2f * PI.toFloat() * s2) * exp(-0.5f * s2 * k2)
            val ph = -(kxi[idx] * x0 + kyi[idx] * y0)
            vr[idx] += g * cos(ph); vi[idx] += g * sin(ph)
        }
    }

    /** Exact damped-oscillator update of every mode. */
    fun step(dt: Float) {
        var act = 0.0
        for (idx in 1 until m) {
            val w = om[idx]; val g = gam[idx]
            val wd = sqrt(max(w * w - g * g, 1e-4f))
            val e = exp(-g * dt); val c = cos(wd * dt); val s = sin(wd * dt)
            val w2 = w * w
            var a = hr[idx]; var b = vr[idx]
            hr[idx] = e * (a * c + (b + g * a) / wd * s); vr[idx] = e * (b * c - (g * b + w2 * a) / wd * s)
            var a2 = hi[idx]; var b2 = vi[idx]
            hi[idx] = e * (a2 * c + (b2 + g * a2) / wd * s); vi[idx] = e * (b2 * c - (g * b2 + w2 * a2) / wd * s)
            act += (hr[idx] * hr[idx] + hi[idx] * hi[idx]) + (vr[idx] * vr[idx] + vi[idx] * vi[idx]) / w2
        }
        hr[0] = 0f; hi[0] = 0f; vr[0] = 0f; vi[0] = 0f
        activity = (sqrt(act) / m).toFloat()
    }

    /** Inverse FFTs -> h, dh/dx, dh/dy (per cell). */
    fun synth() {
        val inv = 1f / m
        for (idx in 0 until m) { tr[idx] = hr[idx]; ti[idx] = hi[idx] }
        Fft32.fft2(tr, ti, true)
        for (idx in 0 until m) h[idx] = (tr[idx] * inv).coerceIn(-1.5f, 1.5f)
        for (idx in 0 until m) { tr[idx] = -dkx[idx] * hi[idx]; ti[idx] = dkx[idx] * hr[idx] }
        Fft32.fft2(tr, ti, true)
        for (idx in 0 until m) hx[idx] = tr[idx] * inv
        for (idx in 0 until m) { tr[idx] = -dky[idx] * hi[idx]; ti[idx] = dky[idx] * hr[idx] }
        Fft32.fft2(tr, ti, true)
        for (idx in 0 until m) hy[idx] = tr[idx] * inv
    }
}

/**
 * Event-driven engine. Nothing is posted to Choreographer at rest (0 FPS): any touch/config change calls
 * [wake], the loop runs only until spring, Mobius warp, gyro and (2D only) waves are all at equilibrium,
 * renders a final clean frame, then stops. Main thread only.
 *
 * Render modes ([getRenderMode], polled on wake/tick):
 *   2 = 3D Volumetric (default): spring + SO(3) gyro with inertia tensor -> uRotMat. No FFT solver exists.
 *   1 = 2D Spectral: spring + Mobius + 32x32 FFT capillary-gravity waves (allocated only in this mode).
 *   0 = Static OFF: every solver snaps in 0 ms, one static frame, Choreographer is never touched.
 */
class FluidEngine(
    private val renderer: MercuryRenderer,
    private val getRenderMode: () -> Int = { Prefs.renderMode },
) {
    val state = FluidState()
    @Volatile var killSwitch = false      // master kill-switch: forces mode 0 regardless of Prefs

    private val spring = ClosedFormSpring3D(16f, 0.45f)
    private val mob = ClosedFormSpring3D(10f, 0.6f)
    private val gyro = GyroSO3()
    private var waves: SpectralWaves? = null          // non-null only while mode == 1
    private val vel = VelocityFilter()
    private val choreo by lazy { Choreographer.getInstance() }   // never created in OFF mode
    private val cb = Choreographer.FrameCallback { tick(it) }

    private var appliedMode = -1
    private var ripNeedsClear = true
    private var scheduled = false
    private var lastNs = 0L
    private var touching = false
    private var moved = false
    private var tx = 0f; private var ty = 0f; private var tz = 0f
    private var restX = 0f; private var restY = 0f
    private var side = 0
    private var resY = 1f

    private fun currentMode(): Int =
        if (killSwitch) Prefs.RENDER_OFF else getRenderMode().coerceIn(Prefs.RENDER_OFF, Prefs.RENDER_3D)

    /** Applies a mode change (allocate/free the FFT solver, reset ripple texture, reset gyro for OFF). */
    private fun syncMode(): Int {
        val m = currentMode()
        if (m == appliedMode) return m
        appliedMode = m
        state.renderMode = m
        if (m == Prefs.RENDER_2D) {
            if (waves == null) waves = SpectralWaves()
            state.ripY0 = spring.p[1] - 16f * state.ripCell
        } else {
            waves = null                  // zero CPU/memory overhead outside 2D
            ripNeedsClear = true
        }
        if (m == Prefs.RENDER_OFF) gyro.reset()
        return m
    }

    fun configure(resX: Int, resY: Int, side: Int, density: Float, landscape: Boolean, restYFrac: Float = Prefs.edgeY(landscape)) {
        this.side = side; this.resY = resY.toFloat()
        val s = state
        s.resX = resX.toFloat(); s.resY = resY.toFloat(); s.side = side.toFloat()
        s.ballR = 26f * density
        s.wallR = s.ballR * 0.9f
        s.smoothK = s.ballR * 1.15f
        s.ripCell = s.ballR * 0.45f
        s.ripAmp = s.ballR * 0.16f
        restX = s.ballR * 0.4f
        restY = restYFrac * resY
        tx = restX; ty = restY; tz = 0f
        spring.snapTo(restX, restY, 0f)
        mob.snapTo(0f, 0f, 0f)
        gyro.stop(); waves?.clear()
        s.ripY0 = restY - 16f * s.ripCell
        snap()
    }

    fun setGlass(amount: Float) { state.glass = amount.coerceIn(0f, 1f); wake() }

    /** Call after the render mode pref changes so the new mode takes effect immediately. */
    fun refreshMode() = wake()

    fun touchDown(x: Float, y: Float, tNs: Long) { touching = true; moved = true; vel.reset(x, y, tNs); setTarget(x, y); wake() }
    fun touchMove(x: Float, y: Float, tNs: Long) { moved = true; vel.add(x, y, tNs); setTarget(x, y); wake() }

    fun touchUp() {
        touching = false
        val vxEdge = if (side == 0) vel.vx else -vel.vx
        spring.v[0] += vxEdge * 0.1f
        spring.v[1] += vel.vy * 0.25f
        tx = restX; ty = restY; tz = 0f
        wake()
    }

    private fun setTarget(x: Float, y: Float) {
        val ex = if (side == 0) x else state.resX - x
        tx = ex.coerceIn(restX, max(restX, state.resX * 0.6f))
        ty = y.coerceIn(0f, resY)
        tz = -0.12f * tx
    }

    fun wake() {
        if (syncMode() == Prefs.RENDER_OFF) { snap(); return }   // OFF: no Choreographer scheduling at all
        if (!scheduled) { scheduled = true; lastNs = 0L; choreo.postFrameCallback(cb) }
    }

    fun stop() {
        if (scheduled) choreo.removeFrameCallback(cb)
        scheduled = false; lastNs = 0L
    }

    /** OFF path (and configure): jump every solver to its target, one static render, no loop. */
    fun snap() {
        syncMode()
        stop()
        spring.snapTo(if (touching) tx else restX, if (touching) ty else restY, if (touching) tz else 0f)
        mob.snapTo(0f, 0f, 0f)
        gyro.stop()
        if (state.renderMode == Prefs.RENDER_OFF) gyro.reset()
        waves?.let { it.clear(); it.synth() }
        fill(0f, 0f)
        renderer.render(state)
    }

    private fun tick(nowNs: Long) {
        scheduled = false
        if (syncMode() == Prefs.RENDER_OFF) { snap(); return }
        val dt = if (lastNs == 0L) 1f / 60f else ((nowNs - lastNs) * 1e-9f).coerceIn(0.001f, 0.064f)
        lastNs = nowNs
        val settled = advance(dt)
        renderer.render(state)
        if (settled) {
            lastNs = 0L
        } else {
            scheduled = true
            choreo.postFrameCallback(cb)
        }
    }

    private fun advance(dt: Float): Boolean {
        val s = state; val r = s.ballR
        val w = waves                       // null in 3D mode
        if (!moved) vel.fade(dt)
        moved = false
        val vxE = if (side == 0) vel.vx else -vel.vx
        val vyE = vel.vy
        val fingerSpeed = hypot(vxE, vyE)

        spring.t[0] = tx; spring.t[1] = ty; spring.t[2] = tz
        spring.step(dt)

        // Mobius parameter (2D path only), clamped so that |c| * (screen / R) < 0.6 (no pole on screen)
        val cmax = 0.6f / (max(s.resX, s.resY) / r)
        var cx = -vxE * cmax / (40f * r); var cy = -vyE * cmax / (40f * r)
        val cl = hypot(cx, cy)
        if (cl > cmax) { cx *= cmax / cl; cy *= cmax / cl }
        mob.t[0] = cx; mob.t[1] = cy; mob.t[2] = 0f
        mob.step(dt)

        // Rigid-body torque: finger drag while touching; in 3D the ball also rolls with its own velocity.
        if (touching) gyro.step(dt, -vyE * 0.004f, vxE * 0.004f, 0f)
        else if (s.renderMode == Prefs.RENDER_3D) gyro.step(dt, -spring.v[1] * 0.003f, spring.v[0] * 0.003f, 0f)
        else gyro.step(dt, 0f, 0f, 0f)

        val ballSpeed = hypot(spring.v[0], spring.v[1])
        if (w != null) {                    // 2D Spectral only: the 32x32 FFT solver
            val y0 = spring.p[1] - 16f * s.ripCell
            w.shift((y0 - s.ripY0) / s.ripCell)
            s.ripY0 = y0
            if (ballSpeed > 5f) {
                w.kick(spring.p[0] / s.ripCell, 16f, min(ballSpeed / (30f * r), 2f) * 40f * dt, 1.1f)
            }
            w.step(dt)
        }

        val done = spring.settled() && mob.settled(2e-5f, 1e-4f) && gyro.settled() &&
            (w == null || w.activity < 2e-3f) && fingerSpeed < 2f
        if (done) {
            if (!touching) spring.snapTo(restX, restY, 0f)
            mob.snapTo(0f, 0f, 0f); gyro.stop(); w?.clear()
        }
        w?.synth()
        fill(ballSpeed * dt * 0.002f, ballSpeed)
        return done
    }

    private fun fill(phaseAdd: Float, speed: Float) {
        val s = state
        s.ballX = spring.p[0]; s.ballY = spring.p[1]; s.ballZ = spring.p[2]
        s.phase += phaseAdd
        s.speed = (speed / (s.ballR * 20f)).coerceIn(0f, 1f)
        s.bulge = ((spring.p[0] - restX) * 0.5f).coerceIn(0f, 2.5f * s.ballR)
        s.mobX = mob.p[0]; s.mobY = mob.p[1]
        System.arraycopy(gyro.q, 0, s.quat, 0, 4)
        System.arraycopy(gyro.rotMat, 0, s.rotMat, 0, 9)
        val one = floatToHalf(1f)
        val w = waves
        if (w != null) {
            for (i in 0 until Fft32.N * Fft32.N) {
                s.rip[4 * i] = floatToHalf(w.h[i])
                s.rip[4 * i + 1] = floatToHalf(w.hx[i])
                s.rip[4 * i + 2] = floatToHalf(w.hy[i])
                s.rip[4 * i + 3] = one
            }
            s.ripVersion++
        } else if (ripNeedsClear) {         // flat ripple texture, written once per mode switch
            val zero = floatToHalf(0f)
            for (i in 0 until Fft32.N * Fft32.N) {
                s.rip[4 * i] = zero; s.rip[4 * i + 1] = zero; s.rip[4 * i + 2] = zero; s.rip[4 * i + 3] = one
            }
            ripNeedsClear = false
            s.ripVersion++
        }
    }
}

/**
 * Float -> IEEE 754 half-float bits (round to nearest even; handles zero, subnormals, overflow to infinity, NaN).
 * Same result as android.util.Half.toHalf, written out so the ripple texture needs no platform API.
 */
private fun floatToHalf(f: Float): Short {
    val x = f.toRawBits()
    val sign = (x ushr 16) and 0x8000
    val exp = (x ushr 23) and 0xFF
    var man = x and 0x7FFFFF
    if (exp == 0xFF) return (sign or 0x7C00 or (if (man != 0) 0x200 else 0)).toShort()   // Inf / NaN
    val e = exp - 127 + 15
    if (e >= 31) return (sign or 0x7C00).toShort()                                         // too big -> Inf
    val h: Int
    if (e <= 0) {                                                                           // subnormal half or zero
        if (e < -10) return sign.toShort()
        man = man or 0x800000
        val shift = 14 - e
        var r = man ushr shift
        val rem = man and ((1 shl shift) - 1)
        val half = 1 shl (shift - 1)
        if (rem > half || (rem == half && (r and 1) == 1)) r++
        h = r
    } else {                                                                                // normal half
        var r = (e shl 10) or (man ushr 13)
        val rem = man and 0x1FFF
        if (rem > 0x1000 || (rem == 0x1000 && (r and 1) == 1)) r++
        h = r
    }
    return (sign or h).toShort()
}
