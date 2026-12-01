package com.elianfabian.lapisbt.app.common.domain

import kotlinx.coroutines.flow.Flow

interface AndroidHelper {

	fun stopApplication()
	fun showToast(message: String)

	fun openAppSettings()
	fun openDeviceInfoSettings()

	suspend fun openLocationSettings(): Boolean

	fun closeKeyboard()

	fun isAppInBackground(): Boolean
	fun isAppClosed(): Boolean

	fun brightnessFlow(): Flow<Int>

	fun lightSensorFlow(): Flow<Float>

	fun startVibration()

	fun stopVibration()

	fun setFlashlight(enabled: Boolean)
}
