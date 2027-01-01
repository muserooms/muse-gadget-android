package io.github.muserooms.muse.protocol

import java.io.ByteArrayOutputStream

class ProtoException(message: String) : IllegalArgumentException(message)

object NoiseProto {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    private const val MAX_FIELD_NUMBER = (1 shl 29) - 1

    private fun validFieldNumber(fieldNumber: Int): Boolean =
        fieldNumber in 1..MAX_FIELD_NUMBER && fieldNumber !in 19000..19999

    fun encodeVarint(unsignedValue: Long): ByteArray {
        val out = ByteArrayOutputStream(10)
        var v = unsignedValue
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v != 0L) {
                out.write(b or 0x80)
            } else {
                out.write(b)
                return out.toByteArray()
            }
        }
    }

    fun encodeKey(fieldNumber: Int, wireType: Int): ByteArray {
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number: $fieldNumber")
        if (wireType !in intArrayOf(WIRE_VARINT, WIRE_FIXED64, WIRE_DELIMITED, WIRE_FIXED32)) {
            throw ProtoException("Invalid wire type: $wireType")
        }
        return encodeVarint(((fieldNumber.toLong() shl 3) or wireType.toLong()))
    }

    fun varintField(fieldNumber: Int, unsignedValue: Long): ByteArray =
        encodeKey(fieldNumber, WIRE_VARINT) + encodeVarint(unsignedValue)

    fun int64Field(fieldNumber: Int, value: Long): ByteArray = varintField(fieldNumber, value)

    fun int32Field(fieldNumber: Int, value: Int): ByteArray = varintField(fieldNumber, value.toLong())

    fun uint32Field(fieldNumber: Int, value: Long): ByteArray {
        if (value < 0L || value > 0xFFFFFFFFL) throw ProtoException("uint32 out of range")
        return varintField(fieldNumber, value)
    }

    fun boolField(fieldNumber: Int, value: Boolean): ByteArray =
        varintField(fieldNumber, if (value) 1L else 0L)

    fun delimitedField(fieldNumber: Int, payload: ByteArray): ByteArray =
        encodeKey(fieldNumber, WIRE_DELIMITED) + encodeVarint(payload.size.toLong()) + payload

    fun stringField(fieldNumber: Int, value: String): ByteArray =
        delimitedField(fieldNumber, value.toByteArray(Charsets.UTF_8))

    fun bytesField(fieldNumber: Int, value: ByteArray): ByteArray =
        delimitedField(fieldNumber, value)

    fun readVarint(data: ByteArray, startOffset: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var offset = startOffset
        for (i in 0 until 10) {
            if (offset >= data.size) throw ProtoException("Truncated varint")
            val b = data[offset].toInt() and 0xFF
            offset += 1
            if (i == 9 && (b and 0xFE) != 0) throw ProtoException("Malformed varint")
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return value to offset
            }
            shift += 7
        }
        throw ProtoException("Malformed varint")
    }

    fun decodeInt32(unsignedWire: Long): Int {
        val signed = unsignedWire // two's complement in 64-bit signed Long!
        if (signed < Int.MIN_VALUE.toLong() || signed > Int.MAX_VALUE.toLong()) {
            throw ProtoException("int32 out of range")
        }
        return signed.toInt()
    }

    fun decodeUint32(unsignedWire: Long): Long {
        if (unsignedWire < 0L || unsignedWire > 0xFFFFFFFFL) {
            throw ProtoException("uint32 out of range")
        }
        return unsignedWire
    }

    fun readKey(data: ByteArray, offset: Int): Triple<Int, Int, Int> {
        val (key, next) = readVarint(data, offset)
        if (key < 0L || key > Int.MAX_VALUE.toLong()) throw ProtoException("Invalid key")
        val fieldNumber = (key ushr 3).toInt()
        val wireType = (key and 0x07L).toInt()
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number")
        if (wireType !in intArrayOf(WIRE_VARINT, WIRE_FIXED64, WIRE_DELIMITED, WIRE_FIXED32)) {
            throw ProtoException("Invalid wire type")
        }
        return Triple(fieldNumber, wireType, next)
    }

    fun readDelimited(data: ByteArray, offset: Int): Pair<ByteArray, Int> {
        val (lenUnsigned, bodyStart) = readVarint(data, offset)
        if (lenUnsigned < 0L || lenUnsigned > (data.size - bodyStart).toLong()) {
            throw ProtoException("Truncated delimited field")
        }
        val end = bodyStart + lenUnsigned.toInt()
        return data.copyOfRange(bodyStart, end) to end
    }

    fun skipField(data: ByteArray, offset: Int, wireType: Int): Int = when (wireType) {
        WIRE_VARINT -> readVarint(data, offset).second
        WIRE_FIXED64 -> (offset + 8).also { if (it > data.size) throw ProtoException("Truncated fixed64") }
        WIRE_DELIMITED -> readDelimited(data, offset).second
        WIRE_FIXED32 -> (offset + 4).also { if (it > data.size) throw ProtoException("Truncated fixed32") }
        else -> throw ProtoException("Invalid wire type")
    }
}
