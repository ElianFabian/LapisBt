param (
    [Parameter(Mandatory)]
    [string] $PackageName,

    [Parameter(Mandatory)]
    [string] $BroadcastReceiver,

    [Parameter(Mandatory)]
    [string] $Service
)

# For now we'll add the checks here
if (-not (Get-Command 'adb' -ErrorAction SilentlyContinue))
{
    throw "Could not find adb."
}
if (-not (Test-Path "$PSScriptRoot/../gradlew"))
{
    throw "Could not find gradlew."
}


function Get-LapisState
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Name,

        [scriptblock] $Extras = $null
    )

    $intent = New-AdbIntent -PackageName $PackageName -ComponentClassName $BroadcastReceiver -Action $Name -Extras $Extras
    return (Send-AdbBroadcast -SerialNumber $SerialNumber -Intent $intent).Data
}

function Invoke-LapisAction
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Action,

        [scriptblock] $Extras = $null
    )

    $intent = New-AdbIntent -PackageName $PackageName -ComponentClassName $Service -Action $Action -Extras $Extras
    Start-AdbForegroundService -SerialNumber $SerialNumber -Intent $intent
}

function Invoke-LapisHardwareTests
{
    param([object[]] $TestDevices, [string] $ApkPath, [string[]] $DiscoverySerials, [scriptblock] $RunTests)

    $preparedDevices = @()
    try
    {
        foreach ($device in $TestDevices)
        {
            Write-Host "Installing the test APK on $($device.Name)"
            & adb -s $device.SerialNumber install -r $ApkPath | Out-Host
            if ($LASTEXITCODE -ne 0) { throw "Could not install the test APK on $($device.Name)." }
            $preparedDevices += $device
            Stop-AdbPackage -SerialNumber $device.SerialNumber -PackageName $PackageName
            $requiresDiscovery = $device.SerialNumber -in $DiscoverySerials
            $permissions = if ($device.ApiLevel -ge 31) {
                @('android.permission.BLUETOOTH_SCAN', 'android.permission.BLUETOOTH_CONNECT')
            } elseif ($RequiresDiscovery) {
                @('android.permission.ACCESS_FINE_LOCATION')
            }
            if ($permissions)
            {
                Grant-AdbPermission -SerialNumber $device.SerialNumber -PackageName $PackageName -PermissionName $permissions
            }
            if ($RequiresDiscovery -and $device.ApiLevel -in 29, 30)
            {
                Grant-AdbPermission -SerialNumber $device.SerialNumber -PackageName $PackageName `
                    -PermissionName 'android.permission.ACCESS_BACKGROUND_LOCATION'
            }
            if ($device.ApiLevel -ge 33)
            {
                Grant-AdbPermission -SerialNumber $device.SerialNumber -PackageName $PackageName `
                    -PermissionName 'android.permission.POST_NOTIFICATIONS'
            }
            Ensure-BluetoothOn $device
        }
        & $RunTests
    }
    finally
    {
        foreach ($device in $preparedDevices)
        {
            try
            {
                Stop-AdbPackage -SerialNumber $device.SerialNumber -PackageName $PackageName -ErrorAction Stop
            }
            catch
            {
                Write-Warning "Could not stop the test app on $($device.Name): $_"
            }
        }
    }
}

function Test
{
    param([string] $Name, [scriptblock] $Block)

    Write-Host "START TEST: $Name" -ForegroundColor Cyan
    foreach ($device in $TestDevices)
    {
        $role = if ($device.SerialNumber -eq $clientDevice.SerialNumber) { 'Client' } else { 'Server' }
        Invoke-LapisAction -SerialNumber $device.SerialNumber -Action 'test-status' -Extras {
            New-AdbBundlePair -Key 'status' -String "$role - $Name"
        } | Out-Null
    }
    & $Block
    Write-Host "PASS: $Name" -ForegroundColor Cyan
}

function Get-LapisBluetoothState
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    return Get-LapisState -SerialNumber $SerialNumber -Name 'get-state'
}

function Get-LapisIsScanning
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    return [bool]::Parse((Get-LapisState -SerialNumber $SerialNumber -Name 'get-isScanning'))
}

function Get-LapisScanMode
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    return [bool]::Parse((Get-LapisState -SerialNumber $SerialNumber -Name 'get-scanMode'))
}

function Get-LapisActiveBluetoothServersUuids
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    return Get-LapisState -SerialNumber $SerialNumber -Name 'get-activeBluetoothServersUuids' | ConvertFrom-Json
}

function Get-LapisScannedDevices
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    return Get-LapisState -SerialNumber $SerialNumber -Name 'get-scannedDevices' | ConvertFrom-Json
}

function Get-LapisPairedDevices
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    return Get-LapisState -SerialNumber $SerialNumber -Name 'get-pairedDevices' | ConvertFrom-Json
}

function Get-LapisConnectedDevices
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    return Get-LapisState -SerialNumber $SerialNumber -Name 'get-connectedDevices' | ConvertFrom-Json
}

function Start-LapisScan
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'start-scan'
}

function Stop-LapisScan
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'stop-scan'
}

function Start-LapisServer
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Uuid
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'start-server' -Extras {
        New-AdbBundlePair -Key 'uuid' -String $Uuid
    }
}

function Start-LapisServerWithoutPairing
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Uuid
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'start-serverWithoutPairing' -Extras {
        New-AdbBundlePair -Key 'uuid' -String $Uuid
    }
}

function Stop-LapisServer
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Uuid
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'stop-server' -Extras {
        New-AdbBundlePair -Key 'uuid' -String $Uuid
    }
}

function Connect-LapisDevice
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address,

        [Parameter(Mandatory)]
        [string] $Uuid
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'connectTo-device' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
        New-AdbBundlePair -Key 'uuid' -String $Uuid
    }
}

function Connect-LapisDeviceWithoutPairing
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address,

        [Parameter(Mandatory)]
        [string] $Uuid
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'connectTo-deviceWithoutPairing' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
        New-AdbBundlePair -Key 'uuid' -String $Uuid
    }
}

function Disconnect-LapisDevice
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'disconnectFrom-device' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
    }
}

function Invoke-LapisCancellingConnectionAttempt
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'cancel-connectionAttempt' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
    }
}

function Invoke-LapisDevicePairing
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'pair-device' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
    }
}

function Invoke-LapisDeviceUnpairing
{
    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'unpair-device' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
    }
}

function Send-LapisData
{

    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address,

        [Parameter(Mandatory)]
        [sbyte[]] $ByteArray
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'send-data' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
        New-AdbBundlePair -Key 'bytes' -IntArray $ByteArray
    }
}

function Receive-LapisData
{

    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address,

        [Parameter(Mandatory)]
        [int] $BytesLength
    )

    $operationId = (New-Guid).Guid
    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'receive-data' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
        New-AdbBundlePair -Key 'bytesLength' -Int $BytesLength
        New-AdbBundlePair -Key 'operationId' -String $operationId
    } | Out-Null
    $snapshot = @{ Data = $null }
    Wait-LapisCondition -Description "$BytesLength bytes from $Address" -Check {
        $snapshot.Data = Get-LapisState -SerialNumber $SerialNumber -Name 'get-read-result' -Extras {
            New-AdbBundlePair -Key 'operationId' -String $operationId
        }
        $snapshot.Data -ne 'pending'
    }
    if ($snapshot.Data -eq 'closed') { throw "The stream closed before receiving $BytesLength bytes." }
    $snapshot.Data | ConvertFrom-Json
}

function Set-LapisBluetoothName
{

    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Name
    )

    Invoke-LapisAction -SerialNumber $SerialNumber -Action 'set-bluetoothName' -Extras {
        New-AdbBundlePair -Key 'name' -String $Name
    }
}

function Get-LapisBluetoothName
{

    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber,

        [Parameter(Mandatory)]
        [string] $Address
    )

    Get-LapisState -SerialNumber $SerialNumber -Action 'get-bluetoothName'
}

function Get-LapisRemoteDevice
{

    param (
        [Parameter(Mandatory)]
        [string] $SerialNumber
    )

    Get-LapisState -SerialNumber $SerialNumber -Action 'get-remoteDevice' -Extras {
        New-AdbBundlePair -Key 'address' -String $Address
    } | ConvertFrom-Json
}
