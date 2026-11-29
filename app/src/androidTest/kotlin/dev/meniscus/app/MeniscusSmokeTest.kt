package dev.meniscus.app

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Emulator smoke tests: the pieces the JVM suite can only stub (real SharedPreferences, Half, Choreographer). */
@RunWith(AndroidJUnit4::class)
class MeniscusSmokeTest {

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class CountingRenderer : MercuryRenderer {
        var frames = 0
        override val view: android.view.View get() = throw UnsupportedOperationException()
        override fun render(s: FluidState) { frames++ }
    }

    @Test fun packageNameIsStable() = assertEquals("dev.meniscus.app", ctx.packageName)

    @Test fun prefsRoundTripAndTelemetryFollowMode() {
        Prefs.setMode(ctx, Prefs.RENDER_2D)
        assertEquals(Prefs.RENDER_2D, Prefs.mode(ctx))
        assertEquals(Prefs.RENDER_2D, Telemetry.mode.get())
        Prefs.setMode(ctx, Prefs.RENDER_OFF)
        assertEquals(Prefs.RENDER_OFF, Telemetry.mode.get())
        assertEquals(Prefs.RENDER_2D, Prefs.lastActiveMode(ctx))        // OFF never overwrites the last animated mode
        Prefs.setMode(ctx, Prefs.RENDER_3D)
        assertEquals(Prefs.RENDER_3D, Prefs.mode(ctx))
    }

    @Test fun offModeSnapsWithRealAndroidClasses() {
        val r = CountingRenderer()
        val e = FluidEngine(r) { Prefs.RENDER_OFF }
        e.configure(1080, 2400, 0, 2.75f, false, 0.5f)
        val before = r.frames
        e.touchDown(300f, 900f, 0L)
        assertEquals(before + 1, r.frames)
        assertEquals(300f, e.state.ballX, 1e-3f)
        e.touchUp()
        assertEquals(before + 2, r.frames)
    }

    @Test fun killSwitchBeatsPrefs() {
        val r = CountingRenderer()
        val e = FluidEngine(r) { Prefs.RENDER_3D }
        e.configure(1080, 2400, 0, 2.75f, false, 0.5f)
        e.killSwitch = true
        e.wake()
        assertEquals(Prefs.RENDER_OFF, e.state.renderMode)
    }

    @Test fun shaderFactoryCreatesARenderer() {
        // AGSL (API 33+) or GLES30 fallback must construct without throwing on a real device image
        assertTrue(Shaders.create(ctx).view != null)
    }
}
