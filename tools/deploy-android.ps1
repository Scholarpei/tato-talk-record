[CmdletBinding()]
param(
    [string]$Serial,
    [switch]$Promote,
    [switch]$CheckOnly,
    [switch]$NoClean,
    [switch]$NoLaunch
)

$ErrorActionPreference = 'Stop'
$installHelper = "$PSScriptRoot/android-install.ps1"
if (!(Test-Path -LiteralPath $installHelper)) { throw "Missing install helper: $installHelper" }
. $installHelper
$repoRoot = (Resolve-Path "$PSScriptRoot/..").Path
$build = "$repoRoot/android/build"
$variant = if ($Promote) { 'daily' } else { 'debug' }
$candidate = "$repoRoot/.work/android-candidate"
$apkDir = if ($Promote) { $candidate } else { "$build/outputs/apk/debug" }
$apk = "$apkDir/android-$variant.apk"
$packageName = if ($Promote) { 'com.scholarpei.tatorecord' } else { 'com.scholarpei.tatorecord.acceptance' }

function Invoke-Checked([string]$FilePath, [string[]]$Arguments) {
    & $FilePath @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "Exit $LASTEXITCODE from $FilePath $($Arguments -join ' ')"
    }
}

function Get-AndroidSdk {
    $properties = "$repoRoot/local.properties"
    if (Test-Path -LiteralPath $properties) {
        foreach ($line in Get-Content -LiteralPath $properties) {
            if ($line -match '^\s*sdk\.dir\s*=\s*(.+)$') {
                return $Matches[1].Trim().Replace('\:', ':').Replace('\\', '/').Replace('\', '/')
            }
        }
    }
    foreach ($candidate in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA/Android/Sdk")) {
        if ($candidate -and (Test-Path -LiteralPath "$candidate/platform-tools/adb.exe")) {
            return $candidate
        }
    }
    throw 'Set sdk.dir in local.properties or specify ANDROID_HOME.'
}

function Select-Device([string]$RequestedSerial) {
    if ($RequestedSerial -and $RequestedSerial -notmatch '^[A-Za-z0-9._-]+$') { throw 'Invalid -Serial.' }
    $online = @(Invoke-Checked $adb @('devices') | ForEach-Object {
        if ($_ -match '^(\S+)\s+device\s*$') { $Matches[1] }
    })
    if ($RequestedSerial) {
        if ($online -cnotcontains $RequestedSerial) { throw "Device offline or missing: $RequestedSerial" }
        return $RequestedSerial
    }
    if ($online.Count -eq 0) { throw 'No devices online. Check USB debugging and authorization.' }
    if ($online.Count -gt 1) { throw "Select a device with -Serial from: $($online -join ', ')" }
    return $online[0]
}

function Assert-NativeLibrary {
    # Compare the generated library with the APK after the same stripping step as AGP.
    $library = 'arm64-v8a/libtatorecord_source.so'
    $generated = "$build/generated/tatoSource/jniLibs/$library"
    $stripped = "$build/deploy-check.so"
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($apk)
    try {
        $entry = $archive.GetEntry("lib/$library")
        if (!$entry) { throw "APK is missing $library" }
        $stream = $entry.Open()
        try {
            $packedHash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash
        } finally {
            $stream.Dispose()
        }
        Invoke-Checked $strip @('--strip-unneeded', '-o', $stripped, $generated)
        if ($packedHash -ne (Get-FileHash -LiteralPath $stripped).Hash) {
            throw 'Native library mismatch. Run a clean deployment before installing.'
        }
        Write-Host "Native SHA-256 verified: $packedHash"
    } finally {
        $archive.Dispose()
        if (Test-Path -LiteralPath $stripped) { Remove-Item -LiteralPath $stripped }
    }
}

$sdk = Get-AndroidSdk
$adb = "$sdk/platform-tools/adb.exe"
if (!(Test-Path -LiteralPath $adb)) { throw "Missing adb: $adb" }
$device = Select-Device $Serial
function Build-Candidate {
    $ndkSetting = Select-String -LiteralPath "$repoRoot/android/build.gradle.kts" -Pattern '^\s*ndkVersion\s*=\s*"([^"]+)"'
    $ndk = $ndkSetting.Matches[0].Groups[1].Value
    $strip = "$sdk/ndk/$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe"
    if (!(Test-Path -LiteralPath $strip)) { throw "Install Android NDK $ndk in $sdk" }

    Write-Host "[1/5] Building for $device"
    $oldPath = $env:Path
    $oldCargoHome = $env:CARGO_HOME
    $oldAndroidHome = $env:ANDROID_HOME
    Push-Location -LiteralPath $repoRoot
    try {
        $env:ANDROID_HOME = $sdk
        $env:Path = "$env:USERPROFILE/.cargo/bin;$oldPath"
        $env:CARGO_HOME = "$repoRoot/.work/cargo-home"
        New-Item -ItemType Directory -Force -Path $env:CARGO_HOME | Out-Null
        $config = "$env:CARGO_HOME/config.toml"
        if (!(Test-Path -LiteralPath $config)) {
            @('[source.crates-io]', 'registry = "sparse+https://index.crates.io/"') | Set-Content -LiteralPath $config -Encoding ASCII
        }
        Get-Command cargo, cargo-ndk, rustup -CommandType Application | Out-Null
        $targets = Invoke-Checked rustup @('target', 'list', '--installed')
        if ($targets -notcontains 'aarch64-linux-android') { throw 'Run rustup target add aarch64-linux-android' }

        $tasks = @('-PandroidOnly')
        if (!$NoClean) { $tasks += ':android:clean' }
        $tasks += ':android:assembleCandidate'
        New-Item -ItemType Directory -Force -Path "$repoRoot/.work" | Out-Null
        $gradleLog = "$repoRoot/.work/gradle-deploy.log"
        for ($attempt = 1; $attempt -le 2; $attempt++) {
            # gradlew.bat writes the JAVA_TOOL_OPTIONS banner to stderr. Do not let
            # PowerShell turn that informational line into a terminating error.
            $previousErrorAction = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            $gradleOutput = & "$repoRoot/gradlew.bat" $tasks 2>&1
            $gradleCode = $LASTEXITCODE
            $ErrorActionPreference = $previousErrorAction
            $gradleOutput | Set-Content -LiteralPath $gradleLog -Encoding utf8
            if ($gradleCode -eq 0) { break }
            if ($attempt -eq 1 -and ($gradleOutput -match 'classes\.jar|FileSystemException|locked')) {
                Write-Warning 'Gradle output looks locked; stopping daemons and retrying once.'
                & "$repoRoot/gradlew.bat" --stop 2>&1 | Out-Null
                continue
            }
            $gradleOutput | Select-Object -Last 60 | ForEach-Object { Write-Host $_ }
            throw "Gradle build failed (exit $gradleCode). Full log: $gradleLog"
        }
    } finally {
        $env:Path = $oldPath
        $env:CARGO_HOME = $oldCargoHome
        $env:ANDROID_HOME = $oldAndroidHome
        Pop-Location
    }

    Assert-NativeLibrary
}

if ($Promote) {
    Write-Host "[1/5] Matching installed debug app to the daily candidate on $device"
} else {
    Build-Candidate
}
$fingerprints = Get-Content -Raw -LiteralPath "$candidate/sha256.properties" | ConvertFrom-StringData
if ($Promote) {
    $debugPath = Invoke-Checked $adb @('-s', $device, 'shell', 'pm', 'path', 'com.scholarpei.tatorecord.acceptance')
    $debugBase = $debugPath | Where-Object { $_ -match '^package:.+/base\.apk$' } | Select-Object -First 1
    if (!$debugBase) { throw 'Install and test the debug app first.' }
    $installed = Invoke-Checked $adb @('-s', $device, 'shell', 'sha256sum', $debugBase.Substring(8))
    if (($installed -split '\s+')[0] -ne $fingerprints.debug) {
        throw 'Installed debug APK does not match the candidate. Deploy and test the matching debug app first.'
    }
}
Write-Host "[2/5] Checking $variant APK for $packageName"
$metadata = Get-Content -Raw -LiteralPath "$apkDir/output-metadata.json" | ConvertFrom-Json
$output = $metadata.elements[0]
if ($metadata.applicationId -ne $packageName -or $metadata.variantName -ne $variant -or
    $output.outputFile -ne "android-$variant.apk") { throw 'Unexpected Gradle APK metadata.' }
Assert-AndroidPackage $sdk $apk $packageName
$hash = (Get-FileHash -LiteralPath $apk).Hash
if ($hash -ne $fingerprints[$variant]) { throw 'Candidate APK changed. Build and test again.' }
$apksigner = "$sdk/build-tools/35.0.1/apksigner.bat"
if (Test-Path -LiteralPath $apksigner) {
    $signature = & $apksigner verify --verbose --print-certs $apk 2>&1
    if ($LASTEXITCODE -ne 0) { throw "APK signature verification failed: $($signature -join ' ')" }
} else {
    Write-Warning 'apksigner not found; skipped APK signature verification.'
}

if ($CheckOnly) {
    Write-Host "Verified $packageName SHA-256: $hash"
    return
}

Write-Host "[3/5] Installing $apk"
$installLog = "$repoRoot/.work/android-install-$variant.log"
# Keep another build from replacing the verified APK while adb streams it.
$lockedApk = [IO.File]::OpenRead($apk)
try {
    if ((Get-FileHash -InputStream $lockedApk).Hash -ne $hash) { throw 'APK changed before installation.' }
    Install-AndroidApk $adb $device $apk $installLog
} finally {
    $lockedApk.Dispose()
}

Write-Host '[4/5] Checking installed APK and version'
$paths = Invoke-Checked $adb @('-s', $device, 'shell', 'pm', 'path', $packageName)
$base = $paths | Where-Object { $_ -match '^package:.+/base\.apk$' } | Select-Object -First 1
if (!$base) { throw "No installed base APK for $packageName" }
$remote = Invoke-Checked $adb @('-s', $device, 'shell', 'sha256sum', $base.Substring(8))
if (($remote -split '\s+')[0] -ne $hash) { throw 'Installed APK differs from local build.' }
$info = Invoke-Checked $adb @('-s', $device, 'shell', 'dumpsys', 'package', $packageName)
$details = $info | Where-Object { $_ -match '^\s*(versionCode|versionName|lastUpdateTime)=' }
if (!($details -match "^\s*versionCode=$($output.versionCode)(\s|$)") -or
    !($details -match "^\s*versionName=$([regex]::Escape($output.versionName))\s*$")) {
    throw 'Installed version differs from Gradle metadata.'
}
$details
Write-Host "APK SHA-256 verified: $hash"

if (!$NoLaunch) {
    Write-Host '[5/5] Starting app'
    $launch = Invoke-Checked $adb @('-s', $device, 'shell', 'am', 'start', '-S', '-W', '-n', "$packageName/tato.MainActivity")
    $launch
    if (!($launch -match '^Status:\s+ok\s*$')) { throw 'Activity launch failed.' }
    $appPid = Invoke-Checked $adb @('-s', $device, 'shell', 'pidof', $packageName)
    Write-Host "Running on $device (PID $appPid)"
} else {
    Write-Host "[5/5] Verified installation on $device. Launch skipped."
}
