package com.elianfabian.testing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

abstract class HardwareTestService : Service() {
	protected abstract val notificationTitle: String
	protected val testScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
	private var status = "Preparing tests"

	override fun onCreate() {
		super.onCreate()
		if (Build.VERSION.SDK_INT >= 26) {
			val channel = NotificationChannel(CHANNEL_ID, "Hardware tests", NotificationManager.IMPORTANCE_LOW)
			channel.setSound(null, null)
			channel.enableVibration(false)
			getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
		}
	}

	final override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		val action = intent?.action ?: return START_NOT_STICKY
		if (action == "test-status") {
			status = intent.getStringExtra("status") ?: status
		}
		ServiceCompat.startForeground(
			this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
		)
		if (action != "test-status") {
			testScope.launch {
				try {
					handleCommand(action, intent)
				}
				catch (e: CancellationException) {
					throw e
				}
				catch (e: Exception) {
					onCommandFailed(action, e)
				}
			}
		}
		return START_NOT_STICKY
	}

	protected abstract suspend fun handleCommand(action: String, intent: Intent)

	protected open fun onCommandFailed(action: String, error: Exception) {
		Log.e(javaClass.simpleName, "Hardware test command '$action' failed", error)
	}

	final override fun onBind(intent: Intent?): IBinder? = null

	override fun onDestroy() {
		testScope.cancel()
		ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
		super.onDestroy()
	}

	private fun notification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
		.setSmallIcon(android.R.drawable.stat_notify_sync)
		.setContentTitle(notificationTitle)
		.setContentText(status)
		.setStyle(NotificationCompat.BigTextStyle().bigText(status))
		.setPriority(NotificationCompat.PRIORITY_LOW)
		.setSilent(true)
		.setOnlyAlertOnce(true)
		.setOngoing(true)
		.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
		.build()

	private companion object {
		const val CHANNEL_ID = "hardware-tests"
		const val NOTIFICATION_ID = 1
	}
}
