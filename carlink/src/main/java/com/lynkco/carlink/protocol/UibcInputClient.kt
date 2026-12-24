package com.lynkco.carlink.protocol

import android.view.MotionEvent
import org.json.JSONObject
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure Kotlin ICCOA UIBC (User Input Back Channel, TCP 4321) client.
 * Matches UCarAdapter UibcManager & vivo UibcServer (mp/d.java) UTF-8 JSON wire format.
 */
class UibcInputClient(private val onLog: (String) -> Unit) {

    private val executor = Executors.newSingleThreadExecutor()
    private val connecting = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastConnectAttemptMs: Long = 0L
    private var socket: Socket? = null
    @Volatile
    private var out: DataOutputStream? = null
    @Volatile
    private var lastPhoneIp: String = ""
    @Volatile
    private var lastPort: Int = IccoaProto.Ports.UIBC
    private val txCount = AtomicInteger(0)
    @Volatile
    private var lastMoveTxMs: Long = 0L

    fun connect(phoneIp: String, port: Int = IccoaProto.Ports.UIBC) {
        lastPhoneIp = phoneIp
        lastPort = port
        val now = System.currentTimeMillis()
        if (!connecting.compareAndSet(false, true)) return
        if (now - lastConnectAttemptMs < 1500L && out == null) {
            connecting.set(false)
            return
        }
        lastConnectAttemptMs = now
        executor.execute {
            try {
                closeInternal()
                for (attempt in 1..6) {
                    if (lastPhoneIp.isEmpty()) return@execute
                    try {
                        val s = Socket()
                        s.connect(InetSocketAddress(phoneIp, port), 2000)
                        s.tcpNoDelay = true
                        socket = s
                        out = DataOutputStream(s.getOutputStream())
                        txCount.set(0)
                        onLog("UIBC JSON client connected -> $phoneIp:$port (try #$attempt)")
                        return@execute
                    } catch (t: Throwable) {
                        if (attempt == 6) {
                            onLog("UIBC connect failed ($phoneIp:$port): ${t.message}")
                        } else {
                            try { Thread.sleep(300) } catch (_: InterruptedException) { return@execute }
                        }
                    }
                }
            } finally {
                connecting.set(false)
            }
        }
    }

    fun sendTouch(
        event: MotionEvent,
        viewW: Int,
        viewH: Int,
        sourceW: Int,
        sourceH: Int,
        channelPort: Int = IccoaProto.Ports.RTSP_PRIMARY,
        rotation: Int = 0,
    ) {
        if (viewW <= 0 || viewH <= 0) return
        if (out == null) {
            // Only trigger reconnect on ACTION_DOWN (throttled) to avoid 60Hz ACTION_MOVE reconnect storms
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val ip = lastPhoneIp
                if (ip.isNotEmpty()) connect(ip, lastPort)
            }
            return
        }
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastMoveTxMs < 22L) return
            lastMoveTxMs = now
        }
        val targetW = if (sourceW > 0) sourceW else viewW
        val targetH = if (sourceH > 0) sourceH else viewH
        val count = event.pointerCount.coerceIn(1, 5)

        val json = JSONObject().apply {
            put("type", 1) // TYPE_TOUCH_EVENT
            put("action", event.action)
            put("channel", channelPort)
            put("width", targetW)
            put("height", targetH)
            put("count", count)
            for (i in 0 until count) {
                val u = (event.getX(i) / viewW).coerceIn(0f, 1f)
                val v = (event.getY(i) / viewH).coerceIn(0f, 1f)
                val (nx, ny) = mapTouchToSource(u, v, targetW, targetH, rotation)
                put("trackID$i", event.getPointerId(i))
                put("x$i", nx)
                put("y$i", ny)
            }
        }
        val payload = json.toString().toByteArray(Charsets.UTF_8)
        val n = txCount.incrementAndGet()
        if (n <= 3) {
            onLog("UIBC TX #$n ch=$channelPort rot=$rotation act=${event.action} view=${viewW}x${viewH} src=${targetW}x${targetH} (${json.optInt("x0")},${json.optInt("y0")})")
        }
        executor.execute {
            try {
                out?.write(payload)
                out?.flush()
            } catch (t: Throwable) {
                onLog("UIBC TX err: ${t.message} -> reconnecting")
                closeInternal()
                val ip = lastPhoneIp
                if (ip.isNotEmpty()) connect(ip, lastPort)
            }
        }
    }

    fun disconnect() {
        lastPhoneIp = ""
        executor.execute { closeInternal() }
    }

    private fun closeInternal() {
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        out = null
    }

    companion object {
        /**
         * Maps normalized upright touch coordinates (u, v in [0, 1]) on the rotated TextureView
         * back into the raw phone video buffer coordinates (srcW x srcH).
         *
         * - rot == 3: phone top is on LEFT edge of raw buffer -> displayed +90° CW -> sx = v * srcW, sy = (1 - u) * srcH
         * - rot == 1: phone top is on RIGHT edge of raw buffer -> displayed -90° CCW -> sx = (1 - v) * srcW, sy = u * srcH
         * - rot == 2: 180° rotated -> sx = (1 - u) * srcW, sy = (1 - v) * srcH
         * - rot == 0: normal -> sx = u * srcW, sy = v * srcH
         */
        fun mapTouchToSource(u: Float, v: Float, srcW: Int, srcH: Int, rotation: Int): Pair<Int, Int> {
            val cu = u.coerceIn(0f, 1f)
            val cv = v.coerceIn(0f, 1f)
            val (sx, sy) = when (rotation) {
                3 -> cv * srcW to (1f - cu) * srcH
                1 -> (1f - cv) * srcW to cu * srcH
                2 -> (1f - cu) * srcW to (1f - cv) * srcH
                else -> cu * srcW to cv * srcH
            }
            return sx.toInt().coerceIn(0, (srcW - 1).coerceAtLeast(0)) to
                sy.toInt().coerceIn(0, (srcH - 1).coerceAtLeast(0))
        }
    }
}
