package com.elianfabian.lapisbt.abstraction.impl

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import java.util.UUID

internal class LapisBluetoothAdapterImpl(
	private val adapter: BluetoothAdapter?,
) : LapisBluetoothAdapter {

	override val name: String?
		get() = try {
			adapter?.name
		}
		catch (_: SecurityException) {
			null
		}

	override val isEnabled: Boolean get() = adapter?.isEnabled == true

	// LapisBtImpl checks scan permission and handles revocation around these calls.
	@get:SuppressLint("MissingPermission")
	override val isDiscovering: Boolean get() = adapter?.isDiscovering == true

	@get:SuppressLint("MissingPermission")
	override val scanMode: Int get() = adapter?.scanMode ?: BluetoothAdapter.SCAN_MODE_NONE


	override fun setName(name: String): Boolean {
		return try {
			adapter?.setName(name) == true
		}
		catch (_: SecurityException) {
			false
		}
	}

	@SuppressLint("MissingPermission")
	override fun startDiscovery(): Boolean {
		return adapter?.startDiscovery() == true
	}

	@SuppressLint("MissingPermission")
	override fun cancelDiscovery(): Boolean {
		return adapter?.cancelDiscovery() == true
	}

	// Socket setup propagates permission failures so LapisBtImpl can return MissingPermission.
	@SuppressLint("MissingPermission")
	override fun listenUsingRfcommWithServiceRecord(name: String, uuid: UUID): LapisBluetoothServerSocket {
		val socket = requireAdapter().listenUsingRfcommWithServiceRecord(name, uuid)
		return LapisBluetoothServerSocketImpl(socket)
	}

	@SuppressLint("MissingPermission")
	override fun listenUsingInsecureRfcommWithServiceRecord(name: String, uuid: UUID): LapisBluetoothServerSocket {
		val socket = requireAdapter().listenUsingInsecureRfcommWithServiceRecord(name, uuid)
		return LapisBluetoothServerSocketImpl(socket)
	}

	override fun getRemoteDevice(address: String): LapisBluetoothDevice {
		val androidDevice = requireAdapter().getRemoteDevice(address)

		return LapisBluetoothDeviceImpl(androidDevice)
	}

	override fun getBondedDevices(): List<LapisBluetoothDevice>? {
		return try {
			adapter?.bondedDevices?.map { androidDevice -> LapisBluetoothDeviceImpl(androidDevice) }
		}
		catch (_: SecurityException) {
			null
		}
	}

	private fun requireAdapter(): BluetoothAdapter = checkNotNull(adapter) { "Android Bluetooth adapter is unavailable" }
}
