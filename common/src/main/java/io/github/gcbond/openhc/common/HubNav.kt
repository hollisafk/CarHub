package io.github.gcbond.openhc.common

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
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
    fun goHub(context: Context, target: String? = null) {
        val intent = Intent().apply {
            component = ComponentName(context.packageName, HUB_CLASS)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (target != null) putExtra(HubSettings.EXTRA_TARGET, target)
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
     * 顶栏用的「‹ 首页」小胶囊，四端共用同一套样式（与入口页设置页左上角一致）。
     *
     * @param onClick 不传时默认调用 [goHub]；入口页内部切页可传自己的回调。
     */
    fun backChip(context: Context, compact: Boolean = false, onClick: (() -> Unit)? = null): TextView {
        val dp = HubChrome.dp(context, 1)
        return TextView(context).apply {
            text = "‹ 首页"
            setTextColor(Brand.Accent)
            textSize = HubChrome.Type.Pill
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = HubChrome.rounded(Brand.Card, (dp * 18).toFloat(), Brand.Border, dp)
            setPadding(dp * 14, dp * 8, dp * 14, dp * 8)
            isClickable = true
            isFocusable = true
            contentDescription = "返回入口页"
            setOnClickListener { if (onClick != null) onClick() else goHub(context) }
        }
    }

    /** 给已经用代码搭好的容器插一行「‹ 首页」。用于没有顶栏的页面（DiPlay 首页）。 */
    fun backRow(context: Context, compact: Boolean = false): View =
        android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(backChip(context, compact))
            setPadding(0, 0, 0, HubChrome.dp(context, 8))
        }
}
