<#
.SYNOPSIS
    Prepares a USB drive for the coorlay root installer on a Geely Coolray head unit.

.EXAMPLE
    .\Prepare-UsbStick.ps1 -Drive E:
    Copies the installer and the newest coorlay-*.apk from Release to drive E:.

.EXAMPLE
    .\Prepare-UsbStick.ps1 -Drive E: -Apk ..\..\coorlay-1.0.0.apk

.EXAMPLE
    .\Prepare-UsbStick.ps1 -Drive E: -Mode WifiDirect
    Applies only the Wi-Fi Direct fix without installing or updating the APK.

.EXAMPLE
    .\Prepare-UsbStick.ps1 -Drive E: -Mode Restore
    Restores the original p2p_supplicant.conf and removes the added Wi-Fi Direct feature file.

.EXAMPLE
    .\Prepare-UsbStick.ps1 -Drive E: -Mode WifiDirectEnable
    For firmware without Wi-Fi Direct (05.07.06000.H50), adds the Android feature file and fixes Wi-Fi Direct.
    H50.00032 also receives the wpa_supplicant event fix. Reboot by cycling ignition after completion.

.EXAMPLE
    .\Prepare-UsbStick.ps1 -Drive E: -Mode Dump
    Copies the factory system apps and framework to the USB drive without changing the head unit.
#>
param(
    [Parameter(Mandatory = $true)][string]$Drive,
    # Full installs/updates coorlay and fixes Wi-Fi Direct. WifiDirect applies only that fix.
    # Restore rolls the fix back. Dump copies factory apps. WifiDirectEnable adds the H50 feature file.
    [ValidateSet('Full', 'WifiDirect', 'Restore', 'Dump', 'WifiDirectEnable')][string]$Mode = 'Full',
    [string]$Apk,
    # Rename a foreign trigger folder instead of stopping.
    [switch]$Force
)
$ErrorActionPreference = 'Stop'
$entry = 'b832bc61472727635baffcf25dd28e9f239273e2'
$entryScript = 'd4ad0e797c738a44a9dd1b9231d201e8374dfda2.sh'
$source = Join-Path $PSScriptRoot 'usb'

$letter = $Drive.TrimEnd(':', '\')
if ($letter.Length -ne 1) { throw "Specify the removable drive letter, for example -Drive E:" }
$volume = Get-Volume -DriveLetter $letter
if ($volume.DriveType -ne 'Removable') { throw "$($letter): is not a removable drive ($($volume.DriveType))." }
if ($volume.FileSystem -ne 'FAT32') { Write-Warning "Filesystem is $($volume.FileSystem); FAT32 is the most reliable format for this head unit." }
$root = "$($letter):\"

$installApp = $Mode -eq 'Full'
if ($Apk -and -not $installApp) { throw "-Apk is only valid with -Mode Full" }
if ($installApp -and -not $Apk) {
    $Apk = Get-ChildItem (Join-Path $PSScriptRoot '..') -Filter 'coorlay-*.apk' |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
    if (-not $Apk) { throw "No coorlay-*.apk was found in Release; provide -Apk <path>" }
}
if ($installApp) { $Apk = (Resolve-Path $Apk).Path }

$target = Join-Path $root $entry
if (Test-Path $target) {
    $theirs = Join-Path $target $entryScript
    # Any version of coorlay's own entry script is replaced; a foreign one (CommunityFull) needs -Force.
    $same = (Test-Path $theirs) -and ((Get-Content $theirs -Raw) -match 'coorlay root installer')
    if (-not $same) {
        if (-not $Force) {
            throw "The drive already has a different $entry folder. Use a separate drive or -Force to rename it."
        }
        $old = "$entry-old-$(Get-Date -Format yyyyMMdd-HHmmss)"
        Rename-Item $target $old
        Write-Host "Foreign trigger folder renamed to $old"
    }
}
$used = Join-Path $root "_$entry"
if (Test-Path $used) { Remove-Item $used -Recurse -Force }

Copy-Item (Join-Path $source '*') $root -Recurse -Force
$coorlay = Join-Path $root 'coorlay'
Get-ChildItem $coorlay -Filter '*.apk' | Remove-Item -Force
if ($installApp) { Copy-Item $Apk $coorlay }

# install.conf: what install.sh does on this run.
$settings = @{
    'Full'             = @{ INSTALL_APP = 1; FIX_WIFI_DIRECT = 1; RESTORE_WIFI_DIRECT = 0; ENABLE_WIFI_DIRECT_FEATURE = 0; DUMP_SYSTEM_APPS = 0 }
    'WifiDirect'       = @{ INSTALL_APP = 0; FIX_WIFI_DIRECT = 1; RESTORE_WIFI_DIRECT = 0; ENABLE_WIFI_DIRECT_FEATURE = 0; DUMP_SYSTEM_APPS = 0 }
    'Restore'          = @{ INSTALL_APP = 0; FIX_WIFI_DIRECT = 0; RESTORE_WIFI_DIRECT = 1; ENABLE_WIFI_DIRECT_FEATURE = 0; DUMP_SYSTEM_APPS = 0 }
    'Dump'             = @{ INSTALL_APP = 0; FIX_WIFI_DIRECT = 0; RESTORE_WIFI_DIRECT = 0; ENABLE_WIFI_DIRECT_FEATURE = 0; DUMP_SYSTEM_APPS = 1 }
    'WifiDirectEnable' = @{ INSTALL_APP = 0; FIX_WIFI_DIRECT = 1; RESTORE_WIFI_DIRECT = 0; ENABLE_WIFI_DIRECT_FEATURE = 1; DUMP_SYSTEM_APPS = 0 }
}[$Mode]
$conf = Join-Path $coorlay 'install.conf'
$lines = (Get-Content (Join-Path $source 'coorlay\install.conf')) | ForEach-Object {
    if ($_ -match '^(\w+)=' -and $settings.ContainsKey($Matches[1])) { "$($Matches[1])=$($settings[$Matches[1]])" } else { $_ }
}
[IO.File]::WriteAllText($conf, ($lines -join "`n") + "`n", (New-Object Text.UTF8Encoding $false))

Write-Host ""
$what = @{
    'Full'             = 'install/update coorlay and apply the Wi-Fi Direct fix'
    'WifiDirect'       = 'Wi-Fi Direct fix only'
    'Restore'          = 'restore the original Wi-Fi Direct configuration'
    'Dump'             = 'copy factory popview, Bluetooth and framework files without modifying the head unit'
    'WifiDirectEnable' = 'add the H50 Wi-Fi Direct feature file and apply the fix; cycle ignition afterward'
}[$Mode]
Write-Host "Drive $root is ready: $what"
Write-Host "  $entry\$entryScript  - launched by the firmware as root"
Write-Host "  coorlay\install.sh, h50-wifi-direct.sh, install.conf - installer and settings"
if ($installApp) { Write-Host "  coorlay\$(Split-Path $Apk -Leaf)" }
Write-Host "Logs will appear in coorlay\logs. Installation instructions: ROOT-INSTALL.en.md."
