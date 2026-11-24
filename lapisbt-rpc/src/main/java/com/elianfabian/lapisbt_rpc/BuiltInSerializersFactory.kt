package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.MAX_PAYLOAD_BYTES
import com.elianfabian.lapisbt_rpc.serializer.LapisSerializer
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

private fun DataInputStream.readValueLength(source: InputStream, elementBits: Int): Int {
	val count = readInt()
	val encodedBytes = (count.toLong() * elementBits + Byte.SIZE_BITS - 1) / Byte.SIZE_BITS
	val decodedBytes = count.toLong() * maxOf(1, elementBits / Byte.SIZE_BITS)
	if (count < 0 || decodedBytes > MAX_PAYLOAD_BYTES ||
		(source is ByteArrayInputStream && encodedBytes > source.available())
	) {
		throw RpcPacketFormatException("Invalid RPC value length: $count")
	}
	return count
}

internal object UnitSerializer : LapisSerializer<Unit> {

	override fun serialize(stream: OutputStream, data: Unit) {
		// no-op
	}

	override fun deserialize(stream: InputStream) = Unit
}

internal object NullSerializer : LapisSerializer<Nothing?> {

	override fun serialize(stream: OutputStream, data: Nothing?) {
		// no-op
	}

	override fun deserialize(stream: InputStream): Nothing? = null
}

internal object BooleanSerializer : LapisSerializer<Boolean> {

	override fun serialize(stream: OutputStream, data: Boolean) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeBoolean(data)
	}

	override fun deserialize(stream: InputStream): Boolean {
		val dataStream = DataInputStream(stream)
		return dataStream.readBoolean()
	}
}

internal object BooleanArraySerializer : LapisSerializer<BooleanArray> {

	override fun serialize(stream: OutputStream, data: BooleanArray) {
		require(data.size <= MAX_PAYLOAD_BYTES) { "RPC BooleanArray exceeds $MAX_PAYLOAD_BYTES elements" }
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)

		var currentByte = 0
		var bitIndex = 0

		for (value in data) {
			if (value) {
				currentByte = currentByte or (1 shl (Byte.SIZE_BITS - 1 - bitIndex))
			}
			bitIndex++

			if (bitIndex == Byte.SIZE_BITS) {
				dataStream.writeByte(currentByte)
				currentByte = 0
				bitIndex = 0
			}
		}

		if (bitIndex != 0) {
			dataStream.writeByte(currentByte)
		}
	}

	override fun deserialize(stream: InputStream): BooleanArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 1)

		val result = BooleanArray(size)
		var currentByte = 0

		for (i in 0 until size) {
			if (i % Byte.SIZE_BITS == 0) {
				currentByte = dataStream.readByte().toInt()
			}
			val bitIndex = i % Byte.SIZE_BITS
			result[i] = (currentByte and (1 shl (Byte.SIZE_BITS - 1 - bitIndex))) != 0
		}

		return result
	}
}

internal object CharSerializer : LapisSerializer<Char> {

	override fun serialize(stream: OutputStream, data: Char) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeChar(data.code)
	}

	override fun deserialize(stream: InputStream): Char {
		val dataStream = DataInputStream(stream)
		return dataStream.readChar()
	}
}

internal object CharArraySerializer : LapisSerializer<CharArray> {

	override fun serialize(stream: OutputStream, data: CharArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (char in data) {
			dataStream.writeChar(char.code)
		}
	}

	override fun deserialize(stream: InputStream): CharArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 16)

		val result = CharArray(size)
		for (i in 0 until size) {
			result[i] = dataStream.readChar()
		}
		return result
	}
}

internal object StringSerializer : LapisSerializer<String> {

	override fun serialize(stream: OutputStream, data: String) {
		val dataStream = DataOutputStream(stream)
		val stringBytes = data.toByteArray(Charsets.UTF_8)
		dataStream.writeInt(stringBytes.size)
		dataStream.write(stringBytes)
	}

	override fun deserialize(stream: InputStream): String {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 8)

		val stringBytes = ByteArray(size)
		dataStream.readFully(stringBytes)
		return String(stringBytes, Charsets.UTF_8)
	}
}

internal object ByteSerializer : LapisSerializer<Byte> {

	override fun serialize(stream: OutputStream, data: Byte) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeByte(data.toInt())
	}

	override fun deserialize(stream: InputStream): Byte {
		val dataStream = DataInputStream(stream)
		return dataStream.readByte()
	}
}

internal object ByteArraySerializer : LapisSerializer<ByteArray> {

	override fun serialize(stream: OutputStream, data: ByteArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)

		dataStream.write(data)
	}

	override fun deserialize(stream: InputStream): ByteArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 8)

		val result = ByteArray(size)
		dataStream.readFully(result)
		return result
	}
}

internal object ShortSerializer : LapisSerializer<Short> {

	override fun serialize(stream: OutputStream, data: Short) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeShort(data.toInt())
	}

	override fun deserialize(stream: InputStream): Short {
		val dataStream = DataInputStream(stream)
		return dataStream.readShort()
	}
}

internal object ShortArraySerializer : LapisSerializer<ShortArray> {

	override fun serialize(stream: OutputStream, data: ShortArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)

		for (shortValue in data) {
			dataStream.writeShort(shortValue.toInt())
		}
	}

	override fun deserialize(stream: InputStream): ShortArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 16)

		val result = ShortArray(size)
		for (i in 0 until size) {
			result[i] = dataStream.readShort()
		}
		return result
	}
}

internal object IntSerializer : LapisSerializer<Int> {

	override fun serialize(stream: OutputStream, data: Int) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data)
	}

	override fun deserialize(stream: InputStream): Int {
		val dataStream = DataInputStream(stream)
		return dataStream.readInt()
	}
}

internal object IntArraySerializer : LapisSerializer<IntArray> {

	override fun serialize(stream: OutputStream, data: IntArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (intValue in data) {
			dataStream.writeInt(intValue)
		}
	}

	override fun deserialize(stream: InputStream): IntArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 32)

		val result = IntArray(size)
		for (i in 0 until size) {
			result[i] = dataStream.readInt()
		}
		return result
	}
}

internal object LongSerializer : LapisSerializer<Long> {

	override fun serialize(stream: OutputStream, data: Long) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeLong(data)
	}

	override fun deserialize(stream: InputStream): Long {
		val dataStream = DataInputStream(stream)
		return dataStream.readLong()
	}
}

internal object LongArraySerializer : LapisSerializer<LongArray> {

	override fun serialize(stream: OutputStream, data: LongArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (longValue in data) {
			dataStream.writeLong(longValue)
		}
	}

	override fun deserialize(stream: InputStream): LongArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 64)

		val result = LongArray(size)
		for (i in 0 until size) {
			result[i] = dataStream.readLong()
		}
		return result
	}
}

internal object FloatSerializer : LapisSerializer<Float> {

	override fun serialize(stream: OutputStream, data: Float) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeFloat(data)
	}

	override fun deserialize(stream: InputStream): Float {
		val dataStream = DataInputStream(stream)
		return dataStream.readFloat()
	}
}

internal object FloatArraySerializer : LapisSerializer<FloatArray> {

	override fun serialize(stream: OutputStream, data: FloatArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (floatValue in data) {
			dataStream.writeFloat(floatValue)
		}
	}

	override fun deserialize(stream: InputStream): FloatArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 32)

		val result = FloatArray(size)
		for (i in 0 until size) {
			result[i] = dataStream.readFloat()
		}
		return result
	}
}

internal object DoubleSerializer : LapisSerializer<Double> {

	override fun serialize(stream: OutputStream, data: Double) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeDouble(data)
	}

	override fun deserialize(stream: InputStream): Double {
		val dataStream = DataInputStream(stream)
		return dataStream.readDouble()
	}
}

internal object DoubleArraySerializer : LapisSerializer<DoubleArray> {

	override fun serialize(stream: OutputStream, data: DoubleArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (doubleValue in data) {
			dataStream.writeDouble(doubleValue)
		}
	}

	override fun deserialize(stream: InputStream): DoubleArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 64)

		val result = DoubleArray(size)
		for (i in 0 until size) {
			result[i] = dataStream.readDouble()
		}
		return result
	}
}

internal object UByteSerializer : LapisSerializer<UByte> {

	override fun serialize(stream: OutputStream, data: UByte) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeByte(data.toInt())
	}

	override fun deserialize(stream: InputStream): UByte {
		val dataStream = DataInputStream(stream)
		return dataStream.readUnsignedByte().toUByte()
	}
}

@OptIn(ExperimentalUnsignedTypes::class)
internal object UByteArraySerializer : LapisSerializer<UByteArray> {

	override fun serialize(stream: OutputStream, data: UByteArray) {
		ByteArraySerializer.serialize(stream, data.asByteArray())
	}

	override fun deserialize(stream: InputStream): UByteArray {
		val byteArray = ByteArraySerializer.deserialize(stream)
		return byteArray.asUByteArray()
	}
}

internal object UShortSerializer : LapisSerializer<UShort> {

	override fun serialize(stream: OutputStream, data: UShort) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeShort(data.toInt())
	}

	override fun deserialize(stream: InputStream): UShort {
		val dataStream = DataInputStream(stream)
		return dataStream.readUnsignedShort().toUShort()
	}
}

@OptIn(ExperimentalUnsignedTypes::class)
internal object UShortArraySerializer : LapisSerializer<UShortArray> {

	override fun serialize(stream: OutputStream, data: UShortArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (value in data) {
			dataStream.writeShort(value.toInt())
		}
	}

	override fun deserialize(stream: InputStream): UShortArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 16)
		return UShortArray(size) { dataStream.readShort().toUShort() }
	}
}

internal object UIntSerializer : LapisSerializer<UInt> {

	override fun serialize(stream: OutputStream, data: UInt) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.toInt())
	}

	override fun deserialize(stream: InputStream): UInt {
		val dataStream = DataInputStream(stream)
		return dataStream.readInt().toUInt()
	}
}

@OptIn(ExperimentalUnsignedTypes::class)
internal object UIntArraySerializer : LapisSerializer<UIntArray> {
	override fun serialize(stream: OutputStream, data: UIntArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (value in data) {
			dataStream.writeInt(value.toInt())
		}
	}

	override fun deserialize(stream: InputStream): UIntArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 32)
		return UIntArray(size) { dataStream.readInt().toUInt() }
	}
}

internal object ULongSerializer : LapisSerializer<ULong> {

	override fun serialize(stream: OutputStream, data: ULong) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeLong(data.toLong())
	}

	override fun deserialize(stream: InputStream): ULong {
		val dataStream = DataInputStream(stream)
		return dataStream.readLong().toULong()
	}
}

@OptIn(ExperimentalUnsignedTypes::class)
internal object ULongArraySerializer : LapisSerializer<ULongArray> {

	override fun serialize(stream: OutputStream, data: ULongArray) {
		val dataStream = DataOutputStream(stream)
		dataStream.writeInt(data.size)
		for (value in data) {
			dataStream.writeLong(value.toLong())
		}
	}

	override fun deserialize(stream: InputStream): ULongArray {
		val dataStream = DataInputStream(stream)
		val size = dataStream.readValueLength(stream, elementBits = 64)
		return ULongArray(size) { dataStream.readLong().toULong() }
	}
}
