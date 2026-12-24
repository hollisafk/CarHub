package com.lynkco.carlink.protocol

/**
 * Standard CRC-16/IBM (reflected poly 0xA001, init 0x0000) used by ICCOA 20-byte MessageHeader.
 */
object Crc16 {
    private val TABLE = IntArray(256) { i ->
        var crc = i
        repeat(8) {
            crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else (crc ushr 1)
        }
        crc
    }

    fun checksum(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Short {
        var crc = 0
        for (i in offset until offset + length) {
            crc = TABLE[(crc xor data[i].toInt()) and 0xFF] xor (crc ushr 8)
        }
        return crc.toShort()
    }
}
