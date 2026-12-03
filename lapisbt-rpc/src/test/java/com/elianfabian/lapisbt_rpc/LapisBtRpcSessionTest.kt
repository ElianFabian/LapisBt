package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothEnvironment
import com.elianfabian.lapisbt_rpc.annotation.LapisMethod
import com.elianfabian.lapisbt_rpc.annotation.LapisParam
import com.elianfabian.lapisbt_rpc.annotation.LapisRpc
import com.elianfabian.lapisbt_rpc.serializer.LapisSerializer
import com.elianfabian.lapisbt_rpc.util.LapisKeyExchange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.reflect.KClass

@OptIn(ExperimentalCoroutinesApi::class)
class LapisBtRpcSessionTest {

	private lateinit var environment: SimulatedBluetoothEnvironment
	private lateinit var rpcA: LapisBtRpc
	private lateinit var rpcB: LapisBtRpc

	@Before
	fun setUp() {
		Dispatchers.setMain(UnconfinedTestDispatcher())
		environment = LapisBt.newSimulatedBluetoothEnvironment(createLogger = { LapisLogger.Silent })
		rpcA = LapisBtRpc.newInstance(serializationStrategy = ValueSerializers, logger = LapisLogger.Silent)
		rpcB = LapisBtRpc.newInstance(serializationStrategy = ValueSerializers, logger = LapisLogger.Silent)
	}

	@After
	fun tearDown() {
		rpcA.dispose()
		rpcB.dispose()
		environment.dispose()
		Dispatchers.resetMain()
	}

	@Test
	fun `RPC on A and B leaves the raw Bluetooth session between A and C usable`() = runTest(timeout = 12.seconds) {
		val a = environment.createDevice()
		val b = environment.createDevice()
		val c = environment.createDevice()
		val (sessionToB, sessionToA) = connect(a, b)
		val (sessionToC, rawSessionToA) = connect(a, c)

		rpcA.registerServer<Greeting>(GreetingServer("A"))
		rpcB.registerServer<Greeting>(GreetingServer("B"))
		val connectionToB = rpcA.attach(sessionToB)
		val connectionToA = rpcB.attach(sessionToA)

		val responseFromB = async { connectionToB.getClient<Greeting>().hello("A") }
		val responseFromA = async { connectionToA.getClient<Greeting>().hello("B") }
		val raw = async {
			var received = ""
			rawSessionToA.receiveData { input -> received = DataInputStream(input).readUTF() }
			received
		}
		sessionToC.sendData { output -> DataOutputStream(output).writeUTF("A to C") }

		assertEquals("B says hello to A", responseFromB.await())
		assertEquals("A says hello to B", responseFromA.await())
		assertEquals("A to C", raw.await())
		assertEquals(setOf(b.address), rpcA.connections.value.keys)
		assertSame(connectionToB, rpcA.attach(sessionToB))
	}

	@Test
	fun `named lookup and registered callbacks follow the effective service on each session`() = runTest(timeout = 12.seconds) {
		val a = environment.createDevice()
		val b = environment.createDevice()
		val common = GreetingServer("common")
		val local = GreetingServer("private")
		rpcB.registerServer<Greeting>(common)
		val (sessionToB, sessionToA) = connect(a, b)
		val connectionToB = rpcA.attach(sessionToB)
		val connectionToA = rpcB.attach(sessionToA)
		val client = connectionToB.getClient<Greeting>()
		assertSame(client, connectionToB.getClientByName("greeting"))
		assertSame(common, rpcB.getServerByName("greeting"))
		assertSame(common, connectionToA.getServerByName("greeting"))
		assertEquals(mapOf("greeting" to Greeting::class), connectionToA.registeredServers.value)

		val registration = connectionToA.registerServer<Greeting>(local)
		assertSame(local, connectionToA.getServerByName("greeting"))
		assertEquals("private says hello to A", client.hello("A"))
		registration.close()
		registration.close()
		assertEquals("common says hello to A", client.hello("A"))

		sessionToB.disconnect()
		rpcB.connections.first { connections -> connections.isEmpty() }
		assertSame(common, rpcB.getServerByName("greeting"))
		assertEquals(listOf(true, false, true, false), common.events)
		assertEquals(listOf(true, false), local.events)

		val (newSessionToB, newSessionToA) = connect(a, b)
		val replacement = rpcA.attach(newSessionToB)
		rpcB.attach(newSessionToA)
		assertFalse(runCatching { client.hello("A") }.isSuccess)
		assertEquals("common says hello to A", replacement.getClient<Greeting>().hello("A"))
	}

	@Test
	fun `nullable arguments and flow values distinguish null from empty text`() = runTest(timeout = 12.seconds) {
		val a = environment.createDevice()
		val b = environment.createDevice()
		val (sessionToB, sessionToA) = connect(a, b)
		rpcB.registerServer<Values>(ValuesServer())
		rpcB.attach(sessionToA)
		val values = rpcA.attach(sessionToB).getClient<Values>()

		assertEquals(null, values.text(null))
		assertEquals("", values.text(""))
		assertEquals(listOf(null, "", "message"), values.copy(flowOf(null, "", "message")).toList())
	}

	@Test
	fun `the declared list type selects its serializer in both directions`() = runTest(timeout = 12.seconds) {
		val (sessionToB, sessionToA) = connect(environment.createDevice(), environment.createDevice())
		rpcB.attach(sessionToA).registerServer<Values>(ValuesServer())
		val values = rpcA.attach(sessionToB).getClient<Values>()

		assertEquals(listOf("A", "B"), values.texts(listOf("A", "B")))
		assertEquals(listOf(1, 2), values.numbers(listOf(1, 2)))
		assertEquals(emptyList<Int>(), values.numbers(emptyList()))
	}

	@Test
	fun `explicit and address based peers still exchange encrypted calls`() = runTest(timeout = 12.seconds) {
		val a = environment.createDevice()
		val b = environment.createDevice()
		val legacy = LapisBtRpc.newInstance(b.lapisBt, logger = LapisLogger.Silent)
		try {
			legacy.setEncryption(a.address, LapisEncryption.automatic())
			legacy.registerBluetoothServerService<Greeting>(a.address, GreetingServer("B"))
			val (sessionToB) = connect(a, b)
			val connection = rpcA.attach(sessionToB, LapisEncryption.automatic())
			assertEquals("B says hello to A", connection.getClient<Greeting>().hello("A"))
		}
		finally {
			legacy.dispose()
		}
	}

	@Test
	fun `explicit peers enable encryption after exchanging keys on the same connection`() = runTest(timeout = 12.seconds) {
		val a = environment.createDevice()
		val b = environment.createDevice()
		val (sessionToB, sessionToA) = connect(a, b)
		val connectionToB = rpcA.attach(sessionToB)
		val connectionToA = rpcB.attach(sessionToA)
		assertThrows(IllegalStateException::class.java) {
			rpcA.setEncryption(b.address, LapisEncryption.automatic())
		}

		val keysA = LapisEncryption.generateKeyPair()
		val keysB = LapisEncryption.generateKeyPair()
		val handshake = HandshakeServiceImpl(keysB.public.encoded)
		connectionToA.registerServer<HandshakeService>(handshake)
		val keyFromB = connectionToB.getClient<HandshakeService>().exchangeKey(keysA.public.encoded)
		val secretA = LapisKeyExchange.deriveSharedSecret(keysA.private, keyFromB)
		val secretB = LapisKeyExchange.deriveSharedSecret(keysB.private, checkNotNull(handshake.receivedClientKey))

		connectionToB.setEncryption(LapisEncryption.fromSharedSecret(secretA))
		connectionToA.setEncryption(LapisEncryption.fromSharedSecret(secretB))
		connectionToA.registerServer<SecureService>(SecureServiceImpl())
		assertEquals("encrypted on the same session", connectionToB.getClient<SecureService>().echo("encrypted on the same session"))
	}

	@Test
	fun `invalid parameter annotations are rejected before the first call`() {
		val failure = runCatching { rpcA.registerServer<InvalidContract>(InvalidServer()) }.exceptionOrNull()
		check(failure is IllegalArgumentException)
		assertEquals(true, failure.message?.contains("requires @LapisParam"))
		assertEquals(emptySet<String>(), rpcA.registeredServers.value.keys)
	}

	@Test
	fun `a call timeout cancels remote work and leaves the session usable`() = runTest(timeout = 12.seconds) {
		val (sessionToB, sessionToA) = connect(environment.createDevice(), environment.createDevice())
		val finished = CompletableDeferred<Unit>()
		val streamFinished = CompletableDeferred<Unit>()
		val server = object : Values by ValuesServer() {
			override suspend fun text(value: String?): String? {
				if (value != "wait") return value
				try {
					awaitCancellation()
				}
				finally {
					finished.complete(Unit)
				}
			}
			override fun copy(values: Flow<String?>): Flow<String?> = flow {
				try {
					emit("first")
					awaitCancellation()
				}
				finally {
					streamFinished.complete(Unit)
				}
			}
		}
		rpcB.attach(sessionToA).registerServer<Values>(server)
		val timingRpc = LapisBtRpc.newInstance(callTimeout = 800.milliseconds, logger = LapisLogger.Silent)
		try {
			val values = timingRpc.attach(sessionToB).getClient<Values>()
			val failure = withContext(Dispatchers.Default) { runCatching { values.text("wait") }.exceptionOrNull() }
			check(failure is TimeoutCancellationException)
			finished.await()
			val received = mutableListOf<String?>()
			val streamFailure = withContext(Dispatchers.Default) {
				runCatching { values.copy(flowOf()).collect { value -> received.add(value) } }.exceptionOrNull()
			}
			check(streamFailure is TimeoutCancellationException)
			assertEquals(listOf("first"), received)
			streamFinished.await()
			assertEquals("next", withContext(Dispatchers.Default) { values.text("next") })
		}
		finally {
			timingRpc.dispose()
		}
	}

	@Test
	fun `a slow flow fails without blocking another call or silently losing results`() = runTest(timeout = 12.seconds) {
		val (sessionToB, sessionToA) = connect(environment.createDevice(), environment.createDevice())
		val releaseCollector = CompletableDeferred<Unit>()
		val receiving = CompletableDeferred<Unit>()
		val producing = CompletableDeferred<Unit>()
		rpcB.attach(sessionToA).registerServer<Values>(ValuesServer {
			flow {
				try {
					emit("first")
					receiving.await()
					repeat(256) { emit("more") }
				}
				finally {
					producing.complete(Unit)
				}
			}
		})
		val values = rpcA.attach(sessionToB).getClient<Values>()
		val slow = async {
			runCatching {
				values.copy(flowOf()).collect {
					receiving.complete(Unit)
					releaseCollector.await()
				}
			}
		}
		producing.await()
		assertEquals("independent", values.text("independent"))
		releaseCollector.complete(Unit)
		assertEquals(true, slow.await().exceptionOrNull()?.message?.contains("could not keep up"))
		assertEquals("still connected", values.text("still connected"))
	}

	private suspend fun connect(a: SimulatedBluetoothDevice, b: SimulatedBluetoothDevice): Pair<LapisBtSession, LapisBtSession> = coroutineScope {
		val serviceUuid = UUID.randomUUID()
		val accepted = async { b.lapisBt.startBluetoothServerWithoutPairing("Sessions", serviceUuid) }
		val connected = a.lapisBt.connectToDeviceWithoutPairing(b.address, serviceUuid)
		fun session(result: LapisBt.ConnectionResult) = checkNotNull((result as LapisBt.ConnectionResult.ConnectionEstablished).session)
		session(connected) to session(accepted.await())
	}
}

@LapisRpc("invalid")
internal interface InvalidContract {
	@LapisMethod("missingName")
	suspend fun missingName(value: String): String
}

private class InvalidServer : InvalidContract {
	override suspend fun missingName(value: String): String = value
}

@LapisRpc("values")
internal interface Values {
	@LapisMethod("text")
	suspend fun text(@LapisParam("value") value: String?): String?
	@LapisMethod("texts")
	suspend fun texts(@LapisParam("values") values: List<String>): List<String>
	@LapisMethod("numbers")
	suspend fun numbers(@LapisParam("values") values: List<Int>): List<Int>
	@LapisMethod("copy")
	fun copy(@LapisParam("values") values: Flow<String?>): Flow<String?>
}

private class ValuesServer(private val copyValues: (values: Flow<String?>) -> Flow<String?> = { values -> values }) : Values {
	override suspend fun text(value: String?) = value
	override suspend fun texts(values: List<String>) = values
	override suspend fun numbers(values: List<Int>) = values
	override fun copy(values: Flow<String?>) = copyValues(values)
}

private object ValueSerializers : LapisSerializationStrategy {
	override fun serializerForClass(type: KClass<*>): LapisSerializer<*>? = null

	override fun serializerForType(type: Type): LapisSerializer<*>? {
		val list = type as? ParameterizedType ?: return null
		if (list.rawType != List::class.java) return null
		return when (list.actualTypeArguments.single().typeName.removePrefix("? extends ")) {
			String::class.java.name -> object : LapisSerializer<List<String>> {
				override fun serialize(stream: OutputStream, data: List<String>) {
					val output = DataOutputStream(stream)
					output.writeInt(data.size)
					data.forEach(output::writeUTF)
				}
				override fun deserialize(stream: InputStream): List<String> {
					val input = DataInputStream(stream)
					return List(input.readInt()) { input.readUTF() }
				}
			}
			Int::class.javaObjectType.name -> object : LapisSerializer<List<Int>> {
				override fun serialize(stream: OutputStream, data: List<Int>) {
					val output = DataOutputStream(stream)
					output.writeInt(data.size)
					data.forEach(output::writeInt)
				}
				override fun deserialize(stream: InputStream): List<Int> {
					val input = DataInputStream(stream)
					return List(input.readInt()) { input.readInt() }
				}
			}
			else -> null
		}
	}
}

@LapisRpc("greeting")
internal interface Greeting {
	@LapisMethod("hello")
	suspend fun hello(@LapisParam("name") name: String): String
}

private class GreetingServer(private val name: String) : Greeting, LapisBtRpc.Registered {
	val events = mutableListOf<Boolean>()
	override suspend fun hello(name: String): String = "${this.name} says hello to $name"
	override fun onLapisServiceRegistered(deviceAddress: BluetoothDevice.Address) { events.add(true) }
	override fun onLapisServiceUnregistered(deviceAddress: BluetoothDevice.Address) { events.add(false) }
}
