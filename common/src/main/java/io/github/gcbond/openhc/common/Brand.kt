package io.github.gcbond.openhc.common

import android.content.Context

/**
 * 合并版的统一配色：入口页（Hub）、HiCar 侧（OpenHC）、CarPlay 侧（DiPlay）共用同一套深/浅两套色板。
 *
 * - 深色：取自 DiPlay Lite 原本的深色调色板（0C111B / 151E2C）。
 * - 浅色：和 OpenHC 原本的浅色一致（F2F4F7 / FFFFFF）。
 *
 * 「统一」靠两点保证：
 * 1. 颜色只在这里定义一次，两侧 UI 的 Palette / Ui 都只是它的转发（读的时候才取当前值）；
 * 2. 深/浅由 [ThemePrefs] 一份偏好决定，任何一处切换都对三处界面同时生效。
 *
 * 注意：这里的都是 `get()` 属性，切主题后重建界面就会换过来，不需要重新进进程。
 */
object Brand {

    /** 当前是不是深色。由 [ThemePrefs] 维护，不要在别处直接改。 */
    val dark: Boolean get() = ThemePrefs.dark

    private fun pick(darkColor: Int, lightColor: Int): Int = if (dark) darkColor else lightColor

    /** 页面底色。 */
    val Bg: Int get() = pick(0xFF0C111B.toInt(), 0xFFF2F4F7.toInt())

    /** 卡片、分组框底色。 */
    val Card: Int get() = pick(0xFF151E2C.toInt(), 0xFFFFFFFF.toInt())

    /** 卡片描边（浅色下白卡片需要一圈细线）。 */
    val Border: Int get() = pick(0xFF2A384B.toInt(), 0xFFE3E7ED.toInt())

    /** 更淡的线条：分割线、表格。 */
    val Line: Int get() = pick(0xFF22304A.toInt(), 0xFFE8ECF1.toInt())

    /** 正文。 */
    val Text: Int get() = pick(0xFFF1F5FC.toInt(), 0xFF0F172A.toInt())

    /** 卡片里的一句话说明（比正文淡一档，仍要好读）。 */
    val Text2: Int get() = pick(0xFFC7D3E3.toInt(), 0xFF334155.toInt())

    /** 次要文字、页脚。 */
    val Sub: Int get() = pick(0xFFA8B6CA.toInt(), 0xFF556070.toInt())

    /** 强调色：小标题、图标、选中态文字。 */
    val Accent: Int get() = pick(0xFFA6C8FF.toInt(), 0xFF1D4ED8.toInt())

    /** 主按钮底色。 */
    val AccentStrong: Int get() = pick(0xFF2F6BFF.toInt(), 0xFF2563EB.toInt())

    /** 主按钮上的字。 */
    val OnAccent: Int get() = 0xFFFFFFFF.toInt()

    /** 强调色的浅底方块（图标底）。 */
    val Tint: Int get() = pick(0x292563EB, 0x1A2563EB)

    /** 需要用户注意的。 */
    val Warn: Int get() = pick(0xFFFFC480.toInt(), 0xFF9A6200.toInt())
    val WarnBackground: Int get() = pick(0x1AFFC480, 0xFFFFF6E0.toInt())
    val WarnBorder: Int get() = pick(0x59FFC480, 0xFFF2C76B.toInt())

    /** 正常 / 已连接。 */
    val Positive: Int get() = pick(0xFF34C759.toInt(), 0xFF16A34A.toInt())

    /** 次要按钮底色与文字。 */
    val Button: Int get() = pick(0xFF2E3B52.toInt(), 0xFFE8ECF1.toInt())
    val ButtonText: Int get() = pick(0xFFF1F5FC.toInt(), 0xFF0F172A.toInt())

    /** 分段控件、选项槽的底。 */
    val SegmentBackground: Int get() = pick(0xFF0C111B.toInt(), 0xFFEEF1F5.toInt())

    /** 输入框 / 连接码方框底色。 */
    val Input: Int get() = pick(0xFF1E2C4A.toInt(), 0xFFF4F6FA.toInt())

    /** 开关关闭时的轨道。 */
    val TrackOff: Int get() = pick(0xFF39435A.toInt(), 0xFFCBD2DC.toInt())

    /** 设置页左侧选中的那一项。 */
    val NavSelected: Int get() = pick(0xFF1B2536.toInt(), 0xFFDCE7FD.toInt())
    val NavSelectedText: Int get() = pick(0xFFF1F5FC.toInt(), 0xFF1E3A8A.toInt())

    /** 太阳 / 月亮。 */
    val Sun: Int get() = 0xFFD97706.toInt()
    val Moon: Int get() = pick(0xFFFFD27A.toInt(), 0xFF1D4ED8.toInt())
}

/**
 * 深/浅色偏好的唯一来源。合并版里三处界面都读这一份，所以不管在哪一处切换，另外两处再进来就是同一套颜色。
 */
object ThemePrefs {

    private const val FILE = "brand_theme"
    private const val KEY_DARK = "dark"

    /** 当前是否深色（默认深色）。进程内缓存，避免每次都读盘。 */
    @Volatile
    var dark: Boolean = true
        private set

    /** 启动时或进界面前读一次。 */
    fun load(context: Context): Boolean {
        dark = context.applicationContext
            .getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK, true)
        return dark
    }

    /** 切换并持久化。调用方负责重建自己的界面；其它界面下次进来自然就是新颜色。 */
    fun save(context: Context, value: Boolean) {
        dark = value
        context.applicationContext
            .getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DARK, value)
            .apply()
    }
}
