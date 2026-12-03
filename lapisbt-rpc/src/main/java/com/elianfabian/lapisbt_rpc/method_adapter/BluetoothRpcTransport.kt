package com.elianfabian.lapisbt_rpc.method_adapter

import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.LapisBtSession
import com.elianfabian.lapisbt.model.BluetoothDevice
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.io.InputStream
import java.io.OutputStream
import kotlin.time.Duration.Companion.milliseconds

internal interface BluetoothRpcTransport {
	val isConnected: Boolean
	suspend fun send(action: suspend (output: OutputStream) -> Unit)
	suspend fun receive(action: suspend (input: InputStream) -> Unit)
	suspend fun disconnect()
}

internal class SessionRpcTransport(private val _session: LapisBtSession) : BluetoothRpcTransport {
	override val isConnected: Boolean get() = _session.isConnected
	override suspend fun send(action: suspend (output: OutputStream) -> Unit) { _session.sendData(action) }
	override suspend fun receive(action: suspend (input: InputStream) -> Unit) { _session.receiveData(action) }
	override suspend fun disconnect() {
		try {
			_session.disconnect()
		}
		catch (e: IllegalStateException) {
			// The owning LapisBt can be disposed while the socket is being closed.
			if (_session.isConnected) {
				throw e
			}
		}
	}
}

internal class AddressRpcTransport(
	private val _lapisBt: LapisBt,
	private val _address: BluetoothDevice.Address,
) : BluetoothRpcTransport {
	override val isConnected: Boolean
		get() = _lapisBt.getRemoteDevice(_address).connectionState == BluetoothDevice.ConnectionState.Connected

	override suspend fun send(action: suspend (output: OutputStream) -> Unit) { _lapisBt.sendData(_address, action) }
	override suspend fun receive(action: suspend (input: InputStream) -> Unit) { _lapisBt.receiveData(_address, action) }
	override suspend fun disconnect() { _lapisBt.disconnectFromDevice(_address) }

	suspend fun awaitRetry() {
		if (isConnected) delay(100.milliseconds)
		else _lapisBt.events.first { event -> event is LapisBt.Event.OnDeviceConnected && event.device.address == _address }
	}
}
