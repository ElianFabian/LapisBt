package com.elianfabian.lapisbt.extensions

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import com.elianfabian.activity_provider.ActivityProvider
import com.elianfabian.activity_result_bridge.ActivityResultBridge
import com.elianfabian.lapisbt.LapisBt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Asks the user to enable Bluetooth from a foreground activity. Returns true if Bluetooth
 * was already on or the user accepted the request. Obtain BLUETOOTH_CONNECT first when required.
 */
public suspend fun LapisBt.requestEnableBluetooth(
	bridge: ActivityResultBridge = ActivityResultBridge.getInstance(),
): Boolean {
	if (!isBluetoothClassicSupported) return false
	if (state.value.isOn) return true
	return try {
		val result = bridge.launch(
			contract = ActivityResultContracts.StartActivityForResult(),
			input = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
		)
		result.resultCode == Activity.RESULT_OK
	}
	catch (_: ActivityNotFoundException) {
		false
	}
}

/**
 * Asks the user to make this device discoverable and returns the duration Android granted.
 * Returns null if the request was canceled or is unavailable. Android may also ask to turn on
 * Bluetooth. Obtain BLUETOOTH_ADVERTISE before calling this function when required.
 *
 * [duration] must be between 1 and 300 seconds and is sent to Android in whole seconds.
 */
public suspend fun LapisBt.requestDiscoverable(
	duration: Duration = 120.seconds,
	bridge: ActivityResultBridge = ActivityResultBridge.getInstance(),
): Duration? {
	require(duration in 1.seconds..300.seconds) { "Discoverable duration must be between 1 and 300 seconds" }
	if (!isBluetoothClassicSupported) return null
	return try {
		val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
			putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, duration.inWholeSeconds.toInt())
		}
		val result = bridge.launch(
			contract = ActivityResultContracts.StartActivityForResult(),
			input = intent,
		)
		result.resultCode.takeIf { it > 0 }?.seconds
	}
	catch (_: ActivityNotFoundException) {
		null
	}
}

/** Opens Bluetooth settings and returns false if there is no foreground activity or settings screen. */
public suspend fun LapisBt.openBluetoothSettings(): Boolean = withContext(Dispatchers.Main.immediate) {
	val activity = ActivityProvider.getActivityOrNull() ?: return@withContext false
	if (activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
		return@withContext false
	}
	try {
		activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
		true
	}
	catch (_: ActivityNotFoundException) {
		false
	}
}
