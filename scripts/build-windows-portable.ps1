#Requires -Version 5.1
<#
    Builds a self-contained Windows Portable ZIP for p2pbeam:
      dist/p2pbeam-win-x64-portable.zip
    Includes node.exe + p2pbeam + p2pgate + tray launcher (no Node install needed).
#>
[CmdletBinding()]
param(
    [string] $OutDir = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) { $OutDir = Join-Path $root 'dist' }
$nodeExe = (Get-Command node -ErrorAction Stop).Source

$gateRoot = @(
    (Join-Path $root 'node_modules\p2pgate'),
    (Join-Path (Split-Path -Parent $root) 'p2pgate')
) | Where-Object { Test-Path (Join-Path $_ 'src\server.js') } | Select-Object -First 1

if (-not $gateRoot) {
    throw "Cannot locate p2pgate (checked node_modules\p2pgate and ..\p2pgate)"
}

$stageName = 'p2pbeam-win-x64'
$stage = Join-Path $OutDir $stageName
$zipPath = Join-Path $OutDir 'p2pbeam-win-x64-portable.zip'

if (Test-Path $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
if (Test-Path $zipPath) { Remove-Item -LiteralPath $zipPath -Force }
New-Item -ItemType Directory -Force -Path $stage, (Join-Path $stage 'node_modules\p2pgate') | Out-Null

Copy-Item -LiteralPath $nodeExe -Destination (Join-Path $stage 'node.exe') -Force

foreach ($item in @('cli.js', 'server.js', 'console-server.js', 'console-client.js', 'package.json', 'README.md', 'config.example.json')) {
    $src = Join-Path $root $item
    if (Test-Path $src) { Copy-Item -LiteralPath $src -Destination $stage -Force }
}
foreach ($dir in @('lib', 'ui', 'tray', 'docs')) {
    $srcDir = Join-Path $root $dir
    if (Test-Path $srcDir) { Copy-Item -LiteralPath $srcDir -Destination (Join-Path $stage $dir) -Recurse -Force }
}

# Bundle p2pgate
foreach ($gItem in @('package.json', 'LICENSE', 'NOTICE')) {
    $gSrc = Join-Path $gateRoot $gItem
    if (Test-Path $gSrc) { Copy-Item -LiteralPath $gSrc -Destination (Join-Path $stage 'node_modules\p2pgate') -Force }
}
foreach ($gDir in @('src', 'node_modules')) {
    $gSrcDir = Join-Path $gateRoot $gDir
    if (Test-Path $gSrcDir) { Copy-Item -LiteralPath $gSrcDir -Destination (Join-Path $stage "node_modules\p2pgate\$gDir") -Recurse -Force }
}

# Portable launchers using bundled node.exe
Set-Content -LiteralPath (Join-Path $stage 'p2pbeam.cmd') -Encoding ASCII -Value @"
@echo off
setlocal
set "P2PGATE_SRC=%~dp0node_modules\p2pgate\src"
"%~dp0node.exe" "%~dp0cli.js" %*
"@

Set-Content -LiteralPath (Join-Path $stage 'start-tray.cmd') -Encoding ASCII -Value @"
@echo off
setlocal
set "PATH=%~dp0;%PATH%"
set "P2PGATE_SRC=%~dp0node_modules\p2pgate\src"
wscript.exe "%~dp0tray\launch-tray.vbs"
"@

Compress-Archive -Path "$stage\*" -DestinationPath $zipPath -CompressionLevel Optimal
Write-Output "PORTABLE_ZIP_CREATED: $zipPath"
