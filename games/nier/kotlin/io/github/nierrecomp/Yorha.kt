package io.github.nierrecomp

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.PI

internal fun Context.dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)

/**
 * NieR:Automata's menu look: warm grey paper, dark ink, thin lines, square corners, and the highlighted entry drawn
 * inverted (paper on ink). Everything is built in code, so there are no layout files to ship.
 */
object Yorha {
    @JvmField val PAPER: Int = Color.rgb(205, 200, 176)
    @JvmField val PAPER_DARK: Int = Color.rgb(186, 181, 158)
    @JvmField val INK: Int = Color.rgb(74, 70, 62)
    @JvmField val INK_DEEP: Int = Color.rgb(52, 49, 42)
    @JvmField val INK_SOFT: Int = Color.rgb(122, 117, 104)
    @JvmField val WARN: Int = Color.rgb(165, 62, 46)
    @JvmField val LINE: Int = Color.argb(70, 52, 49, 42)

    // The closest thing Android ships to the game's narrow geometric menu font.
    private fun cond(w: Int): Typeface = Typeface.create(Typeface.create("sans-serif-condensed", Typeface.NORMAL), w, false)
    @JvmField var FONT: Typeface = cond(600)
    @JvmField var FONT_LIGHT: Typeface = cond(750)
    @JvmField var FONT_BOLD: Typeface = cond(850)

    /** The game's own Rodin: not shipped (it is licensed). Put Rodin.ttf / Rodin.otf in the game data folder to use it. */
    fun loadFont(dir: java.io.File) {
        try {
            val f = dir.listFiles()?.firstOrNull { it.name.startsWith("rodin", true) && (it.name.endsWith(".ttf", true) || it.name.endsWith(".otf", true)) } ?: return
            val t = Typeface.createFromFile(f)
            FONT = t; FONT_BOLD = Typeface.create(t, Typeface.BOLD); FONT_LIGHT = FONT_BOLD
        } catch (e: Exception) { }
    }

    /** Text colour that flips to paper while the view (or the parent it mirrors) is pressed. */
    fun flipOnPress(normal: Int): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()), intArrayOf(PAPER, normal))

    /** Transparent, ink while pressed. */
    fun pressBackground(): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(INK))
        addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    }

    fun text(ctx: Context, s: CharSequence, sp: Float, color: Int = INK, bold: Boolean = false,
             spacing: Float = 0.03f): TextView = TextView(ctx).apply {
        text = s
        setTextColor(color)
        textSize = sp
        typeface = if (bold) FONT_BOLD else FONT
        letterSpacing = spacing
        includeFontPadding = false
    }

    fun line(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(LINE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1.coerceAtLeast(ctx.dp(1)))
    }
}

/** Builds the rows of a page. All rows are one line, 36 dp tall, so a page shows a lot at once. */
class YorhaRows(private val ctx: Context) {
    private val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
    private val match = LinearLayout.LayoutParams.MATCH_PARENT

    private fun rowBase(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ctx.dp(36)
        setPadding(ctx.dp(10), ctx.dp(2), ctx.dp(8), ctx.dp(2))
    }

    private fun mirror(t: TextView, normal: Int) {
        t.isDuplicateParentStateEnabled = true
        t.setTextColor(Yorha.flipOnPress(normal))
    }

    /** The page's name: a bold caps title over a rule. */
    fun title(parent: LinearLayout, s: String) {
        val t = Yorha.text(ctx, s.uppercase(Locale.ROOT), 22f, Yorha.INK_DEEP, false, 0.14f)
        t.typeface = Yorha.FONT_LIGHT
        t.setPadding(ctx.dp(10), ctx.dp(2), 0, ctx.dp(6))
        parent.addView(t)
        parent.addView(Yorha.line(ctx))
    }

    /** A small caps group label. */
    fun section(parent: LinearLayout, s: String) {
        val t = Yorha.text(ctx, s.uppercase(Locale.ROOT), 11f, Yorha.INK_SOFT, true, 0.16f)
        t.setPadding(ctx.dp(10), ctx.dp(12), 0, ctx.dp(3))
        parent.addView(t)
    }

    /** A paragraph of help text. */
    fun note(parent: LinearLayout, s: String, color: Int = Yorha.INK_SOFT): TextView {
        val t = Yorha.text(ctx, s, 12.5f, color, false, 0.02f)
        t.setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))
        t.setLineSpacing(0f, 1.1f)
        parent.addView(t)
        return t
    }

    /** A setting that cycles: tap the left half for the previous value, the right half for the next. */
    fun choice(parent: LinearLayout, label: String, value: () -> String, step: (Int) -> Unit) {
        val row = rowBase()
        row.isClickable = true
        row.background = Yorha.pressBackground()
        val name = Yorha.text(ctx, label, 14f)
        mirror(name, Yorha.INK)
        row.addView(name, LinearLayout.LayoutParams(0, wrap, 1f))
        val v = Yorha.text(ctx, "", 14f, Yorha.INK_DEEP, true)
        mirror(v, Yorha.INK_DEEP)
        v.gravity = Gravity.END
        fun show() { v.text = "‹  " + value() + "  ›" }
        show()
        row.addView(v, LinearLayout.LayoutParams(wrap, wrap))
        var downX = 0f
        row.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) downX = e.x
            false
        }
        row.setOnClickListener {
            Sfx.move()
            step(if (downX < row.width / 2f) -1 else 1)
            show()
        }
        parent.addView(row)
        parent.addView(Yorha.line(ctx))
    }

    fun dropdown(parent: LinearLayout, label: String, labels: List<String>, current: () -> Int, onPick: (Int) -> Unit) {
        val row = rowBase()
        row.isClickable = true
        row.background = Yorha.pressBackground()
        val name = Yorha.text(ctx, label, 14f)
        mirror(name, Yorha.INK)
        row.addView(name, LinearLayout.LayoutParams(0, wrap, 1f))
        val v = Yorha.text(ctx, "", 14f, Yorha.INK_DEEP, true)
        mirror(v, Yorha.INK_DEEP)
        v.gravity = Gravity.END
        fun show() { v.text = labels.getOrElse(current()) { "" } }
        show()
        row.addView(v, LinearLayout.LayoutParams(wrap, wrap))
        row.setOnClickListener {
            Sfx.popOpen()
            openList(row, labels, current()) { i ->
                onPick(i)
                show()
            }
        }
        parent.addView(row)
        parent.addView(Yorha.line(ctx))
    }

    private fun openList(anchor: View, labels: List<String>, selected: Int, pick: (Int) -> Unit) {
        var popup: PopupWindow? = null
        var selectedView: View? = null
        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        labels.forEachIndexed { i, text ->
            val on = i == selected
            val item = Yorha.text(ctx, text, 15f, if (on) Yorha.PAPER else Yorha.INK_DEEP, on, 0.04f).apply {
                gravity = Gravity.CENTER
                minHeight = ctx.dp(36)
                setPadding(ctx.dp(18), ctx.dp(6), ctx.dp(18), ctx.dp(6))
                isClickable = true
                if (on) {
                    setBackgroundColor(Yorha.INK)
                } else {
                    background = Yorha.pressBackground()
                    setTextColor(Yorha.flipOnPress(Yorha.INK_DEEP))
                }
            }
            if (on) selectedView = item
            item.setOnClickListener {
                popup?.dismiss()
                Sfx.popPick()
                if (i != selected) pick(i)
            }
            column.addView(item, LinearLayout.LayoutParams(match, wrap))
        }
        val scroller = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            addView(column)
        }
        val frame = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Yorha.PAPER)
            addView(Yorha.line(ctx))
            addView(scroller, LinearLayout.LayoutParams(match, wrap))
            addView(Yorha.line(ctx))
        }
        val dm = ctx.resources.displayMetrics
        val margin = ctx.dp(12)
        val maxH = dm.heightPixels - 2 * margin
        frame.measure(View.MeasureSpec.makeMeasureSpec(dm.widthPixels / 2, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        val w = maxOf(frame.measuredWidth, ctx.dp(190)).coerceAtMost(dm.widthPixels / 2)
        val h = frame.measuredHeight.coerceAtMost(maxH)
        val window = PopupWindow(frame, w, h, true)
        window.isOutsideTouchable = true
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.elevation = ctx.dp(6).toFloat()
        popup = window
        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        val x = (loc[0] + anchor.width - w - ctx.dp(8)).coerceAtLeast(margin)
        var y = loc[1] + anchor.height
        if (y + h > dm.heightPixels - margin) y = (dm.heightPixels - margin - h).coerceAtLeast(margin)
        window.showAtLocation(anchor.rootView, Gravity.TOP or Gravity.START, x, y)
        scroller.post {
            selectedView?.let { scroller.scrollTo(0, (it.top - h / 2 + it.height / 2).coerceAtLeast(0)) }
        }
    }

    fun slider(parent: LinearLayout, label: String, count: Int, current: () -> Int, display: () -> String,
               onChange: (Int) -> Unit) {
        val row = rowBase()
        row.addView(Yorha.text(ctx, label, 14f), LinearLayout.LayoutParams(0, wrap, 1f))
        val value = Yorha.text(ctx, display(), 14f, Yorha.INK_DEEP, true)
        value.gravity = Gravity.END
        value.minWidth = ctx.dp(58)
        val bar = SegBar(ctx, count, current()) { i ->
            onChange(i)
            value.text = display()
        }
        row.addView(bar, LinearLayout.LayoutParams(ctx.dp(190), ctx.dp(32)))
        row.addView(value, LinearLayout.LayoutParams(wrap, wrap).apply { marginStart = ctx.dp(8) })
        parent.addView(row)
        parent.addView(Yorha.line(ctx))
    }

    private fun chipBackground(): StateListDrawable {
        fun box(fill: Int) = GradientDrawable().apply {
            setColor(fill)
            setStroke(ctx.dp(1), Yorha.INK)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), box(Yorha.INK))
            addState(intArrayOf(), box(Color.TRANSPARENT))
        }
    }

    /** A small outlined button. */
    fun chip(text: String, click: () -> Unit): TextView = Yorha.text(ctx, text.uppercase(Locale.ROOT), 11.5f,
            Yorha.INK_DEEP, true, 0.1f).apply {
        gravity = Gravity.CENTER
        minWidth = ctx.dp(76)
        setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))
        background = chipBackground()
        setTextColor(Yorha.flipOnPress(Yorha.INK_DEEP))
        isClickable = true
        setOnClickListener { Sfx.select(); click() }
    }

    private fun chipParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(wrap, wrap).apply { marginStart = ctx.dp(6) }

    /** A label with one or two buttons on the right. */
    fun actions(parent: LinearLayout, label: String, vararg buttons: Pair<String, () -> Unit>) {
        val row = rowBase()
        row.addView(Yorha.text(ctx, label, 14f), LinearLayout.LayoutParams(0, wrap, 1f))
        for ((text, click) in buttons) row.addView(chip(text, click), chipParams())
        parent.addView(row)
        parent.addView(Yorha.line(ctx))
    }

    /** A label, what it holds now (red when it is missing) and a button. */
    fun slot(parent: LinearLayout, label: String, state: String, ok: Boolean, button: String, click: () -> Unit) {
        val row = rowBase()
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(Yorha.text(ctx, label, 14f))
        val s = Yorha.text(ctx, state, 11.5f, if (ok) Yorha.INK_SOFT else Yorha.WARN)
        s.setSingleLine(true)
        s.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        s.setPadding(0, ctx.dp(1), 0, 0)
        col.addView(s)
        row.addView(col, LinearLayout.LayoutParams(0, wrap, 1f))
        row.addView(chip(button, click), chipParams())
        parent.addView(row)
        parent.addView(Yorha.line(ctx))
    }

    /** Plain line of text with a value on the right (the GPU driver's name, for one). */
    fun info(parent: LinearLayout, label: String, value: TextView) {
        val row = rowBase()
        row.addView(Yorha.text(ctx, label, 14f), LinearLayout.LayoutParams(0, wrap, 1f))
        row.addView(value, LinearLayout.LayoutParams(wrap, wrap))
        parent.addView(row)
        parent.addView(Yorha.line(ctx))
    }
}

/** The menu's paper: the flat colour with faint diagonal lines and a big ring, like the game's backdrop. */
class PaperDrawable : android.graphics.drawable.Drawable() {
    var phase = 0f
        set(v) { field = v; invalidateSelf() }
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(28, 52, 49, 42) }
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds; c.drawColor(Yorha.PAPER)
        val w = b.width().toFloat(); val h = b.height().toFloat()
        val a = (phase * 2 * PI).toFloat()
        val drift = kotlin.math.sin(a) * w * 0.025f
        for (k in 0..2) c.drawLine(w * (0.30f + 0.09f * k) + drift, 0f, w * (0.62f + 0.09f * k) + drift, h, p)
        val breathe = 1f + 0.018f * kotlin.math.sin(a * 2)
        c.drawCircle(w * 0.95f, h * 1.15f, h * 0.9f * breathe, p)
        c.drawCircle(w * 0.95f, h * 1.15f, h * 0.84f / breathe, p)
        val x = ((phase * 3f) % 1f) * (w + 200f) - 100f   // a faint band sweeping across
        c.drawLine(x, 0f, x - w * 0.15f, h, p)
    }
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: android.graphics.ColorFilter?) {}
    @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
}

/** A thin rule with a row of small dot clusters, the game's top and bottom border. */
class DotBorder(ctx: Context) : View(ctx) {
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Yorha.INK }
    init { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(9)) }
    override fun onDraw(c: android.graphics.Canvas) {
        val d = resources.displayMetrics.density; val y = height / 2f
        p.strokeWidth = d; c.drawLine(0f, y, width.toFloat(), y, p)
        var x = 14 * d
        while (x < width) {
            c.drawCircle(x, y - 2 * d, 1.1f * d, p); c.drawCircle(x - 3 * d, y + 2 * d, 1.1f * d, p); c.drawCircle(x + 3 * d, y + 2 * d, 1.1f * d, p)
            x += 34 * d
        }
    }
}

private class SegBar(ctx: Context, private val count: Int, private var index: Int, private val changed: (Int) -> Unit) :
        View(ctx) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Yorha.INK; style = Paint.Style.FILL }
    private val soft = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Yorha.INK_SOFT; style = Paint.Style.FILL }
    private val cells = 30

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val pad = 6 * d
        val step = (width - 2 * pad) / (cells - 1)
        val cy = height / 2f
        val frac = if (count > 1) index / (count - 1f) else 0f
        val filled = Math.round(frac * (cells - 1))
        for (i in 0 until cells) {
            val x = pad + step * i
            if (i <= filled) c.drawRect(x - d, cy - 7 * d, x + d, cy + 7 * d, ink)
            else c.drawCircle(x, cy, 1.1f * d, soft)
        }
        val mx = pad + step * filled
        c.drawRect(mx - 1.5f * d, cy - 11 * d, mx + 1.5f * d, cy + 11 * d, ink)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                move(e.x)
            }
            MotionEvent.ACTION_MOVE -> move(e.x)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    private fun move(x: Float) {
        val pad = 6 * resources.displayMetrics.density
        val f = ((x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
        val i = Math.round(f * (count - 1))
        if (i == index) return
        index = i
        if (i == 0 || i == count - 1) Sfx.slideEdge() else Sfx.slide()
        invalidate()
        changed(i)
    }
}
