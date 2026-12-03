package com.elianfabian.lapisbt_rpc

import com.elianfabian.LapisBtRpcConfig
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.logger.LapisLogConfig
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.annotation.LapisRpc
import com.elianfabian.lapisbt_rpc.method_adapter.AddressRpcTransport
import com.elianfabian.lapisbt_rpc.method_adapter.BluetoothDeviceRpc
import com.elianfabian.lapisbt_rpc.method_adapter.SessionRpcTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.time.Duration

internal class LapisBtRpcImpl(
	private val _config: LapisBtRpcConfig,
	private val _lapisBt: LapisBt?,
	private val _serializationStrategy: LapisSerializationStrategy,
	private val _interceptor: LapisInterceptor,
	private val _metadataProvider: LapisMetadataProvider<Any?>,
	private val _createPacketProcessor: (deviceAddress: BluetoothDevice.Address) -> LapisPacketProcessor,
	private val _logger: LapisLogger,
	callTimeout: Duration,
) : LapisBtRpc {

	override val logConfig: LapisLogConfig get() = _logger

	private val _scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

	private val _bluetoothClientServicesByAddress = ConcurrentHashMap<BluetoothDevice.Address, ConcurrentHashMap<KClass<*>, Any>>()
	private val _bluetoothServerServiceByAddress = ConcurrentHashMap<BluetoothDevice.Address, ConcurrentHashMap<KClass<*>, RpcServerBinding>>()
	private val _bluetoothDeviceRpcByAddress = ConcurrentHashMap<BluetoothDevice.Address, BluetoothDeviceRpc>()
	private val _encryptionByAddress = mutableMapOf<BluetoothDevice.Address, LapisEncryption>()
	private val _peerLock = Any()
	private val _sessionRegistry = SessionRpcRegistry(_logger, _peerLock) { session, encryption, awaitServer, onTransportEnded ->
		val address = session.remoteDevice.address
		BluetoothDeviceRpc(
			_deviceAddress = address,
			_config = _config,
			_transport = SessionRpcTransport(session),
			_awaitServer = awaitServer,
			_serializationStrategy = _serializationStrategy,
			_interceptor = _interceptor,
			_metadataProvider = _metadataProvider,
			_packetProcessor = _createPacketProcessor(address),
			_logger = _logger,
			initialEncryption = encryption,
			callTimeout = callTimeout,
			_onTransportEnded = onTransportEnded,
		)
	}
	override val connections = _sessionRegistry.connections
	override val registeredServers = _sessionRegistry.registeredServers

	private val _serviceWaiters = ConcurrentHashMap<Pair<BluetoothDevice.Address, String>, MutableList<CompletableDeferred<RpcServerBinding>>>()

	@Volatile
	private var _isDisposed = false


	init {
		if (_lapisBt != null) {
			_lapisBt.connectedDevices.value.forEach { device ->
				getOrCreateBluetoothDeviceRpc(device.address)
			}
			_scope.launch {
				_lapisBt.events.collect { event ->
					when (event) {
						is LapisBt.Event.OnDeviceConnected -> getOrCreateBluetoothDeviceRpc(event.device.address)
						is LapisBt.Event.OnDeviceDisconnected -> handleDeviceDisconnected(event.device.address)
						else -> Unit
					}
				}
			}
		}
	}

	override fun attach(session: LapisBtSession, encryption: LapisEncryption?): LapisRpcConnection {
		checkExplicitMode()
		return _sessionRegistry.attach(session, encryption)
	}

	override fun <T : Any> registerServer(service: KClass<T>, implementation: T): RpcRegistration {
		checkExplicitMode()
		return _sessionRegistry.registerServer(service, implementation)
	}

	override fun <T : Any> getServerOrNull(service: KClass<T>): T? = _sessionRegistry.getServerOrNull(service)
	override fun getServerByName(serviceName: String): Any = _sessionRegistry.getServerByName(serviceName)

	private fun checkExplicitMode() {
		checkIsNotDisposed()
		check(_lapisBt == null) { "Create LapisBtRpc without a LapisBt instance to use explicit sessions" }
	}


	override fun <T : Any> getOrCreateBluetoothClientService(deviceAddress: BluetoothDevice.Address, serviceInterface: KClass<T>): T {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			return _sessionRegistry.connection(deviceAddress).getClient(serviceInterface)
		}

		if (!serviceInterface.java.isInterface) {
			throw IllegalArgumentException("Service ${serviceInterface.qualifiedName} must be an interface")
		}
		if (serviceInterface.java.getAnnotation(LapisRpc::class.java) == null) {
			throw IllegalArgumentException("Service interface ${serviceInterface.qualifiedName} must be annotated with @LapisRpc")
		}

		val clientApisByClass = _bluetoothClientServicesByAddress[deviceAddress]
		if (clientApisByClass != null) {
			val clientService = clientApisByClass[serviceInterface]
			if (clientService != null) {
				@Suppress("UNCHECKED_CAST")
				return clientService as T
			}
		}

		val bluetoothDeviceRpc = getOrCreateBluetoothDeviceRpc(deviceAddress)

		val newClientService = createRpcClientProxy(serviceInterface, bluetoothDeviceRpc)

		val clientServiceByClass = _bluetoothClientServicesByAddress.getOrPut(deviceAddress) {
			ConcurrentHashMap<KClass<*>, Any>()
		}
		clientServiceByClass[serviceInterface] = newClientService

		return newClientService
	}

	override fun getBluetoothClientServiceByName(deviceAddress: BluetoothDevice.Address, serviceName: String): Any {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			return _sessionRegistry.connection(deviceAddress).getClientByName(serviceName)
		}

		val clientServicesByClass = _bluetoothClientServicesByAddress[deviceAddress] ?: throw IllegalStateException("There's no client service registered for address '$deviceAddress'")
		clientServicesByClass.entries.forEach { (serviceInterface, clientService) ->
			val annotation = serviceInterface.java.getAnnotation(LapisRpc::class.java) ?: error("Service interface ${serviceInterface.qualifiedName} is missing @${LapisRpc::class.simpleName} annotation")
			if (annotation.name == serviceName) {
				return clientService
			}
		}

		throw IllegalStateException("There's no client service registered for address '$deviceAddress' and service name '$serviceName'")
	}

	override fun <T : Any> unregisterBluetoothClientService(deviceAddress: BluetoothDevice.Address, serviceInterface: KClass<T>) {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			_sessionRegistry.connection(deviceAddress).unregisterClient(serviceInterface)
			return
		}

		val clientServices = _bluetoothClientServicesByAddress[deviceAddress] ?: throw IllegalStateException("There's no client service registered for address '$deviceAddress'")
		if (clientServices.remove(serviceInterface) == null) {
			throw IllegalStateException("There's no client service registered for address '$deviceAddress' and interface $serviceInterface")
		}

		tryCleanupResources(deviceAddress)
	}

	override fun <T : Any> unregisterBluetoothServiceClientsByAddress(deviceAddress: BluetoothDevice.Address) {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			return _sessionRegistry.connection(deviceAddress).clearClients()
		}

		if (_bluetoothClientServicesByAddress.remove(deviceAddress) == null) {
			throw IllegalStateException("There's no client services registered for address '$deviceAddress'")
		}

		tryCleanupResources(deviceAddress)
	}

	override fun <T : Any> registerBluetoothServerService(deviceAddress: BluetoothDevice.Address, server: T, serviceInterface: KClass<T>) {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			_sessionRegistry.connection(deviceAddress).registerServer(serviceInterface, server)
			return
		}

		if (!serviceInterface.java.isInterface) {
			throw IllegalArgumentException("Service interface ${serviceInterface.qualifiedName} must be an interface")
		}
		if (serviceInterface.java.getAnnotation(LapisRpc::class.java) == null) {
			throw IllegalArgumentException("Service interface ${serviceInterface.qualifiedName} must be annotated with @${LapisRpc::class.simpleName}")
		}

		val serverApiByClass = _bluetoothServerServiceByAddress.getOrPut(deviceAddress) {
			ConcurrentHashMap<KClass<*>, RpcServerBinding>()
		}
		val existingServerApi = serverApiByClass[serviceInterface]
		if (existingServerApi != null) {
			if (existingServerApi.implementation !== server) {
				throw IllegalStateException("Server $existingServerApi for address $deviceAddress and interface $serviceInterface already registered")
			}
		}
		else {
			val binding = RpcServerBinding(serviceInterface, server)
			serverApiByClass[serviceInterface] = binding

			val key = deviceAddress to binding.contract.serviceName
			_serviceWaiters.remove(key)?.forEach { waiter ->
				waiter.complete(binding)
			}

			if (server is LapisBtRpc.Registered) {
				server.onLapisServiceRegistered(deviceAddress)
			}
		}

		getOrCreateBluetoothDeviceRpc(deviceAddress)
	}

	override fun getBluetoothServerServiceByName(deviceAddress: BluetoothDevice.Address, serviceName: String): Any {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			return _sessionRegistry.connection(deviceAddress).getServerByName(serviceName)
		}
		return getAddressServer(deviceAddress, serviceName).implementation
	}

	private fun getAddressServer(deviceAddress: BluetoothDevice.Address, serviceName: String): RpcServerBinding {
		checkIsNotDisposed()
		val serverServices = _bluetoothServerServiceByAddress[deviceAddress] ?: throw IllegalStateException("There's no server service registered for address '$deviceAddress'")
		return serverServices.values.firstOrNull { binding -> binding.contract.serviceName == serviceName }
			?: error("There's no server service registered for address '$deviceAddress' and service name '$serviceName'")
	}

	override suspend fun awaitBluetoothServerServiceByName(deviceAddress: BluetoothDevice.Address, serviceName: String): Any {
		if (_lapisBt == null) {
			return _sessionRegistry.connection(deviceAddress).awaitServerByName(serviceName)
		}
		return awaitAddressServer(deviceAddress, serviceName).implementation
	}

	private suspend fun awaitAddressServer(deviceAddress: BluetoothDevice.Address, serviceName: String): RpcServerBinding {
		try {
			return getAddressServer(deviceAddress, serviceName)
		}
		catch (e: Exception) {
			_logger.error(TAG, e)
		}

		val deferred = CompletableDeferred<RpcServerBinding>()
		val key = deviceAddress to serviceName

		_serviceWaiters.getOrPut(key) { Collections.synchronizedList(mutableListOf()) }.add(deferred)

		try {
			val serverService = getAddressServer(deviceAddress, serviceName)
			deferred.complete(serverService)
		}
		catch (e: Exception) {
			_logger.error(TAG, e)
		}

		return try {
			deferred.await()
		}
		finally {
			_serviceWaiters[key]?.remove(deferred)
		}
	}

	override fun <T : Any> unregisterBluetoothServerService(deviceAddress: BluetoothDevice.Address, serviceInterface: KClass<T>) {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			return _sessionRegistry.connection(deviceAddress).unregisterServer(serviceInterface)
		}

		val serverServices = _bluetoothServerServiceByAddress[deviceAddress] ?: throw IllegalStateException("There's no server service registered for address '$deviceAddress'")
		val server = serverServices.remove(serviceInterface)?.implementation ?: throw IllegalStateException("There's no server service registered for address '$deviceAddress' and interface $serviceInterface")

		if (server is LapisBtRpc.Registered) {
			server.onLapisServiceUnregistered(deviceAddress)
		}

		tryCleanupResources(deviceAddress)
	}

	override fun <T : Any> unregisterBluetoothServerServicesByAddress(deviceAddress: BluetoothDevice.Address) {
		checkIsNotDisposed()
		if (_lapisBt == null) {
			return _sessionRegistry.connection(deviceAddress).clearServers()
		}

		val removedServicesMap = _bluetoothServerServiceByAddress.remove(deviceAddress)
			?: throw IllegalStateException("There's no server services registered for address '$deviceAddress'")

		removedServicesMap.values.forEach { binding ->
			val server = binding.implementation
			if (server is LapisBtRpc.Registered) {
				server.onLapisServiceUnregistered(deviceAddress)
			}
		}

		tryCleanupResources(deviceAddress)
	}

	override fun setEncryption(deviceAddress: BluetoothDevice.Address, encryption: LapisEncryption?) {
		synchronized(_peerLock) {
			checkIsNotDisposed()
			check(_lapisBt != null) { "Configure encryption in attach or on the RPC connection" }
			if (encryption == null) {
				_encryptionByAddress.remove(deviceAddress)
			}
			else {
				_encryptionByAddress[deviceAddress] = encryption
			}
			_bluetoothDeviceRpcByAddress[deviceAddress]?.setEncryption(encryption)
		}
	}

	override fun dispose() {
		val bridges = synchronized(_peerLock) {
			if (_isDisposed) return
			_isDisposed = true
			_encryptionByAddress.clear()
			_bluetoothDeviceRpcByAddress.values.toList().also { _bluetoothDeviceRpcByAddress.clear() }
		}

		_scope.cancel()
		_sessionRegistry.dispose()
		bridges.forEach { it.dispose() }

		_bluetoothClientServicesByAddress.clear()

		_bluetoothServerServiceByAddress.forEach { (deviceAddress, serversByClass) ->
			serversByClass.forEach { (_, binding) ->
				val server = binding.implementation
				if (server is LapisBtRpc.Registered) {
					server.onLapisServiceUnregistered(deviceAddress)
				}
			}
		}
		_bluetoothServerServiceByAddress.clear()
	}


	private fun getOrCreateBluetoothDeviceRpc(deviceAddress: BluetoothDevice.Address): BluetoothDeviceRpc = synchronized(_peerLock) {
		checkIsNotDisposed()
		_bluetoothDeviceRpcByAddress.getOrPut(deviceAddress) {
			val packetProcessor = _createPacketProcessor(deviceAddress)

			BluetoothDeviceRpc(
				_deviceAddress = deviceAddress,
				_config = _config,
				_transport = AddressRpcTransport(checkNotNull(_lapisBt), deviceAddress),
				_awaitServer = { name -> awaitAddressServer(deviceAddress, name) },
				_serializationStrategy = _serializationStrategy,
				_interceptor = _interceptor,
				_metadataProvider = _metadataProvider,
				_packetProcessor = packetProcessor,
				_logger = _logger,
				initialEncryption = _encryptionByAddress[deviceAddress],
			)
		}
	}

	private fun tryCleanupResources(deviceAddress: BluetoothDevice.Address) {
		val hasClients = _bluetoothClientServicesByAddress[deviceAddress]?.isNotEmpty() == true
		val hasServers = _bluetoothServerServiceByAddress[deviceAddress]?.isNotEmpty() == true
		val isConnected = checkNotNull(_lapisBt).connectedDevices.value.any { device -> device.address == deviceAddress }

		if (!hasClients && !hasServers && !isConnected) {
			val bridge = _bluetoothDeviceRpcByAddress.remove(deviceAddress)

			bridge?.dispose()

			_bluetoothClientServicesByAddress.remove(deviceAddress)
			_bluetoothServerServiceByAddress.remove(deviceAddress)
		}
	}

	private fun handleDeviceDisconnected(deviceAddress: BluetoothDevice.Address) {
		val bridge = synchronized(_peerLock) {
			_bluetoothClientServicesByAddress.remove(deviceAddress)
			_bluetoothDeviceRpcByAddress.remove(deviceAddress)
		}
		bridge?.dispose(CancellationException("Device '$deviceAddress' disconnected"))
	}

	private fun checkIsNotDisposed() {
		check(!_isDisposed) {
			"Can't call any method in ${LapisBtRpc::class.qualifiedName} since it's already disposed"
		}
	}

	companion object {
		private val TAG = LapisBtRpcImpl::class.java.simpleName
	}
}

internal fun <T : Any> createRpcClientProxy(service: KClass<T>, bridge: BluetoothDeviceRpc): T {
	val contract = RpcServiceContract(service)
	val proxy = Proxy.newProxyInstance(
		service.java.classLoader,
		arrayOf(service.java),
		BluetoothApiClientInvocationHandler(bridge, contract),
	)
	return checkNotNull(service.java.cast(proxy))
}


private class BluetoothApiClientInvocationHandler(
	private val _bluetoothDeviceRpc: BluetoothDeviceRpc,
	private val _contract: RpcServiceContract,
) : InvocationHandler {

	override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any {
		return _bluetoothDeviceRpc.functionCall(
			proxy = proxy,
			contract = _contract,
			method = method,
			args = args,
		)
	}
}
