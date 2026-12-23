package com.shilapi.diplay.lite

import io.github.gcbond.openhc.common.Brand

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton

class WrapRadioGroup(context: Context) : LinearLayout(context) {
    init {
        orientation = VERTICAL
    }

    private val items = mutableListOf<RadioButton>()
    private var onChange: ((Int) -> Unit)? = null
    private var suppress = false
    private var lastWidth = -1

    var onRelayout: (() -> Unit)? = null

    fun addButtons(vararg buttons: RadioButton) {
        for (b in buttons) {
            items.add(b)
            b.setOnCheckedChangeListener { _, checked ->
                if (suppress) return@setOnCheckedChangeListener
                if (checked) {
                    suppress = true
                    items.forEach { if (it !== b) it.isChecked = false }
                    suppress = false
                }
                onChange?.invoke(items.indexOf(b))
            }
        }
        relayout(lastWidth)
    }

    fun setOnCheckedChangeListener(listener: (Int) -> Unit) {
        onChange = listener
    }

    fun check(button: RadioButton?) {
        suppress = true
        items.forEach { it.isChecked = (it === button) }
        suppress = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (w > 0 && w != lastWidth) relayout(w)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun relayout(w: Int) {
        lastWidth = w
        if (w <= 0 || items.isEmpty()) return

        for (i in 0 until childCount) (getChildAt(i) as? ViewGroup)?.removeAllViews()
        removeAllViews()

        val gap = (10 * resources.displayMetrics.density).toInt()
        var row = LinearLayout(context).apply { orientation = HORIZONTAL }
        var used = 0
        for (b in items) {
            b.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            val bw = b.measuredWidth
            if (used > 0 && used + gap + bw > w) {
                addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                row = LinearLayout(context).apply { orientation = HORIZONTAL }
                used = 0
            }
            row.addView(b)
            used += bw + gap
        }
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        onRelayout?.invoke()
    }
}

object Ui {

    // 合并版统一色板（Brand）：入口页、HiCar 侧、CarPlay 侧三处共用一套颜色，
    // 单独编译 DiPlay 时也从这里取，色值不变。
    // 都是 get() 属性：重建界面时才取当前值，切了深浅色重画就能换过来。
    val BG: Int get() = Brand.Bg
    val CARD: Int get() = Brand.Card
    val BORDER: Int get() = Brand.Border
    val ACCENT: Int get() = Brand.Accent
    val PRIMARY: Int get() = ACCENT
    val PRIMARY_ON: Int get() = BG
    val OUTLINE: Int get() = ACCENT
    val GRAYBTN: Int get() = Brand.Button
    val TEXT: Int get() = Brand.Text
    /** 卡片里的一句话说明（比正文淡一档）。 */
    val TEXT2: Int get() = Brand.Text2
    val SUB: Int get() = Brand.Sub
    val MUTED: Int get() = SUB
    val WARNING: Int get() = Brand.Warn
    val LINE: Int get() = Brand.Line
    val INPUT_FILL: Int get() = Brand.Input
    val TRACK_OFF: Int get() = Brand.TrackOff
    val GREEN: Int get() = Brand.Positive
    /** 设置分类目录里选中那一项的底色与文字色（和 HiCar 侧同一个来源）。 */
    val NAV_SELECTED: Int get() = Brand.NavSelected
    val NAV_SELECTED_TEXT: Int get() = Brand.NavSelectedText

    fun dip(context: Context, dp: Int): Int =
        (dp * context.resources.displayMetrics.density + 0.5f).toInt()

    val FONT_REGULAR: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    val FONT_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun font(bold: Boolean = false): Typeface = if (bold) FONT_MEDIUM else FONT_REGULAR

    fun card(context: Context, radiusDp: Int = 20): GradientDrawable = GradientDrawable().apply {
        setColor(CARD)
        setStroke(dip(context, 1), BORDER)
        cornerRadius = dip(context, radiusDp).toFloat()
    }

    fun pillSolid(context: Context, color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dip(context, 22).toFloat()
    }

    fun pillOutline(context: Context, color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(dip(context, 1), color)
        cornerRadius = dip(context, 22).toFloat()
    }

    fun fillInput(context: Context): GradientDrawable = GradientDrawable().apply {
        setColor(INPUT_FILL)
        cornerRadius = dip(context, 8).toFloat()
    }

    fun radio(context: Context, checked: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (checked) PRIMARY else Color.TRANSPARENT)
        setStroke(dip(context, 3), if (checked) PRIMARY else SUB)
        setSize(dip(context, 23), dip(context, 23))
    }

    fun checkbox(context: Context, checked: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dip(context, 3).toFloat()
        setColor(if (checked) PRIMARY else Color.TRANSPARENT)
        setStroke(dip(context, 2), if (checked) PRIMARY else SUB)
        setSize(dip(context, 16), dip(context, 16))
    }

    fun lineInput(context: Context, hint: String, numeric: Boolean = false): LinearLayout {
        val input = EditText(context).apply {
            background = null
            setSingleLine()
            if (numeric) setRawInputType(android.text.InputType.TYPE_CLASS_NUMBER)
            setHintTextColor(SUB)
            setTextColor(TEXT)
            textSize = 14f
            this.hint = hint
            setPadding(0, dip(context, 6), 0, dip(context, 6))
        }
        val line = View(context).apply { setBackgroundColor(LINE) }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dip(context, 1)))
            tag = input
        }
    }
}

class ToggleView(context: Context) : View(context) {

    init {

        isClickable = true
    }

    var checked: Boolean = false
        private set

    var onCheckedChange: ((Boolean) -> Unit)? = null

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()
    private val inset = Ui.dip(context, 3).toFloat()

    fun setCheckedSilent(value: Boolean) {
        checked = value
        invalidate()
    }

    fun setChecked(value: Boolean) {
        if (checked == value) return
        checked = value
        invalidate()
        onCheckedChange?.invoke(value)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(Ui.dip(context, 44), Ui.dip(context, 26))
    }

    override fun onDraw(canvas: Canvas) {
        val w = measuredWidth.toFloat()
        val h = measuredHeight.toFloat()
        val r = h / 2f
        track.color = if (checked) Ui.PRIMARY else Ui.TRACK_OFF
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, track)
        val cx = if (checked) w - r else r
        canvas.drawCircle(cx, r, r - inset, thumb)
    }

    override fun performClick(): Boolean {
        setChecked(!checked)
        return super.performClick()
    }
}
