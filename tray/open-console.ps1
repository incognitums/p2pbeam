#Requires -Version 5.1
[CmdletBinding()]
param(
    [switch] $Browser,
    [int]    $Port = 18889,
    [int]    $Width = 1280,
    [int]    $Height = 900
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$stateDir = Join-Path $env:USERPROFILE '.p2pbeam'
$runtimePath = Join-Path $stateDir 'console.runtime.json'
$consoleScript = Join-Path $root 'console-server.js'
$logOut = Join-Path $stateDir 'console.stdout.log'
$logErr = Join-Path $stateDir 'console.stderr.log'
$openLog = Join-Path $stateDir 'open-console.log'

New-Item -ItemType Directory -Force -Path $stateDir | Out-Null

function Test-Port([int] $p) {
    [bool](Get-NetTCPConnection -State Listen -LocalPort $p -ErrorAction SilentlyContinue)
}

function Stop-StaleConsoleListeners([int] $p) {
    $owners = @(Get-NetTCPConnection -State Listen -LocalPort $p -ErrorAction SilentlyContinue |
        Select-Object -ExpandProperty OwningProcess -Unique)
    foreach ($owner in $owners) {
        if (-not $owner) { continue }
        $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$owner" -ErrorAction SilentlyContinue
        if (-not $cim -or $cim.Name -notmatch '^node(\.exe)?$') { continue }
        if ($cim.CommandLine -match '(p2pbeam|p2pmcp)' -and $cim.CommandLine -match '(console-server\.js|cli\.js\s+console)') {
            Stop-Process -Id $owner -Force -ErrorAction SilentlyContinue
        }
    }
    Start-Sleep -Milliseconds 500
    if (Test-Path -LiteralPath $runtimePath) { Remove-Item -LiteralPath $runtimePath -Force -ErrorAction SilentlyContinue }
}

function Find-AppBrowser {
    $candidates = @(
        "$env:ProgramFiles(x86)\Microsoft\Edge\Application\msedge.exe",
        "$env:ProgramFiles\Microsoft\Edge\Application\msedge.exe",
        "$env:ProgramFiles\Google\Chrome\Application\chrome.exe",
        "$env:ProgramFiles(x86)\Google\Chrome\Application\chrome.exe"
    )
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath $c)) { return $c }
    }
    return $null
}

try {
    $openUrl = $null
    if ((Test-Port $Port) -and (Test-Path -LiteralPath $runtimePath)) {
        try {
            $rt = Get-Content -LiteralPath $runtimePath -Raw | ConvertFrom-Json
            $resp = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$($rt.port)/api/open-ticket" -Headers @{ Authorization = "Bearer $($rt.token)" } -Body '{}' -ContentType 'application/json' -TimeoutSec 3
            $openUrl = $resp.openUrl
        } catch {
            $openUrl = $null
        }
    }

    if (-not $openUrl) {
        if (Test-Port $Port) {
            Stop-StaleConsoleListeners $Port
        }
        Start-Process -FilePath 'node' -ArgumentList @($consoleScript, '--port', "$Port") -WorkingDirectory $root -WindowStyle Hidden -RedirectStandardOutput $logOut -RedirectStandardError $logErr | Out-Null
        for ($i = 0; $i -lt 30; $i++) {
            Start-Sleep -Milliseconds 200
            if ((Test-Port $Port) -and (Test-Path -LiteralPath $runtimePath)) { break }
        }
        if (-not (Test-Path -LiteralPath $runtimePath)) {
            throw "Console runtime info not found at $runtimePath (see $logErr)"
        }
        $rt = Get-Content -LiteralPath $runtimePath -Raw | ConvertFrom-Json
        $resp = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$($rt.port)/api/open-ticket" -Headers @{ Authorization = "Bearer $($rt.token)" } -Body '{}' -ContentType 'application/json' -TimeoutSec 3
        $openUrl = $resp.openUrl
    }

    $browserExe = if ($Browser) { $null } else { Find-AppBrowser }
    if ($browserExe) {
        $profileDir = Join-Path $stateDir 'app-profile'
        Start-Process -FilePath $browserExe -ArgumentList @("--app=$openUrl", "--user-data-dir=$profileDir", "--window-size=$Width,$Height") | Out-Null
    } else {
        Start-Process $openUrl | Out-Null
    }
} catch {
    $msg = "[$(Get-Date -Format o)] $($_.Exception.Message)"
    Add-Content -LiteralPath $openLog -Value $msg
    Add-Type -AssemblyName System.Windows.Forms
    [System.Windows.Forms.MessageBox]::Show($_.Exception.Message, 'p2pbeam Console', 'OK', 'Error') | Out-Null
}
