package com.lynkco.carlink.protocol

import io.github.gcbond.openhc.platform.usbbt.AttServer
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * CarLink 的 128 位 UnionShare 服务在裸 ATT 引擎上的行为：
 * 服务发现字节、特征声明宽度、ClientInfo 分段写、ServerConnInfo 读、CCCD + 通知。
 *
 * 这些是手机（CarWith 4.x）真的会走的路径，出错就是「扫不到 / 连上不回信息」。
 */
class CarlinkGattProfileTest {

    private class Harness {
        val sent = ArrayList<ByteArray>()
        val clientInfos = ArrayList<Pair<String, String>>()
        var payload: ByteArray = "{\"ssid\":\"CarLink\",\"psk\":\"12345678\"}".toByteArray()
        val profile = CarlinkGattProfile(
            deviceName = "Lynk&Co 820A",
            payloadProvider = { payload },
            onClientInfo = { peer, text -> clientInfos += peer to text },
            onLog = { },
        )
        val server = AttServer(profile, { }).apply {
            sender = { _, pdu -> sent += pdu }
            onConnected(0x20, "AA:BB:CC:DD:EE:FF")
        }

        fun request(pdu: ByteArray): ByteArray? {
            val wrapped = ByteArray(4 + pdu.size)
            wrapped[0] = (pdu.size and 0xFF).toByte()
            wrapped[1] = ((pdu.size ushr 8) and 0xFF).toByte()
            wrapped[2] = 0x04
            wrapped[3] = 0x00
            pdu.copyInto(wrapped, 4)
            server.onAcl(0x20, wrapped)
            return sent.lastOrNull()
        }

        fun hex(data: ByteArray): String = data.joinToString(" ") { String.format("%02X", it) }
    }

    private fun op(op: Int, vararg args: Int): ByteArray {
        val out = ByteArray(1 + args.size)
        out[0] = op.toByte()
        args.forEachIndexed { i, v -> out[i + 1] = v.toByte() }
        return out
    }

    private fun le16(vararg values: Int): ByteArray {
        val out = ByteArray(values.size * 2)
        values.forEachIndexed { i, v ->
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun serviceDiscoveryReturns128BitServiceWithEndHandle() {
        val h = Harness()
        val rsp = h.request(op(0x10) + le16(0x0001, 0xFFFF, 0x2800))!!
        assertEquals(0x11, rsp[0].toInt() and 0xFF)
        // 本表前两个服务是 GAP/GATT（16 位），第三个才是 128 位的 UnionShare → 响应按第一种宽度回 6 字节/项
        assertEquals(6, rsp[1].toInt())
        assertTrue("缺 GAP 服务：${h.hex(rsp)}", h.hex(rsp).contains("00 18"))
    }

    @Test
    fun unionShareServiceIsDiscoverableAs128Bit() {
        val h = Harness()
        // 从 UnionShare 服务的句柄开始问，第一项就是它 → 响应走 128 位格式（18 字节/项）
        val rsp = h.request(op(0x10) + le16(0x0005, 0xFFFF, 0x2800))!!
        assertEquals(0x11, rsp[0].toInt() and 0xFF)
        assertEquals(20, rsp[1].toInt())
        val text = h.hex(rsp)
        assertTrue("UnionShare UUID 不对：$text", text.contains("00 91 78 56 34 12 84 BA 8A 4F 35 99 50 C8 BC 2A"))
    }

    @Test
    fun characteristicDeclarationUses21ByteItems() {
        val h = Harness()
        // Read By Type 0x2803，范围覆盖 UnionShare 服务
        val rsp = h.request(op(0x08) + le16(0x0005, 0x00FF, 0x2803))!!
        assertEquals(0x09, rsp[0].toInt() and 0xFF)
        // 128 位特征：句柄 2 + 属性 1 + 值句柄 2 + UUID 16 = 21
        assertEquals(21, rsp[1].toInt())
        val text = h.hex(rsp)
        assertTrue("ClientInfo 特征 UUID 不对：$text", text.contains("01 91 78 56 34 12 84 BA 8A 4F 35 99 50 C8 BC 2A"))
    }

    @Test
    fun readServerConnInfoReturnsWifiPayload() {
        val h = Harness()
        // 句柄 8 = ServerConnectionInfo 的值（1 GAP 服务、2 声明、3 名称、4 GATT 服务、5 服务、6 声明、7 值、8 声明、9 值）
        val rsp = h.request(op(0x0A) + le16(0x0009))!!
        assertEquals(0x0B, rsp[0].toInt() and 0xFF)
        assertEquals(String(h.payload), String(rsp.copyOfRange(1, rsp.size)))
    }

    @Test
    fun plainWriteDeliversClientInfo() {
        val h = Harness()
        val json = "{\"manufactures\":\"Xiaomi\",\"model\":\"MIX 4\",\"pinCodeOrAuthentication\":\"123456\"}"
        val rsp = h.request(op(0x12) + le16(0x0007) + json.toByteArray())!!
        assertEquals(0x13, rsp[0].toInt() and 0xFF)
        assertEquals(1, h.clientInfos.size)
        assertEquals(json, h.clientInfos[0].second)
    }

    @Test
    fun preparedWriteIsReassembledOnExecute() {
        val h = Harness()
        val part1 = "{\"manufactures\":\"Xiaomi\",".toByteArray()
        val part2 = "\"model\":\"MIX 4\"}".toByteArray()
        h.request(op(0x16) + le16(0x0007, 0x0000) + part1)
        h.request(op(0x16) + le16(0x0007, part1.size) + part2)
        assertEquals("分段写没执行前不该上报", 0, h.clientInfos.size)
        h.request(op(0x18, 0x01))
        assertEquals(1, h.clientInfos.size)
        assertEquals(String(part1) + String(part2), h.clientInfos[0].second)
    }

    @Test
    fun cccdOffMeansNoNotification() {
        val h = Harness()
        val value = byteArrayOf(0x11, 0x22)
        assertTrue(!h.server.notify("AA:BB:CC:DD:EE:FF", CarlinkGattProfile.SERVER_CONN_INFO_CHAR_UUID, value))
    }

    @Test
    fun notifyAfterCccdEnabledPushesCharacteristic() {
        val h = Harness()
        // 开通知：CCCD 句柄 0x000A
        h.request(op(0x12) + le16(0x000A) + byteArrayOf(0x01, 0x00))
        val value = byteArrayOf(0x11, 0x22)
        assertTrue(h.server.notify("AA:BB:CC:DD:EE:FF", CarlinkGattProfile.SERVER_CONN_INFO_CHAR_UUID, value))
        val last = h.sent.last()
        assertEquals(0x1B, last[0].toInt() and 0xFF)
        assertEquals(0x0009, (last[1].toInt() and 0xFF) or ((last[2].toInt() and 0xFF) shl 8))
        assertEquals(value.toList(), last.copyOfRange(3, last.size).toList())
    }

    @Test
    fun advertisingBytesMatchSystemStackLayout() {
        val payload = ByteArray(16) { it.toByte() }
        val adv = DongleBleDiscovery.advertisingData(payload)
        assertEquals("02 01 06 03 03 FB FC 13 16 01 00 00", adv.copyOfRange(0, 12).joinToString(" ") { String.format("%02X", it) })
        assertEquals(27, adv.size)
        val scan = DongleBleDiscovery.scanResponseData(ByteArray(17) { it.toByte() })
        assertEquals("14 16 02 00", scan.copyOfRange(0, 4).joinToString(" ") { String.format("%02X", it) })
        assertEquals(21, scan.size)
    }
}
