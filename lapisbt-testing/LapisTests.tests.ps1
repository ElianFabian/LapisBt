param([string[]] $SkipDiscoveryOn)

# --- Infrastructure ---
$PowerAdbPath = $env:PowerAdbPath
Import-Module -Name $PowerAdbPath -Force

$appPackageName = 'com.elianfabian.bluetooth_testing'

# Reusing common logic
. "$PSScriptRoot/../scripts/TestFunctions.ps1"
. "$PSScriptRoot/../scripts/BluetoothBridge.ps1" `
    -PackageName $appPackageName `
    -BroadcastReceiver '.TestingBroadcastReceiver' `
    -Service '.BluetoothTestingService'

$realDevices = @(Get-LapisPhysicalTestDevices)
if ($realDevices.Count -lt 2)
{
    throw "The core Bluetooth test requires two physical Android devices connected to ADB."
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

$apkPath = Build-LapisTestApk -Module 'lapisbt-testing'

$testPhones = @($clientDevice, $serverDevice)
$scanPhones = @($testPhones | Where-Object { $_.SerialNumber -notin $SkipDiscoveryOn })
if ($scanPhones.Count -lt $testPhones.Count) {
    Write-Host "Skipping discovery on: $($SkipDiscoveryOn -join ', ')" -ForegroundColor Yellow
}

Invoke-LapisHardwareTests -TestDevices $testPhones -ApkPath $apkPath -DiscoverySerials $scanPhones.SerialNumber -RunTests {
    Write-Host "STARTING TESTS" -ForegroundColor Green
    Write-Host
    Write-Host
    Write-Host


    Test "bluetooth state should be on" {
        $clientBluetoothState = Get-LapisBluetoothState -SerialNumber $clientDevice.SerialNumber
        Assert-That $clientBluetoothState -IsEqualTo 'ON'

        $serverBluetoothState = Get-LapisBluetoothState -SerialNumber $serverDevice.SerialNumber
        Assert-That $serverBluetoothState -IsEqualTo 'ON'
    }

    Test "devices should be unpaired" {
        Invoke-LapisDeviceUnpairing -SerialNumber $clientDevice.SerialNumber -Address $serverDevice.Address
        Invoke-LapisDeviceUnpairing -SerialNumber $serverDevice.SerialNumber -Address $clientDevice.Address

        $clientPairedDevices = Get-LapisPairedDevices -SerialNumber $clientDevice.SerialNumber | Select-Object -ExpandProperty Address
        $serverPairedDevices = Get-LapisPairedDevices -SerialNumber $serverDevice.SerialNumber | Select-Object -ExpandProperty Address

        Assert-That $clientPairedDevices -NotContain $serverDevice.Address
        Assert-That $serverPairedDevices -NotContain $clientDevice.Address
    }

    Test "scannedDevices should be empty by now" {
        $clientScannedDevices = Get-LapisScannedDevices -SerialNumber $clientDevice.SerialNumber
        $serverScannedDevices = Get-LapisScannedDevices -SerialNumber $serverDevice.SerialNumber

        Assert-That $clientScannedDevices -IsEmpty
        Assert-That $serverScannedDevices -IsEmpty
    }

    if ($scanPhones.Count -gt 0) {
        Test "startScan sets isScanning to true" {
            foreach ($phone in $scanPhones) {
                Start-LapisScan -SerialNumber $phone.SerialNumber
                Wait-LapisCondition -Description "discovery to start on $($phone.Name)" -Check {
                    Get-LapisIsScanning -SerialNumber $phone.SerialNumber
                }
            }
        }

        Test "scannedDevices should not be empty" {
            foreach ($phone in $scanPhones) {
                Wait-LapisCondition -Description "$($phone.Name) to report discovered devices" -Check {
                    @(Get-LapisScannedDevices -SerialNumber $phone.SerialNumber).Count -gt 0
                }
            }
        }

        Test "stopScan sets isScanning to false" {
            foreach ($phone in $scanPhones) {
                Stop-LapisScan -SerialNumber $phone.SerialNumber
                Wait-LapisCondition -Description "discovery to stop on $($phone.Name)" -Check {
                    -not (Get-LapisIsScanning -SerialNumber $phone.SerialNumber)
                }
            }
        }
    }

    Test "activeBluetoothServersUuids should be empty by now" {
        $clientUuids = Get-LapisActiveBluetoothServersUuids -SerialNumber $clientDevice.SerialNumber
        Assert-That $clientUuids -IsEmpty

        $serverUuids = Get-LapisActiveBluetoothServersUuids -SerialNumber $serverDevice.SerialNumber
        Assert-That $serverUuids -IsEmpty
    }

    Test "activeBluetoothServersUuids should have count 1 after calling startServer" {
        $uuid = (New-Guid).Guid
        Start-LapisServer -SerialNumber $clientDevice.SerialNumber -Uuid $uuid
        Start-LapisServer -SerialNumber $serverDevice.SerialNumber -Uuid $uuid

        Wait-LapisCondition -Description 'both phones to publish the one RFCOMM listener' -Check {
            $clientUuids = @(Get-LapisActiveBluetoothServersUuids -SerialNumber $clientDevice.SerialNumber)
            $serverUuids = @(Get-LapisActiveBluetoothServersUuids -SerialNumber $serverDevice.SerialNumber)
            $clientUuids.Count -eq 1 -and $serverUuids.Count -eq 1 -and
                $clientUuids[0] -eq $uuid -and $serverUuids[0] -eq $uuid
        }
    }

    Test "activeBluetoothServersUuids should be empty after calling stopServer" {
        $clientUuid = Get-LapisActiveBluetoothServersUuids -SerialNumber $clientDevice.SerialNumber
        $serverUuid = Get-LapisActiveBluetoothServersUuids -SerialNumber $serverDevice.SerialNumber

        Assert-That $clientUuid -IsEqualTo $serverUuid
        $uuid = $clientUuid

        Stop-LapisServer -SerialNumber $clientDevice.SerialNumber -Uuid $uuid
        Stop-LapisServer -SerialNumber $serverDevice.SerialNumber -Uuid $uuid

        Wait-LapisCondition -Description 'both phones to remove their RFCOMM listener' -Check {
            @(Get-LapisActiveBluetoothServersUuids -SerialNumber $clientDevice.SerialNumber).Count -eq 0 -and
                @(Get-LapisActiveBluetoothServersUuids -SerialNumber $serverDevice.SerialNumber).Count -eq 0
        }
    }

    $waitForPeerState = {
        param([bool] $Connected)
        $description = if ($Connected) { 'both phones to connect over RFCOMM' } else { 'both phones to release the RFCOMM connection' }
        Wait-LapisCondition -Description $description -Check {
            $clientPeers = Get-LapisConnectedDevices -SerialNumber $clientDevice.SerialNumber
            $serverPeers = Get-LapisConnectedDevices -SerialNumber $serverDevice.SerialNumber
            if ($Connected) {
                $clientPeers = $clientPeers | Where-Object { $_.connectionState -eq 'Connected' }
                $serverPeers = $serverPeers | Where-Object { $_.connectionState -eq 'Connected' }
            }
            (($clientPeers.Address -contains $serverDevice.Address) -eq $Connected) -and
            (($serverPeers.Address -contains $clientDevice.Address) -eq $Connected)
        }
    }

    $connectWithoutPairing = {
        param([string] $ServiceUuid)
        Start-LapisServerWithoutPairing -SerialNumber $serverDevice.SerialNumber -Uuid $ServiceUuid
        Wait-LapisCondition -Description 'the RFCOMM listener' -Check {
            (Get-LapisActiveBluetoothServersUuids -SerialNumber $serverDevice.SerialNumber) -contains $ServiceUuid
        }
        Connect-LapisDeviceWithoutPairing -SerialNumber $clientDevice.SerialNumber -Address $serverDevice.Address -Uuid $ServiceUuid
        & $waitForPeerState $true
    }

    Test "startServerWithoutPairing and connectToDeviceWithoutPairing should work" {
        & $connectWithoutPairing (New-Guid).Guid
    }

    Test "both devices can send and receive mirrored data" {
        $random = [System.Random]::new(1)
        $length = 100

        $byteArrayA = 1..$length | ForEach-Object {
            $value = $random.Next()
            [sbyte](($value % 256 + 128) % 256 - 128)
        }

        $byteArrayB = 1..$length | ForEach-Object {
            $value = $random.Next()
            [sbyte](($value % 256 + 128) % 256 - 128)
        }

        Send-LapisData -SerialNumber $clientDevice.SerialNumber -Address $serverDevice.Address -ByteArray $byteArrayA
        $receivedOnServer = Receive-LapisData -SerialNumber $serverDevice.SerialNumber -Address $clientDevice.Address -BytesLength $length
        Assert-That $receivedOnServer -IsEqualTo $byteArrayA

        Send-LapisData -SerialNumber $serverDevice.SerialNumber -Address $clientDevice.Address -ByteArray $byteArrayB
        $receivedOnClient = Receive-LapisData -SerialNumber $clientDevice.SerialNumber -Address $serverDevice.Address -BytesLength $length
        Assert-That $receivedOnClient -IsEqualTo $byteArrayB
    }

    Test "disconnecting a device should make it disappear from connectedDevices" {
        Disconnect-LapisDevice -SerialNumber $clientDevice.SerialNumber -Address $serverDevice.Address
        & $waitForPeerState $false

        $clientConnectedDevices = Get-LapisConnectedDevices -SerialNumber $clientDevice.SerialNumber | Select-Object -ExpandProperty Address
        $serverConnectedDevices = Get-LapisConnectedDevices -SerialNumber $serverDevice.SerialNumber | Select-Object -ExpandProperty Address

        Assert-That $clientConnectedDevices -NotContain $serverDevice.Address
        Assert-That $serverConnectedDevices -NotContain $clientDevice.Address
    }



    if ($clientDevice.ApiLevel -ge 33)
    {
        Test "turning Bluetooth off closes a blocked read and allows reconnecting" {
            $uuid = (New-Guid).Guid
            $startRead = {
                param([string] $OperationId)
                Invoke-LapisAction -SerialNumber $clientDevice.SerialNumber -Action 'read-byte' -Extras {
                    New-AdbBundlePair -Key 'address' -String $serverDevice.Address
                    New-AdbBundlePair -Key 'operationId' -String $OperationId
                }
            }
            $waitForReadLog = {
                param([string] $Message)
                Wait-LapisCondition -Description $Message -Check {
                    [bool](Get-AdbLogcat -SerialNumber $clientDevice.SerialNumber -FilteredTag 'BluetoothTestingService' `
                        -ExitAfterDump -Pattern $Message | Select-String -SimpleMatch $Message)
                }
            }
            & $connectWithoutPairing $uuid
            $operationId = (New-Guid).Guid
            & $startRead $operationId
            & $waitForReadLog "Read $operationId started"
            try
            {
                Disable-AdbBluetooth -SerialNumber $clientDevice.SerialNumber
                & $waitForReadLog "Read $operationId finished: closed"
                & $waitForPeerState $false
            }
            finally
            {
                Enable-AdbBluetooth -SerialNumber $clientDevice.SerialNumber
                Wait-LapisCondition -Description 'Bluetooth to turn back on' -Check {
                    (Get-LapisBluetoothState -SerialNumber $clientDevice.SerialNumber) -eq 'ON'
                }
            }
            & $connectWithoutPairing $uuid
            $operationId = (New-Guid).Guid
            & $startRead $operationId
            & $waitForReadLog "Read $operationId started"
            Send-LapisData -SerialNumber $serverDevice.SerialNumber -Address $clientDevice.Address -ByteArray @(42)
            & $waitForReadLog "Read $operationId finished: received 42"
            Disconnect-LapisDevice -SerialNumber $clientDevice.SerialNumber -Address $serverDevice.Address
        }
    }
    else
    {
        Write-Host "The automatic radio-off test requires an Android 13 or newer client." -ForegroundColor Yellow
    }
}
