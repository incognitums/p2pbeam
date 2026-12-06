#Requires -Version 5.1
<#
    Checks (and optionally installs via winget) JDK 17 + Android Studio/SDK
    for building the Phase 2 Android APK on Windows.
#>
[CmdletBinding()]
param(
    [switch] $Install
)

$ErrorActionPreference = 'Stop'

function Show-Status([string] $Name, [string] $Cmd) {
    $found = Get-Command $Cmd -ErrorAction SilentlyContinue
    if ($found) {
        Write-Output "[ok]   $Name -> $($found.Source)"
        return $true
    }
    Write-Output "[miss] $Name ($Cmd not found)"
    return $false
}

$hasJava = Show-Status 'JDK 17+' 'java'
$hasAdb  = Show-Status 'Android Platform Tools' 'adb'
$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk") |
    Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1

if ($sdk) {
    Write-Output "[ok]   ANDROID_SDK -> $sdk"
    $ndkDir = Join-Path $sdk 'ndk'
    if (Test-Path $ndkDir) {
        $ndks = Get-ChildItem $ndkDir -Name
        Write-Output "[ok]   NDK -> $($ndks -join ', ')"
    } else {
        Write-Output "[miss] NDK not installed under $ndkDir"
    }
} else {
    Write-Output "[miss] ANDROID_SDK not found"
}

if ($Install) {
    if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
        throw "winget is required for -Install"
    }
    if (-not $hasJava) {
        Write-Output "Installing Microsoft OpenJDK 17..."
        winget install --id Microsoft.OpenJDK.17 -e --accept-package-agreements --accept-source-agreements
    }
    if (-not $sdk) {
        Write-Output "Installing Android Studio (includes SDK & NDK manager)..."
        winget install --id Google.AndroidStudio -e --accept-package-agreements --accept-source-agreements
    }
}
