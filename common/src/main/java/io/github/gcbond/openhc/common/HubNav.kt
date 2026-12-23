package io.github.gcbond.openhc.common

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.TextView

/**
 * 「回到入口页」的统一实现。
 *
 * 合并版里两套接收端都是入口页（HubActivity）挑进来的，车主进去以后必须有一条明确的路回来 ——
 * 不能只靠物理返回键：DiPlay 那边返回键原本是「退出软件」弹窗，OpenHC 那边返回键直接退出应用，
 * 车主会以为整个合并包被关掉了。
 *
 * HubActivity 在 :app 模块里，:common 不能直接 import 它的类型（否则循环依赖），所以这里用组件名寻址。
 */
object HubNav {

    private const val HUB_CLASS = "io.github.gcbond.openhc.hub.HubActivity"

    /**
     * 回入口页。入口页本来就在栈里，用 CLEAR_TOP | SINGLE_TOP 把中间的页面弹掉并复用原来那个 HubActivity，
     * 不会重复创建、也不会把车主的入口页重建一遍。
     */
    fun goHub(context: Context) {
        val intent = Intent().apply {
            component = ComponentName(context.packageName, HUB_CLASS)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            // 入口页被裁掉了（极少数定制 ROM 会这么干）：退回到「关掉当前页」，至少别卡在这儿。
            (context as? Activity)?.finish()
        }
    }

    /**
     * 顶栏用的「‹ 首页」小胶囊。样式和两套 UI 的次要按钮一致：卡片底 + 一圈描边 + 强调色文字。
     *
     * @param compact 窄屏/矮屏上传 true，字号和内边距收一档。
     */
    fun backChip(context: Context, compact: Boolean = false): TextView {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()

        return TextView(context).apply {
            text = "‹ 首页"
            setTextColor(Brand.Accent)
            textSize = if (compact) 12f else 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Brand.Card)
                setStroke(dp(1), Brand.Border)
            }
            setPadding(dp(if (compact) 12 else 14), dp(if (compact) 6 else 8), dp(if (compact) 12 else 14), dp(if (compact) 6 else 8))
            isClickable = true
            isFocusable = true
            contentDescription = "返回入口页"
            setOnClickListener { goHub(context) }
        }
    }

    /** 给已经用代码搭好的容器插一行「‹ 首页」。用于没有顶栏的页面（DiPlay 首页）。 */
    fun backRow(context: Context, compact: Boolean = false): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        return android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(backChip(context, compact))
            setPadding(0, 0, 0, dp(if (compact) 6 else 8))
        }
    }
}
