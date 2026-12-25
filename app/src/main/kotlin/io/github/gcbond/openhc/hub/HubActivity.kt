package io.github.gcbond.openhc.hub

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
import io.github.gcbond.openhc.common.LineIconView
import io.github.gcbond.openhc.common.ThemePrefs
import io.github.gcbond.openhc.ui.Glyphs
import com.shilapi.diplay.lite.MainActivity as CarPlayMainActivity

/**
 * 合并版入口：一个 APK 里放了三套手机互联接收端，这里让车主选用哪一套。
 *
 * - HiCar（OpenHC）：华为/荣耀手机，有线 USB 或无线（蓝牙 + 车机热点）。
 * - CarPlay（DiPlay Lite）：iPhone，有线 USB 或无线。
 * - CarLink（LynkcoCarLink）：安卓手机互联，只走无线（BLE + Wi-Fi P2P），API 22 起显示。
 *
 * 界面全部用代码画，不引 XML/Compose：minSdk 16，安卓 4.1 的老车机也要能跑。
 * 配色走 [Brand]，深/浅由 [ThemePrefs] 统一决定 —— 三端共用这一份偏好。
 */
class HubActivity : Activity() {

    /** 上一次画出来的深浅：从 HiCar / CarPlay 里切完主题回来时，靠它判断要不要整页重画。 */
    private var renderedDark = true

    /** 当前停在入口页还是右上角的设置页。 */
    private var showingSettings = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.load(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        // 回到首页 = 离开上一个接收端：外置蓝牙由公共管理器统一收尾，别让 CarLink / CarPlay
        // 的 dongle 栈在后台一直占着 USB 口和 2.4G（占着的话再进别的入口必然「接口被占用」）。
        io.github.gcbond.openhc.common.ExternalBtHub.onHomeShown()
        // 三个界面共用 ThemePrefs，别的界面切过就得跟着重画，否则停在入口页会看见旧配色。
        if (renderedDark != ThemePrefs.dark) render()
    }

    @Deprecated("Deprecated in Java")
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

        // 标题行：入口页是 HC 图标，设置页是「‹ 首页」；右边是设置图标 + 深浅色切换。
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (showingSettings) {
            head.addView(backToHomeChip())
        } else {
            head.addView(TextView(this).apply {
                text = "HC"
                setTextColor(Brand.OnAccent)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = rounded(Brand.AccentStrong, dp(12).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            })
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        titles.addView(TextView(this).apply {
            text = if (showingSettings) "设置" else "车机互联"
            setTextColor(Brand.Text)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        })
        titles.addView(TextView(this).apply {
            text = if (showingSettings) {
                "三个接收端共用的选项"
            } else {
                "HiCar + CarPlay + CarLink · 任选一个开始"
            }
            setTextColor(Brand.Sub)
            textSize = 12f
            setPadding(0, dp(3), 0, 0)
        })
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(themePill(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { rightMargin = dp(10) })
        if (!showingSettings) {
            actions.addView(settingsButton(), LinearLayout.LayoutParams(
                dp(40), dp(40),
            ).apply { leftMargin = dp(10) })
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

            root.addView(versionInfoCard(), LinearLayout.LayoutParams(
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
                    tag = "HiCar",
                ) {
                    startActivity(Intent(this@HubActivity, io.github.gcbond.openhc.MainActivity::class.java))
                })

                addView(entry(
                    badge = "C",
                    badgeColor = Brand.Positive,
                    title = "CarPlay",
                    desc = "iPhone · USB 数据线或无线连接",
                    tag = "CarPlay",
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
                        tag = "CarLink",
                    ) {
                        startActivity(Intent().apply {
                            setClassName(
                                this@HubActivity,
                                "com.lynkco.carlink.ui.MainActivity",
                            )
                        })
                    })
                }
            }
            root.addView(entries, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))

            root.addView(TextView(this).apply {
                text = "三个接收端只开一个：同时开会抢 USB 口、蓝牙和热点。进去以后顶栏「‹ 首页」随时回来。"
                setTextColor(Brand.Sub)
                textSize = 12f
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
     * 公共设置：三端共用一份的开关放这里，不再各在各的设置页里重复一份。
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
            textSize = 12f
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
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        })
        texts.addView(TextView(this).apply {
            text = if (BluetoothPrefs.external(this@HubActivity)) {
                "当前：外置 USB 蓝牙接收器（三端共用）"
            } else {
                "当前：车机自带蓝牙（三端共用）"
            }
            setTextColor(Brand.Sub)
            textSize = 11.5f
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
            textSize = 11f
            setPadding(0, dp(8), 0, 0)
        })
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
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = "CarHub 合并版 · " + BuildConfig.VERSION_NAME + "（构建号 " + BuildConfig.VERSION_CODE + "）"
            setTextColor(Brand.Text)
            textSize = 13f
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = "由 OpenHC（HiCar）、DiPlay Lite（CarPlay）与 LynkcoCarLink（CarLink）合并衍生，仅供学习与研究使用。"
            setTextColor(Brand.Sub)
            textSize = 11f
            setPadding(0, dp(8), 0, 0)
        })
        return card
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
                textSize = 12.5f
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

    /** 深浅色切换：和两套接收端顶栏上那个太阳/月亮是同一份偏好，切完立即重建入口页。 */
    private fun themePill(): LinearLayout {
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Brand.Card, dp(20).toFloat(), Brand.Border)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun cell(glyph: String, label: String, selected: Boolean, tint: Int, dark: Boolean) {
            pill.addView(TextView(this).apply {
                text = glyph
                setTextColor(if (selected) tint else Brand.Sub)
                textSize = 15f
                gravity = Gravity.CENTER
                background = if (selected) rounded(Brand.Button, dp(16).toFloat()) else null
                isClickable = true
                isFocusable = true
                contentDescription = label
                setOnClickListener {
                    if (ThemePrefs.dark != dark) {
                        ThemePrefs.save(this@HubActivity, dark)
                        render()
                    }
                }
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(34))
            })
        }
        cell("☀", "浅色", !ThemePrefs.dark, Brand.Sun, false)
        cell("☾", "深色", ThemePrefs.dark, Brand.Moon, true)
        return pill
    }

    /** 右上角设置入口：齿轮图标，点进去是公共设置页。 */
    private fun settingsButton(): View {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rounded(Brand.Card, dp(20).toFloat(), Brand.Border)
            isClickable = true
            isFocusable = true
            contentDescription = "设置"
            setOnClickListener {
                showingSettings = true
                render()
            }
        }
        btn.addView(LineIconView(this, Glyphs.Gear, Brand.Text, dp(20)))
        return btn
    }

    /** 设置页左上角「‹ 首页」：只切回入口页，不销毁 Activity。 */
    private fun backToHomeChip(): TextView = TextView(this).apply {
        text = "‹ 首页"
        setTextColor(Brand.Accent)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        includeFontPadding = false
        background = rounded(Brand.Card, dp(18).toFloat(), Brand.Border)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        isClickable = true
        isFocusable = true
        contentDescription = "返回首页"
        setOnClickListener {
            showingSettings = false
            render()
        }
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

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val columns = columnsFor(width)
            var index = 0
            var totalHeight = 0
            while (index < childCount) {
                val count = minOf(columns, childCount - index)
                val cardWidth = rowCardWidth(width, count)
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
                val cardWidth = rowCardWidth(width, count)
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
        tag: String,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Brand.Card, dp(16).toFloat(), Brand.Border)
            isClickable = true
            isFocusable = true
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setOnClickListener { onClick() }
        }

        row.addView(TextView(this).apply {
            text = badge
            setTextColor(Color.WHITE)
            textSize = 19f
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
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        })
        texts.addView(TextView(this).apply {
            text = desc
            setTextColor(Brand.Sub)
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        row.addView(TextView(this).apply {
            text = tag
            setTextColor(Brand.Accent)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(Brand.Input, dp(10).toFloat(), Brand.Border)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(10) })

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
