package com.shilapi.xcertplay.network
import io.github.gcbond.openhc.common.CarHubPrefs

import android.content.Context

object ConfirmedChannelMemory {
    private const val PREFS = "diplay_confirmed_channel"
    private const val KEY_CAR = "car_channel"
    private const val KEY_RELAY = "relay_channel"

    const val ROLE_CAR = "car"
    const val ROLE_RELAY = "relay"

    fun recall(context: Context, role: String): Int =
        CarHubPrefs.of(context.applicationContext, PREFS)
            .getInt(if (role == ROLE_RELAY) KEY_RELAY else KEY_CAR, 0)
            .takeIf { it in 1..177 } ?: 0

    fun remember(context: Context, role: String, channel: Int) {
        if (channel !in 1..177) return
        CarHubPrefs.of(context.applicationContext, PREFS)
            .edit()
            .putInt(if (role == ROLE_RELAY) KEY_RELAY else KEY_CAR, channel)
            .apply()
    }
}
