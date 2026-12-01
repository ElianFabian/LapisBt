package com.elianfabian.lapisbt

import android.content.Context
import com.elianfabian.lapisbt.abstraction.impl.AndroidHelperImpl
import com.elianfabian.lapisbt.abstraction.impl.LapisBluetoothAdapterImpl
import com.elianfabian.lapisbt.abstraction.impl.LapisBluetoothEventsImpl
import com.elianfabian.lapisbt.annotation.InternalBluetoothReflectionApi
import com.elianfabian.lapisbt.annotation.NotReliableBluetoothApi
import com.elianfabian.lapisbt.logger.LapisLogConfig
import com.elianfabian.lapisbt.logger.LapisLogger
import com.elianfabian.lapisbt.model.BluetoothDevice
import com.elianfabian.lapisbt.model.ScannedBluetoothDevice
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothConfiguration
import com.elianfabian.lapisbt.simulated.SimulatedBluetoothEnvironment
import com.elianfabian.lapisbt.util.checkBluetoothAddressInternal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val emptyActiveSessions = MutableStateFlow<Map<BluetoothDevice.Address, LapisBtSession>>(emptyMap()).asStateFlow()

/**
 * A high-level, "sanitized" abstraction for Bluetooth Classic on Android.
 *
 * Unlike the standard Android Bluetooth APIs, which often emit inconsistent states
 * or unreliable lifecycle broadcasts, [LapisBt] acts as a synchronization layer.
 * It internally validates connection health and bonding states to ensure that
 * the provided states, and events streams represent the actual hardware
 * reality, not just the stack's reported state.
 */
public interface LapisBt {

	/**
	 * Emits the current global hardware state of the Bluetooth adapter.
	 */
	public val state: StateFlow<BluetoothState>

	/**
	 * A hot, asynchronous stream of one-off lifecycle notifications and transport-level events.
	 */
	public val events: SharedFlow<Event>

	/**
	 * Emits the list of currently bonded (paired) Bluetooth devices cached by the Android operating system.
	 */
	public val pairedDevices: StateFlow<List<BluetoothDevice>>

	/**
	 * Convenient state to represent the devices that have been scanned.
	 *
	 * Clear the state using [clearScannedDevices].
	 *
	 * In case you need a custom state for scanned devices consider observing the [Event.OnDeviceScanned] event
	 * from the [events] property.
	 *
	 * @see clearScannedDevices
	 */
	public val scannedDevices: StateFlow<List<ScannedBluetoothDevice>>

	// TODO: On Android we can only have 7 connected devices at once, maybe we could try to warn about it somehow
	// TODO: maybe we could indicate which UUID is used for every connection
	/**
	 * Emits the list of remote devices that are actively connected via an open RFCOMM socket.
	 *
	 * **Platform Limitation:** The underlying Android Bluetooth stack (Bluedroid/Fluoride) enforces a strict
	 * hardware limitation of up to 7 concurrent active classic connections. Attempting more will result in
	 * connection failures.
	 */
	public val connectedDevices: StateFlow<List<BluetoothDevice>>

	/**
	 * The live RFCOMM session for each connected address on this instance.
	 * Connect and accept publish the same handle they return. A reconnect replaces the handle.
	 * Accessing a session here does not give the caller exclusive access to its byte stream.
	 */
	public val activeSessions: StateFlow<Map<BluetoothDevice.Address, LapisBtSession>>
		get() = emptyActiveSessions

	/**
	 * Emits the friendly, user-visible Bluetooth name of the local adapter, or null if the adapter
	 * is unavailable or disabled.
	 *
	 * @see setBluetoothDeviceName
	 */
	public val bluetoothDeviceName: StateFlow<String?>

	/**
	 * A read-only capability flag indicating whether the host Android device's chipset supports
	 * Bluetooth Classic (BR/EDR).
	 */
	public val isBluetoothClassicSupported: Boolean

	/**
	 * Emits true if a heavyweight device discovery/scan process is currently in progress, and false otherwise.
	 *
	 * @see startScan
	 * @see stopScan
	 */
	public val isScanning: StateFlow<Boolean>

	/**
	 * Emits the current discoverability and connectability mode of the local Bluetooth adapter.
	 */
	public val scanMode: StateFlow<ScanMode>

	/**
	 * Emits the list of unique service UUIDs representing the local RFCOMM server sockets currently open
	 * and actively listening for incoming peer connection attempts.
	 */
	public val activeBluetoothServersUuids: StateFlow<List<UUID>>

	/**
	 * The internal logger configuration specifying thresholds, verbosity, and routing targets
	 * for diagnostic logs emitted by the sync layer.
	 */
	public val logConfig: LapisLogConfig


	/**
	 * Sets the bluetooth name of the device.
	 *
	 * NOTES:
	 * - It doesn't work as expected in all devices, for some of them you will see that it apparently works,
	 * it will persist across phone restarts, but when you go to bluetooth settings
	 * and go back to the app you will see the previous name.
	 *
	 * @see bluetoothDeviceName
	 */
	public fun setBluetoothDeviceName(newName: String): Boolean

	/**
	 * Starts scanning for classic Bluetooth devices.
	 *
	 * Device scanning is a heavyweight procedure. New connections to remote Bluetooth devices
	 * should not be attempted while scanning is in progress, and existing connections will
	 * experience limited bandwidth and high latency.
	 *
	 * Use [stopScan] to cancel an ongoing scan.
	 *
	 * ### Platform and Permission Requirements:
	 * - **Android 12 (API 31) and higher:** Requires [android.Manifest.permission.BLUETOOTH_SCAN].
	 * - **Android 6 to 9 (API 23-28):** Requires either [android.Manifest.permission.ACCESS_COARSE_LOCATION]
	 * or [android.Manifest.permission.ACCESS_FINE_LOCATION] (prefer [android.Manifest.permission.ACCESS_FINE_LOCATION] since
	 * it works in a wider range of API levels).
	 * - **Android 10 to 11 (API 29-30):** Requires [android.Manifest.permission.ACCESS_FINE_LOCATION] only.
	 * ### OEM Quirks & Location Services:
	 * For devices running APIs 23 to 30, system-wide location services must generally be enabled.
	 * However, due to vendor-specific customization (e.g., Realme), some devices do not strictly enforce
	 * this. This method diagnoses this reactively: if the underlying discovery fails and location services
	 * are disabled, it returns [ScanResult.LocationDisabled].
	 *
	 * When scanning in the background Android 6+ removes programmatic access to the device’s local hardware identifier
	 * for apps using the Bluetooth API.
	 * Check this link for more information: https://developer.android.com/about/versions/marshmallow/android-6.0-changes#behavior-hardware-id
	 *
	 * @return A [ScanResult] detailing the outcome of the initialization (e.g., [ScanResult.Success],
	 * [ScanResult.MissingBluetoothScanPermission], [ScanResult.LocationDisabled], etc.).
	 * @see stopScan
	 */
	public fun startScan(): ScanResult

	/**
	 * Cancel the current scanning process.
	 *
	 * Because discovery is a heavyweight procedure for the Bluetooth adapter, this method should
	 * always be called before attempting to connect to a remote device with [connectToDevice] or [connectToDeviceWithoutPairing].
	 *
	 * @return true on success, false on error.
	 *
	 * @see startScan
	 */
	public fun stopScan(): Boolean

	/**
	 * Clears the [scannedDevices] state.
	 */
	public fun clearScannedDevices()

	/**
	 * Starts a bluetooth server to wait for a connection.
	 *
	 * @param serviceName is an arbitrary name.
	 * @param serviceUuid can be any UUID you want, it has to match with the one
	 * used by the device who wants to connect with us.
	 *
	 * @see connectToDevice
	 * @see stopBluetoothServer
	 */
	public suspend fun startBluetoothServer(serviceName: String, serviceUuid: UUID): ConnectionResult

	/**
	 * Starts a bluetooth server to wait for a connection without requiring pairing.
	 * This will only work if the other device connects with us by calling [connectToDeviceWithoutPairing]
	 *
	 * @param serviceName is an arbitrary name.
	 * @param serviceUuid can be any UUID you want, it has to match with the one
	 * used by the device who wants to connect with us.
	 *
	 * @see connectToDeviceWithoutPairing
	 * @see stopBluetoothServer
	 */
	public suspend fun startBluetoothServerWithoutPairing(serviceName: String, serviceUuid: UUID): ConnectionResult

	/**
	 * Stops waiting for a connection for a given serviceUuid.
	 *
	 * @return true on success, false if there's no such service uuid.
	 */
	public fun stopBluetoothServer(serviceUuid: UUID): Boolean

	/**
	 * Tries to establish a secure RFCOMM connection with the specified remote device and service UUID.
	 *
	 * If the target device is not already paired, this call will automatically trigger the system's
	 * pairing dialog overlay (provided the underlying connection mechanism requires authentication).
	 *
	 * ### Retry Mechanism:
	 * Bluetooth socket establishment on Android can occasionally fail due to internal issues
	 * (e.g., "read failed, socket might be closed or timeout").
	 * This function automatically handles these flaky scenarios under the hood by retrying up to [maxRetries] times,
	 * backing off by [retryDelay] between attempts to give the Bluetooth controller time to stabilize.
	 *
	 * @see startBluetoothServer
	 * @see disconnectFromDevice
	 * @see cancelConnectionAttempt
	 */
	public suspend fun connectToDevice(
		deviceAddress: BluetoothDevice.Address,
		serviceUuid: UUID,
		maxRetries: Int = 3,
		retryDelay: Duration = 250.milliseconds,
	): ConnectionResult

	/**
	 * Tries to establish an insecure, unauthenticated RFCOMM connection with the specified remote device
	 * and service UUID without triggering a system pairing prompt.
	 *
	 * **Crucial Constraint:** This unencrypted channel will only succeed if the remote peer is actively
	 * listening for incoming unauthenticated connections via `startBluetoothServerWithoutPairing(...)`.
	 *
	 * ### Retry Mechanism:
	 * Bluetooth socket establishment on Android can occasionally fail due to internal issues
	 * (e.g., "read failed, socket might be closed or timeout").
	 * This function automatically handles these flaky scenarios under the hood by retrying up to [maxRetries] times,
	 * backing off by [retryDelay] between attempts to give the Bluetooth controller time to stabilize.
	 *
	 * @see startBluetoothServerWithoutPairing
	 * @see disconnectFromDevice
	 * @see cancelConnectionAttempt
	 */
	public suspend fun connectToDeviceWithoutPairing(
		deviceAddress: BluetoothDevice.Address,
		serviceUuid: UUID,
		maxRetries: Int = 3,
		retryDelay: Duration = 250.milliseconds,
	): ConnectionResult

	/**
	 * Disconnects from the remote device.
	 *
	 * @return true on success, false on error.
	 */
	public suspend fun disconnectFromDevice(deviceAddress: BluetoothDevice.Address): Boolean

	/**
	 * Cancels an ongoing connection attempt before it has been established.
	 *
	 * @return true on success, false on error.
	 *
	 * @see connectToDevice
	 * @see connectToDeviceWithoutPairing
	 */
	public suspend fun cancelConnectionAttempt(deviceAddress: BluetoothDevice.Address): Boolean

	/**
	 * Returns a BluetoothDevice for the given [deviceAddress].
	 *
	 * It will first check the internal state of processed bluetooth devices
	 * to find it, otherwise it will call [android.bluetooth.BluetoothAdapter.getRemoteDevice].
	 *
	 * @throws IllegalStateException if the Android Bluetooth adapter is unavailable.
	 */
	public fun getRemoteDevice(deviceAddress: BluetoothDevice.Address): BluetoothDevice

	/**
	 * Starts a pairing request with a device.
	 *
	 * NOTES:
	 * - Calling this function will force the disconnection with the given device.
	 *
	 * @return false on immediate error, true if pairing will begin.
	 */
	public fun startDevicePairing(deviceAddress: BluetoothDevice.Address): Boolean

	/**
	 * Unpairs a device.
	 *
	 * Calling this function will force the disconnection with the given device.
	 *
	 * @return true on success, false on error.
	 *
	 * @see startDevicePairing
	 */
	@InternalBluetoothReflectionApi
	public fun unpairDevice(deviceAddress: BluetoothDevice.Address): Boolean

	/**
	 * Cancel a current pairing attempt for the given device.
	 *
	 * @return true on success, false on error
	 *
	 * @see startDevicePairing
	 */
	@InternalBluetoothReflectionApi
	public fun cancelPairingAttempt(deviceAddress: BluetoothDevice.Address): Boolean

	/**
	 * Sends binary data to the target device via an [OutputStream].
	 *
	 * Execution is serialized per [deviceAddress]. If a write operation is already
	 * in progress for the specified device, subsequent calls will suspend until
	 * the previous operation completes.
	 *
	 * @param action A lambda providing access to the [OutputStream].
	 * @return True if the data was sent successfully, false otherwise.
	 */
	public suspend fun sendData(deviceAddress: BluetoothDevice.Address, action: suspend (stream: OutputStream) -> Unit): Boolean

	/**
	 * Receives binary data from the target device via an [InputStream].
	 *
	 * Execution is serialized per [deviceAddress]. If a read operation is already
	 * in progress for the specified device, subsequent calls will suspend and
	 * execute sequentially.
	 *
	 * @param action A lambda providing access to the [InputStream].
	 * @return True if the operation completed without exceptions or reaching the end of the stream, false otherwise.
	 */
	public suspend fun receiveData(deviceAddress: BluetoothDevice.Address, action: suspend (stream: InputStream) -> Unit): Boolean

	/**
	 * Performs a service discovery on the remote device via SDP (Service Discovery Protocol)
	 * to fetch its supported UUIDs.
	 *
	 * This function suspends until the SDP discovery process completes, times out, or fails to initiate.
	 *
	 * **Important Note on Scanning:**
	 * Bluetooth Classic hardware cannot reliably perform SDP queries during active device discovery.
	 * If a scan (`startDiscovery`) is currently running, this function will suspend and wait for
	 * the scan to finish before issuing the SDP request to prevent radio contention and timeouts.
	 *
	 * **Side Effects:**
	 * * Successful discoveries will automatically update the internal caches for paired,
	 * scanned, and connected device flows.
	 *
	 * @param deviceAddress The Bluetooth address of the target device.
	 * @param timeout The maximum duration to wait for the SDP transaction to complete.
	 * @return A list of discovered [UUID]s. Returns an **empty list** if the discovery succeeds
	 * but zero services are exposed. Returns **null** if the operation times out or the hardware
	 * fails to initiate the request.
	 */
	public suspend fun getUuidsWithSdp(deviceAddress: BluetoothDevice.Address, timeout: Duration = 6.seconds): List<UUID>?

	/**
	 * Releases all resources held by this instance.
	 *
	 * Once called, this instance is no longer usable.
	 */
	public fun dispose()


	public enum class BluetoothState {
		On,
		TurningOn,
		Off,
		TurningOff;

		public val isOn: Boolean get() = this == On
	}

	public enum class ScanMode {
		ConnectableDiscoverable,
		Connectable,
		None,
	}

	public sealed interface ConnectionResult {

		public data class ConnectionEstablished(val device: BluetoothDevice) : ConnectionResult {
			/**
			 * The connection opened by LapisBt. A manually constructed result or a data-class
			 * copy has no live connection. Retain the original result's session to use it.
			 */
			public var session: LapisBtSession? = null
				private set

			internal constructor(device: BluetoothDevice, session: LapisBtSession) : this(device) {
				this.session = session
			}
		}
		public data object BluetoothDisabled : ConnectionResult
		public data object BluetoothNotSupported : ConnectionResult
		public data object MissingPermission : ConnectionResult
		public data object CouldNotConnect : ConnectionResult
	}

	public sealed interface Event {

		/**
		 * The target remote [BluetoothDevice] associated with this event.
		 */
		public val device: BluetoothDevice


		/**
		 * Triggered when an RFCOMM connection is successfully established with a remote device.
		 *
		 * @property device The newly connected remote device model.
		 * @property connectedLocally Indicates the connection's origin. True if this client initiated the connection via
		 * `connectToDevice`, or false if it was accepted by a local server instance.
		 */
		public data class OnDeviceConnected(
			override val device: BluetoothDevice,
			val connectedLocally: Boolean,
		) : Event

		/**
		 * Triggered when an active RFCOMM connection is terminated.
		 *
		 * @property device The remote device that was disconnected.
		 * @property disconnectedLocally True only if the local user explicitly initiated the tear-down.
		 * Note that if the local user intends to disconnect but the remote peer drops the link first,
		 * this will evaluate to false.
		 */
		public data class OnDeviceDisconnected(
			override val device: BluetoothDevice,
			public val disconnectedLocally: Boolean,
		) : Event

		/**
		 * Triggered whenever a classic Bluetooth device is discovered during an active scan.
		 *
		 * @property device The discovered remote device containing its current cached snapshot state.
		 * @property rssi The Received Signal Strength Indication (RSSI) in dBm, representing signal strength.
		 */
		public data class OnDeviceScanned(
			override val device: BluetoothDevice,
			val rssi: Short,
		) : Event

		/**
		 * Triggered when the Android OS intercepts or requests a low-level bonding (pairing) handshake
		 * that requires user verification.
		 *
		 * @property device The remote device requesting authentication.
		 * @property pairingKey The passkey or PIN code (if applicable to the [pairingVariant]) to display or confirm.
		 * @property pairingVariant The visual or behavioral style of confirmation dialog requested by the OS.
		 * @property initiatedLocally True if the local device started the pairing sequence, false if responding to a remote peer.
		 */
		public data class OnPairingRequest(
			override val device: BluetoothDevice,
			val pairingKey: Int,
			val pairingVariant: PairingVariant,
			val initiatedLocally: Boolean,
		) : Event {
			public enum class PairingVariant {
				Pin,
				PasskeyConfirmation,

				// These are internal values (during testing we accidentally got the 'consent' pairing variant,
				// so this is why we're adding them just in case
				Consent,
				DisplayPasskey,
				DisplayPin,
				OobConsent,
				Pin16Digits,
			}
		}

		// This event is based on internal APIs, so this may not work as expected.
		// Use it at your own risk.
		// This event might be removed in future versions of this library.
		// NOTES:
		// - Value AuthFailed (1) was received for both pairing dialog timeout and
		// when the device which initiated the pairing canceled the process.
		// - Value RemoteDeviceDown (4) was received by a device which tried to pair with another
		// but the pairing just randomly failed, the dialog didn't even show up.
		// - Value Removed (9) was received by the remote device when it canceled the request and also
		// when a device unbonded another device.

		/**
		 * Triggered when an ongoing bonding (pairing) handshake fails or is aborted.
		 *
		 * **Warning:** This event relies on undocumented or internal Android API hooks and telemetry behavior
		 * across different API levels. Use it with caution as its payload consistency varies by vendor,
		 * and it may be deprecated or overhauled in future releases.
		 *
		 * @property device The remote device whose bonding sequence failed.
		 * @property reason The diagnosed root cause inferred from the OS broadcast flags.
		 */
		public data class OnPairingFailed(
			override val device: BluetoothDevice,

			@NotReliableBluetoothApi
			val reason: Reason,
		) : Event {
			public enum class Reason {
				AuthFailed,
				AuthRejected,
				AuthCanceled,
				RemoteDeviceDown,
				DiscoveryInProgress,
				AuthTimeout,
				RepeatedAttempts,
				RemoteAuthCanceled,
				Removed,
			}
		}

		/**
		 * Triggered when a device reports a bonded state despite no active pairing attempt.
		 *
		 * This usually indicates a Bluetooth stack bug resulting in "asymmetric pairing"
		 * (we see them as paired, but they do not see us as paired).
		 *
		 * Impact:
		 * * The device will incorrectly appear in scan results (paired devices normally don't).
		 * * Subsequent connection/pairing attempts will likely fail.
		 */
		public data class OnUnexpectedDevicePaired(
			override val device: BluetoothDevice,
		) : Event
	}

	public sealed interface ScanResult {
		public data object Success : ScanResult
		public data object BluetoothNotSupported : ScanResult
		public data object BluetoothDisabled : ScanResult
		public data object MissingBluetoothScanPermission : ScanResult
		public data object MissingLocationPermission : ScanResult
		public data object LocationDisabled : ScanResult
		public data object ScanAlreadyInProgress : ScanResult
		public data object UnknownError : ScanResult
	}

	public companion object {

		/**
		 * Creates a new instance of [LapisBt].
		 *
		 * To ensure state consistency, you should maintain a single instance of this interface
		 * throughout your application's lifecycle.
		 */
		public fun newInstance(
			context: Context,
			logger: LapisLogger = LapisLogger.Silent,
		): LapisBt {
			val appContext = context.applicationContext
			val androidHelper = AndroidHelperImpl(appContext)

			return LapisBtImpl(
				lapisAdapter = LapisBluetoothAdapterImpl(androidHelper.bluetoothAdapter),
				androidHelper = androidHelper,
				bluetoothEvents = LapisBluetoothEventsImpl(
					context = appContext,
					logger = logger,
					androidHelper = androidHelper,
				),
				logger = logger,
			)
		}

		public fun newSimulatedBluetoothEnvironment(
			seed: Long = 1L,
			context: Context? = null,
			createLogger: (deviceAddress: BluetoothDevice.Address) -> LapisLogger = { LapisLogger.console() },
			globalConfig: SimulatedBluetoothConfiguration = SimulatedBluetoothConfiguration(),
		): SimulatedBluetoothEnvironment {
			return SimulatedBluetoothEnvironment(
				context = context,
				seed = seed,
				globalConfig = globalConfig,
				createLogger = createLogger,
			)
		}

		/**
		 * Validate a String Bluetooth address, such as "00:43:A8:23:10:F0"
		 *
		 *
		 * Alphabetic characters must be uppercase to be valid.
		 *
		 * @param address Bluetooth address as string
		 * @return true if the address is valid, false otherwise
		 */
		public fun checkBluetoothAddress(address: String?): Boolean {
			return checkBluetoothAddressInternal(address)
		}
	}
}
