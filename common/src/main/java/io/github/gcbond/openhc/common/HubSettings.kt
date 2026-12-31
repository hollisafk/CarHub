package io.github.gcbond.openhc.common

import android.content.Context
import android.content.Intent

/**
 * 统一设置入口协议：Hub 的「按端设置」直达各端设置页，四端顶栏齿轮也共用同一套入口语义。
 *
 * 各端保留自己的专属设置项与落盘方式，但从用户视角看只有一个「设置」入口：
 * 公共设置（外置蓝牙、主题、版本）在 Hub，端专属选项通过这里统一跳转。
 */
object HubSettings {
    const val EXTRA_TARGET = "carhub_settings_target"

    const val COMMON = "common"
    const val HICAR = "hicar"
    const val CARPLAY = "carplay"
    const val CARLINK = "carlink"
    const val EASYCONN = "easyconn"

    /** 读取启动 Intent 中请求的设置目标；空表示正常进入该端主页。 */
    fun requested(intent: Intent?): String? = intent?.getStringExtra(EXTRA_TARGET)

    /** 统一跳转到某端的设置页，[className] 为该端 Activity 的完整类名。 */
    fun open(context: Context, target: String, className: String) {
        context.startActivity(Intent().apply {
            setClassName(context, className)
            putExtra(EXTRA_TARGET, target)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }
}
