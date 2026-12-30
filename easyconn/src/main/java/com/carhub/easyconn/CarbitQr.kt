package com.carhub.easyconn

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** 车机热点凭据（扫码连接时给手机用） */
data class HotspotCredentials(val ssid: String, val psk: String, val ip: String)

/**
 * 车机端「扫码连接」二维码。
 *
 * 亿连车机端自己那张码**只是下载链接**（库里 `generateQRCodeUrl` 出来的就是
 * `http://www.carbit.com.cn/down5/...&action=61`，车上屏写的是「①扫码下载 App ②连接热点」），
 * 没有连接用二维码。它真正的连接方式是「同网 + 打开 App 自动发现（mDNS `_EasyConn._tcp`）」。
 *
 * 所以这里出标准 Wi-Fi 码：手机一扫就连上车机热点，网通了之后 CarWith / 亿连驾驶助手
 * 打开就会在局域网里自动发现本车机并发起会话（会话走 [CarbitSessionServer]
 * 的 16 字节头 + 明文 JSON）。
 */
object CarbitQr {

    /**
     * 亿连扫码全部键名与 action 位掩码，来自 `net.easyconn.carman` 13.4 的
     * `net.easyconn.carman.utils.QrScanUtils` 反编译（dexdump）。
     *
     * 真实车机码是 `?modelid=80010000&sn=xxxx&action=61`，61 = 32|16|8|4|1。
     * 手机侧判定顺序（`calculationType`）：`checkNetBle`(需 128) → `checkBT`
     * (需 64 或 `bm`) → 只有 `8` 时算 TYPE_WLAN_BT(4) → 只有 `4` 时算 TYPE_WLAN(2)
     * → `8` 与 `4` 同时出现且 `ssid`+`pwd` 都有才算 TYPE_HOTPOINT(3) → 其余
     * 落到 TYPE_NOT_SUPPORTED，也就是手机端看到的「无效二维码」。
     *
     * 所以车机热点场景只放 `4`（`WIFI_STATION_MODE`，手机连已有 Wi-Fi 后按局域网发现），
     * 绝不能同时带 `8` 和 `4`，也不要带 `ssid`/`pwd`。
     */
    const val ACTION_WIFI_STA = 4

    /**
     * 让手机「扫一下就连车机热点」的位掩码，由 `HWQrFragment.C1` 的判定顺序反推：
     * `checkWifi` 要 8，`checkHotpoint` 要 8+4 且 ssid/pwd 非空，`checkApMode` 要 512，
     * 三者都真才会落到 TYPE_QR_HOTSPOT(8) → `requestWifiConnection(ssid, pwd)`。
     */
    const val ACTION_QR_HOTSPOT = 8 or 4 or 512

    /** 走 Wi-Fi Direct 的旧式车机码（真车机的 61） */
    const val ACTION_WIFI_DIRECT = 61

    /**
     * Wi-Fi Direct 码的位掩码，取 `2`（`WIFI_AP_MODE_ACCESS_INTERNET`）。
     *
     * 为什么是 2 而不是 8/4：
     *  - `HWQrFragment.C1` 的 type≠8 分支先过 `ECP_C2P_CLIENT_INFO.z0(a)|G0(a)`，
     *    即 `(a&2)==2` 或 `(a&8)==8`，否则一律「无效的二维码」（`action=4` 就是死在这）；
     *  - 但 `checkWifi` 认 8 会把类型算成 WLAN_BT(4)，`checkHotpoint` 认 8+4 会算成
     *    HOTPOINT(3)/QR_HOTSPOT(8) 并去连热点；
     *  - 只有「BT 假 / wifi 假 / hot 假」才落到 TYPE_WLAN(2)，也就是真正的
     *    Wi-Fi Direct 分支：`saveQrIp(name, ip)` → `WifiDirectScanner.tryCloseWifiAp()`
     *    → 扫描 peer 并用 `TextUtils.equals(device.deviceName, name)` 入组。
     */
    const val ACTION_WIFI_P2P = 2

    const val MODEL_ID = "80010000"

    private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8")

    /** 4 位随机 sn，和真车机同长度（真车机日志里就是 `sn=9EQp`） */
    fun randomSn(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val sb = StringBuilder(4)
        repeat(4) { sb.append(chars[(Math.random() * chars.length).toInt()]) }
        return sb.toString()
    }

    /**
     * TYPE_QR_HOTSPOT 码：`action=524` + `ssid`/`pwd`/`ip`。
     * 手机端 `parseResult` 用 `&` 切、`=` 分键并且对值做 URL 解码，所以这里统一 encode。
     */
    fun hotspotPayload(creds: HotspotCredentials, name: String, sn: String): String =
        "http://www.carbit.com.cn/down5/218?modelid=$MODEL_ID" +
            "&sn=${enc(sn)}&action=$ACTION_QR_HOTSPOT" +
            "&name=${enc(name)}&ssid=${enc(creds.ssid)}&pwd=${enc(creds.psk)}&ip=${enc(creds.ip)}"

    /**
     * TYPE_WLAN(2) 的 Wi-Fi Direct 码：`action=2` + `name`（车机 P2P 设备名）+ `ip`（GO 地址）。
     * 手机端拿 `name` 精确匹配扫描到的 `WifiP2pDevice.deviceName`，匹配上就自动 connect 入组，
     * 入组后按 `ip` 连会话端口，所以 `name` 必须与车机 `setDeviceName` 的值一字不差。
     *
     * `sn`/`huid` 不是装饰：亿连手机端 `BleConnectHelper.callBackSuccess` 收到车机 clientInfo 后
     * 会做两处 equalsIgnoreCase 校验 —— `clientInfo.uuid == 码里的 sn`、`clientInfo.licenseId == 码里的 huid`，
     * 任一不等就直接 return（不触发 onSuccess），表现就是「一直连不上」。
     * 所以这两个值必须与 [CarbitSessionServer] 发出的 clientInfo 完全一致，且跨次稳定。
     */
    fun p2pPayload(
        deviceName: String,
        ip: String,
        sn: String,
        huid: String = "",
        action: Int = ACTION_WIFI_P2P,
        qrtag: String = "",
    ): String =
        "http://www.carbit.com.cn/down5/218?modelid=$MODEL_ID" +
            "&sn=${enc(sn)}&action=$action" +
            "&name=${rawName(deviceName)}&ip=${enc(ip)}" +
            if (qrtag.isNotBlank()) "&qrtag=${enc(qrtag)}" else "" +
            if (huid.isNotBlank()) "&huid=${enc(huid)}" else ""

    /**
     * `name` 必须原样进 URL，**不能** URLEncoder.encode（空格会变 `+`、非 ASCII 变 `%xx`）。
     *
     * 手机 CarWith「亿连扫码」流程（dexdump 核对）：
     *   `YiLianQrCodeConnectActivity.n1(url)` 手工 split("&")/split("=") 取 `name`，**不做 URLDecoder**
     *   → `p1(name)` 把 `name` 放进 Intent extra `easyconnect_p2p_name` 启动 CarlinkService
     *   → `CarlinkStateMachine.o1(name)` → `aa.d.y` → `P2pController.connect(name)`
     *   → 扫描到 peer 时 `P2pController$b.a()` 用 `WifiP2pDevice.deviceName.equals(name)` 严格比较。
     * 所以码里的 `name` 必须与 P2P 广播出去的 deviceName 逐字节相同（例如 `Xiaomi Pad 6 Max 14`，
     * 不能写成 `Xiaomi+Pad+6+Max+14`，否则手机永远匹配不上、40s 超时 resetWireless）。
     * 只把会破坏 key=value 切分的字符替换掉。
     */
    private fun rawName(v: String): String =
        v.replace("&", "-").replace("=", "-").replace("#", "-").replace("?", "-")

    /**
     * 亿连手机端能识别的扫码内容：带 `?` 的 URL，`&` 分隔的 `key=value`，
     * 键名必须是小写 `modelid` / `sn` / `action`（`parseResult` 会 toLowerCase）。
     */
    fun scanPayload(sn: String, action: Int = ACTION_WIFI_STA): String =
        "http://www.carbit.com.cn/down5/218?modelid=$MODEL_ID&sn=$sn&action=$action"

    /**
     * 标准 Wi-Fi 二维码内容：`WIFI:T:WPA;S:<ssid>;P:<psk>;H:false;;`
     * 字段里的 `\ ; , : "` 按规范加反斜杠转义。
     */
    fun wifiPayload(ssid: String, psk: String): String =
        "WIFI:T:WPA;S:${escape(ssid)};P:${escape(psk)};H:false;;"

    private fun escape(v: String): String =
        v.replace("\\", "\\\\")
            .replace(";", "\\;")
            .replace(",", "\\,")
            .replace(":", "\\:")
            .replace("\"", "\\\"")

    /** 编成 [sizePx] 见方的白底黑块位图；车机屏幕像素粗，放大不做平滑 */
    fun bitmap(content: String, sizePx: Int, margin: Int = 2): Bitmap {
        val hints = mapOf<EncodeHintType, Any>(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to margin,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix: BitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
        val modules = matrix.width
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val my = y * modules / sizePx
            for (x in 0 until sizePx) {
                val mx = x * modules / sizePx
                pixels[y * sizePx + x] = if (matrix.get(mx, my)) BLACK else WHITE
            }
        }
        return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
    }

    private const val BLACK = -0x1000000
    private const val WHITE = -1
}
