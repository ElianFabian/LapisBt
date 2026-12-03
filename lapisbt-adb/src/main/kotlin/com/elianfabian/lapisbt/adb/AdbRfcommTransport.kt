package com.elianfabian.lapisbt.adb

import adbpeerlink.Peer
import adbpeerlink.PeerLink
import adbpeerlink.PeerSession
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import com.elianfabian.lapisbt.simulated.SimulatedRfcommTransport
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Bridges a single service to the existing LapisBt connection and session lifecycle. */
internal class AdbRfcommTransport(
	private val links: StateFlow<PeerLink?>,
) : SimulatedRfcommTransport {
	private val hasListener = AtomicBoolean()

	@OptIn(ExperimentalCoroutinesApi::class)
	override val discoveredDevices = links.flatMapLatest { link ->
		link?.peers?.map { peers ->
			peers
				.filter { peer -> peer.metadata != null && peer.metadata != link.localPeer.metadata }
				.groupBy(Peer::metadata)
				.values
				.mapNotNull { matches ->
					val peer = matches.singleOrNull() ?: return@mapNotNull null
					val address = peer.metadata?.takeIf { LapisBt.checkBluetoothAddress(it) }
						?: return@mapNotNull null
					address to peer.name
				}
				.toMap()
		} ?: flowOf(emptyMap())
	}

	override fun getDeviceName(address: String): String? =
		links.value?.peers?.value?.singleOrNull { it.metadata == address }?.name

	override fun createSocket(remoteDevice: LapisBluetoothDevice, serviceUuid: UUID): LapisBluetoothSocket {
		val link = activeLink()
		val service = serviceUuid.toString().encodeToByteArray()
		val peer = link.peers.value.singleOrNull { it.metadata == remoteDevice.address }
			?: throw IOException("Unknown or ambiguous peer for ${remoteDevice.address}")
		val address = requireUniqueAddress(link, peer)
		return AdbSocket(remoteDevice, isLinkCurrent = { links.value === link }) {
			val session = link.connect(peer.id)
			try {
				if (session.remotePeer.bluetoothAddress() != address) throw IOException("Peer address changed")
				withTimeout(5_000) {
					session.write(service)
					if (session.readExactly(1)[0] != ACCEPTED) throw IOException("Peer rejected the RFCOMM service")
				}
				session
			}
			catch (failure: Throwable) {
				session.close()
				throw failure
			}
		}
	}

	override fun listen(
		serviceUuid: UUID,
		remoteDevice: (address: String) -> LapisBluetoothDevice,
	): LapisBluetoothServerSocket {
		val link = activeLink()
		val service = serviceUuid.toString().encodeToByteArray()
		if (!hasListener.compareAndSet(false, true)) throw IOException("Only one ADB RFCOMM listener can be active")
		return object : LapisBluetoothServerSocket {
			private val lifetime = Job()
			private val closed = AtomicBoolean()

			override fun accept(): LapisBluetoothSocket {
				var pendingSession: PeerSession? = null
				try {
					return runSocketOperation(lifetime) {
						val session = link.accept()
						pendingSession = session
						val address = requireUniqueAddress(link, session.remotePeer)
						withTimeout(5_000) {
							if (!session.readExactly(service.size).contentEquals(service)) {
								session.write(byteArrayOf(REJECTED))
								throw IOException("Unknown RFCOMM service")
							}
							session.write(byteArrayOf(ACCEPTED))
						}
						AdbSocket(
							remoteDevice(address),
							acceptedSession = session,
							isLinkCurrent = { links.value === link },
						)
					}
				}
				catch (failure: Throwable) {
					pendingSession?.close()
					throw failure
				}
			}

			override fun close() {
				if (closed.compareAndSet(false, true)) {
					lifetime.cancel()
					hasListener.set(false)
				}
			}
		}
	}

	private fun activeLink(): PeerLink = links.value ?: throw IOException("ADB relay is not connected")

	private fun requireUniqueAddress(link: PeerLink, peer: Peer): String {
		val address = peer.bluetoothAddress()
		if (address == link.localPeer.bluetoothAddress() ||
			link.peers.value.any { it.id != peer.id && it.metadata == address }
		) {
			throw IOException("Duplicate simulated Bluetooth address $address")
		}
		return address
	}

	private class AdbSocket(
		override val remoteDevice: LapisBluetoothDevice,
		acceptedSession: PeerSession? = null,
		private val isLinkCurrent: () -> Boolean,
		private val open: suspend () -> PeerSession = { error("The accepted socket is already connected") },
	) : LapisBluetoothSocket {
		private val lifetime = Job()
		private val lock = Any()
		private var session = acceptedSession

		override val inputStream get() = connectedSession().inputStream
		override val outputStream get() = connectedSession().outputStream
		override val isConnected get() = synchronized(lock) { session != null && isLinkCurrent() }

		override fun connect() {
			runSocketOperation(lifetime) {
				val connected = open()
				synchronized(lock) {
					if (!lifetime.isActive || !isLinkCurrent()) {
						connected.close()
						throw IOException("Socket closed")
					}
					session = connected
				}
			}
		}

		override fun close() {
			synchronized(lock) {
				lifetime.cancel()
				val connected = session
				session = null
				connected?.close()
			}
		}

		private fun connectedSession(): PeerSession = synchronized(lock) {
			session ?: throw IOException("Socket is disconnected")
		}
	}

	private companion object {
		const val ACCEPTED: Byte = 1
		const val REJECTED: Byte = 0

		// LapisBt calls connect and accept on I/O workers. Session bytes use the socket streams directly.
		fun <T> runSocketOperation(lifetime: Job, block: suspend () -> T): T = try {
			runBlocking(lifetime) { block() }
		}
		catch (failure: TimeoutCancellationException) {
			throw IOException("RFCOMM handshake timed out", failure)
		}
		catch (failure: CancellationException) {
			throw IOException("Socket closed", failure)
		}
		catch (failure: ClosedReceiveChannelException) {
			throw IOException("ADB relay is disconnected", failure)
		}
	}
}
