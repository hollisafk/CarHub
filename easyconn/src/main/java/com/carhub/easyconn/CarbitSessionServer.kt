package com.carhub.easyconn

import android.content.Context
import android.os.SystemClock
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 亿连/CarbitLink 车机侧会话服务：接受 CarWith 手机端连接，回握手状态帧，并把后续每一帧原样落日志。
 *
 * 现阶段目标不是一次跑通投屏，而是**把手机端要什么逐帧记录下来**——
 * CarWith 是现成的"预言机"，比继续抓真车机的包快得多。
 * 收到不认识的帧一律记 hex + ascii 并保持连接，绝不主动断开，方便观察手机的重试行为。
 */
class CarbitSessionServer(
    private val context: Context,
    private val onLog: (String) -> Unit,
    /** 10920 DataSocket 上每解析出一帧完整 JPEG（SOI..EOI）就回调一次，供界面解码显示 */
    private val onJpeg: ((ByteArray) -> Unit)? = null,
    /** 10920 DataSocket 的 H.264 帧回调（wantEncoder=2 时手机改发 H.264 流） */
    private val onVideoPacket: ((ByteArray) -> Unit)? = null,
    /** 手机 P2C 音频流（cmd 0x00020090 AUDIO_START 的 JSON：type/sampleRate/channel/format） */
    private val onAudioStart: ((String) -> Unit)? = null,
    /** 手机 P2C 音频数据（cmd 0x60000030 AUDIO_MUSIC_DATA 的原始 PCM 载荷） */
    private val onAudioData: ((ByteArray) -> Unit)? = null,
    /** 手机 P2C 音频停止（cmd 0x000200D0 AUDIO_STOP） */
    private val onAudioStop: (() -> Unit)? = null,
    /** 会话级反向链路（10922）断开：手机已断开投屏，通知界面回到扫码页 */
    private val onSessionEnd: (() -> Unit)? = null,
    /** 手机重新连上 10930：取消尚未执行的“断开回扫码页”延时任务 */
    private val onSessionStart: (() -> Unit)? = null,
) {
    /**
     * 10922 上的三条 PXC 通道（手机端 ServerCtrlThread 按首帧 cmdType 分派，见 com.miui.carlink classes8.dex）：
     *  0x00010000 → PXCForCar 控制通道（C2P，车机发 ENABLE_DOWNLOAD_PHONE_AUDIO 等）
     *  0x00020000 → PXCForCar.startNewReverseControlThread → P2C 通道，手机从这里下发音频等（AUDIO_START / AUDIO_MUSIC_DATA）
     *  0x00030000 → PXCForRV 通道：车机发 R2A 命令（MIRROR_START 0x30020 / SCREEN_TOUCH 0x30040）
     */
    @Volatile private var c2pOut: java.io.OutputStream? = null
    @Volatile private var p2cOut: java.io.OutputStream? = null
    @Volatile private var rvOut: java.io.OutputStream? = null
    @Volatile private var ctrlOut: java.io.OutputStream? = null
    private val p2cWriteLock = Any()
    private val rvWriteLock = Any()
    private val c2pWriteLock = Any()
    private val ctrlWriteLock = Any()
    @Volatile private var jpegW = 0
    @Volatile private var jpegH = 0
    /**
     * RV（PXCForRV）通道写队列：UI 线程的触摸回调绝不能直接写 socket（Android 会抛
     * NetworkOnMainThreadException），统一入队由后台线程按顺序发。
     */
    private val rvQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(256)
    private var rvWriter: Thread? = null
    private fun ensureRvWriter() {
        if (rvWriter?.isAlive == true) return
        synchronized(rvWriteLock) {
            if (rvWriter?.isAlive == true) return
            rvWriter = Thread({
                while (true) {
                    val frame = try { rvQueue.take() } catch (_: InterruptedException) { break }
                    val out = rvOut ?: continue
                    try {
                        out.write(frame)
                        out.flush()
                    } catch (t: Throwable) {
                        rvWriteErr++
                        if (rvWriteErr <= 3) onLog("[Carbit/RV] 写线程异常 ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            }, "EasyConnRvWriter").apply { isDaemon = true; start() }
        }
    }
    private var rvWriteErr = 0

    @Volatile private var rvMirrorSentW = 0
    @Volatile private var rvMirrorSentH = 0
    /** 本次会话 ReqConfigCapture 请求的宽高：手机端触摸坐标按该逻辑坐标系解释 */
    @Volatile private var reqCaptureW = 0
    @Volatile private var reqCaptureH = 0
    /** clientInfo.uuid —— 必须等于二维码里的 `sn`（手机端 equalsIgnoreCase 校验） */
    var carUuid: String = "carhub"

    /** clientInfo.licenseId —— 必须等于二维码里的 `huid`（手机端 equalsIgnoreCase 校验） */
    var carLicenseId: String = ""

    /** 镜像阶段（WFD 7236 / RTP 15550）监听器，与会话服务同生命周期 */
    private var mirrorServer: CarbitMirrorServer? = null

    companion object {
        /** 真机亿连监听 10930；被占用时顺延到 10940 起找一个空闲端口 */
        private const val PREFERRED_PORT = 10930
        private const val FALLBACK_FROM = 10940
        private const val FALLBACK_TO = 10980
        /** 真车机握手后反向连接手机用的端口；真实会话里真车机连的是 10922，10920 疑似诱饵 */
        // 10920 是真车机的 [DataSocket]，必须在 Ctrl(10921) configCapture 成功之后才建（见 realcar2.log
// 21:18:08.588 CtrlSocket open → 21:18:09.000 DataSocket open），提前拨会被手机当场判空关闭。
private val REVERSE_PORTS = intArrayOf(10922)

        /**
         * 手机端（com.miui.carlink 4.0.25 / net.easyconn.carman.sdk_communication）命令码，
         * 由 classes8.dex 里各 ECP_* 类的 getCMD() 常量反汇编得到：
         *   0x00010000 HELLO / 0x00010010 clientInfo / 0x00030010 AUTH_HUID / 0x00030020 MIRROR_START
         *   0x00030030 MIRROR_STOP / 0x00030040 SCREEN_TOUCH / 0x60030050 RVINFO
         *   0x00040010 A2R_SCREEN_EVENT / 0x00020090 P2C_AUDIO_START / 0x000202c0 P2C_INPUT_START
         * 手机对收到帧的应答：0x80000004（还要一条）与 0x80000005（处理成功），未注册的命令码打
         * "drop cmd 0x…" 并断链——之前试探的 0x00010012/13/20 都在这一类。
         */
        const val CMD_R2A_AUTH_HUID = 0x00030010
        /** 车机→手机：镜像控制（ECP_P2C_MIRROR_CONTROL，SendCmdProcessor），body={"control":1} 开始 */
        const val CMD_P2C_MIRROR_CONTROL = 0x00020590
        const val CMD_R2A_MIRROR_START = 0x00030020
        const val CMD_R2A_MIRROR_STOP = 0x00030030
        const val CMD_R2A_SCREEN_TOUCH = 0x00030040
        /** 车机→手机 R2A：RVINFO（8B body = version + controlType）。手机 PxcServiceCallBack.onReceiveRvInfo
         *  用它设置 PXCForRV.controlType；不发送时默认 -1，手机会走 controlType=1 的镜像回传分支，
         *  把 CTRL ReqScreenEvent 又丢回 RV（只支持单指），本地不会注入双指 MotionEvent。 */
        const val CMD_R2A_RVINFO = 0x60030050
        /** 车机→手机 C2P：启用手机音频下载（body JSON：tts/vr/talkie/music/autoChangeToBT） */
        const val CMD_C2P_ENABLE_DOWNLOAD_PHONE_AUDIO = 0x00010020
        /** 手机→车机 P2C：音频开始/停止/音量/音乐数据 */
        const val CMD_P2C_AUDIO_START = 0x00020090
        const val CMD_P2C_AUDIO_STOP = 0x000200D0
        const val CMD_P2C_AUDIO_SET_VOLUME = 0x000200A0
        const val CMD_P2C_AUDIO_MUSIC_DATA = 0x60000030
        const val CMD_P2C_AUDIO_TTS_DATA = 0x60000000
        const val CMD_P2C_AUDIO_TALKIE_DATA = 0x60000010
        /** PXC 通道首帧（绑定手机端 PXCForCar / PXCForRV） */
        const val CMD_PXC_P2C_HELLO = 0x00020000
        const val CMD_PXC_RV_HELLO = 0x00030000
        /** 手机应答码 0x80000004 / 0x80000005，超出 Int 正值范围，写成对应补码负数 */
        val CMD_ACK_MORE: Int = -2147483644  // 0x80000004
        val CMD_ACK_OK: Int = -2147483643    // 0x80000005

        /** 用手机给的 X.509 公钥（Base64）加密，对应手机端 RSAUtil.decryptByPrivateKey */
        fun rsaEncryptPkcs1(data: ByteArray, pubKeyBase64: String): ByteArray {
            val der = android.util.Base64.decode(pubKeyBase64.trim(), android.util.Base64.DEFAULT)
            val key = java.security.KeyFactory.getInstance("RSA")
                .generatePublic(java.security.spec.X509EncodedKeySpec(der))
            val c = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
            return c.doFinal(data)
        }

        /** mirror 请求候选命令码（0x00010012 已实测被手机判 unsupported） */
        private val DEFAULT_MIRROR_CMDS = intArrayOf(CMD_R2A_MIRROR_START)

        /**
         * 免重编探针配置：`/sdcard/Android/data/<pkg>/files/carbit.cfg`，每次新连接都重读。
         *
         *   reply=1|0            是否在 10930 上回握手应答
         *   replyseq=echo|0x31   应答帧的 seq 字节
         *   revsend=<type>|<payload>   反向链路上车机先发的候选帧（可多行，逐次轮换）
         *   revwait=2500         反向发送后等手机回帧的毫秒数
         */
        fun readCfg(context: Context): Map<String, List<String>> {            val p = try {
                java.io.File(context.getExternalFilesDir(null), "carbit.cfg")
            } catch (t: Throwable) {
                return emptyMap()
            }
            if (!p.exists()) return emptyMap()
            val map = HashMap<String, MutableList<String>>()
            runCatching {
                p.readLines().forEach { line ->
                    val s = line.trim()
                    if (s.isEmpty() || s.startsWith("#")) return@forEach
                    val i = s.indexOf('=')
                    if (i <= 0) return@forEach
                    map.getOrPut(s.substring(0, i).trim().lowercase()) { ArrayList() }.add(s.substring(i + 1))
                }
            }
            return map
        }
    }

    private fun cfg(): Map<String, List<String>> = readCfg(context)

    /** 取 cfg 里某个键的最后一个值，空则用默认值（不改包即可对照真车机字段） */
    private fun cfgVal(key: String, def: String): String =
        cfg()[key]?.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: def

    @Volatile private var revCounter = 0
    @Volatile private var mirrorCounter = 0

    /** 手机信息帧里给的 RSA 公钥（AUTH_HUID 用它对 HUID 加密） */
    @Volatile private var phonePubKey: String? = null
    /** 手机 clientInfo 应答里自带的 encryptedHUID（手机私钥加密），回填进 ReqConfigCapture 才能被它解开 */
    @Volatile private var phoneEncryptedHuid: String? = null

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = CopyOnWriteArrayList<Socket>()
    private val reverseLock = Any()
    @Volatile private var reverseActive = false
    @Volatile private var lastReverseAt = 0L
    /** 最近一次从手机收到任何数据帧的时刻（elapsedRealtime）：空闲看门狗据此判定「意外中断」 */
    @Volatile private var lastRxAt = 0L
    /** 当前反向链路（10922）socket：看门狗判定断流时主动关闭，让读循环退出并回调 onSessionEnd */
    @Volatile private var reverseSocket: java.net.Socket? = null
    /** 辅助通道（P2C / RV / CTRL）socket 集合，断流强制结束会话时一并清理 */
    private val auxSockets = CopyOnWriteArrayList<java.net.Socket>()
    @Volatile private var idleWatchdogRunning = false
    private var idleWatchdogThread: Thread? = null

    @Volatile
    var listeningPort: Int = -1
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start(): Int {
        if (isRunning) return listeningPort
        val ss = bindPreferredPort()
        if (ss == null) {
            onLog("[Carbit] 端口 10930/10940-10980 全部被占用，CarbitLink 服务未启动")
            return -1
        }
        serverSocket = ss
        listeningPort = ss.localPort
        isRunning = true
        onLog("[Carbit] 会话服务已启动，监听 ${listeningPort}（等 CarWith 手机端连接）")
        acceptThread = thread(name = "CarbitAccept", isDaemon = true) { acceptLoop(ss) }
        mirrorServer = CarbitMirrorServer(context, onLog).also { it.start() }
        return listeningPort
    }

    fun stop() {
        isRunning = false
        listeningPort = -1
        for (c in clients) {
            try { c.close() } catch (_: Throwable) {}
        }
        clients.clear()
        c2pOut = null
        p2cOut = null
        rvOut = null
        ctrlOut = null
        stopIdleWatchdog()
        reverseSocket?.let { runCatching { it.close() } }
        reverseSocket = null
        closeAuxSockets()
        mirrorServer?.stop()
        mirrorServer = null
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        acceptThread = null
    }

    private fun bindPreferredPort(): ServerSocket? {
        for (port in listOf(PREFERRED_PORT) + (FALLBACK_FROM..FALLBACK_TO)) {
            try {
                return ServerSocket(port)
            } catch (e: IOException) {
                if (port == PREFERRED_PORT) {
                    onLog("[Carbit] 端口 $port 被占用（可能是真亿连车机），改试 $FALLBACK_FROM-$FALLBACK_TO")
                }
            }
        }
        return null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (isRunning && !ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (e: IOException) {
                if (isRunning) onLog("[Carbit] accept 异常 ${e.message}")
                break
            }
            clients.add(socket)
            onLog("[Carbit] 手机已连接 ${socket.inetAddress?.hostAddress}:${socket.port}")
            runCatching { onSessionStart?.invoke() }
            thread(name = "CarbitClient", isDaemon = true) { handle(socket) }
        }
    }

    /** 收到手机任意一帧就刷新，空闲看门狗看的是「最后一次收帧」而不是 socket 状态 */
    private fun touchRx() { lastRxAt = SystemClock.elapsedRealtime() }

    /**
     * 空闲看门狗：手机意外断链（Wi-Fi 关掉 / 离开范围 / 系统杀进程）时 TCP 不发 FIN，
     * 各通道读循环会永远阻塞、心跳写入也只会进本地发送缓冲，光靠 socket 事件永远等不到会话结束。
     * 这里按「多久没收到手机任何一帧」判定断流，主动关反向链路让 finally 回调 onSessionEnd → 界面回扫码页。
     * 时长由 carbit.cfg 的 idle 控制（秒，默认 10，0=关闭）。会话启动时读一次，避免每秒重复读配置。
     * 心跳应答每 3 秒一次，10 秒即容忍连续 3 次丢失，留够抖动余量同时把最坏恢复时间压到约 12 秒。
     */
    private fun startIdleWatchdog() {
        if (idleWatchdogRunning) return
        val idleSec = cfgVal("idle", "10").toLongOrNull() ?: 10L
        if (idleSec <= 0) {
            onLog("[Carbit] 空闲看门狗关闭（idle=0），手机意外断流不会自动结束会话")
            return
        }
        idleWatchdogRunning = true
        idleWatchdogThread = thread(name = "CarbitIdleWatchdog", isDaemon = true) {
            while (idleWatchdogRunning) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                if (!idleWatchdogRunning) break
                val last = lastRxAt
                if (last <= 0) continue
                val silent = SystemClock.elapsedRealtime() - last
                if (silent > idleSec * 1000) {
                    onLog("[Carbit] 会话已 %d 秒未收到手机任何回帧（上限 %d 秒），判定意外中断，主动结束会话"
                        .format(silent / 1000, idleSec))
                    forceEndSession("idle-${silent / 1000}s")
                    break
                }
            }
            idleWatchdogRunning = false
        }
    }

    private fun stopIdleWatchdog() {
        idleWatchdogRunning = false
        idleWatchdogThread?.interrupt()
        idleWatchdogThread = null
    }

    private fun closeAuxSockets() {
        for (sock in auxSockets) runCatching { sock.close() }
        auxSockets.clear()
        p2cOut = null
        rvOut = null
        ctrlOut = null
    }

    /** 外部（如 P2P 侧检测到客户端已不在组内）要求立刻结束当前会话；没有活动会话时静默忽略 */
    fun abortSession(reason: String) {
        if (!reverseActive && reverseSocket == null && auxSockets.isEmpty()) return
        forceEndSession(reason)
    }

    /** 断流强制结束：关掉反向链路与辅助通道，反向读线程的 finally 会走正常的 onSessionEnd 通知流程 */
    private fun forceEndSession(reason: String) {
        onLog("[Carbit] 主动关闭断流会话（$reason）")
        val rs = reverseSocket
        if (rs != null) runCatching { rs.close() } else {
            // 反向链路还没建起来就断流（例如握手后手机就消失）：直接补发结束通知
            val wasActive = synchronized(reverseLock) {
                val old = reverseActive
                reverseActive = false
                old
            }
            if (wasActive) {
                onLog("[Carbit] 投屏会话已断开，通知界面回到扫码页")
                runCatching { onSessionEnd?.invoke() }
            }
        }
        closeAuxSockets()
    }

    private fun handle(socket: Socket) {
        var frames = 0
        val startedAt = SystemClock.elapsedRealtime()
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (isRunning && !socket.isClosed) {
                val frame = try {
                    CarbitProtocol.readFrame(input)
                } catch (t: Throwable) {
                    onLog("[Carbit] 读帧失败 ${t.message}")
                    break
                } ?: break
                touchRx()
                frames++
                onLog("[Carbit] <= RX #$frames type=0x%02x cks=0x%02x%s len=%d %s"
                    .format(
                        frame.type, frame.seq,
                        if (frame.checksumOk) "" else " (校验不符)",
                        frame.totalLength, summarize(frame.payloadText),
                    ))
                if (frames <= 4) {
                    onLog("[Carbit]    raw=${frame.hex()}")
                }
                val reply = replyFor(frame)
                if (reply != null) {
                    CarbitProtocol.writeFrame(output, reply)
                    onLog("[Carbit] => TX type=0x%02x %s".format(reply[0].toInt() and 0xff, summarize(String(reply, CarbitProtocol.HEADER_SIZE, reply.size - CarbitProtocol.HEADER_SIZE, Charsets.UTF_8))))
                }
                // 探针开关 ciSame=1：不等反向回连，直接在同一条 10930 连接上紧跟一帧 clientInfo。
                // 用来验证「手机其实是在同一条链路上等 clientInfo」这个假设，不用改协议重编。
                if (frames == 1 && cfg()["cisame"]?.lastOrNull()?.trim() == "1") {
                    CarbitProtocol.writeFrame(output, clientInfoFrame())
                    onLog("[Carbit] => TX(同链路) clientInfo ${summarize(clientInfoJson())}")
                }
                // 真车机：10930 只做握手，回完 status 就反向去连手机的 10920/10922。
                // 不回连的话手机会每秒重连一次（已实测），所以要紧接着建回连。
                if (frames == 1 && frame.type == CarbitProtocol.TYPE_REQUEST &&
                    cfg()["revconnect"]?.lastOrNull()?.trim() != "0"
                ) {
                    startReverseConnect(socket.inetAddress?.hostAddress)
                }
            }
        } catch (t: Throwable) {
            onLog("[Carbit] 会话异常 ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            clients.remove(socket)
            try { socket.close() } catch (_: Throwable) {}
            val alive = (SystemClock.elapsedRealtime() - startedAt) / 1000
            onLog("[Carbit] 会话结束，共 ${frames} 帧，持续 ${alive}s")
        }
    }

    /**
     * 辅助通道（车机拨手机）：
     *  - P2C  → 10922，首帧 0x00020000，绑定手机 PXCForCar 的 ReverseServerCtrlExecuteConnection（接收手机音频流）
     *  - RV   → 10922，首帧 0x00030000，绑定手机 PXCForRV（发送 R2A：MIRROR_START / SCREEN_TOUCH）
     *  - CTRL → 10921，镜像控制（ReqConfigCapture / startMirror / 心跳）
     */
    private fun startAuxChannel(ip: String, port: Int, label: String) {
        Thread {
            val ss = java.net.Socket()
            try {
                ss.connect(java.net.InetSocketAddress(ip, port), 3000)
                ss.tcpNoDelay = true
                auxSockets.add(ss)
                onLog("[Carbit/%s] 辅助通道已建立 %s:%d".format(label, ip, port))
                val out = ss.getOutputStream()
                when (label) {
                    "CTRL" -> {
                        ctrlOut = out
                        sendReqConfigCapture(ss)
                        readProtoFrames(ss, label, ip)
                    }
                    "P2C" -> {
                        p2cOut = out
                        sendPxcHello(ss, label, cfgVal("p2chello", "20000"))
                        readPxcFrames(ss, label)
                    }
                    "RV" -> {
                        rvOut = out
                        ensureRvWriter()
                        sendPxcHello(ss, label, cfgVal("rvhello", "30000"))
                        // PXCForRV 收到 R2A MIRROR_START(0x30020) 才会 setMirrorMirror 宽高，触摸坐标按它换算
                        runCatching { Thread.sleep(60) }
                        sendRvInfo(0)
                        val cap = captureSize()
                        sendRvMirrorStart(jpegW.takeIf { it > 0 } ?: cap.first,
                            jpegH.takeIf { it > 0 } ?: cap.second)
                        readPxcFrames(ss, label)
                    }
                    else -> readPxcFrames(ss, label)
                }
            } catch (t: Throwable) {
                onLog("[Carbit/%s] 辅助通道 %d 失败 %s".format(label, port, t.javaClass.simpleName))
            } finally {
                auxSockets.remove(ss)
                if (label == "P2C") p2cOut = null
                if (label == "RV") rvOut = null
                if (label == "CTRL") ctrlOut = null
                try { ss.close() } catch (_: Throwable) {}
            }
        }.start()
    }

    /** 走 16B PXC 头（cmd int LE / total int LE / cks / reserve）发首帧，绑定手机端对应的 PXC 会话对象 */
    private fun sendPxcHello(ss: java.net.Socket, label: String, codeHex: String) {
        val code = codeHex.trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16)?.toInt()
            ?: CMD_PXC_RV_HELLO
        runCatching {
            val out = ss.getOutputStream()
            out.write(CarbitProtocol.encodeCmdBytes(code, 0, ByteArray(0)))
            out.flush()
            onLog("[Carbit/%s] => 首帧 cmd=0x%08X（16B PXC 头）".format(label, code))
        }.onFailure { onLog("[Carbit/%s] 首帧发送失败 %s".format(label, it.javaClass.simpleName)) }
    }

    /**
     * 镜像控制口（10921）的第一步：车机发 Protocol$ReqConfigCapture，cmdType=0x0010（手机 receiveFirstCmd 白名单：0x0010/0x0030）。
     * 帧头 8B（LE）：short cmdType、short cmdLen、int cmdToken；随后 cmdLen 字节的 payload。
     * payload（共 32B，LE）：short rvW、short rvH、int quality、int touchMode、int screenDir、
     *                        short viewInit、short viewCount、int displayId、8B flags(含 q[2])
     * 手机 endian 解析后若 encryptedHUID 为空且不是 GWM05 通道，会直接跳过 HUID 校验开录屏，
     * 并回 cmdType=0x0011 的 RlyConfigCapture（captureWidth/captureHeight/encoder）。
     */
    /** 当前车机屏幕（按当前横竖屏方向）的真实像素尺寸：投屏请求与画面比例都以车机为准 */
    private fun captureSize(): Pair<Int, Int> {
        // 仅调试时可 forcecap=1 + capw/caph 强制指定，正常产品行为始终跟随车机当前屏幕
        if (cfgVal("forcecap", "0") == "1") {
            val fw = cfgVal("capw", "").toIntOrNull()
            val fh = cfgVal("caph", "").toIntOrNull()
            if (fw != null && fh != null && fw > 0 && fh > 0) return fw to fh
        }
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
            val d = wm?.defaultDisplay
            if (d != null) {
                val p = android.graphics.Point()
                if (android.os.Build.VERSION.SDK_INT >= 17) runCatching { d.getRealSize(p) }
                if (p.x <= 0 || p.y <= 0) runCatching { d.getSize(p) }
                if (p.x > 0 && p.y > 0) return p.x to p.y
            }
        }
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.takeIf { it > 0 } ?: 1280
        val h = dm.heightPixels.takeIf { it > 0 } ?: 720
        return w to h
    }

    private fun sendReqConfigCapture(ss: java.net.Socket, forcedDisplayId: Int? = null, tag: String = "") {
        val (w, h) = captureSize()
        reqCaptureW = w; reqCaptureH = h
        val body = java.nio.ByteBuffer.allocate(32).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        body.putShort(w.toShort())
        body.putShort(h.toShort())
        // offset4 = wantFps。必须为 0（与真亿连车机一致）：CarWith 的 ServerDataExecuteThread.v()
        // 在 wantFps==0 时走「车机每回一帧 REQ_RV_DATA_NEXT(0x72) 才编码发一帧」的拉帧模式，
        // 同时 frameIndex 逐帧递增，编码器输入 PTS=frameIndex*1e6/fps 才正常，VBR 码控才有效。
        // 若填非 0（如 30），手机会跳过拉帧循环直接狂发，RVLogInfo.frameIndex 恒为 0 → 输入 PTS 恒 0
        // → 4Mbps VBR 码控失效、画面越来越糊（实测 CarHub 源流仅 0.28Mbps，真亿连 1.82Mbps）。
        val fps = 0
        body.putInt(fps)        // wantFps
        // wantEncoder：1=JPEG（手机按屏幕刷新率逐帧 SkJpeg 编码，实测 60~80fps/60KB 打满带宽和 CPU）；
        // 2/4=MediaCodec video/avc 硬件编码（30fps，走 10920 的 [4B LE len][H264][8B ts] 分帧）
        val encoder = cfgVal("encoder", "2").toIntOrNull() ?: 2
        body.putInt(encoder)    // wantEncoder
        // 手机端 ReverseControlEventInput.n()/m() 的字节码：getSupportCodec()==4 时会调用
        // iput-short 0 把 ReqScreenEvent.slot 强制清 0（只能单指）；只要不是 4 就保留 slot。
        // 真亿连车机下发的是 0，不能填 4，否则双指事件会全部落到 slot 0。
        val supportCodec = cfgVal("supportcodec", "0").toIntOrNull() ?: 0
        body.putInt(supportCodec) // supportCodec
        // offset16/18 = minQuality/maxQuality（short，手机按 &0xFFFF 读成 0..65535）。
        // 手机 MediaProjectServiceDoubleImageCacher 把它当 JPEG 字节预算：<=0 回退 25000 → 1376x848 被压到 quality 12。
        // 65535 是协议上限，比默认值大 2.6 倍，画面清晰度明显提升。
        val minQ = cfgVal("minq", "0").toIntOrNull() ?: 0
        val maxQ = cfgVal("maxq", "65535").toIntOrNull() ?: 65535
        body.putShort(minQ.toShort())   // minQuality
        body.putShort(maxQ.toShort())   // maxQuality（字节预算）
        // offset20 = bitRate。真亿连车机 openMirrorConnection 下发的 quality 为 4194304（4Mbps）。
        // 另外：CarWith 4.0.25 的 HardCodec 只要不是 GWM05 渠道（38601），无论本字节是否 bit3
        // 都会写 bitrate-mode=2(CBR)；真正压低码率的是手机虚拟屏空闲时只出 ~6fps 画面。
        val bitRate = cfgVal("bitrate", "4194304").toIntOrNull() ?: 4194304
        body.putInt(bitRate)    // bitRate
        // offset24 = capScreenMode/flags。真亿连平板接收端 EcConfig.prop 未配置 EC_CAP_SCREEN_MODE，
        // 实际下发 0；CarWith 端位定义：bit2(0x04)=强行走 JNI 软编（CarWith 无 libJNICodec，会崩），
        // bit3(0x08)=CSM_CODEC_USE_FIX_RATE。这里默认 0 与真亿连一致，需要时可用 cfg flags 热调。
        val flags = cfgVal("flags", "0").toIntOrNull()?.and(0xFF) ?: 0
        body.put(flags.toByte())
        // offset25 = l 字节：bit0=isSupportMiltPoint()，手机端多点触摸注入 n() 会检查该位。
        // 默认开启；需要退回纯单指时 carbi.cfg 设 multitouch=0。
        val multiTouch = cfgVal("multitouch", "1") != "0"
        body.put(if (multiTouch) 1 else 0)
        // offset26..31 = orientation / displayId / videoType / supportExtendProtocol / q[2]
        //
        // offset27 = displayId。注意：手机端「视频编码/虚拟屏/DAT A线程」必须用 displayId=0：
        //   - PresentationImageAvailableListener / HardCodec / getReqConfigCapture 都以 0 号槽为默认；
        //   - ServerDataExecuteThread.receiveFirstCmd() 里 **硬编码** getReqConfigCapture(0)，
        //     如果首帧 config 就是 displayId=1，会直接 "receiveFirstCmd reqConfigCapture is null / invalid data connect"，
        //     且手机端只建 ext-display1 编码器，S60 收不到任何 H.264 数据（已实测）。
        // 但手机端 MediaProjectServerCtrlExecuteThread.h()（处理 CTRL 0x0020 多指触摸）会做：
        //   if (config != null && PXCForCar.getDisplayProductType(config.getDisplayId()) != 3) controlType = -1;
        // 字节码实际是「productType == 3 时强制 controlType=-1」，而 getDisplayProductType(1) 恒返回 3。
        // 所以不能补发 displayId=1 的 config，否则所有 CTRL 多指触摸都会被静默丢弃；保持 displayId=0。
        val displayId = (forcedDisplayId ?: (cfgVal("displayid", "0").toIntOrNull() ?: 0)).and(0xFF)
        body.put(0)                                  // offset26 orientation
        body.put(displayId.toByte())                 // offset27 displayId
        body.put(ByteArray(4))                       // offset28..31 videoType/supportExtendProtocol/q[2]
        // 尾部可选：encryptedHUID（Base64 文本）。手机 RSAUtil.decryptHuid 用自己的「公钥」做 DECRYPT，
        // 只有「手机私钥加密」的数据解得开，所以首选手机在 clientInfo 应答里自带的那个值原样回填；
        // 只有拿不到时才退回「用手机公钥加密」（很可能解不出、authPass=-1）。
        val tail: ByteArray = run {
            if (cfgVal("huidenc", "1") == "0") return@run ByteArray(0)
            phoneEncryptedHuid?.takeIf { it.isNotBlank() }?.let {
                onLog("[Carbit/CTRL] payload 回填手机 encryptedHUID(Base64 %d B)".format(it.length))
                return@run it.toByteArray(Charsets.UTF_8)
            }
            val pub = phonePubKey ?: cfg()["phonepubkey"]?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            if (pub.isNullOrBlank()) {
                onLog("[Carbit/CTRL] 没有手机公钥/encryptedHUID，payload 不带 encryptedHUID")
                return@run ByteArray(0)
            }
            val cipher = runCatching { rsaEncryptPkcs1(huidValue().toByteArray(Charsets.UTF_8), pub) }.getOrNull()
            if (cipher == null) {
                onLog("[Carbit/CTRL] RSA 加密 HUID 失败")
                return@run ByteArray(0)
            }
            val b64 = android.util.Base64.encodeToString(cipher, android.util.Base64.NO_WRAP)
            onLog("[Carbit/CTRL] payload 带自加密 HUID(Base64 %d B, 明文 HUID=%s)".format(b64.length, huidValue()))
            b64.toByteArray(Charsets.UTF_8)
        }
        val payload = body.array() + tail
        val hdr = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        hdr.putShort(0x0010.toShort())
        hdr.putShort(payload.size.toShort())
        hdr.putInt(0x5A5A)
        val out = ss.getOutputStream()
        synchronized(ctrlWriteLock) {
            out.write(hdr.array())
            out.write(payload)
            out.flush()
        }
        onLog("[Carbit/CTRL] => ReqConfigCapture%s cmd=0x0010 ${w}x$h wantFps=$fps encoder=$encoder bitrate=$bitRate flags=$flags supportCodec=$supportCodec multitouch=$multiTouch displayId=$displayId len=${payload.size}".format(if (tag.isEmpty()) "" else "($tag)"))
    }

    /** 辅助通道用 Protocol 的 8B 帧头（short cmdType / short cmdLen / int token）读帧并记录 */
    private fun readProtoFrames(ss: java.net.Socket, label: String, ip: String) {
        val ins = ss.getInputStream()
        val head = ByteArray(8)
        var dataStarted = false
        while (true) {
            if (!readFully(ins, head)) {
                onLog("[Carbit/%s] 对端关闭".format(label)); return
            }
            val cmd = (head[0].toInt() and 0xFF) or ((head[1].toInt() and 0xFF) shl 8)
            val len = (head[2].toInt() and 0xFF) or ((head[3].toInt() and 0xFF) shl 8)
            val payload = ByteArray(len)
            if (len > 0 && !readFully(ins, payload)) {
                onLog("[Carbit/%s] payload 读不全".format(label)); return
            }
            touchRx()
            val txt = runCatching { String(payload, Charsets.UTF_8) }.getOrDefault("")
            onLog("[Carbit/%s] <= cmd=0x%04X len=%d hex=%s txt=%s".format(
                label, cmd, len,
                payload.copyOf(minOf(len, 48)).joinToString("") { "%02x".format(it) },
                txt.take(160).replace("\n", " ")))
            // Ctrl 通道 configCapture 成功（RlyConfigCapture=0x0011）后：
            //   1) 立刻在 10921 上发 cmdType=0x0070（startMirror）——这是手机真正开采集的开关；
            //   2) 真车机随后才拨手机 10920 DataSocket，媒体数据在这条通道上回来；
            //   3) 之后 10921 必须持续发心跳保活。
            if (label == "CTRL" && cmd == 0x0011 && !dataStarted) {
                dataStarted = true
                if (cfgVal("startmirror", "1") != "0") sendCtrlStartMirror(ss)
                startDataChannel(ip, 10920)
                startCtrlHeartbeat(ss)
                // displayId=1 的二次 ReqConfigCapture 不能再发：
                // 手机 MediaProjectServerCtrlExecuteThread.h() 中
                //   if (config != null && PXCForCar.getDisplayProductType(config.getDisplayId()) != 3) controlType = -1;
                // 字节码实际是 if-ne（productType != 3 才跳过置 -1）；也就是 productType == 3 时强制 controlType=-1。
                // getDisplayProductType(1) 恒返回 3，发过 displayId=1 后所有 CTRL 0x0020 多指事件都会被静默丢弃。
                // 保持 CtrlExecuteThread.d 为 displayId=0（productType=0）才能走 controlType 正常分发。
                // 默认 0=不发；诊断时可 carbi.cfg 设 ctrldisplayid=1 复现。
                val secondId = cfgVal("ctrldisplayid", "0").toIntOrNull() ?: 0
                if (secondId > 0) {
                    val delayMs = (cfgVal("ctrlswitchdelay", "1800").toLongOrNull() ?: 1800L).coerceAtLeast(200L)
                    Thread {
                        try {
                            Thread.sleep(delayMs)
                            sendReqConfigCapture(ss, forcedDisplayId = secondId, tag = "二次config")
                        } catch (t: Throwable) {
                            onLog("[Carbit/CTRL] 二次 config 发送失败: $t")
                        }
                    }.start()
                }
            } else if (label == "CTRL" && dataStarted) {
                when (cmd) {
                    0x7F05 -> onLog("[Carbit/CTRL] <= startMirror 受理(0x7F05)：手机已 requestPermission 建 VirtualDisplay")
                    0x7F03 -> onLog("[Carbit/CTRL] <= startMirror 失败(0x7F03)")
                    0x7F06 -> onLog("[Carbit/CTRL] <= startMirror 权限被拒(0x7F06) txt=$txt")
                    0x0071 -> onLog("[Carbit/CTRL] <= startMirror 已在进行(0x71)")
                    0x0031 -> { /* 心跳应答 */ }
                }
            }
        }
    }

    /** 10922 PXC 通道的 16B 帧读取（cmd int / total int / cks int / reserve int + body） */
    private fun readPxcFrames(ss: java.net.Socket, label: String) {
        val ins = ss.getInputStream()
        val head = ByteArray(16)
        while (true) {
            if (!readFully(ins, head)) {
                onLog("[Carbit/%s] 对端关闭".format(label)); return
            }
            val cmd = CarbitProtocol.readIntLE(head, 0)
            val total = CarbitProtocol.readIntLE(head, 4)
            if (total < 16 || total > 8 * 1024 * 1024) {
                onLog("[Carbit/%s] 非法帧头 cmd=0x%08X total=%d hex=%s".format(
                    label, cmd, total, head.joinToString("") { "%02x".format(it) }))
                return
            }
            val body = ByteArray(total - 16)
            if (body.isNotEmpty() && !readFully(ins, body)) {
                onLog("[Carbit/%s] body 读不全".format(label)); return
            }
            touchRx()
            when {
                cmd == CMD_P2C_AUDIO_MUSIC_DATA -> {
                    // 高频音频帧：只在首帧和每 2 秒记一次日志，其余直接交给播放端
                    audioFrames++
                    val now = SystemClock.elapsedRealtime()
                    if (audioFrames == 1 || now - lastAudioLogAt > 2000) {
                        lastAudioLogAt = now
                        onLog("[Carbit/%s] <= AUDIO_MUSIC_DATA #%d %d B hex=%s".format(
                            label, audioFrames, body.size,
                            body.copyOf(minOf(body.size, 24)).joinToString("") { "%02x".format(it) }))
                    }
                    try { onAudioData?.invoke(body) } catch (_: Throwable) {}
                }
                cmd == CMD_P2C_AUDIO_START -> {
                    val txt = runCatching { String(body, Charsets.UTF_8) }.getOrDefault("")
                    onLog("[Carbit/%s] <= AUDIO_START len=%d body=%s".format(label, body.size, txt.take(240)))
                    try { onAudioStart?.invoke(txt) } catch (_: Throwable) {}
                }
                cmd == CMD_P2C_AUDIO_STOP || cmd == 0x000200E0 -> {
                    onLog("[Carbit/%s] <= AUDIO_STOP/INTERRUPT cmd=0x%08X len=%d".format(label, cmd, body.size))
                    try { onAudioStop?.invoke() } catch (_: Throwable) {}
                }
                cmd == CMD_P2C_AUDIO_SET_VOLUME -> {
                    val txt = runCatching { String(body, Charsets.UTF_8) }.getOrDefault("")
                    onLog("[Carbit/%s] <= AUDIO_SET_VOLUME body=%s".format(label, txt.take(120)))
                }
                else -> {
                    val txt = runCatching { String(body, Charsets.UTF_8) }.getOrDefault("")
                    onLog("[Carbit/%s] <= cmd=0x%08X len=%d hex=%s txt=%s".format(
                        label, cmd, body.size,
                        body.copyOf(minOf(body.size, 48)).joinToString("") { "%02x".format(it) },
                        txt.take(160).replace("\n", " ")))
                    if (label == "RV" && cmd == (CMD_R2A_SCREEN_TOUCH + 1)) touchAcked++
                }
            }
            // P2C（0x00020000 连接）是手机「请求-等应答」式的：手机 PXCForCar-P2C 线程发出请求后
            // 阻塞在 waitResponse（socketTimeoutPeriodWifi=9s），车机不回 cmd+1 就 9 秒超时把整条链拆掉
            // （实测：0x000201D0 SWITCH_FRONT 没回 → 20:05:14 read error:TimeOut → onPxcForCarConnectChanged false）。
            // 因此除音频数据帧(0x6000xxxx)外，一律原命令 +1 空 body 应答；心跳 0x70000000 同样回 0x70000001。
            // 只应答「手机发来的请求」（命令码为偶数，如 0x000201D0 SWITCH_FRONT、0x70000000 心跳、0x00020090 AUDIO_START）：
            // 应答 = cmd+1。奇数命令是手机对车机命令的 ACK（如首帧 0x00020000 的应答 0x00020001），绝不能再回，
            // 否则手机会当成非法帧立刻拆链（实测 1.0.77 回了 0x00020002 → 20:53:47.294 P2C 对端关闭、整条会话被拆）。
            if (label == "P2C" && (cmd and 1) == 0 && (cmd ushr 16) != 0x6000) {
                val out = p2cOut
                if (out != null) {
                    val ok = runCatching {
                        synchronized(p2cWriteLock) {
                            out.write(CarbitProtocol.encodeCmdBytes(cmd + 1, 0, ByteArray(0)))
                            out.flush()
                        }
                        true
                    }.getOrDefault(false)
                    onLog("[Carbit/P2C] => 应答 cmd=0x%08X (+1) ok=%s".format(cmd + 1, ok))
                }
            }
        }
    }

    private var audioFrames = 0
    private var lastAudioLogAt = 0L
    private var touchAcked = 0

    /** 车机→手机 R2A MIRROR_START（0x30020，body = 两个小端 int：宽、高），让手机建好触摸坐标基准 */
    private fun sendRvMirrorStart(w: Int, h: Int) {
        val out = rvOut
        if (out == null) {
            onLog("[Carbit/RV] 通道未就绪，MIRROR_START %dx%d 丢弃".format(w, h)); return
        }
        // 手机 ECP_R2A_MIRROR_START.process 要求 body 长度必须为 16（否则整帧丢弃、mirror 宽高保持 0）：
        // 前两个 int 为 width / height，后 8 字节保留填 0
        val body = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(w).putInt(h).putInt(0).putInt(0).array()
        val frame = CarbitProtocol.encodeCmdBytes(CMD_R2A_MIRROR_START, 0, body)
        rvQueue.offer(frame)
        rvMirrorSentW = w; rvMirrorSentH = h
        onLog("[Carbit/RV] => R2A MIRROR_START 0x%08X %dx%d".format(CMD_R2A_MIRROR_START, w, h))
    }

    /**
     * 车机→手机 R2A RVINFO（0x60030050，8B LE：version + controlType）。
     * 手机 PXCForRV 默认 controlType=-1，MediaProjectService.getControlType() 会变成 1（镜像回传），
     * CTRL ReqScreenEvent(0x0020) 被 ReverseControlEventInput.m() 当单指又发回 RV，双指永远不会在
     * 手机本地合成 MotionEvent；发送 controlType=0 后，手机走 getControlType()==0 →
     * ReverseControlEventInput.n() → injectMotionEventSplit，slot 0/1 才能真正形成 pointerCount=2。
     */
    private fun sendRvInfo(controlType: Int = 0) {
        if (rvOut == null) return
        val body = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(6000)            // version：>=5000，避免手机走旧版兼容分支
            .putInt(controlType)     // 0 = 手机本地多指注入
            .array()
        val frame = CarbitProtocol.encodeCmdBytes(CMD_R2A_RVINFO, 0, body)
        if (!rvQueue.offer(frame)) {
            rvQueue.poll()
            rvQueue.offer(frame)
        }
        onLog("[Carbit/RV] => R2A RVINFO 0x%08X version=6000 controlType=%d".format(CMD_R2A_RVINFO, controlType))
    }

    /** 解码器得到实际画面宽高后调用：同步给手机端触摸坐标基准（MIRROR_START） */
    fun updateMirrorSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || rvOut == null) return
        if (rvMirrorSentW == w && rvMirrorSentH == h) return
        sendRvMirrorStart(w, h)
    }

    /** 发一次触摸事件到 RV 通道（cmd 0x00030040）。wire：short action, x, y, extra=0, keyValue=0。UI 线程只入队 */
    fun sendTouchEvent(action: Int, x: Int, y: Int): Boolean {
        if (rvOut == null) return false
        // 真亿连车机发的 RV SCREEN_TOUCH 是车机整屏物理像素（如 2880x1800），不是 1376x848 编码帧像素。
        // 手机 CarWith 用 ReqConfigCapture/MIRROR_START 的车机屏幕尺寸算 outRvScaleRatio（如 0.479），
        // 再把坐标缩放映射到手机虚拟屏；这里若按编码帧尺寸发送/clamp，会被二次缩小导致左侧和触控错位。
        val (sw, sh) = captureSize()
        val limitW = reqCaptureW.takeIf { it > 0 } ?: sw
        val limitH = reqCaptureH.takeIf { it > 0 } ?: sh
        val px = x.coerceIn(0, (limitW - 1).coerceAtLeast(0)).toShort()
        val py = y.coerceIn(0, (limitH - 1).coerceAtLeast(0)).toShort()
        val body = java.nio.ByteBuffer.allocate(10).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putShort(action.toShort())
            .putShort(px)
            .putShort(py)
            .putShort(0)   // extra
            .putShort(0)   // keyValue：普通触摸为 0
            .array()
        val frame = CarbitProtocol.encodeCmdBytes(CMD_R2A_SCREEN_TOUCH, 0, body)
        if (!rvQueue.offer(frame)) {
            rvQueue.poll()
            rvQueue.offer(frame)
        }
        touchSent++
        return true
    }

    @Volatile var touchSent = 0
        private set
    @Volatile var ctrlTouchSent = 0
        private set
    private var touchFailLogs = 0
    private val ctrlTouchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarbitCtrlTouch").apply { isDaemon = true }
    }

    /**
     * 多指触摸走 10921 CTRL 的 Protocol ReqScreenEvent（cmdType=0x0020，body=5 个 LE short：
     * eventType / pointX / pointY / slot / keyValue）。
     * 手机 MediaProjectServerCtrlExecuteThread.h() 收到后按 controlType 分发到
     * ReverseControlEventInput.n()（slot 0/1 组装双指 MotionEvent），而 RV 的 0x00030040
     * 只走 dispatchTouchEventForRV→j() 严格单指，slot 会被丢弃。
     * CTRL 线上字段 Protocol ReqScreenEvent.eventType 与 RV 语义一致：1=UP、2=DOWN、3=MOVE
     * （手机端 f(): 1→0=A_UP、2→1=A_DOWN、3→2=A_MOVE），直接原样发送。
     */
    fun sendCtrlTouch(action: Int, x: Int, y: Int, slot: Int): Boolean {
        val out = ctrlOut ?: return false
        // CTRL ReqScreenEvent 同样按车机整屏物理坐标（如 2880x1800）发送，不再用 1376x848 编码帧 clamp。
        val (sw, sh) = captureSize()
        val limitW = reqCaptureW.takeIf { it > 0 } ?: sw
        val limitH = reqCaptureH.takeIf { it > 0 } ?: sh
        val px = x.coerceIn(0, (limitW - 1).coerceAtLeast(0)).toShort()
        val py = y.coerceIn(0, (limitH - 1).coerceAtLeast(0)).toShort()
        // 手机 ReverseControlEventInput.f() 映射：wire 1→0(A_UP)、2→1(A_DOWN)、3→2(A_MOVE)，
        // TouchEvent.getActionName：0=A_UP、1=A_DOWN、2=A_MOVE。因此线上 eventType 与 RV 语义一致：
        // 1=UP、2=DOWN、3=MOVE，不能再做 2→1/3→2/1→3 的反转，否则 MOVE 会被手机当成重复 DOWN、
        // UP 被当成 MOVE，双指结束不出 A_UP，会留下幽灵触点导致其他区域点不动。
        val eventType = action
        val body = java.nio.ByteBuffer.allocate(10).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putShort(eventType.toShort())
            .putShort(px)
            .putShort(py)
            .putShort(slot.coerceIn(0, 1).toShort())
            .putShort(0)   // keyValue
            .array()
        val hdr = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putShort(0x0020.toShort())
            .putShort(10)
            .putInt(0)
            .array()
        return try {
            ctrlTouchExecutor.execute {
                try {
                    synchronized(ctrlWriteLock) {
                        out.write(hdr)
                        out.write(body)
                        out.flush()
                    }
                } catch (_: Throwable) {}
            }
            ctrlTouchSent++
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 车机→手机 C2P：启用手机音乐音频下载（0x00010020），手机端设置 KEY_MUSIC_IS_ENABLE_BY_EC 后开始推 PCM */
    private fun sendC2pEnableAudio() {
        val out = c2pOut ?: return
        if (cfgVal("audio", "1") == "0") { onLog("[Carbit/C2P] audio=0，不发 ENABLE_DOWNLOAD_PHONE_AUDIO"); return }
        val json = cfgVal("audiojson", "{\"tts\":false,\"vr\":false,\"talkie\":false,\"music\":true,\"autoChangeToBT\":false}")
        val ok = runCatching {
            synchronized(c2pWriteLock) {
                out.write(CarbitProtocol.encodeCmdBytes(CMD_C2P_ENABLE_DOWNLOAD_PHONE_AUDIO, 0, json.toByteArray(Charsets.UTF_8)))
                out.flush()
            }
            true
        }.getOrDefault(false)
        onLog("[Carbit/C2P] => ENABLE_DOWNLOAD_PHONE_AUDIO 0x%08X %s ok=%s".format(CMD_C2P_ENABLE_DOWNLOAD_PHONE_AUDIO, json, ok))
    }

    /** 从 JPEG 帧头取宽高（SOF0/1/2：FF Cx 后有 2B 长度、1B 精度、2B 高、2B 宽） */
    private fun jpegSize(frame: ByteArray): Pair<Int, Int>? {
        var i = 2
        val n = frame.size
        while (i + 9 < n) {
            if ((frame[i].toInt() and 0xFF) != 0xFF) { i++; continue }
            var m = frame[i + 1].toInt() and 0xFF
            if (m == 0xFF) { i++; continue }
            if (m in 0xC0..0xC3 || m in 0xC5..0xC7 || m in 0xC9..0xCB || m in 0xCD..0xCF) {
                val h = ((frame[i + 5].toInt() and 0xFF) shl 8) or (frame[i + 6].toInt() and 0xFF)
                val w = ((frame[i + 7].toInt() and 0xFF) shl 8) or (frame[i + 8].toInt() and 0xFF)
                if (w > 0 && h > 0) return w to h
                return null
            }
            val segLen = ((frame[i + 2].toInt() and 0xFF) shl 8) or (frame[i + 3].toInt() and 0xFF)
            if (segLen < 2) return null
            i += 2 + segLen
        }
        return null
    }

    /**
     * 镜像控制口（10921）真正触发采集的命令：cmdType=0x0070。
     * 手机 MediaProjectServerCtrlExecuteThread.m(ReqBase) 分发（cl8_d 行 443680 附近）：
     *   0x0010 → e()  只存 ReqConfigCapture（this.d）并回 0x0011，不建采集；
     *   0x0070 → initCodec(d) + MediaProjectService.startMirror(this, d) → n() → i(false, d)：
     *            新建 PresentationImageAvailableListener(displayId) → setOrientation/setSize →
     *            getPermission() → WAITING 时 requestPermission()（CreateVirtualDisplayRunnable →
     *            createVirtualDisplayReal）→ 回 0x7F05(32517)；
     *            失败 0x7F03(32515)、权限被拒 0x7F06(32518)+"cancel"、已在进行 0x71(113)。
     * 之前只发 0x0010 + 心跳，手机日志里 createVirtualDisplayReal/requestPermission 从未出现，就是缺这一步。
     * 帧头 8B LE：short cmdType、short cmdLen=0、int token=0，无 payload。
     */
    private fun sendCtrlStartMirror(ss: java.net.Socket) {
        val hdr = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        hdr.putShort(0x0070.toShort())
        hdr.putShort(0)
        hdr.putInt(0)
        val out = ctrlOut ?: ss.getOutputStream()
        synchronized(ctrlWriteLock) {
            out.write(hdr.array())
            out.flush()
        }
        onLog("[Carbit/CTRL] => startMirror cmd=0x0070 len=0")
    }

    /**
     * 真车机的 [CtrlService]heartLoop：10921 上必须持续发心跳。
     * 手机 MediaProjectServerCtrlExecuteThread 在回完 RlyConfigCapture(0x0011) 后进入读循环，
     * 约 15 秒收不到任何帧就报 `0 ServerCtrlExecuteThread status:-3` 并 releaseImageReader、
     * 拆掉整个投屏会话。心跳命令码可由 carbit.cfg 的 ctrlbeat 热调（0=关闭）。
     */
    private fun startCtrlHeartbeat(ss: java.net.Socket) {
        val code = cfgVal("ctrlbeat", "30").trim().let {
            val v = if (it.startsWith("0x", true)) it.substring(2) else it
            v.toLongOrNull(16)?.toInt() ?: 0x30
        }
        if (code == 0) {
            onLog("[Carbit/CTRL] 心跳关闭（ctrlbeat=0）")
            return
        }
        Thread({
            val out = try { ss.getOutputStream() } catch (_: Throwable) { return@Thread }
            val head = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            head.putShort(code.toShort())
            head.putShort(0)
            head.putInt(0)
            var n = 0
            while (true) {
                try {
                    Thread.sleep(3000)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                val ok = runCatching {
                    val out = ctrlOut ?: return@Thread
                    synchronized(ctrlWriteLock) {
                        out.write(head.array())
                        out.flush()
                    }
                    true
                }.getOrDefault(false)
                if (!ok) {
                    onLog("[Carbit/CTRL] 心跳写失败，退出")
                    return@Thread
                }
                n++
                if (n == 1 || n % 5 == 0) {
                    onLog("[Carbit/CTRL] => 心跳 #%d cmd=0x%04X".format(n, code))
                }
            }
        }, "CarbitCtrlBeat").apply { isDaemon = true }.start()
        onLog("[Carbit/CTRL] 心跳已启动 cmd=0x%04X 间隔 3s".format(code))
    }

    /**
     * wantEncoder=2 时手机端 MediaProjectServerDataExecuteThread 在 10920 上发 H.264 分帧流：
     *   每帧 = 4B 小端长度 + H.264 payload + 8B 小端时间戳。
     * 这里只按帧拆包并把 payload 交给硬解线程，不阻塞网络读。
     */
    private fun startH264DataChannel(ip: String, port: Int) {
        Thread {
            val ss = java.net.Socket()
            // 诊断开关：cfg dumpvideo=1 时把 10920 原始 H.264 payload 顺序落盘（Annex-B 裸流），
            // 供 adb pull 到 PC 用 ffmpeg/ffprobe 对照，判断底部花屏是手机编码流本身还是 S60 解码端。
            var dumpOut: java.io.OutputStream? = null
            try {
                ss.connect(java.net.InetSocketAddress(ip, port), 3000)
                ss.tcpNoDelay = true
                onLog("[Carbit/DATA] DataSocket(H.264) 已建立 %s:%d".format(ip, port))
                val ins = ss.getInputStream()
                // 真亿连车机在 DataSocket 上每收完一帧就回 8B ReqBase(REQ_RV_DATA_NEXT=0x72, length=0, token=0)
                // 向手机要下一帧：手机 v() 循环 receiveData(8) 收到后才编码发送一帧，并把 frameIndex 自增。
                // 这就是真亿连 PTS=0/27777/55555 且 Codec 码率正常的来源；不发 ACK 手机不会出帧。
                val outs = ss.getOutputStream()
                val nextAck = ByteArray(8).also { it[0] = 0x72 } // LE short cmdType=114(0x0072)，其余全 0
                var nextFrames = 0
                fun requestNextFrame() {
                    outs.write(nextAck)
                    outs.flush()
                    nextFrames++
                }
                requestNextFrame()
                val hdr = ByteArray(4)
                if (cfgVal("dumpvideo", "0") == "1") try {
                    val f = java.io.File(context.getExternalFilesDir(null), "ec_raw.h264")
                    onLog("[Carbit/DATA] dumpvideo 原始流将写入 ${f.absolutePath}")
                    dumpOut = java.io.FileOutputStream(f, false)
                } catch (t: Throwable) {
                    onLog("[Carbit/DATA] dumpvideo 打开失败 ${t.javaClass.simpleName}: ${t.message}")
                }
                var total = 0L
                var frames = 0
                var zeroPkts = 0
                var lastLogAt = 0L
                while (true) {
                    if (!readFully(ins, hdr)) break
                    touchRx()
                    val len = (hdr[0].toInt() and 0xFF) or
                        ((hdr[1].toInt() and 0xFF) shl 8) or
                        ((hdr[2].toInt() and 0xFF) shl 16) or
                        ((hdr[3].toInt() and 0xFF) shl 24)
                    if (len == 0) {
                        // 手机端 HardCodec 未就绪/被 release 时会循环写 4 字节 0 占位，
                        // 编码器初始化完成后才真正发 [len][H264][8B ts]，这里跳过占位继续读。
                        zeroPkts++
                        if (zeroPkts <= 3 || zeroPkts % 200 == 0) {
                            onLog("[Carbit/DATA] H.264 编码器未就绪占位包 #$zeroPkts（len=0），继续等待")
                        }
                        requestNextFrame()
                        continue
                    }
                    if (len < 8 || len > 8 * 1024 * 1024) {
                        onLog("[Carbit/DATA] H.264 包长度异常 len=$len hdr=${hdr.joinToString("") { "%02x".format(it) }}，断开")
                        break
                    }
                    // 实测手机 RV-Data 帧就是 4B 小端长度 + len 字节 H.264（len 本身就是完整 NAL 长度，尾部没有 8B 时间戳）。
                    // 之前按 len-8 读会把每帧最后 8 字节码流当成时间戳丢掉，导致底部宏块行缺数据/花屏。
                    val dataLen = len
                    val payload = ByteArray(dataLen)
                    if (!readFully(ins, payload)) break
                    if (dumpOut != null) runCatching { dumpOut.write(payload) }
                    total += len + 4
                    frames++
                    val now = SystemClock.elapsedRealtime()
                    if (frames <= 3 || now - lastLogAt > 3000) {
                        lastLogAt = now
                        val tailHex = if (frames <= 4) " tail=${payload.copyOfRange(maxOf(0, dataLen - 12), dataLen).joinToString("") { "%02x".format(it) }}" else ""
                        onLog("[Carbit/DATA] H264 包 #$frames ${dataLen}B (累计 $total B) hex=${payload.copyOf(minOf(dataLen, 24)).joinToString("") { "%02x".format(it) }}$tailHex")
                    }
                    try { onVideoPacket?.invoke(payload) } catch (_: Throwable) {}
                    // 解码/显示链路已消费这一帧，再向手机要下一帧（与真亿连车机逐帧 ACK 节奏一致）
                    requestNextFrame()
                    if (frames <= 3 || now - lastLogAt > 3000) {
                        onLog("[Carbit/DATA] 已回 ACK 共 $nextFrames 次（REQ_RV_DATA_NEXT=0x72）")
                    }
                }
                onLog("[Carbit/DATA] H.264 数据通道结束 共 %d B，包 %d".format(total, frames))
            } catch (t: Throwable) {
                onLog("[Carbit/DATA] H.264 DataSocket 失败 %s".format(t.javaClass.simpleName))
            } finally {
                try { dumpOut?.flush() } catch (_: Throwable) {}
                try { dumpOut?.close() } catch (_: Throwable) {}
                try { ss.close() } catch (_: Throwable) {}
            }
        }.start()
    }

    /**
     * DataSocket（真车机连手机 10920）。时序：Ctrl configCapture 成功之后立刻建。
     * 媒体（H.264/AAC over RTP）走这条 TCP，先把收到的字节原样记下来看格式。
     */
    private fun startDataChannel(ip: String, port: Int) {
        val encoder = cfgVal("encoder", "2").toIntOrNull() ?: 2
        if (encoder != 1) {
            startH264DataChannel(ip, port)
            return
        }
        Thread {
            val ss = java.net.Socket()
            try {
                ss.connect(java.net.InetSocketAddress(ip, port), 3000)
                ss.tcpNoDelay = true
                onLog("[Carbit/DATA] DataSocket 已建立 %s:%d".format(ip, port))
                val ins = ss.getInputStream()
                val buf = ByteArray(16384)
                var total = 0L
                var firstLog = true
                // 手机 MediaProjectService 在 10920 上发的是 JPEG 帧流（帧间夹 4 字节头，如 0f510000）：
                // 直接按 JPEG 标记切帧 —— SOI(FFD8) 开始，EOI(FFD9) 结束（熵编码里 FF 会字节填充成 FF00，不会误判）。
                val out = java.io.ByteArrayOutputStream(256 * 1024)
                var inFrame = false
                var prevFF = false
                var frames = 0
                var lastLogAt = 0L
                while (true) {
                    val n = try { ins.read(buf) } catch (_: Throwable) { -1 }
                    if (n <= 0) break
                    touchRx()
                    total += n
                    if (firstLog) {
                        firstLog = false
                        onLog("[Carbit/DATA] 首包 %d B hex=%s".format(
                            n, buf.copyOf(minOf(n, 64)).joinToString("") { "%02x".format(it) }))
                    }
                    for (k in 0 until n) {
                        val b = buf[k].toInt() and 0xFF
                        if (!inFrame) {
                            if (prevFF && b == 0xD8) {
                                out.reset()
                                out.write(0xFF)
                                out.write(0xD8)
                                inFrame = true
                                prevFF = false
                            } else {
                                prevFF = (b == 0xFF)
                            }
                        } else {
                            out.write(b)
                            if (prevFF && b == 0xD9) {
                                inFrame = false
                                prevFF = false
                                frames++
                                val frame = out.toByteArray()
                                out.reset()
                                val now = SystemClock.elapsedRealtime()
                                val sz = jpegSize(frame)
                                if (sz != null) {
                                    val changed = sz.first != jpegW || sz.second != jpegH
                                    jpegW = sz.first; jpegH = sz.second
                                    if (changed && rvOut != null && (rvMirrorSentW != sz.first || rvMirrorSentH != sz.second)) {
                                        onLog("[Carbit/DATA] 帧尺寸 ${sz.first}x${sz.second}，更新 R2A MIRROR_START")
                                        Thread({ sendRvMirrorStart(sz.first, sz.second) }, "RvMirrorStart").start()
                                    }
                                }
                                if (frames == 1 || now - lastLogAt > 3000) {
                                    lastLogAt = now
                                    onLog("[Carbit/DATA] JPEG 帧 #$frames ${frame.size} B (累计 $total B)")
                                }
                                try { onJpeg?.invoke(frame) } catch (_: Throwable) {}
                            } else {
                                prevFF = (b == 0xFF)
                            }
                        }
                    }
                }
                onLog("[Carbit/DATA] 数据通道结束 共 %d B，JPEG 帧 %d".format(total, frames))
            } catch (t: Throwable) {
                onLog("[Carbit/DATA] DataSocket 失败 %s".format(t.javaClass.simpleName))
            } finally {
                try { ss.close() } catch (_: Throwable) {}
            }
        }.start()
    }

    private fun readFully(ins: java.io.InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = try { ins.read(buf, off, buf.size - off) } catch (_: Throwable) { -1 }
            if (n <= 0) return false
            off += n
        }
        return true
    }

    /**
     * 反向回连手机：真车机在握手后主动连手机 10920/10922。
     * 连上后仍按同一套帧格式收发，并把手机在这条链路上的每一帧都记下来——
     * 这一点还没抓到过真车机的样本，只能靠 CarWith 当预言机逐帧试。
     */
    private fun startReverseConnect(phoneIp: String?) {
        if (phoneIp.isNullOrBlank()) return
        val now = SystemClock.elapsedRealtime()
        synchronized(reverseLock) {
            if (reverseActive) return
            if (now - lastReverseAt < 900) return   // 手机每秒重连，避免同一秒狂开连接
            lastReverseAt = now
            reverseActive = true
        }
        // 三个候选端口并发试：实测真车机用的是 10922（/proc/net/tcp 里 04 01 A8 C0 -> 2AAA），
        // 10920 连上会被手机几毫秒内关掉，需要区分「被立即拒绝」和「真的被接受」。
        val handed = java.util.concurrent.atomic.AtomicBoolean(false)
        val remaining = java.util.concurrent.atomic.AtomicInteger(REVERSE_PORTS.size)
        for (port in REVERSE_PORTS) {
            thread(name = "CarbitRev-$port", isDaemon = true) {
                val s = Socket()
                try {
                    s.connect(java.net.InetSocketAddress(phoneIp, port), 1500)
                } catch (t: Throwable) {
                    onLog("[Carbit] 回连 $port 失败 ${t.javaClass.simpleName}")
                    try { s.close() } catch (_: Throwable) {}
                    // 三个端口全失败时必须放开闸门，否则手机后上 P2P 时再也不会重试（实测卡死在这里）
                    if (remaining.decrementAndGet() == 0 && !handed.get()) {
                        synchronized(reverseLock) { reverseActive = false }
                        onLog("[Carbit] 回连全部失败，放开重试闸门")
                    }
                    return@thread
                }
                onLog("[Carbit] 回连 $port 已建立，等手机反应")
                s.soTimeout = 800
                val alive = try {
                    // 没有数据就继续等；手机若立即关闭，这里会读到 -1 或抛异常
                    val first = s.getInputStream().read()
                    first >= 0
                } catch (t: java.net.SocketTimeoutException) {
                    true   // 800ms 内手机既没发也没关，说明接受了这条链路
                } catch (t: Throwable) {
                    false
                }
                s.soTimeout = 0
                if (!alive) {
                    onLog("[Carbit] 回连 $port 被手机立即关闭（该端口不是会话端口）")
                    try { s.close() } catch (_: Throwable) {}
                    if (remaining.decrementAndGet() == 0 && !handed.get()) {
                        synchronized(reverseLock) { reverseActive = false }
                    }
                    return@thread
                }
                if (!handed.compareAndSet(false, true)) {
                    onLog("[Carbit] 回连 $port 也存活，但已有链路，关闭它")
                    try { s.close() } catch (_: Throwable) {}
                    return@thread
                }
                reverseSocket = s
                touchRx()
                startIdleWatchdog()
                // 顺序必须和真车机一致：先 10922（PXC + HELLO + clientInfo），拿到 ACK 里的
                // encryptedHUID 之后再开 10921 CTRL。手机 MediaCtrlExecute 会看 pxc connecting
                // 和 authPass（空 HUID 直接 -1），所以 CTRL 绝不能抢在 PXC 前面。
                readReverseLink(phoneIp, port, s)
            }
        }
    }

    /**
     * 真车机的 clientInfo 帧（cmd=0x00010010、reserve=0x7e、1571B）已用 PC 冒充手机在 10922 上抓到原始字节，
     * 下面的键、顺序、缩进、类型（supportXxx 为 true/false 而非 1/0）全部照抄，只把 HUID/HUName/uuid
     * 换成我们自己的值。
     */
    /** 车机 HUID：二维码里 `huid` 的值，clientInfo 与 AUTH_HUID 都用它 */
    private fun huidValue(): String = carLicenseId.ifBlank {
        runCatching {
            android.provider.Settings.Secure.getString(context.contentResolver, "android_id")
        }.getOrNull().orEmpty().padEnd(16, '0').take(16)
    }

    private fun clientInfoJson(): String {
        val huid = huidValue()
        // HUName 必须与二维码里的 name 完全一致（真车机写自己的蓝牙名 "Xiaomi Pad 6 Max 14"）
        val model = runCatching {
            (context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)
                ?.adapter?.name
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: (android.os.Build.MODEL ?: "CarHub")
        val now = System.currentTimeMillis()
        fun kv(k: String, v: Any?): String = when (v) {
            null -> "   \"$k\" : null"
            is Boolean, is Int, is Long -> "   \"$k\" : $v"
            else -> "   \"$k\" : \"$v\""
        }
        // 严格按真车机 JSON 的键顺序输出（Network/ECSDK 端对字段做 Map 解析，顺序不影响，但便于字节对照）
        val pairs = listOf(
            kv("HUID", huid),
            kv("HUName", model),
            kv("bluetoothPolicy", 0),
            kv("btAddress", ""),
            kv("btName", ""),
            kv("btPin", ""),
            kv("carBrand", cfgVal("carbrand", "test-car-brand")),
            kv("carConfig", cfgVal("carconfig", "test-car-config")),
            kv("carMicSupportFeature", 0),
            kv("carModel", "carlink"),
            kv("channel", cfgVal("channel", "80010000")),
            kv("currentHUTime", now),
            kv("disableShowCallInfo", false),
            kv("disableVR", false),
            kv("dpi", 0),
            kv("enableDPI", false),
            kv("enableSockServerAuth", false),
            kv("flavor", 3),
            kv("mirrorMode", 0),
            kv("package_name", cfgVal("pkgname", "net.easyconn")),
            kv("productType", 0),
            kv("pxcVersion", "1.0.2"),
            kv("screenType", 0),
            kv("sdkVersion", "0.9.28"),
            kv("socketTimeoutPeriod", null),
            kv("socketTimeoutPeriodWifi", 9),
            kv("supportBTCall", false),
            kv("supportBTSetting", false),
            kv("supportBackDesktop", false),
            kv("supportBackDesktopNew", false),
            kv("supportConnect", 842),
            kv("supportDownloadScreenEvt", true),
            kv("supportFunction", 0),
            kv("supportHID", true),
            kv("supportLandscapeAdaptive", true),
            kv("supportMic", false),
            kv("supportMirrorOverlayTouch", true),
            kv("supportMirrorReconnect", true),
            kv("supportOTASpeenUp", true),
            kv("supportOTAUpdate", true),
            kv("supportPhoneSignal", false),
            kv("supportRVForAdb", false),
            kv("supportScreenMirroring", true),
            kv("supportScreenTouch", true),
            kv("supportSpeechEngine", 2),
            kv("supportSyncCorrectTime", true),
            kv("supportThirdPartyApp", false),
            kv("transportType", 2),
            kv("useBTCallRecords", false),
            kv("uuid", carUuid),
            kv("version_code", "0"),
            kv("version_name", "tocfree.7.0.1"),
            kv("wakeupWord", ""),
        )
        return "{\n" + pairs.joinToString(",\n") + "\n}\n"
    }

    /** 车机→手机 clientInfo：cmd=0x00010010、reserve=0x7e（字节已与真车机对照） */
    private fun clientInfoFrame(): ByteArray =
        CarbitProtocol.encodeCmd(
            CarbitProtocol.CMD_CLIENT_INFO,
            CarbitProtocol.RESERVE_CLIENT_INFO,
            clientInfoJson(),
        )

    /** 车机→手机 mirror 请求：字段取自真机 openMirrorConnection 的 config */
    private fun mirrorRequestJson(phoneIp: String): String {
        // carbit.cfg 的 mirrorbody 可整条覆盖（试探不同字段组合时不用重编）
        cfg()["mirrorbody"]?.lastOrNull()?.let { if (it.isNotBlank()) return it }
        val w = cfg()["mirrorwidth"]?.lastOrNull()?.trim()?.toIntOrNull() ?: 2880
        val h = cfg()["mirrorheight"]?.lastOrNull()?.trim()?.toIntOrNull() ?: 1800
        val q = cfg()["mirrorquality"]?.lastOrNull()?.trim()?.toIntOrNull() ?: 4194304
        val ip = localIpToward(phoneIp)
        return "{\"mirrorRequestReconnect\":null,\"width\":$w,\"height\":$h,\"quality\":$q," +
            "\"touchMode\":1,\"screenDirection\":1,\"viewInit\":0,\"viewCount\":0," +
            "\"ip\":\"$ip\",\"port\":${CarbitMirrorServer.RTSP_PORT},\"rtpPort\":${CarbitMirrorServer.RTP_PORT}}"
    }

    /** 取与手机同网段的本地地址（P2P 时是 192.168.49.1，LAN 时是 192.168.1.x） */
    private fun localIpToward(peer: String): String {
        // DatagramSocket 到 API 19 才实现 Closeable，不能用 .use，否则安卓 4.1～4.4 会 NoSuchMethodError。
        val ds = java.net.DatagramSocket()
        return try {
            ds.connect(java.net.InetAddress.getByName(peer), 1)
            ds.localAddress?.hostAddress ?: "192.168.49.1"
        } catch (_: Exception) {
            "192.168.49.1"
        } finally {
            ds.close()
        }
    }

    private fun readReverseLink(phoneIp: String, port: Int, s: Socket) {
        onLog("[Carbit] 反向链路生效 → $phoneIp:$port")
        try {
            s.tcpNoDelay = true
            val input = s.getInputStream()
            val output = s.getOutputStream()
            // 真车机的开启顺序（PC 冒充手机抓包核实）：
            //   1) 车机发空帧 cmd=0x00010000 reserve=0x7e（16B）
            //   2) 手机回 cmd=0x00010001 reserve=0x7e（16B）
            //   3) 车机才发 clientInfo（cmd=0x00010010 reserve=0x7e，1571B）
            // 但真车机对 10922 的"镜像通道"是直接甩 clientInfo（21:18:06.219 前无 HELLO），
            // 手机对那种连接回 0x70000020 空帧并立刻发 mirrorRequestReconnect。
            // 加了 HELLO 反而把手机带进"完整建连"路径（回 818B 手机信息）后就不镜像了。
            // cfg nohello=1 时跳过 HELLO，直接发 clientInfo，模拟真车机的镜像通道。
            if (cfgVal("nohello", "0") != "1") {
                CarbitProtocol.writeFrame(output, CarbitProtocol.encodeCmd(0x00010000, 0x7e, ""))
                onLog("[Carbit] => REV HELLO cmd=0x00010000 rsv=0x7e")
                s.soTimeout = 3000
                val ack = try {
                    CarbitProtocol.readFrame(input)
                } catch (t: Throwable) {
                    onLog("[Carbit] 等 HELLO 应答失败 ${t.message}")
                    null
                }
                if (ack != null) {
                    onLog("[Carbit] <= REV HELLO 应答 raw=${ack.hex()}")
                } else {
                    onLog("[Carbit] 未收到 HELLO 应答，仍继续发 clientInfo")
                }
            } else {
                onLog("[Carbit] nohello=1：跳过 HELLO，直接发 clientInfo（照真车机镜像通道）")
            }
            CarbitProtocol.writeFrame(output, clientInfoFrame())
            onLog("[Carbit] => REV clientInfo 已发 cmd=0x00010010 ${summarize(clientInfoJson())}")
            // 真车机发完 clientInfo 只等这一条应答：空 body（cmd=0x70000020 len=16）就断开、下一秒再来一次；
            // 带 body（含 mirrorRequestReconnect）才是手机要开镜像的信号。照此处理。
            s.soTimeout = 4000
            val rly = try {
                CarbitProtocol.readFrame(input)
            } catch (t: Throwable) {
                onLog("[Carbit] 读 clientInfo 应答失败 ${t.message}")
                null
            }
            if (rly == null) {
                onLog("[Carbit] clientInfo 无应答，断开重试")
                try { s.close() } catch (_: Throwable) {}
                return
            }
            val ackCmd = CarbitProtocol.readIntLE(rly.raw, 0)
            onLog("[Carbit] <= REV ACK cmd=0x%08X rsv=0x%X len=%d body=[%s]"
                .format(ackCmd, CarbitProtocol.readIntLE(rly.raw, 12), rly.totalLength, rly.payloadText))
            // 手机端 ServerCtrlExecuteThread.a(…) 反汇编结论（com.miui.carlink 4.0.25 classes8.dex）：
            //   cmd 命中 ReceiveCmdProcessor → 回 0x80000004（还要一条）/ 0x80000005（处理成功）
            //   未命中 → 打 "drop cmd 0x…" 并断链
            // 所以 0x80000005 是「clientInfo 被接受」，空 body 正常，不能再当失败断开。
            if (ackCmd != CMD_ACK_OK && ackCmd != CMD_ACK_MORE && rly.payloadText.isBlank()) {
                onLog("[Carbit] clientInfo 未被受理（cmd=0x%08X 且无 body），断开重试".format(ackCmd))
                try { s.close() } catch (_: Throwable) {}
                return
            }
            onLog("[Carbit] ★ clientInfo 已被手机受理 → 进入镜像阶段")
            // 这条 0x00010000 连接就是手机 PXCForCar 的 C2P 控制通道（ServerCtrlExecuteThread），
            // 车机→手机的命令（启用音频下载 0x00010020 等）从这里下发。
            c2pOut = output
            // 先建 P2C 通道（0x00020000 → 手机 mReverseServerCtrlExecuteConnection），
            // 手机 PXCForCar.isConnecting() 依赖它；不先建好，手机的音频队列全部被丢弃（connection disconnected!）。
            if (cfgVal("auxchan", "1") != "0") {
                startAuxChannel(phoneIp, 10922, "P2C")
                runCatching { Thread.sleep(150) }
                startAuxChannel(phoneIp, 10922, "RV")
                startAuxChannel(phoneIp, 10921, "CTRL")
            }
            // 启用手机音频下载（music=true）：手机端设置 KEY_MUSIC_IS_ENABLE_BY_EC 并回调 CarWith 开始采集
            sendC2pEnableAudio()
            // 车机触发镜像的正规入口：ECP_P2C_MIRROR_CONTROL（cmd=0x00020590，SendCmdProcessor，车机→手机）
            // preRequest() 就是把 {"control":1} 序列化进 body，ECP_MIRROR_CONTROL_START=1 / STOP=0。
            // 真车机的 EcSdkManager.triggerMirror() 走的就是它；这条在 PXCForCar 表里，手机一定认。
            if (cfgVal("mirrorctrl", "0") != "0") {
                CarbitProtocol.writeFrame(output, CarbitProtocol.encodeCmd(CMD_P2C_MIRROR_CONTROL, 0, "{\"control\":1}"))
                onLog("[Carbit] => MIRROR_CONTROL cmd=0x%08X body={\"control\":1}".format(CMD_P2C_MIRROR_CONTROL))
                run {
                    s.soTimeout = 2000
                    runCatching { CarbitProtocol.readFrame(input) }.getOrNull()?.let { a ->
                        onLog("[Carbit] <= MIRROR_CONTROL 应答 cmd=0x%08X len=%d body=[%s]".format(
                            CarbitProtocol.readIntLE(a.raw, 0), a.totalLength, a.payloadText.take(160)))
                    }
                    s.soTimeout = 0
                }
            }
            // 手机信息帧里带的 RSA 公钥：后面 AUTH_HUID 要用它加密（RSAUtil.decryptByPrivateKey 对端）
            runCatching {
                val m = Regex("\"pubkey\"\\s*:\\s*\"([^\"]+)\"").find(rly.payloadText)
                m?.groupValues?.getOrNull(1)?.let { phonePubKey = it }
                // 手机自己给的 encryptedHUID：手机 RSAUtil.decryptHuid 是用它自己的「公钥」做 DECRYPT，
                // 只有「手机用私钥加密」的数据解得开。车机拿不到手机私钥，所以正确做法是把手机在
                // clientInfo 应答里发的这个值原样回填到 ReqConfigCapture 尾部（真车机就是这么做的）。
                val h = Regex("\"encryptedHUID\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)+)\"").find(rly.payloadText)
                h?.groupValues?.getOrNull(1)?.replace("\\/", "/")?.let {
                    phoneEncryptedHuid = it
                    onLog("[Carbit] 拿到手机 encryptedHUID（%d B），将原样回填到 ReqConfigCapture".format(it.length))
                }
            }
            // 真车机（平板 net.easyconn，21:18:08 日志）在此之后的动作是：什么都不发，等手机自己发
            //   {"mirrorRequestReconnect":null,…}
            // 车机收到后才 openMirrorConnection(EC_TRANSPORT_ANDROID_WIFI)，在 7236 上开 WFD sink，
            // 手机作为 source 连过来。之前我们在这里主动发 AUTH_HUID / MIRROR_START，手机端
            // ServerCtrlExecuteThread 走 "send unsupported cmd 0x…" 分支后直接 return 退出线程，
            // 会话当场被打死，手机的镜像请求根本没机会发出来。默认改为「只等不发」，需要时用 cfg 打开。
            val sendR2a = cfg()["sendr2a"]?.lastOrNull()?.trim() != "0" &&
                cfg()["sendr2a"]?.isNotEmpty() == true
            val pub = phonePubKey ?: cfg()["phonepubkey"]?.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            if (sendR2a && pub != null) {
                val cipher = runCatching { rsaEncryptPkcs1(huidValue().toByteArray(Charsets.UTF_8), pub) }.getOrNull()
                if (cipher != null && cipher.isNotEmpty()) {
                    CarbitProtocol.writeFrame(output, CarbitProtocol.encodeCmdBytes(CMD_R2A_AUTH_HUID, 0, cipher))
                    onLog("[Carbit] => REV AUTH_HUID cmd=0x%08X 密文 %dB（HUID=%s）"
                        .format(CMD_R2A_AUTH_HUID, cipher.size, huidValue()))
                } else {
                    onLog("[Carbit] AUTH_HUID 跳过：公钥无法解析（${pub.take(24)}…）")
                }
                run {
                    s.soTimeout = 1500
                    runCatching { CarbitProtocol.readFrame(input) }.getOrNull()?.let { a ->
                        onLog("[Carbit] <= REV AUTH 应答 cmd=0x%08X len=%d body=[%s]".format(
                            CarbitProtocol.readIntLE(a.raw, 0), a.totalLength, a.payloadText.take(160)))
                    }
                    s.soTimeout = 0
                }
            } else {
                onLog("[Carbit] 未拿到手机 pubkey，AUTH_HUID 先跳过")
            }
            val cmdCfg = cfg()["mirrorcmd"]?.mapNotNull { raw ->
                runCatching { raw.trim().removePrefix("0x").removePrefix("0X").toLong(16).toInt() }.getOrNull()
            }.orEmpty()
            val mcmd = cmdCfg.firstOrNull() ?: CMD_R2A_MIRROR_START
            if (!sendR2a && cmdCfg.isEmpty()) {
                onLog("[Carbit] 镜像阶段：只等不发（真车机此时也是等手机发 mirrorRequest）")
            } else if (cmdCfg.isNotEmpty()) {
                // 保留试探通道：cfg 里显式写了 mirrorcmd 就按老方式发 JSON 文本
                val mirrorBody = mirrorRequestJson(phoneIp)
                CarbitProtocol.writeFrame(output, CarbitProtocol.encodeCmd(mcmd, 0, mirrorBody))
                onLog("[Carbit] => REV mirrorRequest(cfg) cmd=0x%08X %s".format(mcmd, summarize(mirrorBody)))
            } else {
                val w = cfg()["mirrorwidth"]?.lastOrNull()?.trim()?.toIntOrNull() ?: 1280
                val h = cfg()["mirrorheight"]?.lastOrNull()?.trim()?.toIntOrNull() ?: 720
                val body = java.nio.ByteBuffer.allocate(8)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(w).putInt(h).array()
                CarbitProtocol.writeFrame(output, CarbitProtocol.encodeCmdBytes(mcmd, 0, body))
                onLog("[Carbit] => REV MIRROR_START cmd=0x%08X ${w}x${h} body=${body.joinToString("") { "%02x".format(it) }}"
                    .format(mcmd))
            }
            // 手机对 mirror 请求的应答是 16B cmd=0x00010080（空 body），随后它把反向链路关掉、
            // 等车机去拨它的 WFD 控制口 7236。真车机正是在这一步 openMirrorConnection。
            run {
                s.soTimeout = 3000
                val a = try {
                    CarbitProtocol.readFrame(input)
                } catch (t: Throwable) {
                    null
                }
                if (a != null) {
                    onLog("[Carbit] <= REV mirror 应答 cmd=0x%08X len=%d body=[%s]".format(
                        CarbitProtocol.readIntLE(a.raw, 0), a.totalLength, a.payloadText.take(200)))
                } else {
                    onLog("[Carbit] mirror 请求无应答")
                }
                // 手机侧没有 RTSP 服务端（实测 7236 ECONNREFUSED），所以 7236 由车机当服务端，
                // 这里不再主动拨号，等手机按 mirror 请求里的 ip/port 连上来。
                if (a != null) {
                    onLog("[Carbit/WFD] 启动拨号循环（p2p 对端 + $phoneIp 的 ${CarbitMirrorServer.RTSP_PORT} 端口）")
                    CarbitMirrorClient(phoneIp, onLog).start()
                }
            }
            // 之后再按 carbit.cfg 的 revsend 候选帧逐次轮换试探
            val cands = reverseCandidates()
            if (cands.isNotEmpty()) {
                val idx = (revCounter++).let { if (it < 0) 0 else it } % cands.size
                val wait = cfg()["revwait"]?.lastOrNull()?.trim()?.toIntOrNull() ?: 2500
                val probe = cands[idx]
                CarbitProtocol.writeFrame(output, probe)
                onLog("[Carbit] => REV PROBE #$idx ${summarize(String(probe, CarbitProtocol.HEADER_SIZE, probe.size - CarbitProtocol.HEADER_SIZE, Charsets.UTF_8))}")
                onLog("[Carbit]    probe-raw=${probe.joinToString("") { "%02x".format(it) }}")
                s.soTimeout = wait
            }
            var frames = 0
            while (isRunning && !s.isClosed) {
                val frame = try {
                    CarbitProtocol.readFrame(input)
                } catch (t: java.net.SocketTimeoutException) {
                    if (cands.isNotEmpty()) onLog("[Carbit] 反向 ${s.soTimeout}ms 内手机无回帧，链路仍存活")
                    s.soTimeout = 0
                    continue
                } catch (t: Throwable) {
                    onLog("[Carbit] 回连读帧失败 ${t.message}")
                    break
                } ?: break
                s.soTimeout = 0
                touchRx()
                frames++
                onLog("[Carbit] <= REV RX #$frames type=0x%02x cks=0x%02x len=%d %s"
                    .format(frame.type, frame.seq, frame.totalLength, summarize(frame.payloadText)))
                onLog("[Carbit]    rev-raw=${frame.hex()}")
                val reply = replyFor(frame)
                if (reply != null) {
                    CarbitProtocol.writeFrame(output, reply)
                    onLog("[Carbit] => REV TX type=0x11 ${summarize(String(reply, CarbitProtocol.HEADER_SIZE, reply.size - CarbitProtocol.HEADER_SIZE, Charsets.UTF_8))}")
                }
            }
            onLog("[Carbit] 反向链路结束，共 $frames 帧")
        } catch (t: Throwable) {
            onLog("[Carbit] 反向链路异常 ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            stopIdleWatchdog()
            if (reverseSocket === s) reverseSocket = null
            try { s.close() } catch (_: Throwable) {}
            closeAuxSockets()
            val wasActive = synchronized(reverseLock) {
                val old = reverseActive
                reverseActive = false
                old
            }
            if (wasActive) {
                onLog("[Carbit] 投屏会话已断开，通知界面回到扫码页")
                runCatching { onSessionEnd?.invoke() }
            }
        }
    }

    /**
     * 只有「握手状态」这一帧是实测确认过的，其余帧先按同样格式回 {"status":true}，
     * 由日志里手机端的后续反应决定下一步补什么。
     *
     * seq 字节默认回抄请求的 seq（`replyseq=echo`），也可以按 `replyseq=0x31` 钉死。
     */
    private fun replyFor(frame: CarbitProtocol.Frame): ByteArray? {
        val c = cfg()
        if (c["reply"]?.lastOrNull()?.trim() == "0") return null
        if (frame.type != CarbitProtocol.TYPE_REQUEST) return null
        // 应答帧类型/内容都可以用 carbit.cfg 热调，避免每次改协议都重编装机：
        //   replytype=0x11|0x10|echo      （default 0x11）
        //   replybody={"status":true}\n     （支持 \n \r \t \\ 转义）
        //
        // 2026-12-28 已拿真车机字节核对（平板 net.easyconn 车机模式，10930）：
        //   请求 10000070 48000000 58000070 00000000 {"phoneType":...}
        //   应答 11000070 20000000 31000070 00000000 {"status":true}\n  然后立刻 EOF
        // 即真车机回的就是 0x11 + status，回完挂断；手机重复重连是它自己的探测节奏，不是被拒。
        val type = c["replytype"]?.lastOrNull()?.trim()?.let { t ->
            when {
                t.equals("echo", true) -> frame.type
                t.startsWith("0x", true) -> t.substring(2).toIntOrNull(16) ?: CarbitProtocol.TYPE_RESPONSE
                else -> t.toIntOrNull() ?: CarbitProtocol.TYPE_RESPONSE
            }
        } ?: CarbitProtocol.TYPE_RESPONSE
        val body = c["replybody"]?.lastOrNull()?.let { unescape(it) } ?: "{\"status\":true}\n"
        return CarbitProtocol.encode(type, 0x31, body)
    }

    /** 把配置里的 `\n` `\r` `\t` `\\` 还原成真实字符 */
    private fun unescape(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    /** 反向链路上「车机先发」的候选帧，来自 `carbit.cfg` 的 `revsend=` 多行，逐次轮换 */
    private fun reverseCandidates(): List<ByteArray> {
        val list = cfg()["revsend"] ?: return emptyList()
        return list.mapNotNull { item ->
            val s = item.trim()
            if (s.isEmpty()) return@mapNotNull null
            val bar = s.indexOf('|')
            if (bar > 0) {
                val t = s.substring(0, bar).trim()
                val type = if (t.startsWith("0x", true)) t.substring(2).toIntOrNull(16) ?: 0x10
                else t.toIntOrNull() ?: 0x10
                CarbitProtocol.encode(type, 0x58, s.substring(bar + 1))
            } else {
                CarbitProtocol.encode(CarbitProtocol.TYPE_REQUEST, 0x58, s)
            }
        }
    }

    private fun summarize(text: String): String =
        if (text.length <= 240) text else text.take(240) + "…(${text.length}B)"
}
