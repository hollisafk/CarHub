package io.github.gcbond.openhc.platform.bluetooth

import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue

/**
 * RFCOMM 客户端与服务端共用的 socket 读写循环、写队列和线程辅助。
 *
 * 两端的写队列与关闭时序一致：关连接时先往队列里放 [CLOSE]，让排着的字节尽量发完（最多等 [FLUSH_LIMIT_MS]），
 * 刚写过就再稍等 [LINGER_MS] 让系统缓冲发出去，然后关 socket。读循环对「对端关闭」的判定也相同：
 * 安卓蓝牙 socket 不一定返回 -1，还可能抛带 [PEER_CLOSED_TEXT] 的 [IOException]。
 */
internal object RfcommIo {
    /** 写队列里的关闭标记。 */
    val CLOSE = Any()

    /** 关连接时等排着的写发完的上限。 */
    const val FLUSH_LIMIT_MS = 1_500L

    /** 刚写完就关时多等这么久。 */
    const val LINGER_MS = 200L

    /** RFCOMM 一帧通常不到 1 KB，读缓冲给足。 */
    const val READ_BUFFER_BYTES = 4096

    const val PEER_CLOSED_TEXT = "read return: -1"

    fun daemon(name: String, body: () -> Unit) {
        val t = Thread(body, name)
        t.isDaemon = true
        t.start()
    }

    fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun closeQuietly(closeable: Closeable) {
        try {
            closeable.close()
        } catch (e: IOException) {
            // 关闭时的错误没有意义。
        }
    }

    fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")

    fun readLoop(
        client: BluetoothSocket,
        isClosed: () -> Boolean,
        onData: (ByteArray) -> Unit,
        onPeerClosed: () -> Unit,
        onConnectionError: (String) -> Unit,
    ) {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        try {
            val input = client.inputStream
            while (true) {
                val n = input.read(buffer)
                if (n < 0) {
                    if (!isClosed()) onPeerClosed()
                    return
                }
                if (n > 0 && !isClosed()) onData(buffer.copyOf(n))
            }
        } catch (e: IOException) {
            if (isClosed()) return
            if (e.message?.contains(PEER_CLOSED_TEXT) == true) onPeerClosed()
            else onConnectionError("读失败：${describe(e)}")
        }
    }

    fun writeLoop(
        client: BluetoothSocket,
        writes: LinkedBlockingQueue<Any>,
        isClosed: () -> Boolean,
        onConnectionError: (String) -> Unit,
    ) {
        var lastWriteAt = 0L
        try {
            val output = client.outputStream
            while (true) {
                val item = writes.take()
                if (item === CLOSE) break
                output.write(item as ByteArray)
                output.flush()
                lastWriteAt = SystemClock.elapsedRealtime()
            }
            // 关闭前刚写过：稍等一下，免得最后一帧还在系统缓冲里就随连接一起被丢掉。
            val sinceWrite = SystemClock.elapsedRealtime() - lastWriteAt
            if (lastWriteAt != 0L && sinceWrite < LINGER_MS) sleepQuietly(LINGER_MS - sinceWrite)
        } catch (e: IOException) {
            if (!isClosed()) onConnectionError("写失败：${describe(e)}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        closeQuietly(client)
    }
}
