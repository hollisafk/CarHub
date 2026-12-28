package com.lynkco.carlink.protocol

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin ICCOA Audio receiver & multi-stream player.
 * Connects to phone's MEDIA TCP server (port 57229), decrypts AES-128-GCM audio frames,
 * manages AAOS / Lynk&Co 820A AudioFocus per stream (required to unmute BUS01_NAV_GUIDANCE
 * and BUS00_MEDIA on the hardware DSP amp), and routes each audioType independently:
 *  - STREAM_CAST_MUSIC (16): ADTS AAC ("audio/mp4a-latm") via MediaCodec -> AudioTrack
 *  - STREAM_TTS (6, AMap nav voice) & others: raw PCM ("audio/pcm") -> AudioTrack
 */
class IccoaAudioPlayer(
    private val audioManager: AudioManager? = null,
    private val onLog: (String) -> Unit,
    /** 当前手机品牌：OPPO Car+ 的音频焦点丢失有 4000ms 冷却窗口（官方 SDK 做法）。 */
    private val vendorProvider: () -> PhoneVendor = { PhoneVendor.GENERIC },
) {

    companion object {
        const val MIME_PCM = "audio/pcm"
        const val MIME_AAC = "audio/mp4a-latm"
        const val STREAM_VOICE_CALL = 2
        const val STREAM_PHONE = 3
        const val STREAM_VR = 4
        const val STREAM_RING = 5
        const val STREAM_TTS = 6
        const val STREAM_CAST_MUSIC = 16
        private const val TRANSIENT_FOCUS_IDLE_MS = 2500L
        private const val FOCUS_RETRY_COOLDOWN_MS = 1500L

        internal fun isAdtsFrame(data: ByteArray): Boolean {
            if (data.size < 7) return false
            val b0 = data[0].toInt() and 0xFF
            val b1 = data[1].toInt() and 0xFF
            // ADTS syncword = 0xFFF, layer (bits 2..1 of b1) MUST be 00
            if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) return false
            val frameLen = ((data[3].toInt() and 0x03) shl 11) or
                ((data[4].toInt() and 0xFF) shl 3) or
                ((data[5].toInt() and 0xE0) ushr 5)
            return frameLen in 7..data.size
        }

        private fun buildAacCsd0(sampleRate: Int, channels: Int): ByteArray {
            val srIdx = when (sampleRate) {
                96000 -> 0
                88200 -> 1
                64000 -> 2
                48000 -> 3
                44100 -> 4
                32000 -> 5
                24000 -> 6
                22050 -> 7
                16000 -> 8
                12000 -> 9
                11025 -> 10
                8000 -> 11
                else -> 3 // 48000
            }
            val profile = 2 // AAC-LC
            val ch = channels.coerceIn(1, 2)
            val b0 = ((profile shl 3) or (srIdx shr 1)) and 0xFF
            val b1 = (((srIdx and 1) shl 7) or (ch shl 3)) and 0xFF
            return byteArrayOf(b0.toByte(), b1.toByte())
        }
    }

    private val focusIdleExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarLinkAudioFocusIdle").apply { isDaemon = true }
    }

    private inner class StreamPlayer(
        val audioType: Int,
        var sampleRate: Int,
        var channels: Int,
        var mimeType: String,
        var explicitMime: Boolean = false
    ) {
        private val lock = Any()
        private var audioTrack: AudioTrack? = null
        private var codec: MediaCodec? = null
        private val bufferInfo = MediaCodec.BufferInfo()
        private var decodedFrames = 0L
        private var focusToken: AudioFocusToken? = null
        @Volatile
        private var hasFocus: Boolean = false
        @Volatile
        private var focusLostPermanently: Boolean = false
        @Volatile
        private var lastFocusAttemptMs: Long = 0L
        @Volatile
        private var lastFrameAtMs: Long = 0L
        private var idleAbandonFuture: ScheduledFuture<*>? = null

        private fun isTransientStream(): Boolean {
            return audioType == STREAM_TTS ||
                audioType == STREAM_VR ||
                audioType == STREAM_RING ||
                audioType == STREAM_VOICE_CALL ||
                audioType == STREAM_PHONE
        }

        /**
         * Android 4.1–4.4 没有 [AudioAttributes]（API 21 才有），这些版本返回 null，
         * 由调用方退回 legacy stream type；5.0+ 行为不变。
         */
        private fun buildAudioAttributes(): AudioAttributes? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null
            val (usage, contentType) = when (audioType) {
                STREAM_TTS -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to AudioAttributes.CONTENT_TYPE_SPEECH
                STREAM_VOICE_CALL, STREAM_PHONE -> AudioAttributes.USAGE_VOICE_COMMUNICATION to AudioAttributes.CONTENT_TYPE_SPEECH
                // USAGE_ASSISTANT 是 API 26 才加的用途。安卓 5.1 的 AudioAttributes.Builder.setUsage 是白名单校验，
                // 传 16 直接抛 IllegalArgumentException（音轨建不起来）。低版本退回媒体用途，音量档跟音乐一致。
                STREAM_VR -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    AudioAttributes.USAGE_ASSISTANT to AudioAttributes.CONTENT_TYPE_SPEECH
                } else {
                    AudioAttributes.USAGE_MEDIA to AudioAttributes.CONTENT_TYPE_SPEECH
                }
                STREAM_RING -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE to AudioAttributes.CONTENT_TYPE_SONIFICATION
                else -> AudioAttributes.USAGE_MEDIA to AudioAttributes.CONTENT_TYPE_MUSIC
            }
            // Do NOT call setLegacyStreamType(STREAM_MUSIC) on API 28: AOSP 9's
            // setInternalLegacyStreamType unconditionally overwrites mUsage -> USAGE_MEDIA
            // and mContentType -> CONTENT_TYPE_MUSIC, breaking BUS01_NAV_GUIDANCE routing.
            return AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .build()
        }

        @Suppress("DEPRECATION")
        private fun legacyStreamType(): Int = when (audioType) {
            STREAM_VOICE_CALL, STREAM_PHONE -> AudioManager.STREAM_VOICE_CALL
            STREAM_RING -> AudioManager.STREAM_RING
            STREAM_TTS, STREAM_VR -> AudioManager.STREAM_MUSIC
            else -> AudioManager.STREAM_MUSIC
        }

        private fun focusGainType(): Int {
            return when (audioType) {
                STREAM_TTS, STREAM_RING -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                STREAM_VR -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                STREAM_VOICE_CALL, STREAM_PHONE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                else -> AudioManager.AUDIOFOCUS_GAIN
            }
        }

        /** 焦点丢失是否落在「请求后 N 毫秒」的冷却窗口内（只有 OPPO 有窗口，其余品牌 N 恒为 1500 但只对 OPPO 生效）。 */
        private fun shouldIgnoreFocusLoss(change: Int): Boolean {
            if (change != AudioManager.AUDIOFOCUS_LOSS && change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                return false
            }
            if (vendorProvider() != PhoneVendor.OPPO) return false
            val ignoreMs = VendorCompatPolicy.audioFocusLossIgnoreMs(PhoneVendor.OPPO)
            if (ignoreMs <= 0L) return false
            val sinceRequest = System.currentTimeMillis() - lastFocusAttemptMs
            return sinceRequest in 0 until ignoreMs
        }

        private fun ensureAudioFocusLocked(explicitStart: Boolean = false) {            val am = audioManager ?: return
            if (explicitStart) {
                focusLostPermanently = false
            }
            if (hasFocus) return
            if (!explicitStart && focusLostPermanently) return
            val now = System.currentTimeMillis()
            if (!explicitStart && now - lastFocusAttemptMs < FOCUS_RETRY_COOLDOWN_MS) return
            lastFocusAttemptMs = now
            val attrs = buildAudioAttributes()
            val gain = focusGainType()
            try {
                val result = AudioFocusCompat.request(
                    audioManager = am,
                    attributes = attrs,
                    legacyStreamType = legacyStreamType(),
                    gain = gain,
                ) { change ->
                    // OPPO Car+ 官方 SDK（AudioPlayerMgr.ignoreRequestAudioFocusIfNeeded）在拿到焦点后的
                    // 4000ms 内忽略丢失事件，防止中控/导航两条流来回抢焦点把声音掐断。
                    if (shouldIgnoreFocusLoss(change)) {
                        onLog(
                            "AUDIO[type=$audioType] AudioFocus loss(change=$change) ignored " +
                                "(${VendorCompatPolicy.audioFocusLossIgnoreMs(vendorProvider())}ms 冷却窗口, " +
                                "sinceRequest=${System.currentTimeMillis() - lastFocusAttemptMs}ms)",
                        )
                    } else {
                        when (change) {
                            AudioManager.AUDIOFOCUS_GAIN -> {
                                hasFocus = true
                                focusLostPermanently = false
                            }
                            AudioManager.AUDIOFOCUS_LOSS -> {
                                hasFocus = false
                                focusLostPermanently = true
                                onLog("AUDIO[type=$audioType] AudioFocus lost permanently (change=$change)")
                            }
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                                hasFocus = false
                                lastFocusAttemptMs = System.currentTimeMillis()
                                onLog("AUDIO[type=$audioType] AudioFocus lost transiently (change=$change)")
                            }
                        }
                    }
                }
                focusToken = result.token
                hasFocus = result.result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                onLog("AUDIO[type=$audioType] requestAudioFocus(gain=$gain, usage=${attrs?.usage ?: "legacy(${legacyStreamType()})"}, sdk=${Build.VERSION.SDK_INT}) -> ${result.result}")
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] requestAudioFocus err: ${t.message}")
            }
        }

        private fun abandonAudioFocusLocked() {
            idleAbandonFuture?.cancel(false)
            idleAbandonFuture = null
            val token = focusToken ?: return
            val am = audioManager ?: return
            try {
                val res = AudioFocusCompat.abandon(am, token)
                onLog("AUDIO[type=$audioType] abandonAudioFocus -> $res")
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] abandonAudioFocus err: ${t.message}")
            } finally {
                hasFocus = false
                focusToken = null
            }
        }

        private fun scheduleTransientIdleAbandonLocked() {
            if (!isTransientStream() || audioManager == null) return
            lastFrameAtMs = System.currentTimeMillis()
            idleAbandonFuture?.cancel(false)
            idleAbandonFuture = focusIdleExec.schedule({
                synchronized(lock) {
                    if (hasFocus && System.currentTimeMillis() - lastFrameAtMs >= TRANSIENT_FOCUS_IDLE_MS - 100L) {
                        abandonAudioFocusLocked()
                    }
                }
            }, TRANSIENT_FOCUS_IDLE_MS, TimeUnit.MILLISECONDS)
        }

        fun updateConfig(sr: Int, ch: Int, mime: String, isExplicit: Boolean) {
            synchronized(lock) {
                val changed = sampleRate != sr || channels != ch || mimeType != mime
                sampleRate = sr
                channels = ch
                mimeType = mime
                if (isExplicit) explicitMime = true
                if (changed) {
                    releaseLocked()
                }
                ensureAudioFocusLocked(explicitStart = true)
                ensureReadyLocked()
                scheduleTransientIdleAbandonLocked()
            }
        }

        fun pauseAndFlush(releaseTransientFocus: Boolean = true) {
            synchronized(lock) {
                try {
                    audioTrack?.pause()
                    audioTrack?.flush()
                } catch (_: Throwable) {
                }
                if (releaseTransientFocus && isTransientStream()) {
                    abandonAudioFocusLocked()
                }
            }
        }

        fun resume() {
            synchronized(lock) {
                ensureAudioFocusLocked(explicitStart = true)
                ensureReadyLocked()
                try {
                    audioTrack?.play()
                } catch (_: Throwable) {
                }
                scheduleTransientIdleAbandonLocked()
            }
        }

        fun writeFrame(data: ByteArray) {
            if (data.isEmpty()) return
            synchronized(lock) {
                // Auto-detect ADTS AAC only for STREAM_CAST_MUSIC or when explicit mimeType was not yet set
                if (!explicitMime && mimeType != MIME_AAC && isAdtsFrame(data)) {
                    onLog("AUDIO[type=$audioType] auto-detected ADTS AAC (${data.size}B) -> switching to MediaCodec")
                    mimeType = MIME_AAC
                    releaseLocked()
                }
                ensureAudioFocusLocked()
                ensureReadyLocked()
                if (mimeType == MIME_AAC) {
                    decodeAacAndPlayLocked(data)
                } else {
                    writePcmLocked(data, 0, data.size)
                }
                scheduleTransientIdleAbandonLocked()
            }
        }

        fun release() {
            synchronized(lock) {
                releaseLocked()
            }
        }

        private fun ensureReadyLocked() {
            if (mimeType == MIME_AAC && codec == null) {
                initAacCodecLocked()
            }
            if (audioTrack == null) {
                initTrackLocked(sampleRate, channels)
            }
        }

        private fun initAacCodecLocked() {
            try {
                val format = MediaFormat.createAudioFormat(MIME_AAC, sampleRate, channels)
                format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                format.setInteger(MediaFormat.KEY_IS_ADTS, 1)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(buildAacCsd0(sampleRate, channels)))
                val dec = MediaCodec.createDecoderByType(MIME_AAC)
                dec.configure(format, null, null, 0)
                dec.start()
                codec = dec
                onLog("AUDIO[type=$audioType] AAC MediaCodec ready (${sampleRate}Hz, ${channels}ch)")
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] AAC MediaCodec init err: ${t.message}")
                codec = null
            }
        }

        private fun decodeAacAndPlayLocked(adtsData: ByteArray) {
            val dec = codec ?: return
            try {
                // Split concatenated ADTS frames if a single TCP payload packs multiple frames
                var pos = 0
                val total = adtsData.size
                while (pos < total) {
                    var chunkLen = total - pos
                    if (pos + 7 <= total &&
                        (adtsData[pos].toInt() and 0xFF) == 0xFF &&
                        (adtsData[pos + 1].toInt() and 0xF0) == 0xF0
                    ) {
                        val frameLen = ((adtsData[pos + 3].toInt() and 0x03) shl 11) or
                            ((adtsData[pos + 4].toInt() and 0xFF) shl 3) or
                            ((adtsData[pos + 5].toInt() and 0xE0) ushr 5)
                        if (frameLen in 7..(total - pos)) {
                            chunkLen = frameLen
                        }
                    }

                    val inIdx = dec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = io.github.gcbond.openhc.platform.compat.PlatformCompat
                            .inputBuffer(dec, inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            inBuf.put(adtsData, pos, chunkLen)
                            dec.queueInputBuffer(inIdx, 0, chunkLen, System.nanoTime() / 1000L, 0)
                        }
                    }
                    pos += chunkLen

                    // Drain all decoded PCM output buffers
                    var drainRounds = 0
                    while (drainRounds++ < 16) {
                        val outIdx = dec.dequeueOutputBuffer(bufferInfo, if (drainRounds == 1) 2_000L else 0L)
                        when {
                            outIdx >= 0 -> {
                                val outBuf = io.github.gcbond.openhc.platform.compat.PlatformCompat
                                    .outputBuffer(dec, outIdx)
                                if (outBuf != null && bufferInfo.size > 0) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val pcm = ByteArray(bufferInfo.size)
                                    outBuf.get(pcm)
                                    writePcmLocked(pcm, 0, pcm.size)
                                    val c = ++decodedFrames
                                    if (c == 1L || c % 500L == 0L) {
                                        onLog("AUDIO[type=$audioType] AAC decoded #$c -> ${pcm.size}B PCM (${sampleRate}Hz, ${channels}ch)")
                                    }
                                }
                                dec.releaseOutputBuffer(outIdx, false)
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val outFmt = dec.outputFormat
                                val newSr = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                    outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                } else sampleRate
                                val newCh = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                    outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                } else channels
                                onLog("AUDIO[type=$audioType] AAC output format: ${newSr}Hz, ${newCh}ch")
                                if (newSr != sampleRate || newCh != channels || audioTrack == null) {
                                    sampleRate = newSr
                                    channels = newCh
                                    releaseTrackOnlyLocked()
                                    initTrackLocked(newSr, newCh)
                                }
                            }
                            else -> break
                        }
                    }
                }
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] AAC decode err: ${t.message} -> resetting codec")
                releaseCodecOnlyLocked()
                initAacCodecLocked()
            }
        }

        private fun writePcmLocked(pcm: ByteArray, offset: Int, length: Int) {
            if (audioTrack == null) {
                initTrackLocked(sampleRate, channels)
            }
            val track = audioTrack ?: return
            try {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                track.write(pcm, offset, length)
            } catch (_: Throwable) {
            }
        }

        private fun initTrackLocked(sr: Int, ch: Int) {
            try {
                val chOut = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minBuf = AudioTrack.getMinBufferSize(sr, chOut, AudioFormat.ENCODING_PCM_16BIT)
                    .coerceAtLeast(8192)
                val attrs = buildAudioAttributes()
                val bufferBytes = minBuf * 2
                val track = AudioTrackCompat.create(
                    attributes = attrs,
                    legacyStreamType = legacyStreamType(),
                    sampleRate = sr,
                    channelMask = chOut,
                    bufferSizeInBytes = bufferBytes,
                )
                track.play()
                audioTrack = track
                onLog("AudioTrack[type=$audioType] ready (${sr}Hz, ${ch}ch, usage=${attrs?.usage ?: "legacy(${legacyStreamType()})"}, mime=$mimeType, buf=${bufferBytes}B, sdk=${Build.VERSION.SDK_INT})")
            } catch (t: Throwable) {
                onLog("AudioTrack[type=$audioType] init err: ${t.message}")
            }
        }

        private fun releaseCodecOnlyLocked() {
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            codec = null
        }

        private fun releaseTrackOnlyLocked() {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.release()
            } catch (_: Throwable) {
            }
            audioTrack = null
        }

        private fun releaseLocked() {
            releaseCodecOnlyLocked()
            releaseTrackOnlyLocked()
            abandonAudioFocusLocked()
        }
    }

    private val running = AtomicBoolean(false)
    private val streams = ConcurrentHashMap<Int, StreamPlayer>()
    private var socket: Socket? = null
    private val rxFrames = AtomicLong(0)

    /**
     * 取某一路的播放器，没有就建一个。
     *
     * 这里不能写 `streams.computeIfAbsent`：它是 Java 8 加到 Map/ConcurrentHashMap 上的方法，
     * 安卓 7.0（API 24）以前不存在，安卓 5.1 车机上一调就 NoSuchMethodError（CarLink 一收到音频
     * configure 就崩）。putIfAbsent 是 Java 5 就有的接口，API 22 上正常。
     * 并发竞态时以先放进去的为准，多建出来的那个释放掉，别占着音轨。
     */
    private fun playerFor(audioType: Int, create: () -> StreamPlayer): StreamPlayer {
        streams[audioType]?.let { return it }
        val created = create()
        val existing = streams.putIfAbsent(audioType, created)
        if (existing != null) {
            created.release()
            return existing
        }
        return created
    }

    fun configure(
        audioType: Int,
        state: Int,
        sampleRate: Int,
        channelMask: Int,
        encodingFormat: Int = 2,
        mimeType: String = ""
    ) {
        val sr = if (sampleRate in 8000..192000) sampleRate else 48000
        val ch = if (channelMask == 1 || channelMask == AudioFormat.CHANNEL_OUT_MONO) 1 else 2
        val effectiveMime = when {
            mimeType.isNotBlank() -> mimeType
            audioType == STREAM_CAST_MUSIC -> MIME_AAC
            else -> MIME_PCM
        }
        onLog("AUDIO state=$state type=$audioType sr=$sr ch=$ch enc=$encodingFormat mime=$effectiveMime")

        val player = playerFor(audioType) {
            StreamPlayer(audioType, sr, ch, effectiveMime, explicitMime = mimeType.isNotBlank())
        }
        when (state) {
            1, 2 -> player.pauseAndFlush() // STOP_PLAYER / PAUSE_PLAYER
            3 -> player.resume()           // RESUME_PLAYER
            else -> player.updateConfig(sr, ch, effectiveMime, isExplicit = mimeType.isNotBlank()) // START_PLAYER (0)
        }
    }

    fun connect(phoneIp: String, sessionKeyProvider: () -> ByteArray?) {
        disconnect()
        running.set(true)
        rxFrames.set(0)
        Thread({
            for (attempt in 1..8) {
                if (!running.get()) return@Thread
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress(phoneIp, IccoaProto.Ports.MEDIA), 2500)
                    s.tcpNoDelay = true
                    socket = s
                    onLog("MEDIA audio client connected -> $phoneIp:${IccoaProto.Ports.MEDIA} (try #$attempt)")
                    readLoop(s, sessionKeyProvider)
                    return@Thread
                } catch (t: Throwable) {
                    if (attempt == 8) {
                        onLog("MEDIA audio connect skipped: ${t.message}")
                    } else {
                        try { Thread.sleep(350L) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            }
        }, "IccoaAudioRx").start()
    }

    private fun readLoop(s: Socket, sessionKeyProvider: () -> ByteArray?) {
        try {
            val input = DataInputStream(s.getInputStream())
            while (running.get() && !s.isClosed) {
                val frame = IccoaFrame.readFromStream(input)
                val key = sessionKeyProvider()
                val audioBytes = if (key != null && frame.payload.size > 24) {
                    try {
                        IccoaCrypto.decryptUCarPayload(key, frame.payload)
                    } catch (_: Throwable) {
                        frame.payload
                    }
                } else {
                    frame.payload
                }
                if (audioBytes.isEmpty()) continue
                val audioType = frame.methodIndex
                val n = rxFrames.incrementAndGet()
                if (n == 1L || n % 250L == 0L) {
                    val headHex = audioBytes.take(4).joinToString(" ") { "%02X".format(it) }
                    onLog("MEDIA audio RX #$n (type=$audioType, len=${audioBytes.size}B, head=[$headHex])")
                }
                val player = playerFor(audioType) {
                    val defaultMime = if (audioType == STREAM_CAST_MUSIC || isAdtsFrame(audioBytes)) {
                        MIME_AAC
                    } else {
                        MIME_PCM
                    }
                    StreamPlayer(audioType, 48000, 2, defaultMime)
                }
                player.writeFrame(audioBytes)
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("MEDIA audio closed: ${t.message}")
        } finally {
            try { s.close() } catch (_: Throwable) {}
        }
    }

    fun feedExternalAudio(audioType: Int, audioBytes: ByteArray) {
        if (audioBytes.isEmpty()) return
        val detectedMime = if (isAdtsFrame(audioBytes)) MIME_AAC else MIME_PCM
        val player = playerFor(audioType) {
            StreamPlayer(audioType, 48000, 2, detectedMime, explicitMime = (detectedMime == MIME_PCM))
        }
        if (detectedMime == MIME_PCM && player.mimeType == MIME_AAC) {
            onLog("AUDIO[type=$audioType] external WFD frame is raw PCM (${audioBytes.size}B) -> switching to PCM AudioTrack")
            player.updateConfig(player.sampleRate, player.channels, MIME_PCM, isExplicit = true)
        }
        player.writeFrame(audioBytes)
    }

    internal fun getStreamMime(audioType: Int): String? {
        return streams[audioType]?.mimeType
    }

    fun disconnect() {
        running.set(false)
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        streams.values.forEach { it.release() }
        streams.clear()
    }
}
