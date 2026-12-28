package com.lynkco.carlink.protocol

import io.github.gcbond.openhc.platform.usbbt.AttStatus
import io.github.gcbond.openhc.platform.usbbt.GattCharSpec
import io.github.gcbond.openhc.platform.usbbt.GattProfile
import io.github.gcbond.openhc.platform.usbbt.GattReply
import io.github.gcbond.openhc.platform.usbbt.GattServiceSpec
import java.util.UUID

/**
 * CarLink 的 UnionShare GATT 服务端（ICCOA）：挂在 [io.github.gcbond.openhc.platform.usbbt.AttServer] 上，
 * 语义与系统蓝牙那条路（[BleDiscoveryServer]）逐条对齐：
 *
 * - `2abcc850-…-9101` Client Info：手机写（可能用 prepare/execute 分段长写）→ 攒齐后回调上层
 * - `2abcc850-…-9102` Server Connection Info：手机读，值由 [payloadProvider] 现算（Wi-Fi 信息 + 配对码）
 * - CCCD 初值关，手机开了通知之后由上层主动推（[io.github.gcbond.openhc.platform.usbbt.AttServer.notify]）
 *
 * 与系统栈那版的差别只有一处：这里没有 `BluetoothGattDescriptor`，CCCD 由 ATT 引擎自己管。
 */
class CarlinkGattProfile(
    override val deviceName: String,
    private val payloadProvider: () -> ByteArray,
    private val onClientInfo: (peer: String, text: String) -> Unit,
    private val onLog: (String) -> Unit,
) : GattProfile {

    /** 每个对端攒的分段写。 */
    private val writeCache = HashMap<String, java.io.ByteArrayOutputStream>()

    @Volatile
    var lastPhoneManufacturer: String = ""
        private set

    @Volatile
    var lastPhoneModel: String = ""
        private set

    /** 上一次 ClientInfo 里的「重连用 000000」标记。 */
    @Volatile
    var lastReconnectZeroPin: Boolean = false
        private set

    override val services: List<GattServiceSpec> = listOf(
        GattServiceSpec(
            SHARE_SERVICE_UUID,
            listOf(
                GattCharSpec(
                    CLIENT_INFO_CHAR_UUID,
                    PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE,
                    readable = false,
                    writable = true,
                ),
                GattCharSpec(
                    SERVER_CONN_INFO_CHAR_UUID,
                    PROPERTY_READ or PROPERTY_NOTIFY or PROPERTY_INDICATE,
                    readable = true,
                    writable = false,
                    clientConfig = NOTIFICATIONS_DISABLED,
                ),
            ),
        ),
    )

    override fun onRead(peer: String, characteristic: UUID, offset: Int): GattReply {
        if (characteristic != SERVER_CONN_INFO_CHAR_UUID) {
            return GattReply(AttStatus.READ_NOT_PERMITTED)
        }
        val payload = payloadProvider()
        if (offset > payload.size) return GattReply(AttStatus.INVALID_OFFSET)
        onLog("BLE dongle 读 ServerConnectionInfo offset=$offset ${payload.size - offset}B/${payload.size}B")
        return GattReply.ok(payload.copyOfRange(offset, payload.size))
    }

    override fun onWrite(peer: String, characteristic: UUID, prepared: Boolean, offset: Int, value: ByteArray): GattReply {
        if (characteristic != CLIENT_INFO_CHAR_UUID) return GattReply(AttStatus.WRITE_NOT_PERMITTED)
        if (!prepared) {
            if (offset != 0) return GattReply(AttStatus.INVALID_OFFSET)
            handleComplete(peer, value)
            return GattReply.ok()
        }
        synchronized(writeCache) {
            val buf = writeCache.getOrPut(peer) { java.io.ByteArrayOutputStream() }
            if (offset == 0) buf.reset()
            if (offset != buf.size()) return GattReply(AttStatus.INVALID_OFFSET)
            buf.write(value, 0, value.size)
            onLog("BLE dongle ClientInfo 分段（+${value.size}B, offset=$offset, 累计 ${buf.size()}B）来自 $peer")
        }
        return GattReply.ok()
    }

    override fun onExecuteWrite(peer: String, execute: Boolean) {
        val full = synchronized(writeCache) { writeCache.remove(peer)?.toByteArray() }
        if (execute && full != null) handleComplete(peer, full)
    }

    override fun onDisconnected(peer: String) {
        synchronized(writeCache) { writeCache.remove(peer) }
    }

    /** 谁的 ClientInfo 齐了：解析厂商/机型/重连标记，再交给上层。 */
    private fun handleComplete(peer: String, data: ByteArray) {
        val text = data.toString(Charsets.UTF_8)
        lastReconnectZeroPin = text.contains("\"pinCodeOrAuthentication\":\"000000\"")
        try {
            val j = org.json.JSONObject(text)
            lastPhoneManufacturer = j.optString("manufactures").ifBlank { j.optString("manufacturer") }
            lastPhoneModel = j.optString("model").ifBlank { j.optString("name") }
        } catch (t: Throwable) {
            onLog("BLE dongle ClientInfo JSON 解析失败：${t.javaClass.simpleName}: ${t.message}")
        }
        onLog(
            "BLE dongle ClientInfo 完整（${data.size}B, mfg=$lastPhoneManufacturer, model=$lastPhoneModel, " +
                "reconnectZero=$lastReconnectZeroPin）来自 $peer: ${text.take(512)}"
        )
        onClientInfo(peer, text)
    }

    companion object {
        val SHARE_SERVICE_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789100")
        val CLIENT_INFO_CHAR_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789101")
        val SERVER_CONN_INFO_CHAR_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789102")

        private const val PROPERTY_READ = 0x02
        private const val PROPERTY_WRITE_NO_RESPONSE = 0x04
        private const val PROPERTY_WRITE = 0x08
        private const val PROPERTY_NOTIFY = 0x10
        private const val PROPERTY_INDICATE = 0x20

        private val NOTIFICATIONS_DISABLED = byteArrayOf(0x00, 0x00)
    }
}
