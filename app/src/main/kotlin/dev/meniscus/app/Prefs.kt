package dev.meniscus.app

import android.content.Context
import android.content.SharedPreferences

/**
 * The single SharedPreferences store ("meniscus_prefs.xml"). Call [init] (or any ctx-based accessor, which
 * initialises lazily) before use. Legacy "meniscus.xml" values (old MeniscusPrefs, inverted mode numbers) and the
 * old boolean anim_enabled are migrated once on first init.
 */
object Prefs {
    /** Render modes: 0 = Static OFF, 1 = 2D Spectral, 2 = 3D Volumetric (default). */
    const val RENDER_OFF = 0
    const val RENDER_2D = 1
    const val RENDER_3D = 2

    private const val FILE = "meniscus_prefs"
    private const val LEGACY_FILE = "meniscus"            // old MeniscusPrefs: MODE_3D=0, MODE_2D=1, MODE_OFF=2
    private const val K_ALLOWED = "allowed_apps"
    private const val K_EDGE_P = "edge_y_portrait"
    private const val K_EDGE_L = "edge_y_landscape"
    private const val K_MODE = "render_mode"
    private const val K_LAST = "last_active_mode"
    private const val K_ANIM_LEGACY = "anim_enabled"
    private const val K_CROP = "autocrop_enabled"
    private const val K_HUD = "hud_enabled"

    private lateinit var store: SharedPreferences

    fun init(context: Context) {
        if (::store.isInitialized) return
        val app = context.applicationContext
        store = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        migrateLegacy(app)
        Telemetry.mode.set(renderMode)          // HUD/tile see the true mode from the first moment
    }

    /** The backing store, e.g. for registerOnSharedPreferenceChangeListener. */
    fun sp(context: Context): SharedPreferences { init(context); return store }

    private fun fromLegacyMode(m: Int) = when (m) { 0 -> RENDER_3D; 1 -> RENDER_2D; else -> RENDER_OFF }

    private fun migrateLegacy(app: Context) {
        val e = store.edit()
        if (store.contains(K_ANIM_LEGACY)) {
            if (!store.contains(K_MODE)) e.putInt(K_MODE, if (store.getBoolean(K_ANIM_LEGACY, true)) RENDER_3D else RENDER_OFF)
            e.remove(K_ANIM_LEGACY)
        }
        val old = app.getSharedPreferences(LEGACY_FILE, Context.MODE_PRIVATE)
        if (old.all.isNotEmpty()) {
            if (old.contains("mode") && !store.contains(K_MODE)) e.putInt(K_MODE, fromLegacyMode(old.getInt("mode", 0)))
            if (old.contains("last_active_mode") && !store.contains(K_LAST)) e.putInt(K_LAST, fromLegacyMode(old.getInt("last_active_mode", 0)))
            if (old.contains("auto_crop") && !store.contains(K_CROP)) e.putBoolean(K_CROP, old.getBoolean("auto_crop", true))
            if (old.contains("hud") && !store.contains(K_HUD)) e.putBoolean(K_HUD, old.getBoolean("hud", false))
            if (old.contains("whitelist") && !store.contains(K_ALLOWED)) e.putStringSet(K_ALLOWED, HashSet(old.getStringSet("whitelist", emptySet()) ?: emptySet()))
            old.edit().clear().apply()
        }
        e.apply()
    }

    // ---- ctx-based API (safe before init) ----
    fun getRenderMode(ctx: Context): Int { init(ctx); return renderMode }
    fun mode(ctx: Context): Int = getRenderMode(ctx)
    fun setMode(ctx: Context, m: Int) { init(ctx); renderMode = m }
    fun lastActiveMode(ctx: Context): Int { init(ctx); return store.getInt(K_LAST, RENDER_3D).coerceIn(RENDER_2D, RENDER_3D) }
    fun autoCrop(ctx: Context): Boolean { init(ctx); return store.getBoolean(K_CROP, true) }
    fun setAutoCrop(ctx: Context, v: Boolean) { init(ctx); store.edit().putBoolean(K_CROP, v).apply() }
    fun hud(ctx: Context): Boolean { init(ctx); return store.getBoolean(K_HUD, false) }
    fun setHud(ctx: Context, v: Boolean) { init(ctx); store.edit().putBoolean(K_HUD, v).apply() }
    fun whitelist(ctx: Context): Set<String> { init(ctx); return HashSet(store.getStringSet(K_ALLOWED, emptySet()) ?: emptySet()) }
    fun setWhitelist(ctx: Context, s: Set<String>) { init(ctx); store.edit().putStringSet(K_ALLOWED, HashSet(s)).apply() }

    /** 0 = Static OFF (zero-frame), 1 = 2D Spectral, 2 = 3D Volumetric (default). Remembers the last animated mode. */
    var renderMode: Int
        get() = store.getInt(K_MODE, RENDER_3D).coerceIn(RENDER_OFF, RENDER_3D)
        set(v) {
            val m = v.coerceIn(RENDER_OFF, RENDER_3D)
            val e = store.edit().putInt(K_MODE, m)
            if (m != RENDER_OFF) e.putInt(K_LAST, m)
            e.apply()
            Telemetry.mode.set(m)                  // every writer (tile, MainActivity, service) keeps telemetry current
        }

    /** Handle vertical centre as a 0..1 fraction of screen height. */
    var edgeYPortrait: Float
        get() = store.getFloat(K_EDGE_P, 0.5f)
        set(v) { store.edit().putFloat(K_EDGE_P, v.coerceIn(0f, 1f)).apply() }

    var edgeYLandscape: Float
        get() = store.getFloat(K_EDGE_L, 0.5f)
        set(v) { store.edit().putFloat(K_EDGE_L, v.coerceIn(0f, 1f)).apply() }

    fun edgeY(landscape: Boolean): Float = if (landscape) edgeYLandscape else edgeYPortrait
    fun setEdgeY(landscape: Boolean, v: Float) { if (landscape) edgeYLandscape = v else edgeYPortrait = v }
}
