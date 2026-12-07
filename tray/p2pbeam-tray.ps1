#Requires -Version 5.1
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$stateDir = Join-Path $env:USERPROFILE '.p2pbeam'
$runtimePath = Join-Path $stateDir 'console.runtime.json'
$openScript = Join-Path $PSScriptRoot 'open-console.ps1'

function New-TrayIcon([bool] $Running) {
    $bmp = New-Object System.Drawing.Bitmap 32, 32
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.Clear([System.Drawing.Color]::Transparent)

    $bgColor = if ($Running) { [System.Drawing.Color]::FromArgb(255, 16, 185, 129) } else { [System.Drawing.Color]::FromArgb(255, 37, 99, 235) }
    $bgBrush = New-Object System.Drawing.SolidBrush $bgColor
    $g.FillEllipse($bgBrush, 1, 1, 30, 30)

    $pen = New-Object System.Drawing.Pen ([System.Drawing.Color]::White), 2.2
    $g.DrawLine($pen, 9, 16, 23, 10)
    $g.DrawLine($pen, 9, 16, 23, 22)
    $whiteBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::White)
    $g.FillEllipse($whiteBrush, 6, 13, 6, 6)
    $g.FillEllipse($whiteBrush, 20, 7, 6, 6)
    $g.FillEllipse($whiteBrush, 20, 19, 6, 6)

    $pen.Dispose(); $bgBrush.Dispose(); $whiteBrush.Dispose(); $g.Dispose()
    return [System.Drawing.Icon]::FromHandle($bmp.GetHicon())
}

function Get-ConsoleRuntime {
    if (-not (Test-Path -LiteralPath $runtimePath)) { return $null }
    try { return (Get-Content -LiteralPath $runtimePath -Raw | ConvertFrom-Json) } catch { return $null }
}

function Invoke-ConsoleApi([string] $Method, [string] $Path) {
    $rt = Get-ConsoleRuntime
    if (-not $rt) { return $null }
    try {
        return Invoke-RestMethod -Method $Method -Uri "http://127.0.0.1:$($rt.port)$Path" -Headers @{ Authorization = "Bearer $($rt.token)" } -TimeoutSec 3
    } catch { return $null }
}

function Open-ConsoleWindow {
    Start-Process -FilePath 'powershell.exe' -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-WindowStyle', 'Hidden', '-File', $openScript) -WindowStyle Hidden | Out-Null
}

function Stop-ConsoleServer {
    try { Invoke-ConsoleApi 'POST' '/api/gate/stop' | Out-Null } catch {}
    $pids = New-Object System.Collections.Generic.HashSet[int]
    $rt = Get-ConsoleRuntime
    if ($rt -and $rt.pid) {
        [void]$pids.Add([int]$rt.pid)
    }
    try {
        $owners = @(Get-NetTCPConnection -State Listen -LocalPort 18889 -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess -Unique)
        foreach ($own in $owners) {
            if ($own) { [void]$pids.Add([int]$own) }
        }
    } catch {}
    try {
        $procs = Get-CimInstance Win32_Process -Filter "Name='node.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.CommandLine -match 'console-server\.js' -and $_.CommandLine -match 'p2pbeam' }
        foreach ($pr in $procs) {
            if ($pr.ProcessId) { [void]$pids.Add([int]$pr.ProcessId) }
        }
    } catch {}
    foreach ($pidVal in $pids) {
        try {
            $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$pidVal" -ErrorAction SilentlyContinue
            if ($cim -and $cim.Name -match '^node(\.exe)?$' -and $cim.CommandLine -match 'console-server\.js') {
                Stop-Process -Id $pidVal -Force -ErrorAction SilentlyContinue
            }
        } catch {}
    }
    Start-Sleep -Milliseconds 350
    if (Test-Path -LiteralPath $runtimePath) {
        Remove-Item -LiteralPath $runtimePath -Force -ErrorAction SilentlyContinue
    }
}

$iconIdle = New-TrayIcon $false
$iconLive = New-TrayIcon $true

$notify = New-Object System.Windows.Forms.NotifyIcon
$notify.Icon = $iconIdle
$notify.Text = 'p2pbeam Console (127.0.0.1:18889)'
$notify.Visible = $true

$menu = New-Object System.Windows.Forms.ContextMenuStrip
$miOpen    = $menu.Items.Add('Open p2pbeam Console')
$menu.Items.Add('-') | Out-Null
$miStart   = $menu.Items.Add('Start p2pgate Tunnel')
$miStop    = $menu.Items.Add('Stop p2pgate Tunnel')
$miRestart = $menu.Items.Add('Restart Console Server')
$menu.Items.Add('-') | Out-Null
$miState   = $menu.Items.Add('Open State Folder')
$miHide    = $menu.Items.Add('Hide Tray Only')
$miExit    = $menu.Items.Add('Stop Server & Exit')

$miOpen.Add_Click({ Open-ConsoleWindow })
$notify.Add_DoubleClick({ Open-ConsoleWindow })
$miStart.Add_Click({ Invoke-ConsoleApi 'POST' '/api/gate/start' | Out-Null })
$miStop.Add_Click({ Invoke-ConsoleApi 'POST' '/api/gate/stop' | Out-Null })
$miRestart.Add_Click({
    Stop-ConsoleServer
    Open-ConsoleWindow
})
$miState.Add_Click({ Start-Process explorer.exe $stateDir })
$miHide.Add_Click({
    $notify.Visible = $false
    $notify.Dispose()
    [System.Windows.Forms.Application]::Exit()
})
$miExit.Add_Click({
    Stop-ConsoleServer
    $notify.Visible = $false
    $notify.Dispose()
    [System.Windows.Forms.Application]::Exit()
})

$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 4000
$timer.Add_Tick({
    $st = Invoke-ConsoleApi 'GET' '/api/status'
    if ($st -and $st.ok) {
        $gateTxt = if ($st.gate.running) { 'Running' } else { 'Stopped' }
        $notify.Text = "p2pbeam Console - Tunnel: $gateTxt"
        $notify.Icon = if ($st.gate.running) { $iconLive } else { $iconIdle }
        $miStart.Enabled = -not $st.gate.running
        $miStop.Enabled = [bool]$st.gate.running
    } else {
        $notify.Text = 'p2pbeam Console (Click to Open)'
        $notify.Icon = $iconIdle
        $miStart.Enabled = $false
        $miStop.Enabled = $false
    }
})
$timer.Start()

$notify.ContextMenuStrip = $menu
[System.Windows.Forms.Application]::Run()
