package com.elianfabian.lapisbt

import com.elianfabian.lapisbt.abstraction.LapisBluetoothSocket
import com.elianfabian.lapisbt.model.BluetoothDevice
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** One successful RFCOMM connection and its lifetime. */
public class LapisBtSession internal constructor(
	public val remoteDevice: BluetoothDevice,
	public val serviceUuid: UUID,
	internal val socket: LapisBluetoothSocket,
	private val connected: () -> Boolean,
	private val send: suspend (action: suspend (output: OutputStream) -> Unit) -> Boolean,
	private val receive: suspend (action: suspend (input: InputStream) -> Unit) -> Boolean,
	private val closeConnection: suspend () -> Boolean,
) {
	public val isConnected: Boolean get() = connected()

	/** Writes to this session. Returns false if it has already ended. */
	public suspend fun sendData(action: suspend (output: OutputStream) -> Unit): Boolean = send(action)

	/** Reads from this session. Returns false if the session has ended or the reader reaches EOF. */
	public suspend fun receiveData(action: suspend (input: InputStream) -> Unit): Boolean = receive(action)

	/** Disconnects this session. Calling it again returns false. */
	public suspend fun disconnect(): Boolean = closeConnection()
}
