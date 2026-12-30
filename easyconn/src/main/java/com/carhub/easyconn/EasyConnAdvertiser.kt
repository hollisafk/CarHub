package com.carhub.easyconn

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 以 mDNS 冒充「亿连车机」，让小米 CarWith 手机端（com.miui.carlink）能在局域网里发现我们。
 *
 * 服务名与 TXT 字段全部按真机实测抄（2026-12-28）：
 *   _EasyConn._tcp.local.
 *   flavor=3 / huname=<车机名> / port=<端口> / ip=<本机IP> /
 *   channel=80010000 / packagename=net.easyconn.carman / huid=<32位hex> / ec_name=EC_MIRROR_<4位>
 *
 * 注意：
 *  - TXT 属性（NsdServiceInfo.setAttribute）是 API 21 才有的，Android 4.x 上只发布服务名+端口，
 *    按老协议（端口从 SRV 里取）也能被发现，这里不阻断 4.x。
 *  - 端口必须与 CarbitSessionServer 的监听端口一致。
 */
class EasyConnAdvertiser(
    private val context: Context,
    private val onLog: (String) -> Unit,
) {
    companion object {
        const val SERVICE_TYPE = "_EasyConn._tcp"
        private const val CHANNEL = "80010000"
        private const val PHONE_APP_PKG = "net.easyconn.carman"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var nsdManager: NsdManager? = null
    private var listener: NsdManager.RegistrationListener? = null
    private var registered = false
    private var currentPort = -1
    private var currentName = ""

    val isRegistered: Boolean get() = registered

    fun start(port: Int, carName: String, huid: String, ecName: String) {
        stop()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN) {
            onLog("[Carbit] mDNS 需要 Android 4.1+，当前版本跳过发布")
            return
        }
        currentPort = port
        currentName = carName
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (mgr == null) {
            onLog("[Carbit] NsdManager 不可用，跳过 mDNS 发布")
            return
        }
        nsdManager = mgr
        val info = NsdServiceInfo().apply {
            serviceName = "EasyConn"
            serviceType = SERVICE_TYPE
            setPort(port)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                setAttribute("flavor", "3")
                setAttribute("huname", carName)
                setAttribute("port", port.toString())
                setAttribute("ip", localIpv4() ?: "0.0.0.0")
                setAttribute("channel", CHANNEL)
                setAttribute("packagename", PHONE_APP_PKG)
                setAttribute("huid", huid)
                setAttribute("ec_name", ecName)
            }
        }
        val reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registered = true
                onLog("[Carbit] mDNS 已发布 ${info.serviceName} $SERVICE_TYPE port=$port (TXT ${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) "已带" else "不支持"})")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                registered = false
                onLog("[Carbit] mDNS 发布失败 code=$errorCode（端口或服务名冲突）")
                // 12 = 名字冲突，稍后用新名字重试一次，避免和真亿连车机撞名
                if (errorCode == 12) {
                    mainHandler.postDelayed({
                        if (nsdManager === mgr) {
                            val retry = NsdServiceInfo().apply {
                                serviceName = "EasyConn-${(System.currentTimeMillis() / 1000 % 1000)}"
                                serviceType = SERVICE_TYPE
                                setPort(port)
                            }
                            try {
                                if (registerCompat(mgr, retry, this)) {
                                    onLog("[Carbit] mDNS 撞名，已改用 ${retry.serviceName} 重试")
                                }
                            } catch (t: Throwable) {
                                onLog("[Carbit] mDNS 重试失败 ${t.message}")
                            }
                        }
                    }, 1500)
                }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                registered = false
                onLog("[Carbit] mDNS 已注销 ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                registered = false
            }
        }
        listener = reg
        try {
            if (registerCompat(mgr, info, reg)) {
                onLog("[Carbit] 正在发布 mDNS $SERVICE_TYPE port=$port name=$carName")
            }
        } catch (t: Throwable) {
            onLog("[Carbit] mDNS 注册异常 ${t.message}")
        }
    }

    /**
     * 兼容注册：API 21+ 用带协议类型的三参重载；4.x 上三参不存在，
     * 而两参重载在新 SDK 已被标记隐藏，所以走反射调用，保证 Android 4.1 也能发布。
     */
    private fun registerCompat(mgr: NsdManager, info: NsdServiceInfo, l: NsdManager.RegistrationListener): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
                return true
            } catch (t: Throwable) {
                onLog("[Carbit] registerService(3参) 失败 ${t.message}，改用反射")
            }
        }
        return try {
            val m = NsdManager::class.java.getMethod(
                "registerService",
                NsdServiceInfo::class.java,
                NsdManager.RegistrationListener::class.java,
            )
            m.invoke(mgr, info, l)
            true
        } catch (t: Throwable) {
            onLog("[Carbit] mDNS 注册方法不可用 ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun unregisterCompat(mgr: NsdManager, l: NsdManager.RegistrationListener): Boolean {
        try {
            mgr.unregisterService(l)
            return true
        } catch (t: Throwable) {
            // 两参/一参重载在新 SDK 可能被隐藏，反射兜底
        }
        return try {
            val m = NsdManager::class.java.getMethod(
                "unregisterService",
                NsdManager.RegistrationListener::class.java,
            )
            m.invoke(mgr, l)
            true
        } catch (t: Throwable) {
            onLog("[Carbit] mDNS 注销方法不可用 ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    fun stop() {
        val mgr = nsdManager ?: return
        val reg = listener
        nsdManager = null
        listener = null
        registered = false
        if (reg != null) {
            unregisterCompat(mgr, reg)
        }
        currentPort = -1
    }

    /**
     * 取发布用的 IPv4。**P2P 网卡优先**：车机当 GO 时手机是在 P2P 组里，
     * 只有把 192.168.49.1 报给手机，它才会把会话建立在 P2P 通路上；
     * 报 wlan0 的局域网地址会让它绕过 P2P 直接走 LAN，P2P 组随后被它自己拆掉。
     */
    fun localIpv4(): String? {
        var fallback: String? = null
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: ""
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("169.254.")) continue
                        if (name.startsWith("p2p")) return ip
                        if ((name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("eth")) && fallback == null) {
                            fallback = ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
        } catch (t: Throwable) {
            onLog("[Carbit] 读取本机 IP 失败 ${t.message}")
        }
        return fallback
    }
}
