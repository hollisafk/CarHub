package com.lynkco.carlink.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.common.BluetoothPrefs
import io.github.gcbond.openhc.common.HubSettings
import io.github.gcbond.openhc.common.ThemePrefs
import com.lynkco.carlink.LynkcoCarLinkApp
import com.lynkco.carlink.R
import com.lynkco.carlink.carlink.CarLinkManager
import com.lynkco.carlink.carlink.CarLinkState
import com.lynkco.carlink.carlink.LinkPhase
import com.lynkco.carlink.config.ClusterMapMode
import com.lynkco.carlink.config.ClusterTheme
import com.lynkco.carlink.config.VivoDesktopMode
import com.lynkco.carlink.config.WirelessMode
import com.lynkco.carlink.diagnostics.DiagnosticExporter
import com.lynkco.carlink.diagnostics.WirelessDiagnostics
import com.lynkco.carlink.service.CarLinkForegroundService

class MainActivity : AppCompatActivity(), CarLinkManager.Listener {

    // Top-level layers (Consumer Home vs Hidden Settings/Diagnostics)
    private lateinit var homeContainer: View
    private lateinit var settingsContainer: View
    private lateinit var btnCloseSettings: Button
    private lateinit var modeSummaryCard: View

    // Settings sidebar tabs
    private lateinit var tabBtnConnect: Button
    private lateinit var tabBtnCluster: Button
    private lateinit var tabBtnDiag: Button

    // Settings tab pages
    private lateinit var pageConnect: View
    private lateinit var pageCluster: View
    private lateinit var pageDiag: View

    // Home hero & status
    private lateinit var tvCarName: TextView
    private lateinit var tvHeroTitle: TextView
    private lateinit var pinDigitViews: List<TextView>
    private lateinit var tvPhaseBadge: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvVideoTarget: TextView
    private lateinit var tvWirelessBandBadge: TextView
    private lateinit var tvModeSummary: TextView

    // Home actions
    private lateinit var btnRefreshPin: Button
    private lateinit var btnOpenProjection: Button
    private lateinit var btnDisconnect: Button

    // Settings Tab 0: Connect & Layout
    private lateinit var btnSaveName: Button
    private lateinit var etCarName: EditText
    private lateinit var rgWirelessMode: RadioGroup
    private lateinit var rgChannel24g: RadioGroup
    private lateinit var rgPrimaryFps: RadioGroup
    private lateinit var rgVivoDesktopMode: RadioGroup
    private lateinit var swImmersiveFullscreen: Switch
    private lateinit var swCompat10: Switch
    private lateinit var swForceUdpRtp: Switch
    private lateinit var swAutoStartOnBoot: Switch

    // Settings Tab 1: Cluster
    private lateinit var tvClusterDisplay: TextView
    private lateinit var rgClusterMode: RadioGroup
    private lateinit var rgClusterTheme: RadioGroup
    private lateinit var swAutoMapCluster: Switch
    private lateinit var swAmapCompat: Switch
    private lateinit var sbClusterZoom: SeekBar
    private lateinit var tvClusterZoomVal: TextView
    private lateinit var sbClusterOffsetX: SeekBar
    private lateinit var tvClusterOffsetXVal: TextView
    private lateinit var sbClusterOffsetY: SeekBar
    private lateinit var tvClusterOffsetYVal: TextView
    private lateinit var swClusterVignette: Switch
    private lateinit var btnResetClusterViewport: Button
    private lateinit var btnToggleCluster: Button
    private lateinit var btnResetDim: Button

    // Settings Tab 2: Diagnostics
    private lateinit var tvDiagSummary: TextView
    private lateinit var tvLogs: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var btnExportDiag: Button
    private lateinit var btnClearLogs: Button
    private lateinit var btnTestNavi: Button
    private lateinit var btnRefreshWirelessDiag: Button
    private lateinit var tvWirelessDiag: TextView

    private val app by lazy { LynkcoCarLinkApp.app }
    private val uiLogs = ArrayDeque<String>(120)
    private var nightModeObserver: ContentObserver? = null

    /** 上一次画出来的深浅，用来发现「别的界面刚切过主题」。 */
    private var renderedDark: Boolean = true

    private fun resolveEffectiveNightMode(savedMode: Int): Int = nightModeOf(ThemePrefs.dark)

    private fun nightModeOf(dark: Boolean): Int =
        if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO

    /** 从别的界面（入口页 / HiCar / CarPlay）切了主题回到本页时，把配色跟过来。 */
    private fun syncSharedThemeIfNeeded() {
        val dark = ThemePrefs.load(this)
        if (dark == renderedDark) return
        renderedDark = dark
        val target = nightModeOf(dark)
        app.prefs.nightMode = target
        if (AppCompatDelegate.getDefaultNightMode() != target) {
            // setDefaultNightMode 会让当前 AppCompatActivity 自己重建，不用再手动 recreate
            AppCompatDelegate.setDefaultNightMode(target)
        } else {
            recreate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 合并版里深/浅只有一份真值（公共模块的 ThemePrefs）：入口页、HiCar、CarPlay、CarLink
        // 都读这一份。CarLink 原先自己存 app.prefs.nightMode 并按车机系统日夜自动切，
        // 结果首页是深色、CarLink 页是浅色，看起来像两套皮肤 —— 这里改成只跟随 ThemePrefs。
        ThemePrefs.load(this)
        renderedDark = ThemePrefs.dark
        AppCompatDelegate.setDefaultNightMode(nightModeOf(renderedDark))
        app.prefs.nightMode = nightModeOf(renderedDark)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        bindViews()
        initControlValues()
        bindActions()
        if (savedInstanceState?.getBoolean(KEY_SETTINGS_OPEN, false) == true) {
            showSettings(true, savedInstanceState.getInt(KEY_SETTINGS_TAB, 0))
        } else if (savedInstanceState == null && HubSettings.requested(intent) == HubSettings.CARLINK) {
            // 统一设置入口：从 Hub「按端设置」进来时直达 CarLink 设置页。
            showSettings(true, initialTab = 0)
        }
        registerSystemNightModeObserver()
        requestNeededPermissions()
        CarLinkForegroundService.start(this)
        handleSpecialIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::settingsContainer.isInitialized) {
            outState.putBoolean(KEY_SETTINGS_OPEN, settingsContainer.visibility == View.VISIBLE)
            val tab = when {
                pageCluster.visibility == View.VISIBLE -> 1
                pageDiag.visibility == View.VISIBLE -> 2
                else -> 0
            }
            outState.putInt(KEY_SETTINGS_TAB, tab)
        }
    }

    override fun onDestroy() {
        nightModeObserver?.let {
            try { contentResolver.unregisterContentObserver(it) } catch (_: Throwable) {}
        }
        nightModeObserver = null
        if (isFinishing) releaseDongle()
        super.onDestroy()
    }

    private fun registerSystemNightModeObserver() {
        try {
            val uri = Settings.Secure.getUriFor("ui_night_mode") ?: return
            val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    if (app.prefs.nightMode == AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM ||
                        app.prefs.nightMode == -1
                    ) {
                        val next = resolveEffectiveNightMode(app.prefs.nightMode)
                        if (AppCompatDelegate.getDefaultNightMode() != next) {
                            AppCompatDelegate.setDefaultNightMode(next)
                            recreate()
                        }
                    }
                }
            }
            contentResolver.registerContentObserver(uri, false, obs)
            nightModeObserver = obs
        } catch (_: Throwable) {
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSpecialIntent(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::settingsContainer.isInitialized && settingsContainer.visibility == View.VISIBLE) {
            showSettings(false)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun handleSpecialIntent(launchIntent: Intent?) {
        if (launchIntent?.action == "com.lynkco.carlink.ACTION_RESET_DIM") {
            app.clusterController.resetDimLock()
        }
    }

    override fun onStart() {
        super.onStart()
        syncSharedThemeIfNeeded()
        app.carLinkManager.addListener(this)
        uiLogs.clear()
        app.carLinkManager.snapshotLogs().takeLast(100).forEach { uiLogs.addLast(it) }
        tvLogs.text = uiLogs.joinToString("\n")
        scrollLogsToBottom()
    }

    override fun onResume() {
        super.onResume()
        // 无线资源（热点 / P2P / 系统蓝牙广播 / 无线会话）四端共用一份：进 CarLink 先拿到使用权，
        // 顺带把 HiCar / CarPlay / 亿连 那侧真停掉，别两边同时占着 Wi-Fi 和蓝牙。
        io.github.gcbond.openhc.common.WirelessResourceHub.acquire(
            io.github.gcbond.openhc.common.WirelessResourceHub.CARLINK,
        )
        ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        // 外置蓝牙归公共管理器统一排号：进 CarLink 就先拿到 dongle（顺带把 HiCar / CarPlay
        // 那侧的栈真停掉），别再让两套栈各自 claimInterface 互相踢。
        // 走系统蓝牙时（公共设置里没开外置蓝牙）不要抢，否则会把正在用的另一入口白掐掉。
        if (BluetoothPrefs.external(this)) {
            io.github.gcbond.openhc.common.ExternalBtHub.acquire(io.github.gcbond.openhc.common.ExternalBtHub.CARLINK)
        }
        app.clusterController.startMonitoring()
        app.carLinkManager.ensureStarted()
        app.carLinkManager.ensureWirelessReady()
        // 从系统设置里补授「附近的设备」后回到页面，这里补一次广播，不用等 60 秒看门狗。
        if (bluetoothPermissionsGranted()) {
            app.carLinkManager.retryPairingBroadcast()
        }
        updateModeSummaryText()
    }

    override fun onStop() {
        app.carLinkManager.removeListener(this)
        // 点「‹ 首页」是 finish()，老车机上 onDestroy 不一定及时：这里就把 dongle 栈停掉、
        // 归还外置蓝牙，别让 CarLink 在后台继续占着 USB 口和 2.4G。
        // 只是被别的界面盖住（没有 finish）时不动，避免把正在投屏的会话掐掉。
        if (isFinishing) releaseDongle()
        super.onStop()
    }

    /**
     * Android 4.1–4.4 的系统蓝牙没有 BLE 广播能力（GATT 服务端 API 18、广播器 API 21），
     * 这些版本上 CarLink 改走经典蓝牙（RFCOMM）握手，和 HiCar 在老车机上的做法一致。
     * 页面上如实说明一句，另外给出外置蓝牙这条备选。
     */
    private fun legacyBleHint(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) return null
        if (BluetoothPrefs.external(this)) return null
        return "本机 Android ${Build.VERSION.RELEASE} 系统蓝牙没有 BLE 广播，已改用经典蓝牙(RFCOMM)握手：" +
            "请先在手机蓝牙设置里配对车机再打开 CarWith；若仍搜不到车机，可在首页「公共设置」打开「外置蓝牙」并插上适配器"
    }

    /** 停掉 CarLink 的协议栈并归还外置蓝牙（幂等，重复调用无副作用）。 */
    private fun releaseDongle() {        runCatching { app.carLinkManager.stop() }
        io.github.gcbond.openhc.common.ExternalBtHub.shutdown(
            io.github.gcbond.openhc.common.ExternalBtHub.CARLINK,
        )
        io.github.gcbond.openhc.common.WirelessResourceHub.shutdown(
            io.github.gcbond.openhc.common.WirelessResourceHub.CARLINK,
        )
    }

    override fun onStateChanged(state: CarLinkState) {
        tvCarName.text = "${state.deviceName} · 安卓手机互联"
        renderPinDigits(state.pinCode)
        val isLinked = state.phase == LinkPhase.CONNECTED || state.phase == LinkPhase.CASTING
        tvHeroTitle.text = if (isLinked) {
            "手机已连接 · 随时进入投屏"
        } else {
            "无线连接您的手机"
        }
        tvPhaseBadge.text = state.phase.label
        tvPhaseBadge.setTextColor(
            when (state.phase) {
                LinkPhase.CASTING, LinkPhase.CONNECTED -> ContextCompat.getColor(this, R.color.oem_success)
                LinkPhase.ERROR -> ContextCompat.getColor(this, R.color.oem_error)
                LinkPhase.CONNECTING -> ContextCompat.getColor(this, R.color.oem_warning)
                else -> ContextCompat.getColor(this, R.color.oem_info)
            }
        )
        tvStatusDetail.text = if (isLinked) {
            state.statusDetail
        } else {
            legacyBleHint()
                ?: "打开手机「智慧车联 / CarWith / Car+」，搜索 ${state.deviceName} 并输入下方配对码"
        }
        tvClusterDisplay.text = "副屏状态：${state.clusterDisplayLabel}"
        tvVideoTarget.text = "当前流向：${state.videoTarget.label}" +
            if (state.activeAppName.isNotEmpty()) " (${state.activeAppName})" else ""
        tvWirelessBandBadge.text = app.carLinkManager.currentBandLabel()
        findViewById<TextView>(R.id.tvBleChannelNote).text =
            "已配对手机上车后将自动无感回连 · 边缘滑动可临时呼出系统栏 · BLE：${app.carLinkManager.bleChannelLabel()}"
        tvDiagSummary.text = "状态: ${state.phase.label}  |  配对码: ${state.pinCode}  |  模式: ${app.carLinkManager.effectiveVivoDesktopMode().label}  |  副屏: ${state.clusterDisplayLabel}"
        val scheme3Allowed = !app.carLinkManager.isSessionActive() || app.carLinkManager.isDualStreamSession()
        val rbFusion = findViewById<RadioButton>(R.id.rbVivoFusionMap)
        rbFusion.isEnabled = scheme3Allowed
        rbFusion.alpha = if (scheme3Allowed) 1.0f else 0.45f
        if (!scheme3Allowed && rbFusion.isChecked) {
            findViewById<RadioButton>(R.id.rbVivoLauncherCard).isChecked = true
        }
        updateModeSummaryText()

        val active = app.clusterController.isProjectionActive()
        btnToggleCluster.text = if (active) "关闭仪表投地图" else "开启仪表投地图"
        btnDisconnect.isEnabled = isLinked
        btnDisconnect.alpha = if (isLinked) 1.0f else 0.45f
    }

    private fun renderPinDigits(pin: String) {
        val clean = pin.trim().padEnd(6, '-')
        for (i in 0 until 6) {
            pinDigitViews[i].text = clean[i].toString()
        }
    }

    private fun updateModeSummaryText() {
        val eff = app.carLinkManager.effectiveVivoDesktopMode()
        val suffix = if (app.carLinkManager.isSessionActive() && !app.carLinkManager.isDualStreamSession()) {
            "（1.x 协议已锁定方案 2）"
        } else {
            ""
        }
        tvModeSummary.text = "当前互联模式：${eff.label}$suffix"
    }

    override fun onLogAppended(line: String) {
        if (uiLogs.size >= 120) uiLogs.removeFirst()
        uiLogs.addLast(line)
        tvLogs.text = uiLogs.joinToString("\n")
        scrollLogsToBottom()
    }

    override fun onSessionReadyForProjection() {
        startActivity(Intent(this, ProjectionActivity::class.java))
    }

    private fun showSettings(show: Boolean, initialTab: Int? = null) {
        homeContainer.visibility = if (show) View.GONE else View.VISIBLE
        settingsContainer.visibility = if (show) View.VISIBLE else View.GONE
        if (show && initialTab != null) {
            selectTab(initialTab)
        }
        if (!show) {
            updateModeSummaryText()
        }
    }

    private fun bindViews() {
        homeContainer = findViewById(R.id.homeContainer)
        settingsContainer = findViewById(R.id.settingsContainer)
        btnCloseSettings = findViewById(R.id.btnCloseSettings)
        modeSummaryCard = findViewById(R.id.modeSummaryCard)

        tabBtnConnect = findViewById(R.id.tabBtnConnect)
        tabBtnCluster = findViewById(R.id.tabBtnCluster)
        tabBtnDiag = findViewById(R.id.tabBtnDiag)

        pageConnect = findViewById(R.id.pageConnect)
        pageCluster = findViewById(R.id.pageCluster)
        pageDiag = findViewById(R.id.pageDiag)

        tvCarName = findViewById(R.id.tvCarName)
        tvHeroTitle = findViewById(R.id.tvHeroTitle)
        pinDigitViews = listOf(
            findViewById(R.id.tvPin0),
            findViewById(R.id.tvPin1),
            findViewById(R.id.tvPin2),
            findViewById(R.id.tvPin3),
            findViewById(R.id.tvPin4),
            findViewById(R.id.tvPin5),
        )
        tvPhaseBadge = findViewById(R.id.tvPhaseBadge)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvVideoTarget = findViewById(R.id.tvVideoTarget)
        tvWirelessBandBadge = findViewById(R.id.tvWirelessBandBadge)
        tvModeSummary = findViewById(R.id.tvModeSummary)

        btnRefreshPin = findViewById(R.id.btnRefreshPin)
        btnOpenProjection = findViewById(R.id.btnOpenProjection)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        btnSaveName = findViewById(R.id.btnSaveName)
        etCarName = findViewById(R.id.etCarName)
        rgWirelessMode = findViewById(R.id.rgWirelessMode)
        rgChannel24g = findViewById(R.id.rgChannel24g)
        rgPrimaryFps = findViewById(R.id.rgPrimaryFps)
        rgVivoDesktopMode = findViewById(R.id.rgVivoDesktopMode)
        swImmersiveFullscreen = findViewById(R.id.swImmersiveFullscreen)
        swCompat10 = findViewById(R.id.swCompat10)
        swForceUdpRtp = findViewById(R.id.swForceUdpRtp)
        swAutoStartOnBoot = findViewById(R.id.swAutoStartOnBoot)

        tvClusterDisplay = findViewById(R.id.tvClusterDisplay)
        rgClusterMode = findViewById(R.id.rgClusterMode)
        rgClusterTheme = findViewById(R.id.rgClusterTheme)
        swAutoMapCluster = findViewById(R.id.swAutoMapCluster)
        swAmapCompat = findViewById(R.id.swAmapCompat)
        sbClusterZoom = findViewById(R.id.sbClusterZoom)
        tvClusterZoomVal = findViewById(R.id.tvClusterZoomVal)
        sbClusterOffsetX = findViewById(R.id.sbClusterOffsetX)
        tvClusterOffsetXVal = findViewById(R.id.tvClusterOffsetXVal)
        sbClusterOffsetY = findViewById(R.id.sbClusterOffsetY)
        tvClusterOffsetYVal = findViewById(R.id.tvClusterOffsetYVal)
        swClusterVignette = findViewById(R.id.swClusterVignette)
        btnResetClusterViewport = findViewById(R.id.btnResetClusterViewport)
        btnToggleCluster = findViewById(R.id.btnToggleCluster)
        btnResetDim = findViewById(R.id.btnResetDim)

        tvDiagSummary = findViewById(R.id.tvDiagSummary)
        tvLogs = findViewById(R.id.tvLogs)
        logScroll = findViewById(R.id.logScroll)
        btnExportDiag = findViewById(R.id.btnExportDiag)
        btnClearLogs = findViewById(R.id.btnClearLogs)
        btnTestNavi = findViewById(R.id.btnTestNavi)
        btnRefreshWirelessDiag = findViewById(R.id.btnRefreshWirelessDiag)
        tvWirelessDiag = findViewById(R.id.tvWirelessDiag)
        findViewById<TextView>(R.id.tvSidebarVersion).text =
            "Android 5.1 Legacy · v${com.lynkco.carlink.BuildConfig.VERSION_NAME}"
    }

    private fun initControlValues() {
        val p = app.prefs
        etCarName.setText(p.carName)

        when (p.wirelessMode) {
            WirelessMode.SOFTAP_AND_P2P -> findViewById<RadioButton>(R.id.rbModeBoth).isChecked = true
            WirelessMode.SOFTAP_ONLY -> findViewById<RadioButton>(R.id.rbModeSoftAp).isChecked = true
            WirelessMode.P2P_ONLY -> findViewById<RadioButton>(R.id.rbModeP2p).isChecked = true
        }

        when (p.wifi24gChannel) {
            1 -> findViewById<RadioButton>(R.id.rbCh1).isChecked = true
            6 -> findViewById<RadioButton>(R.id.rbCh6).isChecked = true
            11 -> findViewById<RadioButton>(R.id.rbCh11).isChecked = true
            else -> findViewById<RadioButton>(R.id.rbCh149).isChecked = true
        }

        if (p.fps <= 30) {
            findViewById<RadioButton>(R.id.rbFps30).isChecked = true
        } else {
            findViewById<RadioButton>(R.id.rbFps60).isChecked = true
        }

        when (p.clusterMapMode) {
            ClusterMapMode.VIDEO_MAP -> findViewById<RadioButton>(R.id.rbClusterVideo).isChecked = true
            ClusterMapMode.NAVI_CARD -> findViewById<RadioButton>(R.id.rbClusterCard).isChecked = true
        }

        when (p.clusterTheme) {
            ClusterTheme.FIGHTER_HUD -> findViewById<RadioButton>(R.id.rbThemeFighter).isChecked = true
            ClusterTheme.NORDIC_ZEN -> findViewById<RadioButton>(R.id.rbThemeZen).isChecked = true
            ClusterTheme.CYBER_MECHA -> findViewById<RadioButton>(R.id.rbThemeCyber).isChecked = true
            ClusterTheme.GT_TWIN_DIAL -> findViewById<RadioButton>(R.id.rbThemeGtDial).isChecked = true
        }

        when (p.vivoDesktopMode) {
            VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD -> findViewById<RadioButton>(R.id.rbVivoLauncherCard).isChecked = true
            VivoDesktopMode.FUSION_APPS_CLUSTER_MAP -> findViewById<RadioButton>(R.id.rbVivoFusionMap).isChecked = true
        }

        swImmersiveFullscreen.isChecked = p.immersiveFullscreen
        swAutoMapCluster.isChecked = p.autoRouteMapToCluster
        swAmapCompat.isChecked = p.sendAmapFirstFrameCompat
        swCompat10.isChecked = p.protocolCompat10
        swForceUdpRtp.isChecked = p.forceUdpRtp
        swAutoStartOnBoot.isChecked = p.autoStartOnBoot

        syncClusterSlidersWithPrefs()
        updateModeSummaryText()
    }

    private fun syncClusterSlidersWithPrefs() {
        val p = app.prefs
        sbClusterZoom.progress = (p.clusterZoomPercent - 80).coerceIn(0, 140)
        tvClusterZoomVal.text = "${p.clusterZoomPercent}%"

        sbClusterOffsetX.progress = (p.clusterOffsetX + 450).coerceIn(0, 900)
        tvClusterOffsetXVal.text = "${p.clusterOffsetX} px"

        sbClusterOffsetY.progress = (p.clusterOffsetY + 300).coerceIn(0, 600)
        tvClusterOffsetYVal.text = "${p.clusterOffsetY} px"

        swClusterVignette.isChecked = p.clusterVignetteEnabled
    }

    private fun selectTab(activeTab: Int) {
        pageConnect.visibility = if (activeTab == 0) View.VISIBLE else View.GONE
        pageCluster.visibility = if (activeTab == 1) View.VISIBLE else View.GONE
        pageDiag.visibility = if (activeTab == 2) View.VISIBLE else View.GONE

        val activeBg = ContextCompat.getDrawable(this, R.drawable.bg_oem_btn_primary)
        val inactiveBg = ContextCompat.getDrawable(this, R.drawable.bg_oem_btn_secondary)
        val activeTextColor = ContextCompat.getColor(this, R.color.oem_accent_on)
        val inactiveTextColor = ContextCompat.getColor(this, R.color.oem_text_sub)

        tabBtnConnect.background = if (activeTab == 0) activeBg else inactiveBg
        tabBtnConnect.setTextColor(if (activeTab == 0) activeTextColor else inactiveTextColor)

        tabBtnCluster.background = if (activeTab == 1) activeBg else inactiveBg
        tabBtnCluster.setTextColor(if (activeTab == 1) activeTextColor else inactiveTextColor)

        tabBtnDiag.background = if (activeTab == 2) activeBg else inactiveBg
        tabBtnDiag.setTextColor(if (activeTab == 2) activeTextColor else inactiveTextColor)

        if (activeTab == 2) {
            refreshWirelessDiagnostics()
        }
    }

    private fun bindActions() {
        // 合并版：左上角「‹ 首页」与右上角主题/设置控件都走四端统一的 HubChrome / HubNav。
        val header = findViewById<LinearLayout>(R.id.topHeader)
        val oldBack = findViewById<View>(R.id.btnBackHome)
        val backIndex = header.indexOfChild(oldBack)
        header.removeViewAt(backIndex)
        header.addView(
            io.github.gcbond.openhc.common.HubNav.backChip(this) {
                if (settingsContainer.isShown) showSettings(false) else finish()
            },
            backIndex,
            oldBack.layoutParams,
        )

        val chromeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chromeRow.addView(
            io.github.gcbond.openhc.common.HubChrome.themePill(this) { dark ->
                renderedDark = dark
                val target = nightModeOf(dark)
                app.prefs.nightMode = target
                AppCompatDelegate.setDefaultNightMode(target)
            },
        )
        val gear = io.github.gcbond.openhc.common.HubChrome.settingsButton(this) { showSettings(true, initialTab = 0) }
        chromeRow.addView(
            gear,
            (gear.layoutParams as LinearLayout.LayoutParams).apply {
                leftMargin = io.github.gcbond.openhc.common.HubChrome.dp(this@MainActivity, 10)
            },
        )
        findViewById<FrameLayout>(R.id.chromeHost).addView(chromeRow)

        modeSummaryCard.setOnClickListener { showSettings(true, initialTab = 0) }
        btnCloseSettings.setOnClickListener { showSettings(false) }

        tabBtnConnect.setOnClickListener { selectTab(0) }
        tabBtnCluster.setOnClickListener { selectTab(1) }
        tabBtnDiag.setOnClickListener { selectTab(2) }

        btnRefreshPin.setOnClickListener {
            app.carLinkManager.refreshPairing()
        }
        btnOpenProjection.setOnClickListener {
            startActivity(Intent(this, ProjectionActivity::class.java))
        }
        btnDisconnect.setOnClickListener {
            app.carLinkManager.disconnectSession()
        }
        btnExportDiag.setOnClickListener { exportDiagnostics() }
        btnRefreshWirelessDiag.setOnClickListener { refreshWirelessDiagnostics() }
        btnClearLogs.setOnClickListener {
            uiLogs.clear()
            tvLogs.text = ""
        }
        btnSaveName.setOnClickListener {
            val name = etCarName.text?.toString().orEmpty().trim()
            if (name.isNotEmpty()) {
                app.prefs.carName = name
                app.carLinkManager.refreshPairing()
                Toast.makeText(this, "车机名已更新为 $name", Toast.LENGTH_SHORT).show()
            }
        }

        swImmersiveFullscreen.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.immersiveFullscreen = isChecked
            ImmersiveHelper.apply(this, isChecked)
        }

        rgWirelessMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbModeSoftAp -> WirelessMode.SOFTAP_ONLY
                R.id.rbModeP2p -> WirelessMode.P2P_ONLY
                else -> WirelessMode.SOFTAP_AND_P2P
            }
            app.carLinkManager.updateWirelessConfig(mode = mode)
        }

        rgChannel24g.setOnCheckedChangeListener { _, checkedId ->
            val ch = when (checkedId) {
                R.id.rbCh1 -> 1
                R.id.rbCh6 -> 6
                R.id.rbCh11 -> 11
                else -> 149
            }
            app.carLinkManager.updateWirelessConfig(channel = ch)
            tvWirelessBandBadge.text = app.carLinkManager.currentBandLabel()
        }

        rgPrimaryFps.setOnCheckedChangeListener { _, checkedId ->
            val nextFps = if (checkedId == R.id.rbFps30) 30 else 60
            if (app.prefs.fps != nextFps) {
                app.prefs.fps = nextFps
                app.carLinkManager.appendLog("主屏投屏帧率已切换 -> ${nextFps} FPS（重连生效）")
                Toast.makeText(this, "主屏帧率已设为 ${nextFps} FPS（下次重连生效）", Toast.LENGTH_SHORT).show()
            }
        }

        rgClusterMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.rbClusterCard) {
                ClusterMapMode.NAVI_CARD
            } else {
                ClusterMapMode.VIDEO_MAP
            }
            app.clusterController.setMode(mode)
        }

        rgClusterTheme.setOnCheckedChangeListener { _, checkedId ->
            val theme = when (checkedId) {
                R.id.rbThemeZen -> ClusterTheme.NORDIC_ZEN
                R.id.rbThemeCyber -> ClusterTheme.CYBER_MECHA
                R.id.rbThemeGtDial -> ClusterTheme.GT_TWIN_DIAL
                else -> ClusterTheme.FIGHTER_HUD
            }
            app.clusterController.setTheme(theme)
        }

        rgVivoDesktopMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.rbVivoFusionMap) {
                VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
            } else {
                VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD
            }
            val applied = app.carLinkManager.setVivoDesktopMode(mode)
            if (!applied && mode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP) {
                findViewById<RadioButton>(R.id.rbVivoLauncherCard).isChecked = true
                Toast.makeText(this, "当前 1.x 协议手机仅支持方案 2，不支持切换到方案 3", Toast.LENGTH_SHORT).show()
            }
            updateModeSummaryText()
            if (mode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD || !applied) {
                findViewById<RadioButton>(R.id.rbClusterCard).isChecked = true
            } else {
                findViewById<RadioButton>(R.id.rbClusterVideo).isChecked = true
            }
        }

        swAutoMapCluster.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.autoRouteMapToCluster = isChecked
        }

        swAmapCompat.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.sendAmapFirstFrameCompat = isChecked
        }

        swCompat10.setOnCheckedChangeListener { _, isChecked ->
            app.carLinkManager.setProtocolCompat10(isChecked)
        }

        swForceUdpRtp.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.forceUdpRtp = isChecked
            app.carLinkManager.appendLog("视频 RTP 承载 -> ${if (isChecked) "UDP(调试)" else "自动/小米TCP"}")
        }

        swAutoStartOnBoot.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.autoStartOnBoot = isChecked
            app.carLinkManager.appendLog("开机自启设置已更新 -> $isChecked")
        }

        sbClusterZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val zoom = progress + 80
                    tvClusterZoomVal.text = "$zoom%"
                    app.clusterController.updateClusterViewport(zoomPercent = zoom)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        sbClusterOffsetX.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val x = progress - 450
                    tvClusterOffsetXVal.text = "$x px"
                    app.clusterController.updateClusterViewport(offsetX = x)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        sbClusterOffsetY.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val y = progress - 300
                    tvClusterOffsetYVal.text = "$y px"
                    app.clusterController.updateClusterViewport(offsetY = y)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        swClusterVignette.setOnCheckedChangeListener { _, isChecked ->
            app.clusterController.updateClusterViewport(vignetteEnabled = isChecked)
        }

        btnResetClusterViewport.setOnClickListener {
            app.clusterController.resetClusterViewport()
            syncClusterSlidersWithPrefs()
            Toast.makeText(this, "副屏校准已恢复默认", Toast.LENGTH_SHORT).show()
        }

        btnToggleCluster.setOnClickListener {
            if (app.clusterController.isProjectionActive()) {
                app.clusterController.disableClusterProjection()
            } else {
                app.clusterController.enableClusterProjection("设置页手动触发")
            }
        }

        btnResetDim.setOnClickListener {
            app.clusterController.resetDimLock()
            Toast.makeText(this, "已发送强制退出仪表投屏指令", Toast.LENGTH_SHORT).show()
        }

        btnTestNavi.setOnClickListener {
            app.carLinkManager.injectDemoNavigationForTest()
            if (!app.clusterController.isProjectionActive()) {
                app.clusterController.enableClusterProjection("模拟导航测试")
            }
        }
    }

    private fun bluetoothPermissionsGranted(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 31) return true
        return listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE,
        ).all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
        )
        if (android.os.Build.VERSION.SDK_INT <= 28) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        // 安卓 12 起蓝牙分成「附近的设备」三个运行时权限：少了 BLUETOOTH_ADVERTISE 广播发不出去、
        // 少了 BLUETOOTH_CONNECT GATT 服务注册不上，手机就永远看不到车、也不会弹 CarWith 窗口。
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        // 安卓 13 起 Wi-Fi P2P / 热点归到「附近的 WiFi 设备」。没这个权限时 createGroup 只会回 reason=0，
        // 手机按配对码连上来却永远建不成组 —— 表现就是「弹窗有了、输码连不上」。
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            perms.add("android.permission.NEARBY_WIFI_DEVICES")
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_RUNTIME)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RUNTIME) {
            // 授权后立刻重开 BLE 广播，不然要等 60 秒看门狗，手机侧一直看不到车。
            app.carLinkManager.retryPairingBroadcast()
            val denied = permissions.filterIndexed { i, _ -> grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
            if (denied.any { it.contains("BLUETOOTH") }) {
                Toast.makeText(this, "蓝牙权限被拒绝，手机将搜不到本车机（可在系统设置里重新授予「附近的设备」）", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun scrollLogsToBottom() {
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun refreshWirelessDiagnostics() {
        if (!::tvWirelessDiag.isInitialized || !::btnRefreshWirelessDiag.isInitialized) return
        btnRefreshWirelessDiag.isEnabled = false
        tvWirelessDiag.text = "正在收集 BLE / Wi-Fi / P2P / 解码能力…"
        val appCtx = applicationContext
        Thread({
            val environment = runCatching {
                WirelessDiagnostics.collect(appCtx, app.prefs)
            }.getOrElse {
                "无线环境信息收集失败: ${it.javaClass.simpleName}: ${it.message}"
            }
            val runtime = runCatching {
                app.carLinkManager.buildWirelessDiagnosticSnapshot()
            }.getOrElse {
                "运行时无线状态收集失败: ${it.javaClass.simpleName}: ${it.message}"
            }
            val text = "$environment\n$runtime"
            runOnUiThread {
                btnRefreshWirelessDiag.isEnabled = true
                tvWirelessDiag.text = text
            }
        }, "WirelessDiag").start()
    }

    private fun exportDiagnostics() {
        if (!btnExportDiag.isEnabled) return
        btnExportDiag.isEnabled = false
        btnExportDiag.text = "导出中…"
        Toast.makeText(this, "正在收集诊断信息…", Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
        Thread({
            val result = DiagnosticExporter.export(appCtx, app.carLinkManager, app.prefs)
            runOnUiThread {
                btnExportDiag.isEnabled = true
                btnExportDiag.text = "导出诊断包"
                if (result.path != null) {
                    app.carLinkManager.appendLog("诊断包已导出: ${result.path}")
                    Toast.makeText(this, "诊断包已导出：${result.path}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "导出失败：${result.error}", Toast.LENGTH_LONG).show()
                }
            }
        }, "DiagExport").start()
    }

    companion object {
        private const val KEY_SETTINGS_OPEN = "settings_open"
        private const val KEY_SETTINGS_TAB = "settings_tab"
        private const val REQ_RUNTIME = 1001
    }
}
