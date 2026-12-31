package io.github.gcbond.openhc.platform.net

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.github.gcbond.openhc.platform.compat.DiagLog
import java.net.Inet4Address

/**
 * 有线连接用的 VpnService。要的不是 VPN 本身，而是一块地址由自己定的 TUN 网卡：
 * 普通应用没有权限给系统网卡配地址，TUN 是唯一的正路。
 *
 * 建出来的 TUN：
 * - 只加手机所在网段这一条路由，不加默认路由，不设 DNS；
 * - 只对本应用生效（`addAllowedApplication`），车机上别的应用和系统自己的网络完全不经过它；
 * - 本应用的 IPv6 照常走原来的网络（`allowFamily`）：只配了 IPv4 的 VPN 默认会把 IPv6 拦掉。
 *
 * 由 [VpnTunnel] 在同进程内绑定拉起，不用 startService：安卓 8.0 起应用在后台时 startService 会被拒，绑定不受限。
 * 解除绑定、关掉 TUN 之后服务随之销毁，不会常驻。
 *
 * 清单里要求 `android.permission.BIND_VPN_SERVICE`，只有系统能绑定它的 VPN 接口；
 * 清单里声明不支持「始终开启的 VPN」，免得系统在没有会话时自己把它拉起来。
 */
class WiredVpnService : VpnService() {

    private val localBinder = LocalBinder()
    private val linkLocalBinder = LinkLocalBinder()

    /** VPN 授权被撤销（用户在设置里断开，或别的 VPN 应用顶替）时调用。 */
    @Volatile
    internal var revokeListener: (() -> Unit)? = null

    /** CarPlay 有线 NCM 桥最近一次建 TUN 的失败原因。 */
    @Volatile
    internal var linkLocalFailure: String? = null

    internal inner class LocalBinder : Binder() {
        val service: WiredVpnService get() = this@WiredVpnService
    }

    internal inner class LinkLocalBinder : Binder() {
        val service: WiredVpnService get() = this@WiredVpnService
    }

    override fun onBind(intent: Intent?): IBinder? = when (intent?.action) {
        ACTION_LOCAL_BIND -> localBinder
        ACTION_LINK_LOCAL_BIND -> linkLocalBinder
        else -> super.onBind(intent)
    }

    override fun onRevoke() {
        DiagLog.i(TAG, "VPN 授权被撤销")
        revokeListener?.invoke()
        super.onRevoke()
    }

    /** 建 TUN。没有 VPN 授权时返回 null；参数被系统拒绝时抛异常。 */
    internal fun establishTun(spec: TunSpec): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(spec.sessionName)
            .setMtu(spec.mtu)
            .addAddress(spec.address, spec.prefixLength)
            .addRoute(spec.network, spec.prefixLength)
        // addAllowedApplication / allowFamily / setBlocking 都是 API 21 才有。
        // 安卓 4.1～4.4 上：
        // - 不加 allowed 列表：整个设备走 VPN。有线场景里车机本来就只把这条路由指到手机，
        //   而且 4.x 上系统一次只允许一个 VPN，影响可控；
        // - 不显式允许 IPv6：低版本默认就把 IPv6 一起收进来；
        // - 非阻塞靠描述符本身的 O_NONBLOCK（VpnService 建出的 TUN 在低版本上本来就是非阻塞的）。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            builder.addAllowedApplication(packageName)
            builder.allowFamily(android.system.OsConstants.AF_INET6)
            builder.setBlocking(false)
        }
        spec.configureIntent?.let { builder.setConfigureIntent(it) }
        return builder.establish()
    }

    /**
     * CarPlay 有线 NCM 桥用的 IPv6 link-local TUN（fe80::/64）。
     * 与 HiCar 的 IPv4 会话 TUN 共用同一个 VpnService，靠不同绑定 action 区分，
     * 全应用只保留一份 VpnService 声明与一份 VPN 授权。
     */
    internal fun establishLinkLocalTun(linkLocal: String = LinkLocalTun.DEFAULT_LINK_LOCAL): ParcelFileDescriptor? {
        val environment = LinkLocalTun.probeEnvironment()
        var failure: String? = null
        val tun: ParcelFileDescriptor? = try {
            val builder = Builder()
                .addAddress(linkLocal, 64)
                .addRoute("fe80::", 64)
                .setSession("CarHub Wired CarPlay")
                .setMtu(LinkLocalTun.MTU)
            try {
                VpnService.Builder::class.java
                    .getMethod("allowFamily", Int::class.javaPrimitiveType)
                    .invoke(builder, 2)
                DiagLog.i(TAG, "wired link-local allowFamily(AF_INET) applied")
            } catch (error: Throwable) {
                DiagLog.w(TAG, "wired link-local allowFamily unavailable: ${error.message}")
            }
            var fd = builder.establish()
            if (fd == null) {
                val pending = try {
                    prepare(this)
                } catch (error: Throwable) {
                    DiagLog.w(TAG, "wired link-local prepare() recheck threw ${error.javaClass.simpleName}: ${error.message}")
                    null
                }
                if (pending == null) {
                    fd = try {
                        builder.establish()
                    } catch (error: Throwable) {
                        DiagLog.w(TAG, "wired link-local establish retry threw ${error.javaClass.simpleName}: ${error.message}")
                        null
                    }
                    if (fd == null) {
                        failure = "establish returned null twice while package reports prepared " +
                            "(stale VPN stub not cleared by the system)"
                    } else {
                        DiagLog.i(TAG, "wired link-local establish succeeded on reopen retry")
                    }
                } else {
                    failure = "establish returned null: VPN is not prepared for this package, " +
                        "or the calling UID does not match"
                }
            }
            fd
        } catch (error: Throwable) {
            DiagLog.w(TAG, "wired link-local establish failed: ${error.message}")
            failure = "establish threw ${error.javaClass.simpleName}: ${error.message}"
            null
        }
        if (failure != null) {
            failure = "$failure; environment: $environment"
            DiagLog.w(TAG, "wired link-local unavailable: $failure")
        }
        linkLocalFailure = failure
        if (tun != null) {
            Thread {
                LinkLocalTun.ensureFe80Route()
                LinkLocalTun.ensureTunMulticast()
            }.start()
        }
        return tun
    }

    internal companion object {
        const val TAG = "OpenHC-Wired"

        /** 同进程绑定用的 action；系统绑定时用的是 [VpnService.SERVICE_INTERFACE]。 */
        const val ACTION_LOCAL_BIND = "io.github.gcbond.openhc.platform.net.BIND_WIRED_VPN"

        /** CarPlay 有线 link-local TUN 的绑定 action。 */
        const val ACTION_LINK_LOCAL_BIND = "io.github.gcbond.openhc.platform.net.BIND_LINK_LOCAL_VPN"
    }
}

/** 建 TUN 的参数。 */
internal class TunSpec(
    val address: Inet4Address,
    val prefixLength: Int,
    val network: Inet4Address,
    val mtu: Int,
    val sessionName: String,
    val configureIntent: PendingIntent?,
)
