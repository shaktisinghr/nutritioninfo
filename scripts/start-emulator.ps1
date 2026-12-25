<#
.SYNOPSIS
    Starts the Windows Android Emulator and waits until Android has fully booted.

.DESCRIPTION
    Windows PowerShell counterpart to .github/start-android-emulator.sh.
    Reuses an already-running emulator if available, otherwise starts the configured AVD,
    waits for sys.boot_completed=1, disables animations for deterministic tests, and prints
    the ADB serial (e.g. emulator-5554).

.EXAMPLE
    .\scripts\start-emulator.ps1
    .\scripts\start-emulator.ps1 -AvdName ocr_test -ShowWindow
#>
[CmdletBinding()]
param(
    [string]$AvdName = 'ocr_test',
    [string]$SdkDir = '',
    [int]$Port = 5554,
    [int]$BootTimeoutSeconds = 300,
    [ValidateSet('auto', 'host', 'angle_indirect', 'swiftshader_indirect', 'off')]
    [string]$Gpu = 'auto',
    [switch]$ShowWindow,
    [switch]$WithCamera,
    [switch]$ColdBoot
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot

function Resolve-SdkDir {
    if ($SdkDir -and (Test-Path $SdkDir)) { return $SdkDir }
    if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) { return $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) { return $env:ANDROID_SDK_ROOT }

    $localProps = Join-Path $repoRoot 'local.properties'
    if (Test-Path $localProps) {
        $match = Select-String -Path $localProps -Pattern '^sdk\.dir=(.+)$' | Select-Object -First 1
        if ($match) {
            $parsed = $match.Matches[0].Groups[1].Value.Trim().Replace('\:', ':').Replace('\\', '\')
            if (Test-Path $parsed) { return $parsed }
        }
    }

    $defaultSdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
    if (Test-Path $defaultSdk) { return $defaultSdk }

    throw "Android SDK not found. Run .\scripts\setup-android-env.ps1 first."
}

$resolvedSdk = Resolve-SdkDir
$adbExe = Join-Path $resolvedSdk 'platform-tools\adb.exe'
$emulatorExe = Join-Path $resolvedSdk 'emulator\emulator.exe'

if (-not (Test-Path $adbExe)) { throw "adb.exe not found at $adbExe. Run .\scripts\setup-android-env.ps1." }
if (-not (Test-Path $emulatorExe)) { throw "emulator.exe not found at $emulatorExe. Run .\scripts\setup-android-env.ps1." }

& $adbExe start-server | Out-Null

$serial = "emulator-$Port"

function Invoke-NativeQuiet([string]$Exe, [string[]]$ArgsList) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        return (& $Exe @ArgsList 2>$null)
    } finally {
        $ErrorActionPreference = $prev
    }
}

# Check if target emulator is already online
$devicesOut = & $adbExe devices
if ($devicesOut -match "^$serial\s+device") {
    $booted = (Invoke-NativeQuiet $adbExe @('-s', $serial, 'shell', 'getprop', 'sys.boot_completed')) -as [string]
    if ($booted -and $booted.Trim() -eq '1') {
        Write-Host "Emulator $serial is already running and ready." -ForegroundColor Green
        return $serial
    }
}

$avds = @(Invoke-NativeQuiet $emulatorExe @('-list-avds'))
if ($avds -notcontains $AvdName) {
    throw "AVD '$AvdName' not found. Available AVDs: $($avds -join ', '). Run .\scripts\setup-android-env.ps1."
}

$logDir = Join-Path $repoRoot 'build\logs'
if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Path $logDir -Force | Out-Null }
$logOut = Join-Path $logDir "emulator-$AvdName-$Port.out.log"
$logErr = Join-Path $logDir "emulator-$AvdName-$Port.err.log"

$argsList = @(
    '-avd', $AvdName,
    '-port', "$Port",
    '-no-audio',
    '-no-boot-anim',
    '-gpu', $Gpu
)
if (-not $ShowWindow) { $argsList += '-no-window' }
if ($ColdBoot) { $argsList += '-no-snapshot-load' }
if ($WithCamera) {
    $argsList += @('-camera-back', 'emulated', '-camera-front', 'emulated')
} else {
    $argsList += @('-camera-back', 'none', '-camera-front', 'none')
}

Write-Host "Starting Android emulator '$AvdName' on $serial (GPU=$Gpu, Headless=$(-not $ShowWindow))..." -ForegroundColor Cyan
$proc = Start-Process -FilePath $emulatorExe -ArgumentList $argsList -RedirectStandardOutput $logOut -RedirectStandardError $logErr -PassThru -WindowStyle Hidden

$deadline = (Get-Date).AddSeconds($BootTimeoutSeconds)
$ready = $false

while ((Get-Date) -lt $deadline) {
    if ($proc.HasExited) {
        Write-Error "Emulator process exited prematurely with code $($proc.ExitCode). Logs: $logOut / $logErr"
        if (Test-Path $logErr) { Get-Content $logErr -Tail 40 | Write-Host }
        if (Test-Path $logOut) { Get-Content $logOut -Tail 40 | Write-Host }
        exit 1
    }

    $state = (Invoke-NativeQuiet $adbExe @('-s', $serial, 'get-state')) -as [string]
    if ($state -and $state.Trim() -eq 'device') {
        $sysBoot = (Invoke-NativeQuiet $adbExe @('-s', $serial, 'shell', 'getprop', 'sys.boot_completed')) -as [string]
        $devBoot = (Invoke-NativeQuiet $adbExe @('-s', $serial, 'shell', 'getprop', 'dev.bootcomplete')) -as [string]
        if ($sysBoot -and $sysBoot.Trim() -eq '1' -and $devBoot -and $devBoot.Trim() -eq '1') {
            $ready = $true
            break
        }
    }
    Start-Sleep -Seconds 2
}

if (-not $ready) {
    Write-Error "Timed out waiting ${BootTimeoutSeconds}s for $serial to boot. Logs: $logOut / $logErr"
    if (-not $proc.HasExited) { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue }
    if (Test-Path $logErr) { Get-Content $logErr -Tail 40 | Write-Host }
    if (Test-Path $logOut) { Get-Content $logOut -Tail 40 | Write-Host }
    exit 1
}

# Disable animations for reliable instrumentation tests (matches CI)
Invoke-NativeQuiet $adbExe @('-s', $serial, 'shell', 'settings', 'put', 'global', 'window_animation_scale', '0') | Out-Null
Invoke-NativeQuiet $adbExe @('-s', $serial, 'shell', 'settings', 'put', 'global', 'transition_animation_scale', '0') | Out-Null
Invoke-NativeQuiet $adbExe @('-s', $serial, 'shell', 'settings', 'put', 'global', 'animator_duration_scale', '0') | Out-Null
Invoke-NativeQuiet $adbExe @('-s', $serial, 'shell', 'input', 'keyevent', '82') | Out-Null

Write-Host "Android emulator $serial is ready. Logs: $logOut" -ForegroundColor Green
return $serial
