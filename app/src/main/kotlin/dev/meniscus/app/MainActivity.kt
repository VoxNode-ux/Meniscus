package dev.meniscus.app

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.Spannable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private data class App(val label: String, val pkg: String) { val key = (label + " " + pkg).lowercase() }

    private val selected = HashSet<String>()
    private lateinit var adapter: AppAdapter
    private lateinit var overlayBtn: Button
    private lateinit var accBtn: Button
    private lateinit var modeLine: TextView
    private val segViews = ArrayList<TextView>()

    private lateinit var hero: FluidBezel
    private lateinit var headerRoot: LinearLayout
    private var introPlayed = false

    // ---- palette: obsidian + liquid glass, cyan -> violet accent. Always dark, independent of the system theme.
    private val bg0 = 0xFF04060C.toInt()
    private val bg1 = 0xFF0A1020.toInt()
    private val ink = 0xFFEAF2FF.toInt()
    private val inkDim = 0xFF8C9BB8.toInt()
    private val cyan = 0xFF4DF0FF.toInt()
    private val violet = 0xFF8B7CFF.toInt()
    private val okC = 0xFF5CFFB0.toInt()
    private val warnC = 0xFFFFC857.toInt()
    private val onAccent = 0xFF03101A.toInt()          // dark text on the bright accent fill (contrast)
    private val glass = 0x14FFFFFF
    private val hairline = 0x26FFFFFF

    /** Content gutter: 16 dp on phones, centres a ~600 dp column on tablets / foldables / landscape. */
    private val gutter by lazy { max(dp(16), (resources.displayMetrics.widthPixels - dp(600)) / 2) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private val light = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private fun pill(fill: Int, stroke: Int, radiusDp: Int) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun accentFill(radiusDp: Int) =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(cyan, violet)).apply {
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun rowLp(top: Int = 8) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(top) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selected.addAll(Prefs.whitelist(this))
        window.setBackgroundDrawable(GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(bg0, bg1, bg0)))

        val list = ListView(this).apply {
            divider = null
            clipToPadding = false
            setBackgroundColor(Color.TRANSPARENT)
            cacheColorHint = Color.TRANSPARENT
            selector = ColorDrawable(Color.TRANSPARENT)       // a full-width rectangle selector would fight the rounded rows
            setOnApplyWindowInsetsListener { v, ins ->
                val b = ins.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(0, b.top, 0, b.bottom)
                ins
            }
        }
        list.addHeaderView(buildHeader(), null, false)
        adapter = AppAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, v, pos, _ ->
            val item = adapter.getItem(pos - list.headerViewsCount) ?: return@setOnItemClickListener
            val on = selected.add(item.pkg)
            if (!on) selected.remove(item.pkg)
            Prefs.setWhitelist(this, selected)
            ((v as ViewGroup).getChildAt(0) as CheckBox).isChecked = on      // rebind just this row, not the whole list
            paintRow(v, on)
        }
        setContentView(list)
        // dark surface behind the bars -> light icons
        window.insetsController?.setSystemBarsAppearance(
            0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
        loadApps()
    }

    override fun onResume() {
        super.onResume()
        hero.engine.wake()
        val overlayOk = Settings.canDrawOverlays(this)
        paintStatus(overlayBtn, overlayOk, if (overlayOk) "Overlay permission  \u2713" else "Grant overlay permission")
        val accOk = MeniscusService.instance != null
        paintStatus(accBtn, accOk, if (accOk) "Accessibility service  \u2713 running" else "Enable accessibility service")
    }

    override fun onPause() { hero.engine.stop(); super.onPause() }     // no frame callbacks while backgrounded

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !introPlayed) { introPlayed = true; playIntro() }
    }

    /** Opening animation: the metaball is pulled out of the edge and released, so the real spring + SO(3) gyro bounce it back. */
    private fun playIntro() {
        hero.post {
            val e = hero.engine
            e.touchDown(hero.width * 0.62f, hero.height * 0.28f, SystemClock.uptimeMillis() * 1_000_000L)
            hero.postDelayed({ e.touchUp() }, 140)
        }
        for (i in 1 until headerRoot.childCount) {                       // staggered, GPU-only property animations
            val c = headerRoot.getChildAt(i)
            c.alpha = 0f; c.translationY = dp(22).toFloat()
            c.animate().alpha(1f).translationY(0f).setStartDelay(70L + 45L * i).setDuration(420)
                .setInterpolator(DecelerateInterpolator(2f)).start()
        }
    }

    // ------------------------------------------------------------ header

    private fun buildHeader(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gutter, dp(8), gutter, dp(8))
        }
        headerRoot = root
        // live fluid hero: height follows the screen (24 %, 150-260 dp), shows the real 3D/2D/OFF engine, follows the finger
        hero = FluidBezel(this, 0)
        hero.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.parent?.requestDisallowInterceptTouchEvent(true); hero.engine.touchDown(ev.x, ev.y, ev.eventTime * 1_000_000L) }
                MotionEvent.ACTION_MOVE -> hero.engine.touchMove(ev.x, ev.y, ev.eventTime * 1_000_000L)
                else -> hero.engine.touchUp()
            }
            true
        }
        val heroH = (resources.displayMetrics.heightPixels * 0.24f).toInt().coerceIn(dp(150), dp(260))
        root.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroH))

        // hairline of light under the hero
        root.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x00000000, 0x994DF0FF.toInt(), 0x998B7CFF.toInt(), 0x00000000)
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(6) })

        root.addView(TextView(this).apply {
            text = "MENISCUS"; textSize = 26f; letterSpacing = 0.32f
            typeface = light; setTextColor(ink)
            contentDescription = "Meniscus"
            isAccessibilityHeading = true
            setPadding(0, dp(14), 0, 0)
        })
        modeLine = TextView(this).apply {
            textSize = 11f; letterSpacing = 0.16f
            typeface = Typeface.MONOSPACE; setTextColor(cyan)
            setPadding(0, dp(4), 0, 0)
        }
        root.addView(modeLine)

        root.addView(label("Mode"))
        root.addView(segmented(), rowLp(0))
        root.addView(switchRow("Auto-Crop", Prefs.autoCrop(this)) { Prefs.setAutoCrop(this, it) }, rowLp(12))
        root.addView(switchRow("HUD", Prefs.hud(this)) { Prefs.setHud(this, it) }, rowLp(8))

        overlayBtn = statusButton().apply {
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        accBtn = statusButton().apply {
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(overlayBtn, rowLp(14))
        root.addView(accBtn, rowLp(8))

        root.addView(label("Whitelisted apps"))
        root.addView(EditText(this).apply {
            hint = "Search apps"
            isSingleLine = true
            textSize = 15f
            setTextColor(ink)
            setHintTextColor(inkDim)
            background = pill(glass, hairline, 14)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = adapter.filter(s?.toString().orEmpty())
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }, rowLp(2))
        return root
    }

    private fun label(t: String) = TextView(this).apply {
        text = t.uppercase(); textSize = 11f; letterSpacing = 0.18f
        typeface = medium
        setTextColor(inkDim)
        isAccessibilityHeading = true
        setPadding(0, dp(22), 0, dp(8))
    }

    private fun switchRow(title: String, initial: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = title; textSize = 16f
        typeface = medium
        setTextColor(ink)
        isChecked = initial
        background = pill(glass, hairline, 16)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        val checked = intArrayOf(android.R.attr.state_checked)
        thumbTintList = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(cyan, 0xFFB7C2D9.toInt()))
        trackTintList = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(0x664DF0FF, 0x33FFFFFF))
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    private fun statusButton() = Button(this).apply {
        isAllCaps = false
        textSize = 15f
        typeface = medium
        stateListAnimator = null                       // no Material elevation shadow: flat glass
        elevation = 0f
        minHeight = dp(52)
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    /** Green = done, amber = action needed. The text also says which, so colour is never the only signal. */
    private fun paintStatus(b: Button, ok: Boolean, text: String) {
        b.text = text
        b.setTextColor(if (ok) okC else warnC)
        val base = pill(if (ok) 0x145CFFB0 else 0x1AFFC857, if (ok) 0x665CFFB0 else 0x99FFC857.toInt(), 16)
        b.background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, null)
    }

    private fun modeCaption(m: Int) = when (m) {
        Prefs.RENDER_3D -> "LIQUID BEZEL  \u00B7  3D VOLUMETRIC"
        Prefs.RENDER_2D -> "LIQUID BEZEL  \u00B7  2D SPECTRAL"
        else -> "LIQUID BEZEL  \u00B7  STATIC"
    }

    private fun segmented(): LinearLayout {
        val labels = listOf("3D", "2D", "OFF")
        val names = listOf("3D volumetric, default", "2D spectral", "Off")
        val modes = listOf(Prefs.RENDER_3D, Prefs.RENDER_2D, Prefs.RENDER_OFF)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pill(glass, hairline, 16)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        fun paint() {
            val cur = Prefs.mode(this)
            modeLine.text = modeCaption(cur)
            segViews.forEachIndexed { i, tv ->
                val on = modes[i] == cur
                tv.isSelected = on
                tv.setTextColor(if (on) onAccent else ink)
                tv.background = if (on) accentFill(12) else null
            }
        }
        labels.forEachIndexed { i, t ->
            val tv = TextView(this).apply {
                val shown: CharSequence = if (i == 0) {
                    SpannableString("$t\ndefault").apply {
                        setSpan(RelativeSizeSpan(0.7f), t.length + 1, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                } else t
                text = shown
                contentDescription = names[i]
                typeface = medium
                gravity = Gravity.CENTER
                textSize = 15f
                setPadding(dp(8), dp(12), dp(8), dp(12))
                setOnClickListener {
                    Prefs.setMode(this@MainActivity, modes[i]); paint()
                    hero.engine.refreshMode()                                   // live preview of the chosen mode
                    animate().scaleX(1.07f).scaleY(1.07f).setDuration(90).withEndAction {
                        animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(3f)).start()
                    }.start()
                }
            }
            segViews.add(tv)
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                if (i > 0) marginStart = dp(4)
            })
        }
        paint()
        return row
    }

    // ------------------------------------------------------------ app list

    private fun rowBg(on: Boolean): InsetDrawable {
        val g = pill(if (on) 0x1F4DF0FF else glass, if (on) 0x994DF0FF.toInt() else hairline, 14)
        return InsetDrawable(g, gutter, dp(3), gutter, dp(3))
    }

    private val rowOff by lazy { rowBg(false).constantState!! }       // built once, stamped per row: no allocations while scrolling
    private val rowOn by lazy { rowBg(true).constantState!! }

    private fun paintRow(row: View, on: Boolean) {
        row.background = (if (on) rowOn else rowOff).newDrawable(resources)
        row.setPadding(gutter + dp(14), dp(9), gutter + dp(14), dp(9))   // setting a background resets the padding
    }

    private fun loadApps() {
        Thread {
            val pm = packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(intent, 0)
                .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
                .filter { it.pkg != packageName }
                .distinctBy { it.pkg }
                .sortedBy { it.label.lowercase() }
            runOnUiThread { if (!isDestroyed) adapter.setAll(apps) }
        }.start()
    }

    private inner class AppAdapter : BaseAdapter() {
        private var all: List<App> = emptyList()
        private var shown: List<App> = emptyList()
        private var query = ""

        fun setAll(a: List<App>) { all = a; filter(query) }

        fun filter(q: String) {
            query = q.trim()
            val lq = query.lowercase()
            shown = if (lq.isEmpty()) all else all.filter {
                it.key.contains(lq)
            }
            notifyDataSetChanged()
        }

        override fun getCount() = shown.size
        override fun getItem(position: Int): App? = shown.getOrNull(position)
        override fun getItemId(position: Int) = position.toLong()

        private inner class Holder(val check: CheckBox, val name: TextView, val pkg: TextView)

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row: View
            val h: Holder
            if (convertView == null) {
                val check = CheckBox(this@MainActivity).apply {
                    isClickable = false; isFocusable = false
                    buttonTintList = ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(cyan, inkDim)
                    )
                }
                val name = TextView(this@MainActivity).apply {
                    textSize = 16f; typeface = medium; setTextColor(ink)
                }
                val pkg = TextView(this@MainActivity).apply {
                    textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(inkDim)
                }
                val texts = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(name); addView(pkg)
                }
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(check)
                    addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                h = Holder(check, name, pkg)
                row.tag = h
            } else {
                row = convertView
                h = row.tag as Holder
            }
            val item = shown[position]
            val on = item.pkg in selected
            h.name.text = item.label
            h.pkg.text = item.pkg
            h.check.isChecked = on
            paintRow(row, on)
            return row
        }
    }
}
