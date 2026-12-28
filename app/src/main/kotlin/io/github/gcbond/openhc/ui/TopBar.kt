package io.github.gcbond.openhc.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.common.HubChrome
import io.github.gcbond.openhc.common.HubNav

// 页面顶上的顶栏：左边 [start]，右边 [end]，正中是深浅色切换（宽度不够时挪到右边那组前面）。
// 和 main 分支的 TopBar 一致，只是换成普通 View。

/** 顶栏宽到这个值才把深浅色切换摆在正中（两边各留得下标题和按钮）。 */
private const val TOP_BAR_CENTERED_MIN = 720f

/**
 * 造一个顶栏。[start] / [end] 是左右两组控件，[onToggleTheme] 在车主点了太阳 / 月亮时回调
 * （由 Activity 写设置、重画整页）。
 */
internal fun topBar(
    context: Context,
    start: List<View>,
    end: List<View>,
    onToggleTheme: (Boolean) -> Unit,
): LinearLayout {
    val widthDp = context.resources.displayMetrics.widthPixels / context.resources.displayMetrics.density
    // 合并版：左边先挂一个「‹ 首页」，进 HiCar 之后不用靠物理返回键才能回入口页。
    // 深浅色切换在合并版里照样保留：写入的是三处共用的 ThemePrefs，入口页和 CarPlay 侧跟着一起变。
    val merged = BuildConfig.MERGED_BUILD
    val startAll = if (merged) listOf<View>(HubNav.backChip(context, compact = widthDp < 640f)) + start else start
    return if (widthDp >= TOP_BAR_CENTERED_MIN) {
        // 够宽：切换摆正中，左右两组贴两边。
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = context.row().apply { startAll.forEach { addView(it) } }
        val right = context.row().apply {
            // 合并版：切换放进右边那组的最前面，别摆在正中跟右侧 logo 挤在一起。
            if (merged) addView(themeToggle(context, onToggleTheme), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = context.dp(14f) })
            end.forEachIndexed { index, view ->
                addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) leftMargin = context.dp(12f)
                })
            }
        }
        outer.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        if (!merged) outer.addView(themeToggle(context, onToggleTheme))
        outer.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
        })
        outer
    } else {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = context.row().apply { startAll.forEach { addView(it) } }
        outer.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        outer.addView(themeToggle(context, onToggleTheme), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = context.dp(8f); rightMargin = context.dp(8f) })
        end.forEachIndexed { index, view ->
            outer.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) leftMargin = context.dp(8f)
            })
        }
        outer
    }
}

/** 深浅色切换：与入口页、CarPlay / CarLink 侧共用 [HubChrome.themePill]。 */
internal fun themeToggle(context: Context, onToggle: (Boolean) -> Unit): LinearLayout =
    HubChrome.themePill(context) { onToggle(it) }
