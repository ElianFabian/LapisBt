package com.elianfabian.lapisbt

import com.elianfabian.lapisbt.abstraction.LapisBluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import com.elianfabian.lapisbt.annotation.InternalBluetoothReflectionApi
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.simulated.SimulatedAndroidHelper
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothConfiguration
import com.elianfabian.lapisbt.simulated.SimulatedLapisBluetoothAdapter
import com.elianfabian.lapisbt.simulated.SimulatedLapisBluetoothEvents
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.INFINITE
import kotlin.time.Duration.Companion.ZERO

@OptIn(ExperimentalCoroutinesApi::class, InternalBluetoothReflectionApi::class)
class RfcommCancellationTest {

	@Test
	fun `connect permission revoked during the socket call returns missing permission`() = runTest {
		val closed = CompletableDeferred<Unit>()
		val fixture = Fixture { remote ->
			object : LapisBluetoothSocket by RetrySocket(remote, fail = false, closed = closed) {
				override fun connect() {
					throw SecurityException("BLUETOOTH_CONNECT was revoked")
				}
			}
		}
		try {
			assertThat(fixture.lapisBt.connectToDevice(fixture.peer.address, fixture.uuid))
				.isEqualTo(LapisBt.ConnectionResult.MissingPermission)
			assertThat(closed.isCompleted).isTrue()
			assertThat(fixture.lapisBt.connectedDevices.value).isEmpty()
			assertThat(fixture.lapisBt.cancelConnectionAttempt(fixture.peer.address)).isFalse()
		}
		finally {
			fixture.close()
		}
	}

	@Test
	fun `connect permission revoked during listen leaves no active service`() = runTest {
		val fixture = Fixture(denyListen = true)
		try {
			assertThat(fixture.lapisBt.startBluetoothServer("Test", fixture.uuid))
				.isEqualTo(LapisBt.ConnectionResult.MissingPermission)
			assertThat(fixture.lapisBt.activeBluetoothServersUuids.value).isEmpty()
			assertThat(fixture.lapisBt.stopBluetoothServer(fixture.uuid)).isFalse()
		}
		finally {
			fixture.close()
		}
	}

	@Test
	fun `connect permission revoked during accept closes the listener`() = runTest {
		val fixture = Fixture(denyAccept = true)
		try {
			assertThat(fixture.lapisBt.startBluetoothServer("Test", fixture.uuid))
				.isEqualTo(LapisBt.ConnectionResult.MissingPermission)
			assertThat(fixture.accept.awaitClose()).isTrue()
			assertThat(fixture.lapisBt.activeBluetoothServersUuids.value).isEmpty()
		}
		finally {
			fixture.close()
		}
	}

	@Test
	fun `a retry closes the first socket and connects with a fresh one`() = runTest(timeout = 8.seconds) {
		val sockets = mutableListOf<RetrySocket>()
		val fixture = Fixture { remote ->
			RetrySocket(remote, fail = sockets.isEmpty()).also { sockets.add(it) }
		}
		try {
			val result = fixture.lapisBt.connectToDevice(fixture.peer.address, fixture.uuid, maxRetries = 1, retryDelay = ZERO)

			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
			assertThat(sockets).hasSize(2)
			assertThat(sockets[0].closed.isCompleted).isTrue()
			assertThat(sockets[1].isConnected).isTrue()
		}
		finally {
			fixture.close()
		}
	}

	@Test
	fun `explicit cancellation stops an outgoing connection during retry delay`() = runTest(timeout = 5.seconds) {
		val firstSocketClosed = CompletableDeferred<Unit>()
		var socketsCreated = 0
		val fixture = Fixture { remote ->
			socketsCreated++
			RetrySocket(remote, fail = true, closed = firstSocketClosed)
		}
		try {
			val connecting = async {
				fixture.lapisBt.connectToDevice(fixture.peer.address, fixture.uuid, maxRetries = 1, retryDelay = INFINITE)
			}
			firstSocketClosed.await()

			assertThat(fixture.lapisBt.cancelConnectionAttempt(fixture.peer.address)).isTrue()
			assertThat(connecting.await()).isEqualTo(LapisBt.ConnectionResult.CouldNotConnect)
			assertThat(socketsCreated).isEqualTo(1)
		}
		finally {
			fixture.close()
		}
	}

	@Test
	fun `cancelling a coroutine closes its blocked accept and clears the listener`() = runTest(timeout = 8.seconds) {
		val fixture = Fixture()
		try {
			val listening = launch { fixture.lapisBt.startBluetoothServer("Test", fixture.uuid) }
			fixture.accept.entered.await()
			listening.cancel()

			assertThat(fixture.accept.awaitClose()).isTrue()
			listening.join()
			assertThat(fixture.lapisBt.activeBluetoothServersUuids.value).isEmpty()
			assertThat(fixture.lapisBt.stopBluetoothServer(fixture.uuid)).isFalse()
		}
		finally {
			fixture.close()
		}
	}

	@Test
	fun `cancelling a coroutine closes its blocked connect and clears the attempt`() = runTest(timeout = 8.seconds) {
		val fixture = Fixture()
		try {
			val connecting = launch { fixture.lapisBt.connectToDevice(fixture.peer.address, fixture.uuid) }
			fixture.connect.entered.await()
			connecting.cancel()

			assertThat(fixture.connect.awaitClose()).isTrue()
			connecting.join()
			assertThat(fixture.lapisBt.cancelConnectionAttempt(fixture.peer.address)).isFalse()
			assertThat(fixture.lapisBt.connectedDevices.value).isEmpty()
		}
		finally {
			fixture.close()
		}
	}

	@Test
	fun `end of stream removes the session without a Bluetooth broadcast`() = runTest {
		val fixture = Fixture(socketFactory = { RetrySocket(it, fail = false) })
		try {
			val established = fixture.lapisBt.connectToDevice(fixture.peer.address, fixture.uuid)
			val session = requireNotNull((established as LapisBt.ConnectionResult.ConnectionEstablished).session)
			assertThat(session.receiveData { stream ->
				assertThat(stream.read(ByteArray(1))).isEqualTo(-1)
			}).isFalse()
			assertThat(session.isConnected).isFalse()
			assertThat(fixture.lapisBt.activeSessions.value).isEmpty()
			assertThat(fixture.lapisBt.connectedDevices.value).isEmpty()
			assertThat(fixture.lapisBt.connectToDevice(fixture.peer.address, fixture.uuid))
				.isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}
		finally {
			fixture.close()
		}
	}

	private class BlockedOperation {
		val entered = CompletableDeferred<Unit>()
		private val closed = CountDownLatch(1)

		fun block(): Nothing {
			entered.complete(Unit)
			closed.await()
			throw IOException("Socket closed")
		}

		fun close() = closed.countDown()
		suspend fun awaitClose(): Boolean = withContext(Dispatchers.IO) { closed.await(2, TimeUnit.SECONDS) }
	}

	private class RetrySocket(
		override val remoteDevice: LapisBluetoothDevice,
		private val fail: Boolean,
		val closed: CompletableDeferred<Unit> = CompletableDeferred(),
	) : LapisBluetoothSocket {
		override val inputStream = byteArrayOf().inputStream()
		override val outputStream = ByteArrayOutputStream()
		override var isConnected = false
			private set

		override fun connect() {
			if (fail) throw IOException("read failed, socket might closed or timeout")
			isConnected = true
		}

		override fun close() {
			isConnected = false
			closed.complete(Unit)
		}
	}

	private class Fixture(
		denyListen: Boolean = false,
		denyAccept: Boolean = false,
		socketFactory: ((device: LapisBluetoothDevice) -> LapisBluetoothSocket)? = null,
	) {
		init { Dispatchers.setMain(UnconfinedTestDispatcher()) }

		val uuid: UUID = UUID.randomUUID()
		val connect = BlockedOperation()
		val accept = BlockedOperation()
		private val logger = LapisLogger.Silent
		private val environment = LapisBt.newSimulatedBluetoothEnvironment(createLogger = { logger })
		val peer = environment.createDevice()
		private val config = SimulatedBluetoothConfiguration()
		private val helper = SimulatedAndroidHelper(config, context = null)
		private val events = SimulatedLapisBluetoothEvents(context = null, logger = logger, androidHelper = helper)
		private val baseAdapter = SimulatedLapisBluetoothAdapter(events, config, environment, context = null)
		private val remote = baseAdapter.getRemoteDevice(peer.address.value)
		private val socket = object : LapisBluetoothSocket {
			override val inputStream = byteArrayOf().inputStream()
			override val outputStream = ByteArrayOutputStream()
			override val remoteDevice = remote
			override val isConnected = false
			override fun connect() = connect.block()
			override fun close() = connect.close()
		}
		private val listener = object : LapisBluetoothServerSocket {
			override fun accept(): LapisBluetoothSocket {
				if (denyAccept) throw SecurityException("BLUETOOTH_CONNECT was revoked")
				return accept.block()
			}
			override fun close() = accept.close()
		}
		private val adapter = object : LapisBluetoothAdapter by baseAdapter {
			override fun getRemoteDevice(address: String) = object : LapisBluetoothDevice by remote {
				override fun createRfcommSocketToServiceRecord(uuid: UUID) = socketFactory?.invoke(remote) ?: socket
			}

			override fun listenUsingRfcommWithServiceRecord(name: String, uuid: UUID): LapisBluetoothServerSocket {
				if (denyListen) throw SecurityException("BLUETOOTH_CONNECT was revoked")
				return listener
			}
		}
		val lapisBt = LapisBtImpl(adapter, helper, events, logger)

		fun close() {
			connect.close()
			accept.close()
			lapisBt.dispose()
			environment.dispose()
			Dispatchers.resetMain()
		}
	}
}
