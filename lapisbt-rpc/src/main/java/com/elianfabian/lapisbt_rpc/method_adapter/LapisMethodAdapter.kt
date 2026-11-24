package com.elianfabian.lapisbt_rpc.method_adapter

import com.elianfabian.lapisbt_rpc.model.LapisRequest
import java.lang.reflect.Method
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

internal interface LapisMethodAdapter {

	fun getOutputType(method: Method): KClass<*>

	fun shouldIntercept(method: Method): Boolean

	fun functionCall(
		requestId: Int,
		serviceInterface: Class<*>,
		method: Method,
		args: Array<out Any?>?,
	): Any

	suspend fun onReceiveRequest(request: LapisRequest, server: LapisServerService)

	fun onCancel(requestId: Int)

	/**
	 * Can be called more than once
	 */
	fun onResult(requestId: Int, result: Any?)

	fun onEnd(requestId: Int)

	fun onErrorMessage(requestId: Int, throwable: Throwable)

	suspend fun onAllRequestsFailed(throwable: Throwable)

	fun dispose(cause: CancellationException)
}
