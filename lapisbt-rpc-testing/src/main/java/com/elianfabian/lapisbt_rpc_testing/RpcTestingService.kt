package com.elianfabian.lapisbt_rpc_testing

import android.content.Intent
import android.util.Log
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.LapisEncryption
import com.elianfabian.lapisbt_rpc.getClient
import com.elianfabian.lapisbt_rpc.getOrCreateBluetoothClientService
import com.elianfabian.lapisbt_rpc.registerBluetoothServerService
import com.elianfabian.lapisbt_rpc.unregisterBluetoothServerService
import com.elianfabian.testing.HardwareTestService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class RpcTestingService : HardwareTestService() {

	override val notificationTitle = "LapisBt RPC hardware tests"
	private val lapisBt by lazy { application.lapisBt }
	private val lapisBtRpc by lazy { application.lapisBtRpc }
	private var _useSessionRpc = false

	companion object {
		const val TAG = "RpcTestingService"
		val lastRpcResult = MutableStateFlow<String?>(null)
		val lastConnectResult = MutableStateFlow<String?>(null)
		val lastListenResult = MutableStateFlow<String?>(null)
	}

	override fun onCreate() {
		super.onCreate()
		testScope.launch {
			lapisBt.events.collect { event ->
				Log.i(TAG, "Bluetooth event: $event")
				if (_useSessionRpc) {
					return@collect
				}
				when (event) {
					is LapisBt.Event.OnDeviceConnected -> {
						Log.i(TAG, "Registering RPC services for ${event.device.address}")
						lapisBtRpc.registerBluetoothServerService<TestService>(
							deviceAddress = event.device.address,
							server = TestServiceServer()
						)
						lapisBtRpc.registerBluetoothServerService<SecondaryService>(
							deviceAddress = event.device.address,
							server = SecondaryServiceServer()
						)
					}
					is LapisBt.Event.OnDeviceDisconnected -> {
						Log.i(TAG, "Unregistering RPC services for ${event.device.address}")
						lapisBtRpc.unregisterBluetoothServerService<TestService>(event.device.address)
						lapisBtRpc.unregisterBluetoothServerService<SecondaryService>(event.device.address)
					}
					else -> {}
				}
			}
		}
	}

	override fun onCommandFailed(action: String, error: Exception) {
		super.onCommandFailed(action, error)
		lastRpcResult.value = "Error: ${error.message}"
	}

	override suspend fun handleCommand(action: String, intent: Intent) {
		val address = intent.getStringExtra("address")?.let { value -> BluetoothDevice.Address(value) }
		val uuid = intent.getStringExtra("uuid")?.let { value -> UUID.fromString(value) }
		val automaticEncryption = intent.getBooleanExtra("configureAutomaticEncryption", false)
		if (action == "start-server" || action == "connect-device") {
			_useSessionRpc = intent.getBooleanExtra("useSessionRpc", false)
			if (!_useSessionRpc && address != null && automaticEncryption) {
				lapisBtRpc.setEncryption(address, LapisEncryption.automatic())
			}
		}

		when (action) {
			"start-server" -> {
				if (uuid != null) {
					lastListenResult.value = null
					val result = lapisBt.startBluetoothServerWithoutPairing("RpcTest", uuid)
					attachIfExplicit(result, automaticEncryption)
					lastListenResult.value = result::class.simpleName
				}
			}
			"stop-server" -> {
				uuid?.let { lapisBt.stopBluetoothServer(it) }
			}
			"connect-device" -> {
				if (address != null && uuid != null) {
					lastConnectResult.value = null
					val result = lapisBt.connectToDeviceWithoutPairing(address, uuid, maxRetries = 6, retryDelay = 1.seconds)
					attachIfExplicit(result, automaticEncryption)
					lastConnectResult.value = result::class.simpleName
				}
			}
			"disconnect-device" -> {
				address?.let { lapisBt.disconnectFromDevice(it) }
			}
			"call-greet" -> {
				address?.let {
					val service = client<TestService>(it)
					val name = intent.getStringExtra("name") ?: "World"
					val result = service.greet(name)
					logResult("call-greet", result)
				}
			}
			"call-add" -> {
				address?.let {
					val service = client<TestService>(it)
					val a = intent.getIntExtra("a", 0)
					val b = intent.getIntExtra("b", 0)
					val result = service.add(a, b)
					logResult("call-add", result.toString())
				}
			}
			"call-counter" -> {
				address?.let {
					val service = client<TestService>(it)
					val results = mutableListOf<Int>()
					service.counter().collect { count -> results.add(count) }
					logResult("call-counter", results.toString())
				}
			}
			"call-get-request-info" -> {
				address?.let {
					val service = client<TestService>(it)
					val result = service.getRequestInfo()
					logResult("call-get-request-info", result)
				}
			}
			"call-ping" -> {
				address?.let {
					val service = client<SecondaryService>(it)
					val result = service.ping()
					logResult("call-ping", result)
				}
			}
			"call-process-flow" -> {
				address?.let { address ->
					val service = client<TestService>(address)
					val dataArray = intent.getIntArrayExtra("data") ?: intArrayOf()
					val dataFlow = flow {
						dataArray.forEach { emit(it) }
					}
					val result = service.processFlow(dataFlow)
					logResult("call-process-flow", result.toString())
				}
			}
		}
	}

	private fun attachIfExplicit(result: LapisBt.ConnectionResult, automaticEncryption: Boolean) {
		if (_useSessionRpc && result is LapisBt.ConnectionResult.ConnectionEstablished) {
			val session = checkNotNull(result.session)
			val encryption = if (automaticEncryption) LapisEncryption.automatic() else null
			application.rpcTestingApp.sessionRpc.attach(session, encryption)
		}
	}

	private inline fun <reified T : Any> client(address: BluetoothDevice.Address): T {
		if (_useSessionRpc) {
			val rpc = application.rpcTestingApp.sessionRpc
			return rpc.connections.value.getValue(address).getClient<T>()
		}
		return lapisBtRpc.getOrCreateBluetoothClientService<T>(address)
	}

	private fun logResult(action: String, result: String) {
		Log.i(TAG, "RPC Result ($action): $result")
		lastRpcResult.value = result
	}
}
