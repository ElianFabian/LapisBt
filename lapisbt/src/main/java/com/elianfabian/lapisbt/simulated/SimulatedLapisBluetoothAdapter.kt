package com.elianfabian.lapisbt.simulated

import android.content.Context
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.abstraction.LapisBluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import com.elianfabian.lapisbt.abstraction.impl.LapisBluetoothAdapterImpl
import com.elianfabian.lapisbt.abstraction.impl.findBluetoothAdapter
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class SimulatedLapisBluetoothAdapter(
	private val bluetoothEvents: SimulatedLapisBluetoothEvents,
	private val config: SimulatedBluetoothConfiguration,
	private val environment: SimulatedBluetoothEnvironment,
	context: Context?,
	private val transport: SimulatedRfcommTransport? = null,
) : LapisBluetoothAdapter {

	private val _realAdapter = if (context != null) {
		LapisBluetoothAdapterImpl(
			adapter = context.findBluetoothAdapter(),
		)
	}
	else null

	internal var address: String = ""

	private var _name: String? = null

	override val name: String?
		get() {
			checkConnectPermission()
			return if (_realAdapter != null) {
				_realAdapter.name
			}
			else {
				_name ?: ("Device " + address.takeLast(5))
			}
		}

	override val isEnabled: Boolean
		get() {
			return _realAdapter?.isEnabled ?: (config.bluetoothState == LapisBt.BluetoothState.On)
		}

	private var _isDiscovering: Boolean = false
	private var discoveryJob: Job? = null
	override val isDiscovering: Boolean
		get() {
			checkScanPermission()
			return _realAdapter?.isDiscovering ?: _isDiscovering
		}

	override val scanMode: Int
		get() {
			checkScanPermission()
			return _realAdapter?.scanMode ?: config.scanMode
		}

	private fun checkScanPermission() {
		if (_realAdapter == null && config.apiLevel >= 31 && !config.isBluetoothScanGranted) {
			throw SecurityException("BLUETOOTH_SCAN is required")
		}
	}

	private fun checkConnectPermission() {
		if (_realAdapter == null && config.apiLevel >= 31 && !config.isBluetoothConnectGranted) {
			throw SecurityException("BLUETOOTH_CONNECT is required")
		}
	}

	override fun setName(name: String): Boolean {
		if (_realAdapter != null) {
			return _realAdapter.setName(name)
		}

		_name = name
		bluetoothEvents.emitDeviceName(name)

		return true
	}

	override fun startDiscovery(): Boolean {
		checkScanPermission()
		if (!isEnabled) {
			return false
		}
		if (config.needsLocationForScan && !config.isLocationEnabled) {
			return false
		}

		_isDiscovering = true
		bluetoothEvents.emitDiscovering(true)

		environment.getScannableDevices(address).forEach { device ->
			bluetoothEvents.emitDeviceFound(device, rssi = -60)
		}
		transport?.let { transport ->
			discoveryJob = environment.scope.launch {
				transport.discoveredDevices.collect { devices ->
					devices.forEach { (address, name) ->
						bluetoothEvents.emitDeviceFound(remoteDevice(address, name), rssi = -60)
					}
				}
			}
		}

		return true
	}

	override fun cancelDiscovery(): Boolean {
		checkScanPermission()
		_isDiscovering = false
		discoveryJob?.cancel()
		discoveryJob = null
		bluetoothEvents.emitDiscovering(false)
		return true
	}

	override fun listenUsingRfcommWithServiceRecord(name: String, uuid: UUID): LapisBluetoothServerSocket {
		val serverSocket = SimulatedLapisBluetoothServerSocket(
			environment = environment,
			address = address,
			serviceUuid = uuid
		)
		environment.registerServer(address, uuid, serverSocket, isSecure = true)
		return serverSocket
	}

	override fun listenUsingInsecureRfcommWithServiceRecord(name: String, uuid: UUID): LapisBluetoothServerSocket {
		if (transport != null) return transport.listen(uuid, ::getRemoteDevice)
		val serverSocket = SimulatedLapisBluetoothServerSocket(
			environment = environment,
			address = address,
			serviceUuid = uuid
		)
		environment.registerServer(address, uuid, serverSocket, isSecure = false)
		return serverSocket
	}

	override fun getRemoteDevice(address: String): LapisBluetoothDevice =
		remoteDevice(address, transport?.getDeviceName(address))

	private fun remoteDevice(address: String, name: String?): LapisBluetoothDevice {
		return SimulatedLapisBluetoothDevice(
			address = address,
			name = name,
			bluetoothEvents = bluetoothEvents,
			environment = environment,
			requesterAddress = this.address,
			transport = transport,
		)
	}

	override fun getBondedDevices(): List<LapisBluetoothDevice> {
		checkConnectPermission()
		return environment.getBondedDevicesFor(address)
	}
}
