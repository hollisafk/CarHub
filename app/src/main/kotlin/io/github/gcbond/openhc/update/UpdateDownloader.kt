package io.github.gcbond.openhc.update

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 下载安装包。先写 `.part` 再改名成正式文件，中途失败不会留下半截 APK 被误装。
 *
 * 直连 GitHub 资产地址失败（超时 / 非 2xx / 断流）会自动换 gh-proxy 镜像再下一次；
 * 全部失败时返回可读的错误文案，并附发行页地址让人手动下载。
 */
internal object UpdateDownloader {

    class Result(val file: File?, val message: String)

    /**
     * 下载到 [dest]。[expectedSize] 来自 Release 里的资产大小（-1 表示未知）。
     * [onProgress] 在后台线程回调百分比 0–100（按百分级节流）；总长未知时回调 -1 表示「在下载」。
     */
    fun download(url: String, dest: File, expectedSize: Long, onProgress: (Int) -> Unit): Result {
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        var lastError = "下载失败"
        for (candidate in UpdateConfig.downloadUrls(url)) {
            try {
                val written = fetchTo(candidate, part, expectedSize, onProgress)
                if (written <= 0L) {
                    lastError = "下载到的安装包为空"
                    part.delete()
                    continue
                }
                if (written > UpdateConfig.MAX_APK_BYTES) {
                    lastError = "安装包大小异常，已终止下载"
                    part.delete()
                    continue
                }
                if (dest.exists()) dest.delete()
                if (!part.renameTo(dest)) {
                    lastError = "保存安装包失败"
                    part.delete()
                    continue
                }
                return Result(dest, "")
            } catch (e: IOException) {
                lastError = "下载中断（${e.message ?: e.javaClass.simpleName}）"
                part.delete()
            } catch (e: Exception) {
                lastError = "下载失败（${e.message ?: e.javaClass.simpleName}）"
                part.delete()
            }
        }
        return Result(null, "$lastError；可到发行页手动下载：${UpdateConfig.RELEASES_PAGE}")
    }

    private fun fetchTo(url: String, part: File, expectedSize: Long, onProgress: (Int) -> Unit): Long {
        val mirrored = url.startsWith(UpdateConfig.MIRROR_PREFIX)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = if (mirrored) {
                    UpdateConfig.MIRROR_CONNECT_TIMEOUT_MS
                } else {
                    UpdateConfig.DOWNLOAD_CONNECT_TIMEOUT_MS
                }
                readTimeout = UpdateConfig.DOWNLOAD_READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "CarHub-Updater")
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val contentLength = conn.contentLength.toLong()
            val total = if (contentLength > 0) contentLength else expectedSize
            var written = 0L
            var lastPercent = -1
            var lastNotifyAt = 0L
            FileOutputStream(part).use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        written += n
                        if (written > UpdateConfig.MAX_APK_BYTES) {
                            throw IOException("安装包超过大小上限")
                        }
                        if (total > 0) {
                            val percent = ((written * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        } else {
                            val now = System.currentTimeMillis()
                            if (now - lastNotifyAt >= 300) {
                                lastNotifyAt = now
                                onProgress(-1)
                            }
                        }
                    }
                }
            }
            if (total > 0 && written != total) {
                throw IOException("下载不完整（$written/$total 字节）")
            }
            if (total > 0) onProgress(100)
            return written
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
