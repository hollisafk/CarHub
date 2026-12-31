package io.github.gcbond.openhc.common

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 四端统一的界面规范：字号、dp 换算、圆角底、深浅色切换胶囊、设置齿轮按钮。
 *
 * 以合并版入口页（HubActivity）的样式为基准，HiCar / CarPlay / CarLink / 亿连都从这里取控件，
 * 配色读 [Brand]、深浅色真值读写走 [ThemePrefs]，避免各端各画一套导致主题切换后外观不一致。
 * 各端历史兼容层（HiCar 的 Palette/roundedBackground、DiPlay 的 Ui.card/pillSolid）统一委托本类，
 * 不再另起一套绘制实现。
 */
object HubChrome {

    /** 统一字号（sp）。 */
    object Type {
        const val Title = 22f
        const val CardTitle = 17f
        const val Body = 14f
        const val Pill = 13f
        const val Caption = 12f
    }

    fun dp(context: Context, value: Int): Int = dp(context, value.toFloat())

    fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()

    /** 圆角底，可选描边。 */
    fun rounded(color: Int, radiusPx: Float, border: Int? = null, borderPx: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
            if (border != null) setStroke(borderPx, border)
        }

    /** 按 dp 指定圆角与描边的圆角底；全屏透明描边（alpha=0）会自动忽略。 */
    fun roundedDp(
        context: Context,
        color: Int,
        radiusDp: Float,
        border: Int? = null,
        borderDp: Float = 1f,
    ): GradientDrawable = rounded(
        color,
        dp(context, radiusDp).toFloat(),
        border?.takeIf { android.graphics.Color.alpha(it) != 0 },
        dp(context, borderDp),
    )

    /**
     * ☀/☾ 双格主题切换胶囊：浅色太阳、深色月亮，与入口页右上角一致。
     *
     * 点击后写入共享的 [ThemePrefs]，再回调 [onChanged]（由调用方重建自己的界面）。
     */
    fun themePill(context: Context, onChanged: (Boolean) -> Unit = {}): LinearLayout {
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Brand.Card, dp(context, 20).toFloat(), Brand.Border)
            setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
        }
        fun cell(glyph: String, label: String, selected: Boolean, tint: Int, dark: Boolean) {
            pill.addView(TextView(context).apply {
                text = glyph
                setTextColor(if (selected) tint else Brand.Sub)
                textSize = 15f
                gravity = Gravity.CENTER
                background = if (selected) rounded(Brand.Button, dp(context, 16).toFloat()) else null
                isClickable = true
                isFocusable = true
                contentDescription = label
                setOnClickListener {
                    if (ThemePrefs.dark != dark) {
                        ThemePrefs.save(context, dark)
                        onChanged(dark)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(dp(context, 40), dp(context, 34))
            })
        }
        cell("☀", "浅色", !ThemePrefs.dark, Brand.Sun, false)
        cell("☾", "深色", ThemePrefs.dark, Brand.Moon, true)
        return pill
    }

    /** 右上角齿轮设置入口：44×44 圆角胶囊 + 统一线条图标。 */
    fun settingsButton(context: Context, onClick: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rounded(Brand.Card, dp(context, 20).toFloat(), Brand.Border)
            isClickable = true
            isFocusable = true
            contentDescription = "设置"
            setOnClickListener { onClick() }
            addView(LineIconView(context, SharedGlyphs.Gear, Brand.Text, dp(context, 20)))
            layoutParams = LinearLayout.LayoutParams(dp(context, 44), dp(context, 44))
        }

    /** 统一标题文字：粗体、[Brand.Text] 着色。 */
    fun title(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(Brand.Text)
        textSize = Type.Title
        typeface = Typeface.DEFAULT_BOLD
    }
}
