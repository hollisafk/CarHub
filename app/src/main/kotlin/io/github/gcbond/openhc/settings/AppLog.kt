package io.github.gcbond.openhc.settings

import android.util.Log
import io.github.gcbond.openhc.common.CarHubLog

/**
 * 应用层的 logcat 出口，委托 [CarHubLog]，与四端共用「记录连接日志」开关、版本前缀和端标签。
 *
 * 为什么要有这一层：投屏时协议线程上每秒几十上百条日志，就算不落盘，字符串拼接和 logcat 写入
 * 也是实打实的开销（老车机上尤其明显）。关掉开关后连 logcat 一起不打，才真的「一行都不记」。
 *
 * 用法和 [Log] 一样，只是把 `Log.i` 换成 `AppLog.i`。
 */
object AppLog {

    private val endpoint = CarHubLog.Endpoint.HiCar

    fun i(tag: String, message: String) = CarHubLog.i(endpoint, tag, message)

    fun d(tag: String, message: String) = CarHubLog.d(endpoint, tag, message)

    fun w(tag: String, message: String) = CarHubLog.w(endpoint, tag, message)

    fun w(tag: String, message: String, t: Throwable?) = CarHubLog.w(endpoint, tag, message, t)

    fun e(tag: String, message: String) = CarHubLog.e(endpoint, tag, message)

    fun e(tag: String, message: String, t: Throwable?) = CarHubLog.e(endpoint, tag, message, t)
}
