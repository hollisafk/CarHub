package io.github.gcbond.openhc.ui

import android.content.Context
import android.view.ViewGroup
import io.github.gcbond.openhc.common.LineIconView
import io.github.gcbond.openhc.common.SharedGlyphs

/**
 * 界面上的线条图标：24×24 画布、2 单位粗的圆头线，颜色由使用处着色。
 *
 * 路径数据放在 common 的 [SharedGlyphs] 里——CarPlay 侧的设置分类目录画的是同一套图标，
 * 各存一份必然走样。这里只做转发，调用方写法不变。
 */
internal object Glyphs {
    val Back: String get() = SharedGlyphs.Back
    val Chevron: String get() = SharedGlyphs.Chevron
    val Gear: String get() = SharedGlyphs.Gear
    val Sun: String get() = SharedGlyphs.Sun
    val Moon: String get() = SharedGlyphs.Moon
    val Wifi: String get() = SharedGlyphs.Wifi
    val Phone: String get() = SharedGlyphs.Phone
    val Plug: String get() = SharedGlyphs.Plug
    val Alert: String get() = SharedGlyphs.Alert
    val Monitor: String get() = SharedGlyphs.Monitor
    val Power: String get() = SharedGlyphs.Power
    val Speaker: String get() = SharedGlyphs.Speaker
    val Wheel: String get() = SharedGlyphs.Wheel
    val Document: String get() = SharedGlyphs.Document

    /** 两个箭头反向绕一圈：在两种无线方式之间换。 */
    val Swap: String get() = SharedGlyphs.Swap
}

/**
 * 画一个线条图标。尺寸由调用方给（`LayoutParams` 或 `sizePx`），颜色用 `tint`。
 * 绘制实现在 common 的 [LineIconView]（和 CarPlay 侧共用一份），这里保留 app 侧的旧签名。
 */
internal class IconView : LineIconView {

    constructor(context: Context) : super(context)

    /** 旧签名：路径 + 着色 + 尺寸，尺寸顺手设成 LayoutParams。 */
    constructor(context: Context, pathData: String, tint: Int, sizePx: Int) : super(context) {
        this.pathData = pathData
        this.tint = tint
        layoutParams = ViewGroup.LayoutParams(sizePx, sizePx)
    }
}
