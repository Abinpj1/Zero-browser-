package com.abinpj1.zerobrowser

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import java.text.NumberFormat
import kotlin.math.PI
import kotlin.math.sin

// ---------- Small helpers ----------

fun Context.hdp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun Context.hdpf(v: Int): Float = v * resources.displayMetrics.density

// Soft press effect: the view shrinks a little while touched and springs back.
@SuppressLint("ClickableViewAccessibility")
fun View.hyperPress(pressedScale: Float = 0.97f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.animate().scaleX(pressedScale).scaleY(pressedScale).alpha(0.75f)
                    .setDuration(80).start()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(240).setInterpolator(OvershootInterpolator(2f)).start()
            }
        }
        false
    }
}

// ---------- Colors (light + dark) ----------

class HyperTheme(val dark: Boolean) {
    val bg = if (dark) 0xFF000000.toInt() else 0xFFF2F4F7.toInt()
    val card = if (dark) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt()
    val text = if (dark) 0xFFFFFFFF.toInt() else 0xFF141414.toInt()
    val sub = if (dark) 0xFF8E8E93.toInt() else 0xFF7A808A.toInt()
    val divider = if (dark) 0xFF2C2C2E.toInt() else 0xFFEBEDF0.toInt()
    val trackOff = if (dark) 0xFF39393D.toInt() else 0xFFD5D9E0.toInt()
    val accent = 0xFF3482FF.toInt()
    val danger = 0xFFE53935.toInt()

    val blue = 0xFF3482FF.toInt()
    val green = 0xFF34C759.toInt()
    val orange = 0xFFFF9500.toInt()
    val red = 0xFFFF3B30.toInt()
    val purple = 0xFFAF52DE.toInt()
    val teal = 0xFF30B0C7.toInt()
    val gray = 0xFF8E8E93.toInt()

    companion object {
        fun from(context: Context): HyperTheme {
            val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return HyperTheme(night == Configuration.UI_MODE_NIGHT_YES)
        }
    }
}

// ---------- Animated switch (drawn by hand, no images, very light) ----------

class HyperSwitch(context: Context, private val theme: HyperTheme) : View(context) {

    var onChange: ((Boolean) -> Unit)? = null

    private var on = false
    private var t = 0f
    private var animator: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val argb = ArgbEvaluator()
    private val w = context.hdp(52)
    private val h = context.hdp(32)
    private val pad = context.hdpf(3)

    init {
        isClickable = true
        setOnClickListener {
            setState(!on, true)
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChange?.invoke(on)
        }
    }

    fun isOn(): Boolean = on

    fun setState(value: Boolean, animate: Boolean) {
        on = value
        animator?.cancel()
        val target = if (value) 1f else 0f
        if (!animate) {
            t = target
            invalidate()
            return
        }
        val a = ValueAnimator.ofFloat(t, target)
        a.duration = 300
        a.interpolator = OvershootInterpolator(1.1f)
        a.addUpdateListener {
            t = it.animatedValue as Float
            invalidate()
        }
        animator = a
        a.start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val c = t.coerceIn(0f, 1f)
        val width = this.width.toFloat()
        val height = this.height.toFloat()

        paint.color = argb.evaluate(c, theme.trackOff, theme.accent) as Int
        rect.set(0f, 0f, width, height)
        canvas.drawRoundRect(rect, height / 2f, height / 2f, paint)

        val r = height / 2f - pad
        val stretch = sin(PI * c).toFloat() * pad * 2.2f
        val startX = pad + r
        val endX = width - pad - r
        val cx = startX + (endX - startX) * t.coerceIn(-0.1f, 1.1f)

        paint.color = Color.WHITE
        rect.set(cx - r - stretch / 2f, pad, cx + r + stretch / 2f, height - pad)
        canvas.drawRoundRect(rect, r, r, paint)
    }
}

// ---------- Card that holds rows and draws thin dividers between them ----------

class HyperCard(private val ui: HyperUi) : LinearLayout(ui.ctx) {
    init {
        orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(ui.theme.card)
        bg.cornerRadius = ui.dpf(20)
        background = bg
    }

    fun addRow(row: View) {
        if (childCount > 0) {
            val d = View(context)
            d.setBackgroundColor(ui.theme.divider)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            lp.marginStart = ui.dp(64)
            lp.marginEnd = ui.dp(16)
            addView(d, lp)
        }
        addView(row)
    }
}

// ---------- Big blue protection card with a counting number ----------

class HeroCard(private val ui: HyperUi) : LinearLayout(ui.ctx) {
    private val numTv = TextView(ui.ctx)
    private val detailTv = TextView(ui.ctx)
    private var popups = 0

    init {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(22), ui.dp(20), ui.dp(22), ui.dp(20))
        val bg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF4A9BFF.toInt(), 0xFF1F5BFF.toInt())
        )
        bg.cornerRadius = ui.dpf(26)
        background = bg

        val label = TextView(ui.ctx)
        label.text = "🛡️  Protection active"
        label.textSize = 13f
        label.setTypeface(null, Typeface.BOLD)
        label.setTextColor(0xD9FFFFFF.toInt())
        addView(label)

        numTv.text = "0"
        numTv.textSize = 44f
        numTv.setTypeface(null, Typeface.BOLD)
        numTv.setTextColor(Color.WHITE)
        numTv.setPadding(0, ui.dp(6), 0, 0)
        addView(numTv)

        val sub = TextView(ui.ctx)
        sub.text = "ads & trackers blocked"
        sub.textSize = 14f
        sub.setTextColor(0xD9FFFFFF.toInt())
        addView(sub)

        detailTv.textSize = 12.5f
        detailTv.setTextColor(0xB3FFFFFF.toInt())
        detailTv.setPadding(0, ui.dp(10), 0, 0)
        addView(detailTv)
    }

    fun bind(blocked: Int, popupsStopped: Int, rules: Int) {
        popups = popupsStopped
        setRules(rules)
        val a = ValueAnimator.ofInt(0, blocked)
        a.duration = 900
        a.startDelay = 250
        a.interpolator = DecelerateInterpolator(2f)
        a.addUpdateListener {
            numTv.text = NumberFormat.getIntegerInstance().format(it.animatedValue as Int)
        }
        a.start()
    }

    fun setRules(rules: Int) {
        val n = NumberFormat.getIntegerInstance().format(rules)
        detailTv.text = "$n rules  •  $popups popups stopped"
    }
}

// ---------- Factory for rows, labels and animations ----------

class HyperUi(val ctx: Context, val theme: HyperTheme) {

    fun dp(v: Int): Int = ctx.hdp(v)
    fun dpf(v: Int): Float = ctx.hdpf(v)

    fun card(): HyperCard = HyperCard(this)

    fun cardParams(bottom: Int = 0): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, 0, dp(bottom))
        return lp
    }

    fun section(label: String): TextView {
        val tv = TextView(ctx)
        tv.text = label
        tv.textSize = 12f
        tv.setTypeface(null, Typeface.BOLD)
        tv.setTextColor(theme.sub)
        tv.letterSpacing = 0.08f
        tv.setPadding(dp(12), dp(22), 0, dp(8))
        return tv
    }

    private fun badge(emoji: String, tint: Int): TextView {
        val tv = TextView(ctx)
        tv.text = emoji
        tv.textSize = 17f
        tv.gravity = Gravity.CENTER
        val bg = GradientDrawable()
        bg.setColor((tint and 0x00FFFFFF) or 0x2E000000)
        bg.cornerRadius = dpf(10)
        tv.background = bg
        val lp = LinearLayout.LayoutParams(dp(36), dp(36))
        lp.marginEnd = dp(12)
        tv.layoutParams = lp
        return tv
    }

    private fun baseRow(): LinearLayout {
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(16), dp(12), dp(16), dp(12))
        row.minimumHeight = dp(58)
        return row
    }

    private fun titleView(title: String, color: Int): TextView {
        val tv = TextView(ctx)
        tv.text = title
        tv.textSize = 16f
        tv.setTextColor(color)
        tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        return tv
    }

    private fun textColumn(title: String, subtitle: String?): LinearLayout {
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        col.addView(titleView(title, theme.text))
        if (subtitle != null) {
            val s = TextView(ctx)
            s.text = subtitle
            s.textSize = 12.5f
            s.setTextColor(theme.sub)
            s.setPadding(0, dp(2), 0, 0)
            col.addView(s)
        }
        return col
    }

    fun toggleRow(
        emoji: String,
        tint: Int,
        title: String,
        subtitle: String?,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = baseRow()
        val sw = HyperSwitch(ctx, theme)
        sw.setState(checked, false)
        sw.onChange = onToggle
        row.addView(badge(emoji, tint))
        row.addView(textColumn(title, subtitle))
        row.addView(sw)
        row.setOnClickListener { sw.performClick() }
        row.hyperPress(0.985f)
        return row
    }

    fun valueRow(
        emoji: String,
        tint: Int,
        title: String,
        value: String,
        onClick: (() -> Unit)? = null
    ): Pair<LinearLayout, TextView> {
        val row = baseRow()
        val valTv = TextView(ctx)
        valTv.text = value
        valTv.textSize = 14f
        valTv.setTextColor(theme.sub)
        valTv.maxLines = 1
        valTv.maxWidth = dp(170)
        valTv.ellipsize = TextUtils.TruncateAt.END
        valTv.setPadding(dp(8), 0, 0, 0)

        row.addView(badge(emoji, tint))
        row.addView(textColumn(title, null))
        row.addView(valTv)
        if (onClick != null) {
            val chev = TextView(ctx)
            chev.text = "›"
            chev.textSize = 20f
            chev.setTextColor(theme.sub)
            chev.setPadding(dp(6), 0, 0, 0)
            row.addView(chev)
            row.setOnClickListener { onClick() }
            row.hyperPress(0.985f)
        }
        return Pair(row, valTv)
    }

    fun dangerRow(title: String, onClick: () -> Unit): LinearLayout {
        val row = baseRow()
        row.addView(badge("🗑️", theme.red))
        row.addView(titleView(title, theme.danger))
        row.setOnClickListener { onClick() }
        row.hyperPress(0.985f)
        return row
    }

    // Row for history: coloured letter badge, two text lines, and a delete button
    fun historyRow(
        letter: String,
        hue: Int,
        title: String,
        subtitle: String,
        onClick: () -> Unit,
        onDelete: () -> Unit
    ): LinearLayout {
        val row = baseRow()

        val badge = TextView(ctx)
        badge.text = letter
        badge.textSize = 16f
        badge.setTypeface(null, Typeface.BOLD)
        badge.setTextColor(Color.WHITE)
        badge.gravity = Gravity.CENTER
        val bg = GradientDrawable()
        bg.setColor(Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.6f, 0.92f)))
        bg.cornerRadius = dpf(10)
        badge.background = bg
        val lp = LinearLayout.LayoutParams(dp(36), dp(36))
        lp.marginEnd = dp(12)
        badge.layoutParams = lp

        val col = textColumn(title, subtitle)
        for (i in 0 until col.childCount) {
            val tv = col.getChildAt(i) as TextView
            tv.maxLines = 1
            tv.ellipsize = TextUtils.TruncateAt.END
        }

        val del = TextView(ctx)
        del.text = "✕"
        del.textSize = 15f
        del.setTextColor(theme.sub)
        del.setPadding(dp(14), dp(8), dp(4), dp(8))
        del.setOnClickListener {
            row.animate()
                .alpha(0f)
                .translationX(dp(80).toFloat())
                .setDuration(180)
                .withEndAction { onDelete() }
                .start()
        }

        row.addView(badge)
        row.addView(col)
        row.addView(del)
        row.setOnClickListener { onClick() }
        row.hyperPress(0.985f)
        return row
    }

    // Everything slides up and fades in, one after another.
    fun animateIn(root: View, container: ViewGroup) {
        root.alpha = 0f
        root.animate().alpha(1f).setDuration(180).start()
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            child.alpha = 0f
            child.translationY = dp(28).toFloat()
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(60L + minOf(i, 10) * 40L)
                .setDuration(380)
                .setInterpolator(DecelerateInterpolator(2.2f))
                .start()
        }
    }

    fun animateOut(root: View, end: () -> Unit) {
        root.animate()
            .alpha(0f)
            .translationY(dp(40).toFloat())
            .setDuration(200)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction { end() }
            .start()
    }
}
