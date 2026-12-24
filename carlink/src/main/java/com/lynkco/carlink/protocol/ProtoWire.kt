package com.lynkco.carlink.protocol

import java.io.ByteArrayOutputStream

/**
 * Minimal zero-dependency Proto3 wire encoder/decoder matching ucar.proto field numbers.
 */
object ProtoWire {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LEN = 2
    const val WIRE_FIXED32 = 5

    class Writer {
        private val out = ByteArrayOutputStream()

        fun writeVarintField(fieldNum: Int, value: Long) {
            writeTag(fieldNum, WIRE_VARINT)
            writeRawVarint64(value)
        }

        fun writeInt32(fieldNum: Int, value: Int) {
            if (value != 0) writeVarintField(fieldNum, value.toLong() and 0xFFFFFFFFL)
        }

        fun writeInt32Force(fieldNum: Int, value: Int) {
            writeVarintField(fieldNum, value.toLong() and 0xFFFFFFFFL)
        }

        fun writeBool(fieldNum: Int, value: Boolean) {
            if (value) writeVarintField(fieldNum, 1L)
        }

        fun writeBoolForce(fieldNum: Int, value: Boolean) {
            writeVarintField(fieldNum, if (value) 1L else 0L)
        }

        fun writeDouble(fieldNum: Int, value: Double) {
            if (value == 0.0 || value.isNaN() || value.isInfinite()) return
            writeDoubleForce(fieldNum, value)
        }

        fun writeDoubleForce(fieldNum: Int, value: Double) {
            writeTag(fieldNum, WIRE_FIXED64)
            var bits = java.lang.Double.doubleToRawLongBits(value)
            for (i in 0 until 8) {
                out.write((bits and 0xFFL).toInt())
                bits = bits ushr 8
            }
        }

        fun writeBytes(fieldNum: Int, data: ByteArray) {
            if (data.isEmpty()) return
            writeTag(fieldNum, WIRE_LEN)
            writeRawVarint64(data.size.toLong())
            out.write(data)
        }

        fun writeString(fieldNum: Int, value: String) {
            if (value.isEmpty()) return
            writeBytes(fieldNum, value.toByteArray(Charsets.UTF_8))
        }

        fun writeMessage(fieldNum: Int, nested: ByteArray) {
            writeTag(fieldNum, WIRE_LEN)
            writeRawVarint64(nested.size.toLong())
            out.write(nested)
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeTag(fieldNum: Int, wireType: Int) {
            writeRawVarint64(((fieldNum shl 3) or wireType).toLong())
        }

        private fun writeRawVarint64(v: Long) {
            var x = v
            while (true) {
                if ((x and 0x7FL.inv()) == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x.toInt() and 0x7F) or 0x80))
                x = x ushr 7
            }
        }
    }

    data class Field(val number: Int, val wireType: Int, val varint: Long = 0L, val bytes: ByteArray = ByteArray(0))

    fun readFields(data: ByteArray): List<Field> {
        val list = ArrayList<Field>()
        var pos = 0
        while (pos < data.size) {
            val (tag, next1) = readVarint(data, pos)
            pos = next1
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when (wireType) {
                WIRE_VARINT -> {
                    val (v, next2) = readVarint(data, pos)
                    pos = next2
                    list += Field(fieldNum, wireType, varint = v)
                }
                WIRE_FIXED64 -> {
                    val slice = data.copyOfRange(pos, (pos + 8).coerceAtMost(data.size))
                    pos += 8
                    list += Field(fieldNum, wireType, bytes = slice)
                }
                WIRE_LEN -> {
                    val (len, next2) = readVarint(data, pos)
                    pos = next2
                    if (len < 0L || len > (data.size - pos).toLong()) break
                    val end = pos + len.toInt()
                    val slice = data.copyOfRange(pos, end)
                    pos = end
                    list += Field(fieldNum, wireType, bytes = slice)
                }
                WIRE_FIXED32 -> {
                    val slice = data.copyOfRange(pos, (pos + 4).coerceAtMost(data.size))
                    pos += 4
                    list += Field(fieldNum, wireType, bytes = slice)
                }
                else -> break
            }
        }
        return list
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < data.size && shift < 64) {
            val b = data[pos++].toInt()
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return Pair(result, pos)
    }
}
