<#
.SYNOPSIS
    Stops a running Android emulator via ADB.

.EXAMPLE
    .\scripts\stop-emulator.ps1
    .\scripts\stop-emulator.ps1 -Serial emulator-5554
#>
[CmdletBinding()]
param(
    [string]$Serial = 'emulator-5554',
    [string]$SdkDir = ''
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot

function Resolve-SdkDir {
    if ($SdkDir -and (Test-Path $SdkDir)) { return $SdkDir }
    if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) { return $env:ANDROID_HOME }
    $localProps = Join-Path $repoRoot 'local.properties'
    if (Test-Path $localProps) {
        $match = Select-String -Path $localProps -Pattern '^sdk\.dir=(.+)$' | Select-Object -First 1
        if ($match) {
            $parsed = $match.Matches[0].Groups[1].Value.Trim().Replace('\:', ':').Replace('\\', '\')
            if (Test-Path $parsed) { return $parsed }
        }
    }
    return (Join-Path $env:LOCALAPPDATA 'Android\Sdk')
}

$adbExe = Join-Path (Resolve-SdkDir) 'platform-tools\adb.exe'
if (-not (Test-Path $adbExe)) {
    throw "adb.exe not found at $adbExe"
}

$devicesOut = & $adbExe devices
if ($devicesOut -match "^$Serial\s+") {
    Write-Host "Stopping $Serial..." -ForegroundColor Cyan
    & $adbExe -s $Serial emu kill | Out-Null
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        $check = & $adbExe devices
        if ($check -notmatch "^$Serial\s+") {
            Write-Host "$Serial stopped." -ForegroundColor Green
            return
        }
        Start-Sleep -Seconds 1
    }
    Write-Warning "$Serial did not detach within 30 seconds."
} else {
    Write-Host "$Serial is not currently running."
}
