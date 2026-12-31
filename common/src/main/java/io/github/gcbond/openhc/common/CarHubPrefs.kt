package io.github.gcbond.openhc.common

import android.content.Context
import android.content.SharedPreferences

/**
 * 四端统一的偏好访问入口：把原先 35 个分散的 SharedPreferences 文件按端收敛到少数几个，
 * 首次访问时做一次性、幂等、不覆盖的数据迁移，旧文件保留作备份，绝不丢用户设置与配对凭据。
 *
 * 刻意保留独立的文件（不合并）：CarPlay 的 identity / pairings / wired_pairing 三份文件
 * 共用 device_cert、host_id、wifi_mac 等同名 key，合并会互相覆盖；CarLink 的 keys 也单独留着。
 */
object CarHubPrefs {

    const val COMMON = "carhub_common"
    const val HICAR = "carhub_hicar"
    const val CARPLAY = "carhub_carplay"
    const val CARLINK = "carhub_carlink"
    const val EASYCONN = "carhub_easyconn"

    private val TARGETS = mapOf(
        // 公共
        "brand_theme" to COMMON,
        "brand_bluetooth" to COMMON,
        // HiCar
        "openhc-audio" to HICAR,
        "openhc-boot" to HICAR,
        "openhc-clarity" to HICAR,
        "openhc-le-pairing" to HICAR,
        "openhc-media-keys" to HICAR,
        "openhc-relay" to HICAR,
        "openhc-settings" to HICAR,
        "openhc-video" to HICAR,
        "openhc-wired-network" to HICAR,
        "openhc-wireless" to HICAR,
        "openhc-wireless-network" to HICAR,
        "openhc_usbbt_linkkeys" to HICAR,
        "debug_mic_profile" to HICAR,
        // CarPlay（凭据三件套保留独立）
        "diplay_byd_outputs" to CARPLAY,
        "diplay_confirmed_channel" to CARPLAY,
        "diplay_device" to CARPLAY,
        "diplay_diag" to CARPLAY,
        "diplay_lite" to CARPLAY,
        "diplay_lite_ui" to CARPLAY,
        "steering_profiles" to CARPLAY,
        "byd_standalone_hud" to CARPLAY,
        "carplay_wifi_p2p" to CARPLAY,
        "carplay_wifi_p2p_success" to CARPLAY,
        "hud_starter" to CARPLAY,
        "usbbt_pairing" to CARPLAY,
        // CarLink（keys 凭据保留独立）
        "lynkco_carlink_boot_de" to CARLINK,
        "lynkco_carlink_prefs" to CARLINK,
        // 亿连
        "easyconn_p2p" to EASYCONN,
        "easyconn_ui" to EASYCONN,
    )

    private val lock = Any()
    private val migrated = HashSet<String>()

    /** 取偏好对象；[legacy] 为各模块原有的文件名，未列入映射的凭据文件原样返回。 */
    fun of(context: Context, legacy: String): SharedPreferences {
        val app = context.applicationContext ?: context
        val target = TARGETS[legacy]
        if (target == null || target == legacy) {
            return app.getSharedPreferences(legacy, Context.MODE_PRIVATE)
        }
        synchronized(lock) {
            if (migrated.add(legacy)) {
                val old = app.getSharedPreferences(legacy, Context.MODE_PRIVATE)
                val dst = app.getSharedPreferences(target, Context.MODE_PRIVATE)
                migrate(old, dst)
            }
        }
        return app.getSharedPreferences(target, Context.MODE_PRIVATE)
    }

    /** 首次迁移：只补目标里还没有的 key；不覆盖、不删旧文件，重复执行也安全。 */
    private fun migrate(old: SharedPreferences, dst: SharedPreferences) {
        val entries = old.all
        if (entries.isEmpty()) return
        val already = dst.all
        val editor = dst.edit()
        var changed = false
        for ((key, value) in entries) {
            if (already.containsKey(key)) continue
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> continue
            }
            changed = true
        }
        if (changed) editor.apply()
    }
}
