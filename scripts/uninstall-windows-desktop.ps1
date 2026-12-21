#Requires -Version 5.1
<#
    Per-user (no Admin / no UAC) uninstaller for p2pbeam Desktop Console on Windows.
    Removes binary, shortcuts, HKCU Startup & Uninstall registry entries.
    Preserves user state and keys in %USERPROFILE%\.p2pbeam\.
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

# Stop running desktop app if present
Get-Process -Name 'p2pbeam-desktop' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Start-Sleep -Milliseconds 300

# Remove HKCU Startup entry
$runKeyPath = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
if (Test-Path $runKeyPath) {
    Remove-ItemProperty -Path $runKeyPath -Name 'p2pbeam' -ErrorAction SilentlyContinue
    Write-Output "STARTUP_REMOVED: $runKeyPath\p2pbeam"
}

# Remove HKCU Uninstall key
$uninstallKeyPath = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\p2pbeam'
if (Test-Path $uninstallKeyPath) {
    Remove-Item -Path $uninstallKeyPath -Recurse -Force -ErrorAction SilentlyContinue
    Write-Output "UNINSTALL_KEY_REMOVED: $uninstallKeyPath"
}

# Remove Desktop & Start Menu shortcuts
$desktopLnk = Join-Path ([Environment]::GetFolderPath('Desktop')) 'p2pbeam.lnk'
if (Test-Path -LiteralPath $desktopLnk) {
    Remove-Item -LiteralPath $desktopLnk -Force -ErrorAction SilentlyContinue
    Write-Output "DESKTOP_SHORTCUT_REMOVED: $desktopLnk"
}

$startMenuLnk = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs\p2pbeam.lnk'
if (Test-Path -LiteralPath $startMenuLnk) {
    Remove-Item -LiteralPath $startMenuLnk -Force -ErrorAction SilentlyContinue
    Write-Output "STARTMENU_SHORTCUT_REMOVED: $startMenuLnk"
}

# Remove %LOCALAPPDATA%\p2pbeam (never touch %USERPROFILE%\.p2pbeam\)
$installDir = Join-Path $env:LOCALAPPDATA 'p2pbeam'
if (Test-Path -LiteralPath $installDir) {
    # Wait briefly in case this script itself is running from inside $installDir
    $myDir = [System.IO.Path]::GetFullPath($PSScriptRoot).TrimEnd('\')
    $targetDir = [System.IO.Path]::GetFullPath($installDir).TrimEnd('\')
    if ($myDir -ieq $targetDir) {
        Start-Process -FilePath 'cmd.exe' -ArgumentList "/c ping -n 2 127.0.0.1 >nul & rmdir /s /q `"$installDir`"" -WindowStyle Hidden
        Write-Output "INSTALL_DIR_SCHEDULED_REMOVE: $installDir"
    } else {
        Remove-Item -LiteralPath $installDir -Recurse -Force -ErrorAction SilentlyContinue
        Write-Output "INSTALL_DIR_REMOVED: $installDir"
    }
}

Write-Output "USER_STATE_PRESERVED: $(Join-Path $env:USERPROFILE '.p2pbeam')"
