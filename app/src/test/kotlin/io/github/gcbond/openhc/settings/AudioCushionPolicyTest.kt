package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 「无线抗卡顿缓冲」的设置口径：自动档怎么取值、档位表是否覆盖用户能选的每个值。 */
class AudioCushionPolicyTest {

    @Test
    fun autoCushionFollowsBandAndExternalDongle() {
        // 5GHz 且没插外置蓝牙：信道宽、扫描基本不落投屏信道，300ms 够。
        assertEquals(300, AudioPreferences.autoCushion(fiveGigahertz = true, externalBluetooth = false))
        // 2.4G 单频 + 外置蓝牙（本项目实车组合）：必须垫 600ms。
        assertEquals(600, AudioPreferences.autoCushion(fiveGigahertz = false, externalBluetooth = true))
        assertEquals(600, AudioPreferences.autoCushion(fiveGigahertz = false, externalBluetooth = false))
        assertEquals(600, AudioPreferences.autoCushion(fiveGigahertz = true, externalBluetooth = true))
    }

    @Test
    fun choicesCoverAutoOffAndTheThreeConcreteValues() {
        assertEquals(listOf(-1, 0, 300, 600, 1000), AudioPreferences.CUSHION_CHOICES)
        assertTrue(AudioPreferences.CUSHION_AUTO in AudioPreferences.CUSHION_CHOICES, "自动档必须在档位表里")
    }
}
