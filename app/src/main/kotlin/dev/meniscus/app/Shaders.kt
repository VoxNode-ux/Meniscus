package dev.meniscus.app

import android.annotation.TargetApi
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Build
import android.view.TextureView
import android.view.View
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

/** Reused per-frame snapshot. Lengths in px; ball x is "edge space" (distance from the docked edge). */
class FluidState {
    @JvmField var resX = 1f
    @JvmField var resY = 1f
    @JvmField var side = 0f
    @JvmField var ballX = 0f
    @JvmField var ballY = 0f
    @JvmField var ballZ = 0f
    @JvmField var ballR = 40f
    @JvmField var wallR = 36f
    @JvmField var smoothK = 46f
    @JvmField var bulge = 0f
    @JvmField var phase = 0f
    @JvmField var speed = 0f
    @JvmField var glass = 0f        // 0 = opaque mercury, 1 = full Snell/Cauchy liquid-glass
    @JvmField var mobX = 0f         // Mobius c (complex)
    @JvmField var mobY = 0f
    @JvmField var ripY0 = 0f        // ripple window origin (px, edge space)
    @JvmField var ripCell = 30f     // px per spectral cell
    @JvmField var ripAmp = 12f      // px displacement per unit height
    @JvmField val quat = floatArrayOf(0f, 0f, 0f, 1f)
    /** 0 = Static OFF, 1 = 2D Spectral, 2 = 3D Volumetric. */
    @JvmField var renderMode = 2
    /** Body rotation, 3x3 COLUMN-MAJOR (uRotMat). Identity by default. */
    @JvmField val rotMat = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    /** Bumped whenever [rip] changes, so renderers only re-upload the ripple texture when needed. */
    @JvmField var ripVersion = 0
    /** 32x32 RGBA16F texels: (h, dh/dx, dh/dy, 1), row-major, row 0 = window top. */
    @JvmField val rip = ShortArray(Shaders.RIP_N * Shaders.RIP_N * 4)
}

interface MercuryRenderer {
    val view: View
    fun render(s: FluidState)
}

object Shaders {
    const val RIP_N = 32

    /**
     * One shader body for both backends (AGSL-style type names; GLSL maps them with #define).
     *
     * Pipeline per pixel (orthographic camera at +Z, pixel units):
     *  1. Conformal Mobius warp  f(z)=z/(1+cz), z=(p.xy-ball)/R  -> distance rescaled by |1+cz|^2 (=1/|f'|)
     *  2. Capillary ripple height h(x,y) from the CPU FFT solver (texture) displaces the SDF
     *  3. 24-step sphere trace of IQ polynomial smin(ball, bulging edge cylinder)
     *  4. At the hit point ONLY: second-order dual numbers (value + gradient + Hessian) pushed through
     *     the whole chain (Mobius, smin, ripple) -> exact normal and Young-Laplace mean curvature
     *  5. Shading: per-channel Fresnel mercury + thin-film iridescence (Snell + Cauchy n(lambda),
     *     film thickness modulated by Laplace pressure) blended with a Snell-refracted, dispersed,
     *     exact-dielectric-Fresnel liquid-glass mode; env rotated by the SO(3) gyro quaternion.
     */
    private const val COMMON = """
uniform float2 iRes;
uniform float3 uBall;
uniform float4 uCfg;   // ballR, wallR, smoothK, bulge
uniform float4 uView;  // side, phase, speed, glass
uniform float2 uMob;   // Mobius c
uniform float4 uRipP;  // window y0, cell px, amplitude px
uniform float4 uQ;     // gyro quaternion xyzw
uniform int uRenderMode;      // 2 = 3D volumetric, 1 = 2D spectral, 0 = static (rendered with the 2D path, flat waves)
uniform float3x3 uRotMat;     // body rotation, column-major (from the CPU SO(3) integrator)

const float3 LAM = float3(0.65, 0.55, 0.45);  // R,G,B wavelengths (um)

float smin(float a, float b, float k) {
    float h = max(k - abs(a - b), 0.0) / k;
    return min(a, b) - h * h * k * 0.25;
}

float3 warp(float2 q) {
    float2 z = (q - uBall.xy) / uCfg.x;
    float2 den = float2(1.0 + uMob.x * z.x - uMob.y * z.y, uMob.x * z.y + uMob.y * z.x);
    float n2 = max(dot(den, den), 0.05);
    float2 f = float2(z.x * den.x + z.y * den.y, z.y * den.x - z.x * den.y) / n2;
    return float3(uBall.xy + uCfg.x * f, n2);
}

float phiPlain(float3 p, float rip) {
    float3 w = warp(p.xy);
    float2 d = w.xy - uBall.xy;
    float sg = 2.2 * uCfg.x;
    float wallX = -0.35 * uCfg.y + uCfg.w * exp(-d.y * d.y / (2.0 * sg * sg));
    float ball = length(float3(d, p.z - uBall.z)) - uCfg.x;
    float wall = length(float2(w.x - wallX, p.z)) - uCfg.y;
    return smin(ball, wall, uCfg.z) * w.z - rip;
}

// ---- second-order dual numbers: value, gradient, Hessian wrt (x,y,z) ----
struct D { float v; float3 g; float3x3 h; };
float3x3 outer(float3 a, float3 b) { return float3x3(a.x * b, a.y * b, a.z * b); }
D dc(float c) { return D(c, float3(0.0), float3x3(0.0)); }
D dvar(float c, int ax) {
    float3 g = float3(ax == 0 ? 1.0 : 0.0, ax == 1 ? 1.0 : 0.0, ax == 2 ? 1.0 : 0.0);
    return D(c, g, float3x3(0.0));
}
D dadd(D a, D b) { return D(a.v + b.v, a.g + b.g, a.h + b.h); }
D dsub(D a, D b) { return D(a.v - b.v, a.g - b.g, a.h - b.h); }
D dscl(D a, float s) { return D(a.v * s, a.g * s, a.h * s); }
D dmul(D a, D b) {
    return D(a.v * b.v, a.g * b.v + a.v * b.g,
             a.h * b.v + b.h * a.v + outer(a.g, b.g) + outer(b.g, a.g));
}
D dinv(D a) {
    float i = 1.0 / a.v;
    return D(i, -a.g * (i * i), -a.h * (i * i) + outer(a.g, a.g) * (2.0 * i * i * i));
}
D dsqrt(D a) {
    float s = sqrt(max(a.v, 1.0e-6));
    return D(s, a.g / (2.0 * s), a.h / (2.0 * s) - outer(a.g, a.g) / (4.0 * s * s * s));
}
D dexp(D a) { float e = exp(a.v); return D(e, a.g * e, (a.h + outer(a.g, a.g)) * e); }
D dabs(D a) { if (a.v < 0.0) { return dscl(a, -1.0); } return a; }
D dmin(D a, D b) { if (a.v < b.v) { return a; } return b; }
D dmaxf(D a, float c) { if (a.v > c) { return a; } return dc(c); }
D dsmin(D a, D b, float k) {
    D h = dscl(dmaxf(dsub(dc(k), dabs(dsub(a, b))), 0.0), 1.0 / k);
    return dsub(dmin(a, b), dscl(dmul(h, h), k * 0.25));
}

// Same scene as phiPlain, evaluated in dual arithmetic (no hand-written derivatives anywhere).
D phiD(float3 p, D rip) {
    float R = uCfg.x;
    D px = dvar(p.x, 0); D py = dvar(p.y, 1); D pz = dvar(p.z, 2);
    D zx = dscl(dsub(px, dc(uBall.x)), 1.0 / R);
    D zy = dscl(dsub(py, dc(uBall.y)), 1.0 / R);
    D dr = dadd(dc(1.0), dsub(dscl(zx, uMob.x), dscl(zy, uMob.y)));
    D di = dadd(dscl(zy, uMob.x), dscl(zx, uMob.y));
    D n2 = dadd(dmul(dr, dr), dmul(di, di));
    D inv = dinv(n2);
    D fr = dmul(dadd(dmul(zx, dr), dmul(zy, di)), inv);
    D fi = dmul(dsub(dmul(zy, dr), dmul(zx, di)), inv);
    D dx = dscl(fr, R);
    D dy = dscl(fi, R);
    D dz = dsub(pz, dc(uBall.z));
    D ball = dsub(dsqrt(dadd(dadd(dmul(dx, dx), dmul(dy, dy)), dmul(dz, dz))), dc(R));
    float sg = 2.2 * R;
    D wallX = dadd(dc(-0.35 * uCfg.y), dscl(dexp(dscl(dmul(dy, dy), -1.0 / (2.0 * sg * sg))), uCfg.w));
    D wx = dsub(dadd(dx, dc(uBall.x)), wallX);
    D wall = dsub(dsqrt(dadd(dmul(wx, wx), dmul(pz, pz))), dc(uCfg.y));
    return dsub(dmul(dsmin(ball, wall, uCfg.z), n2), rip);
}

float4 ripAt(float2 q) {
    float2 uv = float2(q.x, q.y - uRipP.x) / (32.0 * uRipP.y);
    float4 s = sampleRip(uv);
    float m = smoothstep(0.0, 0.08, uv.y) * smoothstep(0.0, 0.08, 1.0 - uv.y) * smoothstep(0.0, 0.08, 1.0 - uv.x);
    return float4(s.xyz, m);
}

float3 qrot(float4 q, float3 v) { return v + 2.0 * cross(q.xyz, cross(q.xyz, v) + q.w * v); }

float3 refr(float3 I, float3 N, float eta) {   // Snell's law
    float c = dot(N, I);
    float k = 1.0 - eta * eta * (1.0 - c * c);
    if (k < 0.0) { return float3(0.0); }
    return eta * I - (eta * c + sqrt(k)) * N;
}

float3 studio(float3 r) {
    float h = r.y;
    float3 c = mix(float3(0.30, 0.33, 0.38), float3(0.92, 0.96, 1.0), smoothstep(-0.1, 0.9, h));
    c = mix(c, float3(0.03, 0.035, 0.045), smoothstep(0.0, 0.5, -h));
    float ph = uView.y;
    float box = 1.0 - smoothstep(0.0, 0.12, abs(r.x - 0.35 - 0.25 * sin(ph)) - 0.10);
    box *= 1.0 - smoothstep(0.0, 0.2, abs(r.y - 0.45) - 0.25);
    c += float3(1.6, 1.55, 1.5) * box;
    float rim = 1.0 - smoothstep(0.0, 0.15, abs(r.x + 0.7 + 0.2 * cos(ph)) - 0.05);
    c += float3(0.5, 0.65, 0.9) * rim * smoothstep(-0.3, 0.3, h);
    return c;
}

float4 shade2D(float2 fc) {
    float2 q = float2(uView.x > 0.5 ? iRes.x - fc.x : fc.x, fc.y);
    float4 rp = ripAt(q);
    float rip = uRipP.z * rp.w * rp.x;

    float t = 0.0;
    float md = 1.0e9;
    bool hit = false;
    for (int i = 0; i < 24; i++) {
        float d = phiPlain(float3(q, 400.0 - t), rip);
        md = min(md, d);
        if (d < 0.4) { hit = true; break; }
        t += d * 0.85;
        if (t > 800.0) { break; }
    }
    float a = hit ? 1.0 : clamp(1.0 - (md - 0.4) / 1.2, 0.0, 1.0);
    if (a <= 0.0) { return float4(0.0); }
    float3 p = float3(q, 400.0 - t);

    // ripple derivatives: exact spectral gradient (texture) + finite difference of it for the Hessian
    float2 uv = float2(q.x, q.y - uRipP.x) / (32.0 * uRipP.y);
    float du = 1.0 / 32.0;
    float4 xp = sampleRip(uv + float2(du, 0.0)); float4 xm = sampleRip(uv - float2(du, 0.0));
    float4 yp = sampleRip(uv + float2(0.0, du)); float4 ym = sampleRip(uv - float2(0.0, du));
    float s = uRipP.z * rp.w;
    float c1 = s / uRipP.y;
    float c2 = s / (uRipP.y * uRipP.y);
    float hxx = (xp.y - xm.y) * 0.5;
    float hxy = (xp.z - xm.z + yp.y - ym.y) * 0.25;
    float hyy = (yp.z - ym.z) * 0.5;
    D ripD = D(s * rp.x, float3(c1 * rp.y, c1 * rp.z, 0.0),
               float3x3(c2 * hxx, c2 * hxy, 0.0, c2 * hxy, c2 * hyy, 0.0, 0.0, 0.0, 0.0));

    D ph = phiD(p, ripD);
    float gl = max(length(ph.g), 1.0e-5);
    float3 n = ph.g / gl;                                      // exact analytical normal
    float tr = ph.h[0][0] + ph.h[1][1] + ph.h[2][2];
    float nHn = dot(n, ph.h * n);
    float Hm = 0.5 * (tr - nHn) / gl;                          // mean curvature = 1/2 div(n)
    float P = 2.0 * Hm * uCfg.x;                               // Young-Laplace pressure / (sigma/R): sphere = 2
    float Pc = clamp(P - 2.0, -3.0, 3.0);

    float ao = 1.0;
    float sc = 1.0;
    for (int i = 1; i <= 4; i++) {
        float hh = float(i) * 6.0;
        ao -= (hh - phiPlain(p + n * hh, rip)) * 0.12 * sc;
        sc *= 0.6;
    }
    ao = clamp(ao, 0.35, 1.0);

    if (uView.x > 0.5) { n.x = -n.x; }
    float3 v = float3(0.0, 0.0, 1.0);
    float3 L = normalize(float3(-0.4, 0.6, 0.7));
    float ndl = max(dot(n, L), 0.0);
    float cosT = clamp(dot(n, v), 0.0, 1.0);
    float4 qc = float4(-uQ.xyz, uQ.w);
    float3 r = reflect(-v, n);
    float3 env = studio(qrot(qc, r));

    // Cauchy dispersion n(lambda) = A + B / lambda^2 and Snell's law
    float3 nF = float3(1.46) + 0.0135 / (LAM * LAM);
    float3 cosR = sqrt(1.0 - (1.0 - cosT * cosT) / (nF * nF));

    // --- mercury: opaque metal + thin oxide film (interference uses Snell angle and n(lambda)) ---
    float3 F0 = float3(0.78, 0.80, 0.83);
    float3 Fm = F0 + (1.0 - F0) * pow(1.0 - cosT, 5.0);
    float3 diffuse = float3(0.78, 0.80, 0.84) * (0.10 + 0.35 * ndl);
    float3 merc = mix(diffuse, env, Fm) * ao;
    merc += float3(1.0) * pow(max(dot(r, L), 0.0), 90.0) * 1.1;
    float dnm = 0.38 + 0.05 * Pc + 0.04 * uView.z;   // film thickness (um)
    float3 film = 0.5 + 0.5 * cos(12.5663706 * nF * dnm * cosR / LAM);
    merc = mix(merc, merc * (0.75 + 0.5 * film), 0.30 * (1.0 - 0.6 * cosT));

    // --- liquid glass: dispersed refraction + exact unpolarized dielectric Fresnel ---
    float3 I = float3(0.0, 0.0, -1.0);
    float3 tR = refr(I, n, 1.0 / nF.x);
    float3 tG = refr(I, n, 1.0 / nF.y);
    float3 tB = refr(I, n, 1.0 / nF.z);
    float3 trans = float3(studio(qrot(qc, tR)).x, studio(qrot(qc, tG)).y, studio(qrot(qc, tB)).z);
    float3 cI = float3(cosT);
    float3 rs = (cI - nF * cosR) / (cI + nF * cosR);
    float3 rpp = (nF * cI - cosR) / (nF * cI + cosR);
    float3 Fd = 0.5 * (rs * rs + rpp * rpp);
    float3 glassC = env * Fd + trans * (1.0 - Fd) * float3(0.92, 0.96, 1.0);

    float3 col = mix(merc, glassC, uView.w);
    col *= 1.0 + 0.08 * Pc;                                     // Laplace-pressure accent (necks darken)
    col = 1.0 - exp(-col * 1.2);
    col += (fract(sin(dot(fc, float2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
    return float4(col * a, a);
}

// =====================================================================================
// uRenderMode == 2 : 3D volumetric path
//   - SDF = IQ smin( sphere , capsule ), evaluated in the body frame (coords rotated by uRotMat)
//   - exact normal + Young-Laplace curvature from second-order dual numbers (same D machinery as 2D)
//   - interior march: analytic curl-noise vortices (div u == 0 exactly), Beer-Lambert absorption,
//     Henyey-Greenstein single scattering, per-channel Snell refraction + Cauchy dispersion
// All geometry stays in "edge space" (mirrored for the right bezel); toW() maps back for env/light.
// =====================================================================================
float3 toW(float3 v) { return float3(uView.x > 0.5 ? -v.x : v.x, v.y, v.z); }

float phi3(float3 p) {
    float3 pc = p - uBall;
    float3 o = pc * uRotMat;                                   // R^T (p - c): body-frame coordinates
    float ball = length(o) - uCfg.x;
    float sg = 2.2 * uCfg.x;
    float wallX = -0.35 * uCfg.y + uCfg.w * exp(-pc.y * pc.y / (2.0 * sg * sg));
    float qy = p.y - clamp(p.y, -2.0 * uCfg.y, iRes.y + 2.0 * uCfg.y);
    float wall = length(float3(p.x - wallX, qy, p.z)) - uCfg.y;   // vertical capsule docked on the bezel
    return smin(ball, wall, uCfg.z);
}

D dcapY(D py, float y0, float y1) {                            // y - clamp(y, y0, y1)
    if (py.v < y0) { return dsub(py, dc(y0)); }
    if (py.v > y1) { return dsub(py, dc(y1)); }
    return dc(0.0);
}

D phi3D(float3 p) {
    float R = uCfg.x;
    D px = dvar(p.x, 0); D py = dvar(p.y, 1); D pz = dvar(p.z, 2);
    D cx = dsub(px, dc(uBall.x)); D cy = dsub(py, dc(uBall.y)); D cz = dsub(pz, dc(uBall.z));
    D ox = dadd(dadd(dscl(cx, uRotMat[0].x), dscl(cy, uRotMat[0].y)), dscl(cz, uRotMat[0].z));
    D oy = dadd(dadd(dscl(cx, uRotMat[1].x), dscl(cy, uRotMat[1].y)), dscl(cz, uRotMat[1].z));
    D oz = dadd(dadd(dscl(cx, uRotMat[2].x), dscl(cy, uRotMat[2].y)), dscl(cz, uRotMat[2].z));
    D ball = dsub(dsqrt(dadd(dadd(dmul(ox, ox), dmul(oy, oy)), dmul(oz, oz))), dc(R));
    float sg = 2.2 * R;
    D wallX = dadd(dc(-0.35 * uCfg.y), dscl(dexp(dscl(dmul(cy, cy), -1.0 / (2.0 * sg * sg))), uCfg.w));
    D ex = dsub(px, wallX);
    D qy = dcapY(py, -2.0 * uCfg.y, iRes.y + 2.0 * uCfg.y);
    D wall = dsub(dsqrt(dadd(dadd(dmul(ex, ex), dmul(qy, qy)), dmul(pz, pz))), dc(uCfg.y));
    return dsmin(ball, wall, uCfg.z);
}

// u = curl Psi with Psi = sum_j a_j sin(k_j.x + w_j t + f_j) e_j  =>  u = sum_j a_j cos(.) (k_j x e_j).
// Closed form, so div u = sum a_j (-sin) k_j.(k_j x e_j) = 0 exactly (no finite differences).
float3 curlNoise(float3 x, float t) {
    float3 u = float3(0.0);
    u += 1.00 * cos(dot(float3(1.7, 0.9, 1.3), x) + 0.9 * t) * cross(float3(1.7, 0.9, 1.3), float3(0.0, 0.0, 1.0));
    u += 0.70 * cos(dot(float3(-1.1, 2.1, 0.7), x) - 1.3 * t + 1.7) * cross(float3(-1.1, 2.1, 0.7), float3(1.0, 0.0, 0.0));
    u += 0.50 * cos(dot(float3(0.8, -1.4, 2.3), x) + 1.7 * t + 3.1) * cross(float3(0.8, -1.4, 2.3), float3(0.0, 1.0, 0.0));
    u += 0.35 * cos(dot(float3(2.6, 1.2, -1.8), x) - 2.1 * t + 4.4) * cross(float3(2.6, 1.2, -1.8), float3(0.577, 0.577, 0.577));
    return u * 0.35;
}

float sphereExit(float3 p, float3 d, float3 c, float R) {      // distance until the ray leaves the body sphere, -1 if none
    float3 m = p - c;
    float b = dot(m, d);
    float disc = b * b - (dot(m, m) - R * R);
    if (disc < 0.0) { return -1.0; }
    return max(-b + sqrt(disc), 0.0);
}

float hgPhase(float c, float g) {                              // Henyey-Greenstein, normalised so isotropic == 1
    float g2 = g * g;
    return (1.0 - g2) / pow(1.0 + g2 - 2.0 * g * c, 1.5);
}

float3 safeDir(float3 d, float3 fb) { if (dot(d, d) < 0.25) { return fb; } return normalize(d); }

float3 exitDir(float3 p, float3 d, float3 c, float R, float eta, float tFallback) {
    float te = sphereExit(p, d, c, R);
    if (te < 0.0) { te = tFallback; }
    float3 nE = normalize(p + d * te - c);
    float3 o = refr(d, -nE, eta);                               // glass -> air, Snell
    if (dot(o, o) < 0.25) { o = reflect(d, -nE); }              // total internal reflection
    return o;
}

float4 shade3D(float2 fc) {
    float2 q = float2(uView.x > 0.5 ? iRes.x - fc.x : fc.x, fc.y);
    float t = 0.0;
    float md = 1.0e9;
    bool hit = false;
    for (int i = 0; i < 28; i++) {
        float d = phi3(float3(q, 400.0 - t));
        md = min(md, d);
        if (d < 0.4) { hit = true; break; }
        t += d * 0.9;
        if (t > 800.0) { break; }
    }
    float a = hit ? 1.0 : clamp(1.0 - (md - 0.4) / 1.2, 0.0, 1.0);
    if (a <= 0.0) { return float4(0.0); }
    float3 p = float3(q, 400.0 - t);
    float R = uCfg.x;
    float3 c = uBall;

    // exact analytical normal + Young-Laplace mean curvature (dual numbers through the whole SDF)
    D ph = phi3D(p);
    float gl = max(length(ph.g), 1.0e-5);
    float3 n = ph.g / gl;
    float trH = ph.h[0][0] + ph.h[1][1] + ph.h[2][2];
    float nHn = dot(n, ph.h * n);
    float Hm = 0.5 * (trH - nHn) / gl;
    float Pc = clamp(2.0 * Hm * R - 2.0, -3.0, 3.0);

    float ao = 1.0;
    float sc = 1.0;
    for (int i = 1; i <= 4; i++) {
        float hh = float(i) * 6.0;
        ao -= (hh - phi3(p + n * hh)) * 0.12 * sc;
        sc *= 0.6;
    }
    ao = clamp(ao, 0.35, 1.0);

    float3 v = float3(0.0, 0.0, 1.0);
    float3 I = float3(0.0, 0.0, -1.0);
    float3 Le = toW(normalize(float3(-0.4, 0.6, 0.7)));        // light direction in edge space
    float cosT = clamp(dot(n, v), 0.0, 1.0);

    // Cauchy dispersion n(lambda) = A + B / lambda^2, Snell refraction per channel
    float3 nF = float3(1.46) + 0.0135 / (LAM * LAM);
    float3 cosR = sqrt(1.0 - (1.0 - cosT * cosT) / (nF * nF));
    float3 dR = safeDir(refr(I, n, 1.0 / nF.x), I);
    float3 dG = safeDir(refr(I, n, 1.0 / nF.y), I);
    float3 dB = safeDir(refr(I, n, 1.0 / nF.z), I);

    // ---- interior volume march along the green ray ----
    float tFb = 1.2 * uCfg.y;
    float tEx = sphereExit(p, dG, c, R);
    if (tEx < 0.0) { tEx = tFb; }
    tEx = clamp(tEx, 0.15 * R, 2.0 * R);
    float dn = (tEx / 12.0) / R;                               // step length in units of R
    float sig = mix(2.6, 0.9, uView.w) * clamp(1.0 + 0.15 * Pc, 0.6, 1.4);
    float3 sigT = float3(0.9, 0.6, 0.4) * sig;                 // spectral extinction coefficient (1/R)
    float albedo = 0.82;
    float cph = dot(Le, dG);
    float phase = 0.7 * hgPhase(cph, 0.55) + 0.3 * hgPhase(cph, -0.25);
    float3 lightCol = float3(1.0, 0.97, 0.92) * 2.0;
    float tt = uView.y * 2.0;
    float3 Tr = float3(1.0);
    float3 scat = float3(0.0);
    float3 adv = float3(0.0);
    for (int i = 0; i < 12; i++) {
        float3 s = p + dG * (tEx * (float(i) + 0.5) / 12.0);
        float3 b = ((s - c) * uRotMat) / R;                    // body-frame sample position
        float3 u = curlNoise(b * 1.6 + adv, tt);
        adv += u * 0.12;                                       // advect the sample point through the vortices
        float dye = 0.5 + 0.5 * sin(dot(b * 2.3 + adv, float3(1.0, 1.7, 0.6)) + 3.0 * length(u));
        float dens = 0.55 + 0.9 * dye;
        float3 stepT = exp(-sigT * dens * dn);                 // Beer-Lambert: T = exp(-int sigma_t ds)
        float tL = max(sphereExit(s, Le, c, R), 0.0);
        float3 Tl = exp(-sigT * dens * (tL / R));              // attenuation toward the light
        scat += Tr * (1.0 - stepT) * albedo * phase * Tl * lightCol;   // analytic in-scatter per step
        Tr *= stepT;
    }

    // transmitted background, one refraction per wavelength (chromatic dispersion)
    float3 oR = exitDir(p, dR, c, R, nF.x, tFb);
    float3 oG = exitDir(p, dG, c, R, nF.y, tFb);
    float3 oB = exitDir(p, dB, c, R, nF.z, tFb);
    float3 trans = float3(studio(toW(oR)).x, studio(toW(oG)).y, studio(toW(oB)).z);
    float3 body = trans * Tr + scat;

    // surface: mercury-like Fresnel (default) blended to exact dielectric Fresnel with the glass slider
    float3 envR = studio(toW(reflect(I, n)));
    float3 F0 = float3(0.35, 0.37, 0.40);
    float3 Fm = F0 + (1.0 - F0) * pow(1.0 - cosT, 5.0);
    float3 cI = float3(cosT);
    float3 rs = (cI - nF * cosR) / (cI + nF * cosR);
    float3 rpp = (nF * cI - cosR) / (nF * cI + cosR);
    float3 Fd = 0.5 * (rs * rs + rpp * rpp);
    float3 Fs = mix(Fm, Fd, uView.w);

    float3 col = envR * Fs + body * (1.0 - Fs);
    col += float3(1.0) * pow(max(dot(reflect(I, n), Le), 0.0), 90.0) * 0.9;
    col *= ao;
    col *= 1.0 + 0.08 * Pc;
    col = 1.0 - exp(-col * 1.2);
    col += (fract(sin(dot(fc, float2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
    return float4(col * a, a);
}

float4 shade(float2 fc) {
    if (uRenderMode == 2) { return shade3D(fc); }
    return shade2D(fc);                                         // 1 = 2D spectral, 0 = static (flat waves)
}
"""

    val AGSL: String = "uniform shader uRip;\nfloat4 sampleRip(float2 t) { return uRip.eval(t * 32.0); }\n" +
        COMMON + "\nhalf4 main(float2 fc) { return half4(shade(fc)); }\n"

    val GLSL_FRAG: String = """#version 300 es
precision highp float;
precision highp sampler2D;
#define float2 vec2
#define float3 vec3
#define float4 vec4
#define float3x3 mat3
uniform sampler2D uRip;
float4 sampleRip(float2 t) { return texture(uRip, t); }
""" + COMMON + """
out vec4 fragColor;
void main() { fragColor = shade(float2(gl_FragCoord.x, iRes.y - gl_FragCoord.y)); }
"""

    const val GLSL_VERT = """#version 300 es
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

    /** API 33+ -> AGSL View; API 30-32 -> GLES30 TextureView. */
    fun create(context: Context): MercuryRenderer =
        if (Build.VERSION.SDK_INT >= 33) AgslView(context) else GlesView(context)
}

@TargetApi(33)
internal class AgslView(context: Context) : View(context), MercuryRenderer {
    private val shader = RuntimeShader(Shaders.AGSL)
    private val paint = Paint().also { it.shader = shader }
    private val ripBmp = Bitmap.createBitmap(
        Shaders.RIP_N, Shaders.RIP_N, Bitmap.Config.RGBA_F16, true,
        ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
    override val view: View get() = this
    private var ripVer = -1

    override fun render(s: FluidState) {
        if (s.ripVersion != ripVer) {          // ripples only change in 2D mode (or once on a mode switch)
            ripBmp.copyPixelsFromBuffer(ShortBuffer.wrap(s.rip))
            val bs = BitmapShader(ripBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            bs.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
            shader.setInputShader("uRip", bs)
            ripVer = s.ripVersion
        }
        shader.setIntUniform("uRenderMode", s.renderMode)
        shader.setFloatUniform("uRotMat", s.rotMat)
        shader.setFloatUniform("iRes", s.resX, s.resY)
        shader.setFloatUniform("uBall", s.ballX, s.ballY, s.ballZ)
        shader.setFloatUniform("uCfg", s.ballR, s.wallR, s.smoothK, s.bulge)
        shader.setFloatUniform("uView", s.side, s.phase, s.speed, s.glass)
        shader.setFloatUniform("uMob", s.mobX, s.mobY)
        shader.setFloatUniform("uRipP", s.ripY0, s.ripCell, s.ripAmp, 0f)
        shader.setFloatUniform("uQ", s.quat[0], s.quat[1], s.quat[2], s.quat[3])
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}

internal class GlesView(context: Context) : TextureView(context),
    TextureView.SurfaceTextureListener, MercuryRenderer {

    override val view: View get() = this

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglCtx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prog = 0
    private var tex = 0
    private var uRes = 0; private var uBall = 0; private var uCfg = 0; private var uView = 0
    private var uMob = 0; private var uRipP = 0; private var uQ = 0; private var uRip = 0
    private var uMode = 0; private var uRot = 0
    private var ripVer = -1
    private var last: FluidState? = null
    private val ripBuf: ShortBuffer = ByteBuffer.allocateDirect(Shaders.RIP_N * Shaders.RIP_N * 8)
        .order(ByteOrder.nativeOrder()).asShortBuffer()

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    override fun render(s: FluidState) {
        last = s
        if (surf != EGL14.EGL_NO_SURFACE) draw(s)
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        try { initEgl(st) } catch (t: Throwable) { release() }      // stay blank instead of crashing the overlay
        last?.let { if (surf != EGL14.EGL_NO_SURFACE) draw(it) }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { last?.let { draw(it) } }
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { release(); return true }

    private fun initEgl(st: SurfaceTexture) {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        val attrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        val chose = EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, n, 0)
        val cfg = cfgs[0]
        if (!chose || n[0] <= 0 || cfg == null) { release(); return }       // no usable RGBA8 GLES3 config
        eglCtx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        surf = EGL14.eglCreateWindowSurface(dpy, cfg, st, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglCtx == EGL14.EGL_NO_CONTEXT || surf == EGL14.EGL_NO_SURFACE) { release(); return }
        EGL14.eglMakeCurrent(dpy, surf, surf, eglCtx)

        val vs = compile(GLES30.GL_VERTEX_SHADER, Shaders.GLSL_VERT)
        val fs = try { compile(GLES30.GL_FRAGMENT_SHADER, Shaders.GLSL_FRAG) } catch (t: Throwable) { GLES30.glDeleteShader(vs); throw t }
        prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs); GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
        fun loc(name: String) = GLES30.glGetUniformLocation(prog, name)
        uRes = loc("iRes"); uBall = loc("uBall"); uCfg = loc("uCfg"); uView = loc("uView")
        uMob = loc("uMob"); uRipP = loc("uRipP"); uQ = loc("uQ"); uRip = loc("uRip")
        uMode = loc("uRenderMode"); uRot = loc("uRotMat")
        ripVer = -1                       // fresh GL texture: force a re-upload on the next draw

        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0); tex = t[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        ripBuf.clear()
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, Shaders.RIP_N, Shaders.RIP_N, 0,
            GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, ripBuf)
    }

    private fun compile(type: Int, src: String): Int {
        val sh = GLES30.glCreateShader(type)
        GLES30.glShaderSource(sh, src)
        GLES30.glCompileShader(sh)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(sh)          // read the log BEFORE deleting the handle
            GLES30.glDeleteShader(sh)
            throw IllegalStateException(log)
        }
        return sh
    }

    private fun draw(s: FluidState) {
        EGL14.eglMakeCurrent(dpy, surf, surf, eglCtx)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(prog)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        if (s.ripVersion != ripVer) {
            ripBuf.clear(); ripBuf.put(s.rip); ripBuf.position(0)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, Shaders.RIP_N, Shaders.RIP_N,
                GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, ripBuf)
            ripVer = s.ripVersion
        }
        GLES30.glUniform1i(uMode, s.renderMode)
        GLES30.glUniformMatrix3fv(uRot, 1, false, s.rotMat, 0)
        GLES30.glUniform1i(uRip, 0)
        GLES30.glUniform2f(uRes, s.resX, s.resY)
        GLES30.glUniform3f(uBall, s.ballX, s.ballY, s.ballZ)
        GLES30.glUniform4f(uCfg, s.ballR, s.wallR, s.smoothK, s.bulge)
        GLES30.glUniform4f(uView, s.side, s.phase, s.speed, s.glass)
        GLES30.glUniform2f(uMob, s.mobX, s.mobY)
        GLES30.glUniform4f(uRipP, s.ripY0, s.ripCell, s.ripAmp, 0f)
        GLES30.glUniform4f(uQ, s.quat[0], s.quat[1], s.quat[2], s.quat[3])
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        EGL14.eglSwapBuffers(dpy, surf)
    }

    private fun release() {
        if (dpy == EGL14.EGL_NO_DISPLAY) return
        if (eglCtx != EGL14.EGL_NO_CONTEXT && surf != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(dpy, surf, surf, eglCtx)
            if (prog != 0) GLES30.glDeleteProgram(prog)
            if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        }
        prog = 0; tex = 0
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(dpy, surf)
        EGL14.eglDestroyContext(dpy, eglCtx)
        EGL14.eglTerminate(dpy)
        dpy = EGL14.EGL_NO_DISPLAY; eglCtx = EGL14.EGL_NO_CONTEXT; surf = EGL14.EGL_NO_SURFACE
    }
}
