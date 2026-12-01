package com.elianfabian.lapisbt.feature.manual_bluetooth_communication.presentation

import android.os.Build
import com.elianfabian.lapisbt.extensions.openBluetoothSettings
import com.elianfabian.lapisbt.extensions.requestDiscoverable
import com.elianfabian.lapisbt.extensions.requestEnableBluetooth
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.app.common.domain.AndroidHelper
import com.elianfabian.lapisbt.app.common.domain.MultiplePermissionController
import com.elianfabian.lapisbt.app.common.domain.NotificationController
import com.elianfabian.lapisbt.app.common.domain.PermissionController
import com.elianfabian.lapisbt.app.common.domain.PermissionState
import com.elianfabian.lapisbt.app.common.domain.StorageController
import com.elianfabian.lapisbt.app.common.domain.allArePermanentlyDenied
import com.elianfabian.lapisbt.app.common.presentation.component.DeviceSelection
import com.elianfabian.lapisbt.app.common.presentation.component.PermissionDialogState
import com.elianfabian.lapisbt.app.common.presentation.model.BluetoothMessage
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.zhuinden.flowcombinetuplekt.combineTuple
import com.zhuinden.simplestack.ScopedServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class ManualBluetoothCommunicationViewModel(
	private val lapisBt: LapisBt,
	private val bluetoothPermissionController: MultiplePermissionController,
	private val accessFineLocationPermissionController: PermissionController,
	private val postNotificationsPermissionController: PermissionController,
	private val notificationController: NotificationController,
	private val androidHelper: AndroidHelper,
	private val storageController: StorageController,
) : ScopedServices.Registered {

	private val _scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
	private val sendMutex = Mutex()
	private var serverJob: Job? = null

	override fun onServiceRegistered() {
		println("$$$ ManualBluetoothCommunicationViewModel created")
		lapisBt.stopScan()

		_scope.launch {
			storageController.getBluetoothAddress()?.also { address ->
				_currentDeviceAddress.value = address
			}
		}

		_scope.launch {
			postNotificationsPermissionController.request()
		}

		_scope.launch {
			lapisBt.state.collect { state ->
				if (state == LapisBt.BluetoothState.Off) {
					_enteredBluetoothDeviceName.value = null
				}
			}
		}

		_scope.launch {
			val readers = mutableMapOf<LapisBtSession, Job>()
			lapisBt.activeSessions.collect { sessions ->
				val incoming = sessions.values.filter { it.serviceUuid == ConnectionUuid }.toSet()
				val ended = readers.keys - incoming
				ended.forEach { readers.remove(it)?.cancel() }
				incoming.forEach { session ->
					readers.getOrPut(session) { launch { receiveMessages(session) } }
				}
			}
		}

		_scope.launch {
			lapisBt.events.collect { event ->
				println("$$$ Received Bluetooth event: $event")
				when (event) {
					is LapisBt.Event.OnDeviceConnected -> {
						println("$$$ Device connected event received for device: ${event.device}")
						if (_selectedDevice.value == DeviceSelection.None) {
							_selectedDevice.value = DeviceSelection.Device(event.device)
						}
					}
					is LapisBt.Event.OnDeviceDisconnected -> {
						androidHelper.showToast("Device disconnected: '${event.device.name}'")

						_selectedDevice.update { selection ->
							val connected = lapisBt.connectedDevices.value
							when (selection) {
								DeviceSelection.AllDevices -> if (connected.isEmpty()) DeviceSelection.None else selection
								is DeviceSelection.Device -> if (connected.any { it.address == selection.device.address }) selection else DeviceSelection.None
								DeviceSelection.None -> selection
							}
						}
					}
					else -> Unit
				}
			}
		}
	}

	private val _currentDeviceAddress = MutableStateFlow<String?>(null)
	private val _permissionDialog = MutableStateFlow<PermissionDialogState?>(null)
	private val _messages = MutableStateFlow<List<BluetoothMessage>>(emptyList())
	private val _enteredMessage = MutableStateFlow("")
	private val _enteredBluetoothDeviceName = MutableStateFlow<String?>(null)
	private val _useSecureConnection = MutableStateFlow(false)
	private val _selectedDevice = MutableStateFlow<DeviceSelection>(DeviceSelection.None)

	val state = combineTuple(
		lapisBt.pairedDevices,
		lapisBt.isScanning,
		lapisBt.state,
		_permissionDialog,
		lapisBt.bluetoothDeviceName,
		_messages,
		_enteredMessage,
		lapisBt.activeBluetoothServersUuids.map { it.isNotEmpty() },
		_enteredBluetoothDeviceName,
		_useSecureConnection,
		_selectedDevice,
		_currentDeviceAddress,
		lapisBt.scannedDevices,
		lapisBt.connectedDevices,
	).map {
			(
				pairedDevices,
				isScanning,
				bluetoothState,
				permissionDialog,
				bluetoothDeviceName,
				messages,
				enteredMessage,
				isWaitingForConnection,
				enteredBluetoothDeviceName,
				useSecureConnection,
				selectedDevice,
				currentDeviceAddress,
				scannedDevices,
				connectedDevices,
			),
		->
		ManualBluetoothCommunicationState(
			pairedDevices = pairedDevices,
			isScanning = isScanning,
			isBluetoothOn = bluetoothState.isOn,
			permissionDialog = permissionDialog,
			bluetoothDeviceName = bluetoothDeviceName,
			messages = messages,
			enteredMessage = enteredMessage,
			isWaitingForConnection = isWaitingForConnection,
			enteredBluetoothDeviceName = enteredBluetoothDeviceName,
			useSecureConnection = useSecureConnection,
			deviceSelection = selectedDevice,
			currentDeviceAddress = currentDeviceAddress,
			scannedDevices = scannedDevices,
			connectedDevices = connectedDevices,
			isBluetoothSupported = lapisBt.isBluetoothClassicSupported,
		)
	}.stateIn(
		scope = _scope,
		started = SharingStarted.WhileSubscribed(5000),
		initialValue = ManualBluetoothCommunicationState(
			isBluetoothSupported = lapisBt.isBluetoothClassicSupported,
			isBluetoothOn = lapisBt.state.value.isOn,
			useSecureConnection = _useSecureConnection.value,
			currentDeviceAddress = null,
		),
	)

	fun sendAction(action: ManualBluetoothCommunicationAction) {
		println("$$$ Received action: $action")
		when (action) {
			is ManualBluetoothCommunicationAction.StartScan -> {
				_scope.launch {
					if (Build.VERSION.SDK_INT < 31) {
						val result = accessFineLocationPermissionController.request()
						if (result == PermissionState.PermanentlyDenied) {
							_permissionDialog.value = PermissionDialogState(
								title = "Permission Denied",
								message = "Please, enable location permissions in settings to allow scanning.",
								actionName = "Settings",
								onAction = {
									androidHelper.openAppSettings()
									_permissionDialog.value = null
								},
								onDismissRequest = {
									_permissionDialog.value = null
								},
							)
							return@launch
						}
						if (!result.isGranted) {
							androidHelper.showToast("Location permission is needed to scan")
							return@launch
						}
					}
					requestPermissionsBeforeExecuting {
						when (lapisBt.startScan()) {
							is LapisBt.ScanResult.LocationDisabled -> {
								if (androidHelper.openLocationSettings()) {
									lapisBt.clearScannedDevices()
									lapisBt.startScan()
								}
								else {
									androidHelper.showToast("Location is needed for scan to work")
								}
							}
							else -> Unit
						}
					}
				}
			}
			is ManualBluetoothCommunicationAction.StopScan -> {
				lapisBt.stopScan()
			}
			is ManualBluetoothCommunicationAction.StartServer -> {
				if (serverJob?.isActive == true) return
				serverJob = _scope.launch {
					requestPermissionsBeforeExecuting {
						val result = if (_useSecureConnection.value) {
							lapisBt.startBluetoothServer(
								serviceName = ConnectionName,
								serviceUuid = ConnectionUuid,
							)
						}
						else {
							lapisBt.startBluetoothServerWithoutPairing(
								serviceName = ConnectionName,
								serviceUuid = ConnectionUuid,
							)
						}
						handleConnectionResult(result)
					}
				}
			}
			is ManualBluetoothCommunicationAction.StopServer -> {
				serverJob?.cancel()
				lapisBt.stopBluetoothServer(ConnectionUuid)
			}
			is ManualBluetoothCommunicationAction.OpenBluetoothSettings -> {
				_scope.launch { lapisBt.openBluetoothSettings() }
			}
			is ManualBluetoothCommunicationAction.OpenDeviceInfoSettings -> {
				androidHelper.openDeviceInfoSettings()
			}
			is ManualBluetoothCommunicationAction.MakeDeviceDiscoverable -> {
				_scope.launch {
					requestPermissionsBeforeExecuting(enableBluetooth = false) {
						lapisBt.requestDiscoverable(300.seconds)
					}
				}
			}
			is ManualBluetoothCommunicationAction.SendMessage -> {
				_scope.launch {
					sendMessage(_enteredMessage.value)
				}
			}
			is ManualBluetoothCommunicationAction.EnterMessage -> {
				_enteredMessage.value = action.message
			}
			is ManualBluetoothCommunicationAction.ClickPairedDevice -> connectOrSelect(action.device)
			is ManualBluetoothCommunicationAction.ClickScannedDevice -> connectOrSelect(action.scannedDevice.device)
			is ManualBluetoothCommunicationAction.ClickConnectedDevice -> connectOrSelect(action.device)
			is ManualBluetoothCommunicationAction.LongClickPairedDevice -> disconnect(action.device)
			is ManualBluetoothCommunicationAction.LongClickScannedDevice -> disconnect(action.scannedDevice.device)
			is ManualBluetoothCommunicationAction.LongClickConnectedDevice -> disconnect(action.device)
			ManualBluetoothCommunicationAction.ClearMessages -> _messages.value = emptyList()
			is ManualBluetoothCommunicationAction.ClickMessage -> {
				if (!action.message.isFromLocalUser) {
					lapisBt.connectedDevices.value.find { it.address.value == action.message.senderAddress }?.let {
						_selectedDevice.value = DeviceSelection.Device(it)
					}
				}
			}
			is ManualBluetoothCommunicationAction.EditBluetoothDeviceName -> {
				_enteredBluetoothDeviceName.value = lapisBt.bluetoothDeviceName.value
			}
			is ManualBluetoothCommunicationAction.EnterBluetoothDeviceName -> {
				_enteredBluetoothDeviceName.value = action.bluetoothDeviceName
			}
			is ManualBluetoothCommunicationAction.SaveBluetoothDeviceName -> {
				val newBluetoothDeviceName = _enteredBluetoothDeviceName.value ?: return

				if (lapisBt.setBluetoothDeviceName(newBluetoothDeviceName)) {
					_enteredBluetoothDeviceName.value = null
				}
				else {
					androidHelper.showToast("Couldn't change the bluetooth name")
				}
			}
			is ManualBluetoothCommunicationAction.CheckUseSecureConnection -> {
				_useSecureConnection.value = action.enabled
			}
			is ManualBluetoothCommunicationAction.SelectTargetDeviceToMessage -> {
				_selectedDevice.value = DeviceSelection.Device(action.connectedDevice)
			}
			is ManualBluetoothCommunicationAction.SelectAllDevicesToMessage -> {
				_selectedDevice.value = DeviceSelection.AllDevices
			}
			is ManualBluetoothCommunicationAction.EnableBluetooth -> {
				_scope.launch {
					requestPermissionsBeforeExecuting {
					}
				}
			}
			is ManualBluetoothCommunicationAction.PairDevice -> {
				_scope.launch {
					lapisBt.startDevicePairing(action.device.address)
				}
			}
			is ManualBluetoothCommunicationAction.UnpairDevice -> {
				_scope.launch {
					lapisBt.unpairDevice(action.device.address)
				}
			}
		}
	}

	private fun connectOrSelect(device: BluetoothDevice) {
		if (device.connectionState == BluetoothDevice.ConnectionState.Connected) {
			_selectedDevice.value = DeviceSelection.Device(device)
			return
		}

		_scope.launch {
			if (device.connectionState == BluetoothDevice.ConnectionState.Connecting) {
				lapisBt.cancelConnectionAttempt(device.address)
			}
			else {
				requestPermissionsBeforeExecuting {
					lapisBt.stopScan()
					val result = if (_useSecureConnection.value) {
						lapisBt.connectToDevice(device.address, ConnectionUuid)
					}
					else {
						lapisBt.connectToDeviceWithoutPairing(device.address, ConnectionUuid)
					}
					handleConnectionResult(result)
				}
			}
		}
	}

	private fun handleConnectionResult(result: LapisBt.ConnectionResult) {
		when (result) {
			is LapisBt.ConnectionResult.ConnectionEstablished -> Unit
			LapisBt.ConnectionResult.BluetoothDisabled -> androidHelper.showToast("Bluetooth is off")
			LapisBt.ConnectionResult.BluetoothNotSupported -> androidHelper.showToast("Bluetooth Classic is unavailable")
			LapisBt.ConnectionResult.MissingPermission -> androidHelper.showToast("Bluetooth connection permission is required")
			LapisBt.ConnectionResult.CouldNotConnect -> androidHelper.showToast("Could not open a Bluetooth connection")
		}
	}

	private suspend fun receiveMessages(session: LapisBtSession) {
		val device = session.remoteDevice
		try {
			session.receiveData { stream ->
				val reader = stream.bufferedReader(Charsets.UTF_8)
				while (true) {
					val message = reader.readLine() ?: break
					if (message.isNotEmpty()) {
						_messages.update { it + BluetoothMessage(device.name, device.address.value, message, isRead = false) }
					}
				}
			}
		}
		finally {
			if (session.isConnected) session.disconnect()
		}
	}

	private fun disconnect(device: BluetoothDevice) {
		val session = lapisBt.activeSessions.value[device.address]?.takeIf { it.serviceUuid == ConnectionUuid } ?: return
		_scope.launch {
			if (!session.disconnect()) androidHelper.showToast("Could not disconnect from ${device.name ?: device.address}")
		}
	}

	private suspend fun sendMessage(message: String) {
		if (message.isBlank() || !sendMutex.tryLock()) return
		try {
			val sessions = lapisBt.activeSessions.value
			val targets = when (val selected = _selectedDevice.value) {
				DeviceSelection.None -> emptyList()
				DeviceSelection.AllDevices -> sessions.values.toList()
				is DeviceSelection.Device -> listOfNotNull(sessions[selected.device.address])
			}.filter { it.serviceUuid == ConnectionUuid && it.isConnected }
			if (targets.isEmpty()) {
				androidHelper.showToast("Select a connected device")
				return
			}

			val bytes = (message.trimEnd('\r', '\n') + "\n").encodeToByteArray()
			val sentCount = coroutineScope {
				targets.map { session ->
					async {
						session.sendData {
							it.write(bytes)
							it.flush()
						}
					}
				}.awaitAll().count { it }
			}
			if (sentCount > 0) {
				_messages.update {
					it + BluetoothMessage(null, _currentDeviceAddress.value.orEmpty(), message, isRead = true, isFromLocalUser = true)
				}
				_enteredMessage.update { if (it == message) "" else it }
			}
			if (sentCount < targets.size) androidHelper.showToast("Message sent to $sentCount of ${targets.size} devices")
		}
		finally {
			sendMutex.unlock()
		}
	}

	private suspend fun requestPermissionsBeforeExecuting(
		enableBluetooth: Boolean = true,
		action: suspend () -> Unit,
	) {
		val result = bluetoothPermissionController.request()
		if (result.allArePermanentlyDenied) {
			_permissionDialog.value = PermissionDialogState(
				title = "Permission Denied",
				message = "Please, enable bluetooth permissions in settings.",
				actionName = "Settings",
				onAction = {
					androidHelper.openAppSettings()
					_permissionDialog.value = null
				},
				onDismissRequest = {
					_permissionDialog.value = null
				},
			)
			return
		}
		if (result.values.any { !it.isGranted }) {
			androidHelper.showToast("You have to grant the permissions to perform the operation")
			return
		}

		val shouldShowEnableBluetoothDialog = enableBluetooth
			&& !lapisBt.state.value.isOn
			&& result.values.all { it == PermissionState.Granted }
		if (shouldShowEnableBluetoothDialog) {
			if (lapisBt.requestEnableBluetooth()) {
				action()
			}
			else {
				androidHelper.showToast("Please, enable Bluetooth to perform the operation.")
			}
			return
		}

		action()
	}

	override fun onServiceUnregistered() {
		lapisBt.dispose()
		_scope.cancel()
	}


	companion object {
		//private val ConnectionUuid = UUID.fromString("afd70479-c800-4e92-b626-1474e450c08e")
		private val ConnectionUuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
		private const val ConnectionName = "ManualBluetoothCommunicationService"
	}
}
