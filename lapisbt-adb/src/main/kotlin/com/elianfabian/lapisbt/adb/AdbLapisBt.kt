package com.elianfabian.lapisbt.adb

import adbpeerlink.AdbPeerLink
import adbpeerlink.Peer
import adbpeerlink.PeerLink
import android.content.Context
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.logger.LapisLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Creates a Bluetooth simulation that joins the relay when the ADB watcher supplies settings.
 *
 * This instance can start scanning while it waits for the host. Connect and listen require a
 * relay connection. Hold one instance per process and give it an app-owned [scope].
 * Cancelling the scope or calling [LapisBt.dispose] releases its sessions and relay registration.
 */
public fun LapisBt.Companion.newSimulatedInstanceOverAdb(
	context: Context,
	scope: CoroutineScope,
	logger: LapisLogger = LapisLogger.Silent,
): LapisBt {
	val peer = context.applicationContext.createBluetoothPeer("local")
	return createAdbInstance(peer, scope, logger) { onLink ->
		AdbPeerLink.withLinks(
			localPeerName = { _, _ -> peer.name },
			localPeerMetadata = peer.bluetoothAddress(),
			onLink = onLink,
		)
	}
}

/**
 * Creates the simulation over an existing relay link. The caller owns [link]. Each peer must
 * advertise a unique simulated Bluetooth address in its metadata.
 */
public fun LapisBt.Companion.newSimulatedInstanceOverAdb(
	link: PeerLink,
	scope: CoroutineScope,
	logger: LapisLogger = LapisLogger.Silent,
): LapisBt = createAdbInstance(link.localPeer, scope, logger, initialLink = link) { onLink ->
	onLink(link)
}

internal fun LapisBt.Companion.createAdbInstance(
	peer: Peer,
	scope: CoroutineScope,
	logger: LapisLogger,
	initialLink: PeerLink? = null,
	observeLinks: suspend (onLink: suspend (link: PeerLink) -> Unit) -> Unit,
): LapisBt {
	val links = MutableStateFlow(initialLink)
	val environment = newSimulatedBluetoothEnvironment(createLogger = { logger })
	val lapisBt = environment.createDevice(
		address = peer.bluetoothAddress(),
		name = peer.name,
		transport = AdbRfcommTransport(links),
	).lapisBt
	val lifetime = SupervisorJob(scope.coroutineContext[Job])
	lifetime.invokeOnCompletion { environment.dispose() }

	CoroutineScope(scope.coroutineContext + lifetime + Dispatchers.Main.immediate).launch {
		observeLinks { link ->
			links.value = link
			try {
				link.awaitDisconnected()
			}
			finally {
				links.value = null
				withContext(NonCancellable) {
					lapisBt.activeBluetoothServersUuids.value.forEach(lapisBt::stopBluetoothServer)
					lapisBt.activeSessions.value.values.forEach { it.disconnect() }
				}
			}
		}
	}

	return object : LapisBt by lapisBt {
		override fun dispose() {
			lifetime.cancel()
		}
	}
}
