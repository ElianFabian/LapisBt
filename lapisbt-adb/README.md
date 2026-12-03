# Simulated LapisBt over ADB

The optional `lapisbt-adb` module supplies a LapisBt instance for Android devices connected
to the same AdbPeerLink host. Set `lapisbtAdb=true` as a Gradle property to include the module.
It resolves AdbPeerLink 0.3.0 from JitPack. For local AdbPeerLink development, set
`adbPeerLinkCheckout` to substitute a checkout.

Add it to the app variant used for development:

```kotlin
implementation(project(":lapisbt-adb"))
```

Create one instance in the app's dependency setup:

```kotlin
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.adb.newSimulatedInstanceOverAdb

val lapisBt = LapisBt.newSimulatedInstanceOverAdb(applicationContext, applicationScope)
```

Start AdbPeerLink's `adbWatch` task for the installed app activity. The instance can start
scanning before the host arrives. Registered peers appear in `scannedDevices`; connect and
listen become available when the host joins. Use the existing insecure RFCOMM methods and
the same service UUID on both devices. Each device can have one pending listener.
Call `dispose()` or cancel the supplied scope to release the instance.

To try the same path in the LapisBt sample, build `:app:assembleDebug -PlapisbtAdbSample=true`
and install the APK in the personal profile on the chosen devices. Run the following in
the AdbPeerLink checkout:

```powershell
.\gradlew.bat adbWatch "-PadbAppActivity=com.elianfabian.lapisbt.app.adbsample/com.elianfabian.lapisbt.app.MainActivity"
```

Open **Manual Bluetooth Communication** on both devices. Scan on one, start the server on
the other, and connect from the scanned device list. The default sample build uses Android
Bluetooth. The ADB option applies to the manual screen.
