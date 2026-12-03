package com.elianfabian.lapisbt_rpc_testing

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.google.gson.Gson

class RpcTestingBroadcastReceiver : BroadcastReceiver() {

	private val gson = Gson()

	override fun onReceive(context: Context, intent: Intent) {
		val action = intent.action ?: return
		Log.i(TAG, "onReceive: $action")

		val rpcTestingApp = context.applicationContext as RpcTestingApplication
		val lapisBt = rpcTestingApp.lapisBt

		val resultValue: String = when (action) {
			"get-connected-devices" -> {
				gson.toJson(lapisBt.connectedDevices.value.map { it.address.value })
			}
			"get-attached-rpc-peers" -> {
				gson.toJson(rpcTestingApp.sessionRpc.connections.value.keys.map { address -> address.value })
			}
			"get-activeBluetoothServersUuids" -> {
				gson.toJson(lapisBt.activeBluetoothServersUuids.value)
			}
			"get-last-rpc-result" -> {
				RpcTestingService.lastRpcResult.value ?: "null"
			}
			"get-handshake-count" -> rpcTestingApp.handshakeCount.get().toString()
			"get-last-connect-result" -> RpcTestingService.lastConnectResult.value ?: "pending"
			"get-last-listen-result" -> RpcTestingService.lastListenResult.value ?: "pending"
			else -> "Unsupported action: $action"
		}

		setResult(Activity.RESULT_OK, resultValue, Bundle.EMPTY)
	}

	companion object {
		const val TAG = "RpcTestingBroadcastReceiver"
	}
}
