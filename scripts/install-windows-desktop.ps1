#Requires -Version 5.1
<#
    Per-user (no Admin / no UAC) installer for p2pbeam Desktop Console on Windows.
    Installs to: %LOCALAPPDATA%\p2pbeam\
    Creates Desktop & Start Menu shortcuts, optional HKCU Startup entry (--tray),
    and registers HKCU Uninstall metadata. Never modifies %USERPROFILE%\.p2pbeam\.
#>
[CmdletBinding()]
param(
    [switch] $NoDesktopShortcut,
    [switch] $NoStartMenu,
    [switch] $NoStartup,
    [switch] $LaunchAfterInstall,
    [string] $SourceRoot = ''
)

$ErrorActionPreference = 'Stop'

if (-not $SourceRoot) {
    $SourceRoot = Split-Path -Parent $PSScriptRoot
}
$SourceRoot = [System.IO.Path]::GetFullPath($SourceRoot)

# Locate built p2pbeam-desktop.exe (repo layout or extracted portable layout)
$exeCandidates = @(
    (Join-Path $SourceRoot 'desktop\target\release\p2pbeam-desktop.exe'),
    (Join-Path $SourceRoot 'p2pbeam-desktop.exe'),
    (Join-Path $SourceRoot 'desktop\p2pbeam-desktop.exe')
)
$sourceExe = $exeCandidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $sourceExe) {
    throw "Cannot locate p2pbeam-desktop.exe. Checked: $($exeCandidates -join ', ')"
}

# Locate console-server.js root directory
$rootCandidates = @(
    $SourceRoot,
    (Split-Path -Parent $SourceRoot)
)
$beamRoot = $rootCandidates | Where-Object { Test-Path -LiteralPath (Join-Path $_ 'console-server.js') } | Select-Object -First 1
if (-not $beamRoot) {
    $beamRoot = $SourceRoot
}

$installDir = Join-Path $env:LOCALAPPDATA 'p2pbeam'
$destExe = Join-Path $installDir 'p2pbeam-desktop.exe'
$rootMarker = Join-Path $installDir 'p2pbeam-root.txt'
$uninstallScriptDest = Join-Path $installDir 'uninstall-windows-desktop.ps1'

# Stop existing instance before overwriting exe
Get-Process -Name 'p2pbeam-desktop' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Start-Sleep -Milliseconds 300

New-Item -ItemType Directory -Force -Path $installDir | Out-Null
Copy-Item -LiteralPath $sourceExe -Destination $destExe -Force

# Write p2pbeam-root.txt as UTF-8 without BOM so desktop/src/api.rs resolves console-server.js
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($rootMarker, $beamRoot.Trim(), $utf8NoBom)

# Copy uninstall script alongside exe so Windows Installed Apps uninstall works even if repo moves
$srcUninstall = Join-Path $PSScriptRoot 'uninstall-windows-desktop.ps1'
if (Test-Path -LiteralPath $srcUninstall) {
    Copy-Item -LiteralPath $srcUninstall -Destination $uninstallScriptDest -Force
}

$wsh = New-Object -ComObject WScript.Shell
function New-Shortcut {
    param(
        [string] $LinkPath,
        [string] $TargetPath,
        [string] $Arguments = '',
        [string] $WorkingDir = '',
        [string] $Description = ''
    )
    $parent = Split-Path -Parent $LinkPath
    if ($parent -and -not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Force -Path $parent | Out-Null
    }
    $sc = $wsh.CreateShortcut($LinkPath)
    $sc.TargetPath = $TargetPath
    if ($Arguments) { $sc.Arguments = $Arguments }
    if ($WorkingDir) { $sc.WorkingDirectory = $WorkingDir }
    $sc.IconLocation = "$TargetPath,0"
    if ($Description) { $sc.Description = $Description }
    $sc.Save()
}

if (-not $NoDesktopShortcut) {
    $desktopDir = [Environment]::GetFolderPath('Desktop')
    $desktopLnk = Join-Path $desktopDir 'p2pbeam.lnk'
    New-Shortcut -LinkPath $desktopLnk -TargetPath $destExe -WorkingDir $beamRoot -Description 'p2pbeam Native Desktop Console'
    Write-Output "DESKTOP_SHORTCUT: $desktopLnk"
}

if (-not $NoStartMenu) {
    $startMenuDir = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs'
    $startMenuLnk = Join-Path $startMenuDir 'p2pbeam.lnk'
    New-Shortcut -LinkPath $startMenuLnk -TargetPath $destExe -WorkingDir $beamRoot -Description 'p2pbeam Native Desktop Console'
    Write-Output "STARTMENU_SHORTCUT: $startMenuLnk"
}

# HKCU Startup entry (--tray)
$runKeyPath = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
if (-not $NoStartup) {
    if (-not (Test-Path $runKeyPath)) {
        New-Item -Path $runKeyPath -Force | Out-Null
    }
    $runValue = "`"$destExe`" --tray"
    Set-ItemProperty -Path $runKeyPath -Name 'p2pbeam' -Value $runValue -Type String
    Write-Output "STARTUP_REGISTERED: $runValue"
}

# HKCU Uninstall entry (no Admin required)
$version = '0.1.0'
$pkgJson = Join-Path $beamRoot 'package.json'
if (Test-Path -LiteralPath $pkgJson) {
    try {
        $pkg = Get-Content -LiteralPath $pkgJson -Raw | ConvertFrom-Json
        if ($pkg.version) { $version = [string]$pkg.version }
    } catch { }
}

$uninstallKeyPath = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\p2pbeam'
if (-not (Test-Path $uninstallKeyPath)) {
    New-Item -Path $uninstallKeyPath -Force | Out-Null
}
$uninstallCmd = if (Test-Path -LiteralPath $uninstallScriptDest) {
    "powershell.exe -NoProfile -ExecutionPolicy Bypass -File `"$uninstallScriptDest`""
} else {
    "powershell.exe -NoProfile -ExecutionPolicy Bypass -File `"$srcUninstall`""
}

Set-ItemProperty -Path $uninstallKeyPath -Name 'DisplayName' -Value 'p2pbeam Console' -Type String
Set-ItemProperty -Path $uninstallKeyPath -Name 'DisplayVersion' -Value $version -Type String
Set-ItemProperty -Path $uninstallKeyPath -Name 'Publisher' -Value 'incognitums' -Type String
Set-ItemProperty -Path $uninstallKeyPath -Name 'DisplayIcon' -Value "$destExe,0" -Type String
Set-ItemProperty -Path $uninstallKeyPath -Name 'InstallLocation' -Value $installDir -Type String
Set-ItemProperty -Path $uninstallKeyPath -Name 'UninstallString' -Value $uninstallCmd -Type String
Set-ItemProperty -Path $uninstallKeyPath -Name 'NoModify' -Value 1 -Type DWord
Set-ItemProperty -Path $uninstallKeyPath -Name 'NoRepair' -Value 1 -Type DWord

Write-Output "INSTALLED_EXE: $destExe"
Write-Output "ROOT_MARKER: $rootMarker -> $beamRoot"
Write-Output "UNINSTALL_KEY: $uninstallKeyPath"

if ($LaunchAfterInstall) {
    Start-Process -FilePath $destExe -ArgumentList '--tray' -WorkingDirectory $beamRoot
    Write-Output "LAUNCHED: $destExe --tray"
}
