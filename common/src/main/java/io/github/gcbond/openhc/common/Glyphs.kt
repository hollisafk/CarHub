package io.github.gcbond.openhc.common

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.PathParser

/**
 * 界面上的线条图标数据：24×24 画布、2 单位粗的圆头线，颜色由使用处着色。
 *
 * 放在 common 里是因为四端都要画同一套图标（HiCar 的分类目录、CarPlay 的设置目录、
 * Hub 与亿连的顶栏齿轮），各画一份必然长得不一样。
 */
object SharedGlyphs {
    const val Back = "M15 18l-6-6 6-6"
    const val Chevron = "M9 18l6-6-6-6"
    const val Gear =
        "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z M12 5a7 7 0 1 0 0 14a7 7 0 1 0 0-14z " +
            "M12 2v3 M12 19v3 M2 12h3 M19 12h3 M4.9 4.9l2.1 2.1 M17 17l2.1 2.1 M4.9 19.1l2.1-2.1 M17 7l2.1-2.1"
    const val Sun =
        "M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0-8z M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 " +
            "M2 12h2 M20 12h2 M4.9 19.1l1.4-1.4 M17.7 6.3l1.4-1.4"
    const val Moon = "M20 14.5A8 8 0 1 1 9.5 4a6.5 6.5 0 0 0 10.5 10.5z"
    const val Wifi =
        "M2 8.8a15 15 0 0 1 20 0 M5 12.4a10.5 10.5 0 0 1 14 0 M8.5 15.9a5.5 5.5 0 0 1 7 0 M12 19.5h0.01"
    const val Phone = "M8 2h8a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z M11 18h2"
    const val Plug = "M9 2v4 M15 2v4 M7 6h10v5a5 5 0 0 1-10 0z M12 16v6"
    const val Alert = "M12 3l10 18H2z M12 10v5 M12 18h0.01"
    const val Monitor = "M3 4h18v13H3z M8 21h8 M12 17v4"
    const val Power = "M12 2v9 M6.3 5.8a8 8 0 1 0 11.4 0"
    const val Speaker = "M11 5L6 9H3v6h3l5 4z M15.5 8.5a5 5 0 0 1 0 7 M18.5 5.5a9 9 0 0 1 0 13"
    const val Wheel =
        "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M12 9.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z " +
            "M3.5 10.5h6 M14.5 10.5h6 M12 14.5V21"
    const val Document = "M14 2H6v20h12V6z M14 2v4h4 M8 13h8 M8 17h5"
    const val Sliders = "M4 6h16 M4 12h16 M4 18h16 M9 4v4 M15 10v4 M7 16v4"
    const val Swap = "M17 3l3 3-3 3 M20 6H8a4 4 0 0 0-4 4v1 M7 21l-3-3 3-3 M4 18h12a4 4 0 0 0 4-4v-1"
}

/** 画布边长与线宽（24dp 图标网格，四端共用）。 */
private const val GLYPH_CANVAS = 24f
private const val GLYPH_STROKE = 2f

/**
 * 一个线条图标控件。尺寸由构造参数或 `LayoutParams` 给定，颜色用 [tint]。
 * 用 [PathParser] 解析路径数据，缩放到控件大小；线宽在缩放前给，避免大图标线粗得发糊。
 */
open class LineIconView(context: Context) : View(context) {

    var pathData: String = ""
        set(value) {
            field = value
            path = null
            invalidate()
        }

    var tint: Int = 0xFF888888.toInt()
        set(value) {
            field = value
            invalidate()
        }

    private var path: Path? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    constructor(context: Context, pathData: String, tint: Int, sizePx: Int) : this(context) {
        this.pathData = pathData
        this.tint = tint
        layoutParams = ViewGroup.LayoutParams(sizePx, sizePx)
    }

    // PathParser.createPathFromPathData 被 androidx 标成内部 API，但一直可用；与 app 侧图标同源实现。
    @SuppressLint("RestrictedApi")
    override fun onDraw(canvas: Canvas) {
        val data = pathData
        if (data.isEmpty()) return
        val p = path ?: runCatching { PathParser.createPathFromPathData(data) }.getOrNull()?.also { path = it }
            ?: return
        val side = minOf(width, height).toFloat()
        if (side <= 0f) return
        paint.color = tint
        paint.strokeWidth = GLYPH_STROKE
        canvas.save()
        canvas.scale(side / GLYPH_CANVAS, side / GLYPH_CANVAS)
        canvas.drawPath(p, paint)
        canvas.restore()
    }
}
