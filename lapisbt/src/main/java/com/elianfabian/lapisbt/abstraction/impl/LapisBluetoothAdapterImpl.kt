package com.elianfabian.lapisbt.abstraction.impl

import android.bluetooth.BluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import java.util.UUID

internal class LapisBluetoothAdapterImpl(
	private val adapter: BluetoothAdapter?,
) : LapisBluetoothAdapter {

	override val name: String? get() = adapter?.name

	override val isEnabled: Boolean get() = adapter?.isEnabled == true

	override val isDiscovering: Boolean get() = adapter?.isDiscovering == true

	override val scanMode: Int get() = adapter?.scanMode ?: BluetoothAdapter.SCAN_MODE_NONE


	override fun setName(name: String): Boolean {
		return adapter?.setName(name) == true
	}

	override fun startDiscovery(): Boolean {
		return adapter?.startDiscovery() == true
	}

	override fun cancelDiscovery(): Boolean {
		return adapter?.cancelDiscovery() == true
	}

	override fun listenUsingRfcommWithServiceRecord(name: String, uuid: UUID): LapisBluetoothServerSocket {
		val socket = requireAdapter().listenUsingRfcommWithServiceRecord(name, uuid)
		return LapisBluetoothServerSocketImpl(socket)
	}

	override fun listenUsingInsecureRfcommWithServiceRecord(name: String, uuid: UUID): LapisBluetoothServerSocket {
		val socket = requireAdapter().listenUsingInsecureRfcommWithServiceRecord(name, uuid)
		return LapisBluetoothServerSocketImpl(socket)
	}

	override fun getRemoteDevice(address: String): LapisBluetoothDevice {
		val androidDevice = requireAdapter().getRemoteDevice(address)

		return LapisBluetoothDeviceImpl(androidDevice)
	}

	override fun getBondedDevices(): List<LapisBluetoothDevice>? {
		return adapter?.bondedDevices?.map { androidDevice ->
			LapisBluetoothDeviceImpl(androidDevice)
		}
	}

	private fun requireAdapter(): BluetoothAdapter = checkNotNull(adapter) { "Android Bluetooth adapter is unavailable" }
}
