package com.elianfabian.lapisbt_rpc

import com.elianfabian.LapisBtRpcConfig
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.logger.LapisLogConfig
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import kotlin.reflect.KClass

/**
 * A remote procedure call (RPC) layer built on top of [LapisBt].
 *
 * This interface allows for high-level, type-safe communication between devices
 * using standard Kotlin interfaces. It abstracts away the complexities of
 * byte buffers, streams, and manual serialization.
 *
 * ### How it works:
 * 1. **Define** an interface with [@LapisRpc] and [@LapisMethod] annotations.
 * 2. **Server-side:** Register an implementation using [registerBluetoothServerService].
 * 3. **Client-side:** Obtain a proxy implementation using [getOrCreateBluetoothClientService]
 * to call methods remotely.
 */
public interface LapisBtRpc {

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
	 * Suspends until the service is registered for the given address.
	 * If already registered, returns immediately.
	 */
	public suspend fun awaitBluetoothServerServiceByName(deviceAddress: BluetoothDevice.Address, serviceName: String): Any

	public fun <T : Any> unregisterBluetoothServerService(deviceAddress: BluetoothDevice.Address, serviceInterface: KClass<T>)

	public fun <T : Any> unregisterBluetoothServerServicesByAddress(deviceAddress: BluetoothDevice.Address)

	/**
	 * Sets the encryption to be used for communication with the specified [deviceAddress].
	 *
	 * Once set, all outgoing packets will be encrypted and all incoming packets marked as
	 * encrypted will be decrypted using the provided [encryption].
	 * The setting is retained across connections for as long as this RPC instance is active.
	 *
	 * @param deviceAddress The MAC address of the remote device.
	 * @param encryption The encryption implementation to use, or null to disable encryption.
	 */
	public fun setEncryption(deviceAddress: BluetoothDevice.Address, encryption: LapisEncryption?)

	public val logConfig: LapisLogConfig

	/**
	 * Releases all resources held by this instance.
	 *
	 * Once called, this instance is no longer usable.
	 */
	public fun dispose()


	public companion object {

		/**
		 * Creates a new instance of [LapisBtRpc].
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
		): LapisBtRpc {
			return LapisBtRpcImpl(
				lapisBt = lapisBt,
				config = config,
				serializationStrategy = serializationStrategy?.withDefaultFallback() ?: DefaultSerializationStrategy,
				interceptor = interceptor ?: NoOpLapisInterceptor,
				metadataProvider = metadataProvider ?: NoOpLapisMetadataProvider,
				createPacketProcessor = createLapisPacketProcessor ?: { DefaultLapisPacketProcessor(logger) },
				logger = logger,
			)
		}
	}


	/**
	 * Lifecycle callbacks for monitoring the availability of RPC services.
	 */
	public interface Registered {
		/**
		 * Triggered when a remote RPC service is fully negotiated and ready to receive calls.
		 *
		 * At this point, [getOrCreateBluetoothClientService] is guaranteed to return a
		 * functional proxy for the specified address.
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
