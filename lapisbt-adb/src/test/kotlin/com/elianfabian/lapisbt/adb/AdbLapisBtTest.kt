package com.elianfabian.lapisbt.adb

import adbpeerlink.Peer
import adbpeerlink.PeerLink
import adbpeerlink.transport.RelayServer
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdbLapisBtTest {
	@Test(timeout = 15_000)
	fun `the same LapisBt discovers peers and reconnects after its link is replaced`() = runBlocking<Unit> {
		Dispatchers.setMain(UnconfinedTestDispatcher())
		try {
			verifyRecovery()
		}
		finally {
			Dispatchers.resetMain()
		}
	}

	private suspend fun verifyRecovery() = coroutineScope {
		val local = Peer(id = "A", name = "Phone A", metadata = "02:00:00:00:00:01")
		val remote = Peer(id = "B", name = "Phone B", metadata = "02:00:00:00:00:02")
		val remoteAddress = BluetoothDevice.Address(remote.bluetoothAddress())
		val serviceUuid = UUID.randomUUID()
		val links = Channel<PeerLink>()
		val lapisBt = LapisBt.createAdbInstance(local, this, LapisLogger.Silent) { onLink ->
			for (link in links) onLink(link)
		}
		try {
			assertEquals(LapisBt.ScanResult.Success, lapisBt.startScan())
			assertTrue(lapisBt.scannedDevices.value.isEmpty())

			val oldSession = RelayServer().use { relay ->
				PeerLink.connectToRelay(relay.endpoint, local).use { localLink ->
					PeerLink.connectToRelay(relay.endpoint, remote).use { remoteLink ->
						links.send(localLink)
						lapisBt.scannedDevices.first { results -> results.any { it.device.address == remoteAddress } }
						val session = exchangeByte(lapisBt, remoteLink, remoteAddress, serviceUuid, 1)
						relay.close()
						lapisBt.activeSessions.first { it.isEmpty() }
						assertFalse(session.isConnected)
						session
					}
				}
			}

			RelayServer().use { relay ->
				val replacement = remote.copy(id = "B-new", name = "Phone B after reconnecting")
				PeerLink.connectToRelay(relay.endpoint, local).use { localLink ->
					PeerLink.connectToRelay(relay.endpoint, replacement).use { remoteLink ->
						links.send(localLink)
						lapisBt.scannedDevices.first { results ->
							results.any { it.device.address == remoteAddress && it.device.name == replacement.name }
						}
						val session = exchangeByte(lapisBt, remoteLink, remoteAddress, serviceUuid, 2)
						assertNotSame(oldSession, session)
						assertFalse(oldSession.disconnect())
						assertTrue(session.isConnected)
					}
				}
			}
		}
		finally {
			lapisBt.dispose()
		}
	}

	private suspend fun exchangeByte(
		lapisBt: LapisBt,
		remoteLink: PeerLink,
		address: BluetoothDevice.Address,
		serviceUuid: UUID,
		value: Byte,
	): LapisBtSession = coroutineScope {
		val connecting = async { lapisBt.connectToDeviceWithoutPairing(address, serviceUuid) }
		val incoming = remoteLink.accept()
		val request = serviceUuid.toString().encodeToByteArray()
		assertEquals(serviceUuid.toString(), incoming.readExactly(request.size).decodeToString())
		incoming.write(byteArrayOf(1))
		val result = connecting.await() as LapisBt.ConnectionResult.ConnectionEstablished
		val session = requireNotNull(result.session)
		assertTrue(session.sendData { it.write(value.toInt()) })
		assertEquals(value, incoming.readExactly(1).single())
		session
	}
}
