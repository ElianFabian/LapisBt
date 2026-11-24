package com.elianfabian.lapisbt.broadcast_receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.elianfabian.lapisbt.util.AndroidBluetoothDevice

internal class DeviceConnectionStateChangeBroadcastReceiver(
	private val onDisconnected: (device: AndroidBluetoothDevice, transport: Int) -> Unit,
) : BroadcastReceiver() {

	@Suppress("DEPRECATION")
	override fun onReceive(context: Context, intent: Intent) {
		if (intent.action != AndroidBluetoothDevice.ACTION_ACL_DISCONNECTED) return
		val device = intent.getParcelableExtra<AndroidBluetoothDevice>(AndroidBluetoothDevice.EXTRA_DEVICE) ?: return
		val transport = if (Build.VERSION.SDK_INT >= 33) {
			intent.getIntExtra(AndroidBluetoothDevice.EXTRA_TRANSPORT, AndroidBluetoothDevice.TRANSPORT_AUTO)
		}
		else AndroidBluetoothDevice.TRANSPORT_AUTO
		onDisconnected(device, transport)
	}
}
