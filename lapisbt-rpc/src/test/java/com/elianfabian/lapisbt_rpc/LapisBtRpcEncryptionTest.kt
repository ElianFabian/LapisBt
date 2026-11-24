package com.elianfabian.lapisbt_rpc

import com.elianfabian.LapisBtRpcConfig
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.annotation.InternalBluetoothReflectionApi
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt_rpc.annotation.LapisMethod
import com.elianfabian.lapisbt_rpc.annotation.LapisParam
import com.elianfabian.lapisbt_rpc.annotation.LapisRpc
import com.elianfabian.lapisbt_rpc.exception.LapisHandshakeException
import com.elianfabian.lapisbt_rpc.util.LapisKeyExchange
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class, InternalBluetoothReflectionApi::class)
class LapisBtRpcEncryptionTest {

	private val serviceUuid = UUID.randomUUID()
	private val aesKey = ByteArray(32) { it.toByte() }

	@Before
	fun setUp() {
		Dispatchers.setMain(UnconfinedTestDispatcher())
	}

	@After
	fun tearDown() {
		Dispatchers.resetMain()
	}

	@Test
	fun `rpc call works with manual encryption enabled`() = runTest(timeout = 10.seconds) {
		val environment = LapisBt.newSimulatedBluetoothEnvironment()
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()

		val phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.console())
		val peripheralRpc = LapisBtRpc.newInstance(peripheral.lapisBt, logger = LapisLogger.console())

		phoneRpc.setEncryption(peripheral.address, LapisEncryption.aesGcm(aesKey))
		peripheralRpc.setEncryption(phone.address, LapisEncryption.aesGcm(aesKey))

		val serverJob = launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("SecureService", serviceUuid)
		}

		phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)
		peripheralRpc.registerBluetoothServerService<SecureService>(phone.address, SecureServiceImpl())

		val client = phoneRpc.getOrCreateBluetoothClientService<SecureService>(peripheral.address)
		assertThat(client.echo("Hello")).isEqualTo("Hello")

		serverJob.cancel()
		phoneRpc.dispose()
		peripheralRpc.dispose()
		environment.dispose()
	}

	@Test
	fun `rpc works with automatic encryption and ecdh handshake`() = runTest(timeout = 10.seconds) {
		val environment = LapisBt.newSimulatedBluetoothEnvironment()
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()

		val phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.console())
		val peripheralRpc = LapisBtRpc.newInstance(peripheral.lapisBt, logger = LapisLogger.console())

		phoneRpc.setEncryption(peripheral.address, LapisEncryption.automatic())
		peripheralRpc.setEncryption(phone.address, LapisEncryption.automatic())

		val serverJob = launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("SecureService", serviceUuid)
		}

		phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)
		peripheralRpc.registerBluetoothServerService<SecureService>(phone.address, SecureServiceImpl())

		val client = phoneRpc.getOrCreateBluetoothClientService<SecureService>(peripheral.address)
		assertThat(client.echo("Auto")).isEqualTo("Auto")

		serverJob.cancel()
		phoneRpc.dispose()
		peripheralRpc.dispose()
		environment.dispose()
	}

	@Test
	fun `pinned automatic encryption is negotiated again after reconnect`() = runTest(timeout = 10.seconds) {
		val environment = LapisBt.newSimulatedBluetoothEnvironment(createLogger = { LapisLogger.Silent })
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()
		val keys = Channel<ByteArray>(Channel.UNLIMITED)
		val phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.Silent, interceptor = object : LapisInterceptor {
			override suspend fun interceptHandshakeSuccess(
				deviceAddress: BluetoothDevice.Address,
				remotePublicKeyBytes: ByteArray,
				sharedSecret: ByteArray,
				sessionKey: ByteArray?,
			) {
				keys.send(checkNotNull(sessionKey).copyOf())
			}
		})
		val peripheralRpc = LapisBtRpc.newInstance(peripheral.lapisBt, logger = LapisLogger.Silent)
		val peripheralKey = LapisEncryption.generateKeyPair()
		try {
			phoneRpc.setEncryption(peripheral.address, LapisEncryption.automatic(LapisEncryption.calculatePublicKeyHash(peripheralKey.public)))
			peripheralRpc.setEncryption(phone.address, LapisEncryption.automatic(keyPair = peripheralKey))
			peripheralRpc.registerBluetoothServerService<SecureService>(phone.address, SecureServiceImpl())

			suspend fun connect(): SecureService {
				val listener = backgroundScope.launch {
					peripheral.lapisBt.startBluetoothServerWithoutPairing("SecureService", serviceUuid)
				}
				peripheral.lapisBt.activeBluetoothServersUuids.first { serviceUuid in it }
				assertThat(phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid))
					.isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
				listener.join()
				return phoneRpc.getOrCreateBluetoothClientService<SecureService>(peripheral.address)
			}

			val first = connect()
			assertThat(first.echo("first")).isEqualTo("first")
			val firstKey = keys.receive()

			assertThat(phone.lapisBt.disconnectFromDevice(peripheral.address)).isTrue()
			peripheral.lapisBt.connectedDevices.first { it.isEmpty() }

			val second = connect()
			assertThat(second).isNotSameInstanceAs(first)
			assertThat(second.echo("second")).isEqualTo("second")
			assertThat(keys.receive()).isNotEqualTo(firstKey)
		}
		finally {
			phoneRpc.dispose()
			peripheralRpc.dispose()
			environment.dispose()
			keys.close()
		}
	}

	@Test
	fun `server requiring automatic encryption rejects plaintext before invoking a handler`() = runTest(timeout = 8.seconds) {
		val environment = LapisBt.newSimulatedBluetoothEnvironment(createLogger = { LapisLogger.Silent })
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()
		val phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.Silent)
		val peripheralRpc = LapisBtRpc.newInstance(peripheral.lapisBt, logger = LapisLogger.Silent)
		val invoked = CompletableDeferred<Unit>()
		try {
			peripheralRpc.setEncryption(phone.address, LapisEncryption.automatic())
			peripheralRpc.registerBluetoothServerService<SecureService>(phone.address, object : SecureService by SecureServiceImpl() {
				override suspend fun echo(message: String): String {
					invoked.complete(Unit)
					return message
				}
			})
			backgroundScope.launch {
				peripheral.lapisBt.startBluetoothServerWithoutPairing("SecureService", serviceUuid)
			}
			peripheral.lapisBt.activeBluetoothServersUuids.first { serviceUuid in it }
			assertThat(phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid))
				.isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
			val client = phoneRpc.getOrCreateBluetoothClientService<SecureService>(peripheral.address)

			val call = async { runCatching { client.echo("plaintext") } }
			val rejected = select<Boolean> {
				invoked.onAwait { false }
				call.onAwait { it.isFailure }
			}
			assertThat(rejected).isTrue()
			assertThat(invoked.isCompleted).isFalse()
		}
		finally {
			phoneRpc.dispose()
			peripheralRpc.dispose()
			environment.dispose()
		}
	}

	@Test
	fun `rpc works after manual handshake key exchange`() = runTest(timeout = 15.seconds) {
		val environment = LapisBt.newSimulatedBluetoothEnvironment()
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()

		val phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.console())
		val peripheralRpc = LapisBtRpc.newInstance(peripheral.lapisBt, logger = LapisLogger.console())

		// Generate real EC keys for the manual exchange
		val phoneKeyPair = LapisEncryption.generateKeyPair()
		val peripheralKeyPair = LapisEncryption.generateKeyPair()

		val handshakeServiceImpl = HandshakeServiceImpl(peripheralKeyPair.public.encoded)
		peripheralRpc.registerBluetoothServerService<HandshakeService>(phone.address, handshakeServiceImpl)

		val serverJob = launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("SecureService", serviceUuid)
		}

		phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)

		// 1. Manual exchange over plaintext RPC
		val handshakeClient = phoneRpc.getOrCreateBluetoothClientService<HandshakeService>(peripheral.address)
		val receivedPeripheralPublicKey = handshakeClient.exchangeKey(phoneKeyPair.public.encoded)

		// 2. Derive the Shared Secret on both sides
		val phoneSharedSecret = LapisKeyExchange.deriveSharedSecret(phoneKeyPair.private, receivedPeripheralPublicKey)
		val peripheralSharedSecret = LapisKeyExchange.deriveSharedSecret(peripheralKeyPair.private, handshakeServiceImpl.receivedClientKey!!)

		// 3. Activate encryption using the fromSharedSecret helper
		phoneRpc.setEncryption(peripheral.address, LapisEncryption.fromSharedSecret(phoneSharedSecret))
		peripheralRpc.setEncryption(phone.address, LapisEncryption.fromSharedSecret(peripheralSharedSecret))

		// 4. Verify encrypted communication
		peripheralRpc.registerBluetoothServerService<SecureService>(phone.address, SecureServiceImpl())
		val secureClient = phoneRpc.getOrCreateBluetoothClientService<SecureService>(peripheral.address)

		assertThat(secureClient.echo("Manual success")).isEqualTo("Manual success")

		serverJob.cancel()
		phoneRpc.dispose()
		peripheralRpc.dispose()
		environment.dispose()
	}

	@Test
	fun `handshake times out when remote doesn't respond`() = runTest(timeout = 10.seconds) {
		val environment = LapisBt.newSimulatedBluetoothEnvironment()
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()

		val phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.console())
		val peripheralRpc = LapisBtRpc.newInstance(
			peripheral.lapisBt,
			logger = LapisLogger.console(),
			config = LapisBtRpcConfig(handshakeTimeout = 3.seconds)
		)

		phoneRpc.setEncryption(peripheral.address, LapisEncryption.automatic())
		// Peripheral does not support encryption
		peripheralRpc.setEncryption(phone.address, null)

		val serverJob = launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("SecureService", serviceUuid)
		}

		phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)
		peripheralRpc.registerBluetoothServerService<SecureService>(phone.address, SecureServiceImpl())

		val client = phoneRpc.getOrCreateBluetoothClientService<SecureService>(peripheral.address)

		val pendingCalls = List(2) {
			async { runCatching { client.echo("timeout") }.exceptionOrNull() }
		}
		for (call in pendingCalls) {
			assertThat(call.await()).isInstanceOf(LapisHandshakeException::class.java)
		}

		val retryFailure = runCatching { client.echo("after timeout") }.exceptionOrNull()
		assertThat(retryFailure).isInstanceOf(LapisHandshakeException::class.java)

		serverJob.cancel()
		phoneRpc.dispose()
		peripheralRpc.dispose()
		environment.dispose()
	}
}

@LapisRpc("SecureService")
interface SecureService {

	@LapisMethod("echo")
	suspend fun echo(
		@LapisParam("message")
		message: String,
	): String

	@LapisMethod("stream")
	fun stream(
		@LapisParam("count")
		count: Int,
	): Flow<Int>
}

class SecureServiceImpl : SecureService {

	override suspend fun echo(message: String): String = message
	override fun stream(count: Int): Flow<Int> = (0 until count).toList().asFlow()
}

@LapisRpc("HandshakeService")
interface HandshakeService {

	@LapisMethod("exchangeKey")
	suspend fun exchangeKey(
		@LapisParam("clientKey")
		clientKey: ByteArray,
	): ByteArray
}

class HandshakeServiceImpl(private val serverKey: ByteArray) : HandshakeService {
	var receivedClientKey: ByteArray? = null

	override suspend fun exchangeKey(clientKey: ByteArray): ByteArray {
		receivedClientKey = clientKey
		return serverKey
	}
}
