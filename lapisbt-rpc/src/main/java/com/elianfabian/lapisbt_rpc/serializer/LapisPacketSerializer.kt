package com.elianfabian.lapisbt_rpc.serializer

import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor.Companion.MAX_PAYLOAD_BYTES
import com.elianfabian.lapisbt_rpc.RpcPacketFormatException
import com.elianfabian.lapisbt_rpc.model.CompleteBluetoothPacket
import com.elianfabian.lapisbt_rpc.model.LapisRpcPacket
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

internal object LapisPacketSerializer {

	private const val MAX_ARGUMENTS = 255
	private const val NULL_VALUE_LENGTH = -1
	private const val MIN_ARGUMENT_BYTES = Short.SIZE_BYTES + Int.SIZE_BYTES

	fun serialize(stream: OutputStream, packet: LapisRpcPacket) {
		val output = DataOutputStream(stream)
		output.writeInt(packet.requestId)

		when (packet) {
			is LapisRpcPacket.Request -> {
				output.writeUTF(packet.serviceName)
				output.writeUTF(packet.methodName)

				output.writeInt(packet.rawArguments.size)
				for ((key, value) in packet.rawArguments) {
					output.writeUTF(key)
					output.writeValue(value)
				}

				output.writeByteArray(packet.rawMetadata)
			}
			is LapisRpcPacket.Response -> {
				output.writeValue(packet.rawData)
			}
			is LapisRpcPacket.ErrorResponse -> {
				output.writeUTF(packet.message)
			}
			is LapisRpcPacket.Handshake -> {
				output.writeByteArray(packet.publicKey)
			}
			is LapisRpcPacket.FlowParameter -> {
				output.writeInt(packet.flowId)
				output.writeUTF(packet.parameterName)

				when (packet) {
					is LapisRpcPacket.FlowParameter.Emission -> {
						output.writeValue(packet.rawData)
					}
					is LapisRpcPacket.FlowParameter.Error -> {
						output.writeUTF(packet.message)
					}
					is LapisRpcPacket.FlowParameter.Collection,
					is LapisRpcPacket.FlowParameter.Completion,
					is LapisRpcPacket.FlowParameter.Cancellation,
						-> Unit
				}
			}
			is LapisRpcPacket.Cancellation,
			is LapisRpcPacket.Completion,
				-> Unit
		}
	}

	fun deserialize(type: CompleteBluetoothPacket.Type, stream: InputStream): LapisRpcPacket {
		val input = PacketInput(stream)
		val requestId = input.readInt()

		return when (type) {
			CompleteBluetoothPacket.Type.Request -> {
				val serviceName = input.readUTF()
				val methodName = input.readUTF()
				val argsSize = input.readInt()
				if (argsSize !in 0..MAX_ARGUMENTS || !input.hasBytes(argsSize * MIN_ARGUMENT_BYTES + Int.SIZE_BYTES)) {
					throw RpcPacketFormatException("Invalid RPC argument count: $argsSize")
				}

				val args = mutableMapOf<String, ByteArray?>()
				repeat(argsSize) {
					args[input.readUTF()] = input.readValue()
				}

				LapisRpcPacket.Request(
					requestId = requestId,
					serviceName = serviceName,
					methodName = methodName,
					rawArguments = args,
					rawMetadata = input.readByteArray(),
				)
			}
			CompleteBluetoothPacket.Type.Response -> {
				LapisRpcPacket.Response(
					requestId = requestId,
					rawData = input.readValue(),
				)
			}
			CompleteBluetoothPacket.Type.ErrorResponse -> {
				LapisRpcPacket.ErrorResponse(
					requestId = requestId,
					message = input.readUTF(),
				)
			}
			CompleteBluetoothPacket.Type.Cancellation -> {
				LapisRpcPacket.Cancellation(requestId)
			}
			CompleteBluetoothPacket.Type.Completion -> {
				LapisRpcPacket.Completion(requestId)
			}
			CompleteBluetoothPacket.Type.Handshake -> {
				LapisRpcPacket.Handshake(
					requestId = requestId,
					publicKey = input.readByteArray()
				)
			}
			CompleteBluetoothPacket.Type.FlowParameterCollection -> {
				LapisRpcPacket.FlowParameter.Collection(
					requestId = requestId,
					flowId = input.readInt(),
					parameterName = input.readUTF(),
				)
			}
			CompleteBluetoothPacket.Type.FlowParameterEmission -> {
				LapisRpcPacket.FlowParameter.Emission(
					requestId = requestId,
					flowId = input.readInt(),
					parameterName = input.readUTF(),
					rawData = input.readValue(),
				)
			}
			CompleteBluetoothPacket.Type.FlowParameterCompletion -> {
				LapisRpcPacket.FlowParameter.Completion(
					requestId = requestId,
					flowId = input.readInt(),
					parameterName = input.readUTF(),
				)
			}
			CompleteBluetoothPacket.Type.FlowParameterCancellation -> {
				LapisRpcPacket.FlowParameter.Cancellation(
					requestId = requestId,
					flowId = input.readInt(),
					parameterName = input.readUTF(),
				)
			}
			CompleteBluetoothPacket.Type.FlowParameterError -> {
				LapisRpcPacket.FlowParameter.Error(
					requestId = requestId,
					flowId = input.readInt(),
					parameterName = input.readUTF(),
					message = input.readUTF(),
				)
			}
		}
	}


	private fun DataOutputStream.writeByteArray(bytes: ByteArray) {
		writeInt(bytes.size)
		write(bytes)
	}

	private fun DataOutputStream.writeValue(bytes: ByteArray?) {
		if (bytes == null) writeInt(NULL_VALUE_LENGTH) else writeByteArray(bytes)
	}

	private class PacketInput(private val _source: InputStream) : DataInputStream(_source) {
		fun hasBytes(count: Int): Boolean = _source !is ByteArrayInputStream || count <= _source.available()

		fun readValue(): ByteArray? {
			val size = readInt()
			return if (size == NULL_VALUE_LENGTH) null else readByteArray(size)
		}

		fun readByteArray(): ByteArray = readByteArray(readInt())

		private fun readByteArray(size: Int): ByteArray {
			if (size !in 0..MAX_PAYLOAD_BYTES || !hasBytes(size)) {
				throw RpcPacketFormatException("Invalid RPC field length: $size")
			}
			return ByteArray(size).also { readFully(it) }
		}
	}
}
