package com.elianfabian.lapisbt.adb

import adbpeerlink.Peer
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.provider.Settings
import androidx.annotation.RestrictTo
import com.elianfabian.lapisbt.LapisBt
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

@SuppressLint("HardwareIds", "MissingPermission")
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public fun Context.createBluetoothPeer(peerId: String): Peer {
	val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
	val seed = if (androidId.isNullOrBlank()) {
		val preferences = getSharedPreferences("lapisbt-adb-identity", Context.MODE_PRIVATE)
		val installationId = preferences.getString("installation-id", null) ?: UUID.randomUUID().toString().also {
			preferences.edit().putString("installation-id", it).apply()
		}
		"installation:$installationId"
	}
	else "android:$androidId"

	val bluetoothName = try {
		getSystemService(BluetoothManager::class.java)?.adapter?.name
			?.filterNot(Char::isISOControl)?.trim()?.take(100)?.takeIf(String::isNotEmpty)
	}
	catch (_: SecurityException) {
		null
	}

	val peer = Peer(id = peerId, metadata = createBluetoothAddress(packageName, seed))
	return if (bluetoothName == null) peer else peer.copy(name = bluetoothName)
}

internal fun createBluetoothAddress(packageName: String, seed: String): String {
	val input = "lapisbt-adb:$packageName:$seed".encodeToByteArray()
	val bytes = MessageDigest.getInstance("SHA-256").digest(input).copyOf(6)
	// Set the locally administered bit and clear the multicast bit.
	bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte()
	return bytes.joinToString(":") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) }
}

internal fun Peer.bluetoothAddress(): String =
	metadata?.takeIf { LapisBt.checkBluetoothAddress(it) }
		?: throw IOException("Peer $id has no valid simulated Bluetooth address")
