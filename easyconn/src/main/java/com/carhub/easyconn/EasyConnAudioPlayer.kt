package com.carhub.easyconn

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 播放手机经 P2C 通道（10922 首帧 0x00020000 的连接）推来的音频。
 *
 * 协议（com.miui.carlink classes8.dex / net.easyconn.carman）：
 *   - 0x00020090 ECP_P2C_AUDIO_START：JSON {"type","sampleRate","channel","format","maxDataSize","cacheTime"}
 *   - 0x60000030 ECP_P2C_AUDIO_MUSIC_DATA：body 直接是原始 PCM 字节（16bit 小端，按 START 里的参数）
 *   - 0x000200D0 ECP_P2C_AUDIO_STOP
 *
 * 低延迟 + 不断音的做法：
 *  - 手机端每帧 7680B = 1920 帧 = 40ms，但实际发包节奏与平板播放时钟有约 1% 漂移；
 *  - 绝不再“整帧丢弃”（一次丢 40ms 听感就是音频隔几秒断一下）。队列只做 8 帧安全上限，
 *    正常靠播放端微调速率（在队列 4~5 帧之间做 ±1%~3% 线性重采样）把缓冲拉回低水位；
 *  - AudioTrack 用低延迟通路，写线程把 40ms 拆成 10ms 小块阻塞写。
 */
class EasyConnAudioPlayer(private val log: (String) -> Unit) {

    @Volatile private var track: AudioTrack? = null
    @Volatile private var sampleRate = 48000
    @Volatile private var channels = 2
    @Volatile private var encoding = AudioFormat.ENCODING_PCM_16BIT

    /** 40ms 一帧；32 帧（1.28s）上限仅防极端异常，正常靠重采样把水位稳在 3~5 帧 */
    private val queue = LinkedBlockingQueue<ByteArray>(32)
    private val running = AtomicBoolean(true)
    @Volatile private var playbackStarted = false
    @Volatile private var trackCreatedAt = 0L
    @Volatile private var firstPacketAt = 0L
    @Volatile private var droppedFrames = 0L
    @Volatile private var droppedLogged = 0
    @Volatile private var resampledLogged = 0

    private val writer = thread(name = "EasyConnAudio", isDaemon = true) {
        while (running.get()) {
            val t = track
            if (t == null) {
                try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                continue
            }
            // 起播前攒 4 帧（160ms）抖动缓冲；若 400ms 内没攒够也先起播，避免一直静音
            if (!playbackStarted) {
                val waited = System.currentTimeMillis() - (if (firstPacketAt > 0L) firstPacketAt else trackCreatedAt)
                if (queue.size < 4 && waited < 400) {
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                    continue
                }
                playbackStarted = true
            }
            // 按队列水位调整这一帧播放速率（线性重采样），把水位拉回 3~4 帧（120~160ms）：
            // 水位高就加速消耗，水位低就略放慢填补，禁止整帧丢弃（丢 40ms 一听就是断音）。
            val qSize = queue.size
            val ratio = when {
                qSize >= 8 -> 0.92f
                qSize >= 6 -> 0.95f
                qSize >= 5 -> 0.975f
                qSize <= 1 -> 1.02f
                else -> 1f
            }
            val raw = try { queue.take() } catch (_: InterruptedException) { break }
            val frame = if (ratio != 1f) {
                if (resampledLogged < 4) {
                    resampledLogged++
                    log("[Audio] 弹性缓冲 q=$qSize 重采样 x$ratio")
                }
                resamplePcm16(raw, ratio, channels)
            } else raw
            try {
                val bytesPer10ms = (sampleRate * channels * 2 / 100).coerceAtLeast(320)
                var off = 0
                while (off < frame.size && running.get()) {
                    val len = minOf(bytesPer10ms, frame.size - off)
                    var done = 0
                    while (done < len && running.get()) {
                        // 四参 write（WRITE_BLOCKING）是 API 23 才有的，安卓 5.1 及以前走三参重载，
                        // 否则 NoSuchMethodError 会被外层 catch 吞掉，表现为连上却一直没声音。
                        val n = if (Build.VERSION.SDK_INT >= 23) {
                            t.write(frame, off + done, len - done, AudioTrack.WRITE_BLOCKING)
                        } else {
                            @Suppress("DEPRECATION")
                            t.write(frame, off + done, len - done)
                        }
                        if (n <= 0) break
                        done += n
                    }
                    if (done <= 0) break
                    off += done
                }
            } catch (_: Throwable) {}
        }
    }

    /** 16bit 小端 PCM 线性重采样：ratio>1 拉长（输出更多样本），ratio<1 压短 */
    private fun resamplePcm16(src: ByteArray, ratio: Float, ch: Int): ByteArray {
        val frameBytes = ch * 2
        val srcFrames = src.size / frameBytes
        if (srcFrames < 2 || frameBytes <= 0) return src
        val dstFrames = (srcFrames * ratio).toInt().coerceAtLeast(1)
        val out = ByteArray(dstFrames * frameBytes)
        for (i in 0 until dstFrames) {
            val pos = i / ratio
            val i0 = pos.toInt().coerceIn(0, srcFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(srcFrames - 1)
            val frac = pos - i0
            for (c in 0 until ch) {
                val s0 = ((src[i0 * frameBytes + c * 2].toInt() and 0xFF) or
                    (src[i0 * frameBytes + c * 2 + 1].toInt() shl 8)).toShort().toInt()
                val s1 = ((src[i1 * frameBytes + c * 2].toInt() and 0xFF) or
                    (src[i1 * frameBytes + c * 2 + 1].toInt() shl 8)).toShort().toInt()
                val v = (s0 + (s1 - s0) * frac).toInt().coerceIn(-32768, 32767)
                val o = i * frameBytes + c * 2
                out[o] = (v and 0xFF).toByte()
                out[o + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    /** 收到 AUDIO_START（JSON 文本）：按手机给的采样率/声道/编码重建 AudioTrack */
    fun onStart(json: String) {
        try {
            val o = JSONObject(json)
            val rate = o.optInt("sampleRate", 48000).takeIf { it in 8000..192000 } ?: 48000
            val chCnt = o.optInt("channel", 2).let { if (it >= 2) 2 else 1 }
            // 手机端 JSON 里的 format=3 实测是 16bit PCM（每帧 7680B / 40ms = 48000×2ch×2B），
            // 不是 Android 的 ENCODING_PCM_8BIT(3)；按 8bit 播就是噪音。这里固定按 PCM_16BIT 播。
            val fmt = AudioFormat.ENCODING_PCM_16BIT
            sampleRate = rate
            channels = chCnt
            encoding = fmt
            recreateTrack()
            log("[Audio] AUDIO_START type=${o.optString("type")} rate=$rate ch=$chCnt fmt=$fmt maxDataSize=${o.optInt("maxDataSize")} cacheTime=${o.optInt("cacheTime")}")
        } catch (t: Throwable) {
            log("[Audio] AUDIO_START 解析失败 ${t.message} json=${json.take(160)}")
            recreateTrack()
        }
    }

    private fun recreateTrack() {
        queue.clear()
        playbackStarted = false
        firstPacketAt = 0L
        droppedFrames = 0
        droppedLogged = 0
        resampledLogged = 0
        try { track?.stop(); track?.release() } catch (_: Throwable) {}
        track = null
        val chMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = try {
            AudioTrack.getMinBufferSize(sampleRate, chMask, encoding)
        } catch (_: Throwable) { -1 }
        if (minBuf <= 0) {
            log("[Audio] AudioTrack 参数不支持 rate=$sampleRate ch=$channels fmt=$encoding，退回 48k/16bit")
            sampleRate = 48000
            encoding = AudioFormat.ENCODING_PCM_16BIT
        }
        val mask2 = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min2 = AudioTrack.getMinBufferSize(sampleRate, mask2, encoding).coerceAtLeast(4096)
        val bufSize = min2  // 最小缓冲（48k/立体声/16bit 约 80ms）
        val t = try {
            if (Build.VERSION.SDK_INT >= 23) {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(encoding)
                            .setSampleRate(sampleRate)
                            .setChannelMask(mask2)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .apply {
                        if (Build.VERSION.SDK_INT >= 26) {
                            try { setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) } catch (_: Throwable) {}
                        }
                    }
                    .build()
            } else {
                // 安卓 6.0 以下没有 AudioTrack.Builder，只能走老构造函数——而且必须是「六参」那个：
                //   AudioTrack(streamType, sampleRateInHz, channelConfig, audioFormat, bufferSizeInBytes, mode)
                // 不能调七参重载：它其实是 (streamType, 采样率, 声道, 编码, 缓冲, 模式, 会话)，
                // 把 USAGE_MEDIA(=1) 当流类型、CONTENT_TYPE_MUSIC(=2) 当采样率传进去，安卓 5.1 会直接抛
                // IllegalArgumentException("Invalid sample rate 2")，被外层 catch 吞掉 → 连上却一直没声音。
                // 这里与 CarLink 的 AudioTrackCompat 保持一致：低版本按 STREAM_MUSIC 申请。
                @Suppress("DEPRECATION")
                AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    sampleRate,
                    mask2,
                    encoding,
                    bufSize,
                    AudioTrack.MODE_STREAM,
                )
            }
        } catch (t: Throwable) {
            log("[Audio] 创建 AudioTrack 失败 ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (t != null) {
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                log("[Audio] AudioTrack 未就绪 state=${t.state} api=${Build.VERSION.SDK_INT}")
                runCatching { t.release() }
                return
            }
            var effectiveBufFrames = 0
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    // 保留约 80ms 硬件缓冲（3840 帧）。之前压到 20ms，遇到 40ms 一整帧
                    // 的网络到达抖动就会 Hardware underrun 造成周期性断音。
                    effectiveBufFrames = t.setBufferSizeInFrames(3840)
                } catch (_: Throwable) {}
            }
            trackCreatedAt = System.currentTimeMillis()
            try { t.play() } catch (e: Throwable) {
                log("[Audio] AudioTrack play 失败 ${e.javaClass.simpleName}: ${e.message}")
            }
            track = t
            log("[Audio] AudioTrack 已启动 api=${Build.VERSION.SDK_INT} rate=$sampleRate ch=$channels fmt=$encoding buf=$bufSize effFrames=$effectiveBufFrames")
        }
    }

    /** 收到 MUSIC_DATA（原始 PCM）：非阻塞入队；靠重采样控水位，只有极端堆积（>960ms）才丢帧保护 */
    fun onPcm(data: ByteArray) {
        if (track == null) return
        if (firstPacketAt == 0L) firstPacketAt = System.currentTimeMillis()
        if (queue.size >= 24) {
            // 极端网络突发保护：只保留最新 24 帧（960ms），避免延迟无限增大
            while (queue.size >= 24) queue.poll()
            droppedFrames++
            if (droppedLogged < 3 || droppedFrames % 50 == 0L) {
                droppedLogged++
                log("[Audio] 队列异常堆积 >960ms，丢弃最旧帧 #$droppedFrames（queue=${queue.size}）")
            }
        }
        queue.offer(data)
    }

    fun onStop() {
        queue.clear()
        playbackStarted = false
        try { track?.pause(); track?.flush() } catch (_: Throwable) {}
    }

    fun release() {
        running.set(false)
        queue.clear()
        writer.interrupt()
        try { track?.stop(); track?.release() } catch (_: Throwable) {}
        track = null
    }
}