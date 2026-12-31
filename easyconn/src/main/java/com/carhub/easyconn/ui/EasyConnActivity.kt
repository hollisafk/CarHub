package com.carhub.easyconn.ui
import io.github.gcbond.openhc.common.CarHubPrefs

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.carhub.easyconn.CarbitQr
import com.carhub.easyconn.CarbitSessionServer
import com.carhub.easyconn.EasyConnManager
import com.carhub.easyconn.EasyConnVideoDecoder
import com.carhub.easyconn.HotspotCredentials
import com.carhub.easyconn.HotspotState
import com.carhub.easyconn.P2pGroupInfo
import io.github.gcbond.openhc.common.Brand
import io.github.gcbond.openhc.common.CarHubLog
import io.github.gcbond.openhc.common.HubChrome
import io.github.gcbond.openhc.common.HubNav
import io.github.gcbond.openhc.common.HubSettings
import io.github.gcbond.openhc.common.ThemePrefs
import java.util.Date
import java.util.concurrent.atomic.AtomicReference

/**
 * 亿连独立入口界面（与 CarLink 并列，位于 Hub「亿连」卡片后面）。
 *
 * 参考真亿连车机端「无线连接」页与 HiCar 首页卡片风格，统一使用 CarHub 的 Brand/HubChrome/ThemePrefs：
 *  - 扫码连接：车机当 Wi-Fi Direct GO，二维码给手机扫；支持 2.4GHz（默认，兼容） / 5GHz 频段切换；
 *  - 热点连接：车机开 LocalOnlyHotspot / SoftAP，展示 SSID/密码/热点扫码二维码；也支持车机去连手机热点。
 * 车机端亿连本身不依赖蓝牙，但小米 CarWith 需手机先连任意蓝牙设备（蓝牙耳机 / 音箱等均可），
 * 再选「扫码连接」才会发起连接。
 * 投屏画面仍然盖满全屏（H.264 SurfaceView / JPEG ImageView），投屏中不切模式。
 */
class EasyConnActivity : Activity() {

    companion object {
        private const val REQ_PERM = 4201
        private const val TAG = "Carbit"
        private const val PREFS = "easyconn_ui"
        private const val KEY_BAND = "p2p_band"
        private const val MODE_QR = "qr"
        private const val MODE_HOTSPOT = "hotspot"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val logs = ArrayDeque<String>(160)

    private var manager: EasyConnManager? = null
    private var flowStarted = false
    /** 上一端交接收尾时，startFlow 的延后重试标记与等待上限。 */
    private var handoffRetryScheduled = false
    private var handoffWaitDeadline = 0L
    private var renderedDark = true

    /** 当前模式：扫码 / 热点 */
    private var mode = MODE_QR
    /** 热点页子模式：0=车机开热点，1=车机连手机热点 */
    private var hotspotSubMode = 0
    /** 扫码页 Wi-Fi 直连频段："24" / "5" */
    private var p2pBand = "24"

    private var p2pInfo: P2pGroupInfo? = null
    private var qrBmp: Bitmap? = null
    private var p2pStatusText = "正在准备…"
    private var p2pError: String? = null
    private var currentPort = 10930
    private var hotspotState = HotspotState()
    private var hotspotQrBmp: Bitmap? = null
    private var hotspotQrKey = ""
    @Volatile
    private var p2pGen = 0
    private var logsExpanded = false
    private var settingsShown = false

    /** 日志刷新合并：同一帧内多次 appendLog 只发一次主线程刷新。 */
    private val logRenderScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    private lateinit var scrollView: ScrollView
    private lateinit var contentHost: LinearLayout
    private lateinit var tabQr: TextView
    private lateinit var tabHotspot: TextView
    private lateinit var tvLogPreview: TextView
    private lateinit var tvLogToggle: TextView
    private lateinit var tvLogs: TextView
    private lateinit var logScroll: ScrollView
    /** 收到 10920 的 JPEG 帧后全屏显示的投屏画面 */
    private lateinit var castImage: ImageView
    /** H.264 硬解直出的 SurfaceView（与 castImage 互斥显示，盖在最上层） */
    private lateinit var castSurface: AspectSurfaceView
    private var castSurfaceShown = false
    @Volatile
    private var surfaceReady: Surface? = null
    private var videoDecoder: EasyConnVideoDecoder? = null
    private var castShown = false

    /** 最新一帧 JPEG：读线程只投递，解码线程只取最新帧，避免 10920 socket 被解码阻塞 */
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val decodeLock = Object()
    @Volatile
    private var decodeRunning = true
    private var decodeThread: Thread? = null
    /** 当前解码出的帧尺寸（= 手机 PXCForRV 的 mirror 坐标系尺寸），触摸坐标按它映射 */
    @Volatile
    private var frameW = 0
    @Volatile
    private var frameH = 0
    private var audioPlayer: com.carhub.easyconn.EasyConnAudioPlayer? = null
    private var lastMoveSentAt = 0L
    private var touchLogCount = 0
    // 双指触摸状态：RV 的 0x30040 只能单指，第二根手指按下后切到 CTRL ReqScreenEvent(slot 0/1)
    private var multiTouchActive = false
    private var ptrSlot0Id = -1
    private var ptrSlot1Id = -1
    private var slot0X = 0
    private var slot0Y = 0
    private var slot1X = 0
    private var slot1Y = 0
    private var ctrlTouchLogCount = 0
    // 单指 RV DOWN 延迟 ~80ms 发送：若第二根手指很快按下（双指缩放），就直接走 CTRL 多指协议，
    // 不再先发 RV DOWN/CANCEL 让手机误判成一次点击（例如把地图卡片点开而破坏双指缩放）。
    private var singleDownSent = false
    private val pendingSingleDown = Runnable {
        if (!multiTouchActive && !singleDownSent && frameW > 0) {
            singleDownSent = true
            sendTouch(2, slot0X, slot0Y, "DOWN")
        }
    }
    /** 手机断开后在宽限期内没有新投屏数据，就退出投屏画面并恢复到扫码页 */
    private val returnToQrRunnable = Runnable { recoverToQrPage() }

    /** 投屏中轮询 P2P 组客户端数：手机被 Wi-Fi 断开时 TCP 可能不发 FIN，链路层先看出来能更快回扫码页 */
    private var p2pPollGen = 0
    private var p2pSeenClient = false
    private var p2pMissingCount = 0
    private val p2pClientWatch = object : Runnable {
        override fun run() {
            if (activityGone()) return
            if (!castShown && !castSurfaceShown) return
            val gen = p2pPollGen
            manager?.requestP2pClientCount { n ->
                if (gen != p2pPollGen || activityGone()) return@requestP2pClientCount
                if (!castShown && !castSurfaceShown) return@requestP2pClientCount
                if (n > 0) {
                    p2pSeenClient = true
                    p2pMissingCount = 0
                } else if (n == 0 && p2pSeenClient) {
                    // 只在「本会话确实见过客户端」时才信 0，避免无定位权限时 clientList 恒空误杀
                    p2pMissingCount++
                    if (p2pMissingCount >= 2) {
                        p2pMissingCount = 0
                        appendLog("[Carbit] P2P 组内已无手机客户端（连续 2 次），主动结束会话")
                        manager?.abortSession("p2p-client-gone")
                    }
                }
            }
            if (!activityGone() && (castShown || castSurfaceShown)) mainHandler.postDelayed(this, 2000L)
        }
    }

    /** 进入投屏画面后启动 P2P 客户端轮询（重置代数，让旧回调失效） */
    private fun startP2pClientWatch() {
        p2pPollGen++
        p2pMissingCount = 0
        mainHandler.removeCallbacks(p2pClientWatch)
        mainHandler.postDelayed(p2pClientWatch, 2500L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemePrefs.load(this)
        renderedDark = ThemePrefs.dark
        p2pBand = CarHubPrefs.of(this, PREFS).getString(KEY_BAND, "24") ?: "24"
        settingsShown = HubSettings.requested(intent) == HubSettings.EASYCONN
        super.onCreate(savedInstanceState)
        // 本页 onCreate 就会拉起亿连管理器（P2P / 热点 / 蓝牙握手）：先拿到无线资源使用权，
        // 把上一端真停掉再开始，别两边同时占着 Wi-Fi 和系统蓝牙。
        io.github.gcbond.openhc.common.WirelessResourceHub.acquire(
            io.github.gcbond.openhc.common.WirelessResourceHub.EASYCONN,
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        ensurePermissionsThenStart()
    }

    override fun onResume() {
        super.onResume()
        // 无线资源（热点 / P2P / 系统蓝牙广播 / 无线会话）四端共用一份：进亿连先拿到使用权，
        // 顺带把 HiCar / CarPlay / CarLink 那侧真停掉，别两边同时占着 Wi-Fi 和蓝牙。
        io.github.gcbond.openhc.common.WirelessResourceHub.acquire(
            io.github.gcbond.openhc.common.WirelessResourceHub.EASYCONN,
        )
        if (!castShown && ThemePrefs.load(this) != renderedDark) {
            renderedDark = ThemePrefs.dark
            rebuildUi()
        }
        if (mode == MODE_HOTSPOT && hotspotSubMode == 1) {
            refreshLanDiscovery()
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            decodeRunning = false
            synchronized(decodeLock) { decodeLock.notifyAll() }
            runCatching { videoDecoder?.release() }
            videoDecoder = null
            runCatching { audioPlayer?.release() }
            audioPlayer = null
            runCatching { manager?.stop() }
            manager = null
            EasyConnManager.activeStop = null
            io.github.gcbond.openhc.common.WirelessResourceHub.shutdown(
                io.github.gcbond.openhc.common.WirelessResourceHub.EASYCONN,
            )
            mainHandler.removeCallbacksAndMessages(null)
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI 基础

    private fun dp(v: Int): Int = HubChrome.dp(this, v)

    private fun rebuildUi() {
        buildUi()
        renderContent()
        renderLogs()
    }

    private fun buildUi() {
        val wrapper = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            clipChildren = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Brand.Bg)
            setPadding(dp(24), dp(18), dp(24), dp(18))
        }

        // 顶栏：‹ 首页 + 标题 + 主题切换 + 设置齿轮（与 Hub / HiCar / CarPlay / CarLink 一致）
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(HubNav.backChip(this) { HubNav.goHub(this) })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        titles.addView(TextView(this).apply {
            text = if (settingsShown) "设置" else "亿连"
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Title
            typeface = Typeface.DEFAULT_BOLD
        })
        titles.addView(TextView(this).apply {
            text = if (settingsShown) "亿连专属选项与公共入口" else "无线连接 · 小米 CarWith / 亿连驾驶助手"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(3), 0, 0)
        })
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(HubChrome.themePill(this) {
            if (!castShown) {
                renderedDark = ThemePrefs.dark
                rebuildUi()
            }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { rightMargin = dp(10) })
        actions.addView(HubChrome.settingsButton(this) {
            if (!castShown) {
                settingsShown = !settingsShown
                rebuildUi()
            }
        })
        head.addView(actions, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        root.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val contentStartIndex = root.childCount

        root.addView(View(this).apply { setBackgroundColor(Brand.Line) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(12); bottomMargin = dp(12)
            })

        // 设备名称卡片（对应真亿连右上角「设备名称：xxx」）
        root.addView(deviceCard(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 连接方式切换：扫码连接 / 热点连接
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = HubChrome.rounded(Brand.SegmentBackground, dp(13).toFloat(), Brand.Border)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        tabQr = modeTab("扫码连接") { switchMode(MODE_QR) }
        tabHotspot = modeTab("热点连接") { switchMode(MODE_HOTSPOT) }
        seg.addView(tabQr, LinearLayout.LayoutParams(0, dp(40), 1f))
        seg.addView(tabHotspot, LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(4) })
        root.addView(seg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        // 小米 CarWith 的前置条件：手机侧要有蓝牙在线；车机端亿连本身不依赖蓝牙。
        root.addView(TextView(this).apply {
            text = "连接提示：小米 CarWith 需手机先连任意蓝牙设备（蓝牙耳机 / 音箱等均可），再选「扫码连接」；车机端亿连本身不依赖蓝牙。"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setLineSpacing(dp(2).toFloat(), 1f)
            background = HubChrome.rounded(Brand.Card, dp(10).toFloat(), Brand.Border)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        contentHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(contentHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        // 运行日志（默认收起，只显示最后一行；点击展开）
        val logCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = HubChrome.rounded(Brand.Card, dp(14).toFloat(), Brand.Border)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            setOnClickListener { toggleLogs() }
        }
        val logHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logHead.addView(TextView(this).apply {
            text = "运行日志"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        })
        tvLogPreview = TextView(this).apply {
            setTextColor(Brand.Sub)
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(8), 0)
        }
        logHead.addView(tvLogPreview, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tvLogToggle = TextView(this).apply {
            text = "展开 ▾"
            setTextColor(Brand.Accent)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        }
        logHead.addView(tvLogToggle)
        logCard.addView(logHead, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        logScroll = ScrollView(this).apply {
            background = HubChrome.rounded(Brand.SegmentBackground, dp(10).toFloat(), Brand.Border)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        tvLogs = TextView(this).apply {
            setTextColor(Brand.Text2)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logScroll.addView(tvLogs, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        logCard.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(132)).apply {
            topMargin = dp(8)
        })
        root.addView(logCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
            bottomMargin = dp(4)
        })

        scrollView = ScrollView(this).apply {
            setBackgroundColor(Brand.Bg)
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        wrapper.addView(scrollView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        castImage = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(0xFF000000.toInt())
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            isClickable = true
            setOnTouchListener { v, ev -> handleCastTouch(v, ev) }
        }
        wrapper.addView(castImage)

        castSurface = AspectSurfaceView(
            this,
            // 默认以车机屏幕为目标比例铺满（等比放大 + 居中裁剪），cfg videocrop=0 可改为完整显示留黑边
            fillToParent = cfgVal("videocrop", "1") != "0",
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            if (frameW > 0 && frameH > 0) setVideoSize(frameW, frameH)
            // 注意：SurfaceView 不能设置背景（否则盖在视频上导致全黑），黑底由 wrapper 提供
            visibility = if (castShown) View.VISIBLE else View.GONE
            isClickable = true
            setOnTouchListener { v, ev -> handleCastTouch(v, ev) }
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceReady = null
                    appendLog("[Carbit/VIDEO] SurfaceView surfaceCreated")
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    val fullH = fullScreenHeight()
                    appendLog("[Carbit/VIDEO] SurfaceView surfaceChanged ${width}x${height}")
                    // 投屏前界面还带着车机状态栏，SurfaceView 初始高度会少一截（实测 1440x676）。
                    // 必须等隐藏状态栏、布局铺满整屏（1440x720）后再把 Surface 交给 MediaCodec，
                    // 否则解码器按旧/变化中的 Surface 几何输出，底部会出现不刷新的花屏条带。
                    if (height >= fullH - 2) {
                        surfaceReady = holder.surface
                        videoDecoder?.setSurface(holder.surface)
                    } else {
                        appendLog("[Carbit/VIDEO] Surface 尚未铺满全屏（高 $height / 目标 $fullH），暂不启动解码")
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady = null
                    videoDecoder?.setSurface(null)
                }
            })
        }
        wrapper.addView(castSurface)

        if (castShown) {
            scrollView.visibility = View.GONE
            castImage.visibility = View.GONE
            castSurface.visibility = View.VISIBLE
        } else {
            scrollView.visibility = View.VISIBLE
            castSurface.visibility = View.GONE
        }
        if (settingsShown && !castShown) {
            for (i in contentStartIndex until root.childCount) {
                root.getChildAt(i).visibility = View.GONE
            }
            root.addView(easyConnSettingsCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) })
        }
        setContentView(wrapper)
        updateTabs()
        updateLogViews()
    }

    /** 亿连设置：频段偏好 + 公共设置入口 + 版本信息，风格与 Hub 设置页一致。 */
    private fun easyConnSettingsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = HubChrome.rounded(Brand.Card, dp(16).toFloat(), Brand.Border)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(this).apply {
            text = "亿连设置"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = "P2P 频段"
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Body
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(10), 0, 0)
        })
        val bandSeg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = HubChrome.rounded(Brand.SegmentBackground, dp(10).toFloat(), Brand.Border)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        bandSeg.addView(bandOption("2.4GHz 兼容", p2pBand != "5") { selectBand("24") },
            LinearLayout.LayoutParams(0, dp(38), 1f))
        bandSeg.addView(bandOption("5GHz 更快", p2pBand == "5") { selectBand("5") },
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { leftMargin = dp(4) })
        card.addView(bandSeg, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) })
        card.addView(TextView(this).apply {
            text = "公共设置（外置蓝牙、主题、版本信息）"
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Body
            typeface = Typeface.DEFAULT_BOLD
            background = HubChrome.rounded(Brand.SegmentBackground, dp(10).toFloat(), Brand.Border)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                HubNav.goHub(this@EasyConnActivity, HubSettings.COMMON)
            }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(14) })
        val version = try {
            val info = packageManager.getPackageInfo(packageName, 0)
            "${info.versionName}（构建号 ${info.versionCode}）"
        } catch (_: Throwable) {
            "未知"
        }
        card.addView(TextView(this).apply {
            text = "CarHub 合并版 · $version"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(10), 0, 0)
        })
        return card
    }

    private fun deviceCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = HubChrome.rounded(Brand.Card, dp(14).toFloat(), Brand.Border)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        card.addView(TextView(this).apply {
            text = "E"
            setTextColor(Brand.OnAccent)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = HubChrome.rounded(Brand.AccentStrong, dp(11).toFloat())
        }, LinearLayout.LayoutParams(dp(38), dp(38)))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        col.addView(TextView(this).apply {
            text = "设备名称"
            setTextColor(Brand.Sub)
            textSize = 11f
        })
        col.addView(TextView(this).apply {
            val name = EasyConnManager.readRealDeviceName(context)
            text = name
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.CardTitle
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(TextView(this).apply {
            text = "车机端"
            setTextColor(Brand.Accent)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
            background = HubChrome.rounded(Brand.Tint, dp(10).toFloat())
            setPadding(dp(10), dp(4), dp(10), dp(4))
        })
        return card
    }

    private fun modeTab(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = HubChrome.Type.Body
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun updateTabs() {
        if (!::tabQr.isInitialized) return
        styleTab(tabQr, mode == MODE_QR)
        styleTab(tabHotspot, mode == MODE_HOTSPOT)
    }

    private fun styleTab(tab: TextView, selected: Boolean) {
        tab.setTextColor(if (selected) Brand.OnAccent else Brand.Text2)
        tab.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tab.background = if (selected) HubChrome.rounded(Brand.AccentStrong, dp(10).toFloat()) else null
    }

    // ---------------------------------------------------------------- 页面内容

    private fun renderContent() {
        if (!::contentHost.isInitialized) return
        contentHost.removeAllViews()
        when (mode) {
            MODE_QR -> contentHost.addView(buildQrCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            else -> contentHost.addView(buildHotspotCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        updateTabs()
    }

    private fun cardBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = HubChrome.rounded(Brand.Card, dp(18).toFloat(), Brand.Border)
        setPadding(dp(20), dp(16), dp(20), dp(16))
    }

    private fun statusRow(text: String, color: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(View(this).apply {
            background = HubChrome.rounded(color, dp(5).toFloat())
        }, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(8) })
        row.addView(TextView(this).apply {
            this.text = text
            setTextColor(color)
            textSize = HubChrome.Type.CardTitle
            typeface = Typeface.DEFAULT_BOLD
        })
        return row
    }

    private fun stepRow(num: String, text: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        row.addView(TextView(this).apply {
            this.text = num
            setTextColor(Brand.Accent)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = HubChrome.rounded(Brand.Tint, dp(11).toFloat())
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(9) })
        row.addView(TextView(this).apply {
            this.text = text
            setTextColor(Brand.Text2)
            textSize = HubChrome.Type.Body
            setLineSpacing(dp(2).toFloat(), 1f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun pillButton(text: String, primary: Boolean = true, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        setTextColor(if (primary) Brand.OnAccent else Brand.ButtonText)
        textSize = HubChrome.Type.Body
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = if (primary) HubChrome.rounded(Brand.AccentStrong, dp(20).toFloat())
        else HubChrome.rounded(Brand.Button, dp(20).toFloat(), Brand.Border)
        setPadding(dp(18), dp(9), dp(18), dp(9))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun buttonRow(vararg buttons: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        buttons.forEachIndexed { i, b ->
            addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { if (i > 0) leftMargin = dp(10) })
        }
    }

    private fun warnBox(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Brand.Warn)
        textSize = HubChrome.Type.Body
        background = HubChrome.rounded(Brand.WarnBackground, dp(10).toFloat(), Brand.WarnBorder)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun valueBox(label: String, value: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = HubChrome.rounded(Brand.Input, dp(10).toFloat(), Brand.Border)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        addView(TextView(this@EasyConnActivity).apply {
            text = label
            setTextColor(Brand.Sub)
            textSize = 11f
        })
        addView(TextView(this@EasyConnActivity).apply {
            text = value
            setTextColor(Brand.Text)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextIsSelectable(true)
        })
    }

    private fun qrHolder(contentDescription: String, bmp: Bitmap?, placeholder: String): FrameLayout {
        val box = FrameLayout(this).apply {
            background = HubChrome.rounded(0xFFFFFFFF.toInt(), dp(16).toFloat())
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        if (bmp != null) {
            box.addView(ImageView(this).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.FIT_CENTER
                (drawable as? android.graphics.drawable.BitmapDrawable)?.paint?.isFilterBitmap = false
                this.contentDescription = contentDescription
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        } else {
            box.addView(TextView(this).apply {
                text = placeholder
                setTextColor(0xFF64748B.toInt())
                textSize = HubChrome.Type.Body
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }
        return box
    }

    private fun buildQrCard(): View {
        val card = cardBox()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }

        val qrSize = dp(236)
        val qr = qrHolder(
            contentDescription = "亿连 Wi-Fi 直连二维码",
            bmp = qrBmp,
            placeholder = if (p2pError != null) "无法生成二维码" else "正在生成二维码…",
        )
        row.addView(qr, LinearLayout.LayoutParams(qrSize, qrSize))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, 0, 0)
        }
        val statusColor = when {
            p2pError != null -> Brand.Warn
            p2pInfo != null -> Brand.Accent
            else -> Brand.Sub
        }
        col.addView(statusRow(p2pStatusText, statusColor))
        p2pError?.let {
            col.addView(warnBox(it), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) })
        }
        col.addView(stepRow("1", "手机先连任意蓝牙设备，打开 CarWith 或「亿连驾驶助手」"), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        col.addView(stepRow("2", "扫描左侧二维码（或让手机扫车机屏幕上的码）"))
        col.addView(stepRow("3", "手机自动连到车机 Wi-Fi 直连并开始投屏"))

        // Wi-Fi 直连频段选择
        val bandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        bandRow.addView(TextView(this).apply {
            text = "Wi-Fi 直连频段"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(10), 0)
        })
        val bandSeg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = HubChrome.rounded(Brand.SegmentBackground, dp(11).toFloat(), Brand.Border)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        bandSeg.addView(bandOption("2.4GHz 兼容", p2pBand != "5") { selectBand("24") },
            LinearLayout.LayoutParams(dp(132), dp(34)))
        bandSeg.addView(bandOption("5GHz 更快", p2pBand == "5") { selectBand("5") },
            LinearLayout.LayoutParams(dp(112), dp(34)).apply { leftMargin = dp(3) })
        bandRow.addView(bandSeg)
        col.addView(bandRow)

        val info = p2pInfo
        val detail = if (info != null) {
            val actual = if (info.freqMhz >= 5000) " · 实际 5GHz" else if (info.freqMhz > 0) " · 实际 2.4GHz" else ""
            "直连设备：${info.deviceName}$actual\n" +
                "直连网络：${info.ssid} · 车机 ${info.goIp} · 端口 $currentPort"
        } else {
            "会话端口 $currentPort 监听中，建组完成后显示直连设备名与地址"
        }
        col.addView(TextView(this).apply {
            text = detail
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val actualMismatch = info != null && info.freqMhz > 0 &&
            ((p2pBand == "5" && info.freqMhz < 5000) || (p2pBand != "5" && info.freqMhz >= 5000))
        if (actualMismatch) {
            col.addView(TextView(this).apply {
                text = "系统实际落在 ${bandLabel(info?.freqMhz ?: 0)}；如手机扫码无反应，请切到 2.4GHz 重试。"
                setTextColor(Brand.Warn)
                textSize = HubChrome.Type.Caption
                setPadding(0, dp(6), 0, 0)
            })
        }
        if (p2pError != null) {
            col.addView(buttonRow(pillButton("重新建立 Wi-Fi 直连", primary = true) {
                startP2pAsync(p2pBand, restart = true)
            }), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) })
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        card.addView(TextView(this).apply {
            text = "提示：2.4GHz 对小米 CarWith 兼容性最好；5GHz 干扰更少、速度更快，需手机支持 5GHz WLAN 直连。"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(10), 0, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun bandOption(label: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(if (selected) Brand.OnAccent else Brand.Text2)
        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        background = if (selected) HubChrome.rounded(Brand.AccentStrong, dp(8).toFloat()) else null
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun buildHotspotCard(): View {
        val card = cardBox()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sub = hotspotSubMode == 0
        val st = hotspotState
        val title = when {
            !sub -> "车机连接手机热点"
            st.active -> "车机热点已开启"
            st.starting -> "正在开启车机热点…"
            st.error != null -> "车机热点未开启"
            else -> "车机热点"
        }
        val titleColor = when {
            !sub -> Brand.Text
            st.active -> Brand.Positive
            st.starting -> Brand.Accent
            st.error != null -> Brand.Warn
            else -> Brand.Text
        }
        head.addView(statusRow(title, titleColor), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(this).apply {
            text = "热点 / 局域网发现 · 端口 $currentPort"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
        })
        card.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val subSeg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = HubChrome.rounded(Brand.SegmentBackground, dp(11).toFloat(), Brand.Border)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        subSeg.addView(subTab("车机开热点", sub) { selectHotspotSub(0) },
            LinearLayout.LayoutParams(0, dp(36), 1f))
        subSeg.addView(subTab("连手机热点", !sub) { selectHotspotSub(1) },
            LinearLayout.LayoutParams(0, dp(36), 1f).apply { leftMargin = dp(3) })
        card.addView(subSeg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        if (sub) buildCarHotspotBody(card) else buildPhoneHotspotBody(card)
        return card
    }

    private fun subTab(label: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = HubChrome.Type.Pill
        gravity = Gravity.CENTER
        setTextColor(if (selected) Brand.OnAccent else Brand.Text2)
        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        background = if (selected) HubChrome.rounded(Brand.AccentStrong, dp(8).toFloat()) else null
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun buildCarHotspotBody(card: LinearLayout) {
        val st = hotspotState
        if (st.active) {
            ensureHotspotQr(st)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            val qrSize = dp(236)
            row.addView(qrHolder(
                contentDescription = "亿连车机热点二维码",
                bmp = hotspotQrBmp,
                placeholder = "正在生成热点二维码…",
            ), LinearLayout.LayoutParams(qrSize, qrSize))

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), 0, 0, 0)
            }
            col.addView(TextView(this).apply {
                text = "手机扫左侧二维码可自动连接车机热点；也可以手动连接："
                setTextColor(Brand.Text)
                textSize = HubChrome.Type.Body
            })
            col.addView(valueBox("热点名称", st.ssid), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            col.addView(valueBox("热点密码", st.passphrase), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            col.addView(stepRow("1", "手机 Wi-Fi 连接热点，或直接扫左侧二维码"), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            col.addView(stepRow("2", "打开 CarWith / 亿连驾驶助手"))
            col.addView(stepRow("3", "同一热点下自动发现车机并开始投屏"))
            col.addView(TextView(this).apply {
                text = "车机热点地址：${st.ip} · 会话端口 $currentPort"
                setTextColor(Brand.Sub)
                textSize = HubChrome.Type.Caption
                setPadding(0, dp(6), 0, 0)
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
            card.addView(buttonRow(
                pillButton("关闭热点", primary = false) { stopHotspotFromUi() },
                pillButton("重新开启热点", primary = false) {
                    stopHotspotFromUi()
                    mainHandler.postDelayed({ startHotspotFromUi() }, 600L)
                },
            ), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) })
        } else if (st.starting) {
            card.addView(TextView(this).apply {
                text = "正在启动车机 SoftAP，请稍候…\n启动成功后这里会显示热点名称、密码和热点二维码。"
                setTextColor(Brand.Text2)
                textSize = HubChrome.Type.Body
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(0, dp(14), 0, 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else {
            st.error?.let {
                card.addView(warnBox(it), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) })
            }
            card.addView(stepRow("1", "车机自动开启热点，并显示热点名称 / 密码 / 二维码"), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            card.addView(stepRow("2", "手机连接车机热点（扫码或手动输入密码）"))
            card.addView(stepRow("3", "打开 CarWith / 亿连驾驶助手，同一热点自动发现车机并投屏"))
            card.addView(buttonRow(
                pillButton("开启车机热点", primary = true) { startHotspotFromUi() },
                pillButton("切到扫码连接", primary = false) { switchMode(MODE_QR) },
            ), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) })
        }
    }

    private fun buildPhoneHotspotBody(card: LinearLayout) {
        card.addView(stepRow("1", "点击下方「打开系统 Wi-Fi 设置」"), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        card.addView(stepRow("2", "把车机连接到手机开启的热点"))
        card.addView(stepRow("3", "手机打开 CarWith / 亿连驾驶助手，同一热点下自动发现车机并投屏"))
        card.addView(TextView(this).apply {
            text = "此模式不开启车机热点；车机与手机连接同一个手机热点即可。车机会话端口 $currentPort 与 mDNS 已就绪。"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(buttonRow(
            pillButton("打开系统 Wi-Fi 设置", primary = true) { openWifiSettings() },
            pillButton("重新广播车机", primary = false) {
                manager?.republishAdvertiser("manual")
                refreshLanDiscovery()
            },
        ), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) })
    }

    // ---------------------------------------------------------------- 热点 / 频段操作

    private fun startHotspotFromUi() {
        val mgr = manager
        if (mgr == null) {
            appendLog("[Carbit/HOTSPOT] 服务尚未启动，稍后再试")
            return
        }
        hotspotQrBmp = null
        hotspotQrKey = ""
        mgr.startHotspot()
    }

    private fun stopHotspotFromUi() {
        manager?.stopHotspot()
    }

    private fun selectHotspotSub(sub: Int) {
        if (hotspotSubMode == sub) return
        hotspotSubMode = sub
        hotspotQrBmp = null
        hotspotQrKey = ""
        renderContent()
        if (sub == 0) {
            startHotspotFromUi()
        } else {
            manager?.stopHotspot()
            refreshLanDiscovery()
        }
    }

    private fun openWifiSettings() {
        try {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (t: Throwable) {
            appendLog("[Carbit] 打开系统 Wi-Fi 设置失败：${t.message}")
            Toast.makeText(this, "无法打开系统 Wi-Fi 设置，请手动到设置里连接手机热点", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshLanDiscovery() {
        mainHandler.postDelayed({
            if (mode == MODE_HOTSPOT && hotspotSubMode == 1) {
                manager?.republishAdvertiser("phone-hotspot")
            }
        }, 700L)
        mainHandler.postDelayed({
            if (mode == MODE_HOTSPOT && hotspotSubMode == 1) {
                manager?.republishAdvertiser("phone-hotspot-late")
            }
        }, 2400L)
    }

    private fun ensureHotspotQr(st: HotspotState) {
        val mgr = manager ?: return
        if (!st.active || st.ssid.isBlank()) return
        val key = "${st.ssid}|${st.passphrase}|${st.ip}"
        if (key == hotspotQrKey) return
        hotspotQrKey = key
        val sn = mgr.carbitUuid()
        val payload = CarbitQr.hotspotPayload(
            HotspotCredentials(st.ssid, st.passphrase, st.ip),
            mgr.carbitHuname(),
            sn,
        )
        appendLog("[Carbit/HOTSPOT] 热点扫码连接：ssid=${st.ssid} ip=${st.ip} payload=$payload")
        val px = dp(236)
        Thread({
            val bmp = runCatching { CarbitQr.bitmap(payload, px) }.getOrNull()
            ui {
                if (hotspotQrKey == key) {
                    hotspotQrBmp = bmp
                    if (mode == MODE_HOTSPOT) renderContent()
                }
            }
        }, "EasyConnHotspotQr").start()
    }

    private fun selectBand(band: String) {
        if (castShown) {
            Toast.makeText(this, "投屏中不能切换频段，请先退出投屏", Toast.LENGTH_SHORT).show()
            return
        }
        if (band == p2pBand && p2pInfo != null && p2pError == null) return
        p2pBand = band
        CarHubPrefs.of(this, PREFS).edit().putString(KEY_BAND, band).apply()
        appendLog("[Carbit] 切换 Wi-Fi 直连频段 -> ${bandLabel(if (band == "5") 5745 else 2437)}")
        startP2pAsync(band, restart = true)
    }

    private fun bandLabel(freqMhz: Int): String = if (freqMhz >= 5000) "5GHz" else "2.4GHz"

    // ---------------------------------------------------------------- 权限

    private fun neededPermissions(): List<String> {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT <= 32) {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
            perms += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 31) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= 33) {
            perms += "android.permission.NEARBY_WIFI_DEVICES"
        }
        return perms
    }

    private fun ensurePermissionsThenStart() {
        val missing = neededPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERM)
        } else {
            startFlow()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            val denied = permissions.filterIndexed { i, _ -> grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
            if (denied.isNotEmpty()) {
                appendLog("[Carbit] 权限被拒：${denied.joinToString()}")
            }
            startFlow()
        }
    }

    // ---------------------------------------------------------------- 流程

    private fun startFlow() {
        if (flowStarted) return
        // 上一端（CarPlay / CarLink / HiCar）的无线栈还在交接收尾：主线程上不阻塞，延后几十毫秒重试，
        // 等它停稳再拉起亿连管理器（热点 / P2P / 蓝牙 SDP）；最多等 4 秒，超时照常启动。
        if (io.github.gcbond.openhc.common.WirelessResourceHub.isHandoffPending(
                io.github.gcbond.openhc.common.WirelessResourceHub.EASYCONN,
            )
        ) {
            val now = android.os.SystemClock.uptimeMillis()
            if (handoffWaitDeadline == 0L) handoffWaitDeadline = now + 4_000L
            if (now < handoffWaitDeadline) {
                if (!handoffRetryScheduled) {
                    handoffRetryScheduled = true
                    mainHandler.postDelayed({
                        handoffRetryScheduled = false
                        if (!isFinishing) startFlow()
                    }, 80L)
                }
                return
            }
        }
        handoffWaitDeadline = 0L
        flowStarted = true
        val player = com.carhub.easyconn.EasyConnAudioPlayer { appendLog(it) }
        audioPlayer = player
        val mgr = EasyConnManager(
            applicationContext,
            onJpeg = { frame -> onJpegFrame(frame) },
            onVideoPacket = { packet -> onVideoPacket(packet) },
            onLog = { appendLog(it) },
            onAudioStart = { json -> player.onStart(json) },
            onAudioData = { pcm -> player.onPcm(pcm) },
            onAudioStop = { player.onStop() },
            onHotspotState = { st -> onHotspotState(st) },
            onSessionEnd = { onCastSessionEnded() },
            onSessionStart = { onCastSessionStarted() },
        )
        manager = mgr
        // 公共无线协调器从另一端切过来时，通过这个回调真的停掉本页的管理器（热点 / P2P / 蓝牙 / 会话）。
        EasyConnManager.activeStop = { runCatching { mgr.stop() } }
        hotspotState = mgr.hotspotState
        startDecodeThread()
        Thread({
            val port = mgr.startCore()
            if (port <= 0) {
                ui {
                    p2pError = "亿连服务启动失败（端口 10930/10940-10980 全被占用）"
                    p2pStatusText = "服务启动失败"
                    currentPort = 10930
                    renderContent()
                }
                return@Thread
            }
            currentPort = port
            if (mode == MODE_HOTSPOT) {
                if (hotspotSubMode == 0) {
                    ui { startHotspotFromUi() }
                } else {
                    ui { refreshLanDiscovery() }
                }
                return@Thread
            }
            ui {
                p2pStatusText = "正在建立 Wi-Fi Direct（${bandLabel(if (p2pBand == "5") 5745 else 2437)}）…"
                renderContent()
                startP2pAsync(p2pBand, restart = false)
            }
        }, "EasyConnStart").start()
    }

    private fun switchMode(newMode: String) {
        if (mode == newMode) return
        if (castShown) {
            Toast.makeText(this, "投屏中不能切换连接方式，请先退出投屏", Toast.LENGTH_SHORT).show()
            return
        }
        mode = newMode
        renderContent()
        if (newMode == MODE_QR) {
            enterQrMode()
        } else {
            enterHotspotMode()
        }
    }

    private fun enterQrMode() {
        val mgr = manager ?: return
        // 热点和 P2P 互斥：先停热点再建 GO
        if (hotspotState.active || hotspotState.starting) {
            Thread({ runCatching { mgr.stopHotspot() } }, "EasyConnStopHotspot").start()
        }
        hotspotQrBmp = null
        hotspotQrKey = ""
        p2pInfo = null
        qrBmp = null
        p2pError = null
        p2pStatusText = "正在建立 Wi-Fi Direct（${bandLabel(if (p2pBand == "5") 5745 else 2437)}）…"
        renderContent()
        startP2pAsync(p2pBand, restart = true)
    }

    private fun enterHotspotMode() {
        val mgr = manager ?: return
        p2pGen++
        p2pInfo = null
        qrBmp = null
        p2pError = null
        renderContent()
        if (hotspotSubMode == 0) {
            startHotspotFromUi()
        } else {
            Thread({
                runCatching { mgr.stopP2p() }
                runCatching { mgr.stopHotspot() }
                ui { refreshLanDiscovery() }
            }, "EasyConnHotspotPrep").start()
        }
    }

    private fun startP2pAsync(band: String, restart: Boolean) {
        val mgr = manager ?: return
        val gen = ++p2pGen
        p2pInfo = null
        qrBmp = null
        p2pError = null
        p2pStatusText = "正在建立 Wi-Fi Direct（${bandLabel(if (band == "5") 5745 else 2437)}）…"
        renderContent()
        Thread({
            if (restart) {
                runCatching { mgr.stopP2p() }
                runCatching { Thread.sleep(700) }
            }
            val info = mgr.ensureP2pForQr(band)
            if (gen != p2pGen) return@Thread
            if (info == null || info.ssid.isBlank()) {
                ui {
                    if (gen == p2pGen) {
                        p2pError = "Wi-Fi Direct 建组失败：请确认已授予「附近的设备 / 位置」权限并打开 Wi-Fi"
                        p2pStatusText = "Wi-Fi 直连未建立"
                        renderContent()
                    }
                }
                return@Thread
            }
            // sn/huid 必须是车机的稳定值：手机端扫完码会把它们和车机 clientInfo 的
            // uuid/licenseId 做 equalsIgnoreCase 比对，随机 sn 一定对不上。
            val sn = mgr.carbitUuid()
            val huid = mgr.carbitHuid()
            val c = runCatching { CarbitSessionServer.readCfg(applicationContext) }.getOrDefault(emptyMap())
            val action = c["qraction"]?.lastOrNull()?.trim()?.toIntOrNull() ?: CarbitQr.ACTION_WIFI_P2P
            val qrtag = c["qrqrtag"]?.lastOrNull()?.trim().orEmpty()
            val payload = CarbitQr.p2pPayload(info.deviceName, info.goIp, sn, huid, action, qrtag)
            val px = dp(236)
            val bmp = runCatching { CarbitQr.bitmap(payload, px) }.getOrNull()
            val actualBand = if (info.freqMhz >= 5000) "5GHz" else if (info.freqMhz > 0) "2.4GHz"
            else if (band == "5") "5GHz" else "2.4GHz"
            appendLog(
                "[Carbit] P2P 扫码连接：band=$actualBand freq=${info.freqMhz} sn=$sn huid=$huid " +
                    "name=${info.deviceName} ssid=${info.ssid} ip=${info.goIp} port=${mgr.carbitPort()} payload=$payload"
            )
            ui {
                if (gen != p2pGen) return@ui
                p2pInfo = info
                qrBmp = bmp
                p2pError = null
                p2pStatusText = "等待手机扫码连接…（$actualBand）"
                renderContent()
            }
        }, "EasyConnP2p").start()
    }

    /** Activity 是否已在收尾：isDestroyed 是 API 17 才有的，安卓 4.1/4.2 直接调会 NoSuchMethodError。 */
    private fun activityGone(): Boolean =
        isFinishing || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed)

    private fun onCastSessionStarted() {
        mainHandler.removeCallbacks(returnToQrRunnable)
        // 新一轮会话：重置 P2P 客户端观察状态并启动轮询（投屏中每 2s 查一次）
        p2pPollGen++
        p2pSeenClient = false
        p2pMissingCount = 0
        mainHandler.removeCallbacks(p2pClientWatch)
        appendLog("[Carbit] 手机已发起新会话，取消回扫码延时")
    }

    private fun onCastSessionEnded() {
        ui {
            if (activityGone()) return@ui
            if (!castShown && !castSurfaceShown) return@ui
            mainHandler.removeCallbacks(returnToQrRunnable)
            mainHandler.postDelayed(returnToQrRunnable, 1200L)
        }
    }

    /** 断开后恢复到亿连扫码页：清掉投屏 Surface / 解码器 / 音频，重建二维码并等待下次扫码 */
    private fun recoverToQrPage() {
        if (activityGone()) return
        if (!castShown && !castSurfaceShown) return
        appendLog("[Carbit] 断开连接，自动恢复到扫码界面")
        p2pPollGen++
        mainHandler.removeCallbacks(p2pClientWatch)
        p2pSeenClient = false
        p2pMissingCount = 0
        castShown = false
        castSurfaceShown = false
        frameW = 0
        frameH = 0
        latestJpeg.set(null)
        runCatching { videoDecoder?.setSurface(null) }
        runCatching { videoDecoder?.release() }
        videoDecoder = null
        surfaceReady = null
        runCatching { audioPlayer?.onStop() }
        mainHandler.removeCallbacks(pendingSingleDown)
        multiTouchActive = false
        singleDownSent = false
        ptrSlot0Id = -1
        ptrSlot1Id = -1
        if (::scrollView.isInitialized) scrollView.visibility = View.VISIBLE
        if (::castImage.isInitialized) {
            castImage.setImageDrawable(null)
            castImage.visibility = View.GONE
        }
        if (::castSurface.isInitialized) castSurface.visibility = View.GONE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        mode = MODE_QR
        // 不主动拆掉仍然存活的 GO 组：CarWith 可能延迟自动重连；同时 ensureP2pForQr 会重新公告 mDNS 并给出二维码
        startP2pAsync(p2pBand, restart = false)
    }

    private fun onHotspotState(st: HotspotState) {
        hotspotState = st
        if (st.active) ensureHotspotQr(st) else {
            hotspotQrBmp = null
            hotspotQrKey = ""
        }
        ui { if (mode == MODE_HOTSPOT) renderContent() }
    }

    /** 10920 DataSocket 读线程回调：只保存最新一帧并唤醒解码线程，立即返回继续读 socket */
    private fun onJpegFrame(frame: ByteArray) {
        latestJpeg.set(frame)
        synchronized(decodeLock) { decodeLock.notifyAll() }
    }

    /** H.264 包回调（10920 读线程）：创建硬解器并喂包；Surface 未就绪时解码器内部先排队 */
    private fun onVideoPacket(packet: ByteArray) {
        if (!castSurfaceShown) {
            ui {
                if (!castSurfaceShown) {
                    castSurfaceShown = true
                    castShown = true
                    startP2pClientWatch()
                    castSurface.visibility = View.VISIBLE
                    castImage.visibility = View.GONE
                    if (::scrollView.isInitialized) scrollView.visibility = View.GONE
                    hideCastSystemUi()
                    appendLog("[Carbit/VIDEO] 收到 H.264 视频包，切到硬解投屏")
                }
            }
        }
        var dec = videoDecoder
        if (dec == null) {
            synchronized(this) {
                dec = videoDecoder
                if (dec == null) {
                    val created = EasyConnVideoDecoder(
                        onFrameSize = { w, h ->
                            frameW = w; frameH = h
                            manager?.updateMirrorSize(w, h)
                            ui {
                                if (::castSurface.isInitialized) castSurface.setVideoSize(w, h)
                            }
                        },
                        onFirstFrame = {
                            ui {
                                hideCastSystemUi()
                                appendLog("[Carbit/VIDEO] H.264 首帧上屏 ${frameW}x${frameH}")
                            }
                        },
                        log = { appendLog(it) },
                    )
                    videoDecoder = created
                    surfaceReady?.let { created.setSurface(it) }
                    dec = created
                }
            }
        }
        dec?.feed(packet)
    }

    /** 独立解码线程：永远解最新一帧，间隔 ≥25ms（约 40fps 上限），不阻塞 10920 读取 */
    private fun startDecodeThread() {
        if (decodeThread != null) return
        decodeThread = Thread({
            while (decodeRunning) {
                var frame = latestJpeg.getAndSet(null)
                if (frame == null) {
                    synchronized(decodeLock) {
                        if (latestJpeg.get() == null) {
                            runCatching { decodeLock.wait(200) }
                        }
                    }
                    frame = latestJpeg.getAndSet(null) ?: continue
                }
                val bmp = runCatching { BitmapFactory.decodeByteArray(frame, 0, frame.size) }.getOrNull() ?: continue
                frameW = bmp.width
                frameH = bmp.height

                ui {
                    if (!::castImage.isInitialized) return@ui
                    if (!castShown) {
                        castShown = true
                        startP2pClientWatch()
                        if (::scrollView.isInitialized) scrollView.visibility = View.GONE
                        hideCastSystemUi()
                        appendLog("[Carbit/DATA] 首帧已解码 ${bmp.width}x${bmp.height}，切到投屏画面")
                    }
                    castSurface.visibility = View.GONE
                    castImage.setImageBitmap(bmp)
                    castImage.visibility = View.VISIBLE
                }
            }
        }, "EasyConnDecode").also { it.isDaemon = true; it.start() }
    }

    /**
     * 触摸坐标映射：真亿连车机发的 RV SCREEN_TOUCH 是「车机整屏物理像素」（不是 1376x848 编码帧像素）。
     * 手机 CarWith 用 ReqConfigCapture/MIRROR_START 的车机屏幕尺寸(如 2880x1800)算 outRvScaleRatio，
     * 再把触摸坐标乘以 该比例 映射到手机虚拟屏。若这里传编码帧坐标，等于被二次缩小约 0.48 倍，
     * 结果点击落到左上角错误位置，左侧 dock 和靠近左侧的滑动全部失效。
     * 所以直接返回车机屏幕物理坐标（支持多指：用 raw 偏移换算每个触点），由服务端按车机屏幕尺寸 clamp。
     */
    private fun mapTouchPoint(v: View, ev: MotionEvent, index: Int): Pair<Int, Int> {
        if (frameW <= 0 || frameH <= 0) return 0 to 0
        val offsetX = ev.rawX - ev.getX(0)
        val offsetY = ev.rawY - ev.getY(0)
        val rx = (ev.getX(index) + offsetX).toInt()
        val ry = (ev.getY(index) + offsetY).toInt()
        return rx to ry
    }

    /**
     * 单指走 RV SCREEN_TOUCH(0x30040)（已验证可用）；检测到第二根手指时切到 CTRL ReqScreenEvent(0x0020)
     * 的 slot 0/1 双指协议（手机端 ReverseControlEventInput.n() 才支持多指），全部手指抬起后恢复单指。
     */
    private fun handleCastTouch(v: View, ev: MotionEvent): Boolean {
        if (frameW <= 0 || frameH <= 0) return true
        val vw = v.width.toFloat(); val vh = v.height.toFloat()
        if (vw <= 0f || vh <= 0f) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mainHandler.removeCallbacks(pendingSingleDown)
                multiTouchActive = false
                singleDownSent = false
                ptrSlot0Id = ev.getPointerId(0)
                ptrSlot1Id = -1
                val p = mapTouchPoint(v, ev, 0)
                slot0X = p.first; slot0Y = p.second
                mainHandler.postDelayed(pendingSingleDown, 90L)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!multiTouchActive && ev.pointerCount >= 2) {
                    mainHandler.removeCallbacks(pendingSingleDown)
                    val newIdx = ev.actionIndex
                    val oldIdx = if (newIdx == 0) 1 else 0
                    val newId = ev.getPointerId(newIdx)
                    val oldId = ev.getPointerId(oldIdx)
                    // 只有已经发出过 RV 单指 DOWN 才需要 CANCEL 结束它；双指在 90ms 内按下则完全不走 RV
                    if (singleDownSent) {
                        sendTouch(1, slot0X, slot0Y, "CANCEL_SINGLE")
                        singleDownSent = false
                    }
                    val p0 = mapTouchPoint(v, ev, oldIdx)
                    val p1 = mapTouchPoint(v, ev, newIdx)
                    ptrSlot0Id = oldId
                    ptrSlot1Id = newId
                    slot0X = p0.first; slot0Y = p0.second
                    slot1X = p1.first; slot1Y = p1.second
                    multiTouchActive = true
                    sendCtrlTouch(2, slot0X, slot0Y, 0, "DOWN0")
                    sendCtrlTouch(2, slot1X, slot1Y, 1, "DOWN1")
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val now = android.os.SystemClock.elapsedRealtime()
                if (!multiTouchActive && !singleDownSent) {
                    // 单指已移动但 90ms 定时未到：立刻补发 DOWN，再按正常 MOVE 处理
                    mainHandler.removeCallbacks(pendingSingleDown)
                    val p = mapTouchPoint(v, ev, 0)
                    slot0X = p.first; slot0Y = p.second
                    singleDownSent = true
                    sendTouch(2, slot0X, slot0Y, "DOWN")
                }
                if (now - lastMoveSentAt < 16L) return true
                lastMoveSentAt = now
                if (multiTouchActive) {
                    for (i in 0 until ev.pointerCount) {
                        val id = ev.getPointerId(i)
                        val p = mapTouchPoint(v, ev, i)
                        when (id) {
                            ptrSlot0Id -> if (p.first != slot0X || p.second != slot0Y) {
                                slot0X = p.first; slot0Y = p.second
                                sendCtrlTouch(3, slot0X, slot0Y, 0, "MOVE0")
                            }
                            ptrSlot1Id -> if (p.first != slot1X || p.second != slot1Y) {
                                slot1X = p.first; slot1Y = p.second
                                sendCtrlTouch(3, slot1X, slot1Y, 1, "MOVE1")
                            }
                        }
                    }
                } else {
                    val idx = ev.findPointerIndex(ptrSlot0Id).let { if (it < 0) 0 else it }
                    val p = mapTouchPoint(v, ev, idx)
                    slot0X = p.first; slot0Y = p.second
                    sendTouch(3, p.first, p.second, "MOVE")
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (multiTouchActive) {
                    val idx = ev.actionIndex
                    val id = ev.getPointerId(idx)
                    val p = mapTouchPoint(v, ev, idx)
                    when (id) {
                        ptrSlot0Id -> {
                            sendCtrlTouch(1, p.first, p.second, 0, "UP0")
                            ptrSlot0Id = -1
                        }
                        ptrSlot1Id -> {
                            sendCtrlTouch(1, p.first, p.second, 1, "UP1")
                            ptrSlot1Id = -1
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(pendingSingleDown)
                if (multiTouchActive) {
                    val p = mapTouchPoint(v, ev, 0)
                    if (ptrSlot0Id != -1) {
                        sendCtrlTouch(1, p.first, p.second, 0, "UP0")
                        ptrSlot0Id = -1
                    }
                    if (ptrSlot1Id != -1) {
                        sendCtrlTouch(1, slot1X, slot1Y, 1, "UP1")
                        ptrSlot1Id = -1
                    }
                    multiTouchActive = false
                    singleDownSent = false
                } else {
                    val p = mapTouchPoint(v, ev, 0)
                    if (!singleDownSent) {
                        // 极短点击：先补 DOWN 再 UP
                        sendTouch(2, slot0X, slot0Y, "DOWN")
                        singleDownSent = false
                    }
                    sendTouch(1, p.first, p.second, "UP")
                    singleDownSent = false
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(pendingSingleDown)
                if (multiTouchActive) {
                    if (ptrSlot0Id != -1) sendCtrlTouch(1, slot0X, slot0Y, 0, "UP0")
                    if (ptrSlot1Id != -1) sendCtrlTouch(1, slot1X, slot1Y, 1, "UP1")
                    ptrSlot0Id = -1; ptrSlot1Id = -1
                    multiTouchActive = false
                    singleDownSent = false
                } else if (singleDownSent) {
                    sendTouch(1, slot0X, slot0Y, "CANCEL")
                    singleDownSent = false
                }
            }
        }
        return true
    }

    private fun sendTouch(action: Int, x: Int, y: Int, tag: String) {
        val mgr = manager ?: return
        val ok = mgr.sendTouch(action, x, y)
        touchLogCount++
        if (touchLogCount <= 8 || tag != "MOVE" && touchLogCount % 15 == 0) {
            appendLog("[Carbit/RV] 触摸 $tag (${x},${y}) action=$action ok=$ok #$touchLogCount")
        }
    }

    private fun sendCtrlTouch(action: Int, x: Int, y: Int, slot: Int, tag: String) {
        val mgr = manager ?: return
        val ok = mgr.sendCtrlTouch(action, x, y, slot)
        val wireEventType = action
        ctrlTouchLogCount++
        if (ctrlTouchLogCount <= 16 || (tag != "MOVE0" && tag != "MOVE1")) {
            appendLog("[Carbit/CTRL] 多指触摸 $tag slot=$slot (${x},${y}) eventType=$wireEventType ok=$ok #$ctrlTouchLogCount")
        }
    }

    /** 当前横屏方向下的物理屏幕高度（不含状态栏/导航栏影响），用于判断 SurfaceView 是否已全屏 */
    private fun fullScreenHeight(): Int {
        val dm = resources.displayMetrics
        val landscape = dm.widthPixels > dm.heightPixels
        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val p = android.graphics.Point()
            val d = wm?.defaultDisplay
            if (d != null) {
                if (android.os.Build.VERSION.SDK_INT >= 17) d.getRealSize(p) else d.getSize(p)
                if (p.x > 0 && p.y > 0) return if (landscape) minOf(p.x, p.y) else maxOf(p.x, p.y)
            }
        }
        return if (landscape) minOf(dm.widthPixels, dm.heightPixels) else maxOf(dm.widthPixels, dm.heightPixels)
    }

    private fun cfgVal(key: String, def: String): String =
        runCatching { CarbitSessionServer.readCfg(applicationContext)[key]?.lastOrNull()?.trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: def

    /** 投屏时隐藏车机状态栏，让视频按整块车机屏幕等比适配，避免状态栏挤压画面 */
    private fun hideCastSystemUi() {
        runCatching {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    private fun ui(block: () -> Unit) = mainHandler.post { runCatching(block) }

    // ---------------------------------------------------------------- 日志

    private fun toggleLogs() {
        logsExpanded = !logsExpanded
        updateLogViews()
        renderLogs()
    }

    private fun updateLogViews() {
        if (!::tvLogToggle.isInitialized) return
        tvLogToggle.text = if (logsExpanded) "收起 ▴" else "展开 ▾"
        if (::logScroll.isInitialized) logScroll.visibility = if (logsExpanded) View.VISIBLE else View.GONE
    }

    private fun appendLog(raw: String) {
        if (CarHubLog.enabled) CarHubLog.i(CarHubLog.Endpoint.EasyConn, TAG, raw)
        val line = "${CarHubLog.timestamp()}  $raw"
        synchronized(logs) {
            if (logs.size >= 150) logs.removeFirst()
            logs.addLast(line)
        }
        scheduleLogRender()
    }

    /** 日志刷新合并到主线程一帧一次，避免协议线程高频写日志时反复重设 150 行 TextView。 */
    private fun scheduleLogRender() {
        if (!logRenderScheduled.compareAndSet(false, true)) return
        mainHandler.post {
            logRenderScheduled.set(false)
            renderLogs()
        }
    }

    private fun renderLogs() {
        if (!::tvLogs.isInitialized) return
        // 折叠时只更新标题行预览，不重排整块日志（展开才做全量 setText 和滚动）。
        val last: String
        val full: String?
        if (logsExpanded) {
            synchronized(logs) {
                last = logs.lastOrNull() ?: ""
                full = logs.joinToString("\n")
            }
        } else {
            last = synchronized(logs) { logs.lastOrNull() ?: "" }
            full = null
        }
        if (::tvLogPreview.isInitialized) tvLogPreview.text = last
        if (full != null) tvLogs.text = full
        updateLogViews()
        if (logsExpanded && ::logScroll.isInitialized) {
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
