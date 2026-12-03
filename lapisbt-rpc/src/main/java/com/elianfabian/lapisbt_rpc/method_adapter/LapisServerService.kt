package com.elianfabian.lapisbt_rpc.method_adapter

import java.lang.reflect.Type

internal interface LapisServerService {
	val resultType: Type
	public fun invokeMethod(): Any?
	public suspend fun invokeSuspendMethod(): Any?
}
