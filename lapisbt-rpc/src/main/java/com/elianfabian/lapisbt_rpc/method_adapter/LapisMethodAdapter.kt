package com.elianfabian.lapisbt_rpc.method_adapter

import com.elianfabian.lapisbt_rpc.model.LapisRequest
import com.elianfabian.lapisbt_rpc.RpcMethodContract
import java.lang.reflect.Method
import java.lang.reflect.Type
import kotlin.coroutines.cancellation.CancellationException

internal interface LapisMethodAdapter {

	fun getOutputType(method: Method): Type

	fun shouldIntercept(method: Method): Boolean

	fun functionCall(
		serviceName: String,
		contract: RpcMethodContract,
		args: Array<out Any?>?,
	): Any

	suspend fun onReceiveRequest(request: LapisRequest, server: LapisServerService)

	/**
	 * Can be called more than once
	 */
	fun onResult(requestId: Int, result: Any?)

	fun onEnd(requestId: Int)

	fun onErrorMessage(requestId: Int, throwable: Throwable)

	suspend fun onAllRequestsFailed(throwable: Throwable)

	fun dispose(cause: CancellationException)
}
