package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.debug
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.verbose
import com.elianfabian.lapisbt_rpc.exception.LapisEncryptionException
import com.elianfabian.lapisbt_rpc.exception.LapisHandshakeException
import com.elianfabian.lapisbt_rpc.model.BluetoothPacket
import com.elianfabian.lapisbt_rpc.model.CompleteBluetoothPacket
import com.elianfabian.lapisbt_rpc.util.CompressionUtil
import com.elianfabian.lapisbt_rpc.util.readNBytesCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

/**
 * Handles the fragmentation, assembly, compression, and encryption of Bluetooth packets.
 *
 * This interface is responsible for transforming raw byte streams from [LapisBt]
 * into logical [CompleteBluetoothPacket] objects and vice-versa.
 */
public interface LapisPacketProcessor {

	/**
	 * A channel that emits fully reassembled and processed packets from the remote device.
	 */
	public val remoteCompletePackets: Channel<CompleteBluetoothPacket>

	/**
	 * Starts the process of sending queued packets to the provided [OutputStream].
	 * This method typically runs indefinitely until disposed.
	 */
	public suspend fun sendData(stream: OutputStream)

	/**
	 * Starts the process of receiving raw data from the provided [InputStream].
	 * This method typically runs indefinitely until disposed.
	 */
	public suspend fun receiveData(stream: InputStream)

	/**
	 * Queues payload data to be fragmented and sent as a packet.
	 *
	 * @param type The type of the packet.
	 * @param payload The raw data to be sent.
	 * @param methodMetadataAnnotations Annotations associated with the RPC method being called.
	 */
	public suspend fun sendPacketData(
		type: Byte,
		payload: ByteArray,
		methodMetadataAnnotations: List<Annotation>,
	)

	/**
	 * The encryption implementation used for this processor.
	 * It is automatically set if an encryption implementation was provided to [LapisBtRpc].
	 */
	public var encryption: LapisEncryption?

	/**
	 * Releases resources and stops processing.
	 */
	public fun dispose()
}


internal class RpcPacketFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class DefaultLapisPacketProcessor(
	private val _logger: LapisLogger,
) : LapisPacketProcessor {

	internal companion object {

		const val BLUETOOTH_PACKET_LENGTH = 256

		const val PACKET_ID_SIZE = Int.SIZE_BYTES
		const val INDEX_METADATA_SIZE = Int.SIZE_BYTES

		// FirstFragment: packetId (4) + type (1) + length (4) + compressed (1) + encrypted (1) + originalPayloadSize (4) + actualPayloadSize (4) = 19
		const val FIRST_FRAGMENT_METADATA_SIZE = PACKET_ID_SIZE + 1 + 4 + 1 + 1 + 4 + 4
		const val FIRST_FRAGMENT_PAYLOAD_CAPACITY = BLUETOOTH_PACKET_LENGTH - FIRST_FRAGMENT_METADATA_SIZE

		// Fragment: packetId (4) + index (4) = 8
		const val FRAGMENT_METADATA_SIZE = PACKET_ID_SIZE + INDEX_METADATA_SIZE
		const val FRAGMENT_PAYLOAD_CAPACITY = BLUETOOTH_PACKET_LENGTH - FRAGMENT_METADATA_SIZE

		const val MAX_PAYLOAD_BYTES = 4 * 1024 * 1024
		const val MAX_WIRE_PAYLOAD_BYTES = MAX_PAYLOAD_BYTES + 64 * 1024
		const val MAX_INCOMPLETE_PACKETS = 16
		const val MAX_INCOMPLETE_BYTES = 2 * MAX_WIRE_PAYLOAD_BYTES

		val TAG = DefaultLapisPacketProcessor::class.simpleName!!
	}


	private val _remoteCompletePacketChannel = Channel<CompleteBluetoothPacket>(capacity = 1)
	override val remoteCompletePackets get() = _remoteCompletePacketChannel

	private val _pendingPacketToSendChannel = Channel<OutgoingPacket>(capacity = 1)

	private val _nextPacketId = AtomicInteger(0)

	@Volatile
	override var encryption: LapisEncryption? = null

	@Volatile
	internal var awaitNegotiatedEncryption: (suspend () -> LapisEncryption)? = null

	private val _encryptionRequired: Boolean get() = encryption != null || awaitNegotiatedEncryption != null

	@Volatile
	private var _isDisposed = false


	@Volatile
	private var _receiveFailed = false


	override suspend fun sendData(stream: OutputStream) = withContext(Dispatchers.IO) {
		checkIsNotDisposed()

		_logger.verbose(TAG) {
			"sendData(...)"
		}

		for (packetToSend in _pendingPacketToSendChannel) {
			if (_isDisposed) {
				break
			}
			writePacket(stream, packetToSend)
		}
	}

	override suspend fun receiveData(stream: InputStream) = withContext(Dispatchers.IO) {
		checkIsNotDisposed()
		val incomplete = mutableMapOf<Int, Assembly>()
		var reservedBytes = 0
		while (!_isDisposed && !_receiveFailed) {
			val bytes = stream.readNBytesCompat(BLUETOOTH_PACKET_LENGTH)
			try {
				if (bytes.isEmpty() && incomplete.isEmpty()) break
				if (bytes.size != BLUETOOTH_PACKET_LENGTH) {
					throw RpcPacketFormatException("Truncated RPC packet")
				}
				val frame = DataInputStream(ByteArrayInputStream(bytes))
				val id = frame.readInt()
				val assembly = incomplete[id]
				if (assembly == null) {
					val header = deserializeFirstFragment(frame, id)
					if (header.length == 0) {
						deliverPacket(header, header.payload)
						continue
					}
					if (incomplete.size >= MAX_INCOMPLETE_PACKETS) {
						throw RpcPacketFormatException("Too many incomplete packets")
					}
					if (reservedBytes + header.actualPayloadSize > MAX_INCOMPLETE_BYTES) {
						throw RpcPacketFormatException("Incomplete packets exceed the byte budget")
					}
					incomplete[id] = Assembly(header)
					reservedBytes += header.actualPayloadSize
				}
				else if (assembly.append(frame)) {
					incomplete.remove(id)
					reservedBytes -= assembly.payload.size
					deliverPacket(assembly.header, assembly.payload)
				}
			}
			catch (e: CancellationException) {
				throw e
			}
			catch (e: Exception) {
				if (_isDisposed) break
				_receiveFailed = true
				val failure = when (e) {
					is LapisEncryptionException, is LapisHandshakeException, is RpcPacketFormatException -> e
					else -> RpcPacketFormatException("Invalid RPC packet", e)
				}
				_remoteCompletePacketChannel.close(failure)
				break
			}
		}
	}

	override suspend fun sendPacketData(
		type: Byte,
		payload: ByteArray,
		methodMetadataAnnotations: List<Annotation>,
	) {
		_logger.verbose(TAG) {
			"sendPacketData(type=$type, payload=${payload.size} bytes)"
		}
		if (_isDisposed) {
			return
		}
		require(payload.size <= MAX_PAYLOAD_BYTES) { "RPC payload exceeds $MAX_PAYLOAD_BYTES bytes" }

		val compressedPayload = if (CompressionUtil.shouldCompress(payload)) {
			CompressionUtil.compress(payload)
		}
		else null
		val compressed = compressedPayload != null
		var actualPayload = compressedPayload ?: payload

		val packetId = generateId()

		val cipher = if (type == CompleteBluetoothPacket.Type.Handshake.byteValue) null else {
			encryption ?: awaitNegotiatedEncryption?.invoke()
		}
		val encrypted = cipher != null
		if (cipher != null) {
			actualPayload = try {
				val associatedData = createAssociatedData(packetId, type)
				cipher.encrypt(actualPayload, associatedData)
			}
			catch (e: GeneralSecurityException) {
				throw LapisEncryptionException("Failed to encrypt packet payload", e)
			}
		}

		_logger.verbose(TAG) {
			"Packet payload stats - Original: ${payload.size}, Processed: ${actualPayload.size}, Encrypted: $encrypted"
		}

		require(actualPayload.size <= MAX_WIRE_PAYLOAD_BYTES) { "Encoded RPC payload exceeds $MAX_WIRE_PAYLOAD_BYTES bytes" }
		val packet = OutgoingPacket(
			packetId = packetId,
			type = type,
			compressed = compressed,
			encrypted = encrypted,
			originalPayloadSize = payload.size,
			payload = if (actualPayload === payload) payload.copyOf() else actualPayload,
		)
		// A caller can cancel while waiting for the queue, without leaving any fragments behind.
		currentCoroutineContext().ensureActive()
		_pendingPacketToSendChannel.send(packet)
	}

	override fun dispose() {
		_logger.verbose(TAG) {
			"dispose()"
		}
		if (_isDisposed) {
			return
		}
		_isDisposed = true
		_remoteCompletePacketChannel.close()
		_pendingPacketToSendChannel.cancel()
	}

	private class OutgoingPacket(
		val packetId: Int,
		val type: Byte,
		val compressed: Boolean,
		val encrypted: Boolean,
		val originalPayloadSize: Int,
		val payload: ByteArray,
	)

	private suspend fun writePacket(stream: OutputStream, packet: OutgoingPacket) {
		val payload = packet.payload
		val firstFragmentSize = minOf(payload.size, FIRST_FRAGMENT_PAYLOAD_CAPACITY)
		val continuations = continuationCount(payload.size)
		serializePacket(stream, BluetoothPacket.FirstFragment(
			packetId = packet.packetId,
			type = packet.type,
			length = continuations,
			compressed = packet.compressed,
			encrypted = packet.encrypted,
			originalPayloadSize = packet.originalPayloadSize,
			actualPayloadSize = payload.size,
			payload = payload.copyOfRange(0, firstFragmentSize),
		))
		for (index in 0 until continuations) {
			if (_isDisposed) return
			currentCoroutineContext().ensureActive()
			val start = firstFragmentSize + index * FRAGMENT_PAYLOAD_CAPACITY
			val end = minOf(start + FRAGMENT_PAYLOAD_CAPACITY, payload.size)
			serializePacket(stream, BluetoothPacket.Fragment(
				packetId = packet.packetId,
				index = index,
				payload = payload.copyOfRange(start, end),
			))
		}
	}

	private fun serializePacket(stream: OutputStream, packet: BluetoothPacket) {
		val outputBuffer = ByteArray(BLUETOOTH_PACKET_LENGTH)
		val buffer = ByteBuffer.wrap(outputBuffer)

		when (packet) {
			is BluetoothPacket.FirstFragment -> {
				buffer.putInt(packet.packetId)
				buffer.put(packet.type)
				buffer.putInt(packet.length)
				buffer.put(if (packet.compressed) 1.toByte() else 0.toByte())
				buffer.put(if (packet.encrypted) 1.toByte() else 0.toByte())
				buffer.putInt(packet.originalPayloadSize)
				buffer.putInt(packet.actualPayloadSize)
				buffer.put(packet.payload)
			}
			is BluetoothPacket.Fragment -> {
				buffer.putInt(packet.packetId)
				buffer.putInt(packet.index)
				buffer.put(packet.payload)
			}
		}

		stream.write(outputBuffer)

		_logger.verbose(TAG) { "Fragment transmitted successfully: $packet" }
	}

	private class Assembly(val header: BluetoothPacket.FirstFragment) {
		val payload = ByteArray(header.actualPayloadSize)
		private var _written = header.payload.size
		private var _nextIndex = 0

		init {
			header.payload.copyInto(payload)
		}

		fun append(frame: DataInputStream): Boolean {
			if (frame.readInt() != _nextIndex) throw RpcPacketFormatException("Unexpected continuation index")
			val count = minOf(FRAGMENT_PAYLOAD_CAPACITY, payload.size - _written)
			frame.readFully(payload, _written, count)
			_written += count
			_nextIndex++
			return _written == payload.size
		}
	}

	private fun deserializeFirstFragment(stream: DataInputStream, id: Int): BluetoothPacket.FirstFragment {
		val type = stream.readByte()
		val length = stream.readInt()
		val compressed = stream.readBoolean()
		val encrypted = stream.readBoolean()
		val originalPayloadSize = stream.readInt()
		val actualPayloadSize = stream.readInt()

		if (originalPayloadSize !in 0..MAX_PAYLOAD_BYTES) throw RpcPacketFormatException("Invalid original payload size")
		if (actualPayloadSize !in 0..MAX_WIRE_PAYLOAD_BYTES) throw RpcPacketFormatException("Invalid wire payload size")
		if (length != continuationCount(actualPayloadSize)) throw RpcPacketFormatException("Invalid continuation count")

		val payload = ByteArray(minOf(actualPayloadSize, FIRST_FRAGMENT_PAYLOAD_CAPACITY))
		stream.readFully(payload)
		return BluetoothPacket.FirstFragment(id, type, length, compressed, encrypted, originalPayloadSize, actualPayloadSize, payload)
	}

	private suspend fun deliverPacket(header: BluetoothPacket.FirstFragment, payload: ByteArray) {
		val type = CompleteBluetoothPacket.Type.fromByte(header.type)
		val plaintext = if (header.encrypted) {
			val cipher = encryption ?: awaitNegotiatedEncryption?.invoke()
				?: throw LapisEncryptionException("Received encrypted packet but no encryption is set")
			try {
				cipher.decrypt(payload, createAssociatedData(header.packetId, header.type))
			}
			catch (e: GeneralSecurityException) {
				throw LapisEncryptionException("Failed to decrypt packet payload", e)
			}
		}
		else {
			if (_encryptionRequired && type != CompleteBluetoothPacket.Type.Handshake) {
				throw LapisEncryptionException("Received plaintext packet but encryption is required")
			}
			payload
		}
		val decoded = if (header.compressed) {
			CompressionUtil.decompress(plaintext, header.originalPayloadSize)
				?: throw RpcPacketFormatException("Invalid compressed RPC payload")
		}
		else plaintext
		if (decoded.size != header.originalPayloadSize) throw RpcPacketFormatException("Incorrect decoded RPC payload size")
		_remoteCompletePacketChannel.send(CompleteBluetoothPacket(header.packetId, type, ByteArrayInputStream(decoded)))
	}

	private fun continuationCount(payloadSize: Int): Int {
		val remaining = (payloadSize - FIRST_FRAGMENT_PAYLOAD_CAPACITY).coerceAtLeast(0)
		return (remaining + FRAGMENT_PAYLOAD_CAPACITY - 1) / FRAGMENT_PAYLOAD_CAPACITY
	}

	private fun createAssociatedData(packetId: Int, type: Byte): ByteArray {
		return ByteBuffer.allocate(5)
			.putInt(packetId)
			.put(type)
			.array()
	}

	private fun generateId(): Int = _nextPacketId.getAndIncrement()

	private fun checkIsNotDisposed() {
		check(!_isDisposed) {
			"Can't call a method on a disposed instance"
		}
	}
}
