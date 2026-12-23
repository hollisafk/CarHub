package io.github.gcbond.openhc.hub

import android.app.Activity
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
import io.github.gcbond.openhc.common.ThemePrefs
import com.shilapi.diplay.lite.MainActivity as CarPlayMainActivity

/**
 * 合并版入口：一个 APK 里放了两套手机互联接收端，这里让车主选用哪一套。
 *
 * - 手机互联（OpenHC）：华为/荣耀 HiCar，有线 USB 或无线（蓝牙 + 车机热点）。
 * - CarPlay（DiPlay Lite）：iPhone，有线 USB 或无线。
 *
 * 界面全部用代码画，不引 XML/Compose：minSdk 16，安卓 4.1 的老车机也要能跑。
 * 配色走 [Brand]，深/浅由 [ThemePrefs] 统一决定 —— 在这切了，HiCar 侧和 CarPlay 侧跟着一起变。
 */
class HubActivity : Activity() {

    /** 上一次画出来的深浅：从 HiCar / CarPlay 里切完主题回来时，靠它判断要不要整页重画。 */
    private var renderedDark = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.load(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        // 三个界面共用 ThemePrefs，别的界面切过就得跟着重画，否则停在入口页会看见旧配色。
        if (renderedDark != ThemePrefs.dark) render()
    }

    private fun render() {
        renderedDark = ThemePrefs.dark
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Brand.Bg)
            setPadding(dp(24), dp(28), dp(24), dp(24))
        }

        // 标题行：左图标块 + 标题/副标题，右边版本号 + 深浅色切换。
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "HC"
            setTextColor(Brand.OnAccent)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(Brand.AccentStrong, dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        titles.addView(TextView(this).apply {
            text = "车机互联"
            setTextColor(Brand.Text)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        })
        titles.addView(TextView(this).apply {
            text = "HiCar + CarPlay · 任选一个开始 · v" + BuildConfig.VERSION_NAME.substringBefore("-")
            setTextColor(Brand.Sub)
            textSize = 12f
            setPadding(0, dp(3), 0, 0)
        })
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(themePill(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(View(this).apply { setBackgroundColor(Brand.Line) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(18)
                bottomMargin = dp(18)
            })

        root.addView(entry(
            badge = "H",
            badgeColor = Brand.AccentStrong,
            title = "手机互联 · HiCar",
            desc = "华为 / 荣耀手机 · USB 数据线或无线连接",
            tag = "HiCar",
        ) {
            startActivity(Intent(this, io.github.gcbond.openhc.MainActivity::class.java))
        })

        root.addView(entry(
            badge = "C",
            badgeColor = Brand.Positive,
            title = "CarPlay",
            desc = "iPhone · USB 数据线或无线连接",
            tag = "CarPlay",
        ) {
            startActivity(Intent(this, CarPlayMainActivity::class.java))
        })

        root.addView(publicSettingsCard(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(14) })

        root.addView(TextView(this).apply {
            text = "两个接收端只开一个：同时开会抢 USB 口和热点。进去以后顶栏「‹ 首页」随时回来。"
            setTextColor(Brand.Sub)
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        })

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Brand.Bg)
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
    }

    /**
     * 公共设置：两个接收端共用一份的开关放这里，不再各在各的设置页里重复一份。
     * 现在只有「外置蓝牙」——同一颗 USB 蓝牙接收器，HiCar 侧和 CarPlay 侧必须用同一个判断。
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
                "当前：外置 USB 蓝牙接收器（两端共用）"
            } else {
                "当前：车机自带蓝牙（两端共用）"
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
        })

        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(12)
        row.layoutParams = lp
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
