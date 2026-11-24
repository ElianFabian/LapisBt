package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.BLUETOOTH_PACKET_LENGTH
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.FIRST_FRAGMENT_PAYLOAD_CAPACITY
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.FRAGMENT_PAYLOAD_CAPACITY
import com.elianfabian.lapisbt_rpc.model.CompleteBluetoothPacket
import com.elianfabian.lapisbt_rpc.util.CompressionUtil
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class LapisPacketProcessorTest {

	@Test
	fun `round trip excludes padding from a partial continuation frame`() = runBlocking {
		assertRoundTrip(FIRST_FRAGMENT_PAYLOAD_CAPACITY + 1, frameCount = 2)
	}

	@Test
	fun `round trip preserves payloads at fragment boundaries`() = runBlocking {
		val twoFrameCapacity = FIRST_FRAGMENT_PAYLOAD_CAPACITY + FRAGMENT_PAYLOAD_CAPACITY
		assertRoundTrip(FIRST_FRAGMENT_PAYLOAD_CAPACITY, frameCount = 1)
		assertRoundTrip(twoFrameCapacity - 1, frameCount = 2)
		assertRoundTrip(twoFrameCapacity, frameCount = 2)
		assertRoundTrip(twoFrameCapacity + 1, frameCount = 3)
	}

	@Test
	fun `round trip falls back to original bytes when compression gives no savings`() = runBlocking {
		val payload = List(100) { (it % 89).toByte() }.shuffled(Random(42)).toByteArray()
		assertThat(CompressionUtil.shouldCompress(payload)).isTrue()
		assertThat(CompressionUtil.compress(payload)).isNull()

		assertRoundTrip(payload, frameCount = 1, compressed = false)
	}

	@Test
	fun `round trip sends compressed bytes when compression saves space`() = runBlocking {
		assertRoundTrip(ByteArray(1_024) { 42 }, frameCount = 1, compressed = true)
	}

	private suspend fun assertRoundTrip(payloadSize: Int, frameCount: Int) {
		// High byte diversity keeps compression from changing the frame boundaries.
		assertRoundTrip(ByteArray(payloadSize) { it.toByte() }, frameCount, compressed = false)
	}

	private suspend fun assertRoundTrip(payload: ByteArray, frameCount: Int, compressed: Boolean) = withTimeout(5_000) {
		val sender = DefaultLapisPacketProcessor(LapisLogger.Silent)
		val receiver = DefaultLapisPacketProcessor(LapisLogger.Silent)
		val type = CompleteBluetoothPacket.Type.Response
		val written = CompletableDeferred<ByteArray>()
		val output = object : ByteArrayOutputStream() {
			override fun write(bytes: ByteArray, offset: Int, length: Int) {
				super.write(bytes, offset, length)
				if (size() == frameCount * BLUETOOTH_PACKET_LENGTH) {
					written.complete(toByteArray())
				}
			}
		}

		try {
			coroutineScope {
				val writer = launch { sender.sendData(output) }
				try {
					sender.sendPacketData(type.byteValue, payload, emptyList())
					val wireBytes = written.await()
					assertThat(wireBytes[9].toInt()).isEqualTo(if (compressed) 1 else 0)
					receiver.receiveData(wireBytes.inputStream())
					val packet = receiver.remoteCompletePackets.receive()
					assertThat(packet.type).isEqualTo(type)
					assertThat(packet.payloadStream.readBytes()).isEqualTo(payload)
				}
				finally {
					writer.cancel()
				}
			}
		}
		finally {
			sender.dispose()
			receiver.dispose()
		}
	}
}
