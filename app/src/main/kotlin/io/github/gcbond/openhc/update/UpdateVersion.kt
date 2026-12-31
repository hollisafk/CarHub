package io.github.gcbond.openhc.update

/**
 * 语义版本比较（纯 Kotlin，可脱离安卓在 JVM 单测）：
 * GitHub Release 的 tag 形如 `v1.0.3`，应用内的版本名形如 `1.0.3` 或 `1.0.3-dev`，
 * 统一解析成数字段逐段比较。缺的段补 0，段多且前缀相同时更长的大（1.0.3.1 > 1.0.3）。
 */
internal object UpdateVersion {

    private val RELEASE_TAG = Regex("""^\s*[vV]?(\d+(?:\.\d+){0,3})(?:[-+ ].*)?$""")

    /** 解析出版本号数字段；`v1.0.3`、`1.0.3-dev`、`1.0` 都认，解析不了返回 null。 */
    fun parse(text: String?): List<Int>? {
        if (text.isNullOrBlank()) return null
        val matched = RELEASE_TAG.matchEntire(text.trim()) ?: return null
        val parts = matched.groupValues[1].split('.')
        val out = ArrayList<Int>(parts.size)
        for (part in parts) {
            val value = part.toIntOrNull() ?: return null
            if (value < 0) return null
            out.add(value)
        }
        return out
    }

    /** 逐段比较；a 新于 b 返回正数，相同返回 0，a 旧于 b 返回负数。 */
    fun compare(a: List<Int>, b: List<Int>): Int {
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /** 远端 tag（如 `v1.0.3`）是否比当前版本（如 `1.0.2`、`1.0.2-dev`）新。解析失败按「不新」处理。 */
    fun isNewer(remoteTag: String?, currentVersion: String?): Boolean {
        val remote = parse(remoteTag ?: return false) ?: return false
        val current = parse(currentVersion ?: return false) ?: return false
        return compare(remote, current) > 0
    }
}
