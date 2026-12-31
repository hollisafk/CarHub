package com.carhub.easyconn

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 接收手机端 H.264 硬编流并在 Surface 上硬解。
 *
 * 手机端 MediaProjectServerDataExecuteThread 的 H.264 路径（wantEncoder=2/4）每个包格式：
 *   [4B LE payload length][H.264 payload (Annex-B 或 AVCC)][8B timestamp]
 * 其中首包可能是 SPS/PPS（BUFFER_FLAG_CODEC_CONFIG），后面是普通帧。
 *
 * 解码完全走 MediaCodec + SurfaceView Surface，零拷贝上屏，避免之前 JPEG 每帧解码 1376x848
 * 位图（约 4.7MB/帧）造成的 CPU/内存带宽打满和投屏/触控延迟。
 */
class EasyConnVideoDecoder(
    private val onFrameSize: (Int, Int) -> Unit,
    private val onFirstFrame: () -> Unit,
    private val log: (String) -> Unit,
) {
    private val lock = Object()
    private val running = AtomicBoolean(true)
    private val packets = ArrayDeque<ByteArray>()
    @Volatile private var surface: Surface? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null
    @Volatile private var width = 1376
    @Volatile private var height = 848
    private var reportedW = 0
    private var reportedH = 0
    private var firstPacketAt = 0L
    @Volatile private var firstNotified = false
    private var loggedPackets = 0
    private var loggedConfig = false
    private var dropLogged = false
    private var fedFrames = 0L
    private var fedBytes = 0L
    @Volatile private var releasedFrames = 0L

    private val thread = Thread({ runLoop() }, "EasyConnVideoDec").apply {
        isDaemon = true
        start()
    }

    // 与真亿连 EcVideoPlayer（MediaCodec multi thread）一致：输入与输出渲染分离。
    // 旧版单线程 0 超时轮询会让输出缓冲积压（输入 599 帧只上屏 428 帧），
    // H.264 参考链漂移后画面越来越糊，这里由独立 render 线程阻塞排空输出。
    private val renderThread = Thread({ renderLoop() }, "render_thread").apply {
        isDaemon = true
        start()
    }

    fun setSurface(s: Surface?) {
        synchronized(lock) {
            if (surface === s) return
            surface = s
            // 注意：Surface 往往会比第一个视频包晚几十毫秒创建（Activity 要先 show SurfaceView）。
            // 这里绝不能清空已入队的 H.264 包：首包通常是 SPS/PPS + IDR，丢了它后面全是 P 帧，
            // 解码器永远无法出首帧（黑屏）。
            // Surface 重建（退出/重建界面）时需重建解码器
            val old = codec
            codec = null
            runCatching { old?.stop() }
            runCatching { old?.release() }
            firstNotified = false
            lock.notifyAll()
        }
    }

    /** 10920 读线程调用：只做轻量 NAL 解析 + 入队，立即返回，绝不阻塞网络读 */
    fun feed(packet: ByteArray) {
        if (!running.get() || packet.isEmpty()) return
        if (loggedPackets < 4) {
            loggedPackets++
            log("[Carbit/VIDEO] 包 #$loggedPackets ${packet.size}B hex=${packet.copyOf(minOf(packet.size, 32)).joinToString("") { "%02x".format(it) }}")
        }
        val norm = normalize(packet)
        val nals = parseNals(norm)
        if (nals.isEmpty()) return
        var hasSps = false
        var hasPps = false
        var hasVcl = false
        for (nal in nals) {
            val type = nal[0].toInt() and 0x1F
            when (type) {
                7 -> {
                    sps = nal; hasSps = true
                    // 用 SPS 的真实宽高配置 MediaCodec，别再用默认 1376x848 启动后再等 outputFormat 变化
                    parseSpsSize(nal)?.let { (w, h) ->
                        if (w > 0 && h > 0) {
                            width = w; height = h
                        }
                    }
                }
                8 -> { pps = nal; hasPps = true }
                in 1..5 -> hasVcl = true
                else -> if (type != 6 && type != 9) hasVcl = true
            }
        }
        if ((hasSps || hasPps) && !loggedConfig) {
            loggedConfig = true
            log("[Carbit/VIDEO] 收到 SPS/PPS sps=${sps?.size ?: 0}B pps=${pps?.size ?: 0}B 解析分辨率=${width}x${height}")
        }
        // 纯配置包不入解码队列；解码器配置时用 csd-0 注入
        if (!hasVcl) return
        synchronized(lock) {
            if (firstPacketAt == 0L) firstPacketAt = System.currentTimeMillis()
            // 真亿连接收端队列无上限、逐帧喂给解码器；这里放宽到 240 帧，避免高负载/空闲切换时
            // 丢弃旧 P 帧破坏 H.264 参考链（手机端没有周期性 IDR，一旦丢帧会一直花到下次重连）。
            if (packets.size >= 240) {
                packets.removeFirst()
                if (!dropLogged) {
                    dropLogged = true
                    log("[Carbit/VIDEO] 解码队列积压超过 240 帧，丢弃最旧帧")
                }
            }
            packets.addLast(norm)
            lock.notifyAll()
        }
    }

    private fun runLoop() {
        var active: MediaCodec? = null
        try {
            var pending: ByteArray? = null
            while (running.get()) {
                val s = surface
                if (s == null) {
                    synchronized(lock) {
                        if (surface == null) runCatching { lock.wait(50) }
                    }
                    continue
                }
                var c = codec
                if (c == null) {
                    val csd = buildCsd()
                    if (csd == null) {
                        // 等 SPS/PPS 最多 300ms；超时则用当前参数直接配解码器
                        val started = firstPacketAt
                        if (started == 0L || System.currentTimeMillis() - started < 300) {
                            synchronized(lock) {
                                runCatching { lock.wait(20) }
                            }
                            continue
                        }
                    }
                    c = startCodec(s, csd)
                    if (c == null) {
                        runCatching { Thread.sleep(80) }
                        continue
                    }
                    active = c
                    synchronized(lock) {
                        firstNotified = false
                        codec = c
                        lock.notifyAll()
                    }
                    log("[Carbit/VIDEO] 解码器就绪，等待首帧")
                }
                if (pending == null) {
                    pending = synchronized(lock) {
                        if (packets.isEmpty()) null else packets.removeFirst()
                    }
                }
                val pkt = pending
                if (pkt == null) {
                    synchronized(lock) {
                        if (packets.isEmpty()) runCatching { lock.wait(4) }
                    }
                    continue
                }
                // 真亿连输入线程：dequeueInputBuffer(-1) 阻塞拿输入缓冲，PTS=0、flags=0，绝不丢包；
                // 输出由独立 render 线程阻塞排空并 releaseOutputBuffer(idx, true) 上屏。
                if (feedInput(c, pkt)) {
                    pending = null
                }
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            log("[Carbit/VIDEO] 解码线程异常 ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            val c = active
            synchronized(lock) { if (codec === c) codec = null }
            runCatching { c?.stop() }
            runCatching { c?.release() }
        }
    }

    /** 独立渲染线程：对齐真亿连 b$b RenderThread，dequeueOutputBuffer 阻塞 10ms 持续排空输出并上屏 */
    private fun renderLoop() {
        val info = MediaCodec.BufferInfo()
        try {
        while (running.get()) {
            val c = codec
            if (c == null) {
                synchronized(lock) {
                    if (codec == null) runCatching { lock.wait(20) }
                }
                continue
            }
            val idx = try {
                c.dequeueOutputBuffer(info, 10_000L)
            } catch (_: Throwable) {
                // codec 被重建/释放时可能抛 IllegalStateException，等新解码器
                if (codec === c) runCatching { Thread.sleep(10) }
                continue
            }
            when {
                idx >= 0 -> {
                    val rendered = try {
                        c.releaseOutputBuffer(idx, true); true
                    } catch (_: Throwable) { false }
                    if (rendered) {
                        releasedFrames++
                        if (!firstNotified) {
                            firstNotified = true
                            // 不少硬解器首帧前不单独回调 INFO_OUTPUT_FORMAT_CHANGED（实测展锐 S60 上
                            // Activity 一直收到 0x0，触摸被直接忽略）。首帧上屏时主动从 outputFormat
                            // 解析真实宽高（含 crop）并上报，保证 frameW/frameH 与画面一致。
                            runCatching { c.outputFormat }.getOrNull()?.let { f ->
                                runCatching { updateOutputSize(f) }
                            }
                            log("[Carbit/VIDEO] 首帧 H.264 已解码上屏 ${width}x${height}")
                            onFirstFrame()
                        }
                        val n = releasedFrames
                        if (n == 1L || n % 150L == 0L) {
                            log("[Carbit/VIDEO] 已上屏 #$n（输入 $fedFrames）")
                        }
                    }
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    runCatching {
                        val f = c.outputFormat
                        updateOutputSize(f)
                    }
                }
                idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> { /* API<21，忽略 */ }
                else -> { /* INFO_TRY_AGAIN_LATER：继续阻塞等输出 */ }
            }
        }
        } catch (t: Throwable) {
            log("[Carbit/VIDEO] 渲染线程异常 ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun formatInt(f: MediaFormat, key: String, def: Int): Int =
        runCatching { f.getInteger(key) }.getOrDefault(def)

    private fun updateOutputSize(f: MediaFormat) {
        // 注意：MediaFormat.getInteger(String, int) 在 Android 9 (API28) 上不存在，会 NoSuchMethodError，
        // 只能用单参 getInteger + 默认值兜底。
        var w = formatInt(f, MediaFormat.KEY_WIDTH, width)
        var h = formatInt(f, MediaFormat.KEY_HEIGHT, height)
        // 优先使用 crop 区域，避免编码器对齐后的 stride 尺寸造成比例偏差
        runCatching {
            val cl = formatInt(f, "crop-left", 0)
            val cr = formatInt(f, "crop-right", -1)
            val ct = formatInt(f, "crop-top", 0)
            val cb = formatInt(f, "crop-bottom", -1)
            if (cr >= cl && cb >= ct && cr > 0 && cb > 0) {
                w = cr - cl + 1
                h = cb - ct + 1
            }
        }
        if (w <= 0 || h <= 0) return
        width = w; height = h
        if (w != reportedW || h != reportedH) {
            reportedW = w; reportedH = h
            log("[Carbit/VIDEO] 输出画面尺寸 ${w}x${h}")
            log("[Carbit/VIDEO] outputFormat raw=${formatInt(f, MediaFormat.KEY_WIDTH, 0)}x${formatInt(f, MediaFormat.KEY_HEIGHT, 0)} crop=[${formatInt(f, "crop-left", -1)},${formatInt(f, "crop-top", -1)},${formatInt(f, "crop-right", -1)},${formatInt(f, "crop-bottom", -1)}]")
            onFrameSize(w, h)
        }
    }

    private fun startCodec(s: Surface, csd: ByteArray?): MediaCodec? {
        return try {
            val fmt = MediaFormat.createVideoFormat("video/avc", width, height)
            if (csd != null) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            // 与真亿连 EcVideoPlayer 一致：不设置 KEY_LOW_LATENCY，普通硬解 + Surface 输出
            val c = MediaCodec.createDecoderByType("video/avc")
            try {
                c.configure(fmt, s, null, 0)
                c.start()
            } catch (t: Throwable) {
                runCatching { c.release() }
                throw t
            }
            log("[Carbit/VIDEO] MediaCodec 解码器已启动 ${width}x${height} csd=${csd?.size ?: 0}B")
            c
        } catch (t: Throwable) {
            log("[Carbit/VIDEO] 创建 H.264 解码器失败 ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** 返回 true 表示该包已入解码器（或确定无法处理而丢弃），false 表示输入缓冲暂时没有、需保留稍后重试 */
    private fun feedInput(c: MediaCodec, data: ByteArray): Boolean {
        // 真亿连用 dequeueInputBuffer(-1) 阻塞等缓冲；这里 10ms 超时轮询，效果一致且退出更可控
        val idx = try { c.dequeueInputBuffer(10_000L) } catch (_: Throwable) { -1 }
        if (idx < 0) return false
        val buf = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                c.getInputBuffer(idx)
            } else {
                // API 16-20 没有 getInputBuffer：用 getInputBuffers() 数组按索引取（否则老车机永远拿不到输入缓冲、无画面）。
                @Suppress("DEPRECATION")
                c.inputBuffers.getOrNull(idx)
            }
        } catch (_: Throwable) { null }
        if (buf == null) {
            runCatching { c.queueInputBuffer(idx, 0, 0, 0L, 0) }
            return false
        }
        if (data.size > buf.capacity()) {
            // 单帧超过解码器输入缓冲容量时无法拆分 access unit，只能入空帧归还缓冲并记一次日志
            runCatching { c.queueInputBuffer(idx, 0, 0, 0L, 0) }
            if (!dropLogged) {
                dropLogged = true
                log("[Carbit/VIDEO] 单帧 ${data.size}B 超过解码输入缓冲 ${buf.capacity()}B，已跳过")
            }
            return true
        }
        try {
            buf.clear()
            buf.put(data)
            // 与真亿连完全一致：PTS 恒为 0，避免 MIUI/SurfaceFlinger 按伪造的 60fps 时间戳跳帧
            c.queueInputBuffer(idx, 0, data.size, 0L, 0)
            fedFrames++
            fedBytes += data.size
            if (fedFrames == 1L || fedFrames % 150L == 0L) {
                log("[Carbit/VIDEO] 已喂解码 #$fedFrames ${data.size}B 累计 ${fedBytes}B 已上屏 $releasedFrames")
            }
            return true
        } catch (t: Throwable) {
            runCatching { c.queueInputBuffer(idx, 0, 0, 0L, 0) }
            if (!dropLogged) {
                dropLogged = true
                log("[Carbit/VIDEO] 喂解码异常 ${t.javaClass.simpleName}: ${t.message}")
            }
            return true
        }
    }

    private class BitReader(private val d: ByteArray) {
        var pos = 0
        fun bit(): Int {
            val b = (((d[pos shr 3].toInt() and 0xFF) shr (7 - (pos and 7))) and 1)
            pos++
            return b
        }
        fun bits(n: Int): Int {
            var v = 0
            repeat(n) { v = (v shl 1) or bit() }
            return v
        }
        fun ue(): Int {
            var z = 0
            while (bit() == 0) {
                z++
                if (z > 31) throw IllegalStateException("ue overflow")
            }
            var v = 0
            repeat(z) { v = (v shl 1) or bit() }
            return ((1 shl z) - 1) + v
        }
        fun se(): Int {
            val k = ue()
            return if ((k and 1) == 1) (k + 1) / 2 else -(k / 2)
        }
    }

    private fun rbspAfterNalHeader(nal: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(nal.size)
        var zeros = 0
        for (i in 1 until nal.size) {
            val b = nal[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            out.write(b)
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /** 从 SPS 解析真实显示宽高（含 frame_crop），供 MediaCodec.configure 直接用正确分辨率 */
    private fun parseSpsSize(nal: ByteArray): Pair<Int, Int>? = runCatching {
        if (nal.size < 4) return@runCatching null
        val r = BitReader(rbspAfterNalHeader(nal))
        val profile = r.bits(8)
        r.bits(8); r.bits(8)
        r.ue() // seq_parameter_set_id
        var chroma = 1
        val high = profile == 100 || profile == 110 || profile == 122 || profile == 244 ||
            profile == 44 || profile == 83 || profile == 86 || profile == 118 || profile == 128 ||
            profile == 138 || profile == 139 || profile == 134 || profile == 135
        if (high) {
            chroma = r.ue()
            if (chroma == 3) r.bit()
            r.ue(); r.ue()
            r.bit()
            if (r.bit() == 1) return@runCatching null // scaling_matrix 几乎不会出现在手机实时投屏
        }
        r.ue() // log2_max_frame_num_minus4
        val poc = r.ue()
        if (poc == 0) {
            r.ue()
        } else if (poc == 1) {
            r.bit(); r.se(); r.se()
            repeat(r.ue()) { r.se() }
        }
        r.ue() // max_num_ref_frames
        r.bit() // gaps_in_frame_num_value_allowed_flag
        val wMbs = r.ue() + 1
        val hMap = r.ue() + 1
        val frameOnly = r.bit()
        if (frameOnly == 0) r.bit()
        r.bit() // direct_8x8_inference_flag
        var cl = 0; var cr = 0; var ct = 0; var cb = 0
        if (r.bit() == 1) {
            cl = r.ue(); cr = r.ue(); ct = r.ue(); cb = r.ue()
        }
        val subW = if (chroma == 1 || chroma == 2) 2 else 1
        val subH = if (chroma == 1) 2 else 1
        val w = wMbs * 16 - (cl + cr) * subW
        val h = (2 - frameOnly) * hMap * 16 - (ct + cb) * subH * (2 - frameOnly)
        if (w > 0 && h > 0) w to h else null
    }.getOrNull()

    private fun buildCsd(): ByteArray? {
        val s = sps ?: return null
        val p = pps ?: return null
        val out = ByteArrayOutputStream(s.size + p.size + 8)
        out.write(byteArrayOf(0, 0, 0, 1)); out.write(s)
        out.write(byteArrayOf(0, 0, 0, 1)); out.write(p)
        return out.toByteArray()
    }

    private fun looksAvcc(data: ByteArray): Boolean {
        var off = 0
        var count = 0
        while (off + 4 <= data.size && count < 512) {
            val len = ((data[off].toInt() and 0xFF) shl 24) or
                ((data[off + 1].toInt() and 0xFF) shl 16) or
                ((data[off + 2].toInt() and 0xFF) shl 8) or
                (data[off + 3].toInt() and 0xFF)
            if (len <= 0 || len > data.size - off - 4) return false
            off += 4 + len
            count++
        }
        return off == data.size && count > 0
    }

    private fun normalize(data: ByteArray): ByteArray {
        if (!looksAvcc(data)) return data // 已是 Annex-B（或未知格式交由解码器）
        val out = ByteArrayOutputStream(data.size + 32)
        var off = 0
        while (off + 4 <= data.size) {
            val len = ((data[off].toInt() and 0xFF) shl 24) or
                ((data[off + 1].toInt() and 0xFF) shl 16) or
                ((data[off + 2].toInt() and 0xFF) shl 8) or
                (data[off + 3].toInt() and 0xFF)
            if (len <= 0 || off + 4 + len > data.size) break
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(data, off + 4, len)
            off += 4 + len
        }
        return out.toByteArray()
    }

    private fun parseNals(data: ByteArray): List<ByteArray> {
        val res = ArrayList<ByteArray>(4)
        var i = 0
        val n = data.size
        while (i + 2 < n) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                val scLen = when {
                    data[i + 2] == 1.toByte() -> 3
                    i + 3 < n && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                    else -> 0
                }
                if (scLen > 0) {
                    val start = i + scLen
                    var end = n
                    var k = start
                    while (k + 2 < n) {
                        if (data[k] == 0.toByte() && data[k + 1] == 0.toByte()) {
                            if (data[k + 2] == 1.toByte() ||
                                (k + 3 < n && data[k + 2] == 0.toByte() && data[k + 3] == 1.toByte())
                            ) {
                                end = k
                                break
                            }
                        }
                        k++
                    }
                    if (end > start) res.add(data.copyOfRange(start, end))
                    i = end
                    continue
                }
            }
            i++
        }
        return res
    }

    fun release() {
        if (!running.compareAndSet(true, false)) return
        synchronized(lock) { lock.notifyAll() }
        runCatching { thread.interrupt() }
        runCatching { renderThread.interrupt() }
    }
}