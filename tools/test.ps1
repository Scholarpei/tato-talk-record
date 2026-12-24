[CmdletBinding()]
param(
    [ValidateSet('Quick', 'UI', 'Core', 'All')]
    [string] $Suite = 'Quick',
    [string] $Test
)

$ErrorActionPreference = 'Stop'
if ($Test -and $Suite -notin 'UI', 'Core') {
    throw 'Use -Test with -Suite UI or -Suite Core.'
}

function Invoke-Checked([string] $Program, [string[]] $Arguments) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Program $Arguments failed (exit $LASTEXITCODE)"
    }
}

$oldCargoHome = $env:CARGO_HOME
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $tasks = [ordered]@{}
    $options = @('--console=plain', '--continue')
    if ($Suite -eq 'All') {
        # Share the project-local Cargo cache with deploy-android.ps1.
        $env:CARGO_HOME = "$PWD/.work/cargo-home"
        # SyncTest launches this binary against a temporary local directory.
        Invoke-Checked cargo @('build', '--locked', '--manifest-path', 'server/Cargo.toml')
        Invoke-Checked cargo @('test', '--locked', '--manifest-path', 'server/Cargo.toml')
        Invoke-Checked cargo @('test', '--locked', '--manifest-path', 'source/Cargo.toml', '--lib')
    } elseif ($Suite -eq 'Core') {
        $options += '-PcoreOnly'
    } else {
        $options += '-PandroidOnly'
    }
    if ($Suite -ne 'UI') { $tasks['core'] = 'test' }
    if ($Suite -ne 'Core') { $tasks['android'] = 'testDebugUnitTest' }
    if ($Suite -eq 'All') { $tasks['desktop'] = 'test' }

    foreach ($module in $tasks.Keys) {
        $options += @(":${module}:$($tasks[$module])", '--rerun')
    }
    if ($Test) { $options += @('--tests', $Test) }
    Invoke-Checked './gradlew.bat' $options

    foreach ($module in $tasks.Keys) {
        $task = $tasks[$module]
        $total = 0
        $skipped = 0
        foreach ($file in Get-ChildItem "$module/build/test-results/$task/TEST-*.xml") {
            $result = ([xml](Get-Content $file.FullName -Raw -Encoding UTF8)).testsuite
            $total += [int] $result.tests
            $skipped += [int] $result.skipped
        }
        if ($total -eq $skipped) { throw "No tests executed for $module." }
        Write-Host "$module  $($total - $skipped) passed, $skipped skipped  $module/build/reports/tests/$task/index.html"
    }
} finally {
    $env:CARGO_HOME = $oldCargoHome
    Pop-Location
}
