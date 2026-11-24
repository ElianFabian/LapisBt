package com.elianfabian.bluetooth_testing

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.elianfabian.lapisbt.model.BluetoothDevice

class TestingBroadcastReceiver : BroadcastReceiver() {

	override fun onReceive(context: Context, intent: Intent) {
		Log.i(TAG, "START onReceive: ${intent.contentToString()}")

		val lapisBt = (context.applicationContext as Application).lapisBt

		val value: String = when (intent.action) {
			"get-state" -> {
				lapisBt.state.value.toString()
			}
			"get-bluetoothName" -> {
				lapisBt.bluetoothDeviceName.value.toString()
			}
			"get-isScanning" -> {
				lapisBt.isScanning.value.toString()
			}
			"get-scanMode" -> {
				lapisBt.scanMode.value.toString()
			}
			"get-activeBluetoothServersUuids" -> {
				lapisBt.activeBluetoothServersUuids.value.toJson()
			}
			"get-scannedDevices" -> {
				lapisBt.scannedDevices.value.map { it.device }.toJson()
			}
			"get-pairedDevices" -> {
				lapisBt.pairedDevices.value.toJson()
			}
			"get-connectedDevices" -> {
				lapisBt.connectedDevices.value.toJson()
			}
			"get-remoteDevice" -> {
				val address = BluetoothDevice.Address(intent.getStringExtra("address")!!)
				lapisBt.getRemoteDevice(address).toJson()
			}
			"get-read-result" -> {
				val operationId = requireNotNull(intent.getStringExtra("operationId"))
				BluetoothTestingService.readResults.remove(operationId) ?: "pending"
			}
			else -> throw UnsupportedOperationException("The action '${intent.action}' is not supported.")
		}

		setResult(Activity.RESULT_OK, value, Bundle.EMPTY)

		Log.i(TAG, "END onReceive: action: ${intent.action}, resultCode: $resultCode, resultData: $resultData")
	}


	companion object {
		const val TAG = "TestingBroadcastReceiver"
	}
}
