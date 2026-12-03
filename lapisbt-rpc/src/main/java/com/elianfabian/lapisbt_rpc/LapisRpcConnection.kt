package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt.LapisBtSession
import kotlinx.coroutines.flow.StateFlow
import kotlin.reflect.KClass

/**
 * RPC bound to one Bluetooth session. Attach the new session after reconnecting and obtain fresh
 * client proxies from the new connection.
 */
public interface LapisRpcConnection {
	/** The Bluetooth session used for transport, including the remote device identity. */
	public val session: LapisBtSession

	/** Local services available to this peer by RPC name, including common servers. */
	public val registeredServers: StateFlow<Map<String, KClass<*>>>

	/** Returns a cached proxy or creates one for calling [service] on the remote peer. */
	public fun <T : Any> getClient(service: KClass<T>): T

	/**
	 * Returns a proxy previously created by [getClient], using its RPC service name.
	 * @throws IllegalStateException if the proxy is absent or the connection is closed.
	 */
	public fun getClientByName(serviceName: String): Any

	/** Removes the cached proxy for [service]. */
	public fun unregisterClient(service: KClass<*>)

	/** Removes all cached proxies for this connection. */
	public fun clearClients()

	/**
	 * Exposes [implementation] to this peer. A connection-specific server takes precedence over
	 * a common server for the same service. Close the returned registration to remove it.
	 */
	public fun <T : Any> registerServer(service: KClass<T>, implementation: T): RpcRegistration

	/** Returns the local implementation available to this peer, or null if absent. */
	public fun <T : Any> getServerOrNull(service: KClass<T>): T?

	/**
	 * Returns the local implementation available to this peer under [serviceName].
	 * @throws IllegalStateException if the service is absent.
	 */
	public fun getServerByName(serviceName: String): Any

	/**
	 * Returns the local implementation under [serviceName], suspending until it is registered if
	 * necessary. The wait is cancelled when this connection closes. Use a coroutine timeout if
	 * the caller needs its own deadline.
	 */
	public suspend fun awaitServerByName(serviceName: String): Any

	/** Removes the registrations specific to this connection. */
	public fun clearServers()

	/** Changes this session's encryption. Both endpoints must coordinate when to switch. */
	public fun setEncryption(encryption: LapisEncryption?)
}

/**
 * Handle for a local service registration. [close] unregisters that instance and can be called
 * repeatedly. Use `use` for a scoped registration or retain the handle to unregister it later.
 */
public fun interface RpcRegistration : AutoCloseable {
	override fun close()
}

public inline fun <reified T : Any> LapisRpcConnection.getClient(): T = getClient(T::class)

public inline fun <reified T : Any> LapisRpcConnection.unregisterClient(): Unit = unregisterClient(T::class)

public inline fun <reified T : Any> LapisRpcConnection.registerServer(implementation: T): RpcRegistration =
	registerServer(T::class, implementation)

public inline fun <reified T : Any> LapisRpcConnection.getServerOrNull(): T? = getServerOrNull(T::class)
