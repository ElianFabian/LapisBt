package com.elianfabian.lapisbt_rpc

import com.elianfabian.LapisBtRpcConfig
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.annotation.InternalBluetoothReflectionApi
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothEnvironment
import com.elianfabian.lapisbt_rpc.annotation.LapisMethod
import com.elianfabian.lapisbt_rpc.annotation.LapisParam
import com.elianfabian.lapisbt_rpc.annotation.LapisRpc
import com.elianfabian.lapisbt_rpc.exception.DeviceNotConnectedException
import com.elianfabian.lapisbt_rpc.exception.LapisRemoteException
import com.elianfabian.lapisbt_rpc.model.LapisRequest
import com.elianfabian.lapisbt_rpc.model.LapisResponse
import com.elianfabian.lapisbt_rpc.serializer.LapisSerializer
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class, InternalBluetoothReflectionApi::class)
class LapisBtRpcRegularTest {

	private val serviceUuid = UUID.randomUUID()
	private lateinit var environment: SimulatedBluetoothEnvironment
	private lateinit var phone: SimulatedBluetoothDevice
	private lateinit var peripheral: SimulatedBluetoothDevice
	private lateinit var phoneRpc: LapisBtRpc
	private lateinit var peripheralRpc: LapisBtRpc
	private val serviceImpl = RegularServiceImpl()


	@Before
	fun setUp() {
		Dispatchers.setMain(UnconfinedTestDispatcher())
		environment = LapisBt.newSimulatedBluetoothEnvironment(createLogger = { LapisLogger.console() })
		phone = environment.createDevice()
		peripheral = environment.createDevice()
	}

	@After
	fun tearDown() {
		if (::phoneRpc.isInitialized) phoneRpc.dispose()
		if (::peripheralRpc.isInitialized) peripheralRpc.dispose()
		if (::environment.isInitialized) environment.dispose()
		Dispatchers.resetMain()
	}

	private suspend fun TestScope.setupConnection(
		phoneMetadataProvider: LapisMetadataProvider<Any?>? = null,
		peripheralMetadataProvider: LapisMetadataProvider<Any?>? = null,
		phoneSerializationStrategy: LapisSerializationStrategy? = null,
		peripheralSerializationStrategy: LapisSerializationStrategy? = null,
		phoneInterceptor: LapisInterceptor? = null,
		peripheralInterceptor: LapisInterceptor? = null,
	) {
		phoneRpc = LapisBtRpc.newInstance(
			phone.lapisBt,
			interceptor = phoneInterceptor,
			metadataProvider = phoneMetadataProvider,
			serializationStrategy = phoneSerializationStrategy,
			logger = LapisLogger.console(),
		)
		peripheralRpc = LapisBtRpc.newInstance(
			peripheral.lapisBt,
			interceptor = peripheralInterceptor,
			metadataProvider = peripheralMetadataProvider,
			serializationStrategy = peripheralSerializationStrategy,
			logger = LapisLogger.console(),
		)

		peripheralRpc.registerBluetoothServerService<RegularService>(phone.address, serviceImpl)

		backgroundScope.launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("RegularService", serviceUuid)
		}

		val result = phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)
		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
	}

	@Test
	fun `suspend fun noParamNoReturn works`() = runTest(timeout = 10.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		client.noParamNoReturn()
		assertThat(serviceImpl.noParamNoReturnCalled).isTrue()
	}

	@Test
	fun `suspend fun noParamWithReturn works`() = runTest(timeout = 10.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val result = client.noParamWithReturn()
		assertThat(result).isEqualTo("Hello")
	}

	@Test
	fun `suspend fun withParams works`() = runTest(timeout = 10.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val result = client.withParams(10, "abc")
		assertThat(result).isEqualTo(13) // 10 + 3
	}

	@Test
	fun `invalid argument gets a remote error and the connection remains usable`() = runTest(timeout = 8.seconds) {
		val malformedString = object : LapisSerializer<String> {
			override fun serialize(stream: OutputStream, data: String) {
				DataOutputStream(stream).writeInt(64)
			}

			override fun deserialize(stream: InputStream): String = StringSerializer.deserialize(stream)
		}
		setupConnection(phoneSerializationStrategy = object : LapisSerializationStrategy {
			override fun serializerForClass(type: KClass<*>): LapisSerializer<*>? =
				if (type == String::class) malformedString else null
		})
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val failure = runCatching { client.withParams(1, "bad length") }.exceptionOrNull()

		assertThat(failure).isInstanceOf(LapisRemoteException::class.java)
		assertThat(failure?.message).isEqualTo("Invalid RPC request data")
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `invalid response ends the stream without closing other calls`() = runTest(timeout = 6.seconds) {
		val truncatedInt = object : LapisSerializer<Int> {
			override fun serialize(stream: OutputStream, data: Int) {
				stream.write(data)
			}

			override fun deserialize(stream: InputStream): Int = IntSerializer.deserialize(stream)
		}
		setupConnection(peripheralSerializationStrategy = object : LapisSerializationStrategy {
			override fun serializerForClass(type: KClass<*>): LapisSerializer<*>? =
				if (type == Int::class) truncatedInt else null
		})
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val failure = runCatching { client.holdStream().toList() }.exceptionOrNull()

		assertThat(failure).isInstanceOf(LapisRemoteException::class.java)
		assertThat(failure?.message).contains("Invalid RPC response data")
		serviceImpl.holdStreamFinished.await()
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `an unexpected reader failure disconnects and releases pending calls`() = runTest(timeout = 6.seconds) {
		setupConnection(phoneInterceptor = object : LapisInterceptor {
			override suspend fun interceptIncomingResponse(deviceAddress: BluetoothDevice.Address, response: LapisResponse) {
				if (response.data == "Hello") error("Test reader failure")
			}
		})
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val pending = async { runCatching { client.holdCall() }.exceptionOrNull() }
		serviceImpl.holdCallStarted.await()

		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
		assertThat(pending.await()).hasMessageThat().contains("Test reader failure")
		phone.lapisBt.connectedDevices.first { devices -> devices.none { it.address == peripheral.address } }
		assertThat(runCatching { client.noParamWithReturn() }.exceptionOrNull()).isInstanceOf(DeviceNotConnectedException::class.java)
	}

	@Test
	fun `suspend fun withFlowParam works`() = runTest(timeout = 15.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val flow = flowOf(1, 2, 3, 4, 5)
		val result = client.withFlowParam(flow)
		assertThat(result).isEqualTo(15)
	}

	@Test
	fun `a failing flow argument ends the call and leaves the connection usable`() = runTest(timeout = 6.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val source = flow {
			emit(7)
			error("Test argument producer failed")
		}

		val failure = runCatching { client.withFlowParam(source) }.exceptionOrNull()

		assertThat(failure).isInstanceOf(LapisRemoteException::class.java)
		assertThat(failure?.message).contains("Test argument producer failed")
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `taking one argument value stops the producer when the call ends`() = runTest(timeout = 6.seconds) {
		setupConnection(peripheralInterceptor = object : LapisInterceptor {
			override suspend fun interceptOutgoingFlowParameterCancellation(
				deviceAddress: BluetoothDevice.Address,
				requestId: Int,
				flowId: Int,
				parameterName: String,
			) {
				// The terminal packet for the parent call must suffice to stop the producer.
				awaitCancellation()
			}
		})
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val producerFinished = CompletableDeferred<Unit>()
		val source = flow {
			try {
				emit(7)
				awaitCancellation()
			}
			finally {
				producerFinished.complete(Unit)
			}
		}

		assertThat(client.firstFlowValue(source)).isEqualTo(7)
		producerFinished.await()
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `bidirectional flow arguments keep their own producers and collectors`() = runTest(timeout = 6.seconds) {
		setupConnection()
		phoneRpc.registerBluetoothServerService<RegularService>(peripheral.address, RegularServiceImpl())
		val phoneClient = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val peripheralClient = peripheralRpc.getOrCreateBluetoothClientService<RegularService>(phone.address)
		val phoneProducerStarted = CompletableDeferred<Unit>()
		val peripheralProducerStarted = CompletableDeferred<Unit>()
		val releasePeripheralProducer = CompletableDeferred<Unit>()

		val phoneCall = async {
			phoneClient.withFlowParam(flow {
				phoneProducerStarted.complete(Unit)
				peripheralProducerStarted.await()
				emit(7)
			})
		}
		val peripheralCall = async {
			peripheralClient.withFlowParam(flow {
				peripheralProducerStarted.complete(Unit)
				releasePeripheralProducer.await()
				emit(11)
			})
		}
		phoneProducerStarted.await()
		peripheralProducerStarted.await()

		assertThat(phoneCall.await()).isEqualTo(7)
		releasePeripheralProducer.complete(Unit)
		assertThat(peripheralCall.await()).isEqualTo(11)
	}

	@Test
	fun `suspend fun withMixedParams works`() = runTest(timeout = 15.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val flow = flowOf(10, 20)
		val result = client.withMixedParams("Sum", flow)
		assertThat(result).isEqualTo("Sum: 30")
	}

	@Test
	fun `fun streamReturn works`() = runTest(timeout = 10.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val result = client.streamReturn(5).toList()
		assertThat(result).containsExactly(0, 1, 2, 3, 4).inOrder()
	}

	@Test
	fun `collecting the same return flow again starts a fresh request`() = runTest(timeout = 6.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val stream = client.streamReturn(3)

		assertThat(stream.toList()).containsExactly(0, 1, 2).inOrder()
		assertThat(stream.toList()).containsExactly(0, 1, 2).inOrder()
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `empty return flow completes and the peer still answers calls`() = runTest(timeout = 5.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		assertThat(client.streamReturn(0).toList()).isEmpty()
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `disconnect terminates active unary calls and return flow collectors`() = runTest(timeout = 6.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val streamStarted = CompletableDeferred<Unit>()
		val unaryCall = async { runCatching { client.holdCall() }.exceptionOrNull() }
		val streamCall = async {
			runCatching { client.holdStream().onEach { streamStarted.complete(Unit) }.toList() }.exceptionOrNull()
		}
		serviceImpl.holdCallStarted.await()
		streamStarted.await()

		assertThat(phone.lapisBt.disconnectFromDevice(peripheral.address)).isTrue()

		assertThat(unaryCall.await()).isInstanceOf(CancellationException::class.java)
		assertThat(streamCall.await()).isInstanceOf(CancellationException::class.java)
		serviceImpl.holdCallFinished.await()
		serviceImpl.holdStreamFinished.await()
	}

	@Test
	fun `cancelling a call stops server work before the handler starts`() = runTest(timeout = 6.seconds) {
		val intercepted = CompletableDeferred<Unit>()
		val interceptionFinished = CompletableDeferred<Unit>()
		setupConnection(peripheralInterceptor = object : LapisInterceptor {
			override suspend fun interceptIncomingRequest(deviceAddress: BluetoothDevice.Address, request: LapisRequest) {
				if (request.methodName == "holdCall") {
					intercepted.complete(Unit)
					try {
						awaitCancellation()
					}
					finally {
						interceptionFinished.complete(Unit)
					}
				}
			}
		})
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val call = launch { client.holdCall() }
		intercepted.await()

		call.cancelAndJoin()

		interceptionFinished.await()
		assertThat(serviceImpl.holdCallStarted.isCompleted).isFalse()
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `cancelling a call stops local send preparation`() = runTest(timeout = 6.seconds) {
		val intercepted = CompletableDeferred<Unit>()
		val interceptionFinished = CompletableDeferred<Unit>()
		setupConnection(phoneInterceptor = object : LapisInterceptor {
			override suspend fun interceptOutgoingRequest(deviceAddress: BluetoothDevice.Address, request: LapisRequest) {
				if (request.methodName == "holdCall") {
					intercepted.complete(Unit)
					try {
						awaitCancellation()
					}
					finally {
						interceptionFinished.complete(Unit)
					}
				}
			}
		})
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val call = launch { client.holdCall() }
		intercepted.await()

		call.cancelAndJoin()

		interceptionFinished.await()
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
		assertThat(serviceImpl.holdCallStarted.isCompleted).isFalse()
	}

	@Test
	fun `a late response after cancellation leaves the connection usable`() = runTest(timeout = 6.seconds) {
		val responseReady = CompletableDeferred<Int>()
		val cancellationReceived = CompletableDeferred<Unit>()
		val responseSent = CompletableDeferred<Unit>()
		val lateResponseDelivered = CompletableDeferred<Unit>()
		setupConnection(
			phoneInterceptor = object : LapisInterceptor {
				override suspend fun interceptIncomingResponse(deviceAddress: BluetoothDevice.Address, response: LapisResponse) {
					if (response.data == "late") lateResponseDelivered.complete(Unit)
				}
			},
			peripheralInterceptor = object : LapisInterceptor {
				override suspend fun interceptOutgoingResponse(deviceAddress: BluetoothDevice.Address, response: LapisResponse) {
					if (response.data == "late") {
						responseReady.complete(response.requestId)
						cancellationReceived.await()
					}
				}

				override suspend fun interceptIncomingCancellation(deviceAddress: BluetoothDevice.Address, requestId: Int) {
					if (requestId == responseReady.await()) {
						cancellationReceived.complete(Unit)
						responseSent.await()
					}
				}

				override suspend fun interceptOutgoingMethodExecutionEnd(deviceAddress: BluetoothDevice.Address, requestId: Int) {
					if (requestId == responseReady.await()) responseSent.complete(Unit)
				}
			},
		)
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val call = launch { client.delayedEcho("late", 0) }
		responseReady.await()

		call.cancelAndJoin()

		responseSent.await()
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
		assertThat(lateResponseDelivered.isCompleted).isFalse()
	}

	@Test
	fun `disposing RPC terminates an already collecting return flow`() = runTest(timeout = 6.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val streamStarted = CompletableDeferred<Unit>()
		val call = async {
			runCatching { client.holdStream().onEach { streamStarted.complete(Unit) }.toList() }.exceptionOrNull()
		}
		streamStarted.await()

		phoneRpc.dispose()

		assertThat(call.await()).isInstanceOf(CancellationException::class.java)
	}

	@Test
	fun `throwing suspend handler returns an error and the peer still answers calls`() = runTest(timeout = 5.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		for (suspendFirst in listOf(false, true)) {
			val failure = runCatching { client.fail(suspendFirst) }.exceptionOrNull()
			assertThat(failure).isInstanceOf(LapisRemoteException::class.java)
			assertThat(failure?.message).isEqualTo("Test handler failed")
			assertThat(client.noParamWithReturn()).isEqualTo("Hello")
		}
	}

	@Test
	fun `return flow delivers emitted values before a remote error`() = runTest(timeout = 5.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		val received = mutableListOf<Int>()

		val failure = runCatching { client.failingFlow(emitFirst = true).toList(received) }.exceptionOrNull()

		assertThat(received).containsExactly(42)
		assertThat(failure).isInstanceOf(LapisRemoteException::class.java)
		assertThat(failure?.message).isEqualTo("Test stream failed")
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `throwing before returning a flow fails the collector`() = runTest(timeout = 5.seconds) {
		setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val failure = runCatching { client.failingFlow(emitFirst = false).toList() }.exceptionOrNull()

		assertThat(failure).isInstanceOf(LapisRemoteException::class.java)
		assertThat(failure?.message).isEqualTo("Test stream failed")
		assertThat(client.noParamWithReturn()).isEqualTo("Hello")
	}

	@Test
	fun `request metadata works`() = runTest(timeout = 10.seconds) {
		val testMetadata = "SecretToken-123"
		this.setupConnection(
			phoneMetadataProvider = StringMetadataProvider(testMetadata) as LapisMetadataProvider<Any?>,
			peripheralMetadataProvider = StringMetadataProvider("") as LapisMetadataProvider<Any?>
		)
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val receivedMetadata = client.checkMetadata()
		assertThat(receivedMetadata).isEqualTo(testMetadata)
	}

	@Test
	fun `concurrent requests work`() = runTest(timeout = 10.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val results = (1..5).map { i ->
			async {
				client.delayedEcho("Msg$i", 500)
			}
		}.awaitAll()

		assertThat(results).containsExactly("Msg1", "Msg2", "Msg3", "Msg4", "Msg5").inOrder()
	}

	@Test
	fun `concurrent flows work`() = runTest(timeout = 10.seconds) {
		this.setupConnection()
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val results = (1..3).map { i ->
			async {
				val flow = flowOf(i, i + 1)
				client.withFlowParam(flow)
			}
		}.awaitAll()

		assertThat(results).containsExactly(1 + 2, 2 + 3, 3 + 4)
	}

	@Test
	fun `reconnection works`() = runTest(timeout = 20.seconds) {
		this.setupConnection()
		val client1 = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		assertThat(client1.noParamWithReturn()).isEqualTo("Hello")

		// Disconnect
		phone.lapisBt.disconnectFromDevice(peripheral.address)
		delay(0.5.seconds) // Ensure disconnection is processed

		// Re-register and Re-connect
		peripheralRpc.registerBluetoothServerService<RegularService>(phone.address, serviceImpl)

		backgroundScope.launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("RegularService", serviceUuid)
		}

		val result = phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)
		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)

		// Obtain new client and verify
		val client2 = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)
		assertThat(client2.noParamWithReturn()).isEqualTo("Hello")
		val staleFailure = runCatching { client1.noParamWithReturn() }.exceptionOrNull()
		assertThat(staleFailure).isInstanceOf(DeviceNotConnectedException::class.java)
	}

	@Test
	fun `requesting service before registration waits and succeeds after registration`() = runTest(timeout = 15.seconds) {
		// 1. Setup connection but DO NOT register the service implementation yet
		phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.console())
		peripheralRpc = LapisBtRpc.newInstance(peripheral.lapisBt, logger = LapisLogger.console(), config = LapisBtRpcConfig(serverServiceRegistrationTimeout = 3.seconds))

		backgroundScope.launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("RegularService", serviceUuid)
		}

		val connectionResult = phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)
		assertThat(connectionResult).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)

		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		// 2. Call a method. In the bugged version, this would crash immediately.
		// In the new version, it should suspend and wait in the peripheral's processRequest loop.
		val deferredResult = async {
			client.noParamWithReturn()
		}

		delay(2.seconds)
		assertThat(deferredResult.isCompleted).isFalse()

		peripheralRpc.registerBluetoothServerService<RegularService>(phone.address, serviceImpl)

		val result = deferredResult.await()
		assertThat(result).isEqualTo("Hello")
	}

	@Test
	fun `requesting unregistered service fails with LapisRemoteException after timeout`() = runTest(timeout = 15.seconds) {
		phoneRpc = LapisBtRpc.newInstance(phone.lapisBt, logger = LapisLogger.console())
		peripheralRpc = LapisBtRpc.newInstance(peripheral.lapisBt, logger = LapisLogger.console(), config = LapisBtRpcConfig(serverServiceRegistrationTimeout = 3.seconds))

		backgroundScope.launch {
			peripheral.lapisBt.startBluetoothServerWithoutPairing("RegularService", serviceUuid)
		}

		phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)
		val client = phoneRpc.getOrCreateBluetoothClientService<RegularService>(peripheral.address)

		val startTime = System.currentTimeMillis()
		val exception = try {
			client.noParamWithReturn()
			null
		}
		catch (e: Exception) {
			e
		}

		val duration = System.currentTimeMillis() - startTime

		assertThat(exception).isInstanceOf(LapisRemoteException::class.java)
		assertThat(exception?.message).contains("after 3s")
		assertThat(duration).isAtLeast(3000)
	}
}

@LapisRpc(name = "RegularService")
interface RegularService {

	@LapisMethod("noParamNoReturn")
	suspend fun noParamNoReturn()

	@LapisMethod("noParamWithReturn")
	suspend fun noParamWithReturn(): String

	@LapisMethod("fail")
	suspend fun fail(@LapisParam("suspendFirst") suspendFirst: Boolean)

	@LapisMethod("failingFlow")
	fun failingFlow(@LapisParam("emitFirst") emitFirst: Boolean): Flow<Int>

	@LapisMethod("withParams")
	suspend fun withParams(
		@LapisParam("a")
		a: Int,
		@LapisParam("b")
		b: String,
	): Int

	@LapisMethod("withFlowParam")
	suspend fun withFlowParam(
		@LapisParam("flow")
		flow: Flow<Int>,
	): Int

	@LapisMethod("firstFlowValue")
	suspend fun firstFlowValue(@LapisParam("flow") flow: Flow<Int>): Int

	@LapisMethod("withMixedParams")
	suspend fun withMixedParams(
		@LapisParam("a")
		a: String,
		@LapisParam("flow")
		flow: Flow<Int>,
	): String

	@LapisMethod("streamReturn")
	fun streamReturn(
		@LapisParam("count")
		count: Int,
	): Flow<Int>

	@LapisMethod("holdCall")
	suspend fun holdCall()

	@LapisMethod("holdStream")
	fun holdStream(): Flow<Int>

	@LapisMethod("checkMetadata")
	suspend fun checkMetadata(): String?

	@LapisMethod("delayedEcho")
	suspend fun delayedEcho(
		@LapisParam("message")
		message: String,
		@LapisParam("delayMs")
		delayMs: Long,
	): String
}

class RegularServiceImpl : RegularService {

	var noParamNoReturnCalled = false
	val holdCallStarted = CompletableDeferred<Unit>()
	val holdCallFinished = CompletableDeferred<Unit>()
	val holdStreamFinished = CompletableDeferred<Unit>()

	override suspend fun noParamNoReturn() {
		noParamNoReturnCalled = true
	}

	override suspend fun noParamWithReturn(): String = "Hello"

	override suspend fun fail(suspendFirst: Boolean) {
		if (suspendFirst) delay(1.milliseconds)
		error("Test handler failed")
	}

	override fun failingFlow(emitFirst: Boolean): Flow<Int> {
		if (!emitFirst) error("Test stream failed")
		return flow {
			emit(42)
			error("Test stream failed")
		}
	}

	override suspend fun withParams(a: Int, b: String): Int = a + b.length

	override suspend fun withFlowParam(flow: Flow<Int>): Int {
		return flow.toList().sum()
	}

	override suspend fun firstFlowValue(flow: Flow<Int>): Int = flow.first()

	override suspend fun withMixedParams(a: String, flow: Flow<Int>): String {
		val sum = flow.toList().sum()
		return "$a: $sum"
	}

	override fun streamReturn(count: Int): Flow<Int> = (0 until count).toList().asFlow()

	override suspend fun holdCall() {
		holdCallStarted.complete(Unit)
		try {
			awaitCancellation()
		}
		finally {
			holdCallFinished.complete(Unit)
		}
	}

	override fun holdStream(): Flow<Int> = flow {
		try {
			emit(1)
			awaitCancellation()
		}
		finally {
			holdStreamFinished.complete(Unit)
		}
	}

	override suspend fun checkMetadata(): String? {
		val info = getLapisRequestInfo()
		return info.request.metadata as? String
	}

	override suspend fun delayedEcho(message: String, delayMs: Long): String {
		delay(delayMs.milliseconds)
		return message
	}
}

class StringMetadataProvider(private val metadataToReturn: String) : LapisMetadataProvider<String> {
	override suspend fun createMetadataForOutgoingRequest(
		deviceAddress: BluetoothDevice.Address,
		requestId: Int,
		serviceName: String,
		methodName: String,
		arguments: Map<String, Any?>,
	): String = metadataToReturn

	override fun serializeMetadata(metadata: String): ByteArray = metadata.toByteArray()

	override fun deserializeMetadata(rawMetadata: ByteArray): String = String(rawMetadata)
}
