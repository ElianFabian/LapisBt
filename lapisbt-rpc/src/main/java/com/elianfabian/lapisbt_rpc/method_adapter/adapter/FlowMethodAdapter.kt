package com.elianfabian.lapisbt_rpc.method_adapter.adapter

import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.debug
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.error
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

// TODO: it would be nice to be able to reuse this logic for flow parameters
internal class FlowMethodAdapter(
	private val bluetoothDeviceRpc: BluetoothDeviceRpc,
	private val logger: LapisLogger,
) : LapisMethodAdapter {

	private val _scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

	private val _callsLock = Any()
	private val _callsByRequestId = mutableMapOf<Int, ActiveCall>()
	private var _failure: Throwable? = null

	private class SharedCall {
		var active: ActiveCall? = null
	}

	private class ActiveCall(val requestId: Int, val sharedCall: SharedCall, val sending: Job) {
		val subscribers = mutableSetOf<SendChannel<Any?>>()
	}

	override fun dispose(cause: CancellationException) {
		finishPendingFlows(cause)
		_scope.cancel(cause)
	}

	override fun getOutputType(method: Method): KClass<*> {
		return method.getFlowReturnType().kotlin
	}

	override fun shouldIntercept(method: Method): Boolean = method.returnType.kotlin == Flow::class

	override fun functionCall(
		serviceInterface: Class<*>,
		method: Method,
		args: Array<out Any?>?,
	): Flow<Any?> {
		val sharedCall = SharedCall()
		return callbackFlow {
			// Concurrent collectors share the live call. A later collection starts a new one.
			val call = synchronized(_callsLock) {
				_failure?.let { throw it }
				val activeCall = sharedCall.active ?: run {
					val requestId = bluetoothDeviceRpc.registerClientRequest(method)
					val sending = _scope.launch(start = CoroutineStart.LAZY) {
						try {
							bluetoothDeviceRpc.sendRequest(requestId, serviceInterface, method, args)
						}
						catch (e: Throwable) {
							finishCall(requestId, e)
						}
					}
					ActiveCall(requestId, sharedCall, sending).also {
						sharedCall.active = it
						_callsByRequestId[requestId] = it
					}
				}
				activeCall.subscribers.add(this@callbackFlow)
				activeCall
			}

			call.sending.start()
			awaitClose {
				val cancelCall = synchronized(_callsLock) {
					call.subscribers.remove(this@callbackFlow)
					if (call.sharedCall.active !== call || call.subscribers.isNotEmpty()) {
						false
					}
					else {
						removeCall(call)
						bluetoothDeviceRpc.retireClientRequest(call.requestId)
					}
				}
				if (cancelCall) {
					bluetoothDeviceRpc.notifyClientCancellation(call.requestId, call.sending)
				}
			}
		}.buffer(capacity = Int.MAX_VALUE)
	}

	override suspend fun onReceiveRequest(request: LapisRequest, server: LapisServerService) {

		logger.debug(TAG) {
			"FlowMethodAdapter: Handling incoming Flow request for ${getLapisRequestInfo()}"
		}

		try {
			val flow = server.invokeMethod() as Flow<Any?>
			flow.collect { value ->
				bluetoothDeviceRpc.sendResult(requestId = request.requestId, result = value)
			}
			bluetoothDeviceRpc.sendEnd(requestId = request.requestId)
		}
		catch (e: Exception) {
			val failure = if (e is InvocationTargetException) e.targetException else e
			if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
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

	override fun onEnd(requestId: Int) {
		finishCall(requestId)
	}

	override fun onResult(requestId: Int, result: Any?) {
		synchronized(_callsLock) {
			_callsByRequestId[requestId]?.subscribers?.forEach { it.trySend(result) }
		}
	}

	override fun onErrorMessage(requestId: Int, throwable: Throwable) {
		finishCall(requestId, throwable)
	}

	override suspend fun onAllRequestsFailed(throwable: Throwable) {
		finishPendingFlows(throwable)
	}

	private fun finishCall(requestId: Int, cause: Throwable? = null) {
		val subscribers = synchronized(_callsLock) {
			val call = _callsByRequestId[requestId] ?: return
			removeCall(call)
			bluetoothDeviceRpc.retireClientRequest(requestId)
			call.subscribers.toList()
		}
		subscribers.forEach { it.close(cause) }
	}

	private fun removeCall(call: ActiveCall) {
		_callsByRequestId.remove(call.requestId)
		call.sharedCall.active = null
	}

	private fun finishPendingFlows(cause: Throwable) {
		val requestIds = synchronized(_callsLock) {
			_failure = cause
			_callsByRequestId.keys.toList()
		}
		requestIds.forEach { finishCall(it, cause) }
	}

	companion object {
		private val TAG = FlowMethodAdapter::class.simpleName!!
	}
}
