package com.carhub.easyconn

import java.io.InputStream
import java.io.OutputStream

/**
 * CarWith ↔ 亿连(CarbitLink) 明文会话帧编解码。
 *
 * 实测帧格式（2026-12-28 抓包，见 docs/refs/carbit-handshake-capture.log）：
 *
 *   请求 72B: 10 00 00 70 | 48 00 00 00 | 58 00 00 70 | 00 00 00 00 | {"phoneType":"Android","packageName":"com.miui.carlink"}
 *   应答 32B: 11 00 00 70 | 20 00 00 00 | 31 00 00 70 | 00 00 00 00 | {"status":true}\n
 *
 * 头 16 字节（2026-12-28 用 `sdk_communication.j` 反编译核对过）：
 *   [0..3]   帧 ID，小端 int；高字节恒 0x70 魔数，低字节是消息类型（0x10 请求 / 0x11 应答）
 *   [4..7]   整帧长度(含头)，小端 —— 72 / 32 与实际字节数完全吻合
 *   [8..11]  **校验和 = 帧 ID XOR 整帧长度**（小端）。不是序号！
 *            `j.o()` 里就是 `putInt(8, f() ^ e())`，`j.h()` 读帧时校验同一等式，
 *            请求 `0x70000010 ^ 0x48 = 0x70000058` ✅、应答 `0x70000011 ^ 0x20 = 0x70000031` ✅
 *   [12..15] 0x00
 * 载荷：明文 JSON（UTF-8），无加密。
 */
object CarbitProtocol {

    const val TYPE_REQUEST = 0x10
    const val TYPE_RESPONSE = 0x11
    /**
     * 车机→手机 clientInfo 的完整 cmd = 0x00010010（不是 0x70000020！）。
     * 2026-12-28 用 PC 冒充手机在 10922 上抓到真车机原始 1571B 帧，字节：
     *   10 00 01 00 | 23 06 00 00 | 33 06 01 00 | 7e 00 00 00 | {…pretty JSON…}
     * 即 cmd=0x00010010、len=1571、cks=cmd^len=0x00010633、reserve=0x7e。
     */
    const val CMD_CLIENT_INFO = 0x00010010
    /** clientInfo 帧 [12..15] 的固定值（真车机为 0x7e） */
    const val RESERVE_CLIENT_INFO = 0x7e
    /** 旧命名保留：低字节类型 0x10（仅在 0x70 魔数命名空间内使用） */
    const val TYPE_CLIENT_INFO = 0x10
    const val MAGIC = 0x70
    const val HEADER_SIZE = 16
    /** 帧 ID 的高 24 位固定为 0x700000（[3] = 0x70 魔数） */
    private const val ID_PREFIX = 0x70000000

    /** 单帧上限，防御性限制，防止对端乱发包把内存打爆 */
    private const val MAX_FRAME = 8 * 1024 * 1024

    data class Frame(
        val type: Int,
        val seq: Int,
        val raw: ByteArray,
        /** `[8..11]` 是否等于 `帧ID XOR 整帧长度`；false 说明对端头字段与实测样本不一致 */
        val checksumOk: Boolean = true,
    ) {
        val payload: ByteArray get() = raw.copyOfRange(HEADER_SIZE, raw.size)
        val payloadText: String
            get() = String(payload, Charsets.UTF_8).trimEnd('\n', '\r', '\u0000')
        val totalLength: Int get() = raw.size

        override fun equals(other: Any?): Boolean =
            other is Frame && other.type == type && other.seq == seq && other.raw.contentEquals(raw)

        override fun hashCode(): Int = raw.contentHashCode()

        fun hex(): String = raw.joinToString("") { "%02x".format(it) }
    }

    /**
     * 组帧。[seq] 仅用于日志可读性，实际写进 `[8..11]` 的是
     * `帧ID XOR 整帧长度`（与 `j.o()` 一致），所以这里按公式算，不再回抄请求值。
     */
    fun encode(type: Int, seq: Int, payload: String): ByteArray =
        encodeCmd(ID_PREFIX or (type and 0xFF), 0, payload)

    /** 按完整 32 位 cmd + 头部 [12..15] reserve 组帧（0x0001xxxx 命名空间要用这个） */
    fun encodeCmd(cmd: Int, reserve: Int, payload: String): ByteArray =
        encodeCmdBytes(cmd, reserve, payload.toByteArray(Charsets.UTF_8))

    /** 二进制载荷版本：R2A 的 mirror 命令体是两个小端 int，不能当字符串发 */
    fun encodeCmdBytes(cmd: Int, reserve: Int, body: ByteArray): ByteArray {
        val total = HEADER_SIZE + body.size
        val out = ByteArray(total)
        val checksum = cmd xor total
        out[0] = (cmd and 0xFF).toByte()
        out[1] = (cmd shr 8 and 0xFF).toByte()
        out[2] = (cmd shr 16 and 0xFF).toByte()
        out[3] = (cmd shr 24 and 0xFF).toByte()
        out[4] = (total and 0xFF).toByte()
        out[5] = (total shr 8 and 0xFF).toByte()
        out[6] = (total shr 16 and 0xFF).toByte()
        out[7] = (total shr 24 and 0xFF).toByte()
        out[8] = (checksum and 0xFF).toByte()
        out[9] = (checksum shr 8 and 0xFF).toByte()
        out[10] = (checksum shr 16 and 0xFF).toByte()
        out[11] = (checksum shr 24 and 0xFF).toByte()
        out[12] = (reserve and 0xFF).toByte()
        out[13] = (reserve shr 8 and 0xFF).toByte()
        out[14] = (reserve shr 16 and 0xFF).toByte()
        out[15] = (reserve shr 24 and 0xFF).toByte()
        System.arraycopy(body, 0, out, HEADER_SIZE, body.size)
        return out
    }

    /** 握手成功应答：与真车机字节完全一致（32B，seq=0x31） */
    fun statusOk(): ByteArray = encode(TYPE_RESPONSE, 0x31, "{\"status\":true}\n")

    /**
     * 从流里读一整帧。返回 null 表示对端正常关闭；抛异常表示协议错乱。
     * 用 readFully 保证不半包，避免 InputStream 一次只给几个字节时误判。
     */
    fun readFrame(input: InputStream): Frame? {
        val head = ByteArray(HEADER_SIZE)
        if (!readFully(input, head)) return null
        // 0x70 命名空间（探测/应答）与 0x0001xxxx 命名空间（C2P 会话）并存，所以只做长度与校验自洽检查
        val total0 = (head[4].toInt() and 0xFF) or
            ((head[5].toInt() and 0xFF) shl 8) or
            ((head[6].toInt() and 0xFF) shl 16) or
            ((head[7].toInt() and 0xFF) shl 24)
        val cks = readIntLE(head, 0) xor total0
        if (head[3].toInt() and 0xFF != MAGIC && cks != readIntLE(head, 8)) {
            throw IllegalStateException("bad header: " + head.joinToString("") { "%02x".format(it) })
        }
        val total = (head[4].toInt() and 0xFF) or
            ((head[5].toInt() and 0xFF) shl 8) or
            ((head[6].toInt() and 0xFF) shl 16) or
            ((head[7].toInt() and 0xFF) shl 24)
        if (total < HEADER_SIZE || total > MAX_FRAME) {
            throw IllegalStateException("bad length=$total")
        }
        val raw = ByteArray(total)
        System.arraycopy(head, 0, raw, 0, HEADER_SIZE)
        if (total > HEADER_SIZE && !readFully(input, raw, HEADER_SIZE, total - HEADER_SIZE)) {
            throw IllegalStateException("truncated frame, expect=$total")
        }
        return Frame(
            type = head[0].toInt() and 0xFF,
            seq = head[8].toInt() and 0xFF,
            raw = raw,
            checksumOk = checksumOf(raw) == readIntLE(raw, 8),
        )
    }

    fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    /** 校验和 = 帧ID([0..3]) XOR 整帧长度([4..7]) */
    fun checksumOf(raw: ByteArray): Int = readIntLE(raw, 0) xor readIntLE(raw, 4)

    fun writeFrame(output: OutputStream, bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean =
        readFully(input, buf, 0, buf.size)

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, length: Int): Boolean {
        var read = 0
        while (read < length) {
            val n = input.read(buf, offset + read, length - read)
            if (n < 0) {
                if (read == 0) return false
                throw IllegalStateException("stream closed mid-frame")
            }
            read += n
        }
        return true
    }
}
