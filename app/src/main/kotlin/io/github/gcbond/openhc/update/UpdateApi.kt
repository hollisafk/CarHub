package io.github.gcbond.openhc.update

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale

/** 一次 GitHub Release 的解析结果。 */
internal class UpdateRelease(
    val tag: String,
    val versionName: String,
    val changelog: String,
    val apkUrl: String,
    val apkSize: Long,
    /** Release 正文里写了的 SHA-256（没有时为空串，此时只靠签名 + 版本校验）。 */
    val sha256: String,
)

internal class UpdateCheckException(val userMessage: String) : Exception(userMessage)

/**
 * 检查 GitHub 上 CarHub 的最新发行版。
 *
 * 直连先试（短超时），失败或超时再走 gh-proxy 镜像；两次都失败才报错，错误文案里带发行页地址，
 * 让用户还能手动下载。JSON 解析用安卓自带的 org.json，不引第三方库。
 */
internal object UpdateApi {

    private val SHA256 = Regex("""SHA-?256[：:\s]*([0-9A-Fa-f]{64})""")

    fun fetchLatest(): UpdateRelease {
        var last: UpdateCheckException? = null
        for (url in UpdateConfig.apiUrls) {
            try {
                return fetchFrom(url)
            } catch (e: UpdateCheckException) {
                last = e
            }
        }
        throw last ?: UpdateCheckException(
            "无法连接更新服务器，请检查网络，或到发行页手动下载：${UpdateConfig.RELEASES_PAGE}",
        )
    }

    private fun fetchFrom(url: String): UpdateRelease {
        val mirrored = url.startsWith(UpdateConfig.MIRROR_PREFIX)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = if (mirrored) UpdateConfig.MIRROR_CONNECT_TIMEOUT_MS else UpdateConfig.DIRECT_CONNECT_TIMEOUT_MS
                readTimeout = UpdateConfig.READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "CarHub-Updater")
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            val body = readLimited(if (code in 200..299) conn.inputStream else conn.errorStream)
            return when {
                code in 200..299 -> parse(body)
                code == 404 -> throw UpdateCheckException(
                    "更新通道暂无发行版，请到发行页手动下载：${UpdateConfig.RELEASES_PAGE}",
                )
                code == 403 || code == 429 -> throw UpdateCheckException(
                    "更新服务繁忙或被限流，请稍后再试；也可到发行页手动下载：${UpdateConfig.RELEASES_PAGE}",
                )
                else -> throw UpdateCheckException("更新服务暂时不可用（HTTP $code），请稍后再试")
            }
        } catch (e: UpdateCheckException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw UpdateCheckException("连接更新服务器超时，请检查网络后重试")
        } catch (e: IOException) {
            throw UpdateCheckException(
                "无法连接更新服务器，请检查网络，或到发行页手动下载：${UpdateConfig.RELEASES_PAGE}",
            )
        } catch (e: Exception) {
            throw UpdateCheckException("检查更新失败，请稍后重试")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readLimited(input: InputStream?): String {
        if (input == null) return ""
        input.use { stream ->
            // 必须先把字节收齐再整体按 UTF-8 解码：按 4096 字节分块各自解码时，
            // 一个三字节汉字正好跨在块边界上会被拆成两个非法字节，界面里就成了乱码。
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (total < UpdateConfig.MAX_JSON_BYTES) {
                val n = stream.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }

    private fun parse(body: String): UpdateRelease {
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw UpdateCheckException("更新服务返回内容异常，请稍后再试")
        }
        if (json.optBoolean("draft", false)) {
            throw UpdateCheckException("最新发行版还是草稿，请稍后再试")
        }
        val tag = json.optString("tag_name", "").trim()
        val parsed = UpdateVersion.parse(tag)
            ?: throw UpdateCheckException(
                "发行信息不完整（版本号无法识别：$tag），请到发行页手动下载：${UpdateConfig.RELEASES_PAGE}",
            )
        val rawBody = json.optString("body", "").trim()
        val changelog = if (rawBody.length > 3000) rawBody.substring(0, 3000) + "\n…" else rawBody

        var apkUrl = ""
        var apkSize = -1L
        var fallbackUrl = ""
        var fallbackSize = -1L
        val assets = json.optJSONArray("assets")
        for (i in 0 until (assets?.length() ?: 0)) {
            val asset = assets?.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            val url = asset.optString("browser_download_url", "")
            if (url.isBlank()) continue
            val size = asset.optLong("size", -1L)
            if (name.startsWith("CarHub", ignoreCase = true) && apkUrl.isEmpty()) {
                apkUrl = url
                apkSize = size
            }
            if (fallbackUrl.isEmpty()) {
                fallbackUrl = url
                fallbackSize = size
            }
        }
        if (apkUrl.isEmpty()) {
            apkUrl = fallbackUrl
            apkSize = fallbackSize
        }
        if (apkUrl.isBlank()) {
            throw UpdateCheckException(
                "发行信息不完整（缺少安装包），请到发行页手动下载：${UpdateConfig.RELEASES_PAGE}",
            )
        }
        val sha256 = SHA256.find(rawBody)?.groupValues?.get(1)?.uppercase(Locale.US) ?: ""
        return UpdateRelease(
            tag = tag,
            versionName = parsed.joinToString("."),
            changelog = changelog,
            apkUrl = apkUrl,
            apkSize = apkSize,
            sha256 = sha256,
        )
    }
}
