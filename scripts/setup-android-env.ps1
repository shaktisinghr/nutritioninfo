<#
.SYNOPSIS
    Installs and configures a persistent Windows Android SDK, JDK 21, and AVD for NutritionInfo OCR tests.

.DESCRIPTION
    Sets up a permanent (non-temporary) local environment under $env:LOCALAPPDATA\Android by default:
      1. Locates or downloads Eclipse Temurin JDK 21 (portable zip, no admin required).
      2. Locates or installs Android SDK packages (platform-tools, emulator, cmdline-tools,
         platforms/android-36, build-tools/36.0.0, and system-images/android-<ApiLevel>/google_apis/x86_64).
      3. Creates the persistent Android Virtual Device (AVD) for running ML Kit OCR instrumentation tests.
      4. Writes repo-local local.properties (git-ignored) and optionally persists user-level JAVA_HOME/ANDROID_HOME.

.EXAMPLE
    .\scripts\setup-android-env.ps1
    .\scripts\setup-android-env.ps1 -ApiLevel 34 -AvdName ocr_test -PersistUserEnv
#>
[CmdletBinding()]
param(
    [string]$SdkDir = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }),
    [string]$JdkDir = $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\jdk-21' }),
    [string]$AvdName = 'ocr_test',
    [int]$ApiLevel = 34,
    [int]$CompileSdk = 36,
    [string]$BuildToolsVersion = '36.0.0',
    [switch]$PersistUserEnv
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot

function Write-Step([string]$Message) {
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Find-ExistingJdk21 {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += @(
        $JdkDir,
        'C:\Program Files\Android\Android Studio\jbr',
        'C:\Program Files\Eclipse Adoptium\jdk-21*',
        'C:\Program Files\Microsoft\jdk-21*',
        'C:\Program Files\Java\jdk-21*'
    )

    foreach ($pattern in $candidates) {
        if (-not $pattern) { continue }
        $resolved = Get-Item -Path $pattern -ErrorAction SilentlyContinue
        foreach ($item in $resolved) {
            $javaExe = Join-Path $item.FullName 'bin\java.exe'
            $javacExe = Join-Path $item.FullName 'bin\javac.exe'
            if ((Test-Path $javaExe) -and (Test-Path $javacExe)) {
                $releaseFile = Join-Path $item.FullName 'release'
                if (Test-Path $releaseFile) {
                    $relText = Get-Content -Path $releaseFile -Raw -ErrorAction SilentlyContinue
                    if ($relText -match 'JAVA_VERSION="21\.') {
                        return $item.FullName
                    }
                }
                $prevEap = $ErrorActionPreference
                $ErrorActionPreference = 'Continue'
                try {
                    $verLine = (& $javaExe -version 2>&1 | Select-Object -First 1) -as [string]
                } finally {
                    $ErrorActionPreference = $prevEap
                }
                if ($verLine -match '"21\.') {
                    return $item.FullName
                }
            }
        }
    }
    return $null
}

function Download-File([string]$Url, [string]$OutFile) {
    $curlExe = Get-Command curl.exe -ErrorAction SilentlyContinue
    if ($curlExe) {
        & $curlExe.Source -fL --retry 3 -A 'nutritioninfo-setup/1.0' -o $OutFile $Url
        if ($LASTEXITCODE -eq 0) { return }
    }
    $oldProgress = $ProgressPreference
    $ProgressPreference = 'SilentlyContinue'
    try {
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        Invoke-WebRequest -Uri $Url -OutFile $OutFile -Headers @{ 'User-Agent' = 'nutritioninfo-setup/1.0' } -UseBasicParsing
    } finally {
        $ProgressPreference = $oldProgress
    }
}

function Extract-Zip([string]$ZipPath, [string]$Destination) {
    if (-not (Test-Path $Destination)) {
        New-Item -ItemType Directory -Path $Destination -Force | Out-Null
    }
    $tarExe = Get-Command tar.exe -ErrorAction SilentlyContinue
    if ($tarExe) {
        & $tarExe.Source -xf $ZipPath -C $Destination
        if ($LASTEXITCODE -eq 0) { return }
    }
    Expand-Archive -Path $ZipPath -DestinationPath $Destination -Force
}

function Install-PortableJdk21([string]$TargetDir) {
    Write-Step "Downloading portable Microsoft Build of OpenJDK 21 to $TargetDir..."
    $parentDir = Split-Path -Parent $TargetDir
    if (-not (Test-Path $parentDir)) {
        New-Item -ItemType Directory -Path $parentDir -Force | Out-Null
    }

    $zipPath = Join-Path $parentDir 'microsoft-jdk-21-windows-x64.zip'
    $extractRoot = Join-Path $parentDir 'jdk-21-extract'
    $url = 'https://aka.ms/download-jdk/microsoft-jdk-21-windows-x64.zip'

    Download-File -Url $url -OutFile $zipPath

    if (Test-Path $extractRoot) { Remove-Item -Recurse -Force $extractRoot }
    Extract-Zip -ZipPath $zipPath -Destination $extractRoot
    Remove-Item -Force $zipPath

    $jdkInner = Get-ChildItem -Path $extractRoot -Directory | Select-Object -First 1
    if (-not $jdkInner) {
        throw "Unexpected JDK archive layout in $extractRoot"
    }

    if (Test-Path $TargetDir) { Remove-Item -Recurse -Force $TargetDir }
    Move-Item -Path $jdkInner.FullName -Destination $TargetDir
    Remove-Item -Recurse -Force $extractRoot
    return $TargetDir
}

function Ensure-CmdlineTools([string]$TargetSdk) {
    $sdkManager = Get-ChildItem -Path (Join-Path $TargetSdk 'cmdline-tools') -Recurse -Filter 'sdkmanager.bat' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($sdkManager) { return $sdkManager.FullName }

    Write-Step "Downloading Android SDK Command-line Tools..."
    if (-not (Test-Path $TargetSdk)) { New-Item -ItemType Directory -Path $TargetSdk -Force | Out-Null }
    $zipPath = Join-Path $TargetSdk 'commandlinetools-win.zip'
    $url = 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip'

    Download-File -Url $url -OutFile $zipPath

    $tmpDir = Join-Path $TargetSdk '_cmdline_tmp'
    if (Test-Path $tmpDir) { Remove-Item -Recurse -Force $tmpDir }
    Extract-Zip -ZipPath $zipPath -Destination $tmpDir
    Remove-Item -Force $zipPath

    $latestDir = Join-Path $TargetSdk 'cmdline-tools\latest'
    if (-not (Test-Path (Split-Path -Parent $latestDir))) {
        New-Item -ItemType Directory -Path (Split-Path -Parent $latestDir) -Force | Out-Null
    }
    if (Test-Path $latestDir) { Remove-Item -Recurse -Force $latestDir }
    Move-Item -Path (Join-Path $tmpDir 'cmdline-tools') -Destination $latestDir
    Remove-Item -Recurse -Force $tmpDir

    return (Join-Path $latestDir 'bin\sdkmanager.bat')
}

# 1. Ensure JDK 21
$resolvedJdk = Find-ExistingJdk21
if (-not $resolvedJdk) {
    $resolvedJdk = Install-PortableJdk21 -TargetDir $JdkDir
} else {
    Write-Step "Using existing JDK 21: $resolvedJdk"
}
$env:JAVA_HOME = $resolvedJdk
$env:PATH = "$(Join-Path $resolvedJdk 'bin');$env:PATH"

# 2. Ensure Android SDK directory and packages
if (-not (Test-Path $SdkDir)) {
    New-Item -ItemType Directory -Path $SdkDir -Force | Out-Null
}
$env:ANDROID_HOME = $SdkDir
$env:ANDROID_SDK_ROOT = $SdkDir

$sysImgSemi = "system-images;android-$ApiLevel;google_apis;x86_64"

$requiredChecks = @(
    @{ CheckPath = Join-Path $SdkDir 'platform-tools\adb.exe'; MgrPkg = 'platform-tools' },
    @{ CheckPath = Join-Path $SdkDir 'emulator\emulator.exe'; MgrPkg = 'emulator' },
    @{ CheckPath = Join-Path $SdkDir "platforms\android-$CompileSdk\android.jar"; MgrPkg = "platforms;android-$CompileSdk" },
    @{ CheckPath = Join-Path $SdkDir "build-tools\$BuildToolsVersion\aapt2.exe"; MgrPkg = "build-tools;$BuildToolsVersion" },
    @{ CheckPath = Join-Path $SdkDir "system-images\android-$ApiLevel\google_apis\x86_64\system.img"; MgrPkg = $sysImgSemi }
)

$missingMgr = @()
foreach ($pkg in $requiredChecks) {
    if (-not (Test-Path $pkg.CheckPath)) {
        $missingMgr += $pkg.MgrPkg
    }
}

function Invoke-BatchWithInput([string]$BatchPath, [string[]]$Arguments, [string[]]$InputLines, [switch]$Quiet) {
    $tmpInput = [System.IO.Path]::GetTempFileName()
    try {
        Set-Content -Path $tmpInput -Value ($InputLines -join "`r`n") -Encoding Ascii
        $escapedArgs = ($Arguments | ForEach-Object { "`"$_`"" }) -join ' '
        $cmdLine = "`"`"$BatchPath`" $escapedArgs < `"$tmpInput`"`""
        if ($Quiet) {
            & cmd.exe /d /c $cmdLine | Out-Null
        } else {
            & cmd.exe /d /c $cmdLine | Out-Host
        }
        return $LASTEXITCODE
    } finally {
        Remove-Item -LiteralPath $tmpInput -Force -ErrorAction SilentlyContinue
    }
}

$sdkManagerBat = Ensure-CmdlineTools -TargetSdk $SdkDir

$yesLines = 1..40 | ForEach-Object { 'y' }

Write-Step "Accepting Android SDK licenses..."
$licExit = Invoke-BatchWithInput -BatchPath $sdkManagerBat -Arguments @("--sdk_root=$SdkDir", '--licenses') -InputLines $yesLines -Quiet
if ($licExit -ne 0) {
    Write-Warning "sdkmanager --licenses exited with code $licExit"
}

if ($missingMgr.Count -gt 0) {
    Write-Step "Installing missing Android SDK packages via sdkmanager: $($missingMgr -join ', ')"
    $installArgs = @("--sdk_root=$SdkDir") + $missingMgr
    $instExit = Invoke-BatchWithInput -BatchPath $sdkManagerBat -Arguments $installArgs -InputLines $yesLines
    if ($instExit -ne 0) {
        throw "sdkmanager failed to install packages (exit $instExit): $($missingMgr -join ', ')"
    }
    foreach ($pkg in $requiredChecks) {
        if (-not (Test-Path $pkg.CheckPath)) {
            throw "Expected SDK artifact missing after install: $($pkg.CheckPath) (package $($pkg.MgrPkg))"
        }
    }
} else {
    Write-Step "All required Android SDK packages are already installed in $SdkDir"
}

# 3. Check Windows emulator acceleration
$emulatorExe = Join-Path $SdkDir 'emulator\emulator.exe'
Write-Step "Checking Windows emulator virtualization acceleration..."
& $emulatorExe -accel-check
if ($LASTEXITCODE -ne 0) {
    Write-Warning "emulator -accel-check returned exit code $LASTEXITCODE. Ensure Windows Hypervisor Platform is enabled."
}

# 4. Create AVD if missing
$avdManagerBat = Join-Path (Split-Path -Parent $sdkManagerBat) 'avdmanager.bat'
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$existingAvds = @(& $emulatorExe -list-avds 2>$null)
$ErrorActionPreference = $prevEap
if ($existingAvds -notcontains $AvdName) {
    Write-Step "Creating AVD '$AvdName' ($sysImgSemi)..."
    $avdExit = Invoke-BatchWithInput -BatchPath $avdManagerBat -Arguments @('create', 'avd', '-n', $AvdName, '-k', $sysImgSemi, '-d', 'pixel_6', '--force') -InputLines @('no')
    if ($avdExit -ne 0) {
        $avdExit = Invoke-BatchWithInput -BatchPath $avdManagerBat -Arguments @('create', 'avd', '-n', $AvdName, '-k', $sysImgSemi, '--force') -InputLines @('no')
        if ($avdExit -ne 0) {
            throw "Failed to create AVD '$AvdName' (exit $avdExit)."
        }
    }
} else {
    Write-Step "AVD '$AvdName' already exists."
}

# 5. Write local.properties (git-ignored)
$localPropsPath = Join-Path $repoRoot 'local.properties'
$escapedSdk = $SdkDir.Replace('\', '\\').Replace(':', '\:')
$propsContent = "# Generated by scripts/setup-android-env.ps1`nsdk.dir=$escapedSdk`n"
Set-Content -Path $localPropsPath -Value $propsContent -Encoding Ascii -NoNewline
Write-Step "Wrote $localPropsPath"

# 6. Optionally persist user environment variables
if ($PersistUserEnv) {
    Write-Step "Persisting user environment variables ANDROID_HOME and JAVA_HOME..."
    [Environment]::SetEnvironmentVariable('ANDROID_HOME', $SdkDir, 'User')
    [Environment]::SetEnvironmentVariable('JAVA_HOME', $resolvedJdk, 'User')
}

Write-Host ""
Write-Host "Setup complete!" -ForegroundColor Green
Write-Host "  JAVA_HOME    = $resolvedJdk"
Write-Host "  ANDROID_HOME = $SdkDir"
Write-Host "  AVD          = $AvdName (API $ApiLevel, google_apis, x86_64)"
Write-Host "Next: run .\scripts\run-ocr-tests.ps1"
