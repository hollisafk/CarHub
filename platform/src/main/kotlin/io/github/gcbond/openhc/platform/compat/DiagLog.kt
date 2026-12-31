package io.github.gcbond.openhc.platform.compat

import io.github.gcbond.openhc.common.CarHubLog

/**
 * 平台层的日志出口：既写 logcat，也交给应用层落盘（[sink]）。
 *
 * 为什么需要它：车机上的普通应用读不到 logcat（安卓 4.1 起 `READ_LOGS` 是系统签名权限），有些车机的 adb shell
 * 也被限制。要让有线连接的现场能拿到，只能自己写文件。落盘由应用层提供（`DiagnosticLog`），平台层不依赖它，
 * 所以这里只留一个可替换的出口：应用启动时接上，没接上时就只写 logcat。
 *
 * 开关、版本前缀和 logcat 标签统一收在 [CarHubLog]，四端一起生效；
 * 有线这条线的日志（USB 授权、发 carInfo、等手机切成 USB 网卡、TUN、解码器、声音）都从这里走，
 * 和无线一样落在同一个诊断日志文件里。
 */
object DiagLog {

    /** 落盘出口：`(tag, message)`。由应用层在启动时接上；为 null 时只写 logcat。 */
    @Volatile
    var sink: ((tag: String, message: String) -> Unit)? = null

    /** 「记录连接日志」总开关，与四端共用 [CarHubLog] 的状态。 */
    var enabled: Boolean
        get() = CarHubLog.enabled
        set(value) = CarHubLog.setEnabled(value)

    /** 统一的版本号前缀，形如 `v1.0.2(3) `。 */
    val versionPrefix: String get() = CarHubLog.versionPrefix

    /** 设置版本前缀，应用启动时调一次。 */
    fun setVersion(name: String, code: Int) {
        CarHubLog.setVersion(name, code)
    }

    fun i(tag: String, message: String) {
        if (!enabled) return
        CarHubLog.i(CarHubLog.Endpoint.Platform, tag, message)
        sink?.invoke(tag, message)
    }

    fun w(tag: String, message: String, t: Throwable? = null) {
        if (!enabled) return
        CarHubLog.w(CarHubLog.Endpoint.Platform, tag, message, t)
        sink?.invoke(tag, message + describe(t))
    }

    fun e(tag: String, message: String, t: Throwable? = null) {
        if (!enabled) return
        CarHubLog.e(CarHubLog.Endpoint.Platform, tag, message, t)
        sink?.invoke(tag, message + describe(t))
    }

    /** 调试细节：只在 logcat 里，不落盘（量大，写文件会挤掉真正要看的现场）。 */
    fun d(tag: String, message: String) {
        if (!enabled) return
        CarHubLog.d(CarHubLog.Endpoint.Platform, tag, message)
    }

    /** 异常附在消息后面：日志文件里只有一行，看不出堆栈，至少带上类名和 message。 */
    private fun describe(t: Throwable?): String {
        if (t == null) return ""
        val text = t.message?.takeIf { it.isNotBlank() } ?: return "（${t.javaClass.simpleName}）"
        return "（${t.javaClass.simpleName}: $text）"
    }
}
