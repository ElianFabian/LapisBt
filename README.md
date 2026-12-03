[![](https://jitpack.io/v/ElianFabian/LapisBt.svg)](https://jitpack.io/#ElianFabian/LapisBt)

# LapisBt: Bluetooth Classic & RPC for Android

LapisBt is a high-level, "sanitized" abstraction for Bluetooth Classic on Android. It acts as a synchronization layer that internally validates connection health and bonding states to ensure that the provided states and event streams represent actual hardware reality, not just the stack's reported (and often inconsistent) state.

On top of this robust foundation, LapisBt provides a type-safe Remote Procedure Call (RPC) layer that allows for high-level communication between devices using standard Kotlin interfaces, abstracting away the complexities of byte buffers and manual serialization.

## Production Status

> [!WARNING]
> **Early Development Stage:** This library is currently in its early stages of development. While it aims to provide a more reliable Bluetooth experience, it may still contain bugs or undergo breaking API changes. It is **not yet recommended for critical production environments**. Feedback and contributions are highly welcome!

## Modules

- **`lapisbt`**: The core Bluetooth Classic synchronization layer.
- **`lapisbt-rpc`**: The type-safe RPC layer built on top of `lapisbt`.
- **`lapisbt-logger`**: Simple logging abstraction used throughout the library.

## Installation

The published `lapisbt`, `lapisbt-rpc`, and `lapisbt-logger` artifacts target Kotlin 2.0.

Add JitPack to the dependency repositories in your root `settings.gradle.kts`.

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

Add the dependencies in your module's `build.gradle.kts`:

```kotlin
dependencies {
    // Core Bluetooth synchronization layer
    implementation("com.github.elianfabian.LapisBt:lapisbt:$version")
    
    // Type-safe RPC layer (includes lapisbt)
    implementation("com.github.elianfabian.LapisBt:lapisbt-rpc:$version")
}
```

## Core Concepts

### `LapisBt`

Standard Android Bluetooth APIs often emit inconsistent states or unreliable lifecycle broadcasts. `LapisBt` solves this by:
- **Validating Connection Health:** Ensures that "connected" actually means the hardware is ready.
- **Bonding Synchronization:** Handles the edge cases of pairing and unpairing to keep the local state in sync with the remote device.
- **Flow-based APIs:** Provides `StateFlow` for state, scanned devices, and connected devices, and `SharedFlow` for real-time events.

### `LapisBtRpc`

The RPC layer allows you to define a Kotlin interface and call its methods on a remote device as if they were local.
- **Type-Safety:** No more manual byte manipulation.
- **Flow Support:** Supports `Flow<T>` for data streaming (both as return types and parameters).
- **Annotations:** Use `@LapisRpc`, `@LapisMethod`, and `@LapisParam` to define your contract.
- **Encryption:** Built-in support for AES-GCM and automatic key exchange (ECDH).

## Usage

### 1. Core Bluetooth Usage (`LapisBt`)

#### Availability and permissions

On Android 12 or newer, request Nearby devices access before scanning or making an RFCOMM connection. Request `BLUETOOTH_SCAN` for discovery and `BLUETOOTH_CONNECT` to connect or listen. On older Android versions, scanning may require location permission and enabled location services. [Android Bluetooth permissions](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)

| Condition | LapisBt behavior |
| --- | --- |
| Required permission is missing | `startScan()` returns a permission-specific `ScanResult`. Connecting or listening without Connect permission returns `ConnectionResult.MissingPermission`. Retry after the grant using the same instance. |
| Permission is revoked during a scan or socket operation | The library handles the permission failure. Scan revocation clears scan state, and a denied connect or accept returns `ConnectionResult.MissingPermission`. |
| Bluetooth is off and the required permissions are granted | Scan and connection attempts return `BluetoothDisabled`. |
| The device has no Bluetooth Classic adapter | `isBluetoothClassicSupported` is false, and scan and connection attempts return `BluetoothNotSupported`. |

#### Initialization and State Observation

Run the observers in a scope owned by your screen or service, such as `viewModelScope` in a ViewModel. The examples use `scope` for that scope.

```kotlin
val lapisBt = LapisBt.newInstance(context)

// Observe Bluetooth state (On, Off, etc.)
scope.launch {
    lapisBt.state.collect { state ->
        println("Bluetooth state: $state")
    }
}

// Observe events like connections, disconnections, and scans
scope.launch {
    lapisBt.events.collect { event ->
        when (event) {
            is LapisBt.Event.OnDeviceConnected -> println("Connected to: ${event.device.name}")
            is LapisBt.Event.OnDeviceDisconnected -> println("Disconnected from: ${event.device.name}")
            else -> Unit
        }
    }
}
```

#### Scanning and Connecting
```kotlin
val scanObserver = scope.launch {
    lapisBt.scannedDevices.collect { devices ->
        devices.forEach { scanned ->
            println("Found device: ${scanned.device.name} (${scanned.rssi} dBm)")
        }
    }
}
lapisBt.startScan()

// Run this block when the user selects deviceAddress from the scan results.
// The remote device must be listening with the same serviceUuid.
scope.launch {
    lapisBt.stopScan()
    scanObserver.cancel()
    val result = lapisBt.connectToDevice(deviceAddress, serviceUuid)
    if (result is LapisBt.ConnectionResult.ConnectionEstablished) {
        println("Successfully connected!")
    }
}
```

#### Sending and Receiving Data

Use these calls from a coroutine after connecting.

```kotlin
// Send data to a connected device
lapisBt.sendData(deviceAddress) { outputStream ->
    outputStream.write("Hello Lapis!".encodeToByteArray())
}

// Receive data from a connected device
lapisBt.receiveData(deviceAddress) { inputStream ->
    val buffer = ByteArray(1024)
    val bytesRead = inputStream.read(buffer)
    if (bytesRead > 0) {
        val message = String(buffer, 0, bytesRead)
        println("Received: $message")
    }
}
```

### 2. RPC Usage (`LapisBtRpc`)

#### 1. Define your RPC Interface

```kotlin
@LapisRpc("MyService")
interface MyService {

    @LapisMethod("greet")
    suspend fun greet(
      @LapisParam("name")
      name: String
    ): String

    @LapisMethod("sensorData")
    fun sensorData(): Flow<Float>
}
```

#### 2. Implement and Register the Server

```kotlin
import com.elianfabian.lapisbt_rpc.registerServer

class MyServiceServer : MyService {

    override suspend fun greet(name: String) = "Hello, $name!"
    
    override fun sensorData(): Flow<Float> = flow {
        // Emit sensor readings...
    }
}

// In your ViewModel/Service:
val lapisBt = LapisBt.newInstance(context)
val rpc = LapisBtRpc.newInstance()
rpc.registerServer<MyService>(MyServiceServer())

scope.launch {
    val result = lapisBt.startBluetoothServer("MyService", serviceUuid)
    if (result is LapisBt.ConnectionResult.ConnectionEstablished) {
        result.session?.let { session -> rpc.attach(session) }
    }
}
```

#### 3. Call from the Client

```kotlin
import com.elianfabian.lapisbt_rpc.getClient

val rpc = LapisBtRpc.newInstance()

scope.launch {
    val result = lapisBt.connectToDevice(remoteDeviceAddress, serviceUuid)
    if (result is LapisBt.ConnectionResult.ConnectionEstablished) {
        val session = checkNotNull(result.session)
        val service = rpc.attach(session).getClient<MyService>()
        val greeting = service.greet("Lapis")
        println(greeting)
        service.sensorData().collect { value ->
            println("Received: $value")
        }
    }
}
```

Each endpoint attaches its own session. Observe `rpc.connections` to find live RPC connections by Bluetooth address. After reconnecting, attach the new session and obtain fresh client proxies from it. Use `getClientByName` to look up a client proxy already created on that connection.

Use `rpc.registerServer<T>()` to expose a local implementation to current and future attached peers. Use `connection.registerServer<T>()` to expose it to one peer and override a common implementation for that service on that connection. Both methods return a registration handle. Calling `close()` on that handle unregisters the implementation.

`connection.getServerByName(name)` reads a local implementation available to that peer. `connection.awaitServerByName(name)` waits for it to be registered or for the connection to close. Incoming requests have a separate registration timeout, configured through `LapisBtRpcConfig.serverServiceRegistrationTimeout`.

RPC calls that transmit null arguments, return values, or flow elements require the null-aware protocol on both endpoints. Upgrade both endpoints before sending null values.

`LapisBtRpc.newInstance(lapisBt)` starts RPC automatically for applications using the address-based API.

## Advanced Features

- **Simulated Environment:** Test your Bluetooth logic using `LapisBt.newSimulatedBluetoothEnvironment()`.
- **Custom Serialization:** Implement `LapisSerializationStrategy` to support custom types or formats like JSON/Protobuf. Override `serializerForType` to distinguish declared types such as `List<String>` and `List<Int>`. Explicit `null` values require updated peers. Non-null values keep the existing packet format.
- **Streaming:** Return flows have a bounded receiver buffer. If a collector falls behind, its flow fails with an error and other calls remain usable.
- **Call timeouts:** For explicit connections, `LapisBtRpc.newInstance(callTimeout = 10.seconds)` limits a suspending call or the time waiting for the next flow value.
- **Encryption:**
  ```kotlin
  val connection = rpc.attach(session, encryption = LapisEncryption.automatic())
  ```
  For a manual key exchange over RPC, attach without encryption, exchange keys, then use `connection.setEncryption(...)` on both endpoints. Automatic, address-based instances also support `rpc.setEncryption(address, ...)` and reuse that configuration when the device reconnects.

## Testing

Run the unit suites with `./gradlew :lapisbt:testDebugUnitTest :lapisbt-rpc:testDebugUnitTest`.

On Windows, connect two physical Android phones to ADB and set `PowerAdbPath` to your local PowerAdb module. Use test phones that can be unpaired and reconnected during the run.

The harnesses run in the background and show a silent, low-priority notification with the current test and the phone's role. The notification disappears when the harness finishes. Turn on Bluetooth beforehand on phones that require a manual toggle. Discovery on Android 11 and older requires Location to be enabled. The core harness grants background location to its test app on Android 10 and 11. [Android Bluetooth permissions](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)

- [Core harness](lapisbt-testing/LapisTests.tests.ps1) checks scanning, connection and byte transfer. With an Android 13 or newer client, it also turns that phone's Bluetooth off during a read, turns it back on, and verifies byte transfer after reconnecting.
- [RPC harness](lapisbt-rpc-testing/RpcTesting.ps1) checks unary calls, flow parameters and return values, and a new call after reconnecting. Pass `-ExplicitSessions` to exercise `attach` on both phones and verify that each RPC connection disappears after disconnecting. Add `-AutomaticEncryption` to verify a fresh handshake on each connection. In address-based mode the harness retains the encryption policy across reconnects.

If a phone's Android build ends discovery while the test app is in the background, run the core harness with `-SkipDiscoveryOn <adb-serial>` to skip discovery on that phone and keep it in the two-phone connection and I/O tests.

## License

This project is licensed under the MIT License - see the [LICENSE](LICENSE) file for details.
