package io.github.gcbond.openhc.common

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 四端统一的日志口径：一个开关、一套端标签、一个版本前缀、一种时间格式。
 *
 * 各端原有的落盘方式（HiCar 单文件轮转、CarPlay 会话分文件、CarLink 诊断包、亿连运行日志）
 * 语义不同，仍由各自模块保留；这里只负责把它们都收敛到同一个总开关与同一套 logcat 命名，
 * 让设置在「记录连接日志」里关掉时，四端一起停，打开时四端一起记。
 */
object CarHubLog {

    enum class Endpoint(val label: String) {
        Common("CarHub"),
        Platform("Platform"),
        HiCar("HiCar"),
        CarPlay("CarPlay"),
        CarLink("CarLink"),
        EasyConn("EasyConn"),
    }

    /**
     * 每线程一个格式化器：日志在协议、音频、UI 多个线程同时打，共用一把锁会让
     * 高频日志互相排队；SimpleDateFormat 又不能跨线程共享，所以按线程隔离。
     */
    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    /** 当前是否记录日志；各端落盘实现通过 [isEnabled] 查询，开关变化时同步通知。 */
    @Volatile
    var enabled: Boolean = true
        private set

    /** 每行日志的版本前缀，形如 `v1.0.2(3) `；方便从截断的日志里认出跑的是哪个包。 */
    @Volatile
    var versionPrefix: String = ""
        private set

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun setVersion(name: String, code: Int) {
        versionPrefix = "v$name($code) "
    }

    /** 统一 logcat 标签：`CarHub/<端>/<原标签>`，一眼看出来自哪一端。 */
    fun tag(endpoint: Endpoint, tag: String): String = "${Endpoint.Common.label}/${endpoint.label}/$tag"

    /** 统一时间戳，与原有诊断日志格式一致。 */
    fun timestamp(): String = timeFormat.get().format(Date())

    fun i(endpoint: Endpoint, tag: String, message: String) {
        if (enabled) Log.i(tag(endpoint, tag), versionPrefix + message)
    }

    fun d(endpoint: Endpoint, tag: String, message: String) {
        if (enabled) Log.d(tag(endpoint, tag), versionPrefix + message)
    }

    fun w(endpoint: Endpoint, tag: String, message: String, t: Throwable? = null) {
        if (enabled) Log.w(tag(endpoint, tag), versionPrefix + message, t)
    }

    fun e(endpoint: Endpoint, tag: String, message: String, t: Throwable? = null) {
        if (enabled) Log.e(tag(endpoint, tag), versionPrefix + message, t)
    }
}
