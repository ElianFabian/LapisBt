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

@OptIn(ExperimentalCoroutinesApi::class, InternalBluetoothReflectionApi::class)
class RfcommCancellationTest {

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

	private class Fixture {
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
			override fun accept(): LapisBluetoothSocket = accept.block()
			override fun close() = accept.close()
		}
		private val adapter = object : LapisBluetoothAdapter by baseAdapter {
			override fun getRemoteDevice(address: String) = object : LapisBluetoothDevice by remote {
				override fun createRfcommSocketToServiceRecord(uuid: UUID) = socket
			}

			override fun listenUsingRfcommWithServiceRecord(name: String, uuid: UUID) = listener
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
