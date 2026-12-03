package com.elianfabian.lapisbt_rpc_testing

import android.app.Application
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.LapisBtRpc
import com.elianfabian.lapisbt_rpc.LapisInterceptor
import com.elianfabian.lapisbt_rpc.registerServer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class RpcTestingApplication : Application() {

	lateinit var lapisBt: LapisBt
		private set

	val handshakeCount = AtomicInteger()
	private val _interceptor = object : LapisInterceptor {
		override suspend fun interceptHandshakeSuccess(
			deviceAddress: BluetoothDevice.Address,
			remotePublicKeyBytes: ByteArray,
			sharedSecret: ByteArray,
			sessionKey: ByteArray?,
		) {
			handshakeCount.incrementAndGet()
		}
	}

	val lapisBtRpc by lazy { LapisBtRpc.newInstance(lapisBt, interceptor = _interceptor) }
	val sessionRpc by lazy {
		LapisBtRpc.newInstance(interceptor = _interceptor, callTimeout = 10.seconds).apply {
			registerServer<TestService>(TestServiceServer())
			registerServer<SecondaryService>(SecondaryServiceServer())
		}
	}

	override fun onCreate() {
		super.onCreate()
		lapisBt = LapisBt.newInstance(this, logger = LapisLogger.android())
	}
}

val Application.rpcTestingApp: RpcTestingApplication get() = (this as RpcTestingApplication)
val Application.lapisBt: LapisBt get() = rpcTestingApp.lapisBt
val Application.lapisBtRpc: LapisBtRpc get() = rpcTestingApp.lapisBtRpc
