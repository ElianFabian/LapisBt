package com.elianfabian.lapisbt_rpc.method_adapter.adapter

import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.debug
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.error
import com.elianfabian.lapisbt_rpc.exception.LapisRemoteException
import com.elianfabian.lapisbt_rpc.RpcMethodContract
import com.elianfabian.lapisbt_rpc.method_adapter.BluetoothDeviceRpc
import com.elianfabian.lapisbt_rpc.method_adapter.LapisMethodAdapter
import com.elianfabian.lapisbt_rpc.method_adapter.LapisServerService
import com.elianfabian.lapisbt_rpc.model.LapisRequest
import com.elianfabian.lapisbt_rpc.util.getSuspendReturnType
import com.elianfabian.lapisbt_rpc.util.isSuspend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.Continuation
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import java.lang.reflect.Type
import kotlin.time.Duration

internal class SuspendMethodAdapter(
	private val _bluetoothDeviceRpc: BluetoothDeviceRpc,
	private val _logger: LapisLogger,
	private val _callTimeout: Duration,
) : LapisMethodAdapter {

	private val _scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

	private val _pendingContinuationsByRequestId = ConcurrentHashMap<Int, Continuation<Any?>>()


	override fun dispose(cause: CancellationException) {
		_scope.cancel(cause)
		failPendingCalls(cause)
	}

	override fun getOutputType(method: Method): Type {
		return method.getSuspendReturnType()
	}

	override fun shouldIntercept(method: Method): Boolean = method.isSuspend()

	override fun functionCall(
		serviceName: String,
		contract: RpcMethodContract,
		args: Array<out Any?>?,
	): Any {
		@Suppress("UNCHECKED_CAST")
		val continuation = args.orEmpty().last() as Continuation<Any?>
		return try {

			val request = suspend {
				suspendCancellableCoroutine<Any?> { cancellableContinuation ->
					val requestId = _bluetoothDeviceRpc.registerClientRequest(contract.method)
					_pendingContinuationsByRequestId[requestId] = cancellableContinuation

					val sending = _scope.launch(start = CoroutineStart.LAZY) {
						_logger.debug(TAG) {
							"start sendRequest: $requestId"
						}
						try {
							_bluetoothDeviceRpc.sendRequest(
								requestId = requestId,
								serviceName = serviceName,
								contract = contract,
								args = args.orEmpty().dropLast(1).toTypedArray(),
							)
							_logger.debug(TAG) {
								"end sendRequest: $requestId"
							}
						}
						catch (e: Throwable) {
							_logger.error(TAG, e) {
								"Error sending request $requestId: ${e.message}"
							}
							_bluetoothDeviceRpc.retireClientRequest(requestId)
							_pendingContinuationsByRequestId.remove(requestId)?.resumeWithException(e)
						}
					}
					sending.invokeOnCompletion { cause ->
						if (cause != null) {
							_bluetoothDeviceRpc.retireClientRequest(requestId)
							_pendingContinuationsByRequestId.remove(requestId)?.resumeWithException(cause)
						}
					}

					cancellableContinuation.invokeOnCancellation { cause ->
						_logger.debug(TAG) {
							"Request(${_pendingContinuationsByRequestId.size}) $requestId cancelled. Cause: $cause"
						}
						if (_pendingContinuationsByRequestId.remove(requestId, cancellableContinuation) &&
							_bluetoothDeviceRpc.retireClientRequest(requestId)) {
							_bluetoothDeviceRpc.notifyClientCancellation(requestId, sending)
						}
					}
					sending.start()
				}
			}

			val rpcBlock = suspend { if (_callTimeout.isFinite()) withTimeout(_callTimeout) { request() } else request() }
			rpcBlock.startCoroutine(continuation)
			COROUTINE_SUSPENDED
		}
		catch (t: Throwable) {
			Dispatchers.Default.dispatch(continuation.context) {
				continuation.intercepted().resumeWithException(t)
			}
			COROUTINE_SUSPENDED
		}
	}

	override suspend fun onReceiveRequest(request: LapisRequest, server: LapisServerService) {
		try {
			val result = server.invokeSuspendMethod()

			_logger.debug(TAG) {
				"Received request ${request.requestId} ($request). Result: $result"
			}

			_bluetoothDeviceRpc.sendResult(
				requestId = request.requestId,
				result = result,
				declaredType = server.resultType,
			)

			_bluetoothDeviceRpc.sendEnd(requestId = request.requestId)
		}
		catch (e: Exception) {
			val failure = if (e is InvocationTargetException) e.targetException else e
			if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
			_logger.error(TAG, failure) {
				"Error processing request ${request.requestId}: ${failure.message}"
			}
			try {
				_bluetoothDeviceRpc.sendErrorMessage(request.requestId, failure.message ?: "Remote handler failed")
			}
			catch (cancellation: CancellationException) {
				throw cancellation
			}
			catch (sendFailure: Exception) {
				_logger.error(TAG, sendFailure) { "Failed to send error for request ${request.requestId}" }
			}
		}
	}

	override fun onEnd(requestId: Int) {
		_logger.debug(TAG) {
			"Request $requestId finished"
		}
		_pendingContinuationsByRequestId.remove(requestId)?.resumeWithException(
			LapisRemoteException("Remote call completed without a result")
		)
	}

	override fun onResult(requestId: Int, result: Any?) {
		_logger.debug(TAG) {
			"Received result for request $requestId: $result"
		}
		_pendingContinuationsByRequestId.remove(requestId)?.resume(result)
	}

	override fun onErrorMessage(requestId: Int, throwable: Throwable) {
		_logger.error(TAG) {
			"onErrorMessage($throwable)"
		}
		_pendingContinuationsByRequestId.remove(requestId)?.resumeWithException(throwable)
	}

	override suspend fun onAllRequestsFailed(throwable: Throwable) {
		_logger.error(TAG) {
			"onAllRequestsFailed resume with exception: $throwable | ${currentCoroutineContext()}"
		}
		failPendingCalls(throwable)
	}

	private fun failPendingCalls(throwable: Throwable) {
		_pendingContinuationsByRequestId.forEach { (requestId, continuation) ->
			if (_pendingContinuationsByRequestId.remove(requestId, continuation)) {
				continuation.resumeWithException(throwable)
			}
		}
	}


	companion object {
		private val TAG = SuspendMethodAdapter::class.simpleName!!
	}
}
