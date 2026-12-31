package io.github.gcbond.openhc.update

import io.github.gcbond.openhc.BuildConfig

/**
 * 自动更新通道配置：GitHub Releases（hollisafk/CarHub）。
 *
 * 网络策略：部分车机/网络直连 `api.github.com` 会超时，所以检查与下载都是
 * 「直连先试、失败再走 gh-proxy 镜像」两段，镜像只做转发、不改变内容，安全性由下载后的
 * 签名校验（[UpdateVerifier]）兜底。
 */
internal object UpdateConfig {

    const val REPO_OWNER = "hollisafk"
    const val REPO_NAME = "CarHub"

    const val API_LATEST = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"

    /** 镜像前缀：只做原样转发，`gh-proxy.com/<原始地址>`。 */
    const val MIRROR_PREFIX = "https://gh-proxy.com/"

    const val DIRECT_CONNECT_TIMEOUT_MS = 5_000
    const val MIRROR_CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 20_000
    const val MAX_JSON_BYTES = 128 * 1024

    const val DOWNLOAD_CONNECT_TIMEOUT_MS = 10_000
    const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    const val MAX_APK_BYTES = 100L * 1024 * 1024

    /** 进首页自动检查的间隔：24 小时。 */
    const val AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** 检查更新的候选地址：先直连，再镜像。 */
    val apiUrls: List<String> = listOf(API_LATEST, mirror(API_LATEST))

    /** 给 GitHub 直链套镜像；已经是镜像地址时原样返回。 */
    fun mirror(url: String): String = if (url.startsWith(MIRROR_PREFIX)) url else MIRROR_PREFIX + url

    /** 下载候选地址：先直连资产地址，失败再走镜像。 */
    fun downloadUrls(url: String): List<String> = listOf(url, mirror(url)).distinct()

    /** 当前应用包名（debug 包带 .dev 后缀，与正式包不同）。 */
    val packageName: String get() = BuildConfig.APPLICATION_ID

    /** 当前版本名，去掉 debug 的 -dev 后缀。 */
    val currentVersionName: String get() = BuildConfig.VERSION_NAME.substringBefore('-')

    val currentVersionCode: Int get() = BuildConfig.VERSION_CODE
}
