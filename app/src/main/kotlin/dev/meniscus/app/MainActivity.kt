package dev.meniscus.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.WindowInsets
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
    private val segViews = ArrayList<TextView>()

    private val accent = 0xFF3D5AFE.toInt()
    private lateinit var hero: FluidBezel
    private lateinit var headerRoot: LinearLayout
    private var introPlayed = false

    // resolved once: obtainStyledAttributes per list row was a measurable scroll cost
    private val cPrimary by lazy { themeColor(android.R.attr.textColorPrimary) }
    private val cSecondary by lazy { themeColor(android.R.attr.textColorSecondary) }

    /** Content gutter: 16 dp on phones, centres a ~600 dp column on tablets / foldables / landscape. */
    private val gutter by lazy { max(dp(16), (resources.displayMetrics.widthPixels - dp(600)) / 2) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun themeColor(attr: Int): Int {
        val a = obtainStyledAttributes(intArrayOf(attr))
        val c = a.getColor(0, Color.GRAY)
        a.recycle()
        return c
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selected.addAll(Prefs.whitelist(this))

        val list = ListView(this).apply {
            divider = null
            clipToPadding = false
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
        }
        setContentView(list)
        loadApps()
    }

    override fun onResume() {
        super.onResume()
        hero.engine.wake()
        overlayBtn.text = if (Settings.canDrawOverlays(this)) "Overlay permission \u2713" else "Grant overlay permission"
        accBtn.text = if (MeniscusService.instance != null) "Accessibility service \u2713 running" else "Enable accessibility service"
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
        root.addView(TextView(this).apply { text = "Meniscus"; textSize = 28f; setTextColor(cPrimary) })
        root.addView(label("Mode"))
        root.addView(segmented())
        root.addView(switchRow("Auto-Crop", Prefs.autoCrop(this)) { Prefs.setAutoCrop(this, it) })
        root.addView(switchRow("HUD", Prefs.hud(this)) { Prefs.setHud(this, it) })

        overlayBtn = Button(this).apply {
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        accBtn = Button(this).apply {
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(overlayBtn)
        root.addView(accBtn)

        root.addView(label("Whitelisted apps"))
        root.addView(EditText(this).apply {
            hint = "Search apps"
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = adapter.filter(s?.toString().orEmpty())
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        })
        return root
    }

    private fun label(t: String) = TextView(this).apply {
        text = t; textSize = 13f
        setTextColor(cSecondary)
        setPadding(0, dp(16), 0, dp(6))
    }

    private fun switchRow(title: String, initial: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = title; textSize = 16f
        isChecked = initial
        setPadding(0, dp(10), 0, dp(10))
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    private fun segmented(): LinearLayout {
        val labels = listOf("3D", "2D", "OFF")
        val modes = listOf(Prefs.RENDER_3D, Prefs.RENDER_2D, Prefs.RENDER_OFF)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val normal = cPrimary

        fun paint() {
            val cur = Prefs.mode(this)
            segViews.forEachIndexed { i, tv ->
                val on = modes[i] == cur
                tv.setTextColor(if (on) Color.WHITE else normal)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (on) accent else Color.TRANSPARENT)
                    setStroke(dp(1), if (on) accent else 0x55888888)
                }
            }
        }
        labels.forEachIndexed { i, t ->
            val tv = TextView(this).apply {
                text = if (i == 0) "$t (Default)" else t
                gravity = Gravity.CENTER
                textSize = 14f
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
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = dp(6)
            })
        }
        paint()
        return row
    }

    // ------------------------------------------------------------ app list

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
                val check = CheckBox(this@MainActivity).apply { isClickable = false; isFocusable = false }
                val name = TextView(this@MainActivity).apply {
                    textSize = 16f; setTextColor(cPrimary)
                }
                val pkg = TextView(this@MainActivity).apply {
                    textSize = 12f; setTextColor(cSecondary)
                }
                val texts = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(name); addView(pkg)
                }
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(gutter, dp(8), gutter, dp(8))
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
            h.name.text = item.label
            h.pkg.text = item.pkg
            h.check.isChecked = item.pkg in selected
            return row
        }
    }
}
