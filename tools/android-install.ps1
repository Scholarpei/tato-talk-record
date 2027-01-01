function Assert-AndroidPackage([string]$sdk, [string]$apk, [string]$expected) {
    $aapt = "$sdk/build-tools/35.0.1/aapt.exe"
    $badging = & $aapt dump badging $apk
    if ($LASTEXITCODE -ne 0 -or !$badging[0].StartsWith("package: name='$expected' ")) {
        throw "Expected $expected in $apk. Rebuild before installing."
    }
}

function Confirm-AndroidInstallPrompt([string] $adb, [string] $device) {
    $remoteDump = '/sdcard/tatorecord-install-ui.xml'
    $dumpOutput = & $adb -s $device shell uiautomator dump $remoteDump 2>$null
    if ($LASTEXITCODE -ne 0) { return $false }
    $xml = (& $adb -s $device shell cat $remoteDump 2>$null) -join [Environment]::NewLine
    & $adb -s $device shell rm $remoteDump 2>$null | Out-Null
    if ($xml -notmatch 'com\.android\.packageinstaller') { return $false }
    $node = ($xml -split '<node') | Where-Object { $_ -match '继续安装' } | Select-Object -First 1
    if (!$node -or $node -notmatch 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') { return $false }
    $left = [int]$Matches[1]
    $top = [int]$Matches[2]
    $right = [int]$Matches[3]
    $bottom = [int]$Matches[4]
    $x = [int](($left + $right) / 2)
    $y = [int](($top + $bottom) / 2)
    & $adb -s $device shell input tap $x $y | Out-Null
    Write-Host "Confirmed Android install prompt at $x,$y"
    return $true
}

function Install-AndroidApk([string] $adb, [string] $device, [string] $apk, [string] $outputPath) {
    $errorPath = "$outputPath.stderr"
    $quotedApk = '"' + $apk + '"'
    $process = Start-Process -FilePath $adb -ArgumentList @('-s', $device, 'install', '-r', '-d', $quotedApk) `
        -RedirectStandardOutput $outputPath -RedirectStandardError $errorPath -WindowStyle Hidden -PassThru
    $deadline = [DateTime]::UtcNow.AddMinutes(3)
    $confirmed = $false
    $lastWake = [DateTime]::MinValue
    while (!$process.HasExited) {
        if ([DateTime]::UtcNow -gt $deadline) {
            Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
            throw "Timed out installing $apk. Check $outputPath and the device install screen."
        }
        if (!$confirmed) {
            if (([DateTime]::UtcNow - $lastWake).TotalSeconds -ge 10) {
                & $adb -s $device shell input keyevent KEYCODE_WAKEUP 2>$null | Out-Null
                & $adb -s $device shell wm dismiss-keyguard 2>$null | Out-Null
                $lastWake = [DateTime]::UtcNow
            }
            $confirmed = Confirm-AndroidInstallPrompt $adb $device
        }
        Start-Sleep -Milliseconds 500
    }
    $process.WaitForExit()
    $process.Refresh()
    $exitCode = $process.ExitCode
    $output = @()
    if (Test-Path -LiteralPath $outputPath) { $output += Get-Content -LiteralPath $outputPath }
    if (Test-Path -LiteralPath $errorPath) { $output += Get-Content -LiteralPath $errorPath }
    $text = $output -join [Environment]::NewLine
    $success = $text -match '(?m)^Success\s*$'
    if (($null -ne $exitCode -and $exitCode -ne 0) -or !$success) {
        throw "Exit $exitCode installing $apk`n$($output -join [Environment]::NewLine)"
    }
    return $output
}
