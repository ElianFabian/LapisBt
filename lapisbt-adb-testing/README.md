# LapisBt over ADB

This test opens one insecure RFCOMM service through LapisBt in two Android processes. A connects to B and both exchange text. B closes the first session, A observes EOF and connects again, and the two peers exchange a second set of messages. B also stops a listener while it is waiting for a connection.

The test then attaches RPC to two successive sessions. A exchanges text and null values with B on both connections, and both peers verify that disconnecting removes the old RPC connection.

Use the [AdbPeerLink 0.3.0 host runner](https://github.com/ElianFabian/AdbPeerLink/tree/0.3.0).
Build the test APK from the LapisBt root and install it in
the personal profile on the chosen devices. Replace the example serials with the values from
`adb devices`.

To include the module in Android Studio, set the Gradle property `lapisbtAdb=true` and sync
the project. Set `adbPeerLinkCheckout=../AdbPeerLink` to build against local sources.

```powershell
.\gradlew.bat :lapisbt-adb-testing:assembleDebug "-PlapisbtAdb=true"
$apk = "lapisbt-adb-testing/build/outputs/apk/debug/lapisbt-adb-testing-debug.apk"
$a = "emulator-5564"
$b = "PHONE_SERIAL"
adb -s $a install --user 0 -g -r $apk
adb -s $b install --user 0 -g -r $apk
```

From the AdbPeerLink checkout, run the test with the same two serials. The runner sets up and removes the ADB tunnels. The test service uses a silent, low-priority notification.

```powershell
.\gradlew.bat adbTest "-PadbSerialA=$a" "-PadbSerialB=$b" "-PadbTestComponent=com.elianfabian.lapisbt.adb.testing/.AdbBluetoothTestService"
```

Each device advertises a simulated Bluetooth address computed from its app-scoped Android ID.
If the Android ID is unavailable, the service uses a UUID saved in the app's private preferences.
The advertised name is the device's Bluetooth name when available, or its Android model label.
AVDs can share a display name. If cloned AVDs also share an Android ID, connections to their
ambiguous address fail instead of selecting a peer arbitrarily.
The test calls the [optional ADB factory](../lapisbt-adb/README.md), verifies discovery through
LapisBt, and exercises one service UUID through the public connection API.
