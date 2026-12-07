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

    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $d = [float]14.0
    $x1 = [float]1.0; $y1 = [float]1.0; $x2 = [float]30.0; $y2 = [float]30.0
    $path.AddArc($x1, $y1, $d, $d, [float]180, [float]90)
    $path.AddArc([float]($x2 - $d), $y1, $d, $d, [float]270, [float]90)
    $path.AddArc([float]($x2 - $d), [float]($y2 - $d), $d, $d, [float]0, [float]90)
    $path.AddArc($x1, [float]($y2 - $d), $d, $d, [float]90, [float]90)
    $path.CloseFigure()

    $bgBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 20, 25, 34))
    $g.FillPath($bgBrush, $path)

    $borderColor = if ($Running) { [System.Drawing.Color]::FromArgb(190, 18, 224, 136) } else { [System.Drawing.Color]::FromArgb(180, 51, 65, 85) }
    $borderPen = New-Object System.Drawing.Pen $borderColor, ([float]1.2)
    $g.DrawPath($borderPen, $path)

    $moatLeftBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 18, 25, 38))
    $moatRightBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 17, 28, 33))

    if ($Running) {
        $glowLeftBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(85, 56, 189, 248))
        $glowRightBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(85, 18, 224, 136))
        $g.FillEllipse($glowLeftBrush, [float]2.5, [float]9.0, [float]14.0, [float]14.0)
        $g.FillEllipse($glowRightBrush, [float]15.5, [float]9.0, [float]14.0, [float]14.0)

        $beamBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush (
            [System.Drawing.PointF]::new([float]11.0, [float]16.0),
            [System.Drawing.PointF]::new([float]21.0, [float]16.0),
            [System.Drawing.Color]::FromArgb(255, 56, 189, 248),
            [System.Drawing.Color]::FromArgb(255, 18, 224, 136)
        )
        $g.FillRectangle($beamBrush, [float]11.0, [float]14.5, [float]10.0, [float]3.0)

        $ringLeftBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 56, 189, 248))
        $ringRightBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 18, 224, 136))
        $coreBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::White)

        $g.FillEllipse($ringLeftBrush, [float]4.0, [float]10.5, [float]11.0, [float]11.0)
        $g.FillEllipse($moatLeftBrush, [float]6.1, [float]12.6, [float]6.8, [float]6.8)
        $g.FillEllipse($coreBrush, [float]7.3, [float]13.8, [float]4.4, [float]4.4)

        $g.FillEllipse($ringRightBrush, [float]17.0, [float]10.5, [float]11.0, [float]11.0)
        $g.FillEllipse($moatRightBrush, [float]19.1, [float]12.6, [float]6.8, [float]6.8)
        $g.FillEllipse($coreBrush, [float]20.3, [float]13.8, [float]4.4, [float]4.4)

        $glowLeftBrush.Dispose(); $glowRightBrush.Dispose(); $beamBrush.Dispose()
        $ringLeftBrush.Dispose(); $ringRightBrush.Dispose(); $coreBrush.Dispose()
    } else {
        $slateBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 100, 116, 139))
        $coreIdleBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 203, 213, 225))
        $g.FillRectangle($slateBrush, [float]11.0, [float]14.5, [float]10.0, [float]3.0)

        $g.FillEllipse($slateBrush, [float]4.0, [float]10.5, [float]11.0, [float]11.0)
        $g.FillEllipse($moatLeftBrush, [float]6.1, [float]12.6, [float]6.8, [float]6.8)
        $g.FillEllipse($coreIdleBrush, [float]7.3, [float]13.8, [float]4.4, [float]4.4)

        $g.FillEllipse($slateBrush, [float]17.0, [float]10.5, [float]11.0, [float]11.0)
        $g.FillEllipse($moatRightBrush, [float]19.1, [float]12.6, [float]6.8, [float]6.8)
        $g.FillEllipse($coreIdleBrush, [float]20.3, [float]13.8, [float]4.4, [float]4.4)

        $slateBrush.Dispose(); $coreIdleBrush.Dispose()
    }

    $moatLeftBrush.Dispose(); $moatRightBrush.Dispose()
    $borderPen.Dispose(); $bgBrush.Dispose(); $path.Dispose(); $g.Dispose()
    $hIcon = $bmp.GetHicon()
    $bmp.Dispose()
    return [System.Drawing.Icon]::FromHandle($hIcon)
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
