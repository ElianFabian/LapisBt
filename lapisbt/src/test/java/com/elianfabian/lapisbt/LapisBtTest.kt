package com.elianfabian.lapisbt

import android.app.Application
import android.content.Context
import com.elianfabian.lapisbt.annotation.InternalBluetoothReflectionApi
import com.elianfabian.lapisbt.abstraction.LapisBluetoothAdapter
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedAndroidHelper
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothConfiguration
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothEnvironment
import com.elianfabian.lapisbt.simulated.SimulatedLapisBluetoothAdapter
import com.elianfabian.lapisbt.simulated.SimulatedLapisBluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedLapisBluetoothEvents
import com.elianfabian.lapisbt.util.AndroidBluetoothDevice
import com.elianfabian.lapisbt.util.AndroidInternalConstants
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class, InternalBluetoothReflectionApi::class)
class LapisBtTest {

	lateinit var environment: SimulatedBluetoothEnvironment

	@Before
	fun setUp() {
		Dispatchers.setMain(UnconfinedTestDispatcher())
		environment = LapisBt.newSimulatedBluetoothEnvironment(
			createLogger = { address ->
				LapisLogger.console(
					prefix = {
						"$address|"
					}
				)
			}
		)
	}

	@After
	fun tearDown() {
		Dispatchers.resetMain()
	}

	// --- Multi-Device Tests ---

	@Test
	fun `Android factory reports unsupported when Bluetooth service is absent`() = runTest {
		val application = object : Application() {
			override fun getApplicationContext(): Context = this
			override fun getSystemService(name: String): Any? = null
		}
		val lapisBt = LapisBt.newInstance(application)
		val peer = BluetoothDevice.Address("00:11:22:33:44:55")
		val uuid = UUID.randomUUID()
		try {
			assertThat(lapisBt.isBluetoothClassicSupported).isFalse()
			assertThat(lapisBt.state.value).isEqualTo(LapisBt.BluetoothState.Off)
			assertThat(lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.BluetoothNotSupported)
			assertThat(lapisBt.connectToDevice(peer, uuid)).isEqualTo(LapisBt.ConnectionResult.BluetoothNotSupported)
			assertThat(lapisBt.startBluetoothServer("Test", uuid)).isEqualTo(LapisBt.ConnectionResult.BluetoothNotSupported)
			assertThat(lapisBt.startDevicePairing(peer)).isFalse()
			assertThat(lapisBt.getUuidsWithSdp(peer)).isNull()
		}
		finally {
			lapisBt.dispose()
		}
	}

	@Test
	fun `an old session cannot send or disconnect after reconnecting to the same service`() = runTest {
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()
		val otherPeripheral = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		suspend fun connect(peer: SimulatedBluetoothDevice, uuid: UUID): Pair<LapisBtSession, LapisBtSession> = coroutineScope {
			val accepting = async { peer.lapisBt.startBluetoothServerWithoutPairing("Session test", uuid) }
			peer.lapisBt.activeBluetoothServersUuids.first { uuid in it }
			val outgoing = phone.lapisBt.connectToDeviceWithoutPairing(peer.address, uuid)
			val incoming = accepting.await()
			requireNotNull((outgoing as LapisBt.ConnectionResult.ConnectionEstablished).session) to
				requireNotNull((incoming as LapisBt.ConnectionResult.ConnectionEstablished).session)
		}

		assertThat(phone.lapisBt.activeSessions.value).isEmpty()
		val (old, oldRemote) = connect(peripheral, serviceUuid)
		val (other, otherRemote) = connect(otherPeripheral, UUID.randomUUID())
		assertThat(phone.lapisBt.connectedDevices.value.map { it.address })
			.containsExactly(peripheral.address, otherPeripheral.address)
		val initialSessions = phone.lapisBt.activeSessions.value
		assertThat(initialSessions).containsExactly(peripheral.address, old, otherPeripheral.address, other)
		assertThat(peripheral.lapisBt.activeSessions.value[phone.address]).isSameInstanceAs(oldRemote)
		assertThat(old.serviceUuid).isEqualTo(serviceUuid)
		assertThat(old.remoteDevice.address).isEqualTo(peripheral.address)
		assertThat(oldRemote.remoteDevice.address).isEqualTo(phone.address)
		val oldReadStarted = CompletableDeferred<Unit>()
		val failOldRead = CompletableDeferred<Unit>()
		val oldRead = async {
			old.receiveData {
				oldReadStarted.complete(Unit)
				failOldRead.await()
				throw IOException("Delayed failure from the old connection")
			}
		}
		oldReadStarted.await()
		assertThat(old.disconnect()).isTrue()
		assertThat(phone.lapisBt.activeSessions.value).containsExactly(otherPeripheral.address, other)
		oldRemote.disconnect()

		val (fresh, remote) = connect(peripheral, serviceUuid)
		assertThat(fresh).isNotSameInstanceAs(old)
		failOldRead.complete(Unit)
		assertThat(oldRead.await()).isFalse()
		assertThat(old.isConnected).isFalse()
		assertThat(old.disconnect()).isFalse()
		assertThat(old.sendData { error("Stale session used a stream") }).isFalse()
		assertThat(fresh.isConnected).isTrue()
		assertThat(phone.lapisBt.activeSessions.value).containsExactly(peripheral.address, fresh, otherPeripheral.address, other)
		assertThat(initialSessions[peripheral.address]).isSameInstanceAs(old)
		assertThat(fresh.sendData { it.write(42) }).isTrue()
		assertThat(remote.receiveData { assertThat(it.read()).isEqualTo(42) }).isTrue()
		assertThat(other.sendData { it.write(17) }).isTrue()
		assertThat(otherRemote.receiveData { assertThat(it.read()).isEqualTo(17) }).isTrue()
		phone.setBluetoothState(LapisBt.BluetoothState.Off)
		phone.lapisBt.activeSessions.first { it.isEmpty() }
		assertThat(fresh.isConnected).isFalse()
		peripheral.lapisBt.dispose()
		assertThat(peripheral.lapisBt.activeSessions.value).isEmpty()
	}
	@Test
	fun `devices can discover each other`() = runTest {
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()

		phone.lapisBt.startScan()

		val discovered = phone.lapisBt.scannedDevices.first { it.isNotEmpty() }
		assertThat(discovered.map { it.device.address }).contains(peripheral.address)
	}

	@Test
	fun `devices can connect and communicate`() = runTest {
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		// Peripheral starts server
		val serverJob = launch {
			val result = peripheral.lapisBt.startBluetoothServer("TestService", serviceUuid)
			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}

		// Wait for server to be registered
		peripheral.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		// Phone finds peripheral (skip scan for brevity, use address directly)
		val connectResult = phone.lapisBt.connectToDevice(peripheral.address, serviceUuid)
		assertThat(connectResult).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)

		// Verify connected state on both sides
		phone.lapisBt.connectedDevices.first { it.isNotEmpty() }
		peripheral.lapisBt.connectedDevices.first { it.isNotEmpty() }

		assertThat(phone.lapisBt.connectedDevices.value.map { it.address }).contains(peripheral.address)
		assertThat(peripheral.lapisBt.connectedDevices.value.map { it.address }).contains(phone.address)

		// Send data from phone to peripheral
		val message = "Hello from Phone"
		phone.lapisBt.sendData(peripheral.address) { stream ->
			stream.write(message.toByteArray())
			stream.flush()
		}

		// Receive data on peripheral
		var receivedMessage = ""
		peripheral.lapisBt.receiveData(phone.address) { stream ->
			val buffer = ByteArray(message.length)
			val bytesRead = stream.read(buffer)
			receivedMessage = String(buffer, 0, bytesRead)
		}
		assertThat(receivedMessage).isEqualTo(message)

		// Send data back from peripheral to phone
		val reply = "Hi from Peripheral"
		peripheral.lapisBt.sendData(phone.address) { stream ->
			stream.write(reply.toByteArray())
			stream.flush()
		}

		// Receive data on phone
		var receivedReply = ""
		phone.lapisBt.receiveData(peripheral.address) { stream ->
			val buffer = ByteArray(reply.length)
			val bytesRead = stream.read(buffer)
			receivedReply = String(buffer, 0, bytesRead)
		}
		assertThat(receivedReply).isEqualTo(reply)

		serverJob.cancel()
	}

	@Test
	fun `disconnection is reflected on both sides`() = runTest {
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		val serverJob = launch {
			val result = peripheral.lapisBt.startBluetoothServer("TestService", serviceUuid)
			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}

		// Wait for server to be registered
		peripheral.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		phone.lapisBt.connectToDevice(peripheral.address, serviceUuid)

		phone.lapisBt.connectedDevices.first { it.isNotEmpty() }

		// Phone disconnects
		phone.lapisBt.disconnectFromDevice(peripheral.address)

		// Verify both sides see disconnection
		phone.lapisBt.connectedDevices.first { it.isEmpty() }
		peripheral.lapisBt.connectedDevices.first { it.isEmpty() }

		serverJob.cancel()
	}

	@Test
	fun `disconnect does not add bytes to the application stream`() = runTest {
		val peer = environment.createDevice()
		val config = SimulatedBluetoothConfiguration()
		val logger = LapisLogger.Silent
		val helper = SimulatedAndroidHelper(config, context = null)
		val events = SimulatedLapisBluetoothEvents(context = null, logger = logger, androidHelper = helper)
		val baseAdapter = SimulatedLapisBluetoothAdapter(events, config, environment, context = null)
		val remote = baseAdapter.getRemoteDevice(peer.address.value)
		val written = ByteArrayOutputStream()
		val socket = object : LapisBluetoothSocket {
			override val inputStream = byteArrayOf().inputStream()
			override val outputStream = written
			override val remoteDevice = remote
			override var isConnected = false
			override fun connect() { isConnected = true }
			override fun close() { isConnected = false }
		}
		val adapter = object : LapisBluetoothAdapter by baseAdapter {
			override fun getRemoteDevice(address: String) = object : LapisBluetoothDevice by remote {
				override fun createRfcommSocketToServiceRecord(uuid: UUID) = socket
			}
		}
		val lapisBt = LapisBtImpl(adapter, helper, events, logger)
		try {
			val bytes = byteArrayOf(37, 0, 82)
			assertThat(lapisBt.connectToDevice(peer.address, UUID.randomUUID()))
				.isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
			assertThat(lapisBt.sendData(peer.address) { it.write(bytes) }).isTrue()

			assertThat(lapisBt.disconnectFromDevice(peer.address)).isTrue()
			assertThat(socket.isConnected).isFalse()
			assertThat(written.toByteArray()).isEqualTo(bytes)
		}
		finally {
			lapisBt.dispose()
		}
	}

	@Test
	fun `LE ACL disconnect leaves a Classic socket open for the same address`() = runTest(timeout = 8.seconds) {
		val local = environment.createDevice()
		val peer = environment.createDevice()
		val serviceUuid = UUID.randomUUID()
		try {
			val listener = launch { peer.lapisBt.startBluetoothServerWithoutPairing("Test", serviceUuid) }
			peer.lapisBt.activeBluetoothServersUuids.first { serviceUuid in it }
			assertThat(local.lapisBt.connectToDeviceWithoutPairing(peer.address, serviceUuid))
				.isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
			listener.join()

			val events = checkNotNull(environment.getDeviceEvents(local.address.value))
			val remote = SimulatedLapisBluetoothDevice(
				address = peer.address.value,
				name = null,
				bluetoothEvents = events,
				environment = environment,
				requesterAddress = local.address.value,
			)

			events.emitDeviceDisconnected(remote, AndroidBluetoothDevice.TRANSPORT_LE)
			runCurrent()
			assertThat(local.lapisBt.connectedDevices.value.map { it.address }).containsExactly(peer.address)
			assertThat(local.lapisBt.sendData(peer.address) { it.write(42) }).isTrue()

			events.emitDeviceDisconnected(remote, AndroidBluetoothDevice.TRANSPORT_BREDR)
			local.lapisBt.connectedDevices.first { it.isEmpty() }
		}
		finally {
			environment.dispose()
		}
	}

	// --- Security Tests ---

	@Test
	fun `insecure connection works without bonding`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		val serverJob = launch {
			val result = server.lapisBt.startBluetoothServerWithoutPairing("Test", serviceUuid)
			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}
		server.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		val result = client.lapisBt.connectToDeviceWithoutPairing(server.address, serviceUuid)
		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)

		serverJob.cancel()
	}

	@Test
	fun `secure connection triggers automatic pairing if not bonded`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		val serverJob = launch {
			val result = server.lapisBt.startBluetoothServer("Test", serviceUuid)
			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}
		server.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		assertThat(environment.isBonded(client.address.value, server.address.value)).isFalse()

		// Secure client connecting to secure server -> should trigger automatic pairing
		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)

		assertThat(environment.isBonded(client.address.value, server.address.value)).isTrue()

		serverJob.cancel()
	}

	@Test
	fun `secure connection works if bonded`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		// Establish bond first
		environment.bondDevices(client.address.value, server.address.value)

		val serverJob = launch {
			val result = server.lapisBt.startBluetoothServer("Test", serviceUuid)
			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}
		server.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)

		serverJob.cancel()
	}

	@Test
	fun `mixed security connection triggers automatic pairing if not bonded`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		val serverJob = launch {
			val result = server.lapisBt.startBluetoothServerWithoutPairing("Test", serviceUuid)
			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}
		server.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		assertThat(environment.isBonded(client.address.value, server.address.value)).isFalse()

		// Secure client connecting to insecure server -> should trigger automatic pairing
		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)

		assertThat(environment.isBonded(client.address.value, server.address.value)).isTrue()

		serverJob.cancel()
	}

	// --- Customization & Error Handling Tests ---

	@Test
	fun `bluetooth state transitions are reflected`() = runTest {
		val device = environment.createDevice()

		assertThat(device.lapisBt.state.value).isEqualTo(LapisBt.BluetoothState.On)

		device.setBluetoothState(LapisBt.BluetoothState.Off)
		device.lapisBt.state.first { it == LapisBt.BluetoothState.Off }
		assertThat(device.lapisBt.state.value).isEqualTo(LapisBt.BluetoothState.Off)

		device.setBluetoothState(LapisBt.BluetoothState.TurningOn)
		device.lapisBt.state.first { it == LapisBt.BluetoothState.TurningOn }
		assertThat(device.lapisBt.state.value).isEqualTo(LapisBt.BluetoothState.TurningOn)
	}

	@Test
	fun `scan fails when location is required but disabled`() = runTest {
		val device = environment.createDevice()

		// Xiaomi-like behavior
		device.config.needsLocationForScan = true
		device.config.isLocationEnabled = false

		val started = device.lapisBt.startScan()
		assertThat(started).isNotEqualTo(LapisBt.ScanResult.Success)

		device.setLocationEnabled(true)
		val startedWithLocation = device.lapisBt.startScan()
		assertThat(startedWithLocation).isEqualTo(LapisBt.ScanResult.Success)
	}

	@Test
	fun `permissions can be toggled at runtime`() = runTest {
		val device = environment.createDevice()

		device.setPermissions(connect = false, scan = false)

		// LapisBtImpl.startScan returns a failure result if scan permission is not granted
		assertThat(device.lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.MissingBluetoothScanPermission)
		assertThat(device.lapisBt.stopScan()).isFalse()

		device.setPermissions(connect = true, scan = true)
		assertThat(device.lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.Success)
		device.setPermissions(connect = true, scan = false)
		runCurrent()
		assertThat(device.lapisBt.isScanning.value).isFalse()
		assertThat(device.lapisBt.scanMode.value).isEqualTo(LapisBt.ScanMode.None)
	}

	@Test
	fun `first launch without Nearby Devices permission leaves Bluetooth usable after grant`() = runTest {
		val device = environment.createDevice(
			config = SimulatedBluetoothConfiguration(apiLevel = 31, isBluetoothConnectGranted = false, isBluetoothScanGranted = false),
		)
		val peer = environment.createDevice()
		val uuid = UUID.randomUUID()
		val lapisBt = device.lapisBt

		assertThat(lapisBt.isBluetoothClassicSupported).isTrue()
		assertThat(lapisBt.isScanning.value).isFalse()
		assertThat(lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.MissingBluetoothScanPermission)
		assertThat(lapisBt.connectToDevice(peer.address, uuid)).isEqualTo(LapisBt.ConnectionResult.MissingPermission)
		assertThat(lapisBt.startBluetoothServer("Test", uuid)).isEqualTo(LapisBt.ConnectionResult.MissingPermission)

		device.setPermissions(connect = true, scan = true)
		assertThat(lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.Success)
	}

	@Test
	fun `initializing with connect permission only does not read scan state`() = runTest {
		val device = environment.createDevice(config = SimulatedBluetoothConfiguration(isBluetoothScanGranted = false))
		assertThat(device.lapisBt.isScanning.value).isFalse()
		assertThat(device.lapisBt.scanMode.value).isEqualTo(LapisBt.ScanMode.None)
		assertThat(device.lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.MissingBluetoothScanPermission)
	}

	@Test
	fun `scan without Connect permission returns addresses and withholds protected metadata`() = runTest {
		val scanner = environment.createDevice(config = SimulatedBluetoothConfiguration(isBluetoothConnectGranted = false))
		val peer = environment.createDevice(name = "Nearby device")

		assertThat(scanner.lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.Success)
		val scanned = scanner.lapisBt.scannedDevices.first { found -> found.any { it.device.address == peer.address } }
			.first { it.device.address == peer.address }.device

		assertThat(scanned.name).isNull()
		assertThat(scanned.uuids).isNull()
		assertThat(scanner.lapisBt.startDevicePairing(peer.address)).isFalse()
	}

	@Test
	fun `scan still succeeds when Android denies a bonded device refresh`() = runTest {
		val logger = LapisLogger.Silent
		val config = SimulatedBluetoothConfiguration()
		val helper = SimulatedAndroidHelper(config, context = null)
		val events = SimulatedLapisBluetoothEvents(context = null, logger = logger, androidHelper = helper)
		val baseAdapter = SimulatedLapisBluetoothAdapter(events, config, environment, context = null)
		var revoked = false
		val adapter = object : LapisBluetoothAdapter by baseAdapter {
			override fun getBondedDevices(): List<LapisBluetoothDevice> {
				if (revoked) throw SecurityException("BLUETOOTH_CONNECT was revoked")
				return baseAdapter.getBondedDevices()
			}

			override fun setName(name: String): Boolean {
				if (revoked) throw SecurityException("BLUETOOTH_CONNECT was revoked")
				return baseAdapter.setName(name)
			}
		}
		val lapisBt = LapisBtImpl(adapter, helper, events, logger)
		try {
			revoked = true
			assertThat(lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.Success)
			assertThat(lapisBt.setBluetoothDeviceName("new name")).isFalse()
		}
		finally {
			lapisBt.dispose()
		}
	}

	@Test
	fun `scan operations handle platform permission revocation during the getter`() = runTest {
		val logger = LapisLogger.Silent
		val config = SimulatedBluetoothConfiguration()
		val helper = SimulatedAndroidHelper(config, context = null)
		val events = SimulatedLapisBluetoothEvents(context = null, logger = logger, androidHelper = helper)
		val baseAdapter = SimulatedLapisBluetoothAdapter(events, config, environment, context = null)
		var revoked = false
		val adapter = object : LapisBluetoothAdapter by baseAdapter {
			override val isDiscovering: Boolean
				get() {
					if (revoked) throw SecurityException("Permission revoked after discovery permission check")
					return baseAdapter.isDiscovering
				}
		}
		val lapisBt = LapisBtImpl(adapter, helper, events, logger)
		try {
			revoked = true
			assertThat(lapisBt.startScan()).isEqualTo(LapisBt.ScanResult.MissingBluetoothScanPermission)
			assertThat(lapisBt.stopScan()).isFalse()
			assertThat(lapisBt.isScanning.value).isFalse()
		}
		finally {
			lapisBt.dispose()
		}
	}

	@Test
	fun `forced connection failure`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		// Force client side connection failure
		client.config.connectionResult = SimulatedBluetoothConfiguration.ConnectionResult.CouldNotConnect

		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.CouldNotConnect::class.java)
	}

	@Test
	fun `failed outbound connection leaves a local listener for the same service registered`() = runTest {
		val local = environment.createDevice()
		val peer = environment.createDevice()
		val serviceUuid = UUID.randomUUID()
		local.config.connectionResult = SimulatedBluetoothConfiguration.ConnectionResult.CouldNotConnect
		try {
			val listener = launch { local.lapisBt.startBluetoothServer("Local listener", serviceUuid) }
			local.lapisBt.activeBluetoothServersUuids.first { serviceUuid in it }

			assertThat(local.lapisBt.connectToDevice(peer.address, serviceUuid))
				.isEqualTo(LapisBt.ConnectionResult.CouldNotConnect)
			assertThat(local.lapisBt.stopBluetoothServer(serviceUuid)).isTrue()
			listener.join()
			assertThat(local.lapisBt.cancelConnectionAttempt(peer.address)).isFalse()
		}
		finally {
			environment.dispose()
		}
	}

	// --- Lifecycle Tests ---

	@Test
	fun `onActivityResumed triggers refresh`() = runTest {
		val environment = SimulatedBluetoothEnvironment(context = null)
		val device = environment.createDevice()

		// Initial resolve
		assertThat(device.lapisBt.isScanning.value).isFalse()

		// Call lifecycle event - should not crash
		device.onActivityResumed()
	}

	@Test
	fun `environment onActivityResumed notifies all devices`() = runTest {
		environment.createDevice()
		environment.createDevice()

		environment.onActivityResumed()
		// Basic verification that call completes
	}

	// --- Unpairing Tests ---

	@Test
	fun `unpairing is asymmetric`() = runTest {
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()

		// Establish bidirectional bond
		environment.bondDevices(phone.address.value, peripheral.address.value)
		assertThat(environment.isBonded(phone.address.value, peripheral.address.value)).isTrue()
		assertThat(environment.isBonded(peripheral.address.value, phone.address.value)).isTrue()

		// Phone unpairs peripheral
		phone.lapisBt.unpairDevice(peripheral.address)

		// Verify Phone sees peripheral as unbonded
		assertThat(environment.isBonded(phone.address.value, peripheral.address.value)).isFalse()
		// Verify Peripheral STILL sees phone as bonded
		assertThat(environment.isBonded(peripheral.address.value, phone.address.value)).isTrue()
	}

	@Test
	fun `unpairing forces disconnection`() = runTest {
		val phone = environment.createDevice()
		val peripheral = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		// Setup connection
		val serverJob = launch {
			val result = peripheral.lapisBt.startBluetoothServer("Test", serviceUuid)
			assertThat(result).isInstanceOf(LapisBt.ConnectionResult.ConnectionEstablished::class.java)
		}
		peripheral.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		phone.lapisBt.connectToDeviceWithoutPairing(peripheral.address, serviceUuid)

		// Ensure both see as connected
		phone.lapisBt.connectedDevices.first { it.isNotEmpty() }
		peripheral.lapisBt.connectedDevices.first { it.isNotEmpty() }

		// Establish bond for the test (even if connection was insecure)
		environment.bondDevices(phone.address.value, peripheral.address.value)

		// Phone unpairs peripheral
		phone.lapisBt.unpairDevice(peripheral.address)

		// Verify connection is closed on both sides
		phone.lapisBt.connectedDevices.first { it.isEmpty() }
		peripheral.lapisBt.connectedDevices.first { it.isEmpty() }

		serverJob.cancel()
	}

	// --- Failure Scenarios Tests ---

	@Test
	fun `scan fails when bluetooth is disabled`() = runTest {
		val device = environment.createDevice()

		device.setBluetoothState(LapisBt.BluetoothState.Off)

		val result = device.lapisBt.startScan()
		assertThat(result).isEqualTo(LapisBt.ScanResult.BluetoothDisabled)
	}

	@Test
	fun `scan fails when bluetooth is not supported`() = runTest {
		val device = environment.createDevice()

		device.config.isBluetoothSupported = false

		val result = device.lapisBt.startScan()
		assertThat(result).isEqualTo(LapisBt.ScanResult.BluetoothNotSupported)
	}

	@Test
	fun `scan fails when bluetooth scan permission is missing`() = runTest {
		val device = environment.createDevice()

		device.config.isBluetoothScanGranted = false
		device.config.isAccessFineLocationGranted = false
		device.config.isAccessCoarseLocationGranted = false

		val result = device.lapisBt.startScan()
		assertThat(result).isAnyOf(
			LapisBt.ScanResult.MissingBluetoothScanPermission,
			LapisBt.ScanResult.MissingLocationPermission
		)
	}

	@Test
	fun `scan fails when scan is already in progress`() = runTest {
		val device = environment.createDevice()

		device.lapisBt.startScan()
		val result = device.lapisBt.startScan()
		assertThat(result).isEqualTo(LapisBt.ScanResult.ScanAlreadyInProgress)
	}

	@Test
	fun `connection fails when bluetooth is disabled`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		client.setBluetoothState(LapisBt.BluetoothState.Off)

		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isEqualTo(LapisBt.ConnectionResult.BluetoothDisabled)
	}

	@Test
	fun `connection fails when permission is missing`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		client.config.isBluetoothConnectGranted = false

		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isEqualTo(LapisBt.ConnectionResult.MissingPermission)
	}

	@Test
	fun `connection fails when bluetooth is not supported`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		client.config.isBluetoothSupported = false

		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isEqualTo(LapisBt.ConnectionResult.BluetoothNotSupported)
	}

	@Test
	fun `connection fails when server cannot accept`() = runTest {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		// Force server side connection failure
		server.config.connectionResult = SimulatedBluetoothConfiguration.ConnectionResult.CouldNotConnect

		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)
		assertThat(result).isEqualTo(LapisBt.ConnectionResult.CouldNotConnect)
	}

	@Test
	fun `pairing fails when forced via config`() = runTest(timeout = 15.seconds) {
		val client = environment.createDevice()
		val server = environment.createDevice()
		val serviceUuid = UUID.randomUUID()

		client.config.pairingResult = SimulatedBluetoothConfiguration.PairingResult.Failure(reason = AndroidInternalConstants.UNBOND_REASON_AUTH_FAILED)

		// Use connectToDevice to trigger pairing
		val serverJob = launch {
			server.lapisBt.startBluetoothServer("Test", serviceUuid)
		}
		server.lapisBt.activeBluetoothServersUuids.first { it.contains(serviceUuid) }

		val result = client.lapisBt.connectToDevice(server.address, serviceUuid)

		assertThat(result).isInstanceOf(LapisBt.ConnectionResult.CouldNotConnect::class.java)
		serverJob.cancel()
	}

	@Test
	fun `isBluetoothClassicSupported reflects hardware state`() = runTest {
		val device = environment.createDevice()

		assertThat(device.lapisBt.isBluetoothClassicSupported).isTrue()

		device.config.isBluetoothSupported = false
		assertThat(device.lapisBt.isBluetoothClassicSupported).isFalse()
	}
}
