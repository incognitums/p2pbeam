@echo off
setlocal
set "SCRIPT=%~dp0..\scripts\install-windows-desktop.ps1"
if not exist "%SCRIPT%" set "SCRIPT=%~dp0scripts\install-windows-desktop.ps1"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" %*
if errorlevel 1 pause
