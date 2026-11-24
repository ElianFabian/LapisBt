package com.elianfabian.lapisbt_rpc.method_adapter

import com.elianfabian.LapisBtRpcConfig
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.debug
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.error
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.verbose
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.warning
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.AutomaticEncryptionMarker
import com.elianfabian.lapisbt_rpc.DefaultLapisPacketProcessor
import com.elianfabian.lapisbt_rpc.LapisBtRpc
import com.elianfabian.lapisbt_rpc.LapisEncryption
import com.elianfabian.lapisbt_rpc.LapisInterceptor
import com.elianfabian.lapisbt_rpc.LapisMetadataProvider
import com.elianfabian.lapisbt_rpc.LapisPacketProcessor
import com.elianfabian.lapisbt_rpc.LapisRequestInfo
import com.elianfabian.lapisbt_rpc.LapisRequestInfoContext
import com.elianfabian.lapisbt_rpc.LapisSerializationStrategy
import com.elianfabian.lapisbt_rpc.RpcPacketFormatException
import com.elianfabian.lapisbt_rpc.annotation.LapisMetadata
import com.elianfabian.lapisbt_rpc.annotation.LapisMethod
import com.elianfabian.lapisbt_rpc.annotation.LapisParam
import com.elianfabian.lapisbt_rpc.annotation.LapisRpc
import com.elianfabian.lapisbt_rpc.exception.DeviceNotConnectedException
import com.elianfabian.lapisbt_rpc.exception.LapisEncryptionException
import com.elianfabian.lapisbt_rpc.exception.LapisHandshakeException
import com.elianfabian.lapisbt_rpc.exception.LapisRemoteException
import com.elianfabian.lapisbt_rpc.exception.RemoteCancellationException
import com.elianfabian.lapisbt_rpc.method_adapter.adapter.FlowMethodAdapter
import com.elianfabian.lapisbt_rpc.method_adapter.adapter.SuspendMethodAdapter
import com.elianfabian.lapisbt_rpc.model.CompleteBluetoothPacket
import com.elianfabian.lapisbt_rpc.model.LapisRequest
import com.elianfabian.lapisbt_rpc.model.LapisResponse
import com.elianfabian.lapisbt_rpc.model.LapisRpcPacket
import com.elianfabian.lapisbt_rpc.serializer.LapisPacketSerializer
import com.elianfabian.lapisbt_rpc.serializer.LapisSerializer
import com.elianfabian.lapisbt_rpc.util.LapisKeyExchange
import com.elianfabian.lapisbt_rpc.util.extractFirstGenericArgument
import com.elianfabian.lapisbt_rpc.util.invokeSuspend
import com.elianfabian.lapisbt_rpc.util.isSuspend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds

internal class BluetoothDeviceRpc(
	private val deviceAddress: BluetoothDevice.Address,
	private val config: LapisBtRpcConfig,
	private val lapisBt: LapisBt,
	private val lapisRpc: LapisBtRpc,
	private val interceptor: LapisInterceptor,
	private val packetProcessor: LapisPacketProcessor,
	private val serializationStrategy: LapisSerializationStrategy,
	private val metadataProvider: LapisMetadataProvider<Any?>,
	private val logger: LapisLogger,
	initialEncryption: LapisEncryption?,
) {
	private val _scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

	private val _disposed = AtomicBoolean()
	private val _isDisposed get() = _disposed.get()

	private val _clientRequests = ConcurrentHashMap<Int, ClientRequest>()
	private val _serverRequests = ConcurrentHashMap<Int, ServerRequest>()
	private val _nextId = AtomicInteger(0)

	private class ClientRequest(val method: Method) {
		val arguments = mutableMapOf<Int, OutgoingFlowArgument>()
	}

	private class OutgoingFlowArgument(val name: String, val source: Flow<*>) {
		var job: Job? = null
	}

	private inner class ServerRequest {
		lateinit var job: Job
		val arguments = ConcurrentHashMap<Int, IncomingFlowArgument>()
	}

	private inner class IncomingFlowArgument(
		private val requestId: Int,
		private val flowId: Int,
		val name: String,
		val serializer: LapisSerializer<*>,
	) {
		private val lock = Any()
		private val subscribers = mutableSetOf<SendChannel<Any?>>()
		private var collection: Job? = null
		private var cancellation: Job? = null
		private var closed = false
		private var disposed = false
		private var failure: Throwable? = null

		val values: Flow<Any?> = callbackFlow {
			val channel = this@callbackFlow
			val sending = synchronized(lock) {
				if (closed) {
					channel.close(failure)
					return@callbackFlow
				}
				subscribers.add(channel)
				collection ?: _scope.launch(start = CoroutineStart.LAZY) {
					try {
						interceptor.interceptOutgoingFlowParameterCollection(deviceAddress, requestId, flowId, name)
						currentCoroutineContext().ensureActive()
						sendPacket(LapisRpcPacket.FlowParameter.Collection(requestId, flowId, name))
					}
					catch (e: Throwable) {
						finish(e)
					}
				}.also { collection = it }
			}
			sending.start()
			awaitClose {
				val last = synchronized(lock) {
					subscribers.remove(channel)
					if (!closed && subscribers.isEmpty()) {
						closed = true
						collection = null
						true
					}
					else false
				}
				if (last) notifyCancellation(sending)
			}
		}

		fun emit(value: Any?) {
			val overflow = synchronized(lock) {
				subscribers.any {
					val result = it.trySend(value)
					result.isFailure && !result.isClosed
				}
			}
			if (overflow) stop(LapisRemoteException("Collector could not keep up with flow argument '$name'"))
		}

		fun stop(cause: Throwable) {
			finish(cause)?.let { notifyCancellation(it) }
		}

		fun finish(cause: Throwable? = null): Job? {
			val (sending, channels) = synchronized(lock) {
				if (closed) return null
				closed = true
				failure = cause
				val sending = collection
				collection = null
				sending to subscribers.toList().also { subscribers.clear() }
			}
			sending?.cancel()
			channels.forEach { it.close(cause) }
			return sending
		}

		fun dispose(cause: Throwable) {
			val notification = synchronized(lock) {
				disposed = true
				cancellation.also { cancellation = null }
			}
			notification?.cancel()
			finish(cause)
		}

		private fun notifyCancellation(sending: Job) {
			sending.cancel()
			val notification = _scope.launch(start = CoroutineStart.LAZY) {
				try {
					sending.join()
					interceptor.interceptOutgoingFlowParameterCancellation(deviceAddress, requestId, flowId, name)
					currentCoroutineContext().ensureActive()
					sendPacket(LapisRpcPacket.FlowParameter.Cancellation(requestId, flowId, name))
				}
				catch (e: CancellationException) {
					throw e
				}
				catch (e: Exception) {
					logger.error(TAG, e) { "Failed to cancel flow argument '$name' on request $requestId" }
				}
			}
			synchronized(lock) {
				if (disposed) notification.cancel() else cancellation = notification
			}
			notification.start()
		}
	}

	private val _handshakeLock = Any()
	@Volatile
	private var _handshake: Handshake? = null

	private class Handshake(val marker: AutomaticEncryptionMarker) {
		val started = AtomicBoolean()
		val sent = CompletableDeferred<Unit>()
		val ready = CompletableDeferred<LapisEncryption>()
		val keyPair by lazy { marker.keyPair ?: LapisKeyExchange.generateKeyPair() }
	}

	private val _returnTypeAdapters = listOf(
		SuspendMethodAdapter(
			bluetoothDeviceRpc = this,
			logger = logger,
		),
		FlowMethodAdapter(
			bluetoothDeviceRpc = this,
			logger = logger,
		)
	)


	init {
		if (initialEncryption != null) setEncryption(initialEncryption)
		logger.debug(TAG) {
			"$deviceAddress: Starting..."
		}
		_scope.launch {
			while (isActive && !_isDisposed) {
				try {
					lapisBt.sendData(deviceAddress) { stream ->
						packetProcessor.sendData(stream)
					}

					logger.debug(TAG) {
						"$deviceAddress: sendData failed - device is not connected. Waiting for connection..."
					}
					if (lapisBt.getRemoteDevice(deviceAddress).connectionState != BluetoothDevice.ConnectionState.Connected) {
						lapisBt.events.first { it is LapisBt.Event.OnDeviceConnected && it.device.address == deviceAddress }
					}
					else {
						// small delay to avoid a busy loop
						delay(100.milliseconds)
					}
				}
				catch (e: IllegalStateException) {
					if (_isDisposed) break
					throw e
				}
			}
		}
		_scope.launch {
			while (isActive && !_isDisposed) {
				try {
					lapisBt.receiveData(deviceAddress) { stream ->
						packetProcessor.receiveData(stream)
					}

					logger.debug(TAG) {
						"$deviceAddress: receiveData failed - device is not connected. Waiting for connection..."
					}
					if (lapisBt.getRemoteDevice(deviceAddress).connectionState != BluetoothDevice.ConnectionState.Connected) {
						lapisBt.events.first { it is LapisBt.Event.OnDeviceConnected && it.device.address == deviceAddress }
					}
					else {
						// small delay to avoid a busy loop
						delay(100.milliseconds)
					}
				}
				catch (e: IllegalStateException) {
					if (_isDisposed) break
					throw e
				}
			}
		}
		_scope.launch {
			try {
				for (completePacket in packetProcessor.remoteCompletePackets) {
					logger.verbose(TAG) {
						"$deviceAddress: Received complete packet with id ${completePacket.packetId}, type: ${completePacket.type}"
					}
					ensureActive()
					if (_handshake != null && packetProcessor.encryption == null && completePacket.type != CompleteBluetoothPacket.Type.Handshake) {
						throw LapisEncryptionException("Received application data before the encryption handshake completed")
					}
					val packet = try {
						LapisPacketSerializer.deserialize(completePacket.type, completePacket.payloadStream)
					}
					catch (e: IOException) {
						throw e as? RpcPacketFormatException ?: RpcPacketFormatException("Invalid RPC message", e)
					}
					processPacket(packet)
				}
				if (!_isDisposed) throw IOException("RPC packet reader closed unexpectedly")
			}
			catch (e: Throwable) {
				ensureActive()
				if (_isDisposed) return@launch
				val lastRequestId = _serverRequests.keys.lastOrNull()
				logger.error(TAG, e) {
					"Error in remoteCompletePackets loop($isActive): $lastRequestId"
				}
				internalAllRequestsFailed(e)
				if (!_isDisposed) {
					lapisBt.disconnectFromDevice(deviceAddress)
				}
			}
		}
	}

	private suspend fun internalAllRequestsFailed(throwable: Throwable) {
		synchronized(_handshakeLock) { _handshake?.ready?.completeExceptionally(throwable) }
		_serverRequests.values.forEach { it.job.cancel(CancellationException("RPC packet processing failed", throwable)) }
		_clientRequests.keys.forEach { retireClientRequest(it) }
		_returnTypeAdapters.forEach { it.onAllRequestsFailed(throwable) }
	}

	private suspend fun processPacket(packet: LapisRpcPacket) {
		logger.debug(TAG) {
			"processPacket($deviceAddress): $packet"
		}
		when (packet) {
			is LapisRpcPacket.Request -> launchServerRequest(packet)
			is LapisRpcPacket.Response -> processResponse(packet)
			is LapisRpcPacket.ErrorResponse -> processErrorResponse(packet)
			is LapisRpcPacket.Cancellation -> processCancellation(packet)
			is LapisRpcPacket.Completion -> processMethodExecutionEnd(packet)
			is LapisRpcPacket.Handshake -> processHandshake(packet)
			is LapisRpcPacket.FlowParameter.Collection -> processFlowParameterCollection(packet)
			is LapisRpcPacket.FlowParameter.Emission -> processFlowParameterEmission(packet)
			is LapisRpcPacket.FlowParameter.Cancellation -> processFlowParameterCancellation(packet)
			is LapisRpcPacket.FlowParameter.Completion -> processFlowParameterCompletion(packet)
			is LapisRpcPacket.FlowParameter.Error -> processFlowParameterError(packet)
		}
	}

	private fun launchServerRequest(packet: LapisRpcPacket.Request) {
		val serverRequest = ServerRequest()
		val job = _scope.launch(start = CoroutineStart.LAZY) {
			try {
				processRequest(packet, serverRequest)
			}
			catch (e: IOException) {
				logger.error(TAG, e) { "Invalid data for RPC request ${packet.requestId}" }
				sendErrorMessage(packet.requestId, "Invalid RPC request data")
			}
		}
		serverRequest.job = job
		if (_serverRequests.putIfAbsent(packet.requestId, serverRequest) != null) {
			job.cancel()
			return
		}
		job.invokeOnCompletion { cause ->
			_serverRequests.remove(packet.requestId, serverRequest)
			serverRequest.arguments.values.forEach {
				it.dispose(cause ?: CancellationException("RPC request completed"))
			}
		}
		job.start()
	}

	fun functionCall(
		proxy: Any,
		serviceInterface: Class<*>,
		method: Method,
		args: Array<out Any?>?,
	): Any {
		logger.debug(TAG) {
			"$deviceAddress: Proxy function call: ${method.name}(...)"
		}

		if (method.declaringClass == Any::class.java) {
			return when (method.name) {
				"toString" -> "${serviceInterface::class.simpleName}+Proxy[$deviceAddress]@${System.identityHashCode(proxy)}"
				"hashCode" -> System.identityHashCode(proxy)
				"equals" -> proxy === args?.get(0)
				else -> method.invoke(this, *args.orEmpty())
			}
		}

		if (_isDisposed || lapisBt.getRemoteDevice(deviceAddress).connectionState != BluetoothDevice.ConnectionState.Connected) {
			// TODO: Maybe we could add a configuration so we can choose to whether suspend or throw an exception
			throw DeviceNotConnectedException(deviceAddress)
		}

		val adapter = getMethodAdapter(method)

		val result = adapter.functionCall(
			serviceInterface = serviceInterface,
			method = method,
			args = args,
		)

		return result
	}

	fun registerClientRequest(method: Method): Int {
		val requestId = generateId()
		_clientRequests[requestId] = ClientRequest(method)
		return requestId
	}

	fun retireClientRequest(requestId: Int): Boolean = removeClientRequest(requestId) != null

	private fun removeClientRequest(requestId: Int): ClientRequest? {
		val request = _clientRequests.remove(requestId) ?: return null
		val argumentJobs = synchronized(request) {
			request.arguments.values.mapNotNull { it.job }.also { request.arguments.clear() }
		}
		argumentJobs.forEach { it.cancel() }
		return request
	}

	suspend fun sendRequest(
		requestId: Int,
		serviceInterface: Class<*>,
		method: Method,
		args: Array<out Any?>?,
	) {
		val serviceAnnotation = serviceInterface.getAnnotation(LapisRpc::class.java) ?: error("Service interface ${serviceInterface.name} is missing ${LapisRpc::class.simpleName} annotation")
		val serviceName = serviceAnnotation.name

		val methodAnnotation = method.getAnnotation(LapisMethod::class.java) ?: error("Method ${method.name} is missing ${LapisMethod::class.simpleName} annotation")
		val methodName = methodAnnotation.name

		val valueArgs = args.orEmpty().toList()

		// We have to remove the continuation parameter for suspend functions
		val methodParameterAnnotations = if (method.isSuspend()) {
			method.parameterAnnotations.dropLast(1)
		}
		else {
			method.parameterAnnotations.toList()
		}

		val parametersNames = methodParameterAnnotations.map { annotations ->
			val paramAnnotation = annotations.filterIsInstance<LapisParam>().firstOrNull() ?: error("All parameters of method ${method.name} must have ${LapisParam::class.simpleName} annotation")
			paramAnnotation.name
		}

		val argumentsByName = parametersNames.zip(valueArgs).toMap()

		val metadata = metadataProvider.createMetadataForOutgoingRequest(
			deviceAddress = deviceAddress,
			requestId = requestId,
			serviceName = serviceName,
			methodName = methodName,
			arguments = argumentsByName,
		)

		logger.debug(TAG) {
			"$deviceAddress: Preparing to send RPC request: $serviceName.$methodName(${argumentsByName.keys.joinToString()})"
		}

		val flowArguments = mutableMapOf<Int, OutgoingFlowArgument>()
		val request = LapisRpcPacket.Request(
			requestId = requestId,
			serviceName = serviceName,
			methodName = methodName,
			rawArguments = argumentsByName.mapValues { (parameterName, value) ->
				if (value is Flow<*>) {
					val flowId = generateId()
					flowArguments[flowId] = OutgoingFlowArgument(parameterName, value)

					val byteArrayOutputStream = ByteArrayOutputStream()
					val dataStream = DataOutputStream(byteArrayOutputStream)
					dataStream.writeInt(flowId)
					byteArrayOutputStream.toByteArray()
				}
				else {
					val byteArrayOutputStream = ByteArrayOutputStream()

					@Suppress("UNCHECKED_CAST")
					val serializer = serializationStrategy.serializerForClass(value?.let { it::class } ?: Nothing::class) as? LapisSerializer<Any?> ?: error("No serializer registered for type: ${value?.let { it::class.qualifiedName } ?: "null"}")
					serializer.serialize(byteArrayOutputStream, value)
					byteArrayOutputStream.toByteArray()
				}
			},
			rawMetadata = metadataProvider.serializeMetadata(metadata),
		)

		// TODO: we should rethink it to see if it actually makes sense
		val methodMetadataAnnotations = method.annotations.filter { it.javaClass.getAnnotation(LapisMetadata::class.java) != null }


		logger.verbose(TAG) {
			"Sending request with id ${request.requestId}, service: ${request.serviceName}, method: ${request.methodName}, arguments: ${request.rawArguments.keys.joinToString()}"
		}

		val interceptedRequest = LapisRequest(
			requestId = request.requestId,
			serviceName = request.serviceName,
			methodName = request.methodName,
			arguments = argumentsByName,
			metadata = metadata,
		)

		interceptor.interceptOutgoingRequest(deviceAddress = deviceAddress, request = interceptedRequest)

		currentCoroutineContext().ensureActive()
		val clientRequest = _clientRequests[requestId] ?: throw CancellationException("RPC request ended before sending")
		synchronized(clientRequest) {
			if (_clientRequests[requestId] !== clientRequest) throw CancellationException("RPC request ended before sending")
			clientRequest.arguments.putAll(flowArguments)
		}
		sendPacket(request, methodMetadataAnnotations)

		logger.verbose(TAG) {
			"Finished sending request with id ${request.requestId}"
		}
	}

	suspend fun sendResult(
		requestId: Int,
		result: Any?,
	) {
		@Suppress("UNCHECKED_CAST")
		val serializer = serializationStrategy.serializerForClass(if (result == null) Nothing::class else result::class) as? LapisSerializer<Any?> ?: error("No serializer registered for return type: ${result?.let { it::class.qualifiedName } ?: "null"}")
		val byteArrayOutputStream = ByteArrayOutputStream()
		serializer.serialize(byteArrayOutputStream, result)
		val serializedResult = byteArrayOutputStream.toByteArray()

		val response = LapisRpcPacket.Response(
			requestId = requestId,
			rawData = serializedResult,
		)

		val interceptedResponse = LapisResponse(
			requestId = requestId,
			data = result,
		)
		interceptor.interceptOutgoingResponse(deviceAddress = deviceAddress, response = interceptedResponse)

		sendPacket(response)
	}

	suspend fun sendEnd(requestId: Int) {
		interceptor.interceptOutgoingMethodExecutionEnd(deviceAddress = deviceAddress, requestId = requestId)
		sendPacket(LapisRpcPacket.Completion(requestId))
	}

	suspend fun sendErrorMessage(
		requestId: Int,
		message: String,
	) {
		logger.debug(TAG) {
			"$deviceAddress: Sending error response for request $requestId: $message"
		}
		interceptor.interceptOutgoingErrorMessage(deviceAddress = deviceAddress, requestId = requestId, message = message)
		sendPacket(LapisRpcPacket.ErrorResponse(requestId, message))
	}

	fun notifyClientCancellation(requestId: Int, sending: Job? = null) {
		sending?.cancel()
		_scope.launch {
			try {
				sending?.join()
				interceptor.interceptOutgoingCancellation(deviceAddress = deviceAddress, requestId = requestId)
				sendPacket(LapisRpcPacket.Cancellation(requestId))
			}
			catch (e: CancellationException) {
				throw e
			}
			catch (e: Exception) {
				logger.error(TAG, e) { "Failed to send cancellation for $requestId" }
			}
		}
	}

	fun setEncryption(encryption: LapisEncryption?) {
		synchronized(_handshakeLock) {
			val previous = _handshake
			if (encryption is AutomaticEncryptionMarker) {
				val handshake = Handshake(encryption)
				(packetProcessor as? DefaultLapisPacketProcessor)?.awaitNegotiatedEncryption = {
					withTimeoutOrNull(config.handshakeTimeout) { handshake.ready.await() }
						?: throw LapisEncryptionException("Received encrypted data without negotiating a session key")
				}
				packetProcessor.encryption = null
				_handshake = handshake
			}
			else {
				packetProcessor.encryption = encryption
				_handshake = null
				(packetProcessor as? DefaultLapisPacketProcessor)?.awaitNegotiatedEncryption = null
			}
			if (previous != null) failHandshake(previous, LapisHandshakeException("Encryption settings changed"))
		}
	}

	private suspend fun ensureEncryptionReady() {
		val handshake = _handshake ?: return
		if (!handshake.ready.isCompleted && handshake.started.compareAndSet(false, true)) {
			_scope.launch {
				try {
					withTimeout(config.handshakeTimeout) {
						sendHandshake(handshake)
						handshake.ready.await()
					}
				}
				catch (e: TimeoutCancellationException) {
					failHandshake(handshake, LapisHandshakeException("Encryption handshake timed out", e))
				}
				catch (e: CancellationException) {
					throw e
				}
				catch (e: Exception) {
					failHandshake(handshake, e)
				}
			}
		}
		handshake.ready.await()
	}

	private fun failHandshake(handshake: Handshake, cause: Exception) {
		val failure = cause as? LapisHandshakeException ?: LapisHandshakeException("Encryption handshake failed", cause)
		synchronized(_handshakeLock) {
			handshake.sent.completeExceptionally(failure)
			handshake.ready.completeExceptionally(failure)
		}
	}

	private suspend fun sendHandshake(handshake: Handshake) {
		sendPacket(LapisRpcPacket.Handshake(requestId = generateId(), publicKey = handshake.keyPair.public.encoded))
		handshake.sent.complete(Unit)
	}

	private suspend fun processHandshake(packet: LapisRpcPacket.Handshake) {
		val handshake = _handshake ?: return
		if (handshake.ready.isCompleted) return
		val marker = handshake.marker
		try {
			marker.pinnedPublicKeyHash?.let { expected ->
				val actual = MessageDigest.getInstance("SHA-256").digest(packet.publicKey)
				if (!MessageDigest.isEqual(expected, actual)) {
					throw LapisHandshakeException("Pinned public key verification failed")
				}
			}

			val sharedSecret = LapisKeyExchange.deriveSharedSecret(handshake.keyPair.private, packet.publicKey)
			val encryption = when {
				marker.factory != null -> marker.factory.invoke(sharedSecret)
				marker.deriveKey != null -> LapisEncryption.aesGcm(marker.deriveKey.invoke(sharedSecret))
				else -> LapisEncryption.fromSharedSecret(sharedSecret, marker.hkdfInfo ?: "LapisBT-RPC-v1")
			}

			if (handshake.started.compareAndSet(false, true)) {
				sendHandshake(handshake)
			}
			handshake.sent.await()
			synchronized(_handshakeLock) {
				if (_handshake !== handshake || handshake.ready.isCompleted) return
				packetProcessor.encryption = encryption
				handshake.ready.complete(encryption)
			}
			_scope.launch {
				interceptor.interceptHandshakeSuccess(
					deviceAddress = deviceAddress,
					remotePublicKeyBytes = packet.publicKey,
					sharedSecret = sharedSecret,
					sessionKey = encryption.sessionKey,
				)
			}
		}
		catch (e: CancellationException) {
			throw e
		}
		catch (e: Exception) {
			logger.error(TAG, e) { "Error processing handshake" }
			failHandshake(handshake, e)
		}
	}


	private suspend fun processRequest(rawRequest: LapisRpcPacket.Request, serverRequest: ServerRequest) {
		val serverImplementation = withTimeoutOrNull(config.serverServiceRegistrationTimeout) {
			lapisRpc.awaitBluetoothServerServiceByName(
				deviceAddress = deviceAddress,
				serviceName = rawRequest.serviceName,
			)
		}

		if (serverImplementation == null) {
			val message = "No server implementation found for service: ${rawRequest.serviceName} in device $deviceAddress after ${config.serverServiceRegistrationTimeout}"
			sendErrorMessage(requestId = rawRequest.requestId, message = message)
			return
		}

		logger.verbose(TAG) {
			"Found server implementation for service ${rawRequest.serviceName}: ${serverImplementation::class.qualifiedName}, impl: $serverImplementation"
		}

		val serviceInterface = serverImplementation::class.java.interfaces.firstOrNull { inter ->
			inter.getAnnotation(LapisRpc::class.java)?.name == rawRequest.serviceName
		} ?: run {
			val message = "No interface found for service: ${rawRequest.serviceName}"
			return withContext(Dispatchers.IO) {
				logger.verbose(TAG) {
					"Sending error response for request id ${rawRequest.requestId}, message: $message"
				}
				this@BluetoothDeviceRpc.sendPacket(LapisRpcPacket.ErrorResponse(requestId = rawRequest.requestId, message = message))
				logger.verbose(TAG) {
					"Finished sending error response with id ${rawRequest.requestId}"
				}
			}
		}

		// TODO: we could create a map for fast method lookup
		val method = serviceInterface.methods.firstOrNull { method ->
			val annotation = method.getAnnotation(LapisMethod::class.java)
			logger.verbose(TAG) {
				"Checking method ${method.name} with annotation ${annotation?.name} against request method name ${rawRequest.methodName}"
			}
			annotation?.name == rawRequest.methodName
		} ?: run {
			val message = "No method found with name ${rawRequest.methodName} in service ${rawRequest.serviceName}"
			return withContext(Dispatchers.IO) {
				logger.verbose(TAG) {
					"Sending error response for request id ${rawRequest.requestId}, message: $message"
				}
				this@BluetoothDeviceRpc.sendPacket(LapisRpcPacket.ErrorResponse(requestId = rawRequest.requestId, message = message))
				logger.verbose(TAG) {
					"Finished sending error response with id ${rawRequest.requestId}"
				}
			}
		}

		// We have to remove the last continuation parameter in suspend functions
		val methodParameterAnnotations = if (method.isSuspend()) {
			method.parameterAnnotations.dropLast(1)
		}
		else {
			method.parameterAnnotations.toList()
		}
		val parametersNames = methodParameterAnnotations.map { annotations ->
			val paramAnnotation = annotations.filterIsInstance<LapisParam>().firstOrNull() ?: error("All parameters of method ${method.name} must have ${LapisParam::class.simpleName} annotation")
			paramAnnotation.name
		}

		val missingParameters = mutableListOf<String>()
		logger.verbose(TAG) {
			"processRequest.parameterNames: $parametersNames | ${rawRequest.rawArguments.map { it.key to it.value.contentToString() }.toMap()}"
		}
		val orderedArgsByName = parametersNames.mapIndexedNotNull { index, name ->
			val valueBytes = rawRequest.rawArguments[name]
			if (valueBytes == null) {
				missingParameters.add(name)
				return@mapIndexedNotNull null
			}

			val valueType = method.parameterTypes[index].kotlin
			if (valueType == Flow::class) {
				val flowId = ByteArrayInputStream(valueBytes).use { stream ->
					val dataStream = DataInputStream(stream)
					dataStream.readInt()
				}

				logger.debug(TAG) {
					"$deviceAddress: Creating incoming Flow for parameter '$name' (ID: $flowId)"
				}

				val type = method.genericParameterTypes[index].extractFirstGenericArgument().kotlin
				val serializer = serializationStrategy.serializerForClass(type)
					?: throw IOException("No serializer for flow argument '$name' with element type $type")
				val incoming = IncomingFlowArgument(rawRequest.requestId, flowId, name, serializer)
				if (serverRequest.arguments.putIfAbsent(flowId, incoming) != null) {
					throw IOException("Duplicate flow argument ID $flowId")
				}
				name to incoming.values
			}
			else {
				val serializer = serializationStrategy.serializerForClass(valueType)
				logger.debug(TAG) {
					"processRequest.valueType: $valueType, $serializer, name: $name"
				}
				val valueStream = ByteArrayInputStream(valueBytes)

				name to serializer?.deserialize(valueStream)
			}
		}.toMap()

		if (missingParameters.isNotEmpty()) {
			val message = "Missing parameters from request ${rawRequest.requestId} for service ${rawRequest.serviceName}, and method ${rawRequest.methodName}: $missingParameters"

			withContext(Dispatchers.IO) {
				logger.verbose(TAG) {
					"Sending error response for request id ${rawRequest.requestId}, message: $message"
				}
				interceptor.interceptOutgoingErrorMessage(deviceAddress = deviceAddress, requestId = rawRequest.requestId, message = message)
				sendPacket(LapisRpcPacket.ErrorResponse(requestId = rawRequest.requestId, message = message))
				logger.verbose(TAG) {
					"Finished sending error response with id ${rawRequest.requestId}"
				}
			}

			logger.warning(TAG) {
				message
			}
			return
		}

		rawRequest.rawArguments.keys.forEach { clientParameterName ->
			if (clientParameterName !in parametersNames) {
				logger.warning(TAG) {
					"Client parameter '$clientParameterName' not defined in server method '${method.name}' with service name '${rawRequest.serviceName}'"
				}
			}
		}

		val metadata = metadataProvider.deserializeMetadata(rawRequest.rawMetadata)

		val request = LapisRequest(
			requestId = rawRequest.requestId,
			serviceName = rawRequest.serviceName,
			methodName = rawRequest.methodName,
			arguments = orderedArgsByName,
			metadata = metadata,
		)

		logger.verbose(TAG) {
			"processRequest: $request"
		}

		val adapter = getMethodAdapter(method)

		try {
			val requestInfo = LapisRequestInfo(
				deviceAddress = deviceAddress,
				request = request,
			)
			withContext(LapisRequestInfoContext(requestInfo)) {
				interceptor.interceptIncomingRequest(deviceAddress = deviceAddress, request = request)

				adapter.onReceiveRequest(
					request = request,
					server = object : LapisServerService {
						override fun invokeMethod(): Any? {
							return method.invoke(serverImplementation, *orderedArgsByName.values.toTypedArray())
						}

						override suspend fun invokeSuspendMethod(): Any? {
							return method.invokeSuspend(serverImplementation, *orderedArgsByName.values.toTypedArray())
						}
					}
				)
			}
		}
		catch (e: CancellationException) {
			logger.debug(TAG) {
				"$deviceAddress: RPC request ${request.requestId} was cancelled: ${e.message}"
			}
			throw e
		}
		catch (e: Throwable) {
			logger.debug(TAG) {
				"$deviceAddress: Unexpected error processing RPC request ${request.requestId}: ${e.message}"
			}
			val message = e.stackTraceToString()
			withContext(Dispatchers.IO) {
				logger.verbose(TAG) {
					"Sending error response for request id ${rawRequest.requestId}, message: $message"
				}
				interceptor.interceptOutgoingErrorMessage(deviceAddress = deviceAddress, requestId = rawRequest.requestId, message = message)
				sendPacket(LapisRpcPacket.ErrorResponse(requestId = rawRequest.requestId, message = message))
				logger.verbose(TAG) {
					"Finished sending error response with id ${rawRequest.requestId}"
				}
			}
			return
		}
		finally {
			logger.debug(TAG) {
				"$deviceAddress: Finished processing RPC request ${request.requestId}"
			}
		}
	}

	private suspend fun processResponse(response: LapisRpcPacket.Response) {
		val method = _clientRequests[response.requestId]?.method ?: return

		val adapter = getMethodAdapter(method)

		logger.verbose(TAG) {
			"Found pending method for response with id ${response.requestId}: ${method.name}, return type: ${method.returnType}, return type kotlin: ${method.returnType.kotlin}, generic return type: ${method.genericReturnType}"
		}

		val deserializedResult = try {
			val outputType = adapter.getOutputType(method)
			val serializer = serializationStrategy.serializerForClass(outputType)
				?: error("No serializer found for return type: $outputType")
			serializer.deserialize(ByteArrayInputStream(response.rawData))
		}
		catch (e: Exception) {
			currentCoroutineContext().ensureActive()
			if (retireClientRequest(response.requestId)) {
				val failure = LapisRemoteException("Invalid RPC response data for '${method.name}'").apply { initCause(e) }
				adapter.onErrorMessage(response.requestId, failure)
				notifyClientCancellation(response.requestId)
			}
			return
		}

		val lapisResponse = LapisResponse(
			requestId = response.requestId,
			data = deserializedResult,
		)

		adapter.onResult(
			requestId = response.requestId,
			result = deserializedResult,
		)

		interceptor.interceptIncomingResponse(deviceAddress = deviceAddress, response = lapisResponse)
	}

	private suspend fun processErrorResponse(errorResponse: LapisRpcPacket.ErrorResponse) {
		val method = removeClientRequest(errorResponse.requestId)?.method ?: return
		logger.verbose(TAG) {
			"Found pending method for error response with id ${errorResponse.requestId}: ${method.name}, return type: ${method.returnType}, return type kotlin: ${method.returnType.kotlin}, generic return type: ${method.genericReturnType}"
		}

		val adapter = getMethodAdapter(method)

		interceptor.interceptIncomingErrorMessage(
			deviceAddress = deviceAddress,
			requestId = errorResponse.requestId,
			message = errorResponse.message,
		)

		adapter.onErrorMessage(
			requestId = errorResponse.requestId,
			throwable = LapisRemoteException(message = errorResponse.message),
		)
	}

	private suspend fun processCancellation(cancellation: LapisRpcPacket.Cancellation) {
		val job = _serverRequests[cancellation.requestId]?.job ?: return

		interceptor.interceptIncomingCancellation(deviceAddress = deviceAddress, requestId = cancellation.requestId)
		job.cancel(RemoteCancellationException("Remote cancellation from device with address '$deviceAddress'"))
	}

	private suspend fun processMethodExecutionEnd(completion: LapisRpcPacket.Completion) {
		// Responses are processed in order by the receive loop. An empty flow has only a completion.
		val method = removeClientRequest(completion.requestId)?.method ?: return

		val adapter = getMethodAdapter(method)

		interceptor.interceptIncomingMethodExecutionEnd(deviceAddress = deviceAddress, requestId = completion.requestId)

		adapter.onEnd(requestId = completion.requestId)
	}

	private suspend fun processFlowParameterCollection(collection: LapisRpcPacket.FlowParameter.Collection) {
		val request = _clientRequests[collection.requestId] ?: return
		val job = synchronized(request) {
			val argument = request.arguments[collection.flowId] ?: return
			if (argument.name != collection.parameterName || argument.job != null) return
			_scope.launch(start = CoroutineStart.LAZY) {
				collectFlowArgument(collection, argument.source)
			}.also { argument.job = it }
		}
		job.invokeOnCompletion {
			synchronized(request) {
				request.arguments.remove(collection.flowId)
			}
		}
		job.start()
	}

	private suspend fun collectFlowArgument(collection: LapisRpcPacket.FlowParameter.Collection, source: Flow<*>) {
		val (requestId, flowId, name) = collection
		try {
			interceptor.interceptIncomingFlowParameterCollection(deviceAddress, requestId, flowId, name)
			source.collect { sendFlowParameterEmission(requestId, flowId, name, it) }
			interceptor.interceptOutgoingFlowParameterCompletion(deviceAddress, requestId, flowId, name)
			sendPacket(LapisRpcPacket.FlowParameter.Completion(requestId, flowId, name))
		}
		catch (e: Throwable) {
			currentCoroutineContext().ensureActive()
			val message = e.message ?: "Flow argument producer failed"
			try {
				interceptor.interceptOutgoingFlowParameterError(deviceAddress, requestId, flowId, name, message)
				sendPacket(LapisRpcPacket.FlowParameter.Error(requestId, flowId, name, message))
			}
			catch (failure: CancellationException) {
				throw failure
			}
			catch (failure: Exception) {
				logger.error(TAG, failure) { "Failed to send error for flow argument '$name' on request $requestId" }
			}
		}
	}

	private fun findIncomingFlowArgument(packet: LapisRpcPacket.FlowParameter): IncomingFlowArgument? {
		return _serverRequests[packet.requestId]?.arguments?.get(packet.flowId)?.takeIf {
			it.name == packet.parameterName
		}
	}

	private fun processFlowParameterEmission(emission: LapisRpcPacket.FlowParameter.Emission) {
		val argument = findIncomingFlowArgument(emission) ?: return
		val value = try {
			argument.serializer.deserialize(ByteArrayInputStream(emission.rawData))
		}
		catch (e: Exception) {
			argument.stop(e)
			return
		}
		argument.emit(value)
		_scope.launch {
			interceptor.interceptIncomingFlowParameterEmission(
				deviceAddress, emission.requestId, emission.flowId, emission.parameterName, value
			)
		}
	}

	private fun processFlowParameterCancellation(cancellation: LapisRpcPacket.FlowParameter.Cancellation) {
		val (requestId, flowId, name) = cancellation
		val request = _clientRequests[requestId] ?: return
		val argument = synchronized(request) {
			if (request.arguments[flowId]?.name != name) return
			request.arguments.remove(flowId)
		}
		argument?.job?.cancel(RemoteCancellationException("Remote peer stopped collecting flow argument '$name'"))
		_scope.launch {
			interceptor.interceptIncomingFlowParameterCancellation(deviceAddress, requestId, flowId, name)
		}
	}

	private fun processFlowParameterCompletion(completion: LapisRpcPacket.FlowParameter.Completion) {
		findIncomingFlowArgument(completion)?.finish()
		_scope.launch {
			interceptor.interceptIncomingFlowParameterCompletion(
				deviceAddress, completion.requestId, completion.flowId, completion.parameterName
			)
		}
	}

	private fun processFlowParameterError(error: LapisRpcPacket.FlowParameter.Error) {
		findIncomingFlowArgument(error)?.finish(LapisRemoteException(error.message))
		_scope.launch {
			interceptor.interceptIncomingFlowParameterError(
				deviceAddress, error.requestId, error.flowId, error.parameterName, error.message
			)
		}
	}

	private suspend fun sendFlowParameterEmission(
		requestId: Int,
		flowId: Int,
		parameterName: String,
		value: Any?,
	) {
		logger.verbose(TAG) {
			"sendArgumentEmission for flow $flowId, value: $value"
		}

		@Suppress("UNCHECKED_CAST")
		val serializer = serializationStrategy.serializerForClass(if (value == null) Nothing::class else value::class) as? LapisSerializer<Any?> ?: error("No serializer registered for type: ${value?.let { it::class.qualifiedName } ?: "null"}")

		val byteArrayOutputStream = ByteArrayOutputStream()
		serializer.serialize(byteArrayOutputStream, value)
		val serializedValue = byteArrayOutputStream.toByteArray()

		val emission = LapisRpcPacket.FlowParameter.Emission(
			requestId = requestId,
			flowId = flowId,
			parameterName = parameterName,
			rawData = serializedValue,
		)

		interceptor.interceptOutgoingFlowParameterEmission(
			deviceAddress = deviceAddress,
			requestId = requestId,
			flowId = flowId,
			parameterName = parameterName,
			value = value
		)

		sendPacket(emission)
	}

	private suspend fun sendPacket(
		packet: LapisRpcPacket,
		methodMetadataAnnotations: List<Annotation> = emptyList(),
	) {
		// A check for the marker because we only have to send a handshake for automatic encryption
		if (packet !is LapisRpcPacket.Handshake) {
			ensureEncryptionReady()
		}

		val byteArrayOutputStream = ByteArrayOutputStream()
		LapisPacketSerializer.serialize(byteArrayOutputStream, packet)

		packetProcessor.sendPacketData(
			type = packet.toType().byteValue,
			payload = byteArrayOutputStream.toByteArray(),
			methodMetadataAnnotations = methodMetadataAnnotations,
		)
	}

	private fun LapisRpcPacket.toType(): CompleteBluetoothPacket.Type = when (this) {
		is LapisRpcPacket.Request -> CompleteBluetoothPacket.Type.Request
		is LapisRpcPacket.Response -> CompleteBluetoothPacket.Type.Response
		is LapisRpcPacket.ErrorResponse -> CompleteBluetoothPacket.Type.ErrorResponse
		is LapisRpcPacket.Cancellation -> CompleteBluetoothPacket.Type.Cancellation
		is LapisRpcPacket.Completion -> CompleteBluetoothPacket.Type.Completion
		is LapisRpcPacket.Handshake -> CompleteBluetoothPacket.Type.Handshake
		is LapisRpcPacket.FlowParameter.Collection -> CompleteBluetoothPacket.Type.FlowParameterCollection
		is LapisRpcPacket.FlowParameter.Emission -> CompleteBluetoothPacket.Type.FlowParameterEmission
		is LapisRpcPacket.FlowParameter.Cancellation -> CompleteBluetoothPacket.Type.FlowParameterCancellation
		is LapisRpcPacket.FlowParameter.Completion -> CompleteBluetoothPacket.Type.FlowParameterCompletion
		is LapisRpcPacket.FlowParameter.Error -> CompleteBluetoothPacket.Type.FlowParameterError
	}

	private fun getMethodAdapter(method: Method): LapisMethodAdapter {
		return _returnTypeAdapters.firstOrNull { it.shouldIntercept(method) } ?: error("No adapter found for method: $method")
	}

	fun dispose(cause: CancellationException = CancellationException("RPC connection to '$deviceAddress' closed")) {
		if (!_disposed.compareAndSet(false, true)) {
			return
		}

		logger.debug(TAG) {
			"$deviceAddress: Disposing instance (hash: ${hashCode()})..."
		}
		synchronized(_handshakeLock) {
			_handshake?.sent?.cancel(cause)
			_handshake?.ready?.completeExceptionally(cause)
		}
		packetProcessor.dispose()

		_scope.cancel(cause)

		_returnTypeAdapters.forEach { it.dispose(cause) }
		_clientRequests.keys.forEach { retireClientRequest(it) }
	}

	private fun generateId() = _nextId.getAndIncrement()

	companion object {
		private val TAG = BluetoothDeviceRpc::class.simpleName!!
	}
}
