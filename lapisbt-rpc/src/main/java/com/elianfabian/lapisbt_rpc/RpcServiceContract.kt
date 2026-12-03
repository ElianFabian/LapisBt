package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt_rpc.annotation.LapisMethod
import com.elianfabian.lapisbt_rpc.annotation.LapisParam
import com.elianfabian.lapisbt_rpc.annotation.LapisRpc
import com.elianfabian.lapisbt_rpc.util.isSuspend
import kotlinx.coroutines.flow.Flow
import java.lang.reflect.Method
import java.lang.reflect.Type
import kotlin.reflect.KClass

internal class RpcServiceContract(service: KClass<*>) {
	val serviceClass = service.java
	val serviceName = rpcServiceName(service)
	val methods: Map<String, RpcMethodContract> = buildMap {
		for (method in serviceClass.methods) {
			if (method.isBridge) {
				continue
			}
			val wireName = method.getAnnotation(LapisMethod::class.java)?.name ?: continue
			require(wireName.isNotBlank()) { "RPC method ${method.name} on '$serviceName' has a blank name" }
			val suspendCall = method.isSuspend()
			require(suspendCall || method.returnType == Flow::class.java) {
				"RPC method '$serviceName.$wireName' must be suspend or return Flow"
			}
			val parameters = method.parameterAnnotations.dropLast(if (suspendCall) 1 else 0)
			val names = parameters.mapIndexed { index, annotations ->
				val parameter = annotations.filterIsInstance<LapisParam>().singleOrNull()
				require(parameter != null && parameter.name.isNotBlank()) {
					"RPC method '$serviceName.$wireName' requires @LapisParam with a name on argument ${index + 1}"
				}
				parameter.name
			}
			require(names.toSet().size == names.size) { "RPC method '$serviceName.$wireName' has duplicate argument names" }
			val contract = RpcMethodContract(method, wireName, names, method.genericParameterTypes.take(names.size))
			require(put(wireName, contract) == null) { "RPC service '$serviceName' has duplicate method name '$wireName'" }
		}
	}
	private val _methodsByDeclaration = methods.values.associateBy { contract -> contract.method }

	fun methodFor(declaration: Method): RpcMethodContract = _methodsByDeclaration[declaration]
		?: error("Method ${declaration.name} on '$serviceName' is not declared as an RPC method")
}

internal class RpcMethodContract(
	val method: Method,
	val name: String,
	val parameterNames: List<String>,
	val parameterTypes: List<Type>,
)

internal class RpcServerBinding(val service: KClass<*>, val implementation: Any) {
	val contract = RpcServiceContract(service)
}

internal fun rpcServiceName(service: KClass<*>): String {
	require(service.java.isInterface) { "RPC service ${service.qualifiedName} must be an interface" }
	val annotation = requireNotNull(service.java.getAnnotation(LapisRpc::class.java)) {
		"RPC service ${service.qualifiedName} must be annotated with @LapisRpc"
	}
	require(annotation.name.isNotBlank()) { "RPC service ${service.qualifiedName} has a blank name" }
	return annotation.name
}
