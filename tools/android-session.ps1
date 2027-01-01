[CmdletBinding()]
param(
    [ValidateSet('Launch', 'Instrument', 'StartLog', 'StopLog', 'Tail', 'Status', 'PullDiagnostics')]
    [string] $Action = 'Launch',
    [ValidateSet('catalogBench', 'mediaBench', 'index', 'history', 'offline', 'resume', 'play', 'seek', 'preview', 'album', 'cleanup', 'download', 'seed', 'signedOut', 'relogin', 'replay')]
    [string] $Mode = 'history',
    [string] $Group,
    [string] $Serial,
    [string] $Run,
    [switch] $NoBuild,
    [switch] $NoClean,
    [switch] $IsolatedAccount,
    [switch] $Daily
)

$ErrorActionPreference = 'Stop'
if ($Serial -and $Serial -notmatch '^[A-Za-z0-9._-]+$') { throw 'Invalid -Serial.' }
if ($Group -and ($Group.Length -gt 64 -or $Group -match '[\x00-\x1f\x7f]')) { throw 'Invalid -Group.' }
$installHelper = "$PSScriptRoot/android-install.ps1"
if (!(Test-Path -LiteralPath $installHelper)) { throw "Missing install helper: $installHelper" }
. $installHelper
$repoRoot = (Resolve-Path "$PSScriptRoot/..").Path
$sessionRoot = "$repoRoot/.work/android-tests"
if ($Daily -and ($Action -ne 'PullDiagnostics' -or $IsolatedAccount)) {
    throw '-Daily is only available for PullDiagnostics. All test sessions use the debug app.'
}
$packageName = if ($Daily) { 'com.scholarpei.tatorecord' } else { 'com.scholarpei.tatorecord.acceptance' }
$testPackage = "$packageName.test"

function Invoke-Checked([string] $FilePath, [string[]] $Arguments) {
    $output = & $FilePath @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "Exit $LASTEXITCODE from $FilePath $($Arguments -join ' ')`n$($output -join [Environment]::NewLine)"
    }
    return $output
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

function Select-Device([string] $RequestedSerial, [string] $adb) {
    $online = @(& $adb devices | ForEach-Object {
        if ($_ -match '^(\S+)\s+device\s*$') { $Matches[1] }
    })
    if ($RequestedSerial) {
        if ($online -cnotcontains $RequestedSerial) {
            throw "Device offline or missing: $RequestedSerial"
        }
        return $RequestedSerial
    }
    if ($online.Count -eq 0) { throw 'No devices online. Check USB debugging and authorization.' }
    if ($online.Count -gt 1) { throw "Select a device with -Serial from: $($online -join ', ')" }
    return $online[0]
}

function Resolve-Session {
    if ($Run) {
        $candidate = if ([IO.Path]::IsPathRooted($Run)) { $Run } else { "$repoRoot/$Run" }
        if (!(Test-Path -LiteralPath $candidate)) { throw "Run directory not found: $candidate" }
        return (Resolve-Path -LiteralPath $candidate).Path
    }
    $latest = "$sessionRoot/latest.txt"
    if (!(Test-Path -LiteralPath $latest)) { throw 'No Android test session exists yet. Run -Action Launch or StartLog.' }
    $candidate = (Get-Content -LiteralPath $latest -Raw).Trim()
    if (!(Test-Path -LiteralPath $candidate)) { throw "Latest Android test session is missing: $candidate" }
    return (Resolve-Path -LiteralPath $candidate).Path
}

function Stop-LogProcess([string] $session) {
    foreach ($pidFile in @("$session/logcat.pid", "$session/logcat-important.pid")) {
        if (!(Test-Path -LiteralPath $pidFile)) { continue }
        $logPid = [int](Get-Content -LiteralPath $pidFile -Raw).Trim()
        $process = Get-Process -Id $logPid -ErrorAction SilentlyContinue
        if ($process) {
            if ($process.ProcessName -eq 'adb') {
                Stop-Process -Id $logPid -Force
                $process.WaitForExit()
            } else {
                Write-Warning "PID $logPid is now $($process.ProcessName), not adb; leaving it running."
            }
        }
        Remove-Item -LiteralPath $pidFile -ErrorAction SilentlyContinue
    }
}

function Start-LogSession([string] $device, [string] $adb) {
    New-Item -ItemType Directory -Force -Path $sessionRoot | Out-Null
    $oldLatest = "$sessionRoot/latest.txt"
    if (Test-Path -LiteralPath $oldLatest) {
        $oldSession = Get-Content -LiteralPath $oldLatest -Raw
        if (Test-Path -LiteralPath $oldSession.Trim()) { Stop-LogProcess $oldSession.Trim() }
    }
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $session = "$sessionRoot/$stamp"
    $suffix = 0
    while (Test-Path -LiteralPath $session) {
        $suffix++
        $session = "$sessionRoot/$stamp-$suffix"
    }
    New-Item -ItemType Directory -Force -Path $session | Out-Null
    Invoke-Checked $adb @('-s', $device, 'logcat', '-c') | Out-File -LiteralPath "$session/logcat-clear.txt" -Encoding utf8
    $process = Start-Process -FilePath $adb -ArgumentList @('-s', $device, 'logcat', '-v', 'threadtime') `
        -RedirectStandardOutput "$session/logcat.txt" -RedirectStandardError "$session/logcat.stderr.txt" `
        -WindowStyle Hidden -PassThru
    $process.Id | Set-Content -LiteralPath "$session/logcat.pid" -Encoding ascii
    $important = Start-Process -FilePath $adb -ArgumentList @(
        '-s', $device, 'logcat', '-v', 'threadtime', '-s',
        'TatoRecord:*', 'AndroidRuntime:E', 'MediaCodecVideoRenderer:E', 'ExoPlayerImplInternal:E'
    ) -RedirectStandardOutput "$session/logcat-important.txt" -RedirectStandardError "$session/logcat-important.stderr.txt" `
        -WindowStyle Hidden -PassThru
    $important.Id | Set-Content -LiteralPath "$session/logcat-important.pid" -Encoding ascii
    $device | Set-Content -LiteralPath "$session/device.txt" -Encoding ascii
    $session | Set-Content -LiteralPath $oldLatest -Encoding utf8
    @{ session = $session; device = $device; package = $packageName } |
        ConvertTo-Json | Set-Content -LiteralPath "$session/session.json" -Encoding utf8
    return $session
}

function Save-Snapshot([string] $session, [string] $device, [string] $adb, [string] $Package = $packageName) {
    & $adb -s $device shell getprop 2>&1 | Out-File -LiteralPath "$session/device-props.txt" -Encoding utf8
    & $adb -s $device shell dumpsys package $Package 2>&1 | Out-File -LiteralPath "$session/package.txt" -Encoding utf8
    & $adb -s $device shell dumpsys activity activities 2>&1 | Out-File -LiteralPath "$session/activity.txt" -Encoding utf8
    & $adb -s $device shell dumpsys meminfo $Package 2>&1 | Out-File -LiteralPath "$session/meminfo.txt" -Encoding utf8
    & $adb -s $device shell run-as $Package cat no_backup/diagnostics/tatorecord.log 2>&1 |
        Out-File -LiteralPath "$session/app-diagnostics.txt" -Encoding utf8
}

function Show-Session([string] $session) {
    Write-Host "Android test session: $session"
    Write-Host "Live log: $session/logcat.txt"
    Write-Host "Important log: $session/logcat-important.txt"
    Write-Host "App diagnostics: $session/app-diagnostics.txt"
    Write-Host "Tail: Get-Content -Wait -Tail 120 '$session/logcat-important.txt'"
    Write-Host "Tail app diagnostics: Get-Content -Wait -Tail 120 '$session/app-diagnostics.txt'"
    Write-Host "Stop capture: ./tools/android-session.ps1 -Action StopLog -Run '$session'"
}

function Invoke-Gradle([string] $session, [string[]] $Arguments, [string] $sdk) {
    $oldCargoHome = $env:CARGO_HOME
    $oldAndroidHome = $env:ANDROID_HOME
    try {
        $env:CARGO_HOME = "$repoRoot/.work/cargo-home"
        $env:ANDROID_HOME = $sdk
        New-Item -ItemType Directory -Force -Path $env:CARGO_HOME | Out-Null
        $previousErrorAction = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        $output = & "$repoRoot/gradlew.bat" @Arguments 2>&1
        $gradleCode = $LASTEXITCODE
        $ErrorActionPreference = $previousErrorAction
        $output | Tee-Object -FilePath "$session/build.txt"
        if ($gradleCode -ne 0) { throw "Gradle failed with exit $gradleCode" }
    } finally {
        $env:CARGO_HOME = $oldCargoHome
        $env:ANDROID_HOME = $oldAndroidHome
    }
}

$sdk = Get-AndroidSdk
$adb = "$sdk/platform-tools/adb.exe"
if (!(Test-Path -LiteralPath $adb)) { throw "Missing adb: $adb" }

if ($Action -eq 'Tail') {
    $session = Resolve-Session
    Show-Session $session
    Get-Content -LiteralPath "$session/logcat-important.txt" -Wait -Tail 120
    exit 0
}

if ($Action -eq 'Status') {
    $session = Resolve-Session
    $pidFile = "$session/logcat.pid"
    $running = $false
    if (Test-Path -LiteralPath $pidFile) {
        $running = $null -ne (Get-Process -Id ([int](Get-Content -LiteralPath $pidFile -Raw).Trim()) -ErrorAction SilentlyContinue)
    }
    Write-Host "Session: $session"
    Write-Host "Log capture running: $running"
    if (Test-Path -LiteralPath "$session/instrumentation.txt") {
        Write-Host "Instrumentation output: $session/instrumentation.txt"
    }
    exit 0
}

$device = Select-Device $Serial $adb

if ($Action -eq 'PullDiagnostics') {
    $dir = "$sessionRoot/diag-$(Get-Date -Format 'yyyyMMdd-HHmmss')"
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $dest = "$dir/tatorecord.log"
    $stderrPath = "$dir/adb.stderr.txt"
    $pull = Start-Process -FilePath $adb -ArgumentList @(
        '-s', $device, 'exec-out', 'run-as', $packageName, 'cat', 'no_backup/diagnostics/tatorecord.log'
    ) -RedirectStandardOutput $dest -RedirectStandardError $stderrPath -WindowStyle Hidden -Wait -PassThru
    $stderr = if (Test-Path -LiteralPath $stderrPath) { (Get-Content -LiteralPath $stderrPath -Raw) } else { '' }
    if ($pull.ExitCode -ne 0 -or !(Test-Path -LiteralPath $dest) -or
        (Get-Item -LiteralPath $dest).Length -eq 0 -or $stderr -match 'not debuggable|No such file') {
        throw "Could not pull diagnostics for $packageName from ${device}: $stderr (check that the debug package is installed and launched)"
    }
    Write-Host "Diagnostics saved: $dest"
    Get-Content -LiteralPath $dest -Tail 400 |
        Select-String -Pattern 'scan (page|run)|source\.dialogs|panic' |
        Select-Object -Last 30 | ForEach-Object { $_.Line }
    exit 0
}

if ($Action -eq 'StartLog') {
    $session = Start-LogSession $device $adb
    Save-Snapshot $session $device $adb
    Show-Session $session
    exit 0
}

if ($Action -eq 'StopLog') {
    $session = Resolve-Session
    $deviceFromRun = (Get-Content -LiteralPath "$session/device.txt" -Raw).Trim()
    $packageFromRun = $packageName
    $sessionMetadata = "$session/session.json"
    if (Test-Path -LiteralPath $sessionMetadata) {
        $packageFromRun = (Get-Content -LiteralPath $sessionMetadata -Raw | ConvertFrom-Json).package
    }
    Stop-LogProcess $session
    Save-Snapshot $session $deviceFromRun $adb $packageFromRun
    Write-Host "Stopped log capture. Final files: $session"
    exit 0
}

if ($Action -eq 'Instrument' -and $Mode -eq 'index') {
    $session = "$sessionRoot/index-$(Get-Date -Format 'yyyyMMdd-HHmmss')"
    New-Item -ItemType Directory -Force -Path $session | Out-Null
} else {
    $session = Start-LogSession $device $adb
}
try {
    if ($Action -eq 'Launch') {
        if ($NoBuild) {
            & $adb -s $device shell am force-stop $packageName
            $launch = Invoke-Checked $adb @('-s', $device, 'shell', 'am', 'start', '-S', '-W', '-n', "$packageName/tato.MainActivity")
            $launch | Tee-Object -FilePath "$session/launch.txt"
        } else {
            $deployArgs = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "$repoRoot/tools/deploy-android.ps1", '-Serial', $device)
            if ($NoClean) { $deployArgs += '-NoClean' }
            & powershell.exe @deployArgs 2>&1 | Tee-Object -FilePath "$session/deploy.txt"
            if ($LASTEXITCODE -ne 0) { throw "Android deployment failed with exit $LASTEXITCODE" }
        }
        Save-Snapshot $session $device $adb
        Show-Session $session
        exit 0
    }

    if ($Mode -eq 'album' -and !$Group) { throw '-Mode album requires -Group.' }
    $gradleArgs = @('-PandroidOnly', ':android:assembleCandidate', ':android:assembleDebugAndroidTest')
    if (!$NoBuild) { Invoke-Gradle $session $gradleArgs $sdk }

    $apk = Get-Item -LiteralPath "$repoRoot/android/build/outputs/apk/debug/android-debug.apk" -ErrorAction Stop
    $testApk = Get-ChildItem -LiteralPath "$repoRoot/android/build/outputs/apk/androidTest/debug" -Filter '*.apk' |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (!$testApk) { throw 'Android instrumentation APK not found.' }
    Assert-AndroidPackage $sdk $apk.FullName $packageName
    Assert-AndroidPackage $sdk $testApk.FullName $testPackage
    Install-AndroidApk $adb $device $apk.FullName "$session/install-app.txt" | Out-File -LiteralPath "$session/install-app.txt.result" -Encoding utf8
    Install-AndroidApk $adb $device $testApk.FullName "$session/install-test.txt" | Out-File -LiteralPath "$session/install-test.txt.result" -Encoding utf8

    if ($Mode -in 'catalogBench', 'mediaBench') {
        $fixtures = "$repoRoot/.work/device-media"
        if (!(Test-Path "$fixtures/movie.mp4")) { throw 'Run python -X utf8 tools/device-media.py first.' }
        Invoke-Checked $adb @('-s', $device, 'push', $fixtures, '/data/local/tmp/') | Out-Null
        Invoke-Checked $adb @('-s', $device, 'shell', 'run-as', $packageName, 'cp', '-R', '/data/local/tmp/device-media', 'cache/') | Out-Null
    }
    $instrumentArgs = @('-s', $device, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'mode', $Mode)
    if ($Group) {
        # adb shell joins its arguments into one device-side shell command, so a
        # group name containing spaces must be quoted for that shell.
        $groupArg = "'" + $Group.Replace("'", "'\''") + "'"
        $instrumentArgs += @('-e', 'group', $groupArg)
    }
    $instrumentArgs += "$testPackage/tato.AccountAcceptance"
    if ($Mode -ne 'index') {
        # vivo keeps the launcher in front, so startActivitySync blocks until the host is started
        # from the shell. Do it once the instrumentation is active, as the index mode already does.
$adbLiteral = $adb.Replace("'", "''")
$deviceLiteral = $device.Replace("'", "''")
$packageLiteral = $packageName.Replace("'", "''")
        $kick = @"
`$adb = '$adbLiteral'; `$device = '$deviceLiteral'; `$package = '$packageLiteral'
for (`$i = 0; `$i -lt 60; `$i++) {
    Start-Sleep -Milliseconds 500
    `$active = & `$adb -s `$device shell dumpsys activity 2>`$null | Select-String 'ActiveInstrumentation.*AccountAcceptance' | Select-Object -First 1
    if (`$active) { & `$adb -s `$device shell am start -W -a tato.ACCEPTANCE -n "`$package/tato.MainActivity" 2>`$null | Out-Null; break }
}
"@
        $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($kick))
        Start-Process -FilePath 'powershell.exe' -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-EncodedCommand', $encoded) -WindowStyle Hidden | Out-Null
    }
    $instrumentOutput = & $adb @instrumentArgs 2>&1 | ForEach-Object {
        if ($Mode -eq 'index' -and $_ -match '^INSTRUMENTATION_STATUS: host=ready') {
            # Start from the shell so devices with background launch limits allow the test host.
            Invoke-Checked $adb @('-s', $device, 'shell', 'am', 'start', '-W', '-a', 'tato.ACCEPTANCE',
                '-n', "$packageName/tato.MainActivity") | Out-Null
        }
        $_
    }
    $instrumentExit = $LASTEXITCODE
    if ($Mode -in 'catalogBench', 'mediaBench') {
        & $adb -s $device shell run-as $packageName cat cache/device-bench/metrics.txt |
            Tee-Object -FilePath "$session/metrics.txt"
    }
    $instrumentOutput | Tee-Object -FilePath "$session/instrumentation.txt"
    if ($Mode -ne 'index') { Save-Snapshot $session $device $adb }
    $instrumentFailure = @($instrumentOutput | Where-Object {
        $_ -match '^INSTRUMENTATION_RESULT:\s+failed=' -or $_ -match '^INSTRUMENTATION_RESULT:\s+error='
    })
    $instrumentPassed = @($instrumentOutput | Where-Object {
        $_ -match '^INSTRUMENTATION_RESULT:\s+passed='
    })
    if ($instrumentExit -ne 0 -or $instrumentFailure.Count -gt 0 -or $instrumentPassed.Count -eq 0) {
        throw "Instrumentation failed with exit $instrumentExit. See $session/instrumentation.txt"
    }
    if ($Mode -eq 'index') { Write-Host "Index results: $session/instrumentation.txt" }
    else { Show-Session $session }
} catch {
    if ($Mode -eq 'index' -and $Action -eq 'Instrument') { throw }
    Save-Snapshot $session $device $adb
    Write-Host "Test command failed. Logs were kept in $session" -ForegroundColor Red
    Show-Session $session
    throw
}
