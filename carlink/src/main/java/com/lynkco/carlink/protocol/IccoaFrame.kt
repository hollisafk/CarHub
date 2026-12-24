package com.lynkco.carlink.protocol

import java.io.DataInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

enum class SourceDevice(val value: Int) { CAR(0), PHONE(1) }
enum class DataFormat(val value: Int) { RAW(0), PB3(1) }
enum class MessageType(val value: Int) { SEND(0), REQ(1), RES(2), SEND_SYNC(3) }

enum class CmdCategory(val value: Int) {
    NONE(0),
    CONTROL(1),
    SENSOR(2),
    AUTH(3),
    AUDIO(4),
    VIDEO(5),
    CERT(6),
    ACK(7);

    companion object {
        fun fromValue(v: Int): CmdCategory = values().firstOrNull { it.value == v } ?: NONE
    }
}

/**
 * Exact 20-byte ICCOA wire header:
 *  [0..3]   totalLength (20 + payload.size)
 *  [4..7]   seqId
 *  [8..11]  timestampSec
 *  [12]     flags: bit0=SourceDevice, bit1..2=DataFormat, bit3..4=MessageType
 *  [13]     cmdCategory
 *  [14..15] cmdMethodIndex (ControlIndex / AuthIndex / CertIndex field number)
 *  [16..17] reserved (0)
 *  [18..19] crc16 over bytes [0..17]
 */
data class IccoaFrame(
    val seqId: Int,
    val timestampSec: Int,
    val source: SourceDevice,
    val format: DataFormat,
    val messageType: MessageType,
    val category: CmdCategory,
    val methodIndex: Int,
    val payload: ByteArray,
    val reserved: Short = 0,
) {
    fun encode(): ByteArray {
        val totalLen = HEADER_SIZE + payload.size
        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(totalLen)
        buf.putInt(seqId)
        buf.putInt(timestampSec)
        val flags = (source.value and 0x01) or
            ((format.value and 0x03) shl 1) or
            ((messageType.value and 0x03) shl 3)
        buf.put(flags.toByte())
        buf.put(category.value.toByte())
        buf.putShort(methodIndex.toShort())
        buf.putShort(reserved)
        val raw = buf.array()
        val crc = Crc16.checksum(raw, 0, 18)
        buf.putShort(crc)
        buf.put(payload)
        return raw
    }

    companion object {
        const val HEADER_SIZE = 20
        private val seqGen = AtomicInteger(1)

        fun nextSeqId(): Int = seqGen.getAndIncrement()

        fun createCarPb3(
            category: CmdCategory,
            methodIndex: Int,
            messageType: MessageType,
            payload: ByteArray,
            seqId: Int = nextSeqId(),
        ): IccoaFrame = IccoaFrame(
            seqId = seqId,
            timestampSec = (System.currentTimeMillis() / 1000L).toInt(),
            source = SourceDevice.CAR,
            format = DataFormat.PB3,
            messageType = messageType,
            category = category,
            methodIndex = methodIndex,
            payload = payload,
        )

        fun decode(raw: ByteArray): IccoaFrame {
            require(raw.size >= HEADER_SIZE) { "Frame too short: ${raw.size}" }
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            val totalLen = buf.int
            require(totalLen in HEADER_SIZE..raw.size) { "Invalid totalLen=$totalLen for buf=${raw.size}" }
            val seqId = buf.int
            val ts = buf.int
            val flags = buf.get().toInt() and 0xFF
            val cat = CmdCategory.fromValue(buf.get().toInt() and 0xFF)
            val methodIdx = buf.short.toInt() and 0xFFFF
            val reserved = buf.short
            val crcActual = buf.short
            val crcExpect = Crc16.checksum(raw, 0, 18)
            require(crcActual == crcExpect) {
                "CRC16 mismatch: actual=0x${Integer.toHexString(crcActual.toInt() and 0xFFFF)} expect=0x${Integer.toHexString(crcExpect.toInt() and 0xFFFF)}"
            }
            val payload = ByteArray(totalLen - HEADER_SIZE)
            buf.get(payload)
            val source = if ((flags and 0x01) == SourceDevice.PHONE.value) SourceDevice.PHONE else SourceDevice.CAR
            val format = if (((flags ushr 1) and 0x03) == DataFormat.PB3.value) DataFormat.PB3 else DataFormat.RAW
            val msgType = MessageType.values().firstOrNull { it.value == ((flags ushr 3) and 0x03) } ?: MessageType.SEND
            return IccoaFrame(seqId, ts, source, format, msgType, cat, methodIdx, payload, reserved)
        }

        fun readFromStream(input: DataInputStream): IccoaFrame {
            val header = ByteArray(HEADER_SIZE)
            input.readFully(header)
            val totalLen = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.BIG_ENDIAN).int
            if (totalLen < HEADER_SIZE || totalLen > 16 * 1024 * 1024) {
                throw EOFException("Invalid ICCOA frame totalLen=$totalLen")
            }
            val full = ByteArray(totalLen)
            System.arraycopy(header, 0, full, 0, HEADER_SIZE)
            if (totalLen > HEADER_SIZE) {
                input.readFully(full, HEADER_SIZE, totalLen - HEADER_SIZE)
            }
            return decode(full)
        }
    }
}
