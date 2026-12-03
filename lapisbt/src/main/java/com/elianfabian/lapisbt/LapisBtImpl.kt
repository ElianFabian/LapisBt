package com.elianfabian.lapisbt

import android.bluetooth.BluetoothAdapter
import com.elianfabian.lapisbt.abstraction.AndroidHelper
import com.elianfabian.lapisbt.abstraction.LapisBluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothEvents
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import com.elianfabian.lapisbt.annotation.InternalBluetoothReflectionApi
import com.elianfabian.lapisbt.logger.LapisLogConfig
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.debug
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.error
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.info
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.verbose
import com.elianfabian.lapisbt.logger.LapisLogger.Companion.warning
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt.model.ScannedBluetoothDevice
import com.elianfabian.lapisbt.util.AndroidBluetoothDevice
import com.elianfabian.lapisbt.util.AndroidInternalConstants
import com.elianfabian.lapisbt.util.KeyedMutex
import com.elianfabian.lapisbt.util.checkBluetoothAddressInternal
import com.elianfabian.lapisbt.util.convertToScanMode
import com.elianfabian.lapisbt.util.toModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException
import kotlin.math.log
import kotlin.time.Duration

internal class LapisBtImpl(
	private val lapisAdapter: LapisBluetoothAdapter,
	private val androidHelper: AndroidHelper,
	private val bluetoothEvents: LapisBluetoothEvents,
	private val logger: LapisLogger,
) : LapisBt {

	override val logConfig: LapisLogConfig get() = logger

	private val _scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

	@Volatile
	private var _isDisposed = false

	private val _isConnectPermissionGranted = MutableStateFlow(androidHelper.isBluetoothConnectGranted())
	private val _isScanPermissionGranted = MutableStateFlow(androidHelper.isBluetoothScanGranted())

	private val _pairedDevices = MutableStateFlow(emptyList<BluetoothDevice>())
	override val pairedDevices = _pairedDevices.asStateFlow()

	private val _scannedDevices = MutableStateFlow(emptyList<ScannedBluetoothDevice>())
	override val scannedDevices = _scannedDevices.asStateFlow()

	private val _connectedDevices = MutableStateFlow(emptyList<BluetoothDevice>())
	override val connectedDevices = _connectedDevices.asStateFlow()

	private val _events = MutableSharedFlow<LapisBt.Event>(extraBufferCapacity = Int.MAX_VALUE)
	override val events = _events.distinctUntilChangedBy { event ->
		when (event) {
			// We prevent having duplicate connection/disconnection events
			// Maybe it is possible to manually handle it, but it seems very hard to do
			is LapisBt.Event.OnDeviceConnected, is LapisBt.Event.OnDeviceDisconnected -> {
				"${event.device.address}-${event::class}"
			}
			else -> Any()
		}
	}
		.shareIn(
			scope = _scope,
			started = SharingStarted.Eagerly,
		)

	private val _bluetoothDeviceName = MutableStateFlow<String?>(
		readConnectState(null) { lapisAdapter.name }
	)
	override val bluetoothDeviceName = _bluetoothDeviceName.asStateFlow()

	override val isBluetoothClassicSupported: Boolean
		get() = androidHelper.isBluetoothClassicSupported()

	private val _bluetoothState = MutableStateFlow(
		if (lapisAdapter.isEnabled) {
			LapisBt.BluetoothState.On
		}
		else LapisBt.BluetoothState.Off
	)
	override val state = _bluetoothState.asStateFlow()

	private val _isScanning = MutableStateFlow(
		readScanState(false) { lapisAdapter.isDiscovering }
	)
	override val isScanning = _isScanning.asStateFlow()

	private val _scanMode = MutableStateFlow(
		readScanState(LapisBt.ScanMode.None) { convertToScanMode(lapisAdapter.scanMode) }
	)
	override val scanMode = _scanMode.asStateFlow()

	private val _activeBluetoothServersUuids = MutableStateFlow(emptyList<UUID>())
	override val activeBluetoothServersUuids = _activeBluetoothServersUuids.asStateFlow()

	private val _bluetoothServerSocketByServiceUuid = ConcurrentHashMap<UUID, LapisBluetoothServerSocket>()
	private val _activeSessions = MutableStateFlow<Map<BluetoothDevice.Address, LapisBtSession>>(emptyMap())
	override val activeSessions = _activeSessions.asStateFlow()
	private val _connectionAttemptByAddress = ConcurrentHashMap<BluetoothDevice.Address, Job>()
	private val _readMutex = KeyedMutex<BluetoothDevice.Address>()
	private val _writeMutex = KeyedMutex<BluetoothDevice.Address>()

	// This is to avoid duplicate disconnection events
	private val _skipDisconnectionEventForDevices = Collections.synchronizedCollection(mutableSetOf<BluetoothDevice.Address>())

	// This is to know which device stared the bonding process
	private val _pairingsStarted = Collections.synchronizedCollection(mutableSetOf<BluetoothDevice.Address>())

	// Unpairings implicitly forces disconnection
	private val _unpairingsStarted = Collections.synchronizedCollection(mutableSetOf<BluetoothDevice.Address>())

	// This is to check unexpected bonded devices
	// There's more information about this in the code below
	private val _incomingPairingRequests = Collections.synchronizedCollection(mutableSetOf<BluetoothDevice.Address>())


	init {
//		_scope.launch {
//			_scannedDevices.collect { scannedDevices ->
//				logger.verbose(TAG, "scannedDevice: ${scannedDevices.groupingBy { it.device.address.value }.eachCount()}")
//			}
//		}
//		_scope.launch {
//			_connectedDevices.collect { scannedDevices ->
//				logger.verbose(TAG, "connectedDevices: ${scannedDevices.groupingBy { it.address.value }.eachCount()}")
//			}
//		}
//		_scope.launch {
//			_pairedDevices.collect { scannedDevices ->
//				logger.verbose(TAG, "pairedDevices: ${scannedDevices.groupingBy { it.address.value }.eachCount()}")
//			}
//		}
		initialize()
	}


	override fun setBluetoothDeviceName(newName: String): Boolean {
		checkIsNotDisposed()

		logger.debug(TAG) {
			"setBluetoothDeviceName('$newName'): Setting name..."
		}

		if (!androidHelper.isBluetoothConnectGranted()) {
			return false
		}

		// Not all devices support changing the Bluetooth name, and there doesn't seem to be a way to check it
		// Here's a list of devices that we tested that support it:
		// - Google
		// - Motorola
		// - Sony Xperia 10 (34)
		// - SHARP AQUOS
		// - ZTE
		// - FUJITSU
		//
		// And here's a list of devices that I tested that "don't" support it:
		// - Huawei
		// - Xiaomi
		// - Realme
		// - Samsung
		//
		// Notes:
		// - Bluetooth must be enabled to change the name
		// - Immediately calling BluetoothAdapter.getName() after calling BluetoothAdapter.setName(...) won't return the new name
		// - When we set the name on a device that does not support it the change will be visible during scanning,
		// but if we go to settings the name will reset to the previous one (but it will persist during app or phone restarts, at least on Realme)
		return readConnectState(false) { lapisAdapter.setName(newName) }
	}

	override fun startScan(): LapisBt.ScanResult {
		checkIsNotDisposed()

		logger.info(TAG) { "startScan(): Starting discovery..." }

		// Hardware and State Checks
		if (!androidHelper.isBluetoothClassicSupported()) {
			return LapisBt.ScanResult.BluetoothNotSupported
		}
		if (!lapisAdapter.isEnabled) {
			return LapisBt.ScanResult.BluetoothDisabled
		}
		val apiLevel = androidHelper.getApiLevel()

		when {
			apiLevel >= 31 -> {
				// Because your manifest uses 'neverForLocation' and maxSdkVersion="30" for location,
				// Android 12+ DOES NOT require any location permission for background scans.
				// Just BLUETOOTH_SCAN is enough!
				if (!androidHelper.isBluetoothScanGranted()) {
					return LapisBt.ScanResult.MissingBluetoothScanPermission
				}
			}
			apiLevel in 29..30 -> {
				if (!androidHelper.isAccessFineLocationGranted()) {
					return LapisBt.ScanResult.MissingLocationPermission
				}
			}
			apiLevel in 23..28 -> {
				if (!androidHelper.isAccessCoarseLocationGranted() && !androidHelper.isAccessFineLocationGranted()) {
					return LapisBt.ScanResult.MissingLocationPermission
				}
			}
		}

		try {
			if (lapisAdapter.isDiscovering) {
				return LapisBt.ScanResult.ScanAlreadyInProgress
			}
			if (!lapisAdapter.startDiscovery()) {
				// On most devices location is required to scan, but others like Realme 6 API 30 don't require it
				if (apiLevel in 23..30 && !androidHelper.isLocationEnabled()) {
					// It would be cool to know if the current device needs location to scan or not,
					// but for now we'll just keep it like this
					return LapisBt.ScanResult.LocationDisabled
				}
				return LapisBt.ScanResult.UnknownError
			}
		}
		catch (e: SecurityException) {
			logger.error(TAG, e) { "startScan(): Bluetooth discovery permission denied" }
			_isScanning.value = false
			return if (apiLevel >= 31) LapisBt.ScanResult.MissingBluetoothScanPermission else LapisBt.ScanResult.UnknownError
		}

		updateDevices()

		_isScanning.value = true

		return LapisBt.ScanResult.Success
	}

	override fun stopScan(): Boolean {
		checkIsNotDisposed()

		logger.info(TAG) { "stopScan(): Stopping discovery..." }

		if (!androidHelper.isBluetoothClassicSupported() || !lapisAdapter.isEnabled || !androidHelper.isBluetoothScanGranted()) {
			_isScanning.value = false
			return false
		}

		try {
			if (!lapisAdapter.isDiscovering || lapisAdapter.cancelDiscovery()) {
				_isScanning.value = false
				return true
			}
			return false
		}
		catch (e: SecurityException) {
			logger.error(TAG, e) { "stopScan(): Bluetooth discovery permission denied" }
			_isScanning.value = false
			return false
		}
	}

	private inline fun <T> readScanState(fallback: T, read: () -> T): T {
		if (!androidHelper.isBluetoothScanGranted()) return fallback
		return try {
			read()
		}
		catch (e: SecurityException) {
			logger.debug(TAG) { "Bluetooth scan state unavailable: ${e.message}" }
			fallback
		}
	}

	private inline fun <T> readConnectState(fallback: T, read: () -> T): T {
		if (!androidHelper.isBluetoothConnectGranted()) return fallback
		return try {
			read()
		}
		catch (e: SecurityException) {
			logger.debug(TAG) { "Bluetooth Connect access unavailable: ${e.message}" }
			fallback
		}
	}

	private fun LapisBluetoothDevice.toAvailableModel(connectionState: BluetoothDevice.ConnectionState): BluetoothDevice =
		readConnectState(null) { toModel(connectionState) } ?: BluetoothDevice(
			address = BluetoothDevice.Address(address),
			name = null,
			alias = null,
			addressType = BluetoothDevice.AddressType.Unknown,
			deviceClass = BluetoothDevice.DeviceClass.UnknownValue(null),
			majorDeviceClass = BluetoothDevice.MajorDeviceClass.UnknownValue(null),
			type = BluetoothDevice.Type.Unknown,
			uuids = null,
			pairingState = BluetoothDevice.PairingState.None,
			connectionState = connectionState,
		)

	override fun clearScannedDevices() {
		checkIsNotDisposed()

		_scannedDevices.value = emptyList()
	}

	override suspend fun startBluetoothServer(serviceName: String, serviceUuid: UUID): LapisBt.ConnectionResult {
		checkIsNotDisposed()

		logger.info(TAG) {
			"startBluetoothServer('$serviceName', $serviceUuid): Starting..."
		}

		return startBluetoothServerInternal(
			serviceName = serviceName,
			serviceUuid = serviceUuid,
		)
	}

	override suspend fun startBluetoothServerWithoutPairing(serviceName: String, serviceUuid: UUID): LapisBt.ConnectionResult {
		checkIsNotDisposed()

		logger.info(TAG) {
			"startBluetoothServerWithoutPairing('$serviceName', $serviceUuid): Starting insecure server..."
		}

		return startBluetoothServerInternal(
			serviceName = serviceName,
			serviceUuid = serviceUuid,
			insecure = true,
		)
	}

	override fun stopBluetoothServer(serviceUuid: UUID): Boolean {
		checkIsNotDisposed()

		logger.info(TAG) {
			"stopBluetoothServer($serviceUuid): Stopping..."
		}

		val serverSocket = synchronized(_bluetoothServerSocketByServiceUuid) {
			val socket = _bluetoothServerSocketByServiceUuid.remove(serviceUuid) ?: return false
			_activeBluetoothServersUuids.update { it - serviceUuid }
			socket
		}
		closeSocket { serverSocket.close() }

		return true
	}

	override suspend fun connectToDevice(
		deviceAddress: BluetoothDevice.Address,
		serviceUuid: UUID,
		maxRetries: Int,
		retryDelay: Duration,
	): LapisBt.ConnectionResult {
		checkIsNotDisposed()

		logger.info(TAG) {
			"connectToDevice($deviceAddress, $serviceUuid): Connecting..."
		}

		return connectToDeviceInternal(
			deviceAddress = deviceAddress,
			serviceUuid = serviceUuid,
			maxRetries = maxRetries,
			retryDelay = retryDelay,
		)
	}

	override suspend fun connectToDeviceWithoutPairing(
		deviceAddress: BluetoothDevice.Address,
		serviceUuid: UUID,
		maxRetries: Int,
		retryDelay: Duration,
	): LapisBt.ConnectionResult {
		checkIsNotDisposed()

		logger.info(TAG) {
			"connectToDeviceWithoutPairing($deviceAddress, $serviceUuid): Connecting insecurely..."
		}

		return connectToDeviceInternal(
			deviceAddress = deviceAddress,
			serviceUuid = serviceUuid,
			insecure = true,
			maxRetries = maxRetries,
			retryDelay = retryDelay,
		)
	}

	override suspend fun disconnectFromDevice(deviceAddress: BluetoothDevice.Address): Boolean {
		checkIsNotDisposed()
		val socket = _activeSessions.value[deviceAddress]?.socket ?: return false
		return disconnectSocket(deviceAddress, socket)
	}

	private fun disconnectSocket(deviceAddress: BluetoothDevice.Address, clientSocket: LapisBluetoothSocket): Boolean {
		if (_isDisposed) return false

		if (!androidHelper.isBluetoothConnectGranted()) {
			return false
		}
		logger.debug(TAG) {
			"disconnectFromDevice($deviceAddress): Disconnecting..."
		}
		if (!lapisAdapter.isEnabled) {
			return false
		}

		if (_activeSessions.value[deviceAddress]?.socket !== clientSocket) {
			return false
		}

		_skipDisconnectionEventForDevices.add(deviceAddress)

		try {
			if (!handleDisconnectedDevice(deviceAddress, clientSocket)) {
				return false
			}

			val disconnectedDevice = getDeviceBeforeDispose(deviceAddress) ?: return true
			logger.info(TAG) { "Device $deviceAddress disconnected locally" }
			_events.tryEmit(
				LapisBt.Event.OnDeviceDisconnected(
					device = disconnectedDevice,
					disconnectedLocally = true,
				)
			)
			return true
		}
		finally {
			_skipDisconnectionEventForDevices.remove(deviceAddress)
		}
	}

	override suspend fun cancelConnectionAttempt(deviceAddress: BluetoothDevice.Address): Boolean {
		checkIsNotDisposed()

		logger.debug(TAG) {
			"Cancelling connection attempt to $deviceAddress..."
		}

		if (!androidHelper.isBluetoothConnectGranted()) {
			return false
		}
		if (!lapisAdapter.isEnabled) {
			return false
		}

		val attempt = _connectionAttemptByAddress[deviceAddress] ?: return false
		if (attempt.isCancelled || attempt.isCompleted || _activeSessions.value.containsKey(deviceAddress)) {
			return false
		}
		attempt.cancel()
		return true
	}

	override fun getRemoteDevice(deviceAddress: BluetoothDevice.Address): BluetoothDevice {
		checkIsNotDisposed()

		return getRemoteDeviceInternal(deviceAddress)
	}

	private fun getDeviceBeforeDispose(address: BluetoothDevice.Address): BluetoothDevice? {
		if (_isDisposed) return null
		return try {
			getRemoteDeviceInternal(address)
		}
		catch (e: IllegalStateException) {
			if (!_isDisposed) throw e
			null
		}
	}

	private fun getRemoteDeviceInternal(deviceAddress: BluetoothDevice.Address): BluetoothDevice {
		checkIsNotDisposed()

		val pairedDevice = _pairedDevices.value.find { it.address == deviceAddress }
		if (pairedDevice != null) {
			return pairedDevice
		}

		val scannedDevice = _scannedDevices.value.find { it.device.address == deviceAddress }
		if (scannedDevice != null) {
			return scannedDevice.device
		}

		val connectedDevice = _connectedDevices.value.find { it.address == deviceAddress }
		if (connectedDevice != null) {
			return connectedDevice
		}

		val androidDevice = lapisAdapter.getRemoteDevice(deviceAddress.value)
		val isConnected = _activeSessions.value[deviceAddress]?.socket?.isConnected == true

		return androidDevice.toAvailableModel(
			connectionState = if (isConnected) {
				BluetoothDevice.ConnectionState.Connected
			}
			else BluetoothDevice.ConnectionState.Disconnected,
		)
	}

	override fun startDevicePairing(deviceAddress: BluetoothDevice.Address): Boolean {
		checkIsNotDisposed()
		if (!isBluetoothClassicSupported) return false

		logger.debug(TAG) {
			"startDevicePairing($deviceAddress): Starting process..."
		}
		if (readConnectState(false) { lapisAdapter.getRemoteDevice(deviceAddress.value).createBond() }) {
			updateDeviceInAllLists(deviceAddress) { device ->
				device.copy(connectionState = BluetoothDevice.ConnectionState.Disconnected)
			}

			logger.debug(TAG) {
				"Pairing process initiated for $deviceAddress"
			}
			_pairingsStarted.add(deviceAddress)

			return true
		}

		return false
	}

	@InternalBluetoothReflectionApi
	override fun unpairDevice(deviceAddress: BluetoothDevice.Address): Boolean {
		logger.debug(TAG) {
			"unpairDevice($deviceAddress): Unpairing..."
		}
		checkIsNotDisposed()
		if (!isBluetoothClassicSupported) return false

		if (readConnectState(false) { lapisAdapter.getRemoteDevice(deviceAddress.value).removeBond() }) {
			_unpairingsStarted.add(deviceAddress)
			return true
		}

		return false
	}

	@InternalBluetoothReflectionApi
	override fun cancelPairingAttempt(deviceAddress: BluetoothDevice.Address): Boolean {
		checkIsNotDisposed()
		if (!isBluetoothClassicSupported) return false

		if (readConnectState(false) { lapisAdapter.getRemoteDevice(deviceAddress.value).cancelBondProcess() }) {
			_pairingsStarted.remove(deviceAddress)
			return true
		}
		return false
	}

	override suspend fun sendData(deviceAddress: BluetoothDevice.Address, action: suspend (stream: OutputStream) -> Unit): Boolean {
		checkIsNotDisposed()
		val socket = _activeSessions.value[deviceAddress]?.socket ?: return false
		return sendOnSocket(deviceAddress, socket, action)
	}

	private suspend fun sendOnSocket(
		deviceAddress: BluetoothDevice.Address,
		clientSocket: LapisBluetoothSocket,
		action: suspend (output: OutputStream) -> Unit,
	): Boolean {
		if (!ownsSocket(deviceAddress, clientSocket)) return false

		return _writeMutex.withLock(deviceAddress) {
			withContext(Dispatchers.IO) {
				ensureActive()
				if (!ownsSocket(deviceAddress, clientSocket)) return@withContext false

				try {
					action(clientSocket.outputStream)
				}
				catch (e: IOException) {
					logger.error(TAG, e) {
						"sendData error"
					}
					if (!_isDisposed) {
						logger.info(TAG) {
							"Device disconnected during sendData: $deviceAddress"
						}
						_skipDisconnectionEventForDevices.add(deviceAddress)
						if (!handleDisconnectedDevice(deviceAddress, clientSocket)) {
							_skipDisconnectionEventForDevices.remove(deviceAddress)
							return@withContext false
						}
						_scope.launch {
							val device = getDeviceBeforeDispose(deviceAddress) ?: return@launch
							_events.emit(
								LapisBt.Event.OnDeviceDisconnected(
									device = device,
									disconnectedLocally = _unpairingsStarted.contains(deviceAddress),
								)
							)
						}

						_skipDisconnectionEventForDevices.remove(deviceAddress)
						_unpairingsStarted.remove(deviceAddress)
					}
					return@withContext false
				}

				return@withContext true
			}
		}
	}

	override suspend fun receiveData(deviceAddress: BluetoothDevice.Address, action: suspend (stream: InputStream) -> Unit): Boolean {
		checkIsNotDisposed()
		val socket = _activeSessions.value[deviceAddress]?.socket ?: return false
		return receiveOnSocket(deviceAddress, socket, action)
	}

	private suspend fun receiveOnSocket(
		deviceAddress: BluetoothDevice.Address,
		clientSocket: LapisBluetoothSocket,
		action: suspend (input: InputStream) -> Unit,
	): Boolean {
		if (!ownsSocket(deviceAddress, clientSocket)) return false

		return _readMutex.withLock(deviceAddress) {
			withContext(Dispatchers.IO) {
				ensureActive()
				if (!ownsSocket(deviceAddress, clientSocket)) return@withContext false

				try {
					val stream = EndOfStreamTrackingInputStream(clientSocket.inputStream)
					action(stream)
					if (stream.reachedEnd) throw EOFException("Remote stream closed")
				}
				catch (e: IOException) {
					logger.error(TAG, e) {
						"receiveData error($deviceAddress, ${clientSocket.hashCode()})"
					}
					if (_isDisposed) {
						return@withContext false
					}
					logger.info(TAG) {
						"Device disconnected during receiveData: $deviceAddress"
					}
					_skipDisconnectionEventForDevices.add(deviceAddress)
					if (!handleDisconnectedDevice(deviceAddress, clientSocket)) {
						_skipDisconnectionEventForDevices.remove(deviceAddress)
						return@withContext false
					}
					logger.debug(TAG) {
						"receiveData($deviceAddress): emitting disconnection event"
					}
					_scope.launch {
						try {
							val device = getDeviceBeforeDispose(deviceAddress) ?: return@launch
							_events.emit(
								LapisBt.Event.OnDeviceDisconnected(
									device = device,
									disconnectedLocally = _unpairingsStarted.contains(deviceAddress),
								)
							)
						}
						catch (e: CancellationException) {
							logger.debug(TAG) {
								"receiveData($deviceAddress): disconnection event emission cancelled: ${e.message}"
							}
							throw e
						}
						catch (e: Throwable) {
							logger.error(TAG, e) {
								"receiveData($deviceAddress): error emitting disconnection event"
							}
						}
						logger.debug(TAG) {
							"receiveData($deviceAddress): disconnection event emitted"
						}
					}

					_skipDisconnectionEventForDevices.remove(deviceAddress)
					_unpairingsStarted.remove(deviceAddress)

					return@withContext false
				}

				return@withContext true
			}
		}
	}

	private class EndOfStreamTrackingInputStream(stream: InputStream) : FilterInputStream(stream) {
		var reachedEnd = false
			private set

		override fun read(): Int = recordEnd(super.read())

		override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
			recordEnd(super.read(buffer, offset, length))

		private fun recordEnd(result: Int): Int {
			if (result == -1) reachedEnd = true
			return result
		}
	}

	// TODO: we should test this function
	override suspend fun getUuidsWithSdp(
		deviceAddress: BluetoothDevice.Address,
		timeout: Duration,
	): List<UUID>? = coroutineScope {
		checkIsNotDisposed()
		if (!isBluetoothClassicSupported) return@coroutineScope null
		logger.debug(TAG) { "getUuidsWithSdp($deviceAddress): Fetching UUIDs..." }

		// Can't call fetchUuidsWithSdp while there's an active discovery
		if (isScanning.value) {
			logger.debug(TAG) { "getUuidsWithSdp($deviceAddress): Waiting for discovery to finish..." }
			isScanning.first { !it }
		}

		val sdpFetchTask = async(start = CoroutineStart.UNDISPATCHED) {
			withTimeoutOrNull(timeout) {
				bluetoothEvents.deviceUuidsChangedFlow.first {
					it.androidDevice.address == deviceAddress.value
				}
			}
		}

		val initiated = readConnectState(false) { lapisAdapter.getRemoteDevice(deviceAddress.value).fetchUuidsWithSdp() }
		if (!initiated) {
			logger.warning(TAG) { "getUuidsWithSdp($deviceAddress): Failed to initiate SDP fetch." }
			sdpFetchTask.cancel()
			return@coroutineScope null
		}

		return@coroutineScope sdpFetchTask.await()?.uuids
	}

	// TODO: check if everything in this class was garbage-collected
	override fun dispose() {
		synchronized(this) {
			if (_isDisposed) return
			_isDisposed = true
		}

		logger.info(TAG) {
			"dispose(): Disposing LapisBt instance..."
		}

		_scope.cancel()
		_connectionAttemptByAddress.values.forEach { it.cancel() }

		_bluetoothServerSocketByServiceUuid.forEach { (_, serverSocket) ->
			serverSocket.close()
		}
		_bluetoothServerSocketByServiceUuid.clear()

		closeActiveSessions()

		bluetoothEvents.dispose()
	}


	private fun initialize() {
		if (lapisAdapter.isEnabled) {
			updateDevices()
		}
		_scope.launch {
			bluetoothEvents.onActivityResumed.collect {
				updateDevices()

				_isConnectPermissionGranted.value = androidHelper.isBluetoothConnectGranted()
				_isScanPermissionGranted.value = androidHelper.isBluetoothScanGranted()

				_bluetoothDeviceName.value = readConnectState(null) { lapisAdapter.name }
			}
		}
		_scope.launch {
			bluetoothEvents.bluetoothStateFlow.collect { state ->
				logger.info(TAG) {
					"Bluetooth adapter state changed: $state"
				}
				when (state) {
					BluetoothAdapter.STATE_ON -> {
						_bluetoothState.value = LapisBt.BluetoothState.On
					}
					BluetoothAdapter.STATE_TURNING_ON -> {
						_bluetoothState.value = LapisBt.BluetoothState.TurningOn
					}
					BluetoothAdapter.STATE_OFF -> {
						_bluetoothState.value = LapisBt.BluetoothState.Off
					}
					BluetoothAdapter.STATE_TURNING_OFF -> {
						_bluetoothState.value = LapisBt.BluetoothState.TurningOff
					}
				}
			}
		}
		_scope.launch {
			bluetoothEvents.deviceAliasChangeFlow.collect { lapisDevice ->
				updateDeviceInAllLists(BluetoothDevice.Address(lapisDevice.address)) { device ->
					device.copy(alias = lapisDevice.alias)
				}
			}
		}
		_scope.launch {
			bluetoothEvents.deviceBondStateChangeFlow
				.distinctUntilChangedBy { device ->
					"${device.address}|${device.bondState}"
				}
				.collect { bondStateChangeLapisDevice ->
					logger.verbose(TAG) {
						"Bond state changed for ${bondStateChangeLapisDevice.address}: ${bondStateChangeLapisDevice.bondState}"
					}

					val targetDeviceAddress = BluetoothDevice.Address(bondStateChangeLapisDevice.address)

					if (bondStateChangeLapisDevice.bondState == AndroidBluetoothDevice.BOND_NONE && !_unpairingsStarted.contains(targetDeviceAddress)) {
						logger.warning(TAG) {
							"Unexpected bonded device ${bondStateChangeLapisDevice.address} unbonded."
						}
					}
					if (bondStateChangeLapisDevice.bondState == AndroidBluetoothDevice.BOND_NONE && _unpairingsStarted.contains(targetDeviceAddress)) {
						_unpairingsStarted.remove(targetDeviceAddress)
					}

					_scannedDevices.update { devices ->
						devices.map { existingScannedDevice ->
							if (existingScannedDevice.device.address == targetDeviceAddress) {
								val existingDevice = existingScannedDevice.device
								val connectionState = if (existingDevice.connectionState == BluetoothDevice.ConnectionState.Connecting) {
									BluetoothDevice.ConnectionState.Connecting
								}
								else {
									if (_activeSessions.value[existingDevice.address]?.socket?.isConnected == true) {
										BluetoothDevice.ConnectionState.Connected
									}
									else BluetoothDevice.ConnectionState.Disconnected
								}
								if (bondStateChangeLapisDevice.bondState == AndroidBluetoothDevice.BOND_NONE) {
									// When a device is unbonded some data is erased, this way we can preserve it
									existingScannedDevice.copy(
										device = existingDevice.copy(
											connectionState = connectionState,
											pairingState = BluetoothDevice.PairingState.None,
										)
									)
								}
								else existingScannedDevice.copy(device = bondStateChangeLapisDevice.toAvailableModel(connectionState = connectionState))
							}
							else existingScannedDevice
						}
					}
					_pairedDevices.update { devices ->
						val existingDevice = devices.firstOrNull { it.address.value == bondStateChangeLapisDevice.address }
						if (existingDevice != null) {
							readConnectState(emptyList()) { lapisAdapter.getBondedDevices().orEmpty() }.map { lapisDevice ->
								val connectionState = if (existingDevice.connectionState == BluetoothDevice.ConnectionState.Connecting) {
									BluetoothDevice.ConnectionState.Connecting
								}
								else {
									if (_activeSessions.value[existingDevice.address]?.socket?.isConnected == true) {
										BluetoothDevice.ConnectionState.Connected
									}
									else BluetoothDevice.ConnectionState.Disconnected
								}

								lapisDevice.toAvailableModel(connectionState = connectionState)
							}
						}
						else {
							readConnectState(emptyList()) { lapisAdapter.getBondedDevices().orEmpty() }.map { lapisDevice ->
								val connectionState = if (_activeSessions.value[BluetoothDevice.Address(lapisDevice.address)]?.socket?.isConnected == true) {
									BluetoothDevice.ConnectionState.Connected
								}
								else BluetoothDevice.ConnectionState.Disconnected
								lapisDevice.toAvailableModel(connectionState = connectionState)
							}
						}
					}
					_connectedDevices.update { devices ->
						devices.map { existingDevice ->
							if (existingDevice.address.value == bondStateChangeLapisDevice.address) {
								val connectionState = if (existingDevice.connectionState == BluetoothDevice.ConnectionState.Connecting) {
									BluetoothDevice.ConnectionState.Connecting
								}
								else {
									if (_activeSessions.value[existingDevice.address]?.socket?.isConnected == true) {
										BluetoothDevice.ConnectionState.Connected
									}
									else BluetoothDevice.ConnectionState.Disconnected
								}
								bondStateChangeLapisDevice.toAvailableModel(connectionState = connectionState)
							}
							else existingDevice
						}
					}

					// During testing with a Realme 6 API 30 device while this device is actively connected (without bonding),
					// a third-party device may initiate a pairing request (with the device we're connected to).
					// Even if that request is rejected or times out,
					// the Android Bluetooth stack can incorrectly
					// transition the *current connected device* into a BONDED state on this side only.
					//
					// This results in an inconsistent state where:
					// - This device reports the peer as BONDED
					// - The peer device does NOT consider itself bonded
					//
					// The bonded device in this case did not explicitly request pairing with us.
					// We treat this as a spurious/ghost bond caused by the stack and ignore it.
					logger.verbose(TAG) {
						"Bonding state tracking - pending pairings: $_pairingsStarted, incoming requests: $_incomingPairingRequests"
					}
					if (
						bondStateChangeLapisDevice.bondState == AndroidBluetoothDevice.BOND_BONDED
						&& targetDeviceAddress !in _incomingPairingRequests
						&& targetDeviceAddress !in _pairingsStarted
					) {
						logger.warning(TAG) {
							"Unexpected bonded device ${bondStateChangeLapisDevice.address}. This is very likely a Bluetooth stack bug, and the bonded device didn't actually try to pair with this device."
						}

						_events.emit(
							LapisBt.Event.OnUnexpectedDevicePaired(getRemoteDeviceInternal(targetDeviceAddress))
						)
					}
					else if (bondStateChangeLapisDevice.bondState != AndroidBluetoothDevice.BOND_BONDING && targetDeviceAddress in _incomingPairingRequests) {
						_incomingPairingRequests.remove(targetDeviceAddress)
					}
				}
		}
		_scope.launch {
			bluetoothEvents.unbondReasonFlow.collect { unbondReason ->
				val reason = when (unbondReason.reason) {
					AndroidInternalConstants.UNBOND_REASON_AUTH_FAILED -> LapisBt.Event.OnPairingFailed.Reason.AuthFailed
					AndroidInternalConstants.UNBOND_REASON_AUTH_REJECTED -> LapisBt.Event.OnPairingFailed.Reason.AuthRejected
					AndroidInternalConstants.UNBOND_REASON_AUTH_CANCELED -> LapisBt.Event.OnPairingFailed.Reason.AuthCanceled
					AndroidInternalConstants.UNBOND_REASON_REMOTE_DEVICE_DOWN -> LapisBt.Event.OnPairingFailed.Reason.RemoteDeviceDown
					AndroidInternalConstants.UNBOND_REASON_DISCOVERY_IN_PROGRESS -> LapisBt.Event.OnPairingFailed.Reason.DiscoveryInProgress
					AndroidInternalConstants.UNBOND_REASON_AUTH_TIMEOUT -> LapisBt.Event.OnPairingFailed.Reason.AuthTimeout
					AndroidInternalConstants.UNBOND_REASON_REPEATED_ATTEMPTS -> LapisBt.Event.OnPairingFailed.Reason.RepeatedAttempts
					AndroidInternalConstants.UNBOND_REASON_REMOTE_AUTH_CANCELED -> LapisBt.Event.OnPairingFailed.Reason.RemoteAuthCanceled
					AndroidInternalConstants.UNBOND_REASON_REMOVED -> {
						//_unpairingsStarted.remove(BluetoothDevice.Address(unbondReason.androidDevice.address))
						LapisBt.Event.OnPairingFailed.Reason.Removed
					}
					else -> error("Impossible value for unbond reason: ${unbondReason.reason}")
				}

				val device = getRemoteDeviceInternal(BluetoothDevice.Address(unbondReason.androidDevice.address))

				logger.info(TAG) {
					"Device ${device.address} unpaired. Reason: $reason"
				}

				_events.emit(
					LapisBt.Event.OnPairingFailed(
						device = device,
						reason = reason,
					)
				)
			}
		}
		_scope.launch {
			bluetoothEvents.deviceDisconnectedFlow.collect { event ->
				if (event.transport == AndroidBluetoothDevice.TRANSPORT_LE) return@collect
				val targetDeviceAddress = BluetoothDevice.Address(event.device.address)

				logger.verbose(TAG) {
					"Disconnection event received for ${targetDeviceAddress}. skipEvents=$_skipDisconnectionEventForDevices"
				}

				if (targetDeviceAddress in _skipDisconnectionEventForDevices) {
					_skipDisconnectionEventForDevices.remove(targetDeviceAddress)
					return@collect
				}

				// Disconnection events aren't always reliable, they might get fired
				// even when trying to bond, and if no action is taking the dialog
				// times out, and then this event happens.
				// To solve it we just manually check the corresponding client socket.
				val socket = _activeSessions.value[targetDeviceAddress]?.socket ?: return@collect

				val disconnectedDevice = getDeviceBeforeDispose(targetDeviceAddress) ?: return@collect

				if (!handleDisconnectedDevice(targetDeviceAddress, socket)) {
					return@collect
				}

				logger.info(TAG) {
					"Device $targetDeviceAddress disconnected (locally initiated: ${_unpairingsStarted.contains(targetDeviceAddress)})"
				}

				_events.emit(
					LapisBt.Event.OnDeviceDisconnected(
						device = disconnectedDevice,
						disconnectedLocally = _unpairingsStarted.contains(targetDeviceAddress),
					)
				)

				_unpairingsStarted.remove(targetDeviceAddress)
			}
		}
		_scope.launch {
			bluetoothEvents.deviceNameFlow.collect { newName ->
				_bluetoothDeviceName.value = newName
			}
		}
		_scope.launch {
			bluetoothEvents.deviceUuidsChangedFlow.collect { event ->
				val targetDeviceAddress = BluetoothDevice.Address(event.androidDevice.address)

				if (event.isTimeout) {
					logger.warning(TAG) { "SDP query timed out for $targetDeviceAddress. Retaining cached UUIDs." }
					return@collect
				}

				val lapisDevice = event.androidDevice

				updateDeviceInAllLists(targetDeviceAddress) { device ->
					device.copy(uuids = lapisDevice.uuids)
				}
			}
		}
		_scope.launch {
			bluetoothEvents.deviceFoundFlow.collect { (lapisDevice, rssi) ->
				logger.verbose(TAG) {
					"Device found: ${lapisDevice.address} (RSSI: $rssi)"
				}
				val newDevice = lapisDevice.toAvailableModel(
					connectionState = BluetoothDevice.ConnectionState.Disconnected,
				)

				_events.emit(
					LapisBt.Event.OnDeviceScanned(
						device = newDevice,
						rssi = rssi,
					)
				)
				_scannedDevices.update { devices ->
					val updatedDevices = devices.map { scannedDevice ->
						if (scannedDevice.device.address == newDevice.address) {
							scannedDevice.copy(device = newDevice, rssi = rssi)
						}
						else scannedDevice
					}
					if (updatedDevices.any { it.device.address == newDevice.address }) {
						updatedDevices
					}
					else (updatedDevices + ScannedBluetoothDevice(device = newDevice, rssi = rssi)).distinct()
				}
			}
		}
		_scope.launch {
			bluetoothEvents.isDiscoveringFlow.collect { isDiscovering ->
				logger.info(TAG) {
					"Bluetooth discovery state changed: isScanning=$isDiscovering"
				}
				_isScanning.value = isDiscovering && androidHelper.isBluetoothScanGranted()
			}
		}
		_scope.launch {
			bluetoothEvents.scanModeFlow.collect { scanMode ->
				logger.debug(TAG) {
					"Bluetooth scan mode changed: $scanMode"
				}
				_scanMode.value = readScanState(LapisBt.ScanMode.None) { convertToScanMode(scanMode) }
			}
		}
		_scope.launch {
			_bluetoothState.collect { state ->
				if (state == LapisBt.BluetoothState.Off) {
					_connectionAttemptByAddress.values.forEach { it.cancel() }
					_bluetoothServerSocketByServiceUuid.forEach { (_, serverSocket) ->
						serverSocket.close()
					}
					_bluetoothServerSocketByServiceUuid.clear()

					closeActiveSessions()

					_pairedDevices.update { devices ->
						devices.map { device ->
							val disconnectedDevice = device.copy(connectionState = BluetoothDevice.ConnectionState.Disconnected)

							if (device.connectionState == BluetoothDevice.ConnectionState.Connected) {
								launch {
									if (!handleDisconnectedDevice(disconnectedDevice.address)) {
										return@launch
									}

									logger.info(TAG) {
										"Device ${disconnectedDevice.address} disconnected because Bluetooth was turned off"
									}

									_events.emit(
										LapisBt.Event.OnDeviceDisconnected(
											device = disconnectedDevice,
											disconnectedLocally = true,
										)
									)
								}
							}

							disconnectedDevice
						}
					}
					_scannedDevices.update { devices ->
						devices.map { scannedDevice ->
							val disconnectedDevice = scannedDevice.device.copy(connectionState = BluetoothDevice.ConnectionState.Disconnected)

							if (scannedDevice.device.connectionState == BluetoothDevice.ConnectionState.Connected) {
								launch {
									if (!handleDisconnectedDevice(disconnectedDevice.address)) {
										return@launch
									}

									logger.info(TAG) {
										"Scanned device ${disconnectedDevice.address} disconnected because Bluetooth was turned off"
									}

									_events.emit(
										LapisBt.Event.OnDeviceDisconnected(
											device = disconnectedDevice,
											disconnectedLocally = true,
										)
									)
								}
							}

							scannedDevice.copy(device = disconnectedDevice)
						}
					}

					_connectedDevices.value.also { devices ->
						devices.forEach { device ->
							val disconnectedDevice = device.copy(connectionState = BluetoothDevice.ConnectionState.Disconnected)

							if (device.connectionState == BluetoothDevice.ConnectionState.Connected) {
								launch {
									if (!handleDisconnectedDevice(disconnectedDevice.address)) {
										return@launch
									}

									logger.info(TAG) {
										"Connected device ${disconnectedDevice.address} disconnected because Bluetooth was turned off"
									}

									_events.emit(
										LapisBt.Event.OnDeviceDisconnected(
											device = disconnectedDevice,
											disconnectedLocally = true,
										)
									)
								}
							}
						}
					}
					_connectedDevices.value = emptyList()
				}
			}
		}
		_scope.launch {
			bluetoothEvents.pairingRequestFlow.collect { event ->
				logger.debug(TAG) {
					"Received pairing request: $event"
				}

				val targetDeviceAddress = BluetoothDevice.Address(event.androidDevice.address)

				updateDeviceInAllLists(targetDeviceAddress) { device ->
					// A pairing request will force the device to be disconnected
					device.copy(connectionState = BluetoothDevice.ConnectionState.Disconnected)
				}

				val pairingVariant = when (val pairingVariant = event.pairingVariant) {
					AndroidBluetoothDevice.PAIRING_VARIANT_PIN -> LapisBt.Event.OnPairingRequest.PairingVariant.Pin
					AndroidBluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION -> LapisBt.Event.OnPairingRequest.PairingVariant.PasskeyConfirmation
					AndroidInternalConstants.PAIRING_VARIANT_CONSENT -> LapisBt.Event.OnPairingRequest.PairingVariant.Consent
					AndroidInternalConstants.PAIRING_VARIANT_DISPLAY_PASSKEY -> LapisBt.Event.OnPairingRequest.PairingVariant.DisplayPasskey
					AndroidInternalConstants.PAIRING_VARIANT_DISPLAY_PIN -> LapisBt.Event.OnPairingRequest.PairingVariant.DisplayPin
					AndroidInternalConstants.PAIRING_VARIANT_OOB_CONSENT -> LapisBt.Event.OnPairingRequest.PairingVariant.OobConsent
					AndroidInternalConstants.PAIRING_VARIANT_PIN_16_DIGITS -> LapisBt.Event.OnPairingRequest.PairingVariant.Pin16Digits
					else -> error("No pairing variant for value: $pairingVariant")
				}

				val initiatedLocally = _pairingsStarted.contains(targetDeviceAddress)

				logger.debug(TAG) {
					"Processing pairing request from $targetDeviceAddress (locally initiated: $initiatedLocally)"
				}
				_incomingPairingRequests.add(targetDeviceAddress)
				_pairingsStarted.remove(targetDeviceAddress)

				_events.emit(
					LapisBt.Event.OnPairingRequest(
						device = getRemoteDeviceInternal(targetDeviceAddress),
						pairingKey = event.pairingKey,
						pairingVariant = pairingVariant,
						initiatedLocally = initiatedLocally,
					)
				)
			}
		}
		_scope.launch {
			combine(
				_bluetoothState.map { it.isOn },
				_isConnectPermissionGranted,
				_isScanPermissionGranted,
			) { isBluetoothOn, isBluetoothConnectPermissionGranted, isBluetoothScanPermissionGranted ->
				if (isBluetoothOn || !isBluetoothConnectPermissionGranted) {
					updateDevices()
				}
				_bluetoothDeviceName.value = readConnectState(null) { lapisAdapter.name }
				_isScanning.value = isBluetoothOn && isBluetoothScanPermissionGranted && readScanState(false) { lapisAdapter.isDiscovering }
				_scanMode.value = if (isBluetoothOn && isBluetoothScanPermissionGranted) {
					readScanState(LapisBt.ScanMode.None) { convertToScanMode(lapisAdapter.scanMode) }
				}
				else LapisBt.ScanMode.None
			}.collect()
		}
	}

	private fun updateDevices() {
		if (!androidHelper.isBluetoothConnectGranted()) {
			_pairedDevices.value = emptyList()
			return
		}

		_pairedDevices.update { devices ->
			readConnectState(emptyList()) { lapisAdapter.getBondedDevices().orEmpty() }.map { lapisDevice ->
				val targetDeviceAddress = BluetoothDevice.Address(lapisDevice.address)

				lapisDevice.toAvailableModel(
					connectionState = when {
						_activeSessions.value[targetDeviceAddress]?.socket?.isConnected == true -> {
							BluetoothDevice.ConnectionState.Connected
						}
						targetDeviceAddress in devices.map { it.address } -> {
							devices.first { it.address == targetDeviceAddress }.connectionState
						}
						else -> {
							BluetoothDevice.ConnectionState.Disconnected
						}
					},
				)
			}
		}
		_scannedDevices.update { devices ->
			devices.map { scannedDevice ->
				if (_activeSessions.value[scannedDevice.device.address]?.socket?.isConnected == true) {
					scannedDevice.copy(
						device = scannedDevice.device.copy(connectionState = BluetoothDevice.ConnectionState.Connected),
					)
				}
				else scannedDevice
			}
		}
		_connectedDevices.update { devices ->
			devices.mapNotNull { device ->
				if (_activeSessions.value.containsKey(device.address)) {
					device
				}
				else {
					logger.verbose(TAG) {
						"updateDevices: removing ${device.address} from connected list as it's no longer connected"
					}
					null
				}
			}
		}
	}

	// Both server and the device who connects have to do it insecurely to avoid the need of linking.
	private suspend fun startBluetoothServerInternal(
		serviceName: String,
		serviceUuid: UUID,
		insecure: Boolean = false,
	): LapisBt.ConnectionResult {
		if (!androidHelper.isBluetoothClassicSupported()) {
			return LapisBt.ConnectionResult.BluetoothNotSupported
		}
		if (!androidHelper.isBluetoothConnectGranted()) {
			return LapisBt.ConnectionResult.MissingPermission
		}
		if (!lapisAdapter.isEnabled) {
			return LapisBt.ConnectionResult.BluetoothDisabled
		}

		val serverSocket = try {
			synchronized(_bluetoothServerSocketByServiceUuid) {
				_bluetoothServerSocketByServiceUuid.remove(serviceUuid)?.let { previous ->
					_activeBluetoothServersUuids.update { it - serviceUuid }
					closeSocket { previous.close() }
				}
				val socket = if (insecure) {
					lapisAdapter.listenUsingInsecureRfcommWithServiceRecord(serviceName, serviceUuid)
				}
				else lapisAdapter.listenUsingRfcommWithServiceRecord(serviceName, serviceUuid)
				_bluetoothServerSocketByServiceUuid[serviceUuid] = socket
				_activeBluetoothServersUuids.update { it + serviceUuid }
				socket
			}
		}
		catch (e: SecurityException) {
			logger.error(TAG, e) { "Permission denied while opening RFCOMM service $serviceUuid" }
			return LapisBt.ConnectionResult.MissingPermission
		}
		catch (e: IOException) {
			logger.error(TAG, e) { "Failed to open RFCOMM service $serviceUuid" }
			return connectionFailure()
		}

		val clientSocket = try {
			serverSocket.tryAccept()
		}
		catch (e: SecurityException) {
			logger.error(TAG, e) { "Permission denied while accepting an RFCOMM connection for $serviceUuid" }
			return LapisBt.ConnectionResult.MissingPermission
		}
		finally {
			synchronized(_bluetoothServerSocketByServiceUuid) {
				if (_bluetoothServerSocketByServiceUuid.remove(serviceUuid, serverSocket)) {
					_activeBluetoothServersUuids.update { it - serviceUuid }
				}
			}
			closeSocket { serverSocket.close() }
		}

		if (clientSocket == null) {
			return connectionFailure()
		}

		return registerConnectedSocket(clientSocket, serviceUuid, connectedLocally = false)
	}

	private suspend fun connectToDeviceInternal(
		deviceAddress: BluetoothDevice.Address,
		serviceUuid: UUID,
		insecure: Boolean = false,
		maxRetries: Int,
		retryDelay: Duration,
	): LapisBt.ConnectionResult {
		if (!androidHelper.isBluetoothClassicSupported()) {
			return LapisBt.ConnectionResult.BluetoothNotSupported
		}
		if (!androidHelper.isBluetoothConnectGranted()) {
			return LapisBt.ConnectionResult.MissingPermission
		}
		if (!lapisAdapter.isEnabled) {
			return LapisBt.ConnectionResult.BluetoothDisabled
		}

		return coroutineScope {
			val attempt = async(start = CoroutineStart.LAZY) {
				updateDeviceInAllLists(deviceAddress) { device ->
					device.copy(connectionState = BluetoothDevice.ConnectionState.Connecting)
				}
				try {
					connectWithRetries(deviceAddress, serviceUuid, insecure, maxRetries, retryDelay)
				}
				catch (e: SecurityException) {
					logger.error(TAG, e) { "Permission denied during RFCOMM connection to $deviceAddress" }
					LapisBt.ConnectionResult.MissingPermission
				}
				catch (e: IOException) {
					logger.error(TAG, e) { "Failed to create RFCOMM socket for $deviceAddress" }
					connectionFailure()
				}
			}
			if (_activeSessions.value.containsKey(deviceAddress) ||
				_connectionAttemptByAddress.putIfAbsent(deviceAddress, attempt) != null
			) {
				attempt.cancel()
				return@coroutineScope LapisBt.ConnectionResult.CouldNotConnect
			}

			try {
				attempt.await()
			}
			catch (e: CancellationException) {
				// A cancelled caller remains cancelled. Cancelling just the attempt is a normal result.
				ensureActive()
				LapisBt.ConnectionResult.CouldNotConnect
			}
			finally {
				if (!_activeSessions.value.containsKey(deviceAddress)) {
					updateDeviceInAllLists(deviceAddress) { device ->
						device.copy(connectionState = BluetoothDevice.ConnectionState.Disconnected)
					}
				}
				_connectionAttemptByAddress.remove(deviceAddress, attempt)
			}
		}
	}

	private suspend fun connectWithRetries(
		deviceAddress: BluetoothDevice.Address,
		serviceUuid: UUID,
		insecure: Boolean,
		maxRetries: Int,
		retryDelay: Duration,
	): LapisBt.ConnectionResult {
		val androidDevice = lapisAdapter.getRemoteDevice(deviceAddress.value)
		for (attempt in 0..maxRetries) {
			if (attempt > 0) delay(retryDelay)
			currentCoroutineContext().ensureActive()

			val socket = if (insecure) {
				androidDevice.createInsecureRfcommSocketToServiceRecord(serviceUuid)
			}
			else androidDevice.createRfcommSocketToServiceRecord(serviceUuid)
			var handedOff = false
			try {
				awaitSocketOperation(close = { socket.close() }, operation = { socket.connect() })
				currentCoroutineContext().ensureActive()

				// registerConnectedSocket owns the socket from this point and closes it if registration fails.
				handedOff = true
				return registerConnectedSocket(socket, serviceUuid, connectedLocally = true)
			}
			catch (e: IOException) {
				logger.error(TAG, e) { "RFCOMM connection attempt ${attempt + 1} failed for $deviceAddress" }
				if (!e.message.orEmpty().contains("read failed, socket might closed or timeout")) {
					break
				}
			}
			finally {
				if (!handedOff) closeSocket { socket.close() }
			}
		}
		return connectionFailure()
	}

	@Synchronized
	private fun registerConnectedSocket(socket: LapisBluetoothSocket, serviceUuid: UUID, connectedLocally: Boolean): LapisBt.ConnectionResult {
		var registered = false
		try {
			if (!androidHelper.isBluetoothConnectGranted()) return LapisBt.ConnectionResult.MissingPermission
			val device = socket.remoteDevice.toModel(connectionState = BluetoothDevice.ConnectionState.Connected)
			if (_isDisposed || !socket.isConnected || _activeSessions.value.containsKey(device.address)) {
				return LapisBt.ConnectionResult.CouldNotConnect
			}
			if (!lapisAdapter.isEnabled) return LapisBt.ConnectionResult.BluetoothDisabled
			val session = LapisBtSession(
				remoteDevice = device,
				serviceUuid = serviceUuid,
				socket = socket,
				connected = { ownsSocket(device.address, socket) },
				send = { action -> sendOnSocket(device.address, socket, action) },
				receive = { action -> receiveOnSocket(device.address, socket, action) },
				closeConnection = { disconnectSocket(device.address, socket) },
			)
			registered = true
			_activeSessions.value = Collections.unmodifiableMap(_activeSessions.value + (device.address to session))
			updateDevices()
			_connectedDevices.update { devices -> devices.filterNot { it.address == device.address } + device }
			updateDeviceInAllLists(device.address) { device }
			_events.tryEmit(LapisBt.Event.OnDeviceConnected(device = device, connectedLocally = connectedLocally))
			return LapisBt.ConnectionResult.ConnectionEstablished(device, session)
		}
		catch (e: SecurityException) {
			logger.error(TAG, e) { "Permission denied while reading connected device information" }
			return LapisBt.ConnectionResult.MissingPermission
		}
		finally {
			if (!registered) closeSocket { socket.close() }
		}
	}

	private fun connectionFailure(): LapisBt.ConnectionResult =
		if (androidHelper.isBluetoothConnectGranted()) LapisBt.ConnectionResult.CouldNotConnect
		else LapisBt.ConnectionResult.MissingPermission

	private suspend fun LapisBluetoothServerSocket.tryAccept(): LapisBluetoothSocket? {
		return try {
			awaitSocketOperation(
				close = { close() },
				discard = { socket -> closeSocket { socket.close() } },
				operation = { accept() },
			)
		}
		catch (e: IOException) {
			logger.error(TAG, e) { "tryAccept: accept failed" }
			null
		}
	}



	@OptIn(ExperimentalCoroutinesApi::class)
	private suspend fun <T> awaitSocketOperation(
		close: () -> Unit,
		discard: (result: T) -> Unit = {},
		operation: () -> T,
	): T = suspendCancellableCoroutine { continuation ->
		// Closing the socket unblocks Android's blocking connect or accept call.
		continuation.invokeOnCancellation { closeSocket(close) }
		Dispatchers.IO.dispatch(continuation.context, Runnable {
			if (!continuation.isActive) return@Runnable
			val result = try {
				operation()
			}
			catch (e: Throwable) {
				continuation.resumeWithException(e)
				return@Runnable
			}
			continuation.resume(result) { discard(result) }
		})
	}

	private fun closeSocket(close: () -> Unit) {
		try {
			close()
		}
		catch (e: IOException) {
			logger.error(TAG, e) { "Failed to close RFCOMM socket" }
		}
	}

	private fun closeActiveSessions() {
		val sessions = synchronized(this) {
			val current = _activeSessions.value
			_activeSessions.value = emptyMap()
			current
		}
		sessions.values.forEach { session -> closeSocket { session.socket.close() } }
	}

	@Synchronized
	private fun handleDisconnectedDevice(
		deviceAddress: BluetoothDevice.Address,
		socket: LapisBluetoothSocket? = null,
	): Boolean {
		if (socket != null) {
			val currentSocket = _activeSessions.value[deviceAddress]?.socket
			// We check if the socket that triggered the disconnection is the same one currently stored in the map.
			// This prevents a race condition where a reconnection established a NEW socket, but the cleanup
			// loop of the PREVIOUS connection finally catches an exception and tries to clear the map,
			// which would accidentally remove and close the new, healthy socket.
			if (currentSocket !== socket) {
				logger.debug(TAG) {
					"handleDisconnectedDevice($deviceAddress): Ignoring disconnection cleanup for mismatched socket (current: ${currentSocket.hashCode()}, provided: ${socket.hashCode()})"
				}
				return false
			}
		}

		val clientSocket = _activeSessions.value[deviceAddress]?.socket
		if (clientSocket != null) {
			_activeSessions.value = Collections.unmodifiableMap(_activeSessions.value - deviceAddress)
		}
		try {
			logger.debug(TAG) {
				"handleDisconnectedDevice($deviceAddress): closing socket and cleaning up resources..."
			}
			clientSocket?.close()
			logger.debug(TAG) {
				"handleDisconnectedDevice($deviceAddress, ${clientSocket.hashCode()}): socket closed and resources cleaned up"
			}
		}
		catch (e: Exception) {
			logger.error(TAG, e) {
				"Error closing client socket for $deviceAddress"
			}
			return false
		}

		updateDeviceInAllLists(deviceAddress) { device ->
			device.copy(connectionState = BluetoothDevice.ConnectionState.Disconnected)
		}

		_connectedDevices.update { devices ->
			logger.verbose(TAG) {
				"handleDisconnectedDevice($deviceAddress): filtering out device from connected list"
			}
			devices.filter { it.address != deviceAddress }
		}

		logger.debug(TAG) {
			"handleDisconnectedDevice($deviceAddress) completed"
		}

		return true
	}

	private fun ownsSocket(address: BluetoothDevice.Address, socket: LapisBluetoothSocket): Boolean =
		!_isDisposed && _activeSessions.value[address]?.socket === socket && socket.isConnected

	private fun checkIsNotDisposed() {
		check(!_isDisposed) {
			"Can't no longer use this ${LapisBt::class.simpleName} since it was disposed."
		}
	}

	// TODO: add unit tests for this, now if we empty the function body the tests still pass
	private fun updateDeviceInAllLists(
		address: BluetoothDevice.Address,
		transform: (device: BluetoothDevice) -> BluetoothDevice,
	) {
		_pairedDevices.update { devices ->
			devices.map { device -> if (device.address == address) transform(device) else device }
		}
		_scannedDevices.update { scannedDevices ->
			scannedDevices.map { scannedDevice ->
				if (scannedDevice.device.address == address) {
					scannedDevice.copy(device = transform(scannedDevice.device))
				}
				else scannedDevice
			}
		}
		_connectedDevices.update { devices ->
			devices.map { device -> if (device.address == address) transform(device) else device }
		}
	}

	companion object {

		private val TAG = LapisBtImpl::class.simpleName!!

		/**
		 * Validate a String Bluetooth address, such as "00:43:A8:23:10:F0"
		 *
		 *
		 * Alphabetic characters must be uppercase to be valid.
		 *
		 * @param address Bluetooth address as string
		 * @return true if the address is valid, false otherwise
		 */
		fun checkBluetoothAddress(address: String): Boolean {
			return checkBluetoothAddressInternal(address)
		}
	}
}
