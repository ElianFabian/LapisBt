package com.elianfabian.lapisbt.simulated

import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Supplies insecure RFCOMM sockets for a simulated device running outside this process. */
public interface SimulatedRfcommTransport {
	/** Visible devices keyed by simulated Bluetooth address. */
	public val discoveredDevices: Flow<Map<String, String>> get() = emptyFlow()

	public fun getDeviceName(address: String): String? = null

	public fun createSocket(remoteDevice: LapisBluetoothDevice, serviceUuid: UUID): LapisBluetoothSocket

	public fun listen(
		serviceUuid: UUID,
		remoteDevice: (address: String) -> LapisBluetoothDevice,
	): LapisBluetoothServerSocket
}
