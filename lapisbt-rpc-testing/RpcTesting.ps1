# --- Infrastructure ---
$PowerAdbPath = $env:PowerAdbPath
Import-Module -Name $PowerAdbPath -Force

$appPackageName = 'com.elianfabian.lapisbt_rpc_testing'

# Reusing common logic
. "$PSScriptRoot/../scripts/TestFunctions.ps1"
. "$PSScriptRoot/../scripts/BluetoothBridge.ps1" `
    -PackageName $appPackageName `
    -BroadcastReceiver '.RpcTestingBroadcastReceiver' `
    -Activity '.MainRpcTestingActivity'



$realDevices = @(Get-LapisPhysicalTestDevices)
if ($realDevices.Count -lt 2)
{
    throw "The RPC test requires two physical Android devices connected to ADB."
}

$device1 = New-DeviceObject $realDevices[0]
$device2 = New-DeviceObject $realDevices[1]

# The one whose API level is higher is more likely to have the command to enable bluetooth
if ($device1.ApiLevel -ge $device2.ApiLevel)
{
    $clientDevice = $device1
    $serverDevice = $device2
}
else
{
    $clientDevice = $device2
    $serverDevice = $device1
}

Write-Host "client device: $clientDevice" -ForegroundColor Green
Write-Host "server device: $serverDevice" -ForegroundColor Green
$apkPath = Build-LapisTestApk -Module 'lapisbt-rpc-testing'

foreach ($device in @($clientDevice, $serverDevice))
{
    Install-AdbPackage -SerialNumber $device.SerialNumber -Path $apkPath
    Stop-AdbPackage -SerialNumber $device.SerialNumber -PackageName $appPackageName

    Grant-AdbPermission -SerialNumber $device.SerialNumber -PackageName $appPackageName `
        -PermissionName @(
        'android.permission.ACCESS_FINE_LOCATION'
        'android.permission.BLUETOOTH_SCAN'
        'android.permission.BLUETOOTH_CONNECT'
    ) `
        -ErrorAction SilentlyContinue

    Start-AdbPackage -SerialNumber $device.SerialNumber -PackageName $appPackageName

    Ensure-BluetoothOn $device
}

$uuid = (New-Guid).Guid
$peerConnected = {
    param([string] $SerialNumber, [string] $Address)
    $connected = Get-LapisState -SerialNumber $SerialNumber -Name 'get-connected-devices' | ConvertFrom-Json
    $connected -contains $Address
}
$connect = {
    Invoke-LapisAction -SerialNumber $serverDevice.SerialNumber -Action 'start-server' -Extras {
        New-AdbBundlePair -Key 'uuid' -String $uuid
    }
    Wait-LapisCondition -Description 'the RPC listener' -Check {
        (Get-LapisActiveBluetoothServersUuids -SerialNumber $serverDevice.SerialNumber) -contains $uuid
    }
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'connect-device' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        New-AdbBundlePair -Key 'uuid' -String $uuid
    }

    Wait-LapisCondition -Description 'the RPC connection on both phones' -Check {
        (& $peerConnected $clientDevice.SerialNumber $serverDevice.Address) -and
            (& $peerConnected $serverDevice.SerialNumber $clientDevice.Address)
    }
}

# --- Tests ---
Test "Connect devices" {
    & $connect
}

Test "RPC: Greet" {
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-greet' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        New-AdbBundlePair -Key 'name' -String 'Lapis'
    }
    Start-Sleep -Seconds 2
    $result = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-rpc-result'
    Assert-That $result -IsEqualTo 'Hello, Lapis!'
}

Test "RPC: Add" {
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-add' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        New-AdbBundlePair -Key 'a' -Int 10
        New-AdbBundlePair -Key 'b' -Int 20
    }
    Start-Sleep -Seconds 2
    $result = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-rpc-result'
    Assert-That $result -IsEqualTo '30'
}

Test "RPC: Counter (Flow)" {
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-counter' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
    }
    Start-Sleep -Seconds 5
    $result = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-rpc-result'
    Assert-That $result -IsEqualTo '[0, 1, 2, 3, 4, 5, 6, 7, 8, 9]'
}

Test "RPC: Process Flow (Flow as Parameter)" {
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-process-flow' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        New-AdbBundlePair -Key 'data' -IntArray (1..30)
    }
    Start-Sleep -Seconds 5
    $result = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-rpc-result'
    Assert-That $result -IsEqualTo '465'
}

Test "RPC: Ping (Secondary Service)" {
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-ping' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
    }
    Start-Sleep -Seconds 2
    $result = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-rpc-result'
    Assert-That $result -IsEqualTo 'pong'
}


Test "RPC calls work after disconnecting and reconnecting" {
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'disconnect-device' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
    }
    Wait-LapisCondition -Description 'both phones to release the old RPC connection' -Check {
        -not (& $peerConnected $clientDevice.SerialNumber $serverDevice.Address) -and
            -not (& $peerConnected $serverDevice.SerialNumber $clientDevice.Address)
    }

    & $connect
    Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-greet' -Extras {
        New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        New-AdbBundlePair -Key 'name' -String 'reconnected peer'
    }
    Wait-LapisCondition -Description 'the greeting on the new RPC connection' -Check {
        (Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-rpc-result') -eq 'Hello, reconnected peer!'
    }
}

Read-Host "Press enter to exit..."
