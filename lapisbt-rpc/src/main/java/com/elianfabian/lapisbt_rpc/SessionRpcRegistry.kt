package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.method_adapter.BluetoothDeviceRpc
import com.elianfabian.lapisbt_rpc.method_adapter.SessionRpcTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

internal class SessionRpcRegistry(
	private val _logger: LapisLogger,
	private val _lock: Any,
	private val _createBridge: (
		session: LapisBtSession,
		encryption: LapisEncryption?,
		awaitServer: suspend (serviceName: String) -> RpcServerBinding,
		onTransportEnded: () -> Unit,
	) -> BluetoothDeviceRpc,
) {
	private var _disposed = false
	private val _peers = mutableMapOf<BluetoothDevice.Address, Connection>()
	private val _common = mutableMapOf<String, RpcServerBinding>()
	private val _active = MutableStateFlow<Map<BluetoothDevice.Address, LapisRpcConnection>>(emptyMap())
	private val _registered = MutableStateFlow<Map<String, KClass<*>>>(emptyMap())

	val connections = _active.asStateFlow()
	val registeredServers = _registered.asStateFlow()

	fun attach(session: LapisBtSession, encryption: LapisEncryption?): Connection = synchronized(_lock) {
		check(!_disposed) { "RPC is disposed" }
		check(session.isConnected) { "Cannot attach RPC to a disconnected session" }
		val address = session.remoteDevice.address
		_peers[address]?.let { previous ->
			if (previous.session === session) {
				return previous
			}
			check(!previous.session.isConnected) { "RPC is already attached to another live session for $address" }
			remove(previous)
		}
		check(owners.putIfAbsent(session, this) == null) { "RPC is already attached to this session" }
		val connection = try {
			Connection(session, encryption)
		}
		catch (e: Throwable) {
			owners.remove(session, this)
			throw e
		}
		_peers[address] = connection
		connection.refreshServers()
		_active.value = _peers.toMap()
		connection
	}

	fun connection(address: BluetoothDevice.Address): Connection = synchronized(_lock) {
		checkNotNull(_peers[address]?.takeIf { connection -> connection.session.isConnected }) { "No RPC session for $address" }
	}

	fun <T : Any> registerServer(service: KClass<T>, implementation: T): RpcRegistration = synchronized(_lock) {
		check(!_disposed) { "RPC is disposed" }
		val name = rpcServiceName(service)
		_peers.values.forEach { connection -> checkCompatible(connection.local[name], service, name) }
		register(_common, name, service, implementation) {
			_registered.value = _common.mapValues { (_, binding) -> binding.service }
			_peers.values.toList().forEach { connection -> connection.refreshServers() }
		}
	}

	fun <T : Any> getServerOrNull(service: KClass<T>): T? = synchronized(_lock) {
		_common[rpcServiceName(service)]?.asType(service)
	}

	fun getServerByName(name: String): Any = synchronized(_lock) {
		checkNotNull(_common[name]?.implementation) { "No common RPC server named '$name'" }
	}

	fun dispose() {
		val closing = synchronized(_lock) {
			if (_disposed) {
				return
			}
			_disposed = true
			val connections = _peers.values.toList()
			_peers.clear()
			connections.forEach { connection -> connection.stop() }
			_common.clear()
			_registered.value = emptyMap()
			_active.value = emptyMap()
			connections
		}
		if (closing.isEmpty()) {
			return
		}
		// A blocking RFCOMM read is released by closing the socket. Keep ownership until then.
		CoroutineScope(Dispatchers.IO).launch {
			closing.forEach { connection ->
				try {
					SessionRpcTransport(connection.session).disconnect()
				}
				catch (e: Exception) {
					_logger.error("SessionRpcRegistry", "Could not disconnect ${connection.address}", e)
				}
				finally {
					owners.remove(connection.session, this@SessionRpcRegistry)
				}
			}
		}
	}

	private fun remove(connection: Connection) {
		if (_peers[connection.address] !== connection) {
			return
		}
		_peers.remove(connection.address)
		connection.stop()
		owners.remove(connection.session, this)
		_active.value = _peers.toMap()
	}

	private fun <T : Any> register(
		registry: MutableMap<String, RpcServerBinding>,
		name: String,
		service: KClass<T>,
		implementation: T,
		onChange: () -> Unit,
	): RpcRegistration {
		val existing = registry[name]
		check(existing == null || (existing.service == service && existing.implementation === implementation)) {
			"RPC server '$name' is already registered"
		}
		val entry = existing ?: RpcServerBinding(service, implementation).also { binding ->
			registry[name] = binding
			onChange()
		}
		return RpcRegistration {
			synchronized(_lock) {
				if (registry[name] === entry) {
					registry.remove(name)
					onChange()
				}
			}
		}
	}

	private fun checkCompatible(server: RpcServerBinding?, service: KClass<*>, name: String) {
		check(server == null || server.service == service) { "RPC server '$name' has a different interface" }
	}

	private fun <T : Any> RpcServerBinding.asType(requested: KClass<T>): T? =
		if (service == requested) requested.java.cast(implementation) else null

	internal inner class Connection(
		override val session: LapisBtSession,
		encryption: LapisEncryption?,
	) : LapisRpcConnection {
		val address: BluetoothDevice.Address get() = session.remoteDevice.address
		private val _clients = mutableMapOf<String, Pair<KClass<*>, Any>>()
		val local = mutableMapOf<String, RpcServerBinding>()
		private val _effective = MutableStateFlow<Map<String, RpcServerBinding>?>(emptyMap())
		private val _names = MutableStateFlow<Map<String, KClass<*>>>(emptyMap())
		override val registeredServers = _names.asStateFlow()
		private val _bridge = _createBridge(session, encryption, ::awaitBinding) {
			synchronized(_lock) { remove(this) }
		}

		override fun <T : Any> getClient(service: KClass<T>): T = synchronized(_lock) {
			checkOpen()
			val name = rpcServiceName(service)
			val entry = _clients[name]
			check(entry == null || entry.first == service) { "RPC client '$name' has a different interface" }
			if (entry != null) {
				return checkNotNull(service.java.cast(entry.second))
			}
			createRpcClientProxy(service, _bridge).also { proxy -> _clients[name] = service to proxy }
		}

		override fun getClientByName(serviceName: String): Any = synchronized(_lock) {
			checkOpen()
			checkNotNull(_clients[serviceName]?.second) { "No RPC client named '$serviceName' for $address" }
		}

		override fun unregisterClient(service: KClass<*>) {
			synchronized(_lock) {
				checkOpen()
				val name = rpcServiceName(service)
				check(_clients[name]?.first == service) { "No RPC client named '$name' for $address" }
				_clients.remove(name)
			}
		}

		override fun clearClients() = synchronized(_lock) { _clients.clear() }

		override fun <T : Any> registerServer(service: KClass<T>, implementation: T): RpcRegistration = synchronized(_lock) {
			checkOpen()
			val name = rpcServiceName(service)
			checkCompatible(_common[name], service, name)
			register(local, name, service, implementation, ::refreshServers)
		}

		fun unregisterServer(service: KClass<*>) = synchronized(_lock) {
			checkOpen()
			val name = rpcServiceName(service)
			check(local[name]?.service == service) { "No session RPC server named '$name' for $address" }
			local.remove(name)
			refreshServers()
		}

		override fun clearServers() = synchronized(_lock) {
			local.clear()
			refreshServers()
		}

		override fun <T : Any> getServerOrNull(service: KClass<T>): T? =
			_effective.value?.get(rpcServiceName(service))?.asType(service)

		override fun getServerByName(serviceName: String): Any =
			checkNotNull(_effective.value?.get(serviceName)?.implementation) { "No RPC server named '$serviceName' for $address" }

		override suspend fun awaitServerByName(serviceName: String): Any = awaitBinding(serviceName).implementation

		private suspend fun awaitBinding(serviceName: String): RpcServerBinding {
			val servers = _effective.first { bindings -> bindings == null || bindings.containsKey(serviceName) }
			return servers?.getValue(serviceName) ?: throw CancellationException("RPC session to $address closed")
		}

		override fun setEncryption(encryption: LapisEncryption?) = synchronized(_lock) {
			checkOpen()
			_bridge.setEncryption(encryption)
		}

		fun refreshServers() {
			val previous = _effective.value ?: return
			val current = _common + local
			_effective.value = current
			_names.value = current.mapValues { (_, binding) -> binding.service }
			notifyChanges(previous, current)
		}

		fun stop() {
			val previous = _effective.value ?: return
			_effective.value = null
			_names.value = emptyMap()
			local.clear()
			_clients.clear()
			_bridge.dispose()
			notifyChanges(previous, emptyMap())
		}

		private fun notifyChanges(previous: Map<String, RpcServerBinding>, current: Map<String, RpcServerBinding>) {
			previous.forEach { (name, server) ->
				if (current[name]?.implementation !== server.implementation) notify(server) { onLapisServiceUnregistered(address) }
			}
			current.forEach { (name, server) ->
				if (previous[name]?.implementation !== server.implementation) notify(server) { onLapisServiceRegistered(address) }
			}
		}

		private fun notify(server: RpcServerBinding, callback: LapisBtRpc.Registered.() -> Unit) {
			val listener = server.implementation as? LapisBtRpc.Registered ?: return
			try {
				listener.callback()
			}
			catch (e: Exception) {
				_logger.error("SessionRpcRegistry", "RPC server callback failed for $address", e)
			}
		}

		private fun checkOpen() {
			check(_effective.value != null && session.isConnected) { "RPC session to $address is closed" }
		}
	}

	private companion object {
		val owners = ConcurrentHashMap<LapisBtSession, SessionRpcRegistry>()
	}
}
