package io.github.gcbond.openhc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

/**
 * 经典蓝牙 RFCOMM 服务端：带服务记录（SDP 里登记 [uuid]；服务名 [serviceName] 随意，手机不看），只接受一条连接。
 * 无线连接的蓝牙控制通道、认证子通道各用一个。
 *
 * 默认用「不加密、不要求认证」的开法；有的车机只拒这一种，会依次退到「只加密」「加密+认证」，
 * 见 [RfcommListeners]。都开不了时报上去的说明里带着车机蓝牙的现状和探针结果，便于判断原因。
 *
 * 线程：[start] 之后一个线程依次「开监听 → 读通道号（[RfcommChannel]）→ onListening → accept → onAccepted → 读」，
 * 回调都在这个线程上按顺序发生；写在另一个线程上排队按顺序做，[write] 不阻塞。
 *
 * 关闭：关监听只撤掉服务记录、不再接受连接，已接受的连接不受影响；关连接先把排着的写发完（最多等 [RfcommIo.FLUSH_LIMIT_MS]），
 * 刚写过就再稍等一下让数据发出去，然后关掉。本机关掉的监听和连接不再回调。
 *
 * 安卓 12 起开监听要先拿到「附近的设备」权限（BLUETOOTH_CONNECT），没有时报 onListenFailed。
 */
class RfcommServer(
    private val adapter: BluetoothAdapter,
    private val serviceName: String,
    private val uuid: UUID,
    private val events: RfcommEvents,
    private val threadName: String = "OpenHC-Rfcomm",
    private val options: RfcommListenOptions = RfcommListenOptions(),
) : RfcommEndpoint {

    private val lock = Any()
    private var started = false
    private var server: BluetoothServerSocket? = null
    private var socket: BluetoothSocket? = null
    private var listenerClosed = false
    private var connectionClosed = false

    /** 待写的数据（ByteArray）和关闭标记 [RfcommIo.CLOSE]，写线程按顺序处理。 */
    private val writes = LinkedBlockingQueue<Any>()

    override fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        RfcommIo.daemon(threadName) { run() }
    }

    override fun write(bytes: ByteArray) {
        if (isConnectionClosed()) return
        writes.add(bytes)
    }

    override fun closeListener() {
        val s = synchronized(lock) {
            if (listenerClosed) return
            listenerClosed = true
            server
        }
        // 关掉就撤掉了服务记录；正卡在 accept 上的线程随之出错退出，不再上报。
        s?.let { RfcommIo.closeQuietly(it) }
    }

    override fun closeConnection() {
        val client = synchronized(lock) {
            if (connectionClosed) return
            connectionClosed = true
            socket
        } ?: return // 还没接受连接：之后接受到的直接关掉。
        writes.add(RfcommIo.CLOSE)
        // 对端不收、写被卡住时兜底：到时间直接关，卡住的写随之出错。
        RfcommIo.daemon("$threadName-close") {
            RfcommIo.sleepQuietly(RfcommIo.FLUSH_LIMIT_MS)
            RfcommIo.closeQuietly(client)
        }
    }

    // ---------------------------------------------------------------- 监听线程

    // 权限由调用方在开始前确认；没有时系统抛 SecurityException，下面按开监听失败上报。
    @SuppressLint("MissingPermission")
    private fun run() {
        // 兜底：这是后台线程，任何漏掉的异常都会把整个进程带走（界面上就是闪退）。
        // 真漏了也要先报成「开监听失败」，让界面有话说、诊断日志有记录。
        try {
            listenAndServe()
        } catch (e: Throwable) {
            android.util.Log.e(TAG, "开监听线程出了意外：${RfcommIo.describe(e)}", e)
            if (e is InterruptedException) Thread.currentThread().interrupt()
            failListen("开监听失败：内部错误（${RfcommIo.describe(e)}）")
        }
    }

    private fun listenAndServe() {
        // 几种开法轮着试，每轮之间等一会儿，默认最多 10 轮（见 RfcommListeners：AOSP 自己也是这么试的）。
        // 会话层在「先快探一轮、失败就让位重开」时会把轮数压到 1；用户中途关监听就不再耗下去。
        val rounds = options.rounds.coerceAtLeast(1)
        var opened = RfcommListeners.openWithServiceRecord(
            adapter,
            serviceName,
            uuid,
            rounds = rounds,
            cancelled = ::isListenerClosed,
        )
        var listener = opened.socket
        if (listener == null) {
            if (rounds == 1) {
                // 快探失败：不跑按通道号全扫探针（最坏 60 次 bind，会把让位时机拖掉），
                // 直接把原始报错交回会话层，由它判断是否让出控制监听后完整重开。
                val env = RfcommListeners.environment(adapter)
                android.util.Log.w(TAG, "快探开监听失败（${opened.how}）；车机蓝牙：$env")
                return failListen("开监听失败（快探 1 轮）：${opened.how}")
            }
            // 一种都不成：先给归因，再把车机蓝牙的现状和「按通道号开监听」的探针明细一起记进日志。
            // 光有「Error: -1」分不出是权限、多用户还是协议栈不支持。
            val probe = RfcommListeners.probeFixedChannels(adapter)
            val reason = RfcommListeners.diagnose(adapter, probe.conclusion, probe.detail)
            val env = RfcommListeners.environment(adapter)
            android.util.Log.w(
                TAG,
                "开监听失败：试了 ${opened.rounds} 轮都没成（${opened.how}）；探针：${probe.detail}；车机蓝牙：$env",
            )
            return failListen("开监听失败：试了 ${opened.rounds} 轮共 3 种开法都没成。$reason")
        }
        // 让位重开时，系统可能把刚释放、但控制连接还活着的老 SCN 又自动分回来：这个号上手机连不上。
        // 读到通道号且正好是要避开的号时，关掉自动分配的监听，改用别的固定通道直接开（不登记 SDP，
        // 认证通道号由会话经控制连接告诉手机，不依赖 SDP）。
        val firstChannel = RfcommChannel.read(listener)
        val avoid = options.avoidChannel
        // 防御：读不到通道号时 firstChannel 为 0，只有有效避让号才值得重开。
        if (avoid != null && RfcommChannel.isValid(avoid) && firstChannel == avoid && !isListenerClosed()) {
            android.util.Log.w(TAG, "自动分配到仍被存活控制连接占用的通道 $firstChannel（要求避开 $avoid），改固定通道重开")
            RfcommIo.closeQuietly(listener)
            val fixedChannel = RfcommListeners.nextChannelAvoiding(avoid)
            val fixed = RfcommListeners.openOnChannel(
                adapter,
                fixedChannel,
                rounds = rounds,
                cancelled = ::isListenerClosed,
            )
            val fixedSocket = fixed.socket
            if (fixedSocket == null) {
                android.util.Log.w(TAG, "避号固定通道 $fixedChannel 也没开成：${fixed.how}")
                return failListen("开监听失败：避开通道 $avoid 后按固定通道 $fixedChannel 重开仍失败（${fixed.how}）")
            }
            listener = fixedSocket
            opened = RfcommListeners.Attempt(fixed.how, fixedSocket, null, fixed.rounds)
        }
        val keep = synchronized(lock) {
            if (!listenerClosed) server = listener
            !listenerClosed
        }
        if (!keep) return RfcommIo.closeQuietly(listener)
        val channel = RfcommChannel.read(listener)
        if (!isListenerClosed()) events.onListening(channel)

        val client = try {
            listener.accept()
        } catch (e: IOException) {
            if (!isListenerClosed()) events.onListenFailed("等连接时出错：${RfcommIo.describe(e)}")
            return
        }
        val accepted = synchronized(lock) {
            if (!connectionClosed) socket = client
            !connectionClosed
        }
        if (!accepted) return RfcommIo.closeQuietly(client)
        val address = try {
            client.remoteDevice?.address
        } catch (e: RuntimeException) {
            null
        } ?: ""
        RfcommIo.daemon("$threadName-write") { writeLoop(client) }
        if (!isConnectionClosed()) events.onAccepted(address)
        readLoop(client)
    }

    private fun readLoop(client: BluetoothSocket) = RfcommIo.readLoop(
        client,
        isClosed = ::isConnectionClosed,
        onData = { events.onData(it) },
        onPeerClosed = { events.onClosed() },
        onConnectionError = { events.onConnectionError(it) },
    )

    private fun writeLoop(client: BluetoothSocket) =
        RfcommIo.writeLoop(client, writes, isClosed = ::isConnectionClosed) { events.onConnectionError(it) }

    // ---------------------------------------------------------------- 工具

    private fun failListen(message: String) {
        if (!isListenerClosed()) events.onListenFailed(message)
    }

    private fun isListenerClosed() = synchronized(lock) { listenerClosed }

    private fun isConnectionClosed() = synchronized(lock) { connectionClosed }

    private companion object {
        const val TAG = "OpenHC-Rfcomm"
    }
}
