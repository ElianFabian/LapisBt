package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt_rpc.model.CompleteBluetoothPacket
import com.elianfabian.lapisbt_rpc.serializer.LapisPacketSerializer
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

@OptIn(ExperimentalUnsignedTypes::class)
class RpcFieldBoundsTest {

	@Test
	fun `response length must fit inside its packet`() {
		val input = encoded {
			writeInt(1)
			writeInt(64)
			writeByte(42)
		}.inputStream()
		val failure = runCatching { LapisPacketSerializer.deserialize(CompleteBluetoothPacket.Type.Response, input) }.exceptionOrNull()

		assertThat(failure).hasMessageThat().contains("Invalid RPC field length")
	}

	@Test
	fun `request rejects negative argument counts`() {
		val input = encoded {
			writeInt(1)
			writeUTF("service")
			writeUTF("method")
			writeInt(-1)
			writeInt(0)
		}.inputStream()
		val failure = runCatching { LapisPacketSerializer.deserialize(CompleteBluetoothPacket.Type.Request, input) }.exceptionOrNull()

		assertThat(failure).hasMessageThat().contains("Invalid RPC argument count")
	}

	@Test
	fun `built in serializers validate declared value lengths before decoding`() {
		val serializers = listOf(
			BooleanArraySerializer,
			ByteArraySerializer,
			CharArraySerializer,
			ShortArraySerializer,
			IntArraySerializer,
			LongArraySerializer,
			FloatArraySerializer,
			DoubleArraySerializer,
			UByteArraySerializer,
			UShortArraySerializer,
			UIntArraySerializer,
			ULongArraySerializer,
			StringSerializer,
		)
		for (serializer in serializers) {
			val input = encoded { writeInt(64) }.inputStream()
			val failure = runCatching { serializer.deserialize(input) }.exceptionOrNull()
			assertThat(failure).hasMessageThat().contains("Invalid RPC value length")
		}
	}

	@Test
	fun `packed Boolean array accepts a partial final byte`() {
		val values = BooleanArray(9) { it % 2 == 0 }
		val bytes = ByteArrayOutputStream().also { BooleanArraySerializer.serialize(it, values) }.toByteArray()

		assertThat(BooleanArraySerializer.deserialize(bytes.inputStream())).isEqualTo(values)
	}

	private fun encoded(write: DataOutputStream.() -> Unit): ByteArray {
		val bytes = ByteArrayOutputStream()
		DataOutputStream(bytes).use { it.write() }
		return bytes.toByteArray()
	}
}
