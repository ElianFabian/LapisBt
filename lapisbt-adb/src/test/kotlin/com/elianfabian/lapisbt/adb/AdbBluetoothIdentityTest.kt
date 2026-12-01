package com.elianfabian.lapisbt.adb

import adbpeerlink.Peer
import adbpeerlink.PeerLink
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.model.BluetoothDevice
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbBluetoothIdentityTest {
	@Test
	fun `simulated addresses are stable and use the Bluetooth format`() {
		val address = createBluetoothAddress("example.app", "android:0102030405060708")

		assertTrue(LapisBt.checkBluetoothAddress(address))
		assertEquals(2, address.substringBefore(':').toInt(16) and 3)
		assertEquals(address, createBluetoothAddress("example.app", "android:0102030405060708"))
		assertNotEquals(address, createBluetoothAddress("example.app", "android:0102030405060709"))
		assertNotEquals(address, createBluetoothAddress("another.app", "android:0102030405060708"))
	}

	@OptIn(ExperimentalCoroutinesApi::class)
	@Test
	fun `cloned emulators cannot connect to an ambiguous address`() = runTest {
		Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
		val environment = LapisBt.newSimulatedBluetoothEnvironment()
		try {
			val address = createBluetoothAddress("example.app", "android:0102030405060708")
			val local = Peer(id = "A", name = "Pixel", metadata = "02:00:00:00:00:01")
			val link = object : PeerLink {
				override val localPeer = local
				override val peers = MutableStateFlow(listOf(
					Peer(id = "B", name = "Emulator", metadata = address),
					Peer(id = "C", name = "Emulator", metadata = address),
				))
				override suspend fun connect(peerId: String): Nothing = error("Ambiguous address reached the relay")
				override suspend fun accept(): Nothing = error("Unexpected accept")
				override suspend fun awaitDisconnected() = Unit
				override fun close() = Unit
			}
			val uuid = UUID.randomUUID()
			val lapisBt = environment.createDevice(
				address = local.bluetoothAddress(),
				transport = AdbRfcommTransport(MutableStateFlow(link)),
			).lapisBt

			val result = lapisBt.connectToDeviceWithoutPairing(BluetoothDevice.Address(address), uuid)
			assertEquals(LapisBt.ConnectionResult.CouldNotConnect, result)
			assertTrue(lapisBt.activeSessions.value.isEmpty())
		}
		finally {
			environment.dispose()
			Dispatchers.resetMain()
		}
	}
}
