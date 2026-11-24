package com.elianfabian.bluetooth_testing

import android.content.Intent
import android.util.Log
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.testing.HardwareTestService
import java.io.DataInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BluetoothTestingService : HardwareTestService() {
	override val notificationTitle = "LapisBt hardware tests"
	private val lapisBt by lazy { application.lapisBt }

	override suspend fun handleCommand(action: String, intent: Intent) {
		fun address() = BluetoothDevice.Address(requireNotNull(intent.getStringExtra("address")))
		fun uuid() = UUID.fromString(requireNotNull(intent.getStringExtra("uuid")))

		Log.i(TAG, "START $action")
		val result = when (action) {
			"start-scan" -> lapisBt.startScan()
			"stop-scan" -> lapisBt.stopScan()
			"start-server" -> lapisBt.startBluetoothServer("Test", uuid())
			"start-serverWithoutPairing" -> lapisBt.startBluetoothServerWithoutPairing("Test", uuid())
			"stop-server" -> lapisBt.stopBluetoothServer(uuid())
			"connectTo-device" -> lapisBt.connectToDevice(address(), uuid())
			"connectTo-deviceWithoutPairing" -> lapisBt.connectToDeviceWithoutPairing(address(), uuid())
			"disconnectFrom-device" -> lapisBt.disconnectFromDevice(address())
			"cancel-connectionAttempt" -> lapisBt.cancelConnectionAttempt(address())
			"pair-device" -> lapisBt.startDevicePairing(address())
			"unpair-device" -> lapisBt.unpairDevice(address())
			"set-bluetoothName" -> lapisBt.setBluetoothDeviceName(requireNotNull(intent.getStringExtra("name")))
			"send-data" -> {
				val bytes = requireNotNull(intent.getIntArrayExtra("bytes")).map { it.toByte() }.toByteArray()
				lapisBt.sendData(address()) { stream -> stream.write(bytes) }
			}
			"receive-data" -> {
				val operationId = requireNotNull(intent.getStringExtra("operationId"))
				val length = intent.getIntExtra("bytesLength", 0)
				require(length in 1..65_536)
				val bytes = ByteArray(length)
				val received = lapisBt.receiveData(address()) { stream -> DataInputStream(stream).readFully(bytes) }
				readResults[operationId] = if (received) bytes.toJson() else "closed"
			}
			"read-byte" -> {
				val operationId = requireNotNull(intent.getStringExtra("operationId"))
				var value = -1
				val read = lapisBt.receiveData(address()) { stream ->
					Log.i(TAG, "Read $operationId started")
					value = stream.read()
				}
				val outcome = if (read && value >= 0) "received $value" else "closed"
				Log.i(TAG, "Read $operationId finished: $outcome")
				outcome
			}
			else -> error("Unknown command '$action'")
		}
		Log.i(TAG, "END $action: $result")
	}

	companion object {
		private const val TAG = "BluetoothTestingService"
		internal val readResults = ConcurrentHashMap<String, String>()
	}
}
