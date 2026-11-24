package com.elianfabian.lapisbt.abstraction.impl

import android.annotation.SuppressLint
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import androidx.annotation.RequiresApi
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import com.elianfabian.lapisbt.annotation.InternalBluetoothReflectionApi
import com.elianfabian.lapisbt.util.AndroidBluetoothDevice
import java.util.UUID

internal class LapisBluetoothDeviceImpl(
	private val device: AndroidBluetoothDevice,
) : LapisBluetoothDevice {

	override val address: String get() = device.address

	override val name: String?
		get() = try {
			device.name
		}
		catch (_: SecurityException) {
			null
		}

	override val alias: String?
		get() = try {
			if (Build.VERSION.SDK_INT >= 30) device.alias else null
		}
		catch (_: SecurityException) {
			null
		}

	override val uuids: List<UUID>?
		get() = try {
			device.uuids?.map { it.uuid }
		}
		catch (_: SecurityException) {
			null
		}

	override val deviceClass: Int?
		get() = readBluetoothClass()?.deviceClass

	override val majorDeviceClass: Int?
		get() = readBluetoothClass()?.majorDeviceClass

	private fun readBluetoothClass() = try {
		device.bluetoothClass
	}
	catch (_: SecurityException) {
		null
	}

	override val addressType: Int
		get() = if (Build.VERSION.SDK_INT >= 35) {
			device.addressType
		}
		else -1

	override val type: Int
		get() = try {
			device.type
		}
		catch (_: SecurityException) {
			AndroidBluetoothDevice.DEVICE_TYPE_UNKNOWN
		}

	override val bondState: Int
		get() = try {
			device.bondState
		}
		catch (_: SecurityException) {
			AndroidBluetoothDevice.BOND_NONE
		}

	// LapisBtImpl reports permission loss during RFCOMM socket setup.
	@SuppressLint("MissingPermission")
	override fun createRfcommSocketToServiceRecord(uuid: UUID): LapisBluetoothSocket {
		val bluetoothSocket = device.createRfcommSocketToServiceRecord(uuid)
		return LapisBluetoothSocketImpl(bluetoothSocket)
	}

	@SuppressLint("MissingPermission")
	override fun createInsecureRfcommSocketToServiceRecord(uuid: UUID): LapisBluetoothSocket {
		val bluetoothSocket = device.createInsecureRfcommSocketToServiceRecord(uuid)
		return LapisBluetoothSocketImpl(bluetoothSocket)
	}

	override fun createBond(): Boolean = try {
		device.createBond()
	}
	catch (_: SecurityException) {
		false
	}

	@RequiresApi(31)
	override fun setAlias(alias: String?): Int = try {
		device.setAlias(alias)
	}
	catch (_: SecurityException) {
		BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION
	}

	override fun setPin(pin: ByteArray): Boolean = try {
		device.setPin(pin)
	}
	catch (_: SecurityException) {
		false
	}

	override fun fetchUuidsWithSdp(): Boolean = try {
		device.fetchUuidsWithSdp()
	}
	catch (_: SecurityException) {
		false
	}

	@InternalBluetoothReflectionApi
	override fun removeBond(): Boolean {
		try {
			val method = device.javaClass.getMethod("removeBond")

			return method.invoke(device) as Boolean
		}
		catch (_: Exception) {
			return false
		}
	}

	@InternalBluetoothReflectionApi
	override fun cancelBondProcess(): Boolean {
		try {
			val method = device.javaClass.getMethod("cancelBondProcess")

			return method.invoke(device) as Boolean
		}
		catch (_: Exception) {
			return false
		}
	}

	// TODO: I'm not sure if this may be useful, we'll probably end up removing it
	@InternalBluetoothReflectionApi
	override fun isConnected(): Boolean {
		try {
			val method = device.javaClass.getMethod("isConnected")

			return method.invoke(device) as Boolean
		}
		catch (_: Exception) {
			return false
		}
	}

	// TODO: we should test this and see if it could be useful
	@InternalBluetoothReflectionApi
	override fun isEncrypted(): Boolean {
		try {
			val method = device.javaClass.getMethod("isEncrypted")

			return method.invoke(device) as Boolean
		}
		catch (_: Exception) {
			return false
		}
	}

	override fun toString(): String {
		return "LapisBluetoothDeviceImpl(address='$address', name=$name, alias=$alias, uuids=$uuids, deviceClass=$deviceClass, majorDeviceClass=$majorDeviceClass, addressType=$addressType, type=$type, bondState=$bondState)"
	}
}
