package com.elianfabian.lapisbt_rpc.method_adapter.adapter

import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.debug
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.error
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.verbose
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.LapisRequestInfoContext
import com.elianfabian.lapisbt_rpc.exception.RemoteCancellationException
import com.elianfabian.lapisbt_rpc.getLapisRequestInfo
import com.elianfabian.lapisbt_rpc.method_adapter.BluetoothDeviceRpc
import com.elianfabian.lapisbt_rpc.method_adapter.LapisMethodAdapter
import com.elianfabian.lapisbt_rpc.method_adapter.LapisServerService
import com.elianfabian.lapisbt_rpc.model.LapisRequest
import com.elianfabian.lapisbt_rpc.util.getFlowReturnType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

// TODO: it would be nice to be able to reuse this logic for flow parameters
internal class FlowMethodAdapter(
	private val deviceAddress: BluetoothDevice.Address,
	private val bluetoothDeviceRpc: BluetoothDeviceRpc,
	private val logger: LapisLogger,
) : LapisMethodAdapter {

	private val _scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

	private val _pendingChannelsByRequestId = ConcurrentHashMap<Int, SendChannel<Any?>>()
	private val _activeServerJobs = ConcurrentHashMap<Int, Job>()

	private val _flowEnd = Any()
	private data class FlowFailure(val cause: Throwable)


	override fun dispose() {
		val message = "Adapter for device '$deviceAddress' is being disposed"

		logger.verbose(TAG) {
			message
		}

		_scope.cancel(CancellationException(message))

		_activeServerJobs.forEach { (_, job) ->
			job.cancel(CancellationException(message))
		}
		_activeServerJobs.clear()
	}

	override fun getOutputType(method: Method): KClass<*> {
		return method.getFlowReturnType().kotlin
	}

	override fun shouldIntercept(method: Method): Boolean = method.returnType.kotlin == Flow::class

	override fun functionCall(
		requestId: Int,
		serviceInterface: Class<*>,
		method: Method,
		args: Array<out Any?>?,
	): Any {

		// We convert it to a SharedFlow so that we don't waste resources creating multiple requests
		// every time there's a new subscriber
		// We also set "started" to "SharingStarted.WhileSubscribed(stopTimeoutMillis = 0)" since we want
		// to immediately stop receiving values when the collection is canceled
		// The user of this library can call the "shareIn(...)" operator again and set the parameters
		// according to their needs
		return callbackFlow {
			_pendingChannelsByRequestId[requestId] = this@callbackFlow

			try {
				bluetoothDeviceRpc.sendRequest(
					requestId = requestId,
					serviceInterface = serviceInterface,
					method = method,
					args = args,
				)
				awaitClose()
			}
			finally {
				logger.debug(TAG) {
					"FlowMethodAdapter: Flow collection for request $requestId (${method.name}) is closing (isActive=$isActive)"
				}
				if (_pendingChannelsByRequestId.remove(requestId, this@callbackFlow)) {
					_scope.launch {
						try {
							bluetoothDeviceRpc.cancel(requestId = requestId)
						}
						catch (e: Exception) {
							logger.error(TAG, e) {
								"Failed to send cancellation for $requestId"
							}
						}
					}
				}
			}
		}
			.buffer(capacity = Int.MAX_VALUE)
			.catch { emit(FlowFailure(it)) }
			.shareIn(
				scope = _scope,
				started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0),
				replay = 0,
			).transformWhile { value ->
				when {
					value === _flowEnd -> false
					value is FlowFailure -> throw value.cause
					else -> {
						emit(value)
						true
					}
				}
			}
	}

	override suspend fun onReceiveRequest(request: LapisRequest, server: LapisServerService) {

		logger.debug(TAG) {
			"FlowMethodAdapter: Handling incoming Flow request for ${getLapisRequestInfo()}"
		}

		val job = _scope.launch(LapisRequestInfoContext(getLapisRequestInfo()), start = CoroutineStart.LAZY) {
			try {
				val flow = server.invokeMethod() as Flow<Any?>
				flow.collect { value ->
					bluetoothDeviceRpc.sendResult(requestId = request.requestId, result = value)
				}
				bluetoothDeviceRpc.sendEnd(requestId = request.requestId)
			}
			catch (e: Exception) {
				val failure = if (e is InvocationTargetException) e.targetException else e
				if (failure is CancellationException && !isActive) throw failure
				logger.error(TAG, failure) {
					"Error processing Flow request ${request.requestId}: ${failure.message}"
				}
				try {
					bluetoothDeviceRpc.sendErrorMessage(request.requestId, failure.message ?: "Remote handler failed")
				}
				catch (cancellation: CancellationException) {
					throw cancellation
				}
				catch (sendFailure: Exception) {
					logger.error(TAG, sendFailure) { "Failed to send error for request ${request.requestId}" }
				}
			}
		}

		_activeServerJobs[request.requestId] = job
		job.invokeOnCompletion {
			_activeServerJobs.remove(request.requestId, job)
		}

		job.join()
	}

	override fun onEnd(requestId: Int) {
		logger.debug(TAG) {
			"FlowMethodAdapter: Flow for request $requestId has ended"
		}

		val channel = _pendingChannelsByRequestId.remove(requestId)
		channel?.trySend(_flowEnd)
		channel?.close()
	}

	override fun onCancel(requestId: Int) {
		logger.debug(TAG) {
			"FlowMethodAdapter: Flow for request $requestId was cancelled"
		}

		// We force it to be a local exception so that we don't send a cancellation message to the client
		// Cancellation should happen from the client to the server and not the other way around
		_activeServerJobs.remove(requestId)?.cancel(RemoteCancellationException("Remote cancellation from device with address '$deviceAddress'"))
	}

	override fun onResult(requestId: Int, result: Any?) {
		logger.debug(TAG) {
			"FlowMethodAdapter: Received result for request $requestId: $result"
		}

		_pendingChannelsByRequestId[requestId]?.trySend(result)
	}

	override fun onErrorMessage(requestId: Int, throwable: Throwable) {
		logger.debug(TAG) {
			"FlowMethodAdapter: Error in Flow for request $requestId: ${throwable.message}"
		}
		_pendingChannelsByRequestId.remove(requestId)?.close(throwable)
	}

	override fun onDeviceDisconnected(deviceAddress: BluetoothDevice.Address) {
		val channels = _pendingChannelsByRequestId.values.toList()
		_pendingChannelsByRequestId.clear()
		channels.forEach {
			it.close(CancellationException("Device '$deviceAddress' disconnected"))
		}

		val jobs = _activeServerJobs.values.toList()
		_activeServerJobs.clear()
		jobs.forEach {
			it.cancel(CancellationException("Device '$deviceAddress' disconnected"))
		}
	}

	override suspend fun onAllRequestsFailed(throwable: Throwable) {
		val channels = _pendingChannelsByRequestId.values.toList()
		_pendingChannelsByRequestId.clear()
		channels.forEach {
			it.close(throwable)
		}

		val jobs = _activeServerJobs.values.toList()
		_activeServerJobs.clear()
		jobs.forEach {
			it.cancel(CancellationException("Internal error", throwable))
		}
	}


	companion object {
		private val TAG = FlowMethodAdapter::class.simpleName!!
	}
}
