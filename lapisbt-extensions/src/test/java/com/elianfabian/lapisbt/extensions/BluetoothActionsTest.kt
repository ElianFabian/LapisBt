package com.elianfabian.lapisbt.extensions

import android.app.Activity
import androidx.activity.result.ActivityResult
import com.elianfabian.activity_result_bridge.ActivityResultBridge
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothConfiguration
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothEnvironment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class BluetoothActionsTest {
	private lateinit var environment: SimulatedBluetoothEnvironment

	@Before
	fun setUp() {
		Dispatchers.setMain(StandardTestDispatcher())
		environment = LapisBt.newSimulatedBluetoothEnvironment()
	}

	@After
	fun tearDown() {
		environment.dispose()
		Dispatchers.resetMain()
	}

	@Test
	fun `discoverability returns the duration Android grants`() = runTest {
		val lapisBt = environment.createDevice().lapisBt
		val bridge = ActivityResultBridge.newMockedActivityResultBridge()

		bridge.sendMockedResult(ActivityResult(30, null))
		assertEquals(30.seconds, lapisBt.requestDiscoverable(120.seconds, bridge))

		bridge.sendMockedResult(ActivityResult(Activity.RESULT_CANCELED, null))
		assertNull(lapisBt.requestDiscoverable(120.seconds, bridge))
	}

	@Test
	fun `enable request reports cancellation and acceptance`() = runTest {
		val lapisBt = environment.createDevice(
			config = SimulatedBluetoothConfiguration(bluetoothState = LapisBt.BluetoothState.Off),
		).lapisBt
		val bridge = ActivityResultBridge.newMockedActivityResultBridge()

		bridge.sendMockedResult(ActivityResult(Activity.RESULT_CANCELED, null))
		assertFalse(lapisBt.requestEnableBluetooth(bridge))

		bridge.sendMockedResult(ActivityResult(Activity.RESULT_OK, null))
		assertTrue(lapisBt.requestEnableBluetooth(bridge))
	}
}
