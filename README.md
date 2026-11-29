# Meniscus

Liquid-metal edge handle for Android: one tap on the bezel captures the screen, hold for a 3-frame burst, double-tap for the subtitle strip.
`dev.meniscus.app` · compileSdk/targetSdk 37 · Kotlin 2.4.21 · **zero runtime dependencies, no INTERNET permission**.

## Architecture

```mermaid
flowchart LR
  T[Touch ACTION_DOWN on bezel] --> S[MeniscusService<br/>AccessibilityService]
  S -- overlay alpha 0, same call stack --> O[EdgeMetaballView]
  S -- takeScreenshot --> P[ImagePipeline<br/>single worker thread]
  P --> B[HardwareBuffer -> ARGB_8888 copy -> buffer.close]
  B --> C[CropMath<br/>Otsu-Sobel letterbox]
  C --> W[MediaStore PNG<br/>Pictures/Meniscus]
  subgraph FE[FluidEngine - event driven, 0 FPS at rest]
    K[ClosedFormSpring3D] --> G[GyroSO3<br/>SO3 exp-map]
    K --> M[Mobius spring]
    SW[SpectralWaves 32x32 FFT<br/>2D mode only]
  end
  FE --> R[MercuryRenderer<br/>AGSL / GLES]
  Q[Telemetry atomics] -. HUD 2 Hz .-> O
```

Render modes (`Prefs.renderMode`): `2` 3D volumetric (default, no FFT solver allocated) · `1` 2D spectral · `0` OFF (every solver snaps in the calling frame, Choreographer is never touched).

## Math the tests prove

| # | Claim | Equation |
|---|---|---|
| 1 | Orientation stays on the unit 3-sphere | $\mathbf q_{n+1}=\mathbf q_n\otimes\left(\hat{\boldsymbol\omega}\sin\tfrac{\lVert\boldsymbol\omega\rVert h}{2},\ \cos\tfrac{\lVert\boldsymbol\omega\rVert h}{2}\right)$, $\ \lVert\mathbf q\rVert=1\pm10^{-6}$; body rates: $I\dot{\boldsymbol\omega}=(I\boldsymbol\omega)\times\boldsymbol\omega+\boldsymbol\tau-cI\boldsymbol\omega$ |
| 2 | Curl-noise is incompressible | $\mathbf u=\nabla\times\boldsymbol\Psi,\ \boldsymbol\Psi=\sum_j a_j\sin(\mathbf k_j\!\cdot\!\mathbf x+\omega_j t+\phi_j)\mathbf e_j\ \Rightarrow\ \nabla\!\cdot\!\mathbf u=-\sum_j a_j\sin(\cdot)\,\mathbf k_j\!\cdot\!(\mathbf k_j\times\mathbf e_j)=0$ |
| 3 | Capillary-gravity waves, exact per mode | $\omega^2(k)=gk+\tfrac{\sigma}{\rho}k^3$; $\ \hat h(t{+}\Delta)=e^{-\gamma\Delta}\!\left[\hat h\cos\omega_d\Delta+\tfrac{\hat v+\gamma\hat h}{\omega_d}\sin\omega_d\Delta\right]$; Parseval $\sum_x\lvert h\rvert^2=\tfrac1{N^2}\sum_k\lvert\hat h\rvert^2$ |
| 4 | O(1) oscillator, any $\Delta t$ | $e(t)=e^{-\zeta\omega_0 t}\!\left[e_0\cos\omega_d t+\tfrac{v_0+\zeta\omega_0e_0}{\omega_d}\sin\omega_d t\right]$, $\ \omega_d=\omega_0\sqrt{1-\zeta^2}$ (+ over/critically damped branches) |
| 5 | OFF mode | $\text{state}\leftarrow\text{target}$, one `render()`, 0 scheduled callbacks |
| 6 | Letterbox detector | $t^*=\arg\min_t\,w_0\sigma_0^2+w_1\sigma_1^2$; a row/column is a bar iff $E\le\min(t^*,8)\ \wedge\ \bar L\le28$ on a stride-4 grid |

## Verification matrix

| Layer | Tool | Where |
|---|---|---|
| Math proofs | FluidPhysicsTest (JUnit 6) | CI, pure JVM |
| Policy: manifest, permissions, no network APIs, empty runtime deps, SDK targets | ProjectPolicyTest | CI, pure JVM |
| Static analysis | Android Lint, fatal on security rules | CI |
| Dependency allowlist | releaseRuntimeClasspath = Kotlin stdlib only | CI |
| APK facts | apkanalyzer + apksigner: no INTERNET, not debuggable, SDKs, namespaces, signature | CI + verify_release.sh |
| Real Android classes | MeniscusSmokeTest on an emulator | emulator.yml |
| Perf, leaks, crashes | tap latency, gfxinfo, 50-cycle leak audit, monkey | verify_release.sh on a device |

## Run

```bash
./gradlew :app:testDebugUnitTest --tests 'dev.meniscus.app.FluidPhysicsTest'   # six proofs, pure JVM
./gradlew :app:assembleRelease
./verify_release.sh --setup --target com.android.settings --unit                # device + APK gates, writes verify_report.md
./verify_release.sh --only apk --apk app/build/outputs/apk/release/app-release.apk
```

## Acceptance tables

Math proofs (`FluidPhysicsTest`). "Reference" = a float32 NumPy model of the same algorithm, **not** a JVM run: fill in from your first green test report.

| Proof | Bound asserted | Reference |
|---|---|---|
| 1 SO(3) norm, 10 000 steps | $\lvert\lVert q\rVert-1\rvert\le10^{-6}$; $R^TR=I$ within $10^{-5}$ | ≈1.5e-7 / ≈1.2e-6 |
| 2 curl-noise divergence | $\lvert\nabla\cdot u\rvert\le10^{-6}$ on 2 000 points (control field must read >0.05) | ≈1e-8 (control ≈1.06) |
| 3 FFT solver | Parseval rel. err $\le10^{-4}$ (h, h_x, h_y); energy non-increasing; step composition $\le2\cdot10^{-4}$ | ≈2e-7 |
| 4 spring at dt = 100.0f | 0 NaN/Inf; $\lvert p-t\rvert\le10^{-3}$ for 24 (ω₀, ζ) pairs | 0 NaN |
| 5 OFF snap | 1 render per event, median < 1 ms, no pending callback | — |
| 6 cropper, 1800×2400 | 16:9 → exactly 1800×1012; asymmetric → 1800×1100; top-bar-only → 1800×1600; dark textured / slivers / all-black / <40 % → no crop | exact (Python port) |

Device gates (`verify_release.sh`). Measured values are written to `verify_report.md`; nothing below was measured on hardware yet.

| Gate | Pass criterion | Measured |
|---|---|---|
| Single edge tap, touch → frame captured | p95 < 35 ms | — |
| 3-finger swipe, touch → PNG on disk | informational, 150–250 ms | — |
| gfxinfo idle, 120 / 144 Hz × 3D / 2D | 0 frames in 6 s | — |
| gfxinfo interaction, same matrix | 0 janky frames | — |
| 50 app-switch cycles | Graphics ≤ +2 MB, native ≤ +6 MB, SurfaceFlinger ≤ +2 MB, dmabuf ≤ +1 MB vs cycle 10 | — |
| apkanalyzer | no `INTERNET`/`ACCESS_NETWORK_STATE`; DEX namespaces ⊆ `dev.meniscus.app`, `kotlin.*`; no `.so`, no `META-INF/*.version` | — |

Notes: tap latency is `Telemetry` capture time logged only when `setprop log.tag.MeniscusTelemetry DEBUG` (the script sets it); it includes ~2 ms of `sendevent` process start. The 3-finger baseline needs a ROM that ships that gesture.

## Wiring (single source of truth)

`MeniscusService` hosts `FluidBezel` (`Shaders.create` renderer + `FluidEngine`); `Prefs` is the only store (`meniscus_prefs.xml`, OFF=0, 2D=1, 3D=2, legacy `meniscus.xml` migrated once); `MeniscusTileService` is registered in the manifest. `EdgeMetaballView`, `MeniscusPrefs`, `FluidLoop`, `servicePaused`, `animEnabled` are gone.

## Layout changes made for testability

* `CropMath.kt`: letterbox/Otsu code moved verbatim out of `ImagePipeline` (no `android.*`); `ImagePipeline.detectLetterbox` now wraps it in a `Rect`.
* `Telemetry.recordLatency`: opt-in `Log.d` for the benchmark.
* `build.gradle.kts`: `testImplementation` JUnit Jupiter 6.1.3 only; `isReturnDefaultValues = true`. The runtime classpath stays empty.
* Root `settings.gradle.kts`/`build.gradle.kts`/`gradle.properties`/wrapper properties added (run `gradle wrapper` once to create `gradlew` + jar). The shader draws in a 160x240 dp non-touchable strip with a separate 38x96 dp touch target, so the metaball can stretch without clipping or stealing touches.
* `res/values/strings.xml`: the `a11y_description` string the accessibility config already referenced.
