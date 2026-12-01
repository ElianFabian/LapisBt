package com.elianfabian.lapisbt.adb.testing

import adbpeerlink.Peer
import adbpeerlink.PeerLink
import adbpeerlink.PeerSession
import com.elianfabian.lapisbt.abstraction.LapisBluetoothDevice
import com.elianfabian.lapisbt.abstraction.LapisBluetoothServerSocket
import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import com.elianfabian.lapisbt.simulated.SimulatedRfcommTransport
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Bridges a single service to the existing LapisBt connection and session lifecycle. */
internal class AdbRfcommTransport(
	private val link: PeerLink,
	private val serviceUuid: UUID,
) : SimulatedRfcommTransport {
	private val service = serviceUuid.toString().encodeToByteArray()

	override fun getDeviceName(address: String): String? =
		link.peers.value.singleOrNull { it.metadata == address }?.name

	override fun createSocket(remoteDevice: LapisBluetoothDevice, serviceUuid: UUID): LapisBluetoothSocket {
		checkService(serviceUuid)
		val peer = link.peers.value.singleOrNull { it.metadata == remoteDevice.address }
			?: throw IOException("Unknown or ambiguous peer for ${remoteDevice.address}")
		val address = requireUniqueAddress(peer)
		return AdbSocket(remoteDevice) {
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
		remoteDevice: (String) -> LapisBluetoothDevice,
	): LapisBluetoothServerSocket {
		checkService(serviceUuid)
		return object : LapisBluetoothServerSocket {
			private val lifetime = Job()

			override fun accept(): LapisBluetoothSocket {
				var pendingSession: PeerSession? = null
				try {
					return runSocketOperation(lifetime) {
						val session = link.accept()
						pendingSession = session
						val address = requireUniqueAddress(session.remotePeer)
						withTimeout(5_000) {
							if (!session.readExactly(service.size).contentEquals(service)) {
								session.write(byteArrayOf(REJECTED))
								throw IOException("Unknown RFCOMM service")
							}
							session.write(byteArrayOf(ACCEPTED))
						}
						AdbSocket(remoteDevice(address), acceptedSession = session)
					}
				}
				catch (failure: Throwable) {
					pendingSession?.close()
					throw failure
				}
			}

			override fun close() {
				lifetime.cancel()
			}
		}
	}

	private fun checkService(uuid: UUID) {
		if (uuid != serviceUuid) throw IOException("Unknown RFCOMM service $uuid")
	}

	private fun requireUniqueAddress(peer: Peer): String {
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
		private val open: suspend () -> PeerSession = { error("The accepted socket is already connected") },
	) : LapisBluetoothSocket {
		private val lifetime = Job()
		private val lock = Any()
		private var session = acceptedSession

		override val inputStream get() = connectedSession().inputStream
		override val outputStream get() = connectedSession().outputStream
		override val isConnected get() = synchronized(lock) { session != null }

		override fun connect() {
			runSocketOperation(lifetime) {
				val connected = open()
				synchronized(lock) {
					if (!lifetime.isActive) {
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
	}
}
