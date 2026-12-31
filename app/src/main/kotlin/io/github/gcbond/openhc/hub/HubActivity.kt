package io.github.gcbond.openhc.hub

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.common.Brand
import io.github.gcbond.openhc.common.BluetoothPrefs
import io.github.gcbond.openhc.common.HubChrome
import io.github.gcbond.openhc.common.HubNav
import io.github.gcbond.openhc.common.HubSettings
import io.github.gcbond.openhc.common.LineIconView
import io.github.gcbond.openhc.common.ThemePrefs
import io.github.gcbond.openhc.ui.Glyphs
import io.github.gcbond.openhc.update.UpdateManager
import com.shilapi.diplay.lite.MainActivity as CarPlayMainActivity

/**
 * 合并版入口：一个 APK 里放了三套手机互联接收端，这里让车主选用哪一套。
 *
 * - HiCar（OpenHC）：华为/荣耀手机，有线 USB 或无线（蓝牙 + 车机热点）。
 * - CarPlay（DiPlay Lite）：iPhone，有线 USB 或无线。
 * - CarLink（LynkcoCarLink）：安卓手机互联，只走无线（BLE + Wi-Fi P2P），API 22 起显示。
 *
 * 界面全部用代码画，不引 XML/Compose：minSdk 16，安卓 4.1 的老车机也要能跑。
 * 配色走 [Brand]，深/浅由 [ThemePrefs] 统一决定 —— 各端共用这一份偏好。
 */
class HubActivity : Activity() {

    /** 上一次画出来的深浅：从 HiCar / CarPlay 里切完主题回来时，靠它判断要不要整页重画。 */
    private var renderedDark = true

    /** 当前停在入口页还是右上角的设置页。 */
    private var showingSettings = false

    // 软件更新卡片里的几行文字；切到别的页面时 view 被回收成 null，刷新前判空。
    private var updateStatusView: TextView? = null
    private var updateActionView: TextView? = null
    private var updateNoteView: TextView? = null
    private var updateAutoView: TextView? = null
    private var updateBackgroundView: TextView? = null
    /** 已经弹过窗的版本 tag，避免每次回首页都重复弹。 */
    private var promptedUpdateTag: String? = null
    private var updateDialog: android.app.Dialog? = null
    /** 「立即更新」走前台：显示下载进度框；「后台更新」不打扰，只在下载完后自动拉起安装器（由 UpdateManager 负责）。 */
    private var foregroundDownload = false
    private var updateProgressDialog: android.app.Dialog? = null
    private var updateProgressBar: android.widget.ProgressBar? = null
    private var updateProgressText: TextView? = null
    private var updateProgressTag: String = ""

    private val updateListener = object : UpdateManager.Listener {
        override fun onUpdateState(state: UpdateManager.State) = onUpdateStateChanged(state)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.load(this)
        showingSettings = HubSettings.requested(intent) != null
        render()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (HubSettings.requested(intent) != null) {
            showingSettings = true
            runCatching { updateDialog?.dismiss() }
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        // 回到首页 = 离开上一个接收端：外置蓝牙由公共管理器统一收尾，别让 CarLink / CarPlay
        // 的 dongle 栈在后台一直占着 USB 口和 2.4G（占着的话再进别的入口必然「接口被占用」）。
        io.github.gcbond.openhc.common.ExternalBtHub.onHomeShown()
        // 无线资源（热点 / P2P / 系统蓝牙广播 / 无线会话）同理：回到首页统一把当前持有者停掉，
        // 别让上一端在后台继续占着 Wi-Fi 和蓝牙。
        io.github.gcbond.openhc.common.WirelessResourceHub.onHomeShown()
        // 自动更新：回到首页时若距上次检查超过 24 小时，后台静默检查一次；有新版只在设置页提示。
        UpdateManager.addListener(updateListener)
        UpdateManager.autoCheckIfDue()
        // 之前被「允许安装未知应用」拦过：用户授权回来时自动接着装。
        UpdateManager.retryInstallOnResume(this)
        // 三个界面共用 ThemePrefs，别的界面切过就得跟着重画，否则停在入口页会看见旧配色。
        if (renderedDark != ThemePrefs.dark) render()
    }

    override fun onPause() {
        UpdateManager.removeListener(updateListener)
        foregroundDownload = false
        dismissUpdateProgress()
        super.onPause()
    }

    @Deprecated("安卓 4.x 上没有 OnBackPressedDispatcher")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        // 设置页按返回键先回入口页，别直接退出应用。
        if (showingSettings) {
            showingSettings = false
            render()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun render() {
        renderedDark = ThemePrefs.dark
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Brand.Bg)
            setPadding(dp(24), dp(28), dp(24), dp(24))
        }

        // 标题行：入口页是方向盘图标（代表车机互联，不偏向任何一端），设置页是「‹ 首页」；
        // 右边是深浅色切换 + 设置图标。
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (showingSettings) {
            head.addView(HubNav.backChip(this) {
                showingSettings = false
                render()
            })
        } else {
            head.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER
                background = rounded(Brand.AccentStrong, dp(12).toFloat())
                addView(LineIconView(this@HubActivity, Glyphs.Wheel, Brand.OnAccent, dp(24)))
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        titles.addView(TextView(this).apply {
            text = if (showingSettings) "设置" else "车机互联"
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Title
            typeface = Typeface.DEFAULT_BOLD
        })
        if (showingSettings) {
            titles.addView(TextView(this).apply {
                text = "公共选项与各端设置"
                setTextColor(Brand.Sub)
                textSize = HubChrome.Type.Caption
                setPadding(0, dp(3), 0, 0)
            })
        }
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(HubChrome.themePill(this) { render() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { rightMargin = dp(10) })
        if (!showingSettings) {
            // 不覆盖卡片自带的 44×44 宽高，否则背景胶囊会被压成和图标一样大。
            actions.addView(HubChrome.settingsButton(this) {
                showingSettings = true
                render()
            })
        }
        head.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(View(this).apply { setBackgroundColor(Brand.Line) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(18)
                bottomMargin = dp(18)
            })

        if (showingSettings) {
            root.addView(publicSettingsCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) })

            root.addView(endpointSettingsCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) })

            root.addView(versionInfoCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) })

            root.addView(updateCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        } else {
            // 入口卡片宽度自适应：一行放得下多张就并排，窄屏自动换行。
            val entries = CardFlowLayout(this).apply {
                addView(entry(
                    badge = "H",
                    badgeColor = Brand.AccentStrong,
                    title = "HiCar",
                    desc = "华为 / 荣耀手机 · USB 数据线或无线连接",
                ) {
                    startActivity(Intent(this@HubActivity, io.github.gcbond.openhc.MainActivity::class.java))
                })

                addView(entry(
                    badge = "C",
                    badgeColor = Brand.Positive,
                    title = "CarPlay",
                    desc = "iPhone · USB 数据线或无线连接",
                ) {
                    startActivity(Intent(this@HubActivity, CarPlayMainActivity::class.java))
                })

                // CarLink 只做无线（BLE + Wi-Fi P2P），用到 API 21/22 的能力，
                // 安卓 4.1/4.2 车机上装了也跑不起来，所以低版本直接不给入口。
                if (android.os.Build.VERSION.SDK_INT >= 22) {
                    addView(entry(
                        badge = "L",
                        badgeColor = Brand.Warn,
                        title = "CarLink",
                        desc = "安卓手机互联 · 只走无线（蓝牙 + Wi-Fi 直连）",
                    ) {
                        startActivity(Intent().apply {
                            setClassName(
                                this@HubActivity,
                                "com.lynkco.carlink.ui.MainActivity",
                            )
                        })
                    })

                    // 亿连（EasyConn / CarbitLink）独立入口：与 CarLink 并列，不再塞在 CarLink 里。
                    // 小米 CarWith / 亿连助手扫码 → 车机 Wi-Fi Direct GO → 10930/10922/10921/10920 会话。
                    addView(entry(
                        badge = "E",
                        badgeColor = Brand.AccentStrong,
                        title = "亿连",
                        desc = "小米 CarWith / 亿连助手 · 扫码 / 热点 / Wi-Fi 直连",
                    ) {
                        startActivity(Intent().apply {
                            setClassName(
                                this@HubActivity,
                                "com.carhub.easyconn.ui.EasyConnActivity",
                            )
                        })
                    })
                }
            }
            root.addView(entries, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))

            root.addView(TextView(this).apply {
                text = "各接收端只开一个：同时开会抢 USB 口、蓝牙和 Wi-Fi。进去以后顶栏「‹ 首页」随时回来。"
                setTextColor(Brand.Sub)
                textSize = HubChrome.Type.Caption
                setPadding(0, dp(12), 0, 0)
            })
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Brand.Bg)
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
    }

    /**
     * 公共设置：各端共用一份的开关放这里，不再各在各的设置页里重复一份。
     * 现在只有「外置蓝牙」——同一颗 USB 蓝牙接收器，HiCar / CarPlay / CarLink 侧共用同一个判断。
     */
    private fun publicSettingsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Brand.Card, dp(16).toFloat(), Brand.Border)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(this).apply {
            text = "公共设置"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        })
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = "外置蓝牙"
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Body
            typeface = Typeface.DEFAULT_BOLD
        })
        texts.addView(TextView(this).apply {
            text = if (BluetoothPrefs.external(this@HubActivity)) {
                "当前：外置 USB 蓝牙接收器（各端共用）"
            } else {
                "当前：车机自带蓝牙（各端共用）"
            }
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(3), 0, 0)
        })
        line.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        line.addView(bluetoothPill(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        card.addView(line)
        card.addView(TextView(this).apply {
            text = "车机的系统蓝牙被厂商锁死、应用层开不了 RFCOMM 时，插一颗 USB 蓝牙接收器再选「外置蓝牙」。"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(8), 0, 0)
        })
        return card
    }

    /**
     * 按端设置：各端专属选项仍由各自页面承载，但统一从这里以同样的卡片入口进入，
     * 顶栏齿轮也走同一份 [HubSettings] 协议，不再让用户在不同页面里翻找。
     */
    private fun endpointSettingsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Brand.Card, dp(16).toFloat(), Brand.Border)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(this).apply {
            text = "按端设置"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        })
        val flow = CardFlowLayout(this)
        flow.addView(entry(
            badge = "H",
            badgeColor = Brand.AccentStrong,
            title = "HiCar 设置",
            desc = "连接、音频、清晰度与网络选项",
        ) {
            HubSettings.open(this@HubActivity, HubSettings.HICAR, "io.github.gcbond.openhc.MainActivity")
        })
        flow.addView(entry(
            badge = "C",
            badgeColor = Brand.Positive,
            title = "CarPlay 设置",
            desc = "USB / 无线、车机输出与方向盘按键",
        ) {
            HubSettings.open(this@HubActivity, HubSettings.CARPLAY, "com.shilapi.diplay.lite.MainActivity")
        })
        if (android.os.Build.VERSION.SDK_INT >= 22) {
            flow.addView(entry(
                badge = "L",
                badgeColor = Brand.Warn,
                title = "CarLink 设置",
                desc = "BLE / Wi-Fi 承载与车机适配",
            ) {
                HubSettings.open(this@HubActivity, HubSettings.CARLINK, "com.lynkco.carlink.ui.MainActivity")
            })
            flow.addView(entry(
                badge = "E",
                badgeColor = Brand.AccentStrong,
                title = "亿连设置",
                desc = "P2P 频段与连接偏好",
            ) {
                HubSettings.open(this@HubActivity, HubSettings.EASYCONN, "com.carhub.easyconn.ui.EasyConnActivity")
            })
        }
        card.addView(flow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) })
        return card
    }

    /** 版本信息：展示合并包的应用版本号与构建号，方便车主核对安装的是哪个版本。 */
    private fun versionInfoCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Brand.Card, dp(16).toFloat(), Brand.Border)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(this).apply {
            text = "版本信息"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = "CarHub 合并版 · " + BuildConfig.VERSION_NAME + "（构建号 " + BuildConfig.VERSION_CODE + "）"
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Pill
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = "由 CarHub（HiCar）、DiPlay Lite（CarPlay）、LynkcoCarLink（CarLink）合并衍生，并内置自研亿连（EasyConn），仅供学习与研究使用。"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(8), 0, 0)
        })
        return card
    }

    /**
     * 软件更新：从 GitHub Releases 检查/下载/安装新版本。
     * 自动检查发现新版会弹窗提示，下载与安装都由用户点按钮触发——车机投屏中安装会杀掉进程，不静默安装。
     */
    private fun updateCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Brand.Card, dp(16).toFloat(), Brand.Border)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(this).apply {
            text = "软件更新"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        })
        val status = TextView(this).apply {
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Body
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(status)
        val note = TextView(this).apply {
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        card.addView(note)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val action = TextView(this).apply {
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnClickListener { onUpdateAction() }
        }
        row.addView(action, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        val background = TextView(this).apply {
            text = "后台更新"
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { startBackgroundUpdate() }
        }
        row.addView(background, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(8) })
        val auto = TextView(this).apply {
            textSize = HubChrome.Type.Caption
            setTextColor(Brand.Sub)
            setPadding(dp(12), 0, 0, 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleAutoUpdateCheck() }
        }
        row.addView(auto, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row)
        card.addView(TextView(this).apply {
            text = "从 GitHub Releases 获取新版本（直连失败自动走镜像）；下载后校验签名与构建号，再由系统安装器确认安装。本软件开源免费，仓库地址：github.com/hollisafk/CarHub"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(10), 0, 0)
        })

        updateStatusView = status
        updateActionView = action
        updateNoteView = note
        updateAutoView = auto
        updateBackgroundView = background
        refreshUpdateUi(UpdateManager.state())
        return card
    }

    private fun refreshUpdateUi(state: UpdateManager.State) {
        val status = updateStatusView ?: return
        val action = updateActionView ?: return
        val note = updateNoteView ?: return
        val auto = updateAutoView ?: return
        val current = BuildConfig.VERSION_NAME
        var statusText = ""
        var actionText = "检查更新"
        var actionEnabled = true
        var noteText: String? = null
        when (state) {
            is UpdateManager.State.Idle -> {
                statusText = "当前版本 $current（构建号 ${BuildConfig.VERSION_CODE}）"
                actionText = "检查更新"
            }
            is UpdateManager.State.Checking -> {
                statusText = "正在检查更新…"
                actionText = "检查中…"
                actionEnabled = false
            }
            is UpdateManager.State.UpToDate -> {
                statusText = "已是最新版本（$current）"
                actionText = "重新检查"
            }
            is UpdateManager.State.Available -> {
                statusText = "发现新版本 ${state.release.tag}（当前 $current）"
                actionText = "下载并安装"
                noteText = state.release.changelog
            }
            is UpdateManager.State.Downloading -> {
                statusText = if (state.percent >= 0) {
                    "正在下载 ${state.release.tag}… ${state.percent}%"
                } else {
                    "正在下载 ${state.release.tag}…"
                }
                actionText = if (state.percent >= 0) "下载中 ${state.percent}%" else "下载中…"
                actionEnabled = false
                noteText = state.release.changelog
            }
            is UpdateManager.State.Ready -> {
                statusText = "${state.release.tag} 已下载并校验通过，等待安装"
                actionText = "安装"
                noteText = state.release.changelog
            }
            is UpdateManager.State.Failed -> {
                statusText = state.message
                actionText = "重试"
            }
        }
        status.text = statusText
        status.setTextColor(if (state is UpdateManager.State.Failed) Brand.Warn else Brand.Text)
        action.text = actionText
        action.isEnabled = actionEnabled
        action.alpha = if (actionEnabled) 1f else 0.55f
        action.background = rounded(
            if (actionEnabled) Brand.AccentStrong else Brand.Input,
            dp(12).toFloat(),
            Brand.Border,
        )
        action.setTextColor(if (actionEnabled) Brand.OnAccent else Brand.Sub)
        if (noteText.isNullOrBlank()) {
            note.visibility = View.GONE
        } else {
            note.visibility = View.VISIBLE
            note.text = if (noteText.length > 1200) noteText.substring(0, 1200) + "…" else noteText
        }
        auto.text = "自动检查：${if (UpdateManager.autoCheck) "开" else "关"}（每天一次）"
        updateBackgroundView?.let { bg ->
            val show = state is UpdateManager.State.Available
            bg.visibility = if (show) View.VISIBLE else View.GONE
            bg.background = rounded(Brand.Input, dp(12).toFloat(), Brand.Border)
            bg.setTextColor(Brand.Text)
        }
    }

    private fun startBackgroundUpdate() {
        if (UpdateManager.state() !is UpdateManager.State.Available) return
        foregroundDownload = false
        UpdateManager.download(autoInstall = true)
        android.widget.Toast.makeText(
            this,
            "已在后台下载更新，完成后自动拉起安装",
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    private fun onUpdateAction() {
        when (UpdateManager.state()) {
            is UpdateManager.State.Available -> {
                foregroundDownload = true
                UpdateManager.download(autoInstall = true)
            }
            is UpdateManager.State.Ready -> installPendingUpdate()
            is UpdateManager.State.Downloading, is UpdateManager.State.Checking -> {}
            else -> UpdateManager.check(manual = true)
        }
    }

    private fun toggleAutoUpdateCheck() {
        UpdateManager.autoCheck = !UpdateManager.autoCheck
        refreshUpdateUi(UpdateManager.state())
    }

    private fun installPendingUpdate() {
        val message = UpdateManager.install(this)
        if (message.isNotEmpty()) {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun onUpdateStateChanged(state: UpdateManager.State) {
        refreshUpdateUi(state)
        when (state) {
            is UpdateManager.State.Available -> promptUpdateIfNeeded(state)
            is UpdateManager.State.Downloading -> if (foregroundDownload) {
                showUpdateProgress(state.release.tag, state.percent)
            }
            is UpdateManager.State.Ready -> {
                foregroundDownload = false
                dismissUpdateProgress()
            }
            is UpdateManager.State.Failed -> {
                foregroundDownload = false
                dismissUpdateProgress()
            }
            else -> {}
        }
    }

    /** 弹窗统一外观：透明窗口 + 宽度占屏 88%，内容卡片用 Brand 配色，和设置页保持一致。 */
    private fun styleDialog(dialog: android.app.Dialog, widthRatio: Float = 0.88f) {
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * widthRatio).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /** 主按钮（蓝底白字）/ 次按钮（卡片底 + 细边框），圆角与首页卡片一致。 */
    private fun updateButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = HubChrome.Type.Body
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = if (primary) {
                rounded(Brand.AccentStrong, dp(12).toFloat())
            } else {
                rounded(Brand.Input, dp(12).toFloat(), Brand.Border)
            }
            setTextColor(if (primary) Brand.OnAccent else Brand.Text)
            setOnClickListener { onClick() }
        }

    private fun showUpdateProgress(tag: String, percent: Int) {
        if (isFinishing) return
        if (updateProgressDialog?.isShowing != true) {
            updateProgressTag = tag
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Brand.Card, dp(18).toFloat(), Brand.Border)
                setPadding(dp(20), dp(18), dp(20), dp(16))
            }
            root.addView(TextView(this).apply {
                text = "正在下载更新"
                setTextColor(Brand.Text)
                textSize = HubChrome.Type.CardTitle
                typeface = Typeface.DEFAULT_BOLD
            })
            val progressText = TextView(this).apply {
                setTextColor(Brand.Sub)
                textSize = HubChrome.Type.Body
                setPadding(0, dp(8), 0, 0)
            }
            root.addView(progressText)
            val bar = android.widget.ProgressBar(
                this,
                null,
                android.R.attr.progressBarStyleHorizontal,
            ).apply {
                max = 100
                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    progressTintList = android.content.res.ColorStateList.valueOf(Brand.AccentStrong)
                }
            }
            root.addView(bar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(6),
            ).apply { topMargin = dp(14) })
            val later = TextView(this).apply {
                text = "转到后台"
                textSize = HubChrome.Type.Caption
                setTextColor(Brand.Accent)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(8), dp(12), dp(8), dp(4))
                setOnClickListener {
                    foregroundDownload = false
                    dismissUpdateProgress()
                }
            }
            root.addView(later, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) })
            updateProgressText = progressText
            updateProgressBar = bar
            val dialog = android.app.Dialog(this)
            styleDialog(dialog)
            dialog.setContentView(root)
            dialog.setCancelable(false)
            dialog.show()
            updateProgressDialog = dialog
        }
        updateProgressBar?.progress = if (percent in 0..100) percent else 0
        updateProgressText?.text = if (percent >= 0) {
            "正在下载 $updateProgressTag… $percent%\n完成后自动拉起系统安装器"
        } else {
            "正在下载 $updateProgressTag…\n完成后自动拉起系统安装器"
        }
    }

    private fun dismissUpdateProgress() {
        runCatching { updateProgressDialog?.dismiss() }
        updateProgressDialog = null
        updateProgressBar = null
        updateProgressText = null
    }

    /**
     * 进首页自动检查到新版本后直接弹窗：立即更新（带进度）/ 后台更新（下完自动装）/ 跳过此版本 / 点空白或返回键稍后再说。
     * 停在设置页时不弹，设置页卡片里本来就有更新入口；跳过的版本记进偏好，下次换新版本再提示。
     */
    private fun promptUpdateIfNeeded(state: UpdateManager.State.Available) {
        if (isFinishing || showingSettings) return
        val release = state.release
        if (UpdateManager.isSkipped(release.tag)) return
        if (promptedUpdateTag == release.tag) return
        if (updateDialog?.isShowing == true) return
        promptedUpdateTag = release.tag
        val changelog = release.changelog.trim()
        val brief = when {
            changelog.isEmpty() -> ""
            changelog.length > 700 -> changelog.substring(0, 700).trimEnd() + "…"
            else -> changelog
        }
        val message = buildString {
            append("当前版本 ").append(BuildConfig.VERSION_NAME)
            append("（构建号 ").append(BuildConfig.VERSION_CODE).append("），最新版本 ")
            append(release.versionName).append("（").append(release.tag).append("）\n")
            if (brief.isNotEmpty()) {
                append("\n").append(brief).append("\n")
            }
            append("\nCarHub 开源免费 · 仓库 github.com/hollisafk/CarHub")
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Brand.Card, dp(18).toFloat(), Brand.Border)
            setPadding(dp(20), dp(18), dp(20), dp(14))
        }
        root.addView(TextView(this).apply {
            text = "软件更新"
            setTextColor(Brand.Accent)
            textSize = HubChrome.Type.Caption
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "发现新版本 ${release.tag}"
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.Title
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(TextView(this).apply {
            text = "当前 ${BuildConfig.VERSION_NAME}（构建号 ${BuildConfig.VERSION_CODE}） → 最新 ${release.versionName}"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(6), 0, 0)
        })
        // 更新说明放进可滚动的小面板：与弹窗底色区分开，长文不把按钮顶出屏幕
        val scroll = android.widget.ScrollView(this).apply {
            background = rounded(Brand.Bg, dp(12).toFloat(), Brand.Line)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val body = TextView(this).apply {
            text = if (brief.isEmpty()) "本次发行未附带更新说明。" else brief
            setTextColor(Brand.Text2)
            textSize = HubChrome.Type.Pill
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        scroll.addView(body)
        val lines = brief.count { it == '\n' } + (brief.length / 18) + 1
        val scrollHeight = (lines * 20).coerceIn(64, 260)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(scrollHeight),
        ).apply { topMargin = dp(12) })
        root.addView(TextView(this).apply {
            text = "CarHub 开源免费 · 仓库 github.com/hollisafk/CarHub"
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            setPadding(0, dp(10), 0, 0)
        })
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        val background = updateButton("后台更新", primary = false) {
            updateDialog?.dismiss()
            updateDialog = null
            foregroundDownload = false
            UpdateManager.download(autoInstall = true)
            android.widget.Toast.makeText(
                this,
                "已在后台下载更新，完成后自动拉起安装",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
        val foreground = updateButton("立即更新", primary = true) {
            updateDialog?.dismiss()
            updateDialog = null
            foregroundDownload = true
            UpdateManager.download(autoInstall = true)
        }
        buttons.addView(background, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(foreground, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(10)
        })
        root.addView(buttons)
        val links = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val later = TextView(this).apply {
            text = "稍后再说"
            textSize = HubChrome.Type.Caption
            setTextColor(Brand.Sub)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(8), dp(10), dp(8), dp(4))
            setOnClickListener {
                updateDialog?.dismiss()
                updateDialog = null
            }
        }
        val skip = TextView(this).apply {
            text = "跳过此版本"
            textSize = HubChrome.Type.Caption
            setTextColor(Brand.Sub)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(8), dp(10), dp(8), dp(4))
            setOnClickListener {
                updateDialog?.dismiss()
                updateDialog = null
                UpdateManager.skipVersion(release.tag)
            }
        }
        links.addView(later, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        links.addView(skip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(links)

        val dialog = android.app.Dialog(this)
        styleDialog(dialog)
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnCancelListener { updateDialog = null }
        dialog.show()
        updateDialog = dialog
    }

    /** 蓝牙来源二选一：改的是公共偏好，HiCar / CarPlay 两侧下次读到的都是这个值。 */
    private fun bluetoothPill(): LinearLayout {
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Brand.Input, dp(18).toFloat(), Brand.Border)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun cell(label: String, selected: Boolean, external: Boolean) {
            pill.addView(TextView(this).apply {
                text = label
                setTextColor(if (selected) Brand.Accent else Brand.Sub)
                textSize = HubChrome.Type.Caption
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                background = if (selected) rounded(Brand.Card, dp(14).toFloat(), Brand.Border) else null
                isClickable = true
                isFocusable = true
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener {
                    if (BluetoothPrefs.external(this@HubActivity) != external) {
                        BluetoothPrefs.setExternal(this@HubActivity, external)
                        // 入口页是蓝牙通道唯一的写入口，切完顺手把状态摆正：
                        // 内置和外置是两颗控制器，旧通道记下的手机地址 / 配对关系切过去就不作数了，先清掉；
                        // 切到车机蓝牙就把接收器那条栈收掉，切到外置就试着把它拉起来（没插就等下次插上）。
                        io.github.gcbond.openhc.usb.UsbBluetooth.forgetSavedConnections(this@HubActivity, keepManualAddress = true)
                        if (external) {
                            io.github.gcbond.openhc.usb.UsbBluetooth.enable(this@HubActivity)
                        } else {
                            io.github.gcbond.openhc.usb.UsbBluetooth.stop()
                        }
                        render()
                    }
                }
            })
        }
        cell("车机蓝牙", !BluetoothPrefs.external(this), false)
        cell("外置蓝牙", BluetoothPrefs.external(this), true)
        return pill
    }


    /**
     * 入口卡片容器：按可用宽度决定一行放几张，宽度够就并排、不够就换行。
     * 用纯 ViewGroup 自己排，不引 Flexbox/Compose，minSdk 16 的老车机也能跑。
     */
    private inner class CardFlowLayout(context: Context) : ViewGroup(context) {
        private val gap = dp(12)
        /** 单张卡片低于这个宽度就不好读了，据此决定每行能放几张。 */
        private val minCardWidth = dp(340)

        override fun generateDefaultLayoutParams(): LayoutParams =
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        private fun columnsFor(width: Int): Int =
            maxOf(1, (width + gap) / (minCardWidth + gap))

        private fun rowCardWidth(width: Int, count: Int): Int =
            (width - gap * (count - 1)) / count

        /** 单卡宽度不超过一列宽：末行不满时保持与上面同宽，不拉成整行长条。 */
        private fun cardWidth(width: Int, count: Int, columns: Int): Int =
            minOf(rowCardWidth(width, count), rowCardWidth(width, columns))

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val columns = columnsFor(width)
            var index = 0
            var totalHeight = 0
            while (index < childCount) {
                val count = minOf(columns, childCount - index)
                val cardWidth = cardWidth(width, count, columns)
                var rowHeight = 0
                for (j in index until index + count) {
                    val child = getChildAt(j)
                    measureChild(
                        child,
                        MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    )
                    rowHeight = maxOf(rowHeight, child.measuredHeight)
                }
                totalHeight += rowHeight + if (index + count < childCount) gap else 0
                index += count
            }
            setMeasuredDimension(width, totalHeight)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // 子 View 坐标相对本容器左上角，不是父容器的 l/t。
            val width = r - l
            val columns = columnsFor(width)
            var index = 0
            var y = 0
            while (index < childCount) {
                val count = minOf(columns, childCount - index)
                val cardWidth = cardWidth(width, count, columns)
                var rowHeight = 0
                var x = 0
                for (j in index until index + count) {
                    val child = getChildAt(j)
                    rowHeight = maxOf(rowHeight, child.measuredHeight)
                    child.layout(x, y, x + cardWidth, y + child.measuredHeight)
                    x += cardWidth + gap
                }
                y += rowHeight + gap
                index += count
            }
        }
    }

    private fun entry(
        badge: String,
        badgeColor: Int,
        title: String,
        desc: String,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Brand.Card, dp(16).toFloat(), Brand.Border)
            isClickable = true
            isFocusable = true
            minimumHeight = dp(96)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setOnClickListener { onClick() }
        }

        row.addView(TextView(this).apply {
            text = badge
            setTextColor(Color.WHITE)
            textSize = HubChrome.Type.CardTitle
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(badgeColor, dp(13).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        })

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        texts.addView(TextView(this).apply {
            text = title
            setTextColor(Brand.Text)
            textSize = HubChrome.Type.CardTitle
            typeface = Typeface.DEFAULT_BOLD
        })
        texts.addView(TextView(this).apply {
            text = desc
            setTextColor(Brand.Sub)
            textSize = HubChrome.Type.Caption
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        return row
    }

    private fun rounded(color: Int, radius: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        stroke?.let { setStroke(dp(1), it) }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()
}
