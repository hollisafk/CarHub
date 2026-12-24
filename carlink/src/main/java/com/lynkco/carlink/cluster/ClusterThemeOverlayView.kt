package com.lynkco.carlink.cluster

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import com.lynkco.carlink.carlink.NaviSnapshot
import com.lynkco.carlink.config.ClusterTheme
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Hardware-accelerated 1920x720 vector theme overlay for Lynk&Co 820A ClusterMapPresentation.
 *
 * Strictly leaves OEM Zones A–H unobstructed & dark-backed while rendering 4 dramatically distinct
 * visual themes around the center 3D map viewport:
 * 1. FIGHTER_HUD  : Chamfered octagonal gun-sight + pitch ladders + wireframe car door/TPMS blueprint
 * 2. NORDIC_ZEN   : Zero side cards, ultra-wide panoramic map (x=520..1690) + floating bottom-right lyric
 * 3. CYBER_MECHA  : 45° slanted parallelogram map + cyan/magenta neon rails + 3 skewed mecha data decks
 * 4. GT_TWIN_DIAL : Carbon-weave backdrop + circular compass porthole map + right-wing analog-style dial
 */
class ClusterThemeOverlayView(context: Context) : View(context) {

    private var theme: ClusterTheme = ClusterTheme.FIGHTER_HUD
    private var telemetry: ClusterTelemetryData = ClusterTelemetryData()
    private var displayedSpeedKmh: Float = 0f
    private var navi: NaviSnapshot = NaviSnapshot()
    private var vignetteEnabled: Boolean = true

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.DEFAULT_BOLD
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.DEFAULT
    }

    private val tempPath = Path()
    private val outerMaskPath = Path()
    private val tempRect = RectF()

    // Cached shaders to avoid per-frame native Shader allocations & GPU texture uploads during driving
    private val cyberArcGradient = LinearGradient(
        SPEED_ARC_CX - SPEED_ARC_RADIUS,
        SPEED_ARC_CY,
        SPEED_ARC_CX + SPEED_ARC_RADIUS,
        SPEED_ARC_CY,
        intArrayOf(Color.rgb(0, 245, 255), Color.rgb(244, 63, 148)),
        null,
        Shader.TileMode.CLAMP,
    )
    private var vigLeftW: Float = -1f
    private var vigRightX: Float = -1f
    private var vigTopH: Float = -1f
    private var vigBottomY: Float = -1f
    private var vigLeftShader: LinearGradient? = null
    private var vigRightShader: LinearGradient? = null
    private var vigTopShader: LinearGradient? = null
    private var vigBottomShader: LinearGradient? = null

    fun setTheme(newTheme: ClusterTheme) {
        if (theme != newTheme) {
            theme = newTheme
            invalidate()
        }
    }

    fun setVignetteEnabled(enabled: Boolean) {
        if (vignetteEnabled != enabled) {
            vignetteEnabled = enabled
            invalidate()
        }
    }

    fun updateTelemetry(data: ClusterTelemetryData) {
        if (telemetry == data) return
        telemetry = data
        invalidate()
    }

    fun updateNavi(snapshot: NaviSnapshot) {
        if (navi.navigating == snapshot.navigating &&
            navi.title1 == snapshot.title1 &&
            navi.title2 == snapshot.title2 &&
            navi.where == snapshot.where
        ) {
            return
        }
        navi = snapshot
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Work in canonical 1920x720 coordinate space so real 1920x720 HDMI and 1280x480 test match 1:1
        val sx = w / 1920f
        val sy = h / 720f
        canvas.save()
        canvas.scale(sx, sy)

        // Smooth 20fps easing for speedometer arc needle/sweep (avoids 60fps full-1920x720
        // overlay redraw contention with TextureView video composition on Snapdragon 820A).
        val targetSpeed = telemetry.speedKmh.coerceIn(0f, MAX_SPEED_KMH)
        val delta = targetSpeed - displayedSpeedKmh
        if (abs(delta) > 0.6f) {
            displayedSpeedKmh += delta * 0.45f
            postInvalidateDelayed(50L)
        } else {
            displayedSpeedKmh = targetSpeed
        }

        when (theme) {
            ClusterTheme.NORDIC_ZEN -> drawNordicZen(canvas)
            ClusterTheme.FIGHTER_HUD -> drawFighterHud(canvas)
            ClusterTheme.CYBER_MECHA -> drawCyberMecha(canvas)
            ClusterTheme.GT_TWIN_DIAL -> drawGtTwinDial(canvas)
        }

        canvas.restore()
    }

    // ==================== THEME 2: NORDIC ZEN (Zero Cards, Ultra-Wide Panoramic) ====================
    private fun drawNordicZen(canvas: Canvas) {
        if (vignetteEnabled) {
            drawSoftVignette(canvas, leftWidth = 540f, rightStart = 1655f, topHeight = 172f, bottomStart = 570f)
        }
        drawLeftSpeedArc(canvas, ClusterTheme.NORDIC_ZEN)
        val lyric = telemetry.mediaLyric.ifBlank { telemetry.mediaTitle }
        if (lyric.isNotBlank()) {
            textPaint.color = Color.argb(235, 241, 245, 249)
            textPaint.textSize = 22f
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText("♪  $lyric", 1680f, 560f, textPaint)

            val sub = listOf(telemetry.mediaTitle, telemetry.mediaArtist)
                .filter { it.isNotBlank() && it != lyric }
                .joinToString(" · ")
            if (sub.isNotBlank()) {
                subTextPaint.color = Color.argb(205, 148, 163, 184)
                subTextPaint.textSize = 16f
                subTextPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(sub, 1680f, 588f, subTextPaint)
            }
            textPaint.textAlign = Paint.Align.LEFT
            subTextPaint.textAlign = Paint.Align.LEFT
        }
    }

    // ==================== THEME 1: FIGHTER HUD (Tactical Wireframe & Blueprint) ====================
    private fun drawFighterHud(canvas: Canvas) {
        // Mask everything outside chamfered octagonal center viewport (shifted +22px right to hug OEM right menu)
        tempPath.reset()
        tempPath.moveTo(587f, 170f)
        tempPath.lineTo(1347f, 170f)
        tempPath.lineTo(1387f, 210f)
        tempPath.lineTo(1387f, 570f)
        tempPath.lineTo(1347f, 610f)
        tempPath.lineTo(587f, 610f)
        tempPath.lineTo(547f, 570f)
        tempPath.lineTo(547f, 210f)
        tempPath.close()
        drawOutsideMask(canvas, tempPath, Color.rgb(3, 9, 6))

        if (vignetteEnabled) {
            drawSoftVignette(canvas, leftWidth = 582f, rightStart = 1342f, topHeight = 174f, bottomStart = 576f)
        }

        val green = Color.rgb(74, 222, 128)
        val brightGreen = Color.rgb(134, 239, 172)
        val amber = Color.rgb(251, 191, 36)
        val danger = Color.rgb(255, 90, 95)

        // Subtle tactical scanlines in wings
        strokePaint.color = Color.argb(26, 74, 222, 128)
        strokePaint.strokeWidth = 1.2f
        var y = 114f
        while (y < 616f) {
            canvas.drawLine(20f, y, 530f, y, strokePaint)
            canvas.drawLine(1404f, y, 1900f, y, strokePaint)
            y += 14f
        }

        // Chamfered reticle brackets framing center map (high-contrast daylight width)
        strokePaint.color = Color.argb(245, 74, 222, 128)
        strokePaint.strokeWidth = 4.5f
        tempPath.reset()
        tempPath.moveTo(587f, 170f); tempPath.lineTo(547f, 210f)
        tempPath.lineTo(547f, 570f); tempPath.lineTo(587f, 610f)
        canvas.drawPath(tempPath, strokePaint)

        tempPath.reset()
        tempPath.moveTo(1347f, 170f); tempPath.lineTo(1387f, 210f)
        tempPath.lineTo(1387f, 570f); tempPath.lineTo(1347f, 610f)
        canvas.drawPath(tempPath, strokePaint)

        // Aviation pitch-ladder tick scales flanking center map
        strokePaint.color = Color.argb(230, 74, 222, 128)
        strokePaint.strokeWidth = 3f
        var py = 220f
        var idx = 0
        while (py < 570f) {
            val tick = if (idx % 2 == 0) 20f else 11f
            canvas.drawLine(558f, py, 558f + tick, py, strokePaint)
            canvas.drawLine(1376f - tick, py, 1376f, py, strokePaint)
            py += 28f
            idx++
        }

        // Left-wing semicircular HUD speedometer arc framing OEM 0 km/h readout (Zone D)
        drawLeftSpeedArc(canvas, ClusterTheme.FIGHTER_HUD)

        // RIGHT WING (x: 1410..1728, y: 176..602): High-contrast tactical panel hugging OEM right menu
        fillPaint.color = Color.argb(220, 9, 22, 15)
        tempRect.set(1410f, 176f, 1728f, 602f)
        canvas.drawRoundRect(tempRect, 12f, 12f, fillPaint)
        strokePaint.color = Color.argb(185, 74, 222, 128)
        strokePaint.strokeWidth = 2.5f
        canvas.drawRoundRect(tempRect, 12f, 12f, strokePaint)

        strokePaint.color = green
        strokePaint.strokeWidth = 3f
        canvas.drawLine(1422f, 188f, 1716f, 188f, strokePaint)
        textPaint.color = brightGreen
        textPaint.textSize = 18f
        canvas.drawText("SYS // 车身状态 & 胎压", 1424f, 214f, textPaint)
        textPaint.color = if (telemetry.anyDoorOrLidOpen()) danger else brightGreen
        canvas.drawText(if (telemetry.anyDoorOrLidOpen()) "ALERT" else "OK", 1666f, 214f, textPaint)

        // Top-down wireframe car silhouette (center 1569, 342)
        val cx = 1569f
        val cy = 342f
        tempPath.reset()
        tempPath.moveTo(cx - 28f, cy - 92f); tempPath.lineTo(cx + 28f, cy - 92f)
        tempPath.lineTo(cx + 42f, cy - 52f); tempPath.lineTo(cx + 44f, cy + 66f)
        tempPath.lineTo(cx + 32f, cy + 94f); tempPath.lineTo(cx - 32f, cy + 94f)
        tempPath.lineTo(cx - 44f, cy + 66f); tempPath.lineTo(cx - 42f, cy - 52f)
        tempPath.close()
        fillPaint.color = Color.argb(210, 16, 56, 32)
        canvas.drawPath(tempPath, fillPaint)
        strokePaint.color = if (telemetry.anyDoorOrLidOpen()) amber else brightGreen
        strokePaint.strokeWidth = 3.5f
        canvas.drawPath(tempPath, strokePaint)

        // Highlight any open doors in crimson
        strokePaint.color = danger
        strokePaint.strokeWidth = 6f
        if (telemetry.doorFlOpen) canvas.drawLine(cx - 44f, cy - 42f, cx - 54f, cy + 4f, strokePaint)
        if (telemetry.doorFrOpen) canvas.drawLine(cx + 44f, cy - 42f, cx + 54f, cy + 4f, strokePaint)
        if (telemetry.doorRlOpen) canvas.drawLine(cx - 44f, cy + 12f, cx - 54f, cy + 58f, strokePaint)
        if (telemetry.doorRrOpen) canvas.drawLine(cx + 44f, cy + 12f, cx + 54f, cy + 58f, strokePaint)
        if (telemetry.hoodOpen) canvas.drawLine(cx - 26f, cy - 92f, cx + 26f, cy - 92f, strokePaint)
        if (telemetry.trunkOpen) canvas.drawLine(cx - 28f, cy + 94f, cx + 28f, cy + 94f, strokePaint)

        // 4 Wheels + real TPMS readouts
        drawFighterTire(canvas, cx - 49f, cy - 56f, 1424f, cy - 48f, telemetry.tireFlBar, "FL")
        drawFighterTire(canvas, cx + 49f, cy - 56f, 1644f, cy - 48f, telemetry.tireFrBar, "FR")
        drawFighterTire(canvas, cx - 49f, cy + 50f, 1424f, cy + 58f, telemetry.tireRlBar, "RL")
        drawFighterTire(canvas, cx + 49f, cy + 50f, 1644f, cy + 58f, telemetry.tireRrBar, "RR")

        textPaint.color = if (telemetry.anyDoorOrLidOpen()) amber else brightGreen
        textPaint.textSize = 17f
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(telemetry.doorSummaryText(), cx, 474f, textPaint)
        textPaint.textAlign = Paint.Align.LEFT

        // Bottom NAV LOCK ETA block (real CarLink Navi)
        strokePaint.color = amber
        strokePaint.strokeWidth = 3f
        canvas.drawLine(1422f, 494f, 1716f, 494f, strokePaint)
        textPaint.color = amber
        textPaint.textSize = 17f
        canvas.drawText("NAV LOCK // 实时行程", 1424f, 520f, textPaint)

        val etaPrimary = navi.title1.ifBlank { if (navi.navigating) "导航进行中" else "待机巡航" }
        val etaSub = navi.title2.ifBlank { navi.where.ifBlank { "820A HUD" } }
        textPaint.color = Color.WHITE
        textPaint.textSize = 29f
        canvas.drawText(etaPrimary.take(11), 1424f, 558f, textPaint)
        textPaint.color = amber
        textPaint.textSize = 18f
        canvas.drawText(etaSub.take(15), 1424f, 586f, textPaint)
    }

    private fun drawFighterTire(canvas: Canvas, wx: Float, wy: Float, tx: Float, ty: Float, bar: Float?, label: String) {
        val low = bar != null && bar < 2.0f
        fillPaint.color = if (low) Color.rgb(255, 90, 95) else Color.rgb(74, 222, 128)
        canvas.drawRect(wx - 6f, wy - 16f, wx + 6f, wy + 16f, fillPaint)
        textPaint.color = if (low) Color.rgb(254, 202, 202) else Color.WHITE
        textPaint.textSize = 27f
        val barStr = if (bar != null) String.format("%.1f", bar) else "--"
        canvas.drawText(barStr, tx, ty, textPaint)
        textPaint.color = Color.rgb(134, 239, 172)
        textPaint.textSize = 15f
        canvas.drawText("$label bar", tx, ty + 20f, textPaint)
    }

    // ==================== THEME 3: CYBER MECHA (45° Diagonal Parallelogram) ====================
    private fun drawCyberMecha(canvas: Canvas) {
        // Mask outside slanted parallelogram map viewport (580,170)-(1385,170)-(1315,610)-(510,610)
        tempPath.reset()
        tempPath.moveTo(580f, 170f)
        tempPath.lineTo(1385f, 170f)
        tempPath.lineTo(1315f, 610f)
        tempPath.lineTo(510f, 610f)
        tempPath.close()
        drawOutsideMask(canvas, tempPath, Color.rgb(10, 6, 22))

        if (vignetteEnabled) {
            drawSoftVignette(canvas, leftWidth = 530f, rightStart = 1340f, topHeight = 174f, bottomStart = 576f)
        }

        val cyan = Color.rgb(0, 240, 255)
        val magenta = Color.rgb(236, 72, 153)

        // Glowing diagonal neon rails flanking the slanted map
        strokePaint.color = cyan
        strokePaint.strokeWidth = 4f
        canvas.drawLine(580f, 170f, 510f, 610f, strokePaint)
        strokePaint.color = Color.argb(140, 236, 72, 153)
        strokePaint.strokeWidth = 2f
        canvas.drawLine(566f, 200f, 502f, 590f, strokePaint)

        strokePaint.color = magenta
        strokePaint.strokeWidth = 4f
        canvas.drawLine(1385f, 170f, 1315f, 610f, strokePaint)
        strokePaint.color = Color.argb(140, 0, 240, 255)
        strokePaint.strokeWidth = 2f
        canvas.drawLine(1399f, 200f, 1335f, 590f, strokePaint)

        // Left-wing neon cyber speedometer arc framing OEM 0 km/h readout
        drawLeftSpeedArc(canvas, ClusterTheme.CYBER_MECHA)

        // RIGHT WING: 3 Skewed Parallelogram Mecha Blocks
        // Block 1: Live Lyrics & Song
        drawSkewBlock(canvas, 1408f, 190f, 294f, 146f, 24f, Color.argb(225, 22, 12, 42), magenta)
        textPaint.color = cyan; textPaint.textSize = 13f
        canvas.drawText("LIVE LYRIC // 声浪", 1422f, 214f, textPaint)
        val lyricLine = telemetry.mediaLyric.ifBlank { telemetry.mediaTitle.ifBlank { "等待媒体播放…" } }
        textPaint.color = Color.WHITE; textPaint.textSize = 23f
        canvas.drawText(lyricLine.take(11), 1414f, 252f, textPaint)
        val artistLine = listOf(telemetry.mediaTitle, telemetry.mediaArtist)
            .filter { it.isNotBlank() && it != lyricLine }
            .joinToString(" · ")
        subTextPaint.color = Color.rgb(244, 114, 182); subTextPaint.textSize = 15f
        canvas.drawText(artistLine.ifBlank { "CarLink 实时音频" }.take(16), 1408f, 282f, subTextPaint)
        val bars = intArrayOf(10, 22, 14, 28, 18, 24, 12, 20, 26, 14, 18)
        for (i in bars.indices) {
            val bx = 1408f + i * 22f
            val bh = if (telemetry.mediaPlaying || telemetry.mediaTitle.isNotBlank()) bars[i].toFloat() else 6f
            fillPaint.color = if (i % 2 == 0) cyan else magenta
            canvas.drawRect(bx, 322f - bh, bx + 10f, 322f, fillPaint)
        }

        // Block 2: Real Dual-Zone HVAC
        drawSkewBlock(canvas, 1382f, 356f, 294f, 114f, 20f, Color.argb(225, 16, 14, 38), cyan)
        textPaint.color = magenta; textPaint.textSize = 13f
        canvas.drawText("CABIN // 双区空调", 1396f, 378f, textPaint)
        val drvStr = telemetry.driverTempC?.let { String.format("%.1f°", it) } ?: "--°"
        val pasStr = telemetry.passengerTempC?.let { String.format("%.1f°", it) } ?: "--°"
        textPaint.color = Color.WHITE; textPaint.textSize = 34f
        canvas.drawText(drvStr, 1392f, 434f, textPaint)
        subTextPaint.color = cyan; subTextPaint.textSize = 14f
        canvas.drawText("主 / 副", 1492f, 430f, subTextPaint)
        canvas.drawText(pasStr, 1548f, 434f, textPaint)

        // Block 3: Real Navi ETA
        drawSkewBlock(canvas, 1360f, 490f, 294f, 104f, 18f, Color.argb(225, 22, 12, 42), magenta)
        textPaint.color = Color.WHITE; textPaint.textSize = 16f
        val etaHead = navi.title1.ifBlank { if (navi.navigating) "导航进行中" else "ETA // 未发起导航" }
        canvas.drawText(etaHead.take(15), 1376f, 518f, textPaint)
        subTextPaint.color = cyan; subTextPaint.textSize = 15f
        canvas.drawText(navi.title2.ifBlank { navi.where.ifBlank { "中控或手机发起导航" } }.take(16), 1370f, 548f, subTextPaint)
        // Skewed progress bar
        fillPaint.color = Color.rgb(45, 25, 72)
        canvas.drawRect(1366f, 568f, 1616f, 578f, fillPaint)
        fillPaint.color = cyan
        canvas.drawRect(1366f, 568f, if (navi.navigating) 1530f else 1420f, 578f, fillPaint)
    }

    private fun drawSkewBlock(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, skew: Float, fillCol: Int, strokeCol: Int) {
        tempPath.reset()
        tempPath.moveTo(x, y)
        tempPath.lineTo(x + w, y)
        tempPath.lineTo(x + w - skew, y + h)
        tempPath.lineTo(x - skew, y + h)
        tempPath.close()
        fillPaint.color = fillCol
        canvas.drawPath(tempPath, fillPaint)
        strokePaint.color = strokeCol
        strokePaint.strokeWidth = 2f
        canvas.drawPath(tempPath, strokePaint)
    }

    // ==================== THEME 4: GT TWIN-DIAL (Carbon & Circular Porthole + Analog Dial) ====================
    private fun drawGtTwinDial(canvas: Canvas) {
        // Mask outside circular porthole map (560,148)-(1360,636) with dark carbon-titanium backdrop
        tempPath.reset()
        tempRect.set(560f, 148f, 1360f, 636f)
        tempPath.addOval(tempRect, Path.Direction.CW)
        drawOutsideMask(canvas, tempPath, Color.rgb(14, 15, 18))

        if (vignetteEnabled) {
            drawSoftVignette(canvas, leftWidth = 560f, rightStart = 1360f, topHeight = 172f, bottomStart = 580f)
        }

        val gold = Color.rgb(218, 180, 92)
        val silver = Color.rgb(186, 196, 210)

        // Sculpted metallic circular rim around center map porthole
        strokePaint.color = Color.argb(215, 218, 180, 92)
        strokePaint.strokeWidth = 4f
        tempRect.set(556f, 144f, 1364f, 640f)
        canvas.drawArc(tempRect, 142f, 76f, false, strokePaint)
        canvas.drawArc(tempRect, -38f, 76f, false, strokePaint)

        strokePaint.color = Color.argb(100, 186, 196, 210)
        strokePaint.strokeWidth = 2f
        tempRect.set(546f, 136f, 1374f, 648f)
        canvas.drawArc(tempRect, 148f, 64f, false, strokePaint)
        canvas.drawArc(tempRect, -32f, 64f, false, strokePaint)

        // Left-wing classic GT speedometer arc framing OEM 0 km/h (symmetrical Twin-Dial)
        drawLeftSpeedArc(canvas, ClusterTheme.GT_TWIN_DIAL)

        // RIGHT WING: LARGE CLASSIC CIRCULAR COMPANION DIAL (center 1538, 392, R=156)
        val rx = 1538f
        val ry = 392f
        val radius = 156f
        fillPaint.color = Color.argb(248, 16, 18, 23)
        canvas.drawCircle(rx, ry, radius + 6f, fillPaint)
        strokePaint.color = Color.argb(170, 186, 196, 210)
        strokePaint.strokeWidth = 3f
        canvas.drawCircle(rx, ry, radius + 6f, strokePaint)
        strokePaint.color = Color.argb(220, 218, 180, 92)
        strokePaint.strokeWidth = 2f
        canvas.drawCircle(rx, ry, radius, strokePaint)

        // 24 classic analog perimeter ticks
        for (deg in 0 until 360 step 15) {
            val rad = Math.toRadians(deg.toDouble())
            val r1 = if (deg % 45 == 0) radius - 14f else radius - 8f
            val r2 = radius - 3f
            strokePaint.color = if (deg % 90 == 0) gold else Color.argb(190, 120, 130, 148)
            strokePaint.strokeWidth = 2f
            canvas.drawLine(
                rx + (cos(rad) * r1).toFloat(),
                ry + (sin(rad) * r1).toFloat(),
                rx + (cos(rad) * r2).toFloat(),
                ry + (sin(rad) * r2).toFloat(),
                strokePaint,
            )
        }

        // Inside dial: 100% REAL TPMS + HVAC + Song + 4-Door status
        subTextPaint.color = gold
        subTextPaint.textSize = 15f
        subTextPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("车况 · 胎压", rx, ry - 102f, subTextPaint)

        textPaint.color = Color.WHITE
        textPaint.textSize = 28f
        textPaint.textAlign = Paint.Align.CENTER
        val fl = telemetry.tireFlBar?.let { String.format("%.1f", it) } ?: "--"
        val fr = telemetry.tireFrBar?.let { String.format("%.1f", it) } ?: "--"
        val rl = telemetry.tireRlBar?.let { String.format("%.1f", it) } ?: "--"
        val rr = telemetry.tireRrBar?.let { String.format("%.1f", it) } ?: "--"
        canvas.drawText("$fl  |  $fr", rx, ry - 52f, textPaint)
        canvas.drawText("$rl  |  $rr", rx, ry - 8f, textPaint)

        strokePaint.color = Color.argb(130, 218, 180, 92)
        strokePaint.strokeWidth = 1.5f
        canvas.drawLine(rx - 100f, ry + 16f, rx + 100f, ry + 16f, strokePaint)

        val drvStr = telemetry.driverTempC?.let { String.format("%.0f°", it) } ?: "--°"
        val pasStr = telemetry.passengerTempC?.let { String.format("%.0f°", it) } ?: "--°"
        textPaint.textSize = 18f
        textPaint.color = Color.rgb(235, 240, 246)
        canvas.drawText("空调 $drvStr / $pasStr", rx, ry + 50f, textPaint)

        val song = telemetry.mediaTitle.ifBlank { navi.title1.ifBlank { "CarLink 互联就绪" } }
        subTextPaint.color = gold
        subTextPaint.textSize = 15f
        canvas.drawText("♪ ${song.take(12)}", rx, ry + 84f, subTextPaint)

        subTextPaint.color = if (telemetry.anyDoorOrLidOpen()) Color.rgb(248, 113, 113) else Color.rgb(110, 220, 165)
        subTextPaint.textSize = 14f
        canvas.drawText(if (telemetry.anyDoorOrLidOpen()) "车门未关" else "四门已关闭", rx, ry + 114f, subTextPaint)

        textPaint.textAlign = Paint.Align.LEFT
        subTextPaint.textAlign = Paint.Align.LEFT
    }

    /**
     * Left-wing semicircular speedometer arc framing OEM Zone D ("0 km/h") without obstructing it.
     * Geometry: center=(268, 340), outer radius=182, start=172° (8:45), sweep=196° (to 3:15), 0..240 km/h.
     */
    private fun drawLeftSpeedArc(canvas: Canvas, style: ClusterTheme) {
        val cx = SPEED_ARC_CX
        val cy = SPEED_ARC_CY
        val radius = SPEED_ARC_RADIUS
        val startDeg = SPEED_ARC_START_DEG
        val sweepDeg = SPEED_ARC_SWEEP_DEG
        val ratio = (displayedSpeedKmh / MAX_SPEED_KMH).coerceIn(0f, 1f)
        val activeSweep = sweepDeg * ratio

        val prevCap = strokePaint.strokeCap
        textPaint.textAlign = Paint.Align.CENTER
        subTextPaint.textAlign = Paint.Align.CENTER

        when (style) {
            ClusterTheme.FIGHTER_HUD -> {
                val green = Color.rgb(74, 222, 128)
                val amber = Color.rgb(251, 191, 36)
                val danger = Color.rgb(255, 90, 95)

                // High-contrast solid dark-emerald dial housing backing so arc pops in bright daylight
                strokePaint.strokeCap = Paint.Cap.BUTT
                strokePaint.color = Color.argb(215, 12, 28, 20)
                strokePaint.strokeWidth = 30f
                tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                // Crisp outer & inner tactical bezel rims
                strokePaint.color = Color.argb(235, 74, 222, 128)
                strokePaint.strokeWidth = 3.5f
                tempRect.set(cx - radius - 16f, cy - radius - 16f, cx + radius + 16f, cy + radius + 16f)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)
                strokePaint.color = Color.argb(145, 74, 222, 128)
                strokePaint.strokeWidth = 2f
                tempRect.set(cx - radius + 16f, cy - radius + 16f, cx + radius - 16f, cy + radius - 16f)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                // 24 high-visibility segmented HUD blocks (10 km/h each)
                val segments = 24
                val segStep = sweepDeg / segments
                val segGap = 2.4f
                val activeSegments = (ratio * segments).toInt()
                val partialFrac = (ratio * segments) - activeSegments
                strokePaint.strokeWidth = 22f
                tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                for (i in 0 until segments) {
                    val segStart = startDeg + i * segStep + segGap * 0.5f
                    val segSpan = (segStep - segGap).coerceAtLeast(1.2f)
                    val segColor = when {
                        i >= 16 -> danger
                        i >= 10 -> amber
                        else -> green
                    }
                    // Clearly visible unlit base segment even under midday sun glare
                    strokePaint.color = Color.argb(115, Color.red(segColor), Color.green(segColor), Color.blue(segColor))
                    canvas.drawArc(tempRect, segStart, segSpan, false, strokePaint)
                    // Full-brightness lit segment
                    if (i < activeSegments) {
                        strokePaint.color = Color.argb(255, Color.red(segColor), Color.green(segColor), Color.blue(segColor))
                        canvas.drawArc(tempRect, segStart, segSpan, false, strokePaint)
                    } else if (i == activeSegments && partialFrac > 0.05f) {
                        strokePaint.color = Color.argb(255, Color.red(segColor), Color.green(segColor), Color.blue(segColor))
                        canvas.drawArc(tempRect, segStart, segSpan * partialFrac, false, strokePaint)
                    }
                }

                // Bold high-contrast ticks & scale labels (0, 40, 80, 120, 160, 200, 240)
                drawSpeedScaleTicks(
                    canvas = canvas,
                    cx = cx,
                    cy = cy,
                    tickOuterR = radius - 14f,
                    labelR = radius - 34f,
                    majorColor = Color.rgb(187, 247, 208),
                    minorColor = Color.argb(200, 74, 222, 128),
                    labelColor = Color.WHITE,
                    redlineColor = danger,
                )

                // Glowing head pointer at current speed angle
                drawSpeedPointerTip(canvas, cx, cy, radius, startDeg + activeSweep, Color.WHITE, green)
            }

            ClusterTheme.CYBER_MECHA -> {
                val cyan = Color.rgb(0, 245, 255)
                val magenta = Color.rgb(244, 114, 182)

                strokePaint.strokeCap = Paint.Cap.BUTT
                strokePaint.color = Color.argb(220, 20, 12, 42)
                strokePaint.strokeWidth = 30f
                tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                // Crisp outer neon rim
                strokePaint.color = magenta
                strokePaint.strokeWidth = 3.5f
                tempRect.set(cx - radius - 16f, cy - radius - 16f, cx + radius + 16f, cy + radius + 16f)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                // Visible cyber track
                strokePaint.color = Color.argb(120, 0, 245, 255)
                strokePaint.strokeWidth = 22f
                tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                // Active neon gradient sweep (uses pre-cached shader)
                if (activeSweep > 0.5f) {
                    strokePaint.shader = cyberArcGradient
                    strokePaint.strokeWidth = 22f
                    canvas.drawArc(tempRect, startDeg, activeSweep, false, strokePaint)
                    strokePaint.shader = null
                }

                drawSpeedScaleTicks(
                    canvas = canvas,
                    cx = cx,
                    cy = cy,
                    tickOuterR = radius - 14f,
                    labelR = radius - 34f,
                    majorColor = cyan,
                    minorColor = Color.argb(200, 244, 114, 182),
                    labelColor = Color.WHITE,
                    redlineColor = magenta,
                )
                drawSpeedPointerTip(canvas, cx, cy, radius, startDeg + activeSweep, Color.WHITE, cyan)
            }

            ClusterTheme.GT_TWIN_DIAL -> {
                val gold = Color.rgb(245, 208, 107)
                val silver = Color.rgb(226, 232, 240)
                val crimson = Color.rgb(255, 77, 79)

                strokePaint.strokeCap = Paint.Cap.BUTT
                strokePaint.color = Color.argb(225, 22, 25, 32)
                strokePaint.strokeWidth = 28f
                tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                // Brushed silver outer bezel
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.color = silver
                strokePaint.strokeWidth = 4f
                tempRect.set(cx - radius - 15f, cy - radius - 15f, cx + radius + 15f, cy + radius + 15f)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                strokePaint.strokeCap = Paint.Cap.BUTT
                strokePaint.color = Color.argb(120, 203, 213, 225)
                strokePaint.strokeWidth = 18f
                tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                // Redline accent band (180..240 km/h = last 25%)
                strokePaint.color = Color.argb(225, 255, 77, 79)
                strokePaint.strokeWidth = 18f
                canvas.drawArc(tempRect, startDeg + sweepDeg * 0.75f, sweepDeg * 0.25f, false, strokePaint)

                // Active champagne-gold sweep
                if (activeSweep > 0.5f) {
                    strokePaint.color = gold
                    strokePaint.strokeWidth = 18f
                    canvas.drawArc(tempRect, startDeg, activeSweep, false, strokePaint)
                }

                drawSpeedScaleTicks(
                    canvas = canvas,
                    cx = cx,
                    cy = cy,
                    tickOuterR = radius - 13f,
                    labelR = radius - 33f,
                    majorColor = gold,
                    minorColor = Color.argb(200, 226, 232, 240),
                    labelColor = Color.WHITE,
                    redlineColor = crimson,
                )
                drawSpeedPointerTip(canvas, cx, cy, radius, startDeg + activeSweep, Color.WHITE, crimson)
            }

            ClusterTheme.NORDIC_ZEN -> {
                val iceBlue = Color.rgb(56, 189, 248)
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.color = Color.argb(125, 203, 213, 225)
                strokePaint.strokeWidth = 14f
                tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                canvas.drawArc(tempRect, startDeg, sweepDeg, false, strokePaint)

                if (activeSweep > 0.5f) {
                    strokePaint.color = iceBlue
                    strokePaint.strokeWidth = 14f
                    canvas.drawArc(tempRect, startDeg, activeSweep, false, strokePaint)
                }

                drawSpeedScaleTicks(
                    canvas = canvas,
                    cx = cx,
                    cy = cy,
                    tickOuterR = radius - 12f,
                    labelR = radius - 32f,
                    majorColor = Color.WHITE,
                    minorColor = Color.argb(175, 203, 213, 225),
                    labelColor = Color.WHITE,
                    redlineColor = Color.rgb(255, 90, 95),
                )
                drawSpeedPointerTip(canvas, cx, cy, radius, startDeg + activeSweep, Color.WHITE, iceBlue)
            }
        }

        strokePaint.strokeCap = prevCap
        textPaint.textAlign = Paint.Align.LEFT
        subTextPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawSpeedScaleTicks(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        tickOuterR: Float,
        labelR: Float,
        majorColor: Int,
        minorColor: Int,
        labelColor: Int,
        redlineColor: Int,
    ) {
        val startDeg = SPEED_ARC_START_DEG
        val sweepDeg = SPEED_ARC_SWEEP_DEG
        // 0..240 km/h in 10 km/h steps (25 ticks)
        for (spd in 0..240 step 10) {
            val frac = spd / MAX_SPEED_KMH
            val deg = startDeg + sweepDeg * frac
            val rad = Math.toRadians(deg.toDouble())
            val isMajor = spd % 20 == 0
            val isLabel = spd % 40 == 0
            val tickLen = if (isMajor) 10f else 6f
            val isRed = spd >= 180
            strokePaint.color = when {
                isRed && isMajor -> redlineColor
                isMajor -> majorColor
                else -> minorColor
            }
            strokePaint.strokeWidth = if (isMajor) 3.2f else 2f
            val rIn = tickOuterR - tickLen
            canvas.drawLine(
                cx + (cos(rad) * rIn).toFloat(),
                cy + (sin(rad) * rIn).toFloat(),
                cx + (cos(rad) * tickOuterR).toFloat(),
                cy + (sin(rad) * tickOuterR).toFloat(),
                strokePaint,
            )
            if (isLabel) {
                textPaint.color = if (isRed) redlineColor else labelColor
                textPaint.textSize = 22f
                val lx = cx + (cos(rad) * labelR).toFloat()
                val ly = cy + (sin(rad) * labelR).toFloat() + 8f
                canvas.drawText(spd.toString(), lx, ly, textPaint)
            }
        }
    }

    private fun drawSpeedPointerTip(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        angleDeg: Float,
        coreColor: Int,
        glowColor: Int,
    ) {
        val rad = Math.toRadians(angleDeg.toDouble())
        val px = cx + (cos(rad) * radius).toFloat()
        val py = cy + (sin(rad) * radius).toFloat()
        val ix = cx + (cos(rad) * (radius - 22f)).toFloat()
        val iy = cy + (sin(rad) * (radius - 22f)).toFloat()
        val ox = cx + (cos(rad) * (radius + 14f)).toFloat()
        val oy = cy + (sin(rad) * (radius + 14f)).toFloat()

        // Lightweight two-ring halo (avoids per-frame RadialGradient native allocation)
        fillPaint.shader = null
        fillPaint.color = Color.argb(75, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
        canvas.drawCircle(px, py, 20f, fillPaint)
        fillPaint.color = Color.argb(170, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
        canvas.drawCircle(px, py, 10f, fillPaint)

        // Bold crisp radial pointer needle tick
        strokePaint.color = coreColor
        strokePaint.strokeWidth = 5.5f
        strokePaint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(ix, iy, ox, oy, strokePaint)
    }

    /** Fill the entire 1920x720 canvas EXCEPT the given inner map cutout path (using EVEN_ODD fill). */
    private fun drawOutsideMask(canvas: Canvas, innerCutout: Path, maskColor: Int) {
        outerMaskPath.reset()
        outerMaskPath.fillType = Path.FillType.EVEN_ODD
        outerMaskPath.addRect(0f, 0f, 1920f, 720f, Path.Direction.CW)
        outerMaskPath.addPath(innerCutout)
        fillPaint.shader = null
        fillPaint.color = maskColor
        canvas.drawPath(outerMaskPath, fillPaint)
    }

    private fun drawSoftVignette(
        canvas: Canvas,
        leftWidth: Float,
        rightStart: Float,
        topHeight: Float,
        bottomStart: Float,
    ) {
        if (vigLeftW != leftWidth || vigRightX != rightStart || vigTopH != topHeight || vigBottomY != bottomStart) {
            val dark = Color.argb(242, 4, 7, 13)
            val mid = Color.argb(150, 4, 7, 13)
            val clear = Color.TRANSPARENT
            vigLeftShader = LinearGradient(0f, 0f, leftWidth, 0f, intArrayOf(dark, mid, clear), floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP)
            vigRightShader = LinearGradient(1920f, 0f, rightStart, 0f, intArrayOf(dark, mid, clear), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            vigTopShader = LinearGradient(0f, 0f, 0f, topHeight, intArrayOf(dark, mid, clear), floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP)
            vigBottomShader = LinearGradient(0f, 720f, 0f, bottomStart, intArrayOf(dark, mid, clear), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            vigLeftW = leftWidth
            vigRightX = rightStart
            vigTopH = topHeight
            vigBottomY = bottomStart
        }

        // Left
        fillPaint.shader = vigLeftShader
        canvas.drawRect(0f, 0f, leftWidth, 720f, fillPaint)
        // Right
        fillPaint.shader = vigRightShader
        canvas.drawRect(rightStart, 0f, 1920f, 720f, fillPaint)
        // Top
        fillPaint.shader = vigTopShader
        canvas.drawRect(0f, 0f, 1920f, topHeight, fillPaint)
        // Bottom
        fillPaint.shader = vigBottomShader
        canvas.drawRect(0f, bottomStart, 1920f, 720f, fillPaint)
        fillPaint.shader = null
    }

    companion object {
        private const val MAX_SPEED_KMH = 240f
        private const val SPEED_ARC_CX = 324f
        private const val SPEED_ARC_CY = 328f
        private const val SPEED_ARC_RADIUS = 196f
        private const val SPEED_ARC_START_DEG = 148f
        private const val SPEED_ARC_SWEEP_DEG = 244f
    }
}
