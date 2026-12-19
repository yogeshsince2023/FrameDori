package app.findmine

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.animation.PathInterpolator
import android.widget.*

/** Design tokens. Graphite neutrals, one amber accent (a darkroom safelight). */
object C {
    val bg = 0xFF0E0F10.toInt(); val surface = 0xFF17181A.toInt(); val raised = 0xFF212326.toInt()
    val line = 0x1AFFFFFF; val text = 0xFFF1F0EC.toInt(); val text2 = 0xFFA3A29D.toInt(); val muted = 0xFF74736F.toInt()
    val accent = 0xFFF2A93B.toInt(); val onAccent = 0xFF1A1205.toInt(); val bad = 0xFFE0796B.toInt()
}
val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)

fun Context.dp(n: Int) = (n * resources.displayMetrics.density).toInt()

fun Context.shape(color: Int, radiusDp: Int, stroke: Int = 0) = GradientDrawable().apply {
    setColor(color); cornerRadius = dp(radiusDp).toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
}

fun Context.label(text: String, sp: Float, color: Int = C.text, medium: Boolean = false) = TextView(this).apply {
    this.text = text; textSize = sp; setTextColor(color)
    typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    includeFontPadding = false
}

fun Context.icon(name: String, color: Int = C.text2, sizeDp: Int = 20) = ImageView(this).apply {
    setImageResource(resources.getIdentifier("ic_$name", "drawable", packageName))
    setColorFilter(color); layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

/** A press shrinks the view a little; releasing springs it back. */
fun View.pressable() {
    setOnTouchListener { v, e ->
        when (e.action) {
            MotionEvent.ACTION_DOWN -> { v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP); v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).setInterpolator(EASE).start() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(160).setInterpolator(EASE).start()
        }
        false
    }
}

enum class Look { PRIMARY, OUTLINE, QUIET }

fun Context.button(text: String, icon: String? = null, look: Look = Look.PRIMARY, action: () -> Unit) = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; minimumHeight = dp(48)
    setPadding(dp(16), 0, dp(16), 0)
    val fg = if (look == Look.PRIMARY) C.onAccent else C.text
    background = when (look) {
        Look.PRIMARY -> shape(C.accent, 12); Look.OUTLINE -> shape(Color.TRANSPARENT, 12, C.line); Look.QUIET -> shape(C.raised, 12)
    }
    if (icon != null) { addView(icon(icon, fg, 18)); addView(View(context), LinearLayout.LayoutParams(dp(8), 1)) }
    addView(label(text, 15f, fg, true))
    isClickable = true; isFocusable = true; contentDescription = text
    setOnClickListener { action() }; pressable()
}

fun View.rounded(rDp: Int) {
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, rDp * v.resources.displayMetrics.density) }
    }; clipToOutline = true
}
fun View.circle() {
    outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) } }
    clipToOutline = true
}

/** Fade in and rise a few pixels; later items start a little later. */
fun View.reveal(index: Int = 0) {
    alpha = 0f; translationY = resources.displayMetrics.density * 10
    animate().alpha(1f).translationY(0f).setStartDelay(minOf(index, 12) * 24L).setDuration(300).setInterpolator(EASE).start()
}

class Square(ctx: Context) : ImageView(ctx) {
    init { scaleType = ScaleType.CENTER_CROP; setBackgroundColor(C.surface); rounded(10) }
    override fun onMeasure(w: Int, h: Int) { super.onMeasure(w, w); setMeasuredDimension(measuredWidth, measuredWidth) }
}

/** Three-way switch with a highlight that slides. */
class Segmented(ctx: Context, labels: List<String>, selected: Int, val onPick: (Int) -> Unit) : FrameLayout(ctx) {
    private val chip = View(ctx).apply { background = ctx.shape(C.raised, 10) }
    private val items = labels.map { ctx.label(it, 14f, C.text2, true).apply { gravity = Gravity.CENTER } }
    private var index = selected
    init {
        background = ctx.shape(C.surface, 12, C.line); setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
        addView(chip, LayoutParams(0, ctx.dp(40)))
        val row = LinearLayout(ctx)
        items.forEachIndexed { i, t -> row.addView(t, LinearLayout.LayoutParams(0, ctx.dp(40), 1f)); t.setOnClickListener { pick(i, true) } }
        addView(row)
        post { chip.layoutParams = LayoutParams((width - paddingLeft - paddingRight) / items.size, ctx.dp(40)); pick(index, false) }
    }
    private fun pick(i: Int, notify: Boolean) {
        index = i
        items.forEachIndexed { k, t -> t.setTextColor(if (k == i) C.text else C.text2) }
        val x = (width - paddingLeft - paddingRight) / items.size * i + paddingLeft.toFloat()
        if (notify) chip.animate().translationX(x).setDuration(220).setInterpolator(EASE).start() else chip.translationX = x
        if (notify) onPick(i)
    }
}

/** Progress ring inside viewfinder corners. Scanned thumbnails fly in towards the ring while a scan runs. */
class ScanView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shown = 0f; private var target = 0f
    private class Fly(val bmp: Bitmap, val y: Float, val born: Long)
    private val flying = ArrayList<Fly>()
    var idle = true

    fun setProgress(v: Float) {
        target = v.coerceIn(0f, 1f)
        ValueAnimator.ofFloat(shown, target).apply { duration = 400; interpolator = EASE; addUpdateListener { shown = it.animatedValue as Float; invalidate() } }.start()
    }
    fun fly(b: Bitmap) {
        if (flying.size > 5) return
        flying.add(Fly(b, height * (0.2f + 0.6f * Math.random().toFloat()), System.currentTimeMillis())); postInvalidateOnAnimation()
    }

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f - 14 * d
        p.style = Paint.Style.STROKE; p.strokeWidth = 5 * d; p.strokeCap = Paint.Cap.ROUND
        p.color = C.raised; c.drawCircle(cx, cy, r, p)
        p.color = C.accent
        if (shown > 0f) c.drawArc(cx - r, cy - r, cx + r, cy + r, -90f, 360f * shown, false, p)
        // viewfinder corners
        p.strokeWidth = 2 * d; p.color = if (idle) C.muted else C.accent
        val s = r + 10 * d; val k = 16 * d
        for ((sx, sy) in listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1)) {
            val x = cx + sx * s; val y = cy + sy * s
            c.drawLine(x, y, x - sx * k, y, p); c.drawLine(x, y, x, y - sy * k, p)
        }
        val now = System.currentTimeMillis()
        val it = flying.iterator()
        var live = false
        while (it.hasNext()) {
            val f = it.next(); val t = ((now - f.born) / 800f)
            if (t >= 1f) { it.remove(); continue }
            live = true
            val e = 1f - (1f - t) * (1f - t)
            val size = (34f - 22f * e) * d
            val x = width - 10 * d + (cx - (width - 10 * d)) * e; val y = f.y + (cy - f.y) * e
            p.style = Paint.Style.FILL; p.alpha = (255 * (1f - t * t)).toInt()
            c.drawBitmap(f.bmp, null, RectF(x - size / 2, y - size / 2, x + size / 2, y + size / 2), p)
            p.alpha = 255
        }
        if (live) postInvalidateOnAnimation()
    }
}

/** Empty-state picture: a stack of photo cards inside viewfinder corners. */
class EmptyArt(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density; val cx = width / 2f; val cy = height / 2f
        val cards = listOf(Triple(-8f, C.raised, -14f), Triple(6f, 0xFF2A2C30.toInt(), 8f), Triple(-2f, C.surface, 0f))
        for ((rot, col, dx) in cards) {
            c.save(); c.rotate(rot, cx, cy)
            p.style = Paint.Style.FILL; p.color = col
            c.drawRoundRect(cx - 52 * d + dx * d, cy - 40 * d, cx + 52 * d + dx * d, cy + 40 * d, 14 * d, 14 * d, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = d; p.color = C.line
            c.drawRoundRect(cx - 52 * d + dx * d, cy - 40 * d, cx + 52 * d + dx * d, cy + 40 * d, 14 * d, 14 * d, p)
            c.restore()
        }
        p.style = Paint.Style.FILL; p.color = C.accent
        c.drawCircle(cx - 14 * d, cy - 6 * d, 5 * d, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 3 * d; p.strokeCap = Paint.Cap.ROUND; p.color = C.accent
        c.drawArc(cx - 20 * d, cy + 4 * d, cx + 10 * d, cy + 26 * d, 200f, 140f, false, p)
        p.strokeWidth = 2 * d; p.color = C.muted
        val s = 70 * d; val k = 18 * d
        for ((sx, sy) in listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1)) {
            val x = cx + sx * s; val y = cy + sy * (s * 0.72f)
            c.drawLine(x, y, x - sx * k, y, p); c.drawLine(x, y, x, y - sy * k, p)
        }
    }
}

/** A firmer buzz for moments that matter: a scan finishing, a match found. */
fun View.buzz() = performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 30) android.view.HapticFeedbackConstants.CONFIRM else android.view.HapticFeedbackConstants.LONG_PRESS)
