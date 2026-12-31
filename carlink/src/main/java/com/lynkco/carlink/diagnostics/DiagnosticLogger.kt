package com.lynkco.carlink.diagnostics

import android.content.Context
import android.os.Build
import android.util.Log
import com.lynkco.carlink.BuildConfig
import io.github.gcbond.openhc.common.CarHubLog
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Persistent rotating diagnostic log for field debugging of BLE / Wi-Fi / ICCOA pairing failures.
 * Lives in filesDir/diagnostics/app.log and is included in the exported diagnostic bundle.
 */
object DiagnosticLogger {
    private const val TAG = "LynkcoCarLinkDiag"
    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L

    @Volatile
    private var initialized = false
    private var appContext: Context? = null
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val writeQueue = ArrayBlockingQueue<String>(512)
    @Volatile
    private var writerStarted = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            appContext = context.applicationContext
            initialized = true
            try {
                logDir().mkdirs()
            } catch (_: Throwable) {
            }
            startWriterThreadLocked()
            installUncaughtHandler()
        }
        persist(
            "I",
            TAG,
            "===== app start version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) " +
                "device=${Build.MANUFACTURER}/${Build.MODEL} android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} =====",
        )
    }

    private fun startWriterThreadLocked() {
        if (writerStarted) return
        writerStarted = true
        Thread({
            var bos: BufferedOutputStream? = null
            var curLen = 0L
            var pendingFlush = 0
            while (true) {
                try {
                    val first = writeQueue.poll(1000L, TimeUnit.MILLISECONDS)
                    if (first == null) {
                        if (pendingFlush > 0) {
                            bos?.flush()
                            pendingFlush = 0
                        }
                        continue
                    }
                    val dir = logDir()
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, "app.log")
                    if (bos == null) {
                        curLen = if (file.exists()) file.length() else 0L
                        bos = BufferedOutputStream(FileOutputStream(file, true), 16 * 1024)
                    }
                    var line: String? = first
                    while (line != null) {
                        val bytes = line.toByteArray(Charsets.UTF_8)
                        if (curLen + bytes.size > MAX_FILE_BYTES) {
                            try { bos?.flush(); bos?.close() } catch (_: Throwable) {}
                            bos = null
                            val old = File(dir, "app.log.1")
                            if (old.exists()) old.delete()
                            file.renameTo(old)
                            curLen = 0L
                            bos = BufferedOutputStream(FileOutputStream(file, true), 16 * 1024)
                        }
                        bos?.write(bytes)
                        curLen += bytes.size
                        pendingFlush++
                        line = writeQueue.poll()
                    }
                    if (pendingFlush >= 16) {
                        bos?.flush()
                        pendingFlush = 0
                    }
                } catch (_: Throwable) {
                    try { bos?.close() } catch (_: Throwable) {}
                    bos = null
                    pendingFlush = 0
                }
            }
        }, "CarLinkDiagWriter").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    fun log(tag: String, msg: String) {
        if (!CarHubLog.enabled) return
        CarHubLog.i(CarHubLog.Endpoint.CarLink, tag, msg)
        persist("I", tag, msg)
    }

    fun warn(tag: String, msg: String) {
        if (!CarHubLog.enabled) return
        CarHubLog.w(CarHubLog.Endpoint.CarLink, tag, msg)
        persist("W", tag, msg)
    }

    fun error(tag: String, msg: String, t: Throwable? = null) {
        if (!CarHubLog.enabled) return
        CarHubLog.e(CarHubLog.Endpoint.CarLink, tag, msg, t)
        persist("E", tag, msg + (t?.let { "\n" + Log.getStackTraceString(it) } ?: ""))
    }

    fun persist(level: String, tag: String, msg: String) {
        if (!initialized) return
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        // Non-blocking enqueue: NEVER stall Main UI thread or MediaCodec/UDP threads on eMMC disk I/O
        writeQueue.offer("$ts $level/$tag: $msg\n")
    }

    fun logDir(): File {
        val ctx = appContext ?: return File("/data/local/tmp")
        return File(ctx.filesDir, "diagnostics")
    }

    fun readAppLog(maxBytes: Int = 4 * 1024 * 1024): String {
        return try {
            val dir = logDir()
            val sb = StringBuilder()
            val old = File(dir, "app.log.1")
            if (old.exists()) sb.append(old.readText())
            val cur = File(dir, "app.log")
            if (cur.exists()) sb.append(cur.readText())
            val crash = File(dir, "crash.log")
            if (crash.exists()) {
                sb.append("\n===== CRASH LOG =====\n")
                sb.append(crash.readText())
            }
            val text = sb.toString()
            if (text.length > maxBytes) {
                "...(truncated head)..." + text.takeLast(maxBytes)
            } else {
                text
            }
        } catch (t: Throwable) {
            "failed to read app log: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun installUncaughtHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val text = "Uncaught exception in thread ${thread.name}:\n" +
                    Log.getStackTraceString(throwable)
                synchronized(lock) {
                    val dir = logDir()
                    if (!dir.exists()) dir.mkdirs()
                    File(dir, "crash.log").writeText(
                        "${timeFmt.format(Date())}\n$text\n",
                        Charsets.UTF_8,
                    )
                }
                persist("E", "CRASH", text)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
