#Requires -Version 5.1
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$stateDir = Join-Path $env:USERPROFILE '.p2pbeam'
$runtimePath = Join-Path $stateDir 'console.runtime.json'
$openScript = Join-Path $PSScriptRoot 'open-console.ps1'

function New-TrayIcon([bool] $Running, [bool] $Syncing = $false) {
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

    $borderColor = if ($Syncing) {
        [System.Drawing.Color]::FromArgb(230, 245, 158, 11)
    } elseif ($Running) {
        [System.Drawing.Color]::FromArgb(190, 18, 224, 136)
    } else {
        [System.Drawing.Color]::FromArgb(180, 51, 65, 85)
    }
    $borderPen = New-Object System.Drawing.Pen $borderColor, ([float]1.4)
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
    if ($Syncing) {
        $syncDotBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 245, 158, 11))
        $g.FillEllipse($syncDotBrush, [float]22.0, [float]2.5, [float]7.5, [float]7.5)
        $syncDotBrush.Dispose()
    }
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

function Format-BytesCompact([double] $Bytes) {
    if ($Bytes -le 0) { return '0 B' }
    $units = @('B', 'KB', 'MB', 'GB', 'TB')
    $idx = 0
    $v = $Bytes
    while ($v -ge 1024 -and $idx -lt ($units.Length - 1)) {
        $v = $v / 1024.0
        $idx++
    }
    if ($idx -eq 0) { return "$([int]$v) B" }
    $fmt = if ($v -ge 10) { '{0:N1}' } else { '{0:N2}' }
    return ($fmt -f $v) + ' ' + $units[$idx]
}

function Set-TrayTooltip([string] $Text) {
    if ([string]::IsNullOrEmpty($Text)) { return }
    $notify.Text = if ($Text.Length -gt 63) { $Text.Substring(0, 60) + '...' } else { $Text }
}

$iconIdle = New-TrayIcon $false $false
$iconLive = New-TrayIcon $true $false
$iconSync = New-TrayIcon $true $true

Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class P2pWin32 {
    [DllImport("user32.dll")]
    public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
}
"@ -ErrorAction SilentlyContinue

$syncForm = New-Object System.Windows.Forms.Form
$syncForm.FormBorderStyle = 'None'
$syncForm.StartPosition = 'Manual'
$syncForm.TopMost = $true
$syncForm.ShowInTaskbar = $false
$syncForm.BackColor = [System.Drawing.Color]::FromArgb(255, 15, 23, 42)
$syncForm.ForeColor = [System.Drawing.Color]::FromArgb(255, 226, 232, 240)
$syncForm.Font = New-Object System.Drawing.Font('Segoe UI', 9)
$syncForm.Width = 370
$syncForm.Height = 110
$syncForm.Add_Paint({
    param($s, $e)
    $pen = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(255, 51, 65, 85)), 1
    $e.Graphics.DrawRectangle($pen, 0, 0, $s.Width - 1, $s.Height - 1)
    $pen.Dispose()
})

$lblTitle = New-Object System.Windows.Forms.Label
$lblTitle.Text = 'p2pbeam Air-Drive Sync'
$lblTitle.Font = New-Object System.Drawing.Font('Segoe UI', 9.5, [System.Drawing.FontStyle]::Bold)
$lblTitle.ForeColor = [System.Drawing.Color]::FromArgb(255, 248, 250, 252)
$lblTitle.Location = New-Object System.Drawing.Point(12, 10)
$lblTitle.AutoSize = $true
$syncForm.Controls.Add($lblTitle)

$btnConsole = New-Object System.Windows.Forms.Label
$btnConsole.Text = 'Open Console'
$btnConsole.ForeColor = [System.Drawing.Color]::FromArgb(255, 56, 189, 248)
$btnConsole.Cursor = [System.Windows.Forms.Cursors]::Hand
$btnConsole.Location = New-Object System.Drawing.Point(252, 11)
$btnConsole.AutoSize = $true
$btnConsole.Add_Click({ Open-ConsoleWindow })
$syncForm.Controls.Add($btnConsole)

$btnClose = New-Object System.Windows.Forms.Label
$btnClose.Text = '✕'
$btnClose.ForeColor = [System.Drawing.Color]::FromArgb(255, 148, 163, 184)
$btnClose.Cursor = [System.Windows.Forms.Cursors]::Hand
$btnClose.Location = New-Object System.Drawing.Point(344, 10)
$btnClose.AutoSize = $true
$syncForm.Controls.Add($btnClose)

$lblBody = New-Object System.Windows.Forms.Label
$lblBody.Location = New-Object System.Drawing.Point(12, 36)
$lblBody.Size = New-Object System.Drawing.Size(346, 62)
$lblBody.ForeColor = [System.Drawing.Color]::FromArgb(255, 203, 213, 225)
$lblBody.Text = 'No Air-Drive mounted.'
$syncForm.Controls.Add($lblBody)

$script:cardDismissed = $false
$script:wasSyncing = $false

function Show-SyncCardNoFocus {
    $wa = [System.Windows.Forms.Screen]::PrimaryScreen.WorkingArea
    $syncForm.Location = New-Object System.Drawing.Point(($wa.Right - $syncForm.Width - 14), ($wa.Bottom - $syncForm.Height - 14))
    if (-not $syncForm.Visible) {
        $null = $syncForm.Handle
        [P2pWin32]::ShowWindow($syncForm.Handle, 4) | Out-Null
    }
}

$btnClose.Add_Click({
    $script:cardDismissed = $true
    $syncForm.Hide()
})

$notify = New-Object System.Windows.Forms.NotifyIcon
$notify.Icon = $iconIdle
$notify.Text = 'p2pbeam Console (127.0.0.1:18889)'
$notify.Visible = $true

$menu = New-Object System.Windows.Forms.ContextMenuStrip
$miOpen    = $menu.Items.Add('Open p2pbeam Console')
$miCard    = $menu.Items.Add('Show / Hide Sync Card')
$menu.Items.Add('-') | Out-Null
$miStart   = $menu.Items.Add('Start p2pgate Tunnel')
$miStop    = $menu.Items.Add('Stop p2pgate Tunnel')
$miRestart = $menu.Items.Add('Restart Console Server')
$menu.Items.Add('-') | Out-Null
$miState   = $menu.Items.Add('Open State Folder')
$miHide    = $menu.Items.Add('Hide Tray Only')
$miExit    = $menu.Items.Add('Stop Server & Exit')

$miOpen.Add_Click({ Open-ConsoleWindow })
$miCard.Add_Click({
    if ($syncForm.Visible) {
        $script:cardDismissed = $true
        $syncForm.Hide()
    } else {
        $script:cardDismissed = $false
        Show-SyncCardNoFocus
    }
})
$notify.Add_MouseClick({
    param($s, $e)
    if ($e.Button -eq [System.Windows.Forms.MouseButtons]::Left) {
        if ($syncForm.Visible) {
            $script:cardDismissed = $true
            $syncForm.Hide()
        } else {
            $script:cardDismissed = $false
            Show-SyncCardNoFocus
        }
    }
})
$notify.Add_DoubleClick({ Open-ConsoleWindow })
$miStart.Add_Click({ Invoke-ConsoleApi 'POST' '/api/gate/start' | Out-Null })
$miStop.Add_Click({ Invoke-ConsoleApi 'POST' '/api/gate/stop' | Out-Null })
$miRestart.Add_Click({
    Stop-ConsoleServer
    Open-ConsoleWindow
})
$miState.Add_Click({ Start-Process explorer.exe $stateDir })
$miHide.Add_Click({
    $syncForm.Hide()
    $syncForm.Dispose()
    $notify.Visible = $false
    $notify.Dispose()
    [System.Windows.Forms.Application]::Exit()
})
$miExit.Add_Click({
    Stop-ConsoleServer
    $syncForm.Hide()
    $syncForm.Dispose()
    $notify.Visible = $false
    $notify.Dispose()
    [System.Windows.Forms.Application]::Exit()
})

$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 2500
$timer.Add_Tick({
    $st = Invoke-ConsoleApi 'GET' '/api/status'
    $cl = if ($st -and $st.ok) { Invoke-ConsoleApi 'GET' '/api/clients' } else { $null }
    if ($st -and $st.ok) {
        $gateRunning = [bool]$st.gate.running
        $miStart.Enabled = -not $gateRunning
        $miStop.Enabled = $gateRunning

        $mounted = @()
        if ($cl -and $cl.ok -and $cl.peerShares) {
            $mounted = @($cl.peerShares | Where-Object { $_.mounted })
        }

        $totalPending = 0
        $totalActive = 0
        $totalBytes = [double]0
        $totalSpeed = [double]0
        $totalErrors = 0
        $lines = New-Object System.Collections.Generic.List[string]

        foreach ($ps in $mounted) {
            $drive = if ($ps.mountTarget) { $ps.mountTarget } else { 'Drive' }
            $label = if ($ps.hostName) { $ps.hostName } else { $ps.shareLabel }
            $sync = $ps.mountSync
            if ($sync) {
                $p = [int]($sync.pendingFiles)
                $a = [int]($sync.activeTransfers)
                $e = [int]($sync.erroredFiles)
                $b = [double]($sync.cacheBytesUsed)
                $sp = [double]($sync.speedBytesPerSec)
                $totalPending += $p
                $totalActive += $a
                $totalErrors += $e
                $totalBytes += $b
                $totalSpeed += $sp
                if ($p -gt 0 -or $a -gt 0) {
                    $cntTxt = if ($p -gt 0) { "$p file(s)" } else { "$a active" }
                    $spTxt = if ($sp -gt 0) { " @ $(Format-BytesCompact $sp)/s" } else { '' }
                    [void]$lines.Add("[SYNC] $drive ($label): $cntTxt ($(Format-BytesCompact $b))$spTxt")
                } elseif ($e -gt 0) {
                    [void]$lines.Add("[WARN] $drive ($label): $e sync error(s)")
                } else {
                    [void]$lines.Add("[OK]   $drive ($label): Synced")
                }
            } else {
                [void]$lines.Add("[OK]   $drive ($label): Mounted")
            }
        }

        $isSyncing = ($totalPending -gt 0 -or $totalActive -gt 0)
        if ($lines.Count -gt 0) {
            $lblBody.Text = ($lines -join "`r`n")
            $lblBody.Height = [Math]::Max(34, ($lines.Count * 20) + 8)
            $syncForm.Height = 46 + $lblBody.Height
        } else {
            $lblBody.Text = "Tunnel: $(if ($gateRunning) { 'Running' } else { 'Stopped' })`r`nNo Air-Drive mounted."
            $lblBody.Height = 40
            $syncForm.Height = 88
        }

        if ($isSyncing) {
            $lblTitle.Text = "Syncing Cache -> Device (Do not disconnect)"
            $lblTitle.ForeColor = [System.Drawing.Color]::FromArgb(255, 251, 191, 36)
            $notify.Icon = $iconSync
            $spTxt = if ($totalSpeed -gt 0) { " @ $(Format-BytesCompact $totalSpeed)/s" } else { '' }
            Set-TrayTooltip "p2pbeam: Syncing $totalPending file(s) ($(Format-BytesCompact $totalBytes))$spTxt"
            if (-not $script:wasSyncing) {
                $script:cardDismissed = $false
                $notify.ShowBalloonTip(4500, 'p2pbeam Air-Drive Syncing', "Uploading $totalPending file(s) ($(Format-BytesCompact $totalBytes)) in background. Wait until synced before disconnecting.", [System.Windows.Forms.ToolTipIcon]::Warning)
            }
            if (-not $script:cardDismissed) {
                Show-SyncCardNoFocus
            }
        } else {
            $lblTitle.Text = 'p2pbeam Air-Drive Sync'
            $lblTitle.ForeColor = [System.Drawing.Color]::FromArgb(255, 248, 250, 252)
            $notify.Icon = if ($gateRunning) { $iconLive } else { $iconIdle }
            if ($mounted.Count -gt 0) {
                $drives = ($mounted | ForEach-Object { $_.mountTarget }) -join ', '
                Set-TrayTooltip "p2pbeam: Synced ($drives)"
            } else {
                $gateTxt = if ($gateRunning) { 'Running' } else { 'Stopped' }
                Set-TrayTooltip "p2pbeam Console - Tunnel: $gateTxt"
            }
            if ($script:wasSyncing) {
                if ($totalErrors -gt 0) {
                    $notify.ShowBalloonTip(4500, 'p2pbeam Sync Finished with Errors', "$totalErrors file(s) failed to upload. Open Console to check.", [System.Windows.Forms.ToolTipIcon]::Error)
                } else {
                    $notify.ShowBalloonTip(3500, 'p2pbeam Air-Drive Synced', 'All cached files have finished uploading to your device.', [System.Windows.Forms.ToolTipIcon]::Info)
                }
            }
        }
        $script:wasSyncing = $isSyncing
    } else {
        Set-TrayTooltip 'p2pbeam Console (Click to Open)'
        $notify.Icon = $iconIdle
        $miStart.Enabled = $false
        $miStop.Enabled = $false
        $lblBody.Text = 'Console server is offline.'
    }
})
$timer.Start()

$notify.ContextMenuStrip = $menu
[System.Windows.Forms.Application]::Run()
