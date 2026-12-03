package com.elianfabian.lapisbt_rpc

import com.elianfabian.LapisBtRpcConfig
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.logger.LapisLogConfig
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.annotation.LapisMethod
import com.elianfabian.lapisbt_rpc.annotation.LapisRpc
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.reflect.KClass
import kotlin.time.Duration

private val _noExplicitConnections = MutableStateFlow<Map<BluetoothDevice.Address, LapisRpcConnection>>(emptyMap()).asStateFlow()
private val _noCommonServers = MutableStateFlow<Map<String, KClass<*>>>(emptyMap()).asStateFlow()

/**
 * A remote procedure call (RPC) layer built on top of [LapisBt].
 *
 * This interface allows for high-level, type-safe communication between devices
 * using standard Kotlin interfaces. It abstracts away the complexities of
 * byte buffers, streams, and manual serialization.
 *
 * Define a service interface with [LapisRpc] and [LapisMethod]. In session mode, attach the
 * connected or accepted Bluetooth session on each peer. Register a local server with
 * [registerServer] or [LapisRpcConnection.registerServer], and call the remote implementation
 * through a proxy obtained from [LapisRpcConnection.getClient].
 *
 * The factory that receives a [LapisBt] instance starts RPC automatically and uses the
 * address-based API.
 */
public interface LapisBtRpc {
	/** Live RPC connections indexed by the remote device address. */
	public val connections: StateFlow<Map<BluetoothDevice.Address, LapisRpcConnection>> get() = _noExplicitConnections

	/** Common servers indexed by their RPC service name. */
	public val registeredServers: StateFlow<Map<String, KClass<*>>> get() = _noCommonServers

	/**
	 * Starts RPC on a live [session] in explicit session mode. Attaching the same live session
	 * again returns its existing connection. After reconnecting, attach the new session.
	 *
	 * Pass [encryption] to configure encryption before RPC packets are exchanged.
	 */
	public fun attach(session: LapisBtSession, encryption: LapisEncryption? = null): LapisRpcConnection =
		throw UnsupportedOperationException("This RPC implementation does not support explicit sessions")

	/**
	 * Makes [implementation] available to current and future attached sessions. Close the
	 * returned registration to remove it from those sessions.
	 */
	public fun <T : Any> registerServer(service: KClass<T>, implementation: T): RpcRegistration =
		throw UnsupportedOperationException("This RPC implementation does not support common servers")

	/** Returns the common local implementation of [service], or null if absent. */
	public fun <T : Any> getServerOrNull(service: KClass<T>): T? = null

	/** Returns the common local implementation under [serviceName], or throws if absent. */
	public fun getServerByName(serviceName: String): Any = error("No common RPC server named '$serviceName'")

	/**
	 * Returns a proxy implementation of [serviceInterface] for the specified [deviceAddress].
	 *
	 * Calling methods on the returned object will serialize the arguments and
	 * transmit them to the remote device for execution.
	 *
	 * @param deviceAddress The MAC address of the remote server.
	 * @param serviceInterface The interface class annotated with [@LapisRpc].
	 * @return A proxy instance of [T].
	 */
	public fun <T : Any> getOrCreateBluetoothClientService(deviceAddress: BluetoothDevice.Address, serviceInterface: KClass<T>): T

	public fun getBluetoothClientServiceByName(deviceAddress: BluetoothDevice.Address, serviceName: String): Any

	public fun <T : Any> unregisterBluetoothClientService(deviceAddress: BluetoothDevice.Address, serviceInterface: KClass<T>)

	public fun <T : Any> unregisterBluetoothServiceClientsByAddress(deviceAddress: BluetoothDevice.Address)

	/**
	 * Registers a local implementation of an RPC interface to handle incoming requests.
	 *
	 * Once registered, any calls from the [deviceAddress] targeting this [serviceInterface]
	 * will be routed to the provided [server] instance.
	 *
	 * @param deviceAddress The MAC address of the device allowed to call this server.
	 * @param server The concrete implementation of the RPC logic.
	 * @param serviceInterface The interface class that defines the contract.
	 */
	public fun <T : Any> registerBluetoothServerService(deviceAddress: BluetoothDevice.Address, server: T, serviceInterface: KClass<T>)

	public fun getBluetoothServerServiceByName(deviceAddress: BluetoothDevice.Address, serviceName: String): Any

	/**
	 * Returns the local implementation registered for the given address, suspending if necessary.
	 * Use a coroutine timeout if the caller needs a deadline for this lookup.
	 */
	public suspend fun awaitBluetoothServerServiceByName(deviceAddress: BluetoothDevice.Address, serviceName: String): Any

	public fun <T : Any> unregisterBluetoothServerService(deviceAddress: BluetoothDevice.Address, serviceInterface: KClass<T>)

	public fun <T : Any> unregisterBluetoothServerServicesByAddress(deviceAddress: BluetoothDevice.Address)

	/**
	 * Sets the encryption for [deviceAddress] when using the automatic, address-based API.
	 *
	 * Once set, all outgoing packets will be encrypted and all incoming packets marked as
	 * encrypted will be decrypted using the provided [encryption].
	 * The setting is retained across connections for as long as this RPC instance is active.
	 * For explicit sessions, use [attach] or [LapisRpcConnection.setEncryption].
	 *
	 * @param deviceAddress The MAC address of the remote device.
	 * @param encryption The encryption implementation to use, or null to disable encryption.
	 */
	public fun setEncryption(deviceAddress: BluetoothDevice.Address, encryption: LapisEncryption?)

	public val logConfig: LapisLogConfig

	/**
	 * Releases all resources held by this instance.
	 * Explicitly attached sessions are disconnected as part of asynchronous transport cleanup.
	 *
	 * Once called, this instance is no longer usable.
	 */
	public fun dispose()


	public companion object {
		/**
		 * Creates an instance that starts RPC only on sessions passed to [attach].
		 * [callTimeout] bounds a unary call or the time waiting for the next flow value.
		 */
		public fun newInstance(
			config: LapisBtRpcConfig = LapisBtRpcConfig(),
			serializationStrategy: LapisSerializationStrategy? = null,
			interceptor: LapisInterceptor? = null,
			metadataProvider: LapisMetadataProvider<Any?>? = null,
			createLapisPacketProcessor: ((deviceAddress: BluetoothDevice.Address) -> LapisPacketProcessor)? = null,
			logger: LapisLogger = LapisLogger.android(),
			callTimeout: Duration = Duration.INFINITE,
		): LapisBtRpc = create(null, config, serializationStrategy, interceptor, metadataProvider, createLapisPacketProcessor, logger, callTimeout)

		/**
		 * Creates an instance that starts RPC automatically for devices connected through [lapisBt].
		 *
		 * To ensure state consistency, you should maintain a single instance of this interface
		 * throughout your application's lifecycle.
		 *
		 * The default packet processor supports up to 4 MiB of serialized payload per message.
		 */
		public fun newInstance(
			lapisBt: LapisBt,
			config: LapisBtRpcConfig = LapisBtRpcConfig(),
			serializationStrategy: LapisSerializationStrategy? = null,
			interceptor: LapisInterceptor? = null,
			metadataProvider: LapisMetadataProvider<Any?>? = null,
			createLapisPacketProcessor: ((deviceAddress: BluetoothDevice.Address) -> LapisPacketProcessor)? = null,
			logger: LapisLogger = LapisLogger.android(),
		): LapisBtRpc = create(lapisBt, config, serializationStrategy, interceptor, metadataProvider, createLapisPacketProcessor, logger, Duration.INFINITE)

		private fun create(
			lapisBt: LapisBt?,
			config: LapisBtRpcConfig,
			serializationStrategy: LapisSerializationStrategy?,
			interceptor: LapisInterceptor?,
			metadataProvider: LapisMetadataProvider<Any?>?,
			createLapisPacketProcessor: ((deviceAddress: BluetoothDevice.Address) -> LapisPacketProcessor)?,
			logger: LapisLogger,
			callTimeout: Duration,
		): LapisBtRpc {
			require(callTimeout > Duration.ZERO) { "RPC call timeout must be positive" }
			return LapisBtRpcImpl(
				_lapisBt = lapisBt,
				_config = config,
				_serializationStrategy = serializationStrategy?.withDefaultFallback() ?: DefaultSerializationStrategy,
				_interceptor = interceptor ?: NoOpLapisInterceptor,
				_metadataProvider = metadataProvider ?: NoOpLapisMetadataProvider,
				_createPacketProcessor = createLapisPacketProcessor ?: { DefaultLapisPacketProcessor(logger) },
				_logger = logger,
				callTimeout = callTimeout,
			)
		}
	}


	/**
	 * Local lifecycle callbacks for a registered server implementation.
	 */
	public interface Registered {
		/**
		 * Triggered when this local implementation is made available to the specified device.
		 */
		public fun onLapisServiceRegistered(deviceAddress: BluetoothDevice.Address)

		/**
		 * Triggered when an RPC service becomes unavailable.
		 *
		 * This occurs if:
		 * 1. The service is manually removed via [unregisterBluetoothServerService].
		 * 2. The underlying [LapisBt] connection to the device is lost.
		 * 3. The [LapisBtRpc] instance is disposed.
		 */
		public fun onLapisServiceUnregistered(deviceAddress: BluetoothDevice.Address)
	}
}

public inline fun <reified T : Any> LapisBtRpc.registerServer(implementation: T): RpcRegistration =
	registerServer(T::class, implementation)

public inline fun <reified T : Any> LapisBtRpc.getServerOrNull(): T? = getServerOrNull(T::class)


public inline fun <reified T : Any> LapisBtRpc.getOrCreateBluetoothClientService(deviceAddress: BluetoothDevice.Address): T =
	getOrCreateBluetoothClientService(deviceAddress, T::class)

public inline fun <reified T : Any> LapisBtRpc.unregisterBluetoothClientService(deviceAddress: BluetoothDevice.Address) {
	unregisterBluetoothClientService(deviceAddress, T::class)
}

public inline fun <reified T : Any> LapisBtRpc.registerBluetoothServerService(deviceAddress: BluetoothDevice.Address, server: T) {
	registerBluetoothServerService(deviceAddress, server, T::class)
}

public inline fun <reified T : Any> LapisBtRpc.unregisterBluetoothServerService(deviceAddress: BluetoothDevice.Address) {
	unregisterBluetoothServerService(deviceAddress, T::class)
}
