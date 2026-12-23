package com.pocketmoe.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes

internal val COLOR_BG = Color.parseColor("#F4F6F3")
internal val COLOR_SURFACE = Color.parseColor("#FFFFFF")
internal val COLOR_SURFACE_SOFT = Color.parseColor("#EBF3EE")
internal val COLOR_PRIMARY = Color.parseColor("#1B7A55")
internal val COLOR_PRIMARY_DARK = Color.parseColor("#0C714A")
internal val COLOR_PRIMARY_SOFT = Color.parseColor("#E6F3EC")
internal val COLOR_ACCENT = Color.parseColor("#56C79B")
internal val COLOR_TEXT = Color.parseColor("#17241D")
internal val COLOR_MUTED = Color.parseColor("#748179")
internal val COLOR_SUBTLE = Color.parseColor("#99A59E")
internal val COLOR_BORDER = Color.parseColor("#DCE7DF")
internal val COLOR_LINE = Color.parseColor("#E7EFEA")
internal val COLOR_WARN = Color.parseColor("#B96B1C")
internal val COLOR_WARN_SOFT = Color.parseColor("#FFF3E3")
internal val COLOR_ERROR = Color.parseColor("#C73D48")
internal val COLOR_ERROR_SOFT = Color.parseColor("#FCECEF")
internal val COLOR_BLUE = Color.parseColor("#5D8FCB")
internal val COLOR_BLUE_SOFT = Color.parseColor("#EAF2FB")
internal val COLOR_AMBER = Color.parseColor("#C98632")
internal val COLOR_AMBER_SOFT = Color.parseColor("#FFF1DF")

internal enum class PillTone {
    GREEN,
    BLUE,
    AMBER,
    NEUTRAL,
    DANGER,
}

internal fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
internal fun Context.dpF(v: Float): Float = v * resources.displayMetrics.density

internal fun Context.roundedDrawable(
    color: Int,
    radiusDp: Float,
    strokeColor: Int? = null,
    strokeWidthDp: Float = 1f,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dpF(radiusDp)
    setColor(color)
    if (strokeColor != null) setStroke(dpF(strokeWidthDp).toInt().coerceAtLeast(1), strokeColor)
}

internal fun Context.label(
    text: String,
    sizeSp: Float = 14f,
    color: Int = COLOR_TEXT,
    bold: Boolean = false,
): TextView = TextView(this).apply {
    this.text = text
    textSize = sizeSp
    setTextColor(color)
    includeFontPadding = false
    setTypeface(
        Typeface.create(
            "sans-serif",
            if (bold) Typeface.BOLD else Typeface.NORMAL,
        ),
    )
    setPadding(0, dp(2), 0, dp(2))
}

internal fun Context.monoLabel(
    text: String,
    sizeSp: Float = 10f,
    color: Int = COLOR_MUTED,
    bold: Boolean = true,
): TextView = label(text, sizeSp, color, bold).apply {
    typeface = Typeface.create("monospace", if (bold) Typeface.BOLD else Typeface.NORMAL)
    letterSpacing = 0.05f
}

internal fun Context.eyebrow(text: String): TextView =
    monoLabel(text.uppercase(), 9.5f, COLOR_PRIMARY, bold = true).apply {
        letterSpacing = 0.13f
    }

internal fun Context.button(label: String): Button = secondaryButton(label)

internal fun Context.primaryButton(label: String): Button =
    styledButton(label, primary = true)

internal fun Context.secondaryButton(label: String): Button =
    styledButton(label, primary = false)

private fun Context.styledButton(label: String, primary: Boolean): Button =
    Button(this).apply {
        text = label
        isAllCaps = false
        includeFontPadding = false
        minHeight = 0
        minWidth = 0
        minimumHeight = 0
        minimumWidth = 0
        textSize = 12.5f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(44),
        )
        stateListAnimator = null
        background = if (primary) {
            roundedDrawable(COLOR_PRIMARY, 14f)
        } else {
            roundedDrawable(COLOR_SURFACE, 14f, COLOR_BORDER)
        }
        setTextColor(if (primary) Color.WHITE else COLOR_TEXT)
        setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
    }

internal fun Context.card(): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedDrawable(COLOR_SURFACE, 22f, Color.parseColor("#E0EAE3"))
        clipToOutline = true
        elevation = dpF(1.2f)
        setPadding(dp(16), dp(15), dp(16), dp(15))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(11) }
    }

internal fun Context.softCard(): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedDrawable(COLOR_SURFACE_SOFT, 20f, Color.parseColor("#D8E9DF"))
        clipToOutline = true
        setPadding(dp(15), dp(14), dp(15), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(11) }
    }

internal fun Context.pill(
    text: String,
    tone: PillTone = PillTone.GREEN,
): TextView {
    val (foreground, background) = when (tone) {
        PillTone.GREEN -> COLOR_PRIMARY to COLOR_PRIMARY_SOFT
        PillTone.BLUE -> COLOR_BLUE to COLOR_BLUE_SOFT
        PillTone.AMBER -> COLOR_AMBER to COLOR_AMBER_SOFT
        PillTone.NEUTRAL -> COLOR_MUTED to Color.parseColor("#EEF2EF")
        PillTone.DANGER -> COLOR_ERROR to COLOR_ERROR_SOFT
    }
    return label(text, 10f, foreground, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        includeFontPadding = false
        setPadding(dp(9), dp(5), dp(9), dp(5))
        this.background = roundedDrawable(background, 100f)
    }
}

internal fun Context.iconButton(
    @DrawableRes iconRes: Int,
    description: String,
    accent: Boolean = false,
    sizeDp: Int = 42,
): ImageView =
    ImageView(this).apply {
        contentDescription = description
        setImageResource(iconRes)
        setColorFilter(if (accent) Color.WHITE else COLOR_PRIMARY)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = roundedDrawable(
            if (accent) COLOR_PRIMARY else COLOR_SURFACE,
            14f,
            if (accent) null else COLOR_BORDER,
        )
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

internal fun Context.iconView(
    @DrawableRes iconRes: Int,
    tint: Int = COLOR_PRIMARY,
    sizeDp: Int = 20,
): ImageView =
    ImageView(this).apply {
        setImageResource(iconRes)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

internal fun Context.iconTile(
    @DrawableRes iconRes: Int,
    background: Int = COLOR_PRIMARY_SOFT,
    tint: Int = COLOR_PRIMARY,
    sizeDp: Int = 38,
): ImageView =
    ImageView(this).apply {
        setImageResource(iconRes)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(9), dp(9), dp(9), dp(9))
        this.background = roundedDrawable(background, 13f)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

internal fun Context.appHeader(
    kicker: String,
    title: String,
    subtitle: String? = null,
    action: View? = null,
): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
        val copy = LinearLayout(this@appHeader).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(eyebrow(kicker))
        copy.addView(label(title, 25f, COLOR_TEXT, bold = true))
        if (!subtitle.isNullOrBlank()) {
            copy.addView(label(subtitle, 11f, COLOR_MUTED).apply {
                setPadding(0, dp(4), 0, 0)
            })
        }
        addView(copy)
        if (action != null) addView(action)
    }

internal fun Context.sectionHeader(title: String, trailing: String? = null): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(4)
            bottomMargin = dp(8)
        }
        addView(
            label(title, 12.5f, COLOR_TEXT, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (!trailing.isNullOrBlank()) {
            addView(monoLabel(trailing.uppercase(), 9.5f, COLOR_MUTED))
        }
    }

internal fun LinearLayout.addDivider(context: Context) {
    addView(View(context).apply {
        setBackgroundColor(COLOR_LINE)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            context.dp(1),
        ).apply {
            topMargin = context.dp(9)
            bottomMargin = context.dp(9)
        }
    })
}

internal fun Context.rowBetween(start: View, end: View): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(start, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(end)
    }

internal fun Context.space(heightDp: Int): View =
    View(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(heightDp),
        )
    }

/** Compact circular progress display used by chat, models, device and benchmark. */
internal class GaugeView(context: Context) : View(context) {
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var valueText: String = "0"
        set(value) {
            field = value
            invalidate()
        }
    var caption: String = ""
        set(value) {
            field = value
            invalidate()
        }
    var ringColor: Int = COLOR_PRIMARY
        set(value) {
            field = value
            invalidate()
        }
    var trackColor: Int = Color.parseColor("#E4EDE7")

    private val density = resources.displayMetrics.density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 7f * density
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TEXT
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_MUTED
        textAlign = Paint.Align.CENTER
        textSize = 9f * density
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }
    private val bounds = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val preferred = (86 * density).toInt()
        val width = resolveSize(preferred, widthMeasureSpec)
        val height = resolveSize(preferred, heightMeasureSpec)
        val side = Math.min(width, height)
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = 7f * density
        bounds.set(pad, pad, width - pad, height - pad)
        ringPaint.color = trackColor
        canvas.drawArc(bounds, -90f, 360f, false, ringPaint)
        ringPaint.color = ringColor
        canvas.drawArc(bounds, -90f, 360f * progress, false, ringPaint)

        val centerY = height / 2f
        valuePaint.textSize = (if (valueText.length > 5) 14f else 21f) * density
        val valueBaseline =
            if (caption.isBlank()) centerY + valuePaint.textSize * 0.32f else centerY + 2f * density
        canvas.drawText(valueText, width / 2f, valueBaseline, valuePaint)
        if (caption.isNotBlank()) {
            canvas.drawText(caption, width / 2f, centerY + 17f * density, captionPaint)
        }
    }
}

/** Lightweight line chart with a mint area fill. */
internal class SparklineView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private var values: FloatArray = FloatArray(0)
    private var xPoints: FloatArray = FloatArray(0)
    private var yPoints: FloatArray = FloatArray(0)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_PRIMARY
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_PRIMARY
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_LINE
        strokeWidth = 1f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val line = Path()
    private val fill = Path()

    fun setValues(newValues: List<Float>) {
        values = newValues.toFloatArray()
        xPoints = FloatArray(values.size)
        yPoints = FloatArray(values.size)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize((250 * density).toInt(), widthMeasureSpec),
            resolveSize((78 * density).toInt(), heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val top = 8f * density
        val bottom = (h - 8f * density).coerceAtLeast(top + 1f)
        fillPaint.shader = LinearGradient(
            0f,
            top,
            0f,
            bottom,
            Color.argb(72, 27, 122, 85),
            Color.argb(0, 27, 122, 85),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = 4f * density
        val right = width - 4f * density
        val top = 8f * density
        val bottom = height - 8f * density
        canvas.drawLine(
            left,
            top + (bottom - top) * 0.32f,
            right,
            top + (bottom - top) * 0.32f,
            gridPaint,
        )
        canvas.drawLine(
            left,
            top + (bottom - top) * 0.76f,
            right,
            top + (bottom - top) * 0.76f,
            gridPaint,
        )
        if (values.isEmpty()) return
        val minimum = values.minOrNull() ?: 0f
        val maximum = values.maxOrNull() ?: 1f
        val span = (maximum - minimum).takeIf { it > 0.0001f } ?: 1f
        for (index in values.indices) {
            xPoints[index] =
                if (values.size == 1) right
                else left + (right - left) * index / (values.size - 1)
            val normalized = (values[index] - minimum) / span
            yPoints[index] = (bottom - normalized * (bottom - top)).coerceIn(top, bottom)
        }
        line.reset()
        line.moveTo(xPoints[0], yPoints[0])
        for (index in 1 until values.size) {
            val previousX = xPoints[index - 1]
            val previousY = yPoints[index - 1]
            val currentX = xPoints[index]
            val currentY = yPoints[index]
            val midX = (previousX + currentX) / 2f
            line.cubicTo(
                midX,
                previousY,
                midX,
                currentY,
                currentX,
                currentY,
            )
        }
        fill.set(line)
        fill.lineTo(xPoints[values.lastIndex], bottom)
        fill.lineTo(xPoints[0], bottom)
        fill.close()
        canvas.drawPath(fill, fillPaint)
        canvas.drawPath(line, linePaint)
        val lastX = xPoints[values.lastIndex]
        val lastY = yPoints[values.lastIndex]
        canvas.drawCircle(lastX, lastY, 3.5f * density, pointPaint)
    }
}

internal class LinearProgressView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var fillColor: Int = COLOR_PRIMARY
        set(value) {
            field = value
            invalidate()
        }
    var trackColor: Int = Color.parseColor("#E4EDE7")

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize((100 * density).toInt(), widthMeasureSpec),
            resolveSize((5 * density).toInt(), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = height / 2f
        trackPaint.color = trackColor
        fillPaint.color = fillColor
        canvas.drawRoundRect(
            0f,
            0f,
            width.toFloat(),
            height.toFloat(),
            radius,
            radius,
            trackPaint,
        )
        if (progress > 0f) {
            canvas.drawRoundRect(
                0f,
                0f,
                width * progress,
                height.toFloat(),
                radius,
                radius,
                fillPaint,
            )
        }
    }
}
