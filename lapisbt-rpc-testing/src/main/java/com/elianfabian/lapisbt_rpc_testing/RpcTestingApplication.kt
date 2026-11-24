package com.elianfabian.lapisbt_rpc_testing

import android.app.Application
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.LapisBtRpc
import com.elianfabian.lapisbt_rpc.LapisInterceptor
import java.util.concurrent.atomic.AtomicInteger

class RpcTestingApplication : Application() {

	lateinit var lapisBt: LapisBt
		private set

	lateinit var lapisBtRpc: LapisBtRpc
		private set

	val handshakeCount = AtomicInteger()

	override fun onCreate() {
		super.onCreate()

		lapisBt = LapisBt.newInstance(this, logger = LapisLogger.android())
		lapisBtRpc = LapisBtRpc.newInstance(lapisBt, interceptor = object : LapisInterceptor {
			override suspend fun interceptHandshakeSuccess(
				deviceAddress: BluetoothDevice.Address,
				remotePublicKeyBytes: ByteArray,
				sharedSecret: ByteArray,
				sessionKey: ByteArray?,
			) {
				handshakeCount.incrementAndGet()
			}
		})
	}
}

val Application.rpcTestingApp: RpcTestingApplication get() = (this as RpcTestingApplication)
val Application.lapisBt: LapisBt get() = rpcTestingApp.lapisBt
val Application.lapisBtRpc: LapisBtRpc get() = rpcTestingApp.lapisBtRpc
