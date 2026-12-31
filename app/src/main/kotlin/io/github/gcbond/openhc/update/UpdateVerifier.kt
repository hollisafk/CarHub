package io.github.gcbond.openhc.update

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import io.github.gcbond.openhc.common.CarHubLog
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * 安装前的校验：这是自动更新里最关键的一步。顺序上先做便宜的校验（SHA-256），
 * 再解析 APK 做包名 / 签名 / 版本校验；任何一项不过都删掉下载的文件并拒绝安装。
 *
 * 签名校验比对的是「新 APK 的签名证书」与「当前已安装应用的签名证书」的 SHA-256 集合，
 * 不把证书指纹写死在代码里：同一份 keystore 签出来的包才能覆盖安装，即便 release 被篡改，
 * 攻击者没有同一份私钥也签不出能装上的包。
 */
internal object UpdateVerifier {

    class Result(val ok: Boolean, val message: String)

    private const val TAG = "CarHubUpdate"

    fun verify(context: Context, apk: File, release: UpdateRelease): Result {
        if (!apk.isFile || apk.length() <= 0L) {
            return reject(apk, "安装包文件不可用，请重新下载")
        }
        if (apk.length() > UpdateConfig.MAX_APK_BYTES) {
            return reject(apk, "安装包大小异常，已阻止安装")
        }
        if (release.sha256.isNotBlank()) {
            val actual = sha256Of(apk)
            if (!actual.equals(release.sha256, ignoreCase = true)) {
                CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "更新包 SHA-256 不符：actual=$actual expected=${release.sha256}")
                return reject(apk, "下载校验失败（SHA-256 不符），文件可能损坏或被篡改，请重试")
            }
        }

        @Suppress("DEPRECATION")
        val archive = try {
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
        } catch (e: Exception) {
            null
        } ?: return reject(apk, "无法解析安装包，已阻止安装")

        if (archive.packageName != UpdateConfig.packageName) {
            CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "更新包包名不符：${archive.packageName}")
            return reject(apk, "安装包与本应用不是同一个应用，已阻止安装")
        }

        val archiveSignatures = digestsOf(archive.signatures)
        val installedSignatures = digestsOf(installedSignatures(context))
        if (archiveSignatures.isEmpty() || installedSignatures.isEmpty() || archiveSignatures != installedSignatures) {
            CarHubLog.w(
                CarHubLog.Endpoint.Common,
                TAG,
                "更新包签名与当前应用不一致：archive=${archiveSignatures.size} installed=${installedSignatures.size}",
            )
            return reject(apk, "安装包签名与当前应用不一致（可能来自不同的发布签名），请先卸载旧版再手动安装：${UpdateConfig.RELEASES_PAGE}")
        }

        @Suppress("DEPRECATION")
        val archiveCode = archive.versionCode
        val installedCode = installedVersionCode(context)
        if (archiveCode <= installedCode) {
            CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "安装包版本不高于已安装版本：apk=$archiveCode installed=$installedCode")
            return reject(apk, "安装包版本不高于当前已安装版本（$installedCode），已取消")
        }

        @Suppress("DEPRECATION")
        val archiveName = archive.versionName?.substringBefore('-')?.trim().orEmpty()
        if (archiveName.isNotEmpty() && archiveName != release.versionName) {
            CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "安装包版本名与发布信息不一致：apk=$archiveName release=${release.versionName}")
            return reject(apk, "安装包版本（$archiveName）与发布信息（${release.versionName}）不一致，已阻止安装")
        }

        CarHubLog.i(CarHubLog.Endpoint.Common, TAG, "更新包校验通过：${archive.packageName} v$archiveName ($archiveCode) sha=${sha256Of(apk)}")
        return Result(true, "")
    }

    private fun reject(apk: File, message: String): Result {
        runCatching { apk.delete() }
        return Result(false, message)
    }

    private fun installedVersionCode(context: Context): Int = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode
    } catch (e: Exception) {
        UpdateConfig.currentVersionCode
    }

    @Suppress("DEPRECATION")
    private fun installedSignatures(context: Context): Array<Signature>? = try {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
    } catch (e: Exception) {
        null
    }

    private fun digestsOf(signatures: Array<Signature>?): Set<String> {
        if (signatures == null) return emptySet()
        val out = HashSet<String>(signatures.size)
        for (sig in signatures) {
            out.add(sha256Hex(sig.toByteArray()))
        }
        return out
    }

    fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return hex(digest.digest())
    }

    private fun sha256Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
