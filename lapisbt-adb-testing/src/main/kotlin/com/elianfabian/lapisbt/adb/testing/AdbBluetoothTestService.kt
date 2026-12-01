package com.elianfabian.lapisbt.adb.testing

import adbpeerlink.AndroidTestConfig
import adbpeerlink.AndroidTestEndpoint
import adbpeerlink.PeerLink
import android.content.Intent
import android.util.Log
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.adb.createBluetoothPeer
import com.elianfabian.lapisbt.adb.newSimulatedInstanceOverAdb
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.testing.HardwareTestService
import java.io.DataInputStream
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds

class AdbBluetoothTestService : HardwareTestService() {
	override val notificationTitle = "LapisBt ADB test"
	private val endpoint = AndroidTestEndpoint()

	override suspend fun handleCommand(action: String, intent: Intent) {
		val runId = intent.getStringExtra(AndroidTestConfig.RUN_ID) ?: return
		when (action) {
			AndroidTestConfig.STOP_ACTION -> if (endpoint.stop(runId)) stopSelf()
			AndroidTestConfig.START_ACTION -> {
				val config = AndroidTestConfig(
					runId = runId,
					peerId = requireNotNull(intent.getStringExtra(AndroidTestConfig.PEER_ID)),
					port = intent.getIntExtra(AndroidTestConfig.PORT, 0),
					token = requireNotNull(intent.getStringExtra(AndroidTestConfig.TOKEN)),
				)
				val peer = createBluetoothPeer(config.peerId)
				endpoint.run(config, localPeer = peer, onFailure = { Log.e(TAG, "RFCOMM scenario failed", it) }) { link ->
					runScenario(link)
				}
			}
		}
	}

	private suspend fun runScenario(link: PeerLink) = coroutineScope {
		val lapisBt = LapisBt.newSimulatedInstanceOverAdb(link = link, scope = this)
		try {
			val peerId = link.localPeer.id
			val localAddress = requireNotNull(link.localPeer.metadata)
			withTimeout(25_000.milliseconds) {
				val remotePeer = link.peers.first { peers -> peers.any { it.id != peerId } }.single()
				val remoteAddress = BluetoothDevice.Address(requireNotNull(remotePeer.metadata))
				check(remoteAddress.value != localAddress)
				check(lapisBt.bluetoothDeviceName.value == link.localPeer.name)
				check(lapisBt.startScan() == LapisBt.ScanResult.Success)
				val discovered = lapisBt.scannedDevices.first { results ->
					results.any { it.device.address == remoteAddress }
				}.single { it.device.address == remoteAddress }
				check(discovered.device.name == remotePeer.name)
				check(lapisBt.activeSessions.value.isEmpty())
				check(lapisBt.stopScan())
				if (peerId == "A") {
					val first = lapisBt.connectToDeviceWithoutPairing(remoteAddress, serviceUuid).session()
					check(first.remoteDevice.address == remoteAddress)
					check(first.remoteDevice.name == remotePeer.name)
					first.sendText("Hello B")
					first.expectText("Hello A")
					coroutineScope {
						val reading = CompletableDeferred<Unit>()
						val result = async {
							first.receiveData { stream ->
								reading.complete(Unit)
								check(stream.read() == -1)
							}
						}
						reading.await()
						first.sendText("Close first session")
						check(!result.await())
					}
					check(remoteAddress !in lapisBt.activeSessions.value)

					val second = lapisBt.connectToDeviceWithoutPairing(remoteAddress, serviceUuid).session()
					check(first !== second)
					check(second.remoteDevice.address == remoteAddress)
					check(!first.disconnect())
					second.sendText("Hello again B")
					second.expectText("Hello again A")
					check(second.disconnect())
				}
				else {
					val first = lapisBt.startBluetoothServerWithoutPairing("ADB test", serviceUuid).session()
					check(first.remoteDevice.address == remoteAddress)
					check(first.remoteDevice.name == remotePeer.name)
					first.expectText("Hello B")
					first.sendText("Hello A")
					first.expectText("Close first session")
					check(first.disconnect())

					val second = lapisBt.startBluetoothServerWithoutPairing("ADB test", serviceUuid).session()
					check(second.remoteDevice.address == remoteAddress)
					second.expectText("Hello again B")
					second.sendText("Hello again A")
					check(!second.receiveData { check(it.read() == -1) })

					coroutineScope {
						val listening = async {
							lapisBt.startBluetoothServerWithoutPairing("ADB test", serviceUuid)
						}
						lapisBt.activeBluetoothServersUuids.first { serviceUuid in it }
						check(lapisBt.stopBluetoothServer(serviceUuid))
						check(listening.await() == LapisBt.ConnectionResult.CouldNotConnect)
						check(serviceUuid !in lapisBt.activeBluetoothServersUuids.value)
					}
				}
			}
			Log.i(TAG, "$peerId ($localAddress) passed scan, exchange, EOF, and reconnect")
		}
		finally {
			lapisBt.dispose()
		}
	}

	private fun LapisBt.ConnectionResult.session(): LapisBtSession {
		check(this is LapisBt.ConnectionResult.ConnectionEstablished) { "Connection failed: $this" }
		return requireNotNull(session)
	}

	private suspend fun LapisBtSession.sendText(text: String) {
		check(sendData { it.write(text.encodeToByteArray()) })
	}

	private suspend fun LapisBtSession.expectText(expected: String) {
		check(receiveData {
			val bytes = ByteArray(expected.encodeToByteArray().size)
			DataInputStream(it).readFully(bytes)
			val actual = bytes.decodeToString()
			check(actual == expected) { "Expected '$expected', received '$actual'" }
		})
	}

	private companion object {
		const val TAG = "AdbBluetoothTest"
		val serviceUuid: UUID = UUID.fromString("48449279-c25e-4e51-8f72-7744b9d1c2ce")
	}
}
