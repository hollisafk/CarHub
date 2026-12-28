package com.lynkco.carlink.cluster

import android.app.Presentation
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.lynkco.carlink.carlink.NaviSnapshot
import com.lynkco.carlink.config.CarLinkPrefs
import com.lynkco.carlink.config.ClusterMapMode
import com.lynkco.carlink.config.ClusterTheme

/**
 * Lynk&Co 820A Instrument Cluster Presentation (1920x720 physical HDMI / 1280x480 test overlay).
 *
 * Strictly aligned to the 1920x720 Lynk&Co 820A A–H occlusion geometry:
 * - Zone A (y=0..108, x=420..1500): solid OEM top status bar -> strictly avoided
 * - Zone B (y=110..162, x=680..1360): OEM RPM bar -> protected by 168px top dark vignette
 * - Zone C (y=168..285, x=735..1185): OEM navigation prompt anchor -> primary TBT placement
 * - Zones D/E/F (x=165..500, y=178..585): speed, cruise & ADAS -> protected by 520px left dark vignette
 * - Zone G (x=1720..1815, y=255..585): right menu -> protected by 240px right dark vignette
 * - Zone H (y=620..720): solid bottom bar -> protected by 140px bottom dark vignette
 * - Golden safe viewport: x=540..1680, y=165..615 (central spotlight x=550..1370)
 */
class ClusterMapPresentation(
    outerContext: Context,
    display: Display,
    private val initialMode: ClusterMapMode,
    private val initialTheme: ClusterTheme = ClusterTheme.FIGHTER_HUD,
    private val onSurfaceReady: (Surface?, Int, Int) -> Unit,
) : Presentation(outerContext, display) {

    private val isActivityHost: Boolean = outerContext is android.app.Activity

    /** Scale factor relative to canonical 1920x720 canvas (1.0 on real 820A HDMI, 0.667 on 1280x480 test). */
    private var uiScale: Float = 1f
    private fun sx(px: Int): Int = (px * uiScale).toInt().coerceAtLeast(1)
    private fun sf(px: Float): Float = px * uiScale

    private lateinit var root: FrameLayout
    private lateinit var videoContainer: FrameLayout
    private lateinit var textureView: TextureView
    private var activeSurface: Surface? = null
    private lateinit var videoBadge: TextView
    private lateinit var themeOverlay: ClusterThemeOverlayView
    private var currentTheme: ClusterTheme = initialTheme
    private var lastTelemetry: ClusterTelemetryData = ClusterTelemetryData()

    private var zoomPct: Int = CarLinkPrefs.DEFAULT_CLUSTER_ZOOM
    private var offsetXPx: Int = CarLinkPrefs.DEFAULT_CLUSTER_OFFSET_X
    private var offsetYPx: Int = CarLinkPrefs.DEFAULT_CLUSTER_OFFSET_Y
    private var vignetteOn: Boolean = true

    // Floating Lynk&Co HUD pill aligned to Zone C (y=172..266) on VIDEO_MAP during active navigation
    private lateinit var hudPill: LinearLayout
    private lateinit var ivHudIcon: ImageView
    private lateinit var tvHudArrowFallback: TextView
    private lateinit var tvHudDist: TextView
    private lateinit var tvHudOp: TextView
    private lateinit var tvHudRoad: TextView

    // Mode B: Centered Lynk&Co NAVI_CARD aligned to Zone C + central spotlight (x=560..1360, y=176..560)
    private lateinit var naviCardWrapper: FrameLayout
    private lateinit var ivTurnIcon: ImageView
    private lateinit var tvTurnFallback: TextView
    private lateinit var tvDistance: TextView
    private lateinit var tvOperation: TextView
    private lateinit var tvRoad: TextView
    private lateinit var etaPill: LinearLayout
    private lateinit var tvEta: TextView
    private lateinit var progressTrack: FrameLayout

    private var currentMode: ClusterMapMode = initialMode
    private var videoFramesLive: Boolean = false
    private var lastNavi: NaviSnapshot = NaviSnapshot()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // TYPE_APPLICATION_OVERLAY 是 API 26 才有的窗口类型。安卓 5.1 的系统窗口类型表里没有 2038，
        // 设上去之后 addView 会拿不到 token（BadTokenException / 不显示）。低版本保持 Presentation 默认类型。
        if (!isActivityHost && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            } catch (_: Throwable) {
            }
        }
        window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(dm)
        val dispW = dm.widthPixels.coerceAtLeast(640)
        uiScale = (dispW / 1920f).coerceIn(0.45f, 1.5f)

        root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#04070D"))
            clipChildren = true
            clipToPadding = true
        }

        // ==================== Mode A: VIDEO_MAP (3D Map + Asymmetric A–H Vignettes + Zone C HUD Pill) ====================
        videoContainer = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#04070D"))
            clipChildren = true
            clipToPadding = true
        }

        textureView = TextureView(context).apply {
            val s = zoomPct / 100f
            scaleX = s
            scaleY = s
            translationX = sf(offsetXPx.toFloat())
            translationY = sf(offsetYPx.toFloat())
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    activeSurface?.release()
                    val s = Surface(st)
                    activeSurface = s
                    onSurfaceReady(s, width.coerceAtLeast(1280), height.coerceAtLeast(480))
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                    val s = activeSurface ?: Surface(st).also { activeSurface = it }
                    onSurfaceReady(s, width, height)
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    onSurfaceReady(null, 0, 0)
                    activeSurface?.release()
                    activeSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        videoContainer.addView(
            textureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Hardware-accelerated 1920x720 vector theme + asymmetric vignette + real vehicle telemetry overlay
        themeOverlay = ClusterThemeOverlayView(context).apply {
            setTheme(currentTheme)
            setVignetteEnabled(vignetteOn)
            updateTelemetry(lastTelemetry)
            updateNavi(lastNavi)
        }
        videoContainer.addView(
            themeOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Floating C-Zone TBT HUD pill (strictly at y=172..266, right below Zone B RPM bar)
        hudPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(sx(18), sx(12), sx(26), sx(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(24f)
                setColor(Color.parseColor("#DC08101C"))
                setStroke(sx(2), Color.parseColor("#AF38BDF8"))
            }
            visibility = View.GONE
        }
        val hudIconBox = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(16f)
                setColor(Color.parseColor("#DC142A44"))
            }
        }
        ivHudIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        tvHudArrowFallback = TextView(context).apply {
            text = "⬆"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(32f))
            gravity = Gravity.CENTER
        }
        hudIconBox.addView(ivHudIcon, FrameLayout.LayoutParams(sx(48), sx(48), Gravity.CENTER))
        hudIconBox.addView(tvHudArrowFallback, FrameLayout.LayoutParams(sx(48), sx(48), Gravity.CENTER))
        hudPill.addView(hudIconBox, LinearLayout.LayoutParams(sx(64), sx(64)).apply { rightMargin = sx(18) })

        val hudTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val hudTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvHudDist = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(30f))
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        tvHudOp = TextView(context).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(24f))
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        hudTopRow.addView(tvHudDist)
        hudTopRow.addView(
            tvHudOp,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = sx(12) }
        )
        tvHudRoad = TextView(context).apply {
            setTextColor(Color.parseColor("#BAD4EC"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(18f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        hudTextCol.addView(hudTopRow)
        hudTextCol.addView(
            tvHudRoad,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = sx(4) }
        )
        hudPill.addView(hudTextCol)

        videoContainer.addView(
            hudPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = sx(174)
            }
        )

        // Standby badge centered in unobstructed golden viewport (auto-hides once 7246 frames arrive)
        videoBadge = TextView(context).apply {
            text = "LYNK&CO 仪表独立高德地图 · 正在连接 7246…"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(20f))
            setPadding(sx(28), sx(14), sx(28), sx(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(22f)
                setColor(Color.parseColor("#CC08101C"))
                setStroke(1, Color.parseColor("#5538BDF8"))
            }
        }
        videoContainer.addView(
            videoBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = sx(340)
            }
        )

        // ==================== Mode B: Centered Lynk&Co NAVI_CARD (Aligned to Zone C + Central Spotlight) ====================
        naviCardWrapper = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#04070D"))
        }

        // Subtle low-glare deep blue radial spotlight strictly within central circle (x=550..1370)
        val spotlight = View(context).apply {
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = sf(380f)
                colors = intArrayOf(
                    Color.parseColor("#2A123866"),
                    Color.parseColor("#100A1F3A"),
                    Color.TRANSPARENT,
                )
            }
        }
        naviCardWrapper.addView(
            spotlight,
            FrameLayout.LayoutParams(sx(780), sx(520), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = sx(105)
            }
        )

        val naviStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // 1. Primary TBT Card (aligned to Zone C: x=640..1280, y=178..352)
        val naviCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(sx(32), sx(26), sx(36), sx(26))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(28f)
                setColor(Color.parseColor("#E60E182A"))
                setStroke(sx(2), Color.parseColor("#AA38BDF8"))
            }
        }
        val iconBox = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(22f)
                setColor(Color.parseColor("#EB162C4A"))
            }
        }
        ivTurnIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        tvTurnFallback = TextView(context).apply {
            text = "⬆"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(60f))
            gravity = Gravity.CENTER
        }
        iconBox.addView(ivTurnIcon, FrameLayout.LayoutParams(sx(96), sx(96), Gravity.CENTER))
        iconBox.addView(tvTurnFallback, FrameLayout.LayoutParams(sx(96), sx(96), Gravity.CENTER))
        naviCard.addView(iconBox, LinearLayout.LayoutParams(sx(116), sx(116)).apply { rightMargin = sx(30) })

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val primaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        tvDistance = TextView(context).apply {
            text = "仪表导航就绪"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(52f))
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvOperation = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(34f))
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        primaryRow.addView(tvDistance)
        primaryRow.addView(
            tvOperation,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = sx(18) }
        )
        tvRoad = TextView(context).apply {
            text = "请在手机高德发起导航"
            setTextColor(Color.parseColor("#D7E4F2"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(26f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(primaryRow)
        textCol.addView(
            tvRoad,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = sx(12) }
        )
        naviCard.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        naviStack.addView(
            naviCard,
            LinearLayout.LayoutParams(sx(640), LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        // 2. Remaining distance & ETA pill (y=384..442)
        etaPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(sx(32), sx(12), sx(32), sx(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(22f)
                setColor(Color.parseColor("#D20C1524"))
                setStroke(1, Color.parseColor("#4638BDF8"))
            }
            visibility = View.GONE
        }
        tvEta = TextView(context).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(22f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        etaPill.addView(tvEta)
        naviStack.addView(
            etaPill,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = sx(28) }
        )

        // 3. Subtle low-glare navigation progress / traffic bar (y=468..478)
        progressTrack = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(5f)
                setColor(Color.parseColor("#DC1A263A"))
            }
            visibility = View.GONE
        }
        val progressFill = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#0EA5E9"),
                    Color.parseColor("#F59E0B"),
                )
            ).apply {
                cornerRadius = sf(5f)
            }
        }
        progressTrack.addView(
            progressFill,
            FrameLayout.LayoutParams(sx(260), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START)
        )
        naviStack.addView(
            progressTrack,
            LinearLayout.LayoutParams(sx(440), sx(10)).apply { topMargin = sx(22) }
        )

        // 4. Understated bottom badge (well above Zone H y=620)
        val badgeView = TextView(context).apply {
            text = "CarLink 实时指引 · 领克 820A"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sf(17f))
            setPadding(sx(24), sx(8), sx(24), sx(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sf(18f)
                setColor(Color.parseColor("#B40A111D"))
                setStroke(1, Color.parseColor("#554B5F7D"))
            }
        }
        naviStack.addView(
            badgeView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = sx(34) }
        )

        naviCardWrapper.addView(
            naviStack,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = sx(178)
            }
        )

        root.addView(
            videoContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            naviCardWrapper,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(root)
        applyMode(currentMode)
        applyViewport(zoomPct, offsetXPx, offsetYPx, vignetteOn)
        renderNavi(lastNavi)
    }

    fun applyViewport(zoomPercent: Int, offsetX: Int, offsetY: Int, vignetteEnabled: Boolean) {
        zoomPct = zoomPercent.coerceIn(80, 220)
        offsetXPx = offsetX.coerceIn(-450, 450)
        offsetYPx = offsetY.coerceIn(-300, 300)
        vignetteOn = vignetteEnabled
        if (::textureView.isInitialized) {
            val s = zoomPct / 100f
            textureView.scaleX = s
            textureView.scaleY = s
            textureView.translationX = sf(offsetXPx.toFloat())
            textureView.translationY = sf(offsetYPx.toFloat())
        }
        if (::themeOverlay.isInitialized) {
            themeOverlay.setVignetteEnabled(vignetteOn)
        }
    }

    fun applyTheme(theme: ClusterTheme) {
        currentTheme = theme
        if (::themeOverlay.isInitialized) {
            themeOverlay.setTheme(theme)
        }
    }

    fun renderTelemetry(data: ClusterTelemetryData) {
        lastTelemetry = data
        if (::themeOverlay.isInitialized) {
            themeOverlay.updateTelemetry(data)
        }
    }

    fun applyMode(mode: ClusterMapMode) {
        currentMode = mode
        if (!::videoContainer.isInitialized) return
        if (::videoBadge.isInitialized) {
            // Never show the static placeholder pill in the center of the cluster;
            // show live TBT card until actual 3D map frames render.
            videoBadge.visibility = View.GONE
        }
        when (mode) {
            ClusterMapMode.VIDEO_MAP -> {
                videoContainer.visibility = View.VISIBLE
                naviCardWrapper.visibility = if (videoFramesLive) View.GONE else View.VISIBLE
            }
            ClusterMapMode.NAVI_CARD -> {
                videoFramesLive = false
                videoContainer.visibility = View.GONE
                naviCardWrapper.visibility = View.VISIBLE
            }
        }
    }

    fun setVideoStatusText(text: String) {
        if (::videoBadge.isInitialized) {
            videoBadge.text = text
            videoBadge.visibility = View.GONE
        }
    }

    fun onVideoFramesActive(vw: Int, vh: Int) {
        videoFramesLive = true
        if (::videoBadge.isInitialized) {
            videoBadge.visibility = View.GONE
        }
        if (currentMode == ClusterMapMode.VIDEO_MAP && ::naviCardWrapper.isInitialized) {
            naviCardWrapper.visibility = View.GONE
        }
    }

    fun renderNavi(navi: NaviSnapshot) {
        lastNavi = navi
        if (::themeOverlay.isInitialized) {
            themeOverlay.updateNavi(navi)
        }
        if (!::tvDistance.isInitialized) return
        val hasRealNavi = navi.navigating && (
            navi.distance.isNotBlank() ||
                navi.where.isNotBlank() ||
                navi.operation.isNotBlank() ||
                navi.title1.isNotBlank() ||
                navi.title2.isNotBlank()
            )

        if (!hasRealNavi) {
            hudPill.visibility = View.GONE
            if (navi.navigating) {
                tvDistance.text = "导航进行中"
                tvOperation.text = ""
                tvRoad.text = "正在同步实时指引…"
            } else {
                tvDistance.text = "仪表导航就绪"
                tvOperation.text = ""
                tvRoad.text = "请在手机高德发起导航"
            }
            etaPill.visibility = View.GONE
            progressTrack.visibility = View.GONE
            ivTurnIcon.visibility = View.GONE
            tvTurnFallback.visibility = View.VISIBLE
            tvTurnFallback.text = "⬆"
            return
        }

        val distText = "${navi.distance}${navi.distanceUnit}".trim()
            .ifBlank { navi.operation.ifBlank { "导航中" } }
        val opText = navi.operation.trim()
        val roadName = navi.where.trim().ifBlank { navi.title1.trim() }
        val roadSubtitle = if (roadName.isNotBlank()) "进入 $roadName" else "沿当前道路行驶"
        val etaLine = listOf(navi.title1, navi.title2)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString("   ·   ")

        val bytes = navi.directionIcon
        val bmp = if (bytes != null && bytes.isNotEmpty()) {
            try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Throwable) {
                null
            }
        } else null

        // Update floating C-Zone HUD pill on VIDEO_MAP
        hudPill.visibility = View.VISIBLE
        tvHudDist.text = distText
        tvHudOp.text = opText
        tvHudOp.visibility = if (opText.isNotBlank() && opText != distText) View.VISIBLE else View.GONE
        val hudSubParts = listOfNotNull(
            roadSubtitle.takeIf { it.isNotBlank() },
            navi.title1.trim().takeIf { it.isNotBlank() && it != roadName },
        )
        tvHudRoad.text = hudSubParts.joinToString(" · ").ifBlank { "高德导航中" }
        if (bmp != null) {
            ivHudIcon.setImageBitmap(bmp)
            ivHudIcon.visibility = View.VISIBLE
            tvHudArrowFallback.visibility = View.GONE
        } else {
            ivHudIcon.visibility = View.GONE
            tvHudArrowFallback.visibility = View.VISIBLE
            tvHudArrowFallback.text = pickArrow(opText)
        }

        // Update Mode B centered NAVI_CARD
        tvDistance.text = distText
        tvOperation.text = opText
        tvOperation.visibility = if (opText.isNotBlank() && opText != distText) View.VISIBLE else View.GONE
        tvRoad.text = roadSubtitle
        if (etaLine.isNotBlank()) {
            tvEta.text = etaLine
            etaPill.visibility = View.VISIBLE
        } else {
            etaPill.visibility = View.GONE
        }
        progressTrack.visibility = View.VISIBLE

        if (bmp != null) {
            ivTurnIcon.setImageBitmap(bmp)
            ivTurnIcon.visibility = View.VISIBLE
            tvTurnFallback.visibility = View.GONE
        } else {
            ivTurnIcon.visibility = View.GONE
            tvTurnFallback.visibility = View.VISIBLE
            tvTurnFallback.text = pickArrow(opText)
        }
    }

    private fun pickArrow(op: String): String = when {
        op.contains("左转") || op.contains("向左") -> "⬅"
        op.contains("右转") || op.contains("向右") -> "➡"
        op.contains("掉头") -> "↩"
        op.contains("环岛") -> "⟳"
        op.contains("到达") || op.contains("目的地") -> "⚑"
        else -> "⬆"
    }
}
