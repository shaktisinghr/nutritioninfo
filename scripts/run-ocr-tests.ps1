<#
.SYNOPSIS
    Runs unit tests and ML Kit OCR instrumentation tests on a Windows Android emulator or connected device.

.DESCRIPTION
    Automatically locates JDK 21 and Android SDK (optionally running setup-android-env.ps1 if missing),
    runs JVM unit tests, starts the Windows Android emulator if no device is connected, executes
    connectedDebugAndroidTest, and prints a per-image PASS/FAIL summary from the JUnit XML reports.

.EXAMPLE
    .\scripts\run-ocr-tests.ps1
    .\scripts\run-ocr-tests.ps1 -SkipUnitTests -KeepEmulatorRunning
    .\scripts\run-ocr-tests.ps1 -AllAndroidTests -ShowWindow
#>
[CmdletBinding()]
param(
    [string]$AvdName = 'ocr_test',
    [string]$Serial = '',
    [int]$Port = 5554,
    [string]$TestClass = 'com.example.nutritioninfo.SampleLabelOcrTest',
    [switch]$AllAndroidTests,
    [switch]$SkipUnitTests,
    [switch]$ShowWindow,
    [switch]$KeepEmulatorRunning,
    [switch]$AutoSetup
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot

function Resolve-Jdk21 {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += @(
        (Join-Path $env:LOCALAPPDATA 'Android\jdk-21'),
        'C:\Program Files\Android\Android Studio\jbr',
        'C:\Program Files\Eclipse Adoptium\jdk-21*',
        'C:\Program Files\Microsoft\jdk-21*',
        'C:\Program Files\Java\jdk-21*'
    )
    foreach ($pattern in $candidates) {
        if (-not $pattern) { continue }
        foreach ($item in (Get-Item -Path $pattern -ErrorAction SilentlyContinue)) {
            if (Test-Path (Join-Path $item.FullName 'bin\javac.exe')) {
                return $item.FullName
            }
        }
    }
    return $null
}

function Resolve-SdkDir {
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
    if (Test-Path (Join-Path $defaultSdk 'platform-tools\adb.exe')) { return $defaultSdk }
    return $null
}

$jdk = Resolve-Jdk21
$sdk = Resolve-SdkDir

if ((-not $jdk) -or (-not $sdk)) {
    if ($AutoSetup) {
        & (Join-Path $PSScriptRoot 'setup-android-env.ps1') -AvdName $AvdName
        $jdk = Resolve-Jdk21
        $sdk = Resolve-SdkDir
    } else {
        throw "JDK 21 or Android SDK not found (JDK=$jdk, SDK=$sdk). Run .\scripts\setup-android-env.ps1 first, or pass -AutoSetup."
    }
}

$env:JAVA_HOME = $jdk
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
$env:PATH = "$(Join-Path $jdk 'bin');$(Join-Path $sdk 'platform-tools');$env:PATH"

$gradlew = Join-Path $repoRoot 'gradlew.bat'
$adbExe = Join-Path $sdk 'platform-tools\adb.exe'

Push-Location $repoRoot
$startedEmulator = $false
$targetSerial = $Serial

try {
    if (-not $SkipUnitTests) {
        Write-Host "==> Running JVM unit tests (testDebugUnitTest)..." -ForegroundColor Cyan
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        & $gradlew testDebugUnitTest
        $unitExit = $LASTEXITCODE
        $ErrorActionPreference = $prevEap
        if ($unitExit -ne 0) {
            throw "Unit tests failed with exit code $unitExit"
        }
    }

    # Detect existing online device or start emulator
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $adbExe start-server | Out-Null
    $ErrorActionPreference = $prevEap
    if (-not $targetSerial) {
        $online = & $adbExe devices | Select-String '^([^\s]+)\s+device$' | ForEach-Object { $_.Matches[0].Groups[1].Value }
        if ($online) {
            $targetSerial = @($online)[0]
            Write-Host "==> Using already-connected device: $targetSerial" -ForegroundColor Cyan
        } else {
            $startParams = @{ AvdName = $AvdName; SdkDir = $sdk; Port = $Port }
            if ($ShowWindow) { $startParams['ShowWindow'] = $true }
            $targetSerial = (& (Join-Path $PSScriptRoot 'start-emulator.ps1') @startParams | Select-Object -Last 1)
            $startedEmulator = $true
        }
    }

    $env:ANDROID_SERIAL = $targetSerial
    Write-Host "==> Running ML Kit OCR instrumentation tests on $targetSerial..." -ForegroundColor Cyan

    $gradleArgs = @('connectedDebugAndroidTest')
    if (-not $AllAndroidTests -and $TestClass) {
        $gradleArgs += "-Pandroid.testInstrumentationRunnerArguments.class=$TestClass"
    }

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $gradlew @gradleArgs
    $testExit = $LASTEXITCODE
    $ErrorActionPreference = $prevEap

    # Parse XML results for a clean per-image summary
    $resultsDir = Join-Path $repoRoot 'build\outputs\androidTest-results\connected\debug'
    $xmlFiles = Get-ChildItem -Path $resultsDir -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue
    if ($xmlFiles) {
        $passed = 0
        $failed = 0
        $rows = @()
        foreach ($xmlFile in $xmlFiles) {
            [xml]$doc = Get-Content -Path $xmlFile.FullName
            foreach ($tc in $doc.SelectNodes('//testcase')) {
                $hasFailure = $null -ne $tc.SelectSingleNode('failure')
                $hasSkipped = $null -ne $tc.SelectSingleNode('skipped')
                $status = if ($hasFailure) { 'FAIL' } elseif ($hasSkipped) { 'SKIP' } else { 'PASS' }
                if ($status -eq 'PASS') { $passed++ } elseif ($status -eq 'FAIL') { $failed++ }
                $rows += [PSCustomObject]@{
                    Test   = $tc.name
                    Status = $status
                    TimeS  = $tc.time
                }
            }
        }
        Write-Host ""
        Write-Host "=== OCR Test Summary: $passed passed, $failed failed ===" -ForegroundColor $(if ($failed -eq 0) { 'Green' } else { 'Yellow' })
        $rows | Sort-Object Test | Format-Table -AutoSize
    }

    $htmlReport = Join-Path $repoRoot 'build\reports\androidTests\connected\debug\index.html'
    if (Test-Path $htmlReport) {
        Write-Host "HTML report: $htmlReport" -ForegroundColor Cyan
    }

    if ($testExit -ne 0) {
        exit $testExit
    }
} finally {
    if ($startedEmulator -and -not $KeepEmulatorRunning -and $targetSerial) {
        & (Join-Path $PSScriptRoot 'stop-emulator.ps1') -Serial $targetSerial -SdkDir $sdk
    }
    Pop-Location
}
