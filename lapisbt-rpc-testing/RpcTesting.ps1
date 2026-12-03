param([switch] $AutomaticEncryption, [switch] $ExplicitSessions)

# --- Infrastructure ---
$PowerAdbPath = $env:PowerAdbPath
Import-Module -Name $PowerAdbPath -Force

$appPackageName = 'com.elianfabian.lapisbt_rpc_testing'

# Reusing common logic
. "$PSScriptRoot/../scripts/TestFunctions.ps1"
. "$PSScriptRoot/../scripts/BluetoothBridge.ps1" `
    -PackageName $appPackageName `
    -BroadcastReceiver '.RpcTestingBroadcastReceiver' `
    -Service '.RpcTestingService'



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

Invoke-LapisHardwareTests -TestDevices @($clientDevice, $serverDevice) -ApkPath $apkPath -RunTests {
    $uuid = (New-Guid).Guid
    $peerConnected = {
        param([string] $SerialNumber, [string] $Address)
        $connected = Get-LapisState -SerialNumber $SerialNumber -Name 'get-connected-devices' | ConvertFrom-Json
        $connected -contains $Address
    }
    $rpcAttached = {
        param([string] $SerialNumber, [string] $Address)
        $attached = Get-LapisState -SerialNumber $SerialNumber -Name 'get-attached-rpc-peers' | ConvertFrom-Json
        $attached -contains $Address
    }
    $connect = {
        param([bool] $ConfigureEncryption = $false)
        Invoke-LapisAction -SerialNumber $serverDevice.SerialNumber -Action 'start-server' -Extras {
            New-AdbBundlePair -Key 'uuid' -String $uuid
            New-AdbBundlePair -Key 'address' -String $clientDevice.Address
            New-AdbBundlePair -Key 'configureAutomaticEncryption' -Boolean $ConfigureEncryption
            New-AdbBundlePair -Key 'useSessionRpc' -Boolean $ExplicitSessions.IsPresent
        }
        Wait-LapisCondition -Description 'the RPC listener' -Check {
            $result = Get-LapisState -SerialNumber $serverDevice.SerialNumber -Name 'get-last-listen-result'
            if ($result -notin @('pending', 'ConnectionEstablished')) {
                throw "RFCOMM listener ended with $result."
            }
            (Get-LapisActiveBluetoothServersUuids -SerialNumber $serverDevice.SerialNumber) -contains $uuid
        }
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'connect-device' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
            New-AdbBundlePair -Key 'uuid' -String $uuid
            New-AdbBundlePair -Key 'configureAutomaticEncryption' -Boolean $ConfigureEncryption
            New-AdbBundlePair -Key 'useSessionRpc' -Boolean $ExplicitSessions.IsPresent
        }

        Wait-LapisCondition -Description 'the RPC connection on both phones' -Check {
            $result = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-connect-result'
            if ($result -notin @('pending', 'ConnectionEstablished')) {
                throw "RFCOMM connection failed with $result."
            }
            (& $peerConnected $clientDevice.SerialNumber $serverDevice.Address) -and
                (& $peerConnected $serverDevice.SerialNumber $clientDevice.Address) -and
                (-not $ExplicitSessions -or (
                    (& $rpcAttached $clientDevice.SerialNumber $serverDevice.Address) -and
                    (& $rpcAttached $serverDevice.SerialNumber $clientDevice.Address)
                ))
        }
    }

    $waitForResult = {
        param([string] $Expected)
        Wait-LapisCondition -Description "RPC result '$Expected'" -Check {
            $actual = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-last-rpc-result'
            if ($actual -like 'Error: *') { throw $actual }
            $actual -eq $Expected
        }
    }
    $waitForHandshakes = {
        param([int] $Expected)
        Wait-LapisCondition -Description "$Expected successful RPC handshakes on each phone" -Check {
            $clientCount = Get-LapisState -SerialNumber $clientDevice.SerialNumber -Name 'get-handshake-count'
            $serverCount = Get-LapisState -SerialNumber $serverDevice.SerialNumber -Name 'get-handshake-count'
            ($clientCount -eq "$Expected") -and ($serverCount -eq "$Expected")
        }
    }

    # --- Tests ---
    Test "Connect devices" {
        & $connect $AutomaticEncryption.IsPresent
    }

    Test "RPC: Greet" {
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-greet' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
            New-AdbBundlePair -Key 'name' -String 'Lapis'
        }
        & $waitForResult 'Hello, Lapis!'
        if ($AutomaticEncryption) { & $waitForHandshakes 1 }
    }

    Test "RPC: Add" {
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-add' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
            New-AdbBundlePair -Key 'a' -Int 10
            New-AdbBundlePair -Key 'b' -Int 20
        }
        & $waitForResult '30'
    }

    Test "RPC: Counter (Flow)" {
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-counter' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        }
        & $waitForResult '[0, 1, 2, 3, 4, 5, 6, 7, 8, 9]'
    }

    Test "RPC: Process Flow (Flow as Parameter)" {
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-process-flow' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
            New-AdbBundlePair -Key 'data' -IntArray (1..30)
        }
        & $waitForResult '465'
    }

    Test "RPC: Ping (Secondary Service)" {
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-ping' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        }
        & $waitForResult 'pong'
    }


    Test "RPC calls work after disconnecting and reconnecting" {
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'disconnect-device' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
        }
        Wait-LapisCondition -Description 'both phones to release the old RPC connection' -Check {
            -not (& $peerConnected $clientDevice.SerialNumber $serverDevice.Address) -and
                -not (& $peerConnected $serverDevice.SerialNumber $clientDevice.Address) -and
                (-not $ExplicitSessions -or (
                    -not (& $rpcAttached $clientDevice.SerialNumber $serverDevice.Address) -and
                    -not (& $rpcAttached $serverDevice.SerialNumber $clientDevice.Address)
                ))
        }

        & $connect ($ExplicitSessions -and $AutomaticEncryption)
        Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'call-greet' -Extras {
            New-AdbBundlePair -Key 'address' -String $serverDevice.Address
            New-AdbBundlePair -Key 'name' -String 'reconnected peer'
        }
        & $waitForResult 'Hello, reconnected peer!'
        if ($AutomaticEncryption) { & $waitForHandshakes 2 }
    }
}
