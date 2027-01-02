package com.lynkco.carlink.carlink
import io.github.gcbond.openhc.common.CarHubPrefs

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.lynkco.carlink.cluster.ClusterMapController
import com.lynkco.carlink.config.CarLinkPrefs
import com.lynkco.carlink.config.ClusterMapMode
import com.lynkco.carlink.config.VivoDesktopMode
import com.lynkco.carlink.config.WirelessMode
import com.lynkco.carlink.diagnostics.DiagnosticLogger
import com.lynkco.carlink.ipc.FusionAppsProvider
import com.lynkco.carlink.protocol.BleDiscoveryServer
import com.lynkco.carlink.protocol.IccoaAudioPlayer
import com.lynkco.carlink.protocol.IccoaCrypto
import com.lynkco.carlink.protocol.IccoaProto
import com.lynkco.carlink.protocol.IccoaSessionServer
import com.lynkco.carlink.protocol.ReconnectBackoff
import com.lynkco.carlink.protocol.UibcInputClient
import com.lynkco.carlink.protocol.VendorCompatPolicy
import com.lynkco.carlink.protocol.PhoneVendor
import com.lynkco.carlink.protocol.WfdStreamSink
import com.lynkco.carlink.protocol.Wifi24gTransport
import java.security.KeyPair
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 100% pure Kotlin ICCOA 2.0 / 3.0 CarLink manager (zero closed-source dex/.so).
 *
 * Dual-stream architecture for Lynk&Co 820A:
 * - Primary stream   (RTSP 7236 / RTP 15550) -> Center display SurfaceView (always active)
 * - Secondary stream (RTSP 7246 / RTP 15560) -> Cluster map Presentation SurfaceView (dedicated map app)
 */
class CarLinkManager(
    private val context: Context,
    private val prefs: CarLinkPrefs,
) {
    interface Listener {
        fun onStateChanged(state: CarLinkState)
        fun onLogAppended(line: String)
        fun onSessionReadyForProjection()
        fun onFusionAppsUpdated(apps: List<IccoaProto.PhoneAppInfo>) {}
    }

    @Volatile
    var fusionApps: List<IccoaProto.PhoneAppInfo> = emptyList()
        private set

    fun launchFusionAppOnMain(app: IccoaProto.PhoneAppInfo) {
        invokeFusionApp(app)
    }

    var clusterController: ClusterMapController? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    /** 上一端交接收尾时，ensureStarted 的延后重试标记与等待上限。 */
    private var handoffRetryScheduled = false
    private var handoffWaitDeadline = 0L
    private val stateLock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val logBuffer = ArrayDeque<String>(MAX_LOG_LINES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val emptyMedia = EmptyMediaHelper(context)
    private val wifi24g = Wifi24gTransport(context) { appendLog(it) }
    private val uibcClient = UibcInputClient { appendLog(it) }

    // 亿连（EasyConn / CarbitLink）已拆成独立模块 :easyconn 的并列入口，CarLink 不再承载它。

    // Dual independent WFD/RTSP + MediaCodec sinks
    private val primarySink: WfdStreamSink = WfdStreamSink(
        channelId = 1,
        rtspPort = IccoaProto.Ports.RTSP_PRIMARY,
        rtpPort = IccoaProto.Ports.RTP_PRIMARY,
        displayDpi = 240,
        fusionSupportedProvider = {
            !sessionServer.sessionCompat1x &&
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0
        },
        useTcpRtpProvider = {
            if (prefs.forceUdpRtp) {
                false
            } else {
                shouldUseTcpRtp(
                    manufacturer = bleServer.lastPhoneManufacturer,
                    model = bleServer.lastPhoneModel,
                    productName = sessionServer.lastAuthProductName,
                )
            }
        },
        primaryFpsProvider = { prefs.fps },
        dumpDirProvider = { context.getExternalFilesDir(null) },
        onLog = { appendLog(it) },
        onStreamState = { active ->
            if (active) {
                emptyMedia.startSilentHold()
                // Connect UIBC AFTER WFD M7 PLAY so we bind to the active session's fresh UibcServer(4321)
                val phoneIp = state.peerDeviceId
                if (phoneIp.isNotEmpty()) {
                    uibcClient.connect(phoneIp)
                }
                // Match UCarAdapter.startCast() -> sendGotoForeground(true) so phones that skip
                // GetUCarConfigRequest (e.g. Xiaomi 17 Pro CarWith) wake their virtual display encoder
                sessionServer.sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
                updateState { copy(phase = LinkPhase.CASTING, statusDetail = "主屏 7236/15550 投屏中") }
            }
        },
        onVideoSizeChanged = { vw, vh ->
            if (vw > 0 && vh > 0) {
                decodedVideoW = vw
                decodedVideoH = vh
                if (!vivoDualSwapActive) {
                    updateState { copy(centerVideoW = vw, centerVideoH = vh) }
                }
            }
        },
        onAudioFrame = { audioBytes ->
            sessionServer.feedExternalAudio(IccoaAudioPlayer.STREAM_CAST_MUSIC, audioBytes)
        },
    )

    private val clusterSink: WfdStreamSink = WfdStreamSink(
        channelId = 2,
        rtspPort = IccoaProto.Ports.RTSP_SECONDARY_CLUSTER,
        rtpPort = IccoaProto.Ports.RTP_SECONDARY_CLUSTER,
        displayDpi = 160, // Lower DPI -> wider landscape map FOV on cluster; 240 when swapped to Center Jovi desktop
        displayDpiProvider = { if (vivoDualSwapActive) 240 else 160 },
        lowBandwidthClusterProvider = { !vivoDualSwapActive },
        primaryFpsProvider = { prefs.fps },
        onLog = { appendLog(it) },
        onStreamState = { active ->
            if (active) {
                if (vivoDualSwapActive) {
                    updateState { copy(phase = LinkPhase.CASTING, videoTarget = VideoTarget.CENTER, statusDetail = "方案 2：中控 Jovi 车载桌面(7246) + 仪表导航卡") }
                    // Invoke vivo智能车载 (id=12) onto ch=7246 AFTER RTSP M7 PLAY completes
                    mainHandler.postDelayed({
                        if (!sessionActive || !vivoDualSwapActive) return@postDelayed
                        launchCarLauncherOnSecondary("scheme 2 stream ready")
                    }, 350L)
                } else {
                    val clusterActive = clusterController?.isProjectionActive() == true || state.navi.navigating
                    if (clusterActive) {
                        updateState { copy(videoTarget = VideoTarget.CLUSTER, statusDetail = "方案 3：融合应用桌面(7236) + 仪表独立高德(7246)") }
                        // Invoke AMap onto ch=7246 AFTER RTSP M7 PLAY completes so vivo's 2nd VirtualDisplay is ready
                        mainHandler.postDelayed({
                            if (!sessionActive || vivoDualSwapActive) return@postDelayed
                            if (clusterController?.isProjectionActive() != true && !state.navi.navigating) {
                                return@postDelayed
                            }
                            launchMapOnChannel(
                                app = discoveredMapApp,
                                width = 1280,
                                height = 480,
                                targetCh = activeSecondaryPort,
                                reason = "cluster sink ready",
                                guard = {
                                    !vivoDualSwapActive &&
                                        (clusterController?.isProjectionActive() == true || state.navi.navigating)
                                },
                            )
                        }, 400L)
                    } else {
                        updateState { copy(videoTarget = VideoTarget.CENTER, statusDetail = "方案 3：融合应用桌面(7236)") }
                    }
                }
            }
        },
        onVideoSizeChanged = { vw, vh ->
            if (vw > 0 && vh > 0) {
                if (vivoDualSwapActive) {
                    decodedVideoW = vw
                    decodedVideoH = vh
                    updateState { copy(centerVideoW = vw, centerVideoH = vh, centerVideoRotation = 0) }
                } else {
                    decodedSecondaryW = vw
                    decodedSecondaryH = vh
                    clusterController?.onClusterVideoRendering(vw, vh)
                }
            }
        },
        onAudioFrame = { audioBytes ->
            sessionServer.feedExternalAudio(IccoaAudioPlayer.STREAM_CAST_MUSIC, audioBytes)
        },
    )

    private val bleServer: com.lynkco.carlink.protocol.BleDiscovery =
        com.lynkco.carlink.protocol.BleDiscoveryRouter(
            // 公共设置里那个「使用外置蓝牙」开关是唯一写入点（HyCar/CarPlay 也用同一份）。
            useDongle = { io.github.gcbond.openhc.common.BluetoothPrefs.external(context) },
            system = {
                BleDiscoveryServer(
                    context = context,
                    onLog = { appendLog(it) },
                    onPinGenerated = { pin -> onBlePinGenerated(pin) },
                    onPhoneBleConnected = { mac -> onPhoneBleConnected(mac) },
                    wifiInfoProvider = { mfg -> bleWifiInfo(mfg) },
                    carNameProvider = { prefs.carName },
                    // Scheme B (verified against vivo Jovi InCar classes5.dex): always advertise ver=1.5 / 17B
                    // so both 1.x phones (Xiaomi/OPPO) and 2.0 phones (vivo) discover immediately, then
                    // auto-negotiate 2.0 dual-stream vs 1.x single-stream in AUTH_REQUEST by phoneModes.
                    protocolCompat10Provider = { true },
                )
            },
            dongle = {
                com.lynkco.carlink.protocol.DongleBleDiscovery(
                    context = context,
                    onLog = { appendLog(it) },
                    onPinGenerated = { pin -> onBlePinGenerated(pin) },
                    onPhoneBleConnected = { mac -> onPhoneBleConnected(mac) },
                    wifiInfoProvider = { mfg -> bleWifiInfo(mfg) },
                    carNameProvider = { prefs.carName },
                    protocolCompat10Provider = { true },
                )
            },
            // Android 4.1–4.4 的系统蓝牙没有 BLE 广播，走经典蓝牙 RFCOMM（同 HiCar 的做法）。
            classic = {
                com.lynkco.carlink.protocol.ClassicBtDiscovery(
                    context = context,
                    onLog = { appendLog(it) },
                    onPinGenerated = { pin -> onBlePinGenerated(pin) },
                    onPhoneBleConnected = { mac -> onPhoneBleConnected(mac) },
                    wifiInfoProvider = { mfg -> bleWifiInfo(mfg) },
                    carNameProvider = { prefs.carName },
                )
            },
        )

    /** 配对码变了：刷新界面状态。 */
    private fun onBlePinGenerated(pin: String) {
        updateState {
            copy(
                phase = if (sessionActive) phase else LinkPhase.ADVERTISING,
                pinCode = pin,
                deviceName = prefs.carName,
                statusDetail = "ICCOA 2.0 广播就绪，手机确认配对码 $pin",
            )
        }
        FusionAppsProvider.notifyUpdated(context, connected = sessionActive, appCount = fusionApps.size)
    }

    /** 手机 BLE 握手成功（两条通道共用）。 */
    private fun onPhoneBleConnected(mac: String) {
        updateState { copy(phase = LinkPhase.CONNECTING, statusDetail = "BLE 握手成功 ($mac)，等待 ${currentBandLabel()} 接入") }
    }

    /** 回给手机的 Wi-Fi 信息：先确保热点真的建好了，再把 SSID/口令发出去。 */
    private fun bleWifiInfo(mfg: String): org.json.JSONObject {
        wifi24g.ensureTransportReady(prefs.carName, prefs.wirelessMode, prefs.wifi24gChannel)
        return wifi24g.buildBleConnectionJson(prefs.carName, mfg)
    }

    private lateinit var sessionServer: IccoaSessionServer

    init {
        sessionServer = IccoaSessionServer(
        carCertBytesProvider = { readCcdBytes() },
        carConfigProvider = { buildCarConfigSpec() },
        pinProvider = {
            if (bleServer.lastReconnectZeroPin) {
                loadLastPairedPin() ?: "000000"
            } else {
                bleServer.currentPin
            }
        },
        protocolCompat10Provider = { prefs.protocolCompat10 },
        hasPairedPhoneProvider = { loadLastPairedPin() != null },
        authKeyPair = loadOrCreateAuthKeyPair(),
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager,
        vendorProvider = { phoneVendor() },
        onLog = { appendLog(it) },
        onAuthenticated = { phoneIp ->
            sessionActive = true
            naviInfoSeenInSession = false
            if (!bleServer.lastReconnectZeroPin) {
                saveLastPairedPin(bleServer.currentPin)
            }
            bleServer.pauseForActiveSession()
            reconnectFailureStreak = ReconnectBackoff.resetStreak()
            // 副屏通道端口按手机生态选：OPPO Car+ 7237，vivo/其他 7246。
            activeSecondaryPort = secondaryRtspPort()
            appendLog("手机品牌判定 ${phoneVendor()} -> 副屏通道 ch=$activeSecondaryPort")
            primarySink.connectToPhoneRtsp(phoneIp, forceReconnect = true)
            val fusionActive = !sessionServer.sessionCompat1x &&
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0
            if (fusionActive && prefs.vivoDesktopMode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
                vivoDualSwapActive = true
                applySinkSurfaces()
                appendLog("Vivo 方案 2 (CAR_LAUNCHER_NAVI_CARD) 认证生效: 待配置握手完成后请求副屏通道 ch=7246")
                clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            } else {
                vivoDualSwapActive = false
                applySinkSurfaces()
                if (fusionActive) {
                    appendLog("Vivo 方案 3 (FUSION_APPS_CLUSTER_MAP) 认证生效: 中控(7236) + 导航时仪表(7246)")
                    clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                } else {
                    appendLog("ICCOA 1.x 会话 -> 默认锁定方案 2（单流 + 仪表导航卡），禁止切换到方案 3")
                    clusterController?.setMode(ClusterMapMode.NAVI_CARD)
                }
            }
            updateState {
                copy(
                    phase = LinkPhase.CONNECTED,
                    peerDeviceId = phoneIp,
                    progress = 100,
                    scheme3Active = fusionActive && !vivoDualSwapActive,
                    statusDetail = if (fusionActive) {
                        "已通过 ICCOA 2.0 认证 ($phoneIp)"
                    } else {
                        "已通过 ICCOA 1.x 兼容认证 ($phoneIp)"
                    },
                )
            }
            if (!fusionActive) {
                appendLog("Legacy ICCOA 1.x mode (phoneModes=0x${Integer.toHexString(sessionServer.lastPhoneWorkModes)}) -> single-stream + Cluster Card fallback")
            }
            startSensorReporter()
            FusionAppsProvider.notifyUpdated(context, connected = true, appCount = fusionApps.size)
            mainHandler.post { listeners.forEach { it.onSessionReadyForProjection() } }
        },
        onAppListReceived = { apps ->
            if (apps.isEmpty()) {
                appendLog("Phone apps (0): ignoring empty pre-config AppList")
                return@IccoaSessionServer
            }
            val preview = apps.take(14).joinToString(", ") { "${it.appId}:${it.label}(c=${it.category})" }
            appendLog("Phone apps (${apps.size}): $preview")
            val existingById = fusionApps.associateBy { it.appId }
            val mergedList = apps.map { incoming ->
                val prev = existingById[incoming.appId]
                if (prev != null) {
                    incoming.copy(
                        label = incoming.label.ifBlank { prev.label },
                        packageName = incoming.packageName.ifBlank { prev.packageName },
                        iconBytes = incoming.iconBytes ?: prev.iconBytes,
                    )
                } else incoming
            }
            val sorted = mergedList.sortedWith(
                compareBy<IccoaProto.PhoneAppInfo>(
                    { if (it.appId == 12 || it.label.contains("智能车载")) 0 else if (it.appId == 10 || it.label.contains("手机镜像")) 1 else if (it.category in 0..3) 2 + it.category else 20 + it.category },
                    { it.label }
                )
            )
            fusionApps = sorted
            FusionAppsProvider.cacheIcons(context, sorted)
            FusionAppsProvider.notifyUpdated(context, connected = true, appCount = sorted.size)
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(sorted) } }
            // Fetch real PNG icons sequentially (4 apps per batch, waiting for each response)
            // AFTER secondary channel setup so vivo's single-threaded CONTROL worker never stalls
            enqueueMissingAppIcons(sorted)
            val rawMap = apps.firstOrNull { it.label.contains("高德") }
                ?: apps.firstOrNull { it.category == 0 || it.label.contains("地图") || it.label.contains("百度") }
                ?: apps.firstOrNull()
            if (rawMap != null) {
                val pkg = if (rawMap.packageName.isNotBlank()) {
                    rawMap.packageName
                } else if (rawMap.label.contains("百度")) {
                    "com.baidu.BaiduMap"
                } else {
                    "com.autonavi.minimap"
                }
                discoveredMapApp = rawMap.copy(packageName = pkg)
                appendLog("Selected MAP app for cluster: ${discoveredMapApp?.label} (id=${discoveredMapApp?.appId}, pkg=$pkg, cat=${discoveredMapApp?.category})")
            }
            // In ICCOA 2.0/3.0 vivo dual-stream (phoneModes & 2048):
            // - 方案 2 (CAR_LAUNCHER_NAVI_CARD): ch=7246 -> Center Jovi车载桌面, Cluster -> Lynk&Co Navi Card
            // - 方案 3 (FUSION_APPS_CLUSTER_MAP): ch=7236 -> Center Fusion Apps, ch=7246 -> Cluster independent AMap
            if (!sessionServer.sessionCompat1x &&
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0
            ) {
                val carLauncherApp = apps.firstOrNull { it.appId == 12 || it.label.contains("智能车载") || it.packageName == "com.vivo.carlauncher" }
                if (prefs.vivoDesktopMode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
                    if (!vivoDualSwapActive) {
                        vivoDualSwapActive = true
                        applySinkSurfaces()
                    }
                    updateState { copy(scheme3Active = false, centerVideoRotation = 0) }
                    val launcherAppId = carLauncherApp?.appId ?: 12
                    val launcherPkg = carLauncherApp?.packageName?.ifBlank { "com.vivo.carlauncher" } ?: "com.vivo.carlauncher"
                    appendLog("Vivo 方案 2 active: ch=7246(vivo_car_screen) -> Center Jovi车载桌面, Cluster -> 导航卡")
                    if (clusterSink.isRtspConnected()) {
                        val now = System.currentTimeMillis()
                        if (now - lastScheme2InvokeMs > 3000L) {
                            lastScheme2InvokeMs = now
                            launchCarLauncherOnSecondary("scheme 2 app list")
                        }
                    } else if (!secondaryChannelGranted && !secondaryChannelRequested) {
                        secondaryChannelRequested = true
                        sessionServer.sendRequestNewClusterChannel(secondaryRtspPort())
                    } else {
                        val phoneIp = state.peerDeviceId
                        if (phoneIp.isNotEmpty() && !clusterSink.isRtspConnected()) {
                            clusterSink.connectToPhoneRtsp(phoneIp)
                        }
                    }
                    clusterController?.setMode(ClusterMapMode.NAVI_CARD)
                    if (prefs.clusterEnabled && prefs.autoRouteMapToCluster && state.navi.navigating) {
                        if (clusterController?.isProjectionActive() != true) {
                            clusterController?.enableClusterProjection("方案 2：导航中自动开启仪表导航卡")
                        }
                    } else {
                        clusterController?.disableClusterProjection()
                    }
                } else {
                    if (vivoDualSwapActive) {
                        vivoDualSwapActive = false
                        applySinkSurfaces()
                    }
                    updateState { copy(scheme3Active = true) }
                    appendLog("Vivo 方案 3 active: 默认进入左侧手机镜像 + 右侧融合主页 (ch=7236)，导航时仪表高德 (ch=7246)")
                    // Auto-launch 手机镜像 (id=10) as Scheme 3 default center screen when no app is active
                    if (state.centerAppPkg.isBlank()) {
                        val mirrorApp = sorted.firstOrNull { it.appId == 10 || it.label.contains("手机镜像") || it.packageName.contains("mirror") }
                        if (mirrorApp != null) {
                            mainHandler.postDelayed({
                                if (sessionActive && !vivoDualSwapActive && state.centerAppPkg.isBlank()) {
                                    invokeFusionApp(mirrorApp)
                                }
                            }, 350L)
                        }
                    }
                    if (prefs.clusterEnabled && prefs.autoRouteMapToCluster) {
                        mainHandler.postDelayed({
                            if (sessionActive && !vivoDualSwapActive) {
                                clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                                if (state.navi.navigating) {
                                    if (clusterController?.isProjectionActive() != true) {
                                        clusterController?.enableClusterProjection("方案 3：导航中自动开启仪表高德")
                                    }
                                } else {
                                    clusterController?.disableClusterProjection()
                                    appendLog("方案 3 仪表已待命（未导航时副屏保持关闭，发起导航自动投高德）")
                                }
                            }
                        }, 500L)
                    }
                }
            }
        },
        onAppDetailInfoReceived = { details ->
            if (details.isNotEmpty()) {
                val byId = details.associateBy { it.appId }
                val merged = fusionApps.map { existing ->
                    val d = byId[existing.appId]
                    if (d != null) {
                        existing.copy(
                            label = d.label.ifBlank { existing.label },
                            packageName = d.packageName.ifBlank { existing.packageName },
                            iconBytes = d.iconBytes ?: existing.iconBytes,
                        )
                    } else existing
                }
                fusionApps = merged
                discoveredMapApp?.let { currMap ->
                    val updated = merged.firstOrNull { it.appId == currMap.appId }
                    if (updated != null && updated.packageName.isNotBlank()) {
                        discoveredMapApp = updated
                        appendLog("Updated MAP app package from detail: ${updated.label} (pkg=${updated.packageName})")
                    }
                }
                FusionAppsProvider.cacheIcons(context, merged)
                FusionAppsProvider.notifyUpdated(context, connected = sessionActive, appCount = merged.size)
                mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(merged) } }
            }
            onAppDetailBatchCompleted()
        },
        onSecondaryChannelReady = { secPort ->
            secondaryChannelGranted = true
            activeSecondaryPort = secPort
            appendLog("Phone opened SECRTSP:$secPort -> connecting cluster Sink ch=2 (will invoke MAP after M7 PLAY)")
            val phoneIp = state.peerDeviceId
            if (phoneIp.isNotEmpty()) {
                clusterSink.connectToPhoneRtsp(phoneIp)
            }
        },
        onNavigationReceived = { navi ->
            naviInfoSeenInSession = true
            val merged = state.navi.mergeWith(navi)
            updateState { copy(navi = merged) }
            clusterController?.onNavigationUpdated(merged)
        },
        onMusicReceived = { music ->
            val merged = state.music.mergeWith(music)
            updateState { copy(music = merged) }
            clusterController?.onMusicUpdated(merged)
        },
        onPhoneStateReceived = { ps ->
            updateState { copy(phoneState = ps) }
        },
        onMirrorStateChanged = { mirrorState ->
            updateState { copy(mirrorState = mirrorState) }
        },
        onAudioStateChanged = { audioType, st ->
            // Jovi InCar does not emit NOTIFY_NAVIGATION_INFO when AMap is started on the phone screen
            // or ch=7236; tapping "开始导航" immediately starts STREAM_TTS (audioType=6, state=0).
            // Media/Douyin/Music use type=16 and calls use type=2/3, so type=6 is safe without recentMap gate.
            // 手机若在本次会话发送过 NOTIFY_NAVIGATION_INFO，以导航状态为准；否则才把 TTS
            // 当兜底触发（避免导航结束播报“导航结束”时把副屏重新拉起来）。
            val ttsMayStartNavigation = !naviInfoSeenInSession || state.navi.navigating
            if (audioType == 6 && st == 0 && sessionActive && discoveredMapApp != null && ttsMayStartNavigation) {
                if (prefs.clusterEnabled && prefs.autoRouteMapToCluster &&
                    (clusterController?.isProjectionActive() != true || clusterMapNeedsRecovery)
                ) {
                    appendLog("Detected navigation TTS (type=6, state=0) -> auto-enabling cluster projection")
                    clusterController?.onNavigationStartedByTts()
                }
            }
        },
        onAppStateChanged = { appId, pkg, st, castChannelId, rotation ->
            if (!vivoDualSwapActive && castChannelId == IccoaProto.Ports.RTSP_PRIMARY && (st == 0 || st == 3)) {
                updateState {
                    copy(
                        centerVideoRotation = rotation,
                        centerAppPkg = pkg,
                        scheme3Active = true,
                    )
                }
            } else if (!vivoDualSwapActive && castChannelId == IccoaProto.Ports.RTSP_PRIMARY &&
                st == IccoaProto.AppStateCategory.DESTROYED && state.centerAppPkg == pkg
            ) {
                updateState { copy(centerAppPkg = "") }
            }
            synchronized(channelAppLock) {
                // Only track apps that the car itself launched via InvokeApp(START).
                // Phone-side APP_STATE_CHANGED also reports the mirrored phone app /
                // launcher on the same channel; those must not be mistaken for an app
                // we need to stop before launching another one.
                if (st == IccoaProto.AppStateCategory.DESTROYED &&
                    channelActiveAppId[castChannelId] == appId
                ) {
                    channelActiveAppId.remove(castChannelId)
                    channelActiveAppPkg.remove(castChannelId)
                }
            }
            if (isMapPackageName(pkg)) {
                synchronized(mapStateLock) {
                    mapChannelState[castChannelId] = st
                    mapChannelAppId[castChannelId] = appId
                    mapChannelPkg[castChannelId] = pkg
                }
                if (st == 1 || st == 2 || st == 4) {
                    appendLog("Map app ($pkg, id=$appId) state=$st on ch=$castChannelId")
                }
            }
            if ((st == 0 || st == 3) &&
                (pkg.contains("autonavi") || pkg.contains("BaiduMap") || pkg.contains("tencent.map"))
            ) {
                lastMapAppSeenMs = System.currentTimeMillis()
            }
            val mapChannelPort = activeSecondaryPort
            if (vivoDualSwapActive) {
                // In Scheme 2, ch=7246 (clusterSink) drives center Jovi CarLauncher; ch=7236 is detached
                if (castChannelId == mapChannelPort && (st == 0 || st == 3)) {
                    clusterSink.requestIdrFrame()
                }
                return@IccoaSessionServer
            }
            if (castChannelId == mapChannelPort) {
                if (st == 0 || st == 3) {
                    clusterMapNeedsRecovery = false
                    clusterSink.requestIdrFrame()
                } else if (st == 1 || st == 4) {
                    clusterMapNeedsRecovery = true
                    appendLog("Cluster MAP ($pkg) left ch=$mapChannelPort (state=$st) -> armed auto-recovery")
                }
            } else {
                primarySink.requestIdrFrame()
                if (clusterMapNeedsRecovery &&
                    (st == 0 || st == 3) &&
                    !pkg.contains("autonavi") &&
                    !pkg.contains("BaiduMap") &&
                    clusterController?.isProjectionActive() == true
                ) {
                    clusterMapNeedsRecovery = false
                    appendLog("Phone left MAP ($pkg active on ch=7236) -> auto-restoring MAP onto ch=7246")
                    mainHandler.postDelayed({
                        if (sessionActive && !vivoDualSwapActive && clusterController?.isProjectionActive() == true) {
                            requestNativeDualStreamMap(clusterW, clusterH)
                        }
                    }, 500L)
                }
            }
        },
        onDisconnected = { reason ->
            onSessionEnded(reason)
        },
        )
    }

    @Volatile
    var state: CarLinkState = CarLinkState(deviceName = prefs.carName)
        private set

    @Volatile
    private var started = false

    @Volatile
    private var sessionActive = false

    /** 连续「无线链路类失败」次数，用于重新广播的指数退避。 */
    @Volatile
    private var reconnectFailureStreak = 0

    private var discoveredMapApp: IccoaProto.PhoneAppInfo? = null
    private var clusterW = 1280
    private var clusterH = 480
    private var lastVideoW = 1920
    private var lastVideoH = 1080
    @Volatile
    private var decodedVideoW = 0
    @Volatile
    private var decodedVideoH = 0
    @Volatile
    private var decodedSecondaryW = 0
    @Volatile
    private var decodedSecondaryH = 0
    @Volatile
    private var secondaryChannelGranted = false
    @Volatile
    private var secondaryChannelRequested = false
    @Volatile
    private var activeSecondaryPort = IccoaProto.Ports.RTSP_SECONDARY_CLUSTER
    @Volatile
    private var clusterMapNeedsRecovery = false
    // Once the phone sends NOTIFY_NAVIGATION_INFO in this session, navi state becomes the
    // authoritative navigation on/off signal; TTS must not reopen the cluster afterwards.
    @Volatile
    private var naviInfoSeenInSession = false
    @Volatile
    private var lastMapAppSeenMs = 0L
    @Volatile
    private var vivoDualSwapActive = false
    @Volatile
    private var lastScheme2InvokeMs = 0L
    @Volatile
    private var carLauncherTeardownUntilMs = 0L
    @Volatile
    private var centerProjectionBackgrounded = false
    @Volatile
    private var lastReportedNightMode: Boolean? = null
    @Volatile
    private var lastReportedGear: Int = -1
    @Volatile
    private var lastReportedSpeedKmh: Int = -1
    @Volatile
    private var lastReportedGpsTimeMs: Long = 0L
    private val sensorReportTask = object : Runnable {
        override fun run() {
            if (!sessionActive) return
            reportVehicleSensorsOnce()
            mainHandler.postDelayed(this, SENSOR_REPORT_INTERVAL_MS)
        }
    }
    private val mapStateLock = Any()
    private val mapChannelState = ConcurrentHashMap<Int, Int>()
    private val mapChannelAppId = ConcurrentHashMap<Int, Int>()
    private val mapChannelPkg = ConcurrentHashMap<Int, String>()
    private val channelAppLock = Any()
    private val channelActiveAppId = HashMap<Int, Int>()
    private val channelActiveAppPkg = HashMap<Int, String>()
    private var mapLaunchGeneration = 0
    private var pendingMapLaunchChannel = 0
    private var pendingMapLaunchUntil = 0L
    private val iconFetchLock = Any()
    private val pendingIconAppIds = ArrayDeque<Int>()
    private val requestedIconAppIds = HashSet<Int>()
    private var iconBatchInFlight = false
    private var iconBatchTimeoutRunnable: Runnable? = null
    @Volatile
    private var centerSurface: Surface? = null
    @Volatile
    private var centerW = 1920
    @Volatile
    private var centerH = 1080
    @Volatile
    private var clusterSurface: Surface? = null

    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
        mainHandler.post { l.onStateChanged(state) }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun snapshotLogs(): List<String> = synchronized(logBuffer) { logBuffer.toList() }

    fun buildDiagnosticReport(): String = buildString {
        appendLine("===== Lynk&Co CarLink diagnostic snapshot =====")
        appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("appVersion=${com.lynkco.carlink.BuildConfig.VERSION_NAME}(${com.lynkco.carlink.BuildConfig.VERSION_CODE})")
        appendLine("device=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL} android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT}")
        appendLine()
        appendLine("===== Runtime state =====")
        appendLine("phase=${state.phase} pin=${state.pinCode} deviceName=${state.deviceName}")
        appendLine("peerDeviceId=${state.peerDeviceId} statusDetail=${state.statusDetail}")
        appendLine("videoTarget=${state.videoTarget} activeMapApp=${state.activeMapApp} activeAppName=${state.activeAppName}")
        appendLine("clusterDisplayLabel=${state.clusterDisplayLabel} clusterDimActive=${state.clusterDimActive}")
        appendLine("navi: navigating=${state.navi.navigating} dist=${state.navi.distance}${state.navi.distanceUnit} op=${state.navi.operation} where=${state.navi.where}")
        appendLine("started=$started sessionActive=$sessionActive vivoDualSwapActive=$vivoDualSwapActive naviInfoSeenInSession=$naviInfoSeenInSession")
        appendLine("primarySink: rtspConnected=${primarySink.isRtspConnected()} rtsp=${IccoaProto.Ports.RTSP_PRIMARY} rtp=${IccoaProto.Ports.RTP_PRIMARY} decoded=${decodedVideoW}x${decodedVideoH}")
        appendLine("clusterSink: rtspConnected=${clusterSink.isRtspConnected()} rtspPort=${activeSecondaryPort} decoded=${decodedSecondaryW}x${decodedSecondaryH}")
        appendLine("secondaryChannelRequested=$secondaryChannelRequested granted=$secondaryChannelGranted mapNeedsRecovery=$clusterMapNeedsRecovery")
        appendLine("surfaces: centerAttached=${centerSurface != null} center=${centerW}x$centerH clusterAttached=${clusterSurface != null} cluster=${clusterW}x$clusterH")
        appendLine("clusterProjectionActive=${clusterController?.isProjectionActive() == true}")
        synchronized(mapStateLock) {
            appendLine("mapChannelState=${mapChannelState.entries.joinToString { "${it.key}:${it.value}" }}")
            appendLine("mapChannelAppId=${mapChannelAppId.entries.joinToString { "${it.key}:${it.value}" }}")
        }
        synchronized(channelAppLock) {
            appendLine("activeApps=${channelActiveAppPkg.entries.joinToString { "${it.key}:${channelActiveAppId[it.key]}:${it.value}" }}")
        }
        appendLine()
        appendLine("===== Prefs =====")
        appendLine(prefs.diagnosticDump())
        appendLine("===== BLE =====")
        appendLine(bleServer.diagnosticSnapshot())
        appendLine("===== Wi-Fi / ${currentBandLabel()} transport =====")
        appendLine(wifi24g.diagnosticSnapshot())
        appendLine("===== ICCOA session server =====")
        appendLine(sessionServer.diagnosticSnapshot())
        appendLine()
        appendLine("===== Recent app log =====")
        appendLine(snapshotLogs().takeLast(120).joinToString("\n"))
    }

    fun buildWirelessDiagnosticSnapshot(): String = buildString {
        appendLine("===== 当前无线会话 =====")
        appendLine("started=$started sessionActive=$sessionActive")
        appendLine("phase=${state.phase.label}")
        appendLine("detail=${state.statusDetail}")
        appendLine("peer=${state.peerDeviceId.ifEmpty { "-" }}")
        appendLine("pin=${state.pinCode}")
        appendLine("band=${currentBandLabel()} mode=${prefs.wirelessMode.name} preferredChannel=${prefs.wifi24gChannel} actualChannel=${wifi24g.channel} degradedTo24g=${wifi24g.degradedTo24g}")
        appendLine("video=${decodedVideoW}x${decodedVideoH} rtspConnected=${primarySink.isRtspConnected()}")
        appendLine()
        appendLine("===== BLE =====")
        appendLine(bleServer.diagnosticSnapshot())
        appendLine()
        appendLine("===== Wi-Fi / P2P =====")
        appendLine(wifi24g.diagnosticSnapshot())
        appendLine()
        appendLine("===== ICCOA 会话端口 =====")
        appendLine(sessionServer.diagnosticSnapshot())
    }

    fun isSessionActive(): Boolean = sessionActive

    fun isDualStreamSession(): Boolean = !sessionServer.sessionCompat1x

    fun supportsCenterFusionApps(): Boolean =
        sessionActive && IccoaSessionServer.supportsCenterFusionApps(sessionServer.lastPhoneWorkModes)

    fun effectiveVivoDesktopMode(): VivoDesktopMode = if (sessionActive) {
        IccoaSessionServer.resolveEffectiveDesktopMode(
            sessionCompat1x = sessionServer.sessionCompat1x,
            preferred = prefs.vivoDesktopMode,
        )
    } else {
        prefs.vivoDesktopMode
    }

    fun currentBandLabel(): String {
        val ch = if (wifi24g.channel > 0) wifi24g.channel else prefs.wifi24gChannel
        return Wifi24gTransport.bandLabelForChannel(ch)
    }

    /**
     * 发现通道标签（界面用）：外置 dongle / 车机自带蓝牙（含「开了外置蓝牙但没插」已退回）。
     *
     * 为什么要在界面上显示：外置蓝牙是首页公共设置里的开关，车主看不到这里的状态时，
     * 一旦 dongle 没插好就会觉得「广播没起来」而反复重启，实际已经退回系统蓝牙在跑。
     */
    fun bleChannelLabel(): String {
        val router = bleServer as? com.lynkco.carlink.protocol.BleDiscoveryRouter ?: return "车机蓝牙"
        return when {
            router.onDongle -> "外置蓝牙"
            router.lastFallbackReason.isNotEmpty() -> "车机蓝牙（外置不可用）"
            else -> "车机蓝牙"
        }
    }

    fun ensureStarted() {
        if (started) return
        // 别的模块正占着无线资源（热点 / 系统蓝牙广播 / 无线会话）：先不起协议栈，
        // 哪怕前台服务被系统唤醒叫起来也不抢；回到 CarLink 页面后由 onResume 再次调用。
        if (!io.github.gcbond.openhc.common.WirelessResourceHub.canUseRadio(
                io.github.gcbond.openhc.common.WirelessResourceHub.CARLINK,
            )
        ) {
            appendLog(
                "无线资源正被 ${io.github.gcbond.openhc.common.WirelessResourceHub.describe()} 占用，CarLink 暂不启动协议栈",
            )
            return
        }
        // 上一端的无线栈还在交接收尾：主线程上不阻塞，延后几十毫秒重试（最多等 4 秒，超时照常启动）。
        if (io.github.gcbond.openhc.common.WirelessResourceHub.isHandoffPending(
                io.github.gcbond.openhc.common.WirelessResourceHub.CARLINK,
            )
        ) {
            val now = android.os.SystemClock.uptimeMillis()
            if (handoffWaitDeadline == 0L) handoffWaitDeadline = now + 4_000L
            if (now < handoffWaitDeadline) {
                if (!handoffRetryScheduled) {
                    handoffRetryScheduled = true
                    appendLog("上一端无线资源还在交接收尾，稍后启动协议栈…")
                    mainHandler.postDelayed({
                        handoffRetryScheduled = false
                        ensureStarted()
                        ensureWirelessReady()
                        retryPairingBroadcast()
                    }, 80L)
                }
                return
            }
        }
        handoffWaitDeadline = 0L
        started = true
        updateState {
            copy(
                phase = LinkPhase.INITIALIZING,
                deviceName = prefs.carName,
                statusDetail = "正在启动纯自研 ICCOA 2.0 双路流引擎…",
            )
        }
        appendLog("Starting pure Kotlin ICCOA 2.0 stack (${currentBandLabel()} mode=${prefs.wirelessMode.name}, ch=${prefs.wifi24gChannel})")
        wifi24g.setupTransport(prefs.carName, prefs.wirelessMode, prefs.wifi24gChannel)
        sessionServer.start()
        primarySink.start()
        clusterSink.start()
        bleServer.start()
    }

    fun ensureWirelessReady() {
        if (!started) return
        wifi24g.ensureTransportReady(prefs.carName, prefs.wirelessMode, prefs.wifi24gChannel)
    }

    /**
     * 「附近的设备」权限刚被授予、或蓝牙刚打开时立即重试配对广播。
     *
     * 安卓 12 起 BLE 广播要 BLUETOOTH_ADVERTISE、GATT 服务注册要 BLUETOOTH_CONNECT；
     * 首次进页面时系统权限弹窗还没点，广播必然是失败的（startAdvertising 抛 SecurityException）。
     * 光靠 60 秒看门狗重试会让用户干等一分钟，所以在授权回调 / onResume 里主动踢一次。
     */
    fun retryPairingBroadcast() {
        if (!started || sessionActive) return
        if (bleServer.advertisingRunning) {
            appendLog("BLE advertise already running -> skip restart")
        } else {
            appendLog("Retry BLE advertise (permission or adapter state changed)")
            bleServer.restartAdvertise(regeneratePin = false)
        }
        wifi24g.ensureTransportReady(prefs.carName, prefs.wirelessMode, prefs.wifi24gChannel)
    }

    fun updateWirelessConfig(mode: WirelessMode = prefs.wirelessMode, channel: Int = prefs.wifi24gChannel) {
        prefs.wirelessMode = mode
        prefs.wifi24gChannel = channel
        if (started && !sessionActive) {
            appendLog("Wireless config updated -> mode=${mode.label}, ch=$channel (reconfiguring transport)")
            wifi24g.reconfigure(prefs.carName, mode, channel)
        } else {
            appendLog("Wireless config saved -> mode=${mode.label}, ch=$channel (下次连接生效)")
        }
    }

    fun stop() {
        if (!started) return
        started = false
        handoffWaitDeadline = 0L
        sessionActive = false
        stopSensorReporter()
        centerProjectionBackgrounded = false
        bleServer.stop()
        sessionServer.stop()
        primarySink.stop()
        clusterSink.stop()
        uibcClient.disconnect()
        emptyMedia.stopSilentHold()
        wifi24g.release()
        appendLog("CarLinkManager stopped")
    }

    fun setProtocolCompat10(enabled: Boolean) {
        prefs.protocolCompat10 = enabled
        appendLog("Protocol mode -> ${if (enabled) "ICCOA 1.0 兼容模式" else "ICCOA 2.0/3.0 双流模式"}")
        if (started && !sessionActive) {
            bleServer.restartAdvertise(regeneratePin = false)
        }
    }

    /**
     * Runtime live switch between Scheme 2 (vivo智能车载桌面 + 仪表导航卡)
     * and Scheme 3 (融合应用桌面 + 仪表独立高德地图) without disconnecting.
     */
    fun setVivoDesktopMode(mode: VivoDesktopMode): Boolean {
        if (sessionActive && sessionServer.sessionCompat1x && mode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP) {
            appendLog("ICCOA 1.x 协议不支持方案 3（双流融合应用），保持方案 2")
            clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            updateState { copy(scheme3Active = false) }
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
            return false
        }
        prefs.vivoDesktopMode = mode
        appendLog("Vivo dual-stream mode -> ${mode.label}")
        if (!sessionActive) {
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
            return true
        }
        val isVivoDual = !sessionServer.sessionCompat1x &&
            (sessionServer.lastPhoneWorkModes == 0 ||
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0)
        if (!isVivoDual) {
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
            return false
        }
        val isNavigating = prefs.clusterEnabled && state.navi.navigating
        if (mode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
            vivoDualSwapActive = true
            applySinkSurfaces()
            updateState {
                copy(
                    videoTarget = VideoTarget.CENTER,
                    statusDetail = "方案 2：中控 Jovi 车载桌面(7246) + 仪表导航卡",
                    scheme3Active = false,
                    centerVideoRotation = 0,
                )
            }
            val carLauncherApp = fusionApps.firstOrNull { it.appId == 12 || it.label.contains("智能车载") || it.packageName == "com.vivo.carlauncher" }
            val launcherAppId = carLauncherApp?.appId ?: 12
            val launcherPkg = carLauncherApp?.packageName?.ifBlank { "com.vivo.carlauncher" } ?: "com.vivo.carlauncher"
            stopMapOnChannel(IccoaProto.Ports.RTSP_PRIMARY, "switch to scheme 2")
            val stoppedSecMap = stopMapOnChannel(activeSecondaryPort, "switch to scheme 2")
            val stoppedSecOther = stopNonMapAppOnChannel(activeSecondaryPort, "switch to scheme 2")
            val launchLauncher: () -> Unit = {
                if (sessionActive && vivoDualSwapActive) {
                    if (clusterSink.isRtspConnected()) {
                        val secPort = activeSecondaryPort
                        sessionServer.sendNotifyCarToForeground(secPort)
                        sessionServer.sendInvokeMapOnCluster(
                            appId = launcherAppId,
                            packageName = launcherPkg,
                            width = 1920,
                            height = 1080,
                            castChannelId = secPort,
                        )
                        synchronized(channelAppLock) {
                            channelActiveAppId[secPort] = launcherAppId
                            channelActiveAppPkg[secPort] = launcherPkg
                        }
                        appendLog("CARLAUNCHER START -> ch=$secPort $launcherPkg (id=$launcherAppId) [scheme 2 switch]")
                        clusterSink.requestIdrFrame()
                    } else if (!secondaryChannelGranted) {
                        sessionServer.sendRequestNewClusterChannel(secondaryRtspPort())
                    } else {
                        val phoneIp = state.peerDeviceId
                        if (phoneIp.isNotEmpty()) {
                            clusterSink.connectToPhoneRtsp(phoneIp)
                        }
                    }
                }
            }
            if ((stoppedSecMap || stoppedSecOther) && clusterSink.isRtspConnected()) {
                mainHandler.postDelayed({ launchLauncher() }, 350L)
            } else {
                launchLauncher()
            }
            clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            if (isNavigating) {
                if (clusterController?.isProjectionActive() == true) {
                    appendLog("方案 2 导航中切换：保持现有仪表 Presentation，仅切换导航卡模式")
                } else {
                    clusterController?.enableClusterProjection("运行时切至方案 2：导航中开启仪表导航卡")
                }
            } else {
                clusterController?.disableClusterProjection()
                appendLog("已切至方案 2（未导航时副屏关闭，开始导航才显示）")
            }
        } else {
            vivoDualSwapActive = false
            applySinkSurfaces()
            // Tear down com.vivo.carlauncher AND close secondary RTSP ch=7246 so vivo destroys
            // Display vivo_car_screen (90003) and its child vivo_car_screen_3 (90001) that otherwise
            // keeps respawning UcarMapActivity and stealing com.autonavi.minimap away from ch=7236.
            val hadCarLauncher = stopNonMapAppOnChannel(activeSecondaryPort, "switch to scheme 3")
            if (hadCarLauncher || clusterSink.isRtspConnected()) {
                secondaryChannelGranted = false
                secondaryChannelRequested = false
                carLauncherTeardownUntilMs = System.currentTimeMillis() + 650L
                clusterSink.teardownAndReset()
                appendLog("方案 3 切换：已发送 RTSP TEARDOWN 关闭副屏通道 ch=$activeSecondaryPort 以释放车载桌面高德占位")
            }
            updateState {
                copy(
                    videoTarget = if (isNavigating) VideoTarget.CLUSTER else VideoTarget.CENTER,
                    statusDetail = "方案 3：手机镜像 + 融合主页(7236) + 导航时仪表高德(7246)",
                    scheme3Active = true,
                    centerAppPkg = "",
                )
            }
            val mirrorApp = fusionApps.firstOrNull { it.appId == 10 || it.label.contains("手机镜像") || it.packageName.contains("mirror") }
            if (mirrorApp != null) {
                mainHandler.postDelayed({
                    if (sessionActive && !vivoDualSwapActive && state.centerAppPkg.isBlank()) {
                        invokeFusionApp(mirrorApp)
                    }
                }, 700L)
            }
            clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
            if (isNavigating) {
                if (clusterController?.isProjectionActive() == true) {
                    appendLog("方案 3 导航中切换：保持现有仪表 Presentation，切换为仪表地图流")
                } else {
                    clusterController?.enableClusterProjection("运行时切至方案 3：导航中开启仪表高德")
                }
            } else {
                clusterController?.disableClusterProjection()
                appendLog("已切至方案 3（未导航时副屏关闭，开始导航才在副屏显示高德）")
            }
        }
        FusionAppsProvider.notifyUpdated(context, connected = sessionActive, appCount = fusionApps.size)
        mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
        return true
    }

    private fun isMapPackageName(pkg: String): Boolean =
        pkg.contains("autonavi") || pkg.contains("BaiduMap") ||
            pkg.contains("com.baidu") || pkg.contains("tencent.map")

    fun debugInvoke(
        appId: Int,
        pkg: String,
        state: Int,
        ch: Int,
        width: Int,
        height: Int,
        displayMode: Int,
        rotation: Int,
        windowType: Int,
    ) {
        appendLog("DEBUG INVOKE state=$state id=$appId $pkg ch=$ch ${width}x$height mode=$displayMode rot=$rotation win=$windowType")
        if (ch == IccoaProto.Ports.RTSP_PRIMARY) {
            sessionServer.sendNotifyCarToForeground(ch)
        } else {
            sessionServer.sendNotifyCarToForeground(ch)
        }
        sessionServer.sendInvokeMapOnCluster(
            appId = appId,
            packageName = pkg,
            width = width,
            height = height,
            castChannelId = ch,
            invokeState = state,
            displayMode = displayMode,
            rotation = rotation,
            windowType = windowType,
        )
        if (state == IccoaProto.AppInvokeCategory.START) {
            synchronized(channelAppLock) {
                channelActiveAppId[ch] = appId
                channelActiveAppPkg[ch] = pkg
            }
        }
    }

    private fun isMapApp(app: IccoaProto.PhoneAppInfo): Boolean {
        if (app.appId == 12 || app.packageName == "com.vivo.carlauncher" || app.label.contains("智能车载")) return false
        return app.label.contains("高德") || app.label.contains("地图") || isMapPackageName(app.packageName)
    }

    private fun resolveMapIdentity(app: IccoaProto.PhoneAppInfo? = null): Pair<Int, String> {
        val src = app ?: discoveredMapApp
        val fallbackPkg = when {
            src != null && src.label.contains("百度") -> "com.baidu.BaiduMap"
            src != null && src.label.contains("腾讯") -> "com.tencent.map"
            else -> "com.autonavi.minimap"
        }
        val id = src?.appId?.takeIf { it > 0 } ?: 1178
        val pkg = src?.packageName?.takeIf { it.isNotBlank() } ?: fallbackPkg
        return id to pkg
    }

    fun isMapActiveOnCenter(): Boolean {
        if (vivoDualSwapActive) return false
        synchronized(mapStateLock) {
            val st = mapChannelState[IccoaProto.Ports.RTSP_PRIMARY]
            if (st == IccoaProto.AppStateCategory.STARTED || st == IccoaProto.AppStateCategory.RESUMED) {
                return true
            }
        }
        return isMapPackageName(state.centerAppPkg)
    }

    /** Send InvokeApp(STOP) for the map app currently tracked on channel, if any. */
    private fun stopMapOnChannel(channel: Int, reason: String): Boolean {
        if (channel <= 0) return false
        var shouldStop = false
        var id = 0
        var pkg = ""
        var w = 0
        var h = 0
        synchronized(mapStateLock) {
            val st = mapChannelState[channel]
            if (st != null && st != IccoaProto.AppStateCategory.DESTROYED) {
                val fallback = resolveMapIdentity()
                id = mapChannelAppId[channel] ?: fallback.first
                pkg = mapChannelPkg[channel] ?: fallback.second
                w = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
                h = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
                shouldStop = true
            }
            mapChannelState.remove(channel)
            mapChannelAppId.remove(channel)
            mapChannelPkg.remove(channel)
        }
        if (!shouldStop) return false
        synchronized(channelAppLock) {
            if (channelActiveAppPkg[channel] == pkg) {
                channelActiveAppId.remove(channel)
                channelActiveAppPkg.remove(channel)
            }
        }
        sessionServer.sendInvokeMapOnCluster(
            appId = id,
            packageName = pkg,
            width = w,
            height = h,
            castChannelId = channel,
            invokeState = IccoaProto.AppInvokeCategory.STOP,
        )
        appendLog("MAP STOP -> ch=$channel $pkg (id=$id) [$reason]")
        return true
    }

    /** Send InvokeApp(STOP) for a non-map foreground app tracked on channel. */
    private fun stopNonMapAppOnChannel(channel: Int, reason: String): Boolean {
        if (channel <= 0) return false
        var id = 0
        var pkg = ""
        synchronized(channelAppLock) {
            val curPkg = channelActiveAppPkg[channel] ?: return false
            if (isMapPackageName(curPkg)) return false
            id = channelActiveAppId[channel] ?: 0
            pkg = curPkg
            channelActiveAppId.remove(channel)
            channelActiveAppPkg.remove(channel)
        }
        val w = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
        val h = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
        sessionServer.sendInvokeMapOnCluster(
            appId = id,
            packageName = pkg,
            width = w,
            height = h,
            castChannelId = channel,
            invokeState = IccoaProto.AppInvokeCategory.STOP,
        )
        appendLog("APP STOP -> ch=$channel $pkg (id=$id) [$reason]")
        return true
    }

    /**
     * Start the map app on targetCh, guaranteeing no stale map instance remains on the other
     * channel (or on targetCh itself in STOPPED/PAUSED state).  vivo's fusion virtual display
     * rejects a duplicate START when an old instance is still around (state=0 then state=1),
     * which previously produced a frozen splash / black screen.
     */
    private fun launchMapOnChannel(
        app: IccoaProto.PhoneAppInfo?,
        width: Int,
        height: Int,
        targetCh: Int,
        reason: String,
        guard: () -> Boolean = { true },
    ) {
        if (!sessionActive) return
        val (appId, pkg) = resolveMapIdentity(app)
        var alreadyActive = false
        var generation = 0
        val needStopChannels = ArrayList<Int>()
        var stopTargetOther = false
        var otherAppId = 0
        var otherAppPkg = ""
        var stopCarLauncherCh = 0
        var carLauncherId = 0
        var carLauncherPkg = ""
        val forceFreshStart = reason == "fusion launch"
        val keepNavigatingMapAlive = state.navi.navigating || clusterController?.isProjectionActive() == true
        synchronized(mapStateLock) {
            val targetState = mapChannelState[targetCh]
            if (!forceFreshStart &&
                (targetState == IccoaProto.AppStateCategory.STARTED ||
                    targetState == IccoaProto.AppStateCategory.RESUMED)
            ) {
                alreadyActive = true
            } else {
                val now = System.currentTimeMillis()
                if (!forceFreshStart && pendingMapLaunchChannel == targetCh && pendingMapLaunchUntil > now) {
                    appendLog("MAP launch already pending on ch=$targetCh -> skip duplicate [$reason]")
                    return
                }
                mapLaunchGeneration++
                generation = mapLaunchGeneration
                for ((ch, st) in mapChannelState) {
                    if (ch > 0 && st != IccoaProto.AppStateCategory.DESTROYED && (ch != targetCh || forceFreshStart)) {
                        // NEVER send InvokeApp(STOP) to AMap while actively navigating (whether detected via
                        // NOTIFY_NAVIGATION_INFO or navigation TTS / active cluster projection):
                        // vivo's STOP kills com.autonavi.minimap and terminates navigation.
                        if (!keepNavigatingMapAlive) {
                            needStopChannels.add(ch)
                        }
                    }
                }
                if (keepNavigatingMapAlive) {
                    // Clear stale channel tracking locally without sending STOP so START reparents the live task
                    val otherChs = mapChannelState.keys.filter { it != targetCh }
                    for (och in otherChs) {
                        mapChannelState.remove(och)
                        mapChannelAppId.remove(och)
                        mapChannelPkg.remove(och)
                    }
                }
                synchronized(channelAppLock) {
                    val targetPkg = channelActiveAppPkg[targetCh]
                    if (targetPkg != null && !isMapPackageName(targetPkg)) {
                        otherAppId = channelActiveAppId[targetCh] ?: 0
                        otherAppPkg = targetPkg
                        stopTargetOther = true
                        channelActiveAppId.remove(targetCh)
                        channelActiveAppPkg.remove(targetCh)
                    }
                    // If com.vivo.carlauncher is still running on another channel (e.g. ch=7246),
                    // its embedded vivo_car_screen_3 virtual display holds com.autonavi.minimap and
                    // blocks AMap from launching onto targetCh. Stop it first.
                    val launcherEntry = channelActiveAppPkg.entries.firstOrNull { (ch, p) ->
                        ch != targetCh && (p == "com.vivo.carlauncher" || channelActiveAppId[ch] == 12)
                    }
                    if (launcherEntry != null) {
                        stopCarLauncherCh = launcherEntry.key
                        carLauncherId = channelActiveAppId[stopCarLauncherCh] ?: 12
                        carLauncherPkg = launcherEntry.value
                        channelActiveAppId.remove(stopCarLauncherCh)
                        channelActiveAppPkg.remove(stopCarLauncherCh)
                    }
                }
                for (ch in needStopChannels) {
                    val fallback = resolveMapIdentity()
                    val sid = mapChannelAppId[ch] ?: fallback.first
                    val spkg = mapChannelPkg[ch] ?: fallback.second
                    val sw = if (ch == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
                    val sh = if (ch == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
                    mapChannelState.remove(ch)
                    mapChannelAppId.remove(ch)
                    mapChannelPkg.remove(ch)
                    sessionServer.sendInvokeMapOnCluster(
                        appId = sid,
                        packageName = spkg,
                        width = sw,
                        height = sh,
                        castChannelId = ch,
                        invokeState = IccoaProto.AppInvokeCategory.STOP,
                    )
                    appendLog("MAP STOP -> ch=$ch $spkg (id=$sid) before launch on ch=$targetCh [$reason]")
                }
                if (needStopChannels.isNotEmpty() || stopTargetOther || stopCarLauncherCh > 0) {
                    pendingMapLaunchChannel = targetCh
                    pendingMapLaunchUntil = now + 950L
                } else {
                    pendingMapLaunchChannel = 0
                    pendingMapLaunchUntil = 0L
                }
            }
        }
        if (stopCarLauncherCh > 0) {
            sessionServer.sendInvokeMapOnCluster(
                appId = carLauncherId,
                packageName = carLauncherPkg,
                width = 1920,
                height = 1080,
                castChannelId = stopCarLauncherCh,
                invokeState = IccoaProto.AppInvokeCategory.STOP,
            )
            appendLog("CARLAUNCHER STOP -> ch=$stopCarLauncherCh $carLauncherPkg (id=$carLauncherId) before MAP launch on ch=$targetCh [$reason]")
        }
        if (stopTargetOther) {
            val sw = if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
            val sh = if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
            sessionServer.sendInvokeMapOnCluster(
                appId = otherAppId,
                packageName = otherAppPkg,
                width = sw,
                height = sh,
                castChannelId = targetCh,
                invokeState = IccoaProto.AppInvokeCategory.STOP,
            )
            appendLog("APP STOP -> ch=$targetCh $otherAppPkg (id=$otherAppId) before launch on ch=$targetCh [$reason]")
        }
        if (alreadyActive) {
            appendLog("MAP already active on ch=$targetCh -> foreground + IDR [$reason]")
            sessionServer.sendNotifyCarToForeground(targetCh)
            if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
            return
        }
        val startAction = Runnable {
            if (!sessionActive || !guard()) {
                synchronized(mapStateLock) {
                    if (generation == mapLaunchGeneration && pendingMapLaunchChannel == targetCh) {
                        pendingMapLaunchChannel = 0
                        pendingMapLaunchUntil = 0L
                    }
                }
            } else {
                var proceed = false
                synchronized(mapStateLock) {
                    if (generation == mapLaunchGeneration) {
                        mapChannelState[targetCh] = IccoaProto.AppStateCategory.STARTED
                        mapChannelAppId[targetCh] = appId
                        mapChannelPkg[targetCh] = pkg
                        if (pendingMapLaunchChannel == targetCh) {
                            pendingMapLaunchChannel = 0
                            pendingMapLaunchUntil = 0L
                        }
                        proceed = true
                    }
                }
                if (proceed) {
                    synchronized(channelAppLock) {
                        channelActiveAppId[targetCh] = appId
                        channelActiveAppPkg[targetCh] = pkg
                    }
                    sessionServer.sendNotifyCarToForeground(targetCh)
                    sessionServer.sendInvokeMapOnCluster(
                        appId = appId,
                        packageName = pkg,
                        width = width,
                        height = height,
                        castChannelId = targetCh,
                        invokeState = IccoaProto.AppInvokeCategory.START,
                    )
                    appendLog("MAP START -> ch=$targetCh $pkg (id=$appId, ${width}x${height}) [$reason]")
                    if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
                    mainHandler.postDelayed({
                        if (sessionActive && guard()) {
                            if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
                        }
                    }, 400L)
                    mainHandler.postDelayed({
                        if (sessionActive && guard()) {
                            if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
                        }
                    }, 1100L)
                }
            }
        }
        val teardownRemainMs = (carLauncherTeardownUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (needStopChannels.isEmpty() && !stopTargetOther && stopCarLauncherCh == 0 && teardownRemainMs == 0L) {
            startAction.run()
        } else {
            val baseDelay = if (stopCarLauncherCh > 0) 450L else if (needStopChannels.isNotEmpty() || stopTargetOther) 350L else 0L
            val delayMs = maxOf(baseDelay, teardownRemainMs)
            mainHandler.postDelayed(startAction, delayMs)
        }
    }

    private fun launchCarLauncherOnSecondary(reason: String) {
        if (!sessionActive || !vivoDualSwapActive) return
        val secPort = activeSecondaryPort
        val launcherApp = fusionApps.firstOrNull { it.appId == 12 || it.label.contains("智能车载") || it.packageName == "com.vivo.carlauncher" }
        val appId = launcherApp?.appId ?: 12
        val pkg = launcherApp?.packageName?.ifBlank { "com.vivo.carlauncher" } ?: "com.vivo.carlauncher"
        val stoppedMap = stopMapOnChannel(secPort, reason)
        val stoppedOther = stopNonMapAppOnChannel(secPort, reason)
        val doInvoke: () -> Unit = {
            if (sessionActive && vivoDualSwapActive && clusterSink.isRtspConnected()) {
                val port = activeSecondaryPort
                sessionServer.sendNotifyCarToForeground(port)
                sessionServer.sendInvokeMapOnCluster(
                    appId = appId,
                    packageName = pkg,
                    width = 1920,
                    height = 1080,
                    castChannelId = port,
                )
                synchronized(channelAppLock) {
                    channelActiveAppId[port] = appId
                    channelActiveAppPkg[port] = pkg
                }
                appendLog("CARLAUNCHER START -> ch=$port $pkg (id=$appId) [$reason]")
                clusterSink.requestIdrFrame()
            }
        }
        if (stoppedMap || stoppedOther) {
            mainHandler.postDelayed({ doInvoke() }, 350L)
        } else {
            doInvoke()
        }
    }

    /** Launch a phone app from the Fusion App Drawer onto center ch=7236 without disturbing cluster ch=7246. */
    fun invokeFusionApp(app: IccoaProto.PhoneAppInfo) {
        if (!sessionActive) return
        if (app.appId == 12 || app.packageName == "com.vivo.carlauncher" || app.label.contains("智能车载")) {
            appendLog("Fusion Desktop launch: returning to vivo智能车载 -> switching to 方案 2 (ch=7246 on center)")
            setVivoDesktopMode(VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD)
            return
        }
        val mapApp = isMapApp(app)
        if (mapApp) {
            lastMapAppSeenMs = System.currentTimeMillis()
        }
        if (vivoDualSwapActive) {
            vivoDualSwapActive = false
            applySinkSurfaces()
        }
        // 中控 ch=7236 按车机真实屏幕尺寸请求显示，不要传竖屏分栏/居中适配后的 TextureView 尺寸
        // （如 377x856 或 1607x904）；也不能写死 1920x1080，否则 1920x720 宽屏车机两侧会留黑边。
        val w = if (lastVideoW >= 1280) lastVideoW else 1920
        val h = if (lastVideoH >= 480) lastVideoH else 1080
        val pkg = app.packageName.ifBlank {
            if (app.label.contains("高德")) "com.autonavi.minimap"
            else if (app.label.contains("百度")) "com.baidu.BaiduMap"
            else if (app.label.contains("腾讯")) "com.tencent.map"
            else ""
        }
        appendLog("Fusion Desktop launch: ${app.label} (id=${app.appId}, pkg=$pkg) -> ch=7236 (${w}x${h})")
        if (mapApp) {
            clusterMapNeedsRecovery = false
            updateState {
                copy(
                    centerVideoRotation = 0,
                    centerAppPkg = pkg,
                    scheme3Active = true,
                )
            }
            // User explicitly opened AMap on center screen: switch cluster to NAVI_CARD so ch=7246
            // never steals the singleTask AMap instance away from center ch=7236.
            if (prefs.clusterMapMode == ClusterMapMode.VIDEO_MAP && clusterController?.isProjectionActive() == true) {
                clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            }
            launchMapOnChannel(
                app = app,
                width = w,
                height = h,
                targetCh = IccoaProto.Ports.RTSP_PRIMARY,
                reason = "fusion launch",
                guard = { !vivoDualSwapActive },
            )
            return
        }
        val keepNavigatingMapAlive = state.navi.navigating ||
            (prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP && clusterController?.isProjectionActive() == true)
        val stoppedMap = if (keepNavigatingMapAlive) {
            // Do NOT send InvokeApp(STOP) to AMap while navigating — that kills AMap and ends navigation.
            // Clear only the local primary-channel tracking so AMap can be seamlessly migrated to ch=7246.
            synchronized(mapStateLock) {
                mapChannelState.remove(IccoaProto.Ports.RTSP_PRIMARY)
                mapChannelAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                mapChannelPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
            }
            synchronized(channelAppLock) {
                if (isMapPackageName(channelActiveAppPkg[IccoaProto.Ports.RTSP_PRIMARY].orEmpty())) {
                    channelActiveAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    channelActiveAppPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
                }
            }
            appendLog("Preserving live navigating AMap (skipping MAP STOP on ch=7236) for seamless cluster migration")
            false
        } else {
            stopMapOnChannel(IccoaProto.Ports.RTSP_PRIMARY, "non-map fusion launch")
        }
        val stoppedOther = stopNonMapAppOnChannel(IccoaProto.Ports.RTSP_PRIMARY, "non-map fusion launch")
        updateState { copy(centerAppPkg = pkg, scheme3Active = true) }
        val doStart: () -> Unit = {
            if (sessionActive && !vivoDualSwapActive) {
                sessionServer.sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
                sessionServer.sendInvokeMapOnCluster(
                    appId = app.appId,
                    packageName = pkg,
                    width = w,
                    height = h,
                    castChannelId = IccoaProto.Ports.RTSP_PRIMARY,
                )
                synchronized(channelAppLock) {
                    channelActiveAppId[IccoaProto.Ports.RTSP_PRIMARY] = app.appId
                    channelActiveAppPkg[IccoaProto.Ports.RTSP_PRIMARY] = pkg
                }
                primarySink.requestIdrFrame()
                mainHandler.postDelayed({
                    if (sessionActive && !vivoDualSwapActive) {
                        primarySink.requestIdrFrame()
                    }
                }, 350L)
                mainHandler.postDelayed({
                    if (sessionActive && !vivoDualSwapActive) {
                        primarySink.requestIdrFrame()
                    }
                }, 1000L)
                // Scheme 3 seamless handoff: when leaving AMap on center for a non-map app during active navigation,
                // automatically upgrade the cluster from NAVI_CARD to independent 3D VIDEO_MAP on ch=7246.
                if (prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP &&
                    prefs.clusterEnabled &&
                    (clusterController?.isProjectionActive() == true || state.navi.navigating)
                ) {
                    mainHandler.postDelayed({
                        if (sessionActive && !vivoDualSwapActive && !isMapActiveOnCenter() &&
                            (clusterController?.isProjectionActive() == true || state.navi.navigating)
                        ) {
                            appendLog("Scheme 3 handoff: center switched to non-map ($pkg) while navigating -> migrating live AMap to cluster VIDEO_MAP (ch=7246)")
                            clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                            if (clusterController?.isProjectionActive() != true) {
                                clusterController?.enableClusterProjection("方案 3：中控切离高德，自动切副屏独立地图")
                            }
                        }
                    }, 450L)
                }
            }
        }
        if (stoppedMap || stoppedOther) {
            mainHandler.postDelayed({ doStart() }, 300L)
        } else {
            doStart()
        }
    }

    /**
     * Called when ProjectionActivity moves to the background (e.g. user pressed Home or switched
     * to a native head-unit app). In Scheme 3, if AMap is actively navigating on center ch=7236,
     * seamlessly migrate the live AMap instance onto the instrument cluster ch=7246 (VIDEO_MAP)
     * without killing navigation.
     */
    fun onCenterProjectionForegrounded() {
        if (!centerProjectionBackgrounded) return
        centerProjectionBackgrounded = false
        if (!sessionActive) return
        val ch = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        appendLog("ProjectionActivity foregrounded -> NotifyCarToForeground(ch=$ch)")
        sessionServer.sendNotifyCarToForeground(ch)
    }

    fun onCenterProjectionBackgrounded() {
        if (!sessionActive) return
        if (!vivoDualSwapActive &&
            prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP &&
            prefs.clusterEnabled
        ) {
            val navigating = state.navi.navigating || clusterController?.isProjectionActive() == true
            if (navigating && isMapActiveOnCenter()) {
                synchronized(mapStateLock) {
                    mapChannelState.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    mapChannelAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    mapChannelPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
                }
                synchronized(channelAppLock) {
                    if (isMapPackageName(channelActiveAppPkg[IccoaProto.Ports.RTSP_PRIMARY].orEmpty())) {
                        channelActiveAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                        channelActiveAppPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    }
                }
                updateState { copy(centerAppPkg = "") }
                appendLog("ProjectionActivity backgrounded while navigating -> migrating live AMap to cluster VIDEO_MAP (ch=7246)")
                clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                if (clusterController?.isProjectionActive() != true) {
                    clusterController?.enableClusterProjection("CarLink 退后台：高德自动切至仪表副屏")
                }
                return
            }
            if (clusterController?.isProjectionActive() == true && prefs.clusterMapMode == ClusterMapMode.VIDEO_MAP) {
                centerProjectionBackgrounded = true
                sessionServer.sendNotifyCarToBackground(IccoaProto.Ports.RTSP_PRIMARY)
                return
            }
        }
        centerProjectionBackgrounded = true
        val ch = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        appendLog("ProjectionActivity backgrounded -> NotifyCarToBackground + PauseCast (ch=$ch)")
        sessionServer.sendNotifyCarToBackground(ch)
        sessionServer.sendPauseCast(ch)
    }

    private fun startSensorReporter() {
        stopSensorReporter()
        lastReportedNightMode = null
        lastReportedGear = -1
        lastReportedSpeedKmh = -1
        lastReportedGpsTimeMs = 0L
        mainHandler.postDelayed(sensorReportTask, 800L)
    }

    private fun stopSensorReporter() {
        mainHandler.removeCallbacks(sensorReportTask)
    }

    private fun isNightModeActive(): Boolean = when (prefs.nightMode) {
        2 -> true
        1 -> false
        else -> {
            val mask = context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK
            mask == android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
    }

    @Suppress("MissingPermission")
    private fun reportVehicleSensorsOnce() {
        if (!sessionActive || !sessionServer.isSensorConnected()) return

        val isNight = isNightModeActive()
        if (lastReportedNightMode != isNight) {
            lastReportedNightMode = isNight
            sessionServer.sendNotifySwitchDayOrNight(isNight = isNight)
            sessionServer.sendSensorDayNight(isNight = isNight, backupLampOn = false)
            appendLog("SENSOR/CTRL TX dayNight=${if (isNight) "NIGHT" else "DAY"}")
        }

        val telemetry = clusterController?.getLatestTelemetry()
        val speedKmh = telemetry?.speedKmh?.toInt()?.coerceIn(0, 260) ?: 0
        val gear = if (speedKmh > 0) IccoaProto.GearState.DRIVE else IccoaProto.GearState.UNKNOWN
        if (gear != lastReportedGear || kotlin.math.abs(speedKmh - lastReportedSpeedKmh) >= 2) {
            lastReportedGear = gear
            lastReportedSpeedKmh = speedKmh
            sessionServer.sendSensorGear(gearState = gear, speedKmh = speedKmh)
        }

        val hasFine = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager ?: return
            val loc = (if (hasFine) lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER) else null)
                ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                ?: return
            if (loc.time > lastReportedGpsTimeMs || (System.currentTimeMillis() - lastReportedGpsTimeMs) >= 5000L) {
                lastReportedGpsTimeMs = if (loc.time > 0L) loc.time else System.currentTimeMillis()
                val gpsSpeedKmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt().coerceIn(0, 260) else speedKmh
                val heading = if (loc.hasBearing()) loc.bearing.toInt().coerceIn(0, 359) else 0
                sessionServer.sendSensorGps(
                    altitude = if (loc.hasAltitude()) loc.altitude else 0.0,
                    latitude = loc.latitude,
                    longitude = loc.longitude,
                    speedKmh = gpsSpeedKmh,
                    headingDeg = heading,
                    timestampMs = lastReportedGpsTimeMs,
                )
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * External launch entry from native Lynk&Co OEM launcher (`ecarx.launcher3`).
     * Automatically ensures Scheme 3 (ch=7236 for center Fusion app, ch=7246 reserved for cluster AMap)
     * and launches the requested phone app.
     */
    fun launchExternalFusionApp(appId: Int, packageName: String, label: String): Boolean {
        if (!sessionActive) return false
        val matched = fusionApps.firstOrNull { it.appId == appId }
            ?: fusionApps.firstOrNull { packageName.isNotBlank() && it.packageName == packageName }
            ?: IccoaProto.PhoneAppInfo(appId = appId, category = 17, label = label, packageName = packageName)
        val isCarLauncher = matched.appId == 12 || matched.packageName == "com.vivo.carlauncher" || matched.label.contains("智能车载")
        if (!isCarLauncher && vivoDualSwapActive) {
            setVivoDesktopMode(VivoDesktopMode.FUSION_APPS_CLUSTER_MAP)
            // Wait for Scheme 2 com.vivo.carlauncher RTSP TEARDOWN before invoking the target app on ch=7236
            mainHandler.postDelayed({
                if (sessionActive && !vivoDualSwapActive) {
                    invokeFusionApp(matched)
                }
            }, 450L)
            return true
        }
        invokeFusionApp(matched)
        return true
    }

    fun refreshPairing() {
        if (!started) {
            ensureStarted()
            return
        }
        if (sessionActive) return
        appendLog("Manual pairing refresh requested")
        ensureWirelessReady()
        bleServer.restartAdvertise(regeneratePin = true)
    }

    fun disconnectSession() {
        appendLog("disconnectSession requested")
        sessionServer.sendDisconnect()
        onSessionEnded("已主动断开连接")
    }

    private fun requestPrimarySinkIdr() {
        primarySink.requestIdrFrame()
    }

    private fun requestClusterSinkIdr() {
        clusterSink.requestIdrFrame()
    }

    private fun applySinkSurfaces() {
        appendLog("applySinkSurfaces(swap=$vivoDualSwapActive): centerSurface=$centerSurface (${centerW}x$centerH), clusterSurface=$clusterSurface (${clusterW}x$clusterH)")
        if (vivoDualSwapActive) {
            // Scheme 2: detach primarySink BEFORE attaching centerSurface to clusterSink
            primarySink.attachSurface(null, centerW, centerH)
            clusterSink.attachSurface(centerSurface, centerW, centerH)
        } else {
            // Scheme 3: detach clusterSink BEFORE attaching centerSurface to primarySink
            // to avoid MediaCodec nativeWindowConnect(-22) surface ownership conflict
            clusterSink.attachSurface(clusterSurface, clusterW, clusterH)
            primarySink.attachSurface(centerSurface, centerW, centerH)
        }
    }

    fun attachCenterSurface(surface: Surface?, width: Int, height: Int) {
        centerSurface = surface
        if (width > 0 && height > 0) {
            centerW = width
            centerH = height
        }
        applySinkSurfaces()
        if (surface != null && surface.isValid && sessionActive && sessionServer.sessionCompat1x && state.phase == LinkPhase.CASTING) {
            sessionServer.sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
        }
    }

    fun attachClusterSurface(surface: Surface?, width: Int, height: Int) {
        clusterSurface = surface
        if (width > 0 && height > 0) {
            clusterW = width
            clusterH = height
        }
        applySinkSurfaces()
    }

    /**
     * Triggers ICCOA 2.0 native dual-stream:
     * - On vivo dual-swap: ch=7246 hosts vivo智能车载 on center, ch=7236 hosts independent cluster MAP.
     * - On generic 2.0: ch=7236 on center, ch=7246 for dedicated cluster MAP.
     */
    fun requestNativeDualStreamMap(width: Int, height: Int) {
        clusterW = width.coerceAtLeast(1280)
        clusterH = height.coerceAtLeast(480)
        if (!sessionActive) {
            appendLog("ICCOA 2.0 dual-stream channel 2 (7246/15560) armed & waiting for phone")
            return
        }
        if (clusterSink.isRtspConnected()) {
            secondaryChannelGranted = true
            val secPort = activeSecondaryPort
            val map = discoveredMapApp
            val mapPkg = resolveMapIdentity(map).second
            appendLog("Reusing active SECRTSP:$secPort -> foreground + InvokeApp(${map?.label ?: "高德地图"}, pkg=$mapPkg) + IDR")
            launchMapOnChannel(
                app = map,
                width = 1280,
                height = 480,
                targetCh = secPort,
                reason = "cluster request",
                guard = {
                    !vivoDualSwapActive &&
                        (clusterController?.isProjectionActive() == true || state.navi.navigating)
                },
            )
            return
        }
        secondaryChannelGranted = false
        sessionServer.sendRequestNewClusterChannel(secondaryRtspPort())
        mainHandler.postDelayed({
            if (sessionActive && !clusterSink.isRtspConnected()) {
                appendLog("SECRTSP:7246 not connected within 5s -> switching cluster to NAVI_CARD dual-screen mode")
                clusterController?.onSecondaryStreamUnavailable()
            }
        }, 5000L)
    }

    fun switchVideoTarget(target: VideoTarget) {
        updateState { copy(videoTarget = target) }
        if (target == VideoTarget.CLUSTER) {
            requestNativeDualStreamMap(clusterW, clusterH)
        } else {
            // NEVER send InvokeApp(STOP) to AMap on ch=7246 while navigating or returning map to center:
            // vivo's STOP kills com.autonavi.minimap and terminates active navigation!
            // Clear only local secondary tracking so AMap stays alive and can be reparented cleanly.
            val keepAlive = state.navi.navigating ||
                prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
            if (keepAlive) {
                synchronized(mapStateLock) {
                    mapChannelState.remove(activeSecondaryPort)
                    mapChannelAppId.remove(activeSecondaryPort)
                    mapChannelPkg.remove(activeSecondaryPort)
                }
                synchronized(channelAppLock) {
                    if (isMapPackageName(channelActiveAppPkg[activeSecondaryPort].orEmpty())) {
                        channelActiveAppId.remove(activeSecondaryPort)
                        channelActiveAppPkg.remove(activeSecondaryPort)
                    }
                }
                appendLog("Video target -> center (preserved live MAP on ch=$activeSecondaryPort without STOP)")
            } else {
                stopMapOnChannel(activeSecondaryPort, "video target -> center")
            }
        }
    }

    fun needsClusterMapRecovery(): Boolean = clusterMapNeedsRecovery

    fun sendTouchEvent(event: MotionEvent, viewW: Int, viewH: Int) {
        val targetCh = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        val srcW = if (decodedVideoW > 0) decodedVideoW else lastVideoW
        val srcH = if (decodedVideoH > 0) decodedVideoH else lastVideoH
        // Align UIBC touch rotation with +90° CW upright TextureView rendering (phone top on LEFT edge -> rot=3)
        val rawRot = if (vivoDualSwapActive) 0 else state.centerVideoRotation
        val isRotatedPortraitBuf = !vivoDualSwapActive &&
            srcW in 720..1440 && srcH in 320..680 && (srcW.toFloat() / srcH.toFloat()) >= 1.95f
        val rot = if (rawRot == 0 && isRotatedPortraitBuf) 3 else rawRot
        uibcClient.sendTouch(
            event = event,
            viewW = viewW,
            viewH = viewH,
            sourceW = srcW,
            sourceH = srcH,
            channelPort = targetCh,
            rotation = rot,
        )
    }

    fun sendMediaKeyCode(customKeyCode: Int) {
        if (!sessionActive) return
        val targetCh = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        sessionServer.sendCustomKey(0, customKeyCode, targetCh)
        sessionServer.sendCustomKey(1, customKeyCode, targetCh)
    }

    fun updateClusterStatus(displayLabel: String, dimActive: Boolean) {
        updateState { copy(clusterDisplayLabel = displayLabel, clusterDimActive = dimActive) }
    }

    fun injectDemoNavigationForTest() {
        val demo = NaviSnapshot(
            navigating = true,
            distance = "350",
            distanceUnit = "米",
            operation = "前方右转",
            where = "进入 申昆路",
            title1 = "距目的地 4.2 公里",
            title2 = "预计 12 分钟到达",
            updatedAtMs = System.currentTimeMillis(),
        )
        updateState { copy(navi = demo) }
        clusterController?.onNavigationUpdated(demo)
        appendLog("Injected test navigation snapshot to cluster")
    }

    fun stopDemoNavigationForTest() {
        val endNav = NaviSnapshot(navigating = false, updatedAtMs = System.currentTimeMillis())
        updateState { copy(navi = endNav) }
        clusterController?.onNavigationUpdated(endNav)
        appendLog("Injected test navigation STOP (nav=false)")
    }

    private fun enqueueMissingAppIcons(apps: List<IccoaProto.PhoneAppInfo>) {
        var shouldKick = false
        synchronized(iconFetchLock) {
            for (app in apps.take(36)) {
                if (app.appId <= 0 || app.label.isBlank()) continue
                if (app.iconBytes != null && app.iconBytes.isNotEmpty()) continue
                if (requestedIconAppIds.add(app.appId)) {
                    pendingIconAppIds.addLast(app.appId)
                }
            }
            if (!iconBatchInFlight && pendingIconAppIds.isNotEmpty()) {
                iconBatchInFlight = true
                shouldKick = true
            }
        }
        if (shouldKick) {
            mainHandler.postDelayed({ dispatchNextIconBatch() }, 1200L)
        }
    }

    private fun dispatchNextIconBatch() {
        if (!sessionActive) {
            resetIconFetchQueue()
            return
        }
        val batch = ArrayList<Int>(4)
        synchronized(iconFetchLock) {
            while (batch.size < 4 && pendingIconAppIds.isNotEmpty()) {
                batch.add(pendingIconAppIds.removeFirst())
            }
            if (batch.isEmpty()) {
                iconBatchInFlight = false
                iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                iconBatchTimeoutRunnable = null
                return
            }
            iconBatchInFlight = true
        }
        iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
            appendLog("AppDetail batch timeout -> advancing to next batch")
            onAppDetailBatchCompleted()
        }
        iconBatchTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 12_000L)
        sessionServer.sendGetAppDetailInfo(batch)
    }

    private fun onAppDetailBatchCompleted() {
        val hasMore: Boolean
        synchronized(iconFetchLock) {
            iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            iconBatchTimeoutRunnable = null
            hasMore = pendingIconAppIds.isNotEmpty() && sessionActive
            if (!hasMore) {
                iconBatchInFlight = false
            }
        }
        if (hasMore) {
            mainHandler.postDelayed({ dispatchNextIconBatch() }, 150L)
        }
    }

    private fun resetIconFetchQueue() {
        synchronized(iconFetchLock) {
            iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            iconBatchTimeoutRunnable = null
            pendingIconAppIds.clear()
            requestedIconAppIds.clear()
            iconBatchInFlight = false
        }
    }

    private fun onSessionEnded(reason: String) {
        appendLog("Session ended: $reason")
        sessionActive = false
        stopSensorReporter()
        centerProjectionBackgrounded = false
        decodedVideoW = 0
        decodedVideoH = 0
        decodedSecondaryW = 0
        decodedSecondaryH = 0
        secondaryChannelGranted = false
        secondaryChannelRequested = false
        clusterMapNeedsRecovery = false
        naviInfoSeenInSession = false
        lastMapAppSeenMs = 0L
        lastScheme2InvokeMs = 0L
        vivoDualSwapActive = false
        synchronized(mapStateLock) {
            mapLaunchGeneration++
            mapChannelState.clear()
            mapChannelAppId.clear()
            mapChannelPkg.clear()
            pendingMapLaunchChannel = 0
            pendingMapLaunchUntil = 0L
        }
        synchronized(channelAppLock) {
            channelActiveAppId.clear()
            channelActiveAppPkg.clear()
        }
        resetIconFetchQueue()
        // Keep cached fusionApps across disconnects so quick reconnect & drawer retain app entries
        applySinkSurfaces()
        FusionAppsProvider.notifyUpdated(context, connected = false, appCount = fusionApps.size)
        uibcClient.disconnect()
        primarySink.resetSession()
        clusterSink.resetSession()
        emptyMedia.stopSilentHold()
        clusterController?.onSessionDisconnected()
        appendLog("Session cleanup done -> BLE advertisement resumes")
        updateState {
            copy(
                phase = LinkPhase.ADVERTISING,
                peerDeviceId = "",
                progress = 0,
                activeMapApp = false,
                activeAppName = "",
                videoTarget = VideoTarget.CENTER,
                music = MusicSnapshot(),
                phoneState = PhoneStateSnapshot(),
                mirrorState = -1,
                statusDetail = reason,
            )
        }
        resumeAdvertisingWithBackoff(reason)
    }

    /**
     * 会话结束后的重新广播：无线链路类失败按 1.2s→2.4s→4.8s→8s 指数退避，
     * 给手机侧 P2P/SoftAP 和车机热点都留出干净的回收窗口（固定间隔秒级重播会互相打架）；
     * 主动断开、纯服务端事件仍然立刻恢复。
     */
    private fun resumeAdvertisingWithBackoff(reason: String) {
        val renderedAnyFrame = primarySink.hasRenderedFrame || clusterSink.hasRenderedFrame
        val wirelessFailure = ReconnectBackoff.isWirelessBringupFailure(reason, renderedAnyFrame)
        reconnectFailureStreak = ReconnectBackoff.streakAfterFailure(reconnectFailureStreak, wirelessFailure)
        val delayMs = ReconnectBackoff.nextDelayMs(wirelessFailure, reconnectFailureStreak)
        if (delayMs <= ReconnectBackoff.BASE_MS) {
            appendLog("BLE 重新广播：立即恢复 (wirelessFailure=$wirelessFailure)")
            bleServer.resumeAfterSession()
            return
        }
        appendLog("BLE 重新广播：退避 ${delayMs}ms (wirelessFailure=$wirelessFailure streak=$reconnectFailureStreak)")
        mainHandler.postDelayed({
            if (!sessionActive && started && !bleServer.advertisingRunning) {
                bleServer.resumeAfterSession()
            }
        }, delayMs)
    }

    /** 按 BLE ClientInfo 判定当前手机品牌；未识别一律按通用 ICCOA 处理。 */
    private fun phoneVendor(): PhoneVendor =
        VendorCompatPolicy.detectVendor(
            manufacturer = bleServer.lastPhoneManufacturer,
            model = bleServer.lastPhoneModel,
        )

    /** 副屏/仪表通道端口：OPPO Car+ 用 7237，其他生态用 7246。 */
    private fun secondaryRtspPort(): Int = VendorCompatPolicy.defaultSecondaryRtspPort(phoneVendor())

    private fun buildCarConfigSpec(): IccoaProto.CarConfigSpec {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val rawW = maxOf(dm.widthPixels, dm.heightPixels)
        val rawH = minOf(dm.widthPixels, dm.heightPixels)
        // 按车机真实屏幕尺寸下发，不能再照搬领克 820A 的 1920x1080 写死：
        // 宽屏车机（如 1920x720）若收到 1920x1080，手机就会把虚拟屏建成 16:9，
        // 投屏画面只能居中显示，两边留黑边（无法全屏）。异常小尺寸才退回 1920x1080。
        val detected = rawW >= 1280 && rawH >= 480 && rawW <= 4096 && rawH <= 2560
        val w = if (detected) rawW else 1920
        val h = if (detected) rawH else 1080
        lastVideoW = w
        lastVideoH = h
        val macStr = try {
            android.provider.Settings.Secure.getString(context.contentResolver, "bluetooth_address")
        } catch (_: Throwable) {
            null
        }.orEmpty()
        val macParts = macStr.split(":")
        val realMac = if (macParts.size == 6) {
            ByteArray(6) { i -> macParts[i].toIntOrNull(16)?.toByte() ?: 0 }
        } else {
            byteArrayOf(0x02, 0x00, 0x00, 0x82.toByte(), 0x0A, 0x01)
        }
        return IccoaProto.CarConfigSpec(
            carBrMac = realMac,
            screenWidth = w,
            screenHeight = h,
            dpi = prefs.dpi,
            videoWidth = w,
            videoHeight = h,
            fps = prefs.fps,
            supportP2p = if (wifi24g.transportReady) wifi24g.connectType == 1 else prefs.wirelessMode != WirelessMode.SOFTAP_ONLY,
            supportSoftAp = if (wifi24g.transportReady) wifi24g.connectType == 2 else prefs.wirelessMode != WirelessMode.P2P_ONLY,
            defaultChannel = prefs.wifi24gChannel,
            sdkVersion = if (sessionServer.sessionCompat1x) "v1.5.3-202312071948-d8ad20b" else "2.0.0-lynkco-820a",
            workModes = if (sessionServer.sessionCompat1x) {
                IccoaProto.WorkModes.NORMAL_CAST
            } else {
                IccoaProto.WorkModes.LYNKCO_DUAL_STREAM_DEFAULT
            },
            supportLowLatencyDecodingMode = !sessionServer.sessionCompat1x,
            realDpi = prefs.dpi,
        )
    }

    private fun loadLastPairedPin(): String? {
        return CarHubPrefs.of(context, "lynkco_carlink_keys")
            .getString("last_paired_pin", null)
    }

    private fun saveLastPairedPin(pin: String) {
        if (pin.length == 6 && pin != "000000") {
            CarHubPrefs.of(context, "lynkco_carlink_keys")
                .edit()
                .putString("last_paired_pin", pin)
                .apply()
        }
    }

    private fun loadOrCreateAuthKeyPair(): KeyPair {
        val sp = CarHubPrefs.of(context, "lynkco_carlink_keys")
        val pubB64 = sp.getString("auth_pub", null)
        val privB64 = sp.getString("auth_priv", null)
        if (!pubB64.isNullOrEmpty() && !privB64.isNullOrEmpty()) {
            try {
                return IccoaCrypto.decodeEcKeyPair(
                    Base64.decode(pubB64, Base64.NO_WRAP),
                    Base64.decode(privB64, Base64.NO_WRAP),
                )
            } catch (_: Throwable) {
            }
        }
        val kp = IccoaCrypto.generateEcKeyPair()
        sp.edit()
            .putString("auth_pub", Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP))
            .putString("auth_priv", Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP))
            .apply()
        return kp
    }

    private fun readCcdBytes(): ByteArray = try {
        context.assets.open("ccd.data").use { it.readBytes() }
    } catch (_: Throwable) {
        ByteArray(0)
    }

    private fun updateState(transform: CarLinkState.() -> CarLinkState) {
        val prev = state
        val next = synchronized(stateLock) {
            val updated = state.transform()
            state = updated
            updated
        }
        if (prev.phase != next.phase || prev.peerDeviceId != next.peerDeviceId) {
            appendLog("State: ${prev.phase} -> ${next.phase}, peer=${next.peerDeviceId.ifEmpty { "-" }}, detail=${next.statusDetail}")
        }
        mainHandler.post { listeners.forEach { it.onStateChanged(next) } }
    }

    fun appendLog(msg: String) {
        val line = "${timeFmt.format(Date())}  $msg"
        Log.i(TAG, msg)
        DiagnosticLogger.persist("I", TAG, msg)
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast(line)
        }
        mainHandler.post { listeners.forEach { it.onLogAppended(line) } }
    }

    companion object {
        private const val TAG = "LynkcoCarLink20"
        private const val MAX_LOG_LINES = 2000
        private const val SENSOR_REPORT_INTERVAL_MS = 2000L

        /**
         * Xiaomi CarWith's native `libmicastcore.so` (`RTPSender::queueTSPackets`) asserts
         * `mRTPMode != TRANSPORT_UDP` and aborts with SIGABRT if UDP-RTP is negotiated.
         * Use RFC 4571 TCP-RTP for Xiaomi/Redmi/POCO phones while keeping UDP-RTP for vivo/OPPO.
         */
        internal fun shouldUseTcpRtp(
            manufacturer: String,
            model: String,
            productName: String = "",
        ): Boolean {
            val combined = "$manufacturer $model $productName"
            return combined.contains("Xiaomi", ignoreCase = true) ||
                combined.contains("Redmi", ignoreCase = true) ||
                combined.contains("POCO", ignoreCase = true)
        }
    }
}
