package com.lynkco.carlink.diagnostics
import io.github.gcbond.openhc.common.CarHubPrefs

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.lynkco.carlink.carlink.CarLinkManager
import com.lynkco.carlink.config.CarLinkPrefs
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Collects app logs, state snapshots, logcat, dumpsys and SharedPreferences into a single zip
 * that can be pulled from the car head unit / test device for offline analysis.
 */
object DiagnosticExporter {
    private const val TAG = "LynkcoCarLinkDiag"

    data class ExportResult(val path: String?, val error: String?)

    fun export(context: Context, manager: CarLinkManager, prefs: CarLinkPrefs): ExportResult {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "carlink_diag_$stamp.zip"
        val tmp = File(context.cacheDir, name)
        try {
            val snap = runCatching { manager.buildDiagnosticReport() }
                .getOrElse { "buildDiagnosticReport failed: ${it.javaClass.simpleName}: ${it.message}" }
            val wireless = buildWirelessReport(context, manager, prefs)
            BufferedOutputStream(FileOutputStream(tmp)).use { bos ->
                ZipOutputStream(bos).use { zip ->
                    zip.putText("summary.txt", snap)
                    zip.putText("wireless.txt", wireless)
                    zip.putText("app_log.txt", DiagnosticLogger.readAppLog())
                    zip.putText("logcat.txt", runCmd("logcat -d -v threadtime", 9000, 4 * 1024 * 1024))
                    zip.putText("network.txt", buildNetworkReport())
                    zip.putText("prefs.txt", buildPrefsReport(context))
                    zip.putText("threads.txt", buildThreadDump())
                    zip.putText("dumpsys_bluetooth.txt", runCmd("dumpsys bluetooth_manager", 6000, 600 * 1024))
                    zip.putText("dumpsys_wifi.txt", runCmd("dumpsys wifi", 6000, 600 * 1024))
                    zip.putText("dumpsys_connectivity.txt", runCmd("dumpsys connectivity", 6000, 400 * 1024))
                    zip.putText("dumpsys_package.txt", runCmd("dumpsys package com.lynkco.carlink", 5000, 300 * 1024))
                    zip.putText("dumpsys_services.txt", runCmd("dumpsys activity services com.lynkco.carlink", 5000, 200 * 1024))
                }
            }
            val path = saveBundle(context, name, tmp)
            tmp.delete()
            return ExportResult(path, null)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            Log.e(TAG, "diagnostic export failed", t)
            return ExportResult(null, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun ZipOutputStream.putText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun saveBundle(context: Context, name: String, tmp: File): String {
        // 1) Public Downloads on Android 10+ via MediaStore (no storage permission needed)
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LynkcoCarLink")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(tmp).use { input -> input.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    return "Download/LynkcoCarLink/$name"
                }
            } catch (t: Throwable) {
                DiagnosticLogger.warn(TAG, "MediaStore save failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        } else {
            // 2) Legacy public Downloads (Android 9 and below, needs WRITE_EXTERNAL_STORAGE)
            try {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LynkcoCarLink")
                if (!dir.exists()) dir.mkdirs()
                val out = File(dir, name)
                FileInputStream(tmp).use { input -> FileOutputStream(out).use { o -> input.copyTo(o) } }
                return out.absolutePath
            } catch (t: Throwable) {
                DiagnosticLogger.warn(TAG, "public Downloads save failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        // 3) App-specific external files dir (always writable, reachable via USB / adb)
        val fallbackRoot = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val dir = File(fallbackRoot, "LynkcoCarLink")
        if (!dir.exists()) dir.mkdirs()
        val out = File(dir, name)
        FileInputStream(tmp).use { input -> FileOutputStream(out).use { o -> input.copyTo(o) } }
        return out.absolutePath
    }

    private fun buildWirelessReport(
        context: Context,
        manager: CarLinkManager,
        prefs: CarLinkPrefs,
    ): String {
        val environment = runCatching { WirelessDiagnostics.collect(context, prefs) }
            .getOrElse { "wireless environment failed: ${it.javaClass.simpleName}: ${it.message}" }
        val runtime = runCatching { manager.buildWirelessDiagnosticSnapshot() }
            .getOrElse { "wireless runtime failed: ${it.javaClass.simpleName}: ${it.message}" }
        return "$environment\n$runtime"
    }

    private fun buildNetworkReport(): String {
        val sb = StringBuilder()
        sb.append("app=").append("com.lynkco.carlink\n")
        sb.append("model=").append(Build.MANUFACTURER).append("/").append(Build.MODEL).append("\n")
        sb.append("android=").append(Build.VERSION.RELEASE).append(" sdk=").append(Build.VERSION.SDK_INT).append("\n\n")
        sb.append("===== ip addr =====\n").append(runCmd("ip addr", 4000, 200 * 1024)).append("\n")
        sb.append("===== ip route =====\n").append(runCmd("ip route", 4000, 100 * 1024)).append("\n")
        sb.append("===== ip neigh =====\n").append(runCmd("ip neigh", 4000, 100 * 1024)).append("\n")
        sb.append("===== getprop =====\n").append(runCmd("getprop", 5000, 200 * 1024))
        return sb.toString()
    }

    private fun buildPrefsReport(context: Context): String {
        val sb = StringBuilder()
        for (name in listOf("carhub_carlink", "lynkco_carlink_keys")) {
            sb.append("===== SharedPreferences: ").append(name).append(" =====\n")
            try {
                val sp = CarHubPrefs.of(context, name)
                for ((k, v) in sp.all.entries.sortedBy { it.key }) {
                    val lower = k.lowercase(Locale.US)
                    val sensitive = lower.contains("private") || lower.contains("priv") ||
                        lower.contains("pub") || lower.contains("secret") ||
                        lower.contains("token") || lower.contains("key") ||
                        lower.contains("pin") || lower.contains("pass") || lower.contains("psk")
                    val value = if (sensitive) {
                        if (v == null) "null" else "<redacted ${v.toString().length} chars>"
                    } else {
                        v?.toString() ?: "null"
                    }
                    sb.append(k).append(" = ").append(value).append("\n")
                }
            } catch (t: Throwable) {
                sb.append("read failed: ${t.javaClass.simpleName}: ${t.message}\n")
            }
            sb.append("\n")
        }
        return sb.toString()
    }

    private fun buildThreadDump(): String {
        val sb = StringBuilder()
        for ((thread, stack) in Thread.getAllStackTraces()) {
            sb.append("\"${thread.name}\" id=${thread.id} state=${thread.state}\n")
            for (el in stack) sb.append("    at $el\n")
            sb.append("\n")
        }
        return sb.toString()
    }

    private fun runCmd(command: String, timeoutMs: Long, maxBytes: Int): String {
        return try {
            val proc = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            val out = ByteArrayOutputStream()
            var total = 0
            var truncated = false
            try {
                proc.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (out.size() < maxBytes) {
                            val take = minOf(n, maxBytes - out.size())
                            out.write(buf, 0, take)
                            if (take < n) truncated = true
                        } else {
                            truncated = true
                        }
                    }
                }
            } catch (t: Throwable) {
                out.write("\n[stream read error: ${t.javaClass.simpleName}: ${t.message}]\n".toByteArray())
            }
            // Process.waitFor(long, TimeUnit) only exists from API 26; on Android 5.1 it throws
            // NoSuchMethodError, which silently killed every shell section of the export.
            val finished = if (android.os.Build.VERSION.SDK_INT >= 26) {
                proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            } else {
                val waiter = Thread {
                    try {
                        proc.waitFor()
                    } catch (_: Throwable) {
                    }
                }
                waiter.isDaemon = true
                waiter.start()
                waiter.join(timeoutMs)
                !waiter.isAlive
            }
            if (!finished) {
                proc.destroy()
                out.write("\n[command timed out after ${timeoutMs}ms: $command]\n".toByteArray())
            }
            val text = out.toString(Charsets.UTF_8.name())
            if (truncated) "$text\n...[truncated at $maxBytes bytes, total $total bytes]" else text
        } catch (t: Throwable) {
            "[command failed: $command -> ${t.javaClass.simpleName}: ${t.message}]"
        }
    }
}
