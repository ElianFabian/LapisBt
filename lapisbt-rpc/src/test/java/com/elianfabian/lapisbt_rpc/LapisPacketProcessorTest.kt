package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.BLUETOOTH_PACKET_LENGTH
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.FIRST_FRAGMENT_METADATA_SIZE
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.FIRST_FRAGMENT_PAYLOAD_CAPACITY
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.FRAGMENT_PAYLOAD_CAPACITY
import com.elianfabian.lapisbt_rpc.model.CompleteBluetoothPacket
import com.elianfabian.lapisbt_rpc.model.LapisRpcPacket
import com.elianfabian.lapisbt_rpc.serializer.LapisPacketSerializer
import com.elianfabian.lapisbt_rpc.util.CompressionUtil
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.random.Random

class LapisPacketProcessorTest {

	@Test
	fun `receive rejects a payload declaring more than the decompression limit`() = runBlocking {
		assertRejected(firstFrame(id = 1, fragments = 0, originalSize = 4 * 1024 * 1024 + 1, actualSize = 1, compressed = true),
			message = "Invalid original payload size")
	}

	@Test
	fun `receive rejects a fragment count that contradicts the payload length`() = runBlocking {
		assertRejected(firstFrame(id = 1, fragments = 0, originalSize = 300, actualSize = 300),
			message = "Invalid continuation count")
	}

	@Test
	fun `receive rejects too many unfinished packets`() = runBlocking {
		val frames = ByteArrayOutputStream()
		for (id in 1..17) {
			frames.write(firstFrame(id, fragments = 1, originalSize = 300, actualSize = 300))
		}
		assertRejected(frames.toByteArray(), message = "Too many incomplete packets")
	}

	@Test
	fun `receive bounds the bytes reserved for incomplete packets`() = runBlocking {
		val payloadSize = 3 * 1024 * 1024
		val fragments = (payloadSize - FIRST_FRAGMENT_PAYLOAD_CAPACITY + FRAGMENT_PAYLOAD_CAPACITY - 1) / FRAGMENT_PAYLOAD_CAPACITY
		val frames = ByteArrayOutputStream()
		for (id in 1..3) {
			frames.write(firstFrame(id, fragments, payloadSize, payloadSize))
		}
		assertRejected(frames.toByteArray(), message = "Incomplete packets exceed the byte budget")
	}

	@Test
	fun `compressed data must match the advertised output size exactly`() {
		val payload = ByteArray(1_024) { 42 }
		val compressed = checkNotNull(CompressionUtil.compress(payload))
		assertThat(CompressionUtil.decompress(compressed, payload.size)).isEqualTo(payload)
		assertThat(CompressionUtil.decompress(compressed, payload.size - 1)).isNull()
		assertThat(CompressionUtil.decompress(compressed, payload.size + 1)).isNull()
	}

	@Test
	fun `receive rejects a continuation that skips an earlier fragment`() = runBlocking {
		val first = firstFrame(id = 1, fragments = 2, originalSize = 500, actualSize = 500)
		val last = ByteBuffer.allocate(BLUETOOTH_PACKET_LENGTH).putInt(1).putInt(1).array()
		assertRejected(first + last, message = "Unexpected continuation index")
	}

	@Test
	fun `receive assembles interleaved packets in completion order`() = runBlocking {
		val receiver = DefaultLapisPacketProcessor(LapisLogger.Silent)
		val payloadSize = FIRST_FRAGMENT_PAYLOAD_CAPACITY + 1
		val frames = ByteArrayOutputStream().apply {
			for (id in 1..2) {
				write(firstFrame(id, 1, payloadSize, payloadSize).apply {
					fill(id.toByte(), fromIndex = FIRST_FRAGMENT_METADATA_SIZE)
				})
			}
			for (id in 2 downTo 1) {
				write(ByteBuffer.allocate(BLUETOOTH_PACKET_LENGTH).putInt(id).putInt(0).put(id.toByte()).array())
			}
		}
		try {
			withTimeout(1_000) {
				val reading = launch { receiver.receiveData(frames.toByteArray().inputStream()) }
				for (id in 2 downTo 1) {
					val packet = receiver.remoteCompletePackets.receive()
					assertThat(packet.packetId).isEqualTo(id)
					assertThat(packet.payloadStream.readBytes()).isEqualTo(ByteArray(payloadSize) { id.toByte() })
				}
				reading.join()
			}
		}
		finally {
			receiver.dispose()
		}
	}

	private fun firstFrame(id: Int, fragments: Int, originalSize: Int, actualSize: Int, compressed: Boolean = false): ByteArray =
		ByteBuffer.allocate(BLUETOOTH_PACKET_LENGTH)
			.putInt(id)
			.put(CompleteBluetoothPacket.Type.Response.byteValue)
			.putInt(fragments)
			.put((if (compressed) 1 else 0).toByte())
			.put(0.toByte())
			.putInt(originalSize)
			.putInt(actualSize)
			.array()

	private suspend fun assertRejected(frames: ByteArray, message: String) {
		val receiver = DefaultLapisPacketProcessor(LapisLogger.Silent)
		try {
			withTimeout(1_000) {
				receiver.receiveData(frames.inputStream())
				val result = receiver.remoteCompletePackets.receiveCatching()
				assertThat(result.isClosed).isTrue()
				assertThat(result.exceptionOrNull()).hasMessageThat().contains(message)
			}
		}
		finally {
			receiver.dispose()
		}
	}

	@Test
	fun `cancellation under send backpressure keeps committed packets whole`() = runBlocking {
		val sender = DefaultLapisPacketProcessor(LapisLogger.Silent)
		val receiver = DefaultLapisPacketProcessor(LapisLogger.Silent)
		val fragmentedPayload = ByteArray(800) { it.toByte() }
		val laterPayload = byteArrayOf(99)
		val request = CompleteBluetoothPacket.Type.Request
		val response = CompleteBluetoothPacket.Type.Response
		val written = CompletableDeferred<ByteArray>()
		val output = object : ByteArrayOutputStream() {
			override fun write(bytes: ByteArray, offset: Int, length: Int) {
				super.write(bytes, offset, length)
				if (ByteBuffer.wrap(bytes, offset, length).int == 2) {
					written.complete(toByteArray())
				}
			}
		}

		try {
			withTimeout(5_000) {
				// Fill the send queue before opening the writer so any partial enqueue is observable.
				launch(start = CoroutineStart.UNDISPATCHED) {
					sender.sendPacketData(request.byteValue, fragmentedPayload, emptyList())
				}.cancelAndJoin()
				launch(start = CoroutineStart.UNDISPATCHED) {
					sender.sendPacketData(request.byteValue, fragmentedPayload, emptyList())
				}.cancelAndJoin()

				val writer = launch { sender.sendData(output) }
				sender.sendPacketData(response.byteValue, laterPayload, emptyList())
				val wireBytes = written.await()
				writer.cancelAndJoin()

				val reader = launch { receiver.receiveData(wireBytes.inputStream()) }
				val committed = receiver.remoteCompletePackets.receive()
				assertThat(committed.packetId).isEqualTo(0)
				assertThat(committed.type).isEqualTo(request)
				assertThat(committed.payloadStream.readBytes()).isEqualTo(fragmentedPayload)
				val later = receiver.remoteCompletePackets.receive()
				assertThat(later.packetId).isEqualTo(2)
				assertThat(later.type).isEqualTo(response)
				assertThat(later.payloadStream.readBytes()).isEqualTo(laterPayload)
				reader.join()
			}
		}
		finally {
			sender.dispose()
			receiver.dispose()
		}
	}

	@Test
	fun `round trip excludes padding from a partial continuation frame`() = runBlocking {
		assertRoundTrip(FIRST_FRAGMENT_PAYLOAD_CAPACITY + 1, frameCount = 2)
	}

	@Test
	fun `round trip preserves payloads at fragment boundaries`() = runBlocking {
		val twoFrameCapacity = FIRST_FRAGMENT_PAYLOAD_CAPACITY + FRAGMENT_PAYLOAD_CAPACITY
		assertRoundTrip(FIRST_FRAGMENT_PAYLOAD_CAPACITY - 1, frameCount = 1)
		assertRoundTrip(FIRST_FRAGMENT_PAYLOAD_CAPACITY, frameCount = 1)
		assertRoundTrip(twoFrameCapacity - 1, frameCount = 2)
		assertRoundTrip(twoFrameCapacity, frameCount = 2)
		assertRoundTrip(twoFrameCapacity + 1, frameCount = 3)
	}

	@Test
	fun `AES-GCM round trips both compression modes and crosses wire frame boundaries`() = runBlocking {
		val cipher = LapisEncryption.aesGcm(ByteArray(16))
		val encryptionOverhead = 28 // 12-byte nonce plus 16-byte authentication tag.
		for (boundary in listOf(FIRST_FRAGMENT_PAYLOAD_CAPACITY, FIRST_FRAGMENT_PAYLOAD_CAPACITY + FRAGMENT_PAYLOAD_CAPACITY)) {
			val framesAtBoundary = if (boundary == FIRST_FRAGMENT_PAYLOAD_CAPACITY) 1 else 2
			for (delta in -1..1) {
				val payload = ByteArray(boundary - encryptionOverhead + delta) { it.toByte() }
				assertRoundTrip(payload, frameCount = framesAtBoundary + if (delta > 0) 1 else 0, compressed = false, cipher = cipher)
			}
		}
		assertRoundTrip(ByteArray(0), frameCount = 1, compressed = false, cipher = cipher)
		assertRoundTrip(ByteArray(1_024) { 42 }, frameCount = 1, compressed = true, cipher = cipher)
	}

	@OptIn(ExperimentalStdlibApi::class)
	@Test
	fun `existing request and completion wire bytes remain compatible`() = runBlocking {
		val requestType = CompleteBluetoothPacket.Type.Request
		val requestBytes = "0000002a00075365727669636500046563686f000000010001780000000201020000000103".hexToByteArray()
		val request = LapisRpcPacket.Request(
			requestId = 42,
			serviceName = "Service",
			methodName = "echo",
			rawArguments = mapOf("x" to byteArrayOf(1, 2)),
			rawMetadata = byteArrayOf(3),
		)
		val knownRequest = LapisPacketSerializer.deserialize(requestType, requestBytes.inputStream()) as LapisRpcPacket.Request
		assertThat(knownRequest.requestId).isEqualTo(request.requestId)
		assertThat(knownRequest.serviceName).isEqualTo(request.serviceName)
		assertThat(knownRequest.methodName).isEqualTo(request.methodName)
		assertThat(knownRequest.rawArguments.keys).containsExactly("x")
		assertThat(knownRequest.rawArguments.getValue("x")).isEqualTo(byteArrayOf(1, 2))
		assertThat(knownRequest.rawMetadata).isEqualTo(request.rawMetadata)
		assertThat(ByteArrayOutputStream().also { LapisPacketSerializer.serialize(it, request) }.toByteArray()).isEqualTo(requestBytes)

		val completionType = CompleteBluetoothPacket.Type.Completion
		val completionBytes = "0000002a".hexToByteArray()
		val completion = LapisRpcPacket.Completion(requestId = 42)
		assertThat(LapisPacketSerializer.deserialize(completionType, completionBytes.inputStream())).isEqualTo(completion)
		assertThat(ByteArrayOutputStream().also { LapisPacketSerializer.serialize(it, completion) }.toByteArray()).isEqualTo(completionBytes)

		val requestHeader = "00000000 01 00000000 00 00 00000025 00000025".replace(" ", "").hexToByteArray()
		val completionHeader = "00000000 05 00000000 00 00 00000004 00000004".replace(" ", "").hexToByteArray()
		assertRoundTrip(
			requestBytes, frameCount = 1, compressed = false, type = requestType,
			expectedWireBytes = (requestHeader + requestBytes).copyOf(256),
		)
		assertRoundTrip(
			completionBytes, frameCount = 1, compressed = false, type = completionType,
			expectedWireBytes = (completionHeader + completionBytes).copyOf(256),
		)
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

	@Test
	fun `round trip preserves empty payloads and encrypted multipart payloads`() = runBlocking {
		assertRoundTrip(0, frameCount = 1)
		val cipher = LapisEncryption.aesGcm(ByteArray(16))
		assertRoundTrip(ByteArray(300) { it.toByte() }, frameCount = 2, compressed = false, cipher = cipher)
	}

	private suspend fun assertRoundTrip(payloadSize: Int, frameCount: Int) {
		// High byte diversity keeps compression from changing the frame boundaries.
		assertRoundTrip(ByteArray(payloadSize) { it.toByte() }, frameCount, compressed = false)
	}

	private suspend fun assertRoundTrip(
		payload: ByteArray,
		frameCount: Int,
		compressed: Boolean,
		cipher: LapisEncryption? = null,
		type: CompleteBluetoothPacket.Type = CompleteBluetoothPacket.Type.Response,
		expectedWireBytes: ByteArray? = null,
	) = withTimeout(5_000) {
		val sender = DefaultLapisPacketProcessor(LapisLogger.Silent).apply { encryption = cipher }
		val receiver = DefaultLapisPacketProcessor(LapisLogger.Silent).apply { encryption = cipher }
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
					assertThat(wireBytes[10].toInt()).isEqualTo(if (cipher != null) 1 else 0)
					expectedWireBytes?.let { assertThat(wireBytes).isEqualTo(it) }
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
