<#
.SYNOPSIS
  Check the PocketMoE Android build toolchain and print install commands for what is missing.
#>
param(
    [string]$AndroidSdk = $env:ANDROID_HOME
)

$ErrorActionPreference = "Stop"

Write-Output "=== PocketMoE toolchain check ==="

$java = Get-Command java -ErrorAction SilentlyContinue
if ($java) { Write-Output "[ok] java -> $($java.Source)" }
else { Write-Output "[missing] JDK 17+ (set JAVA_HOME)" }

if (-not $AndroidSdk) { $AndroidSdk = $env:ANDROID_SDK_ROOT }
if ($AndroidSdk) { Write-Output "[ok] ANDROID_HOME -> $AndroidSdk" }
else { Write-Output "[missing] ANDROID_HOME / ANDROID_SDK_ROOT" }

if ($AndroidSdk -and (Test-Path $AndroidSdk)) {
    foreach ($p in @("platforms\\android-35", "build-tools\\35.0.0", "ndk\\27.2.12479018", "cmake\\3.22.1")) {
        if (Test-Path (Join-Path $AndroidSdk $p)) { Write-Output "[ok] $p" }
        else { Write-Output "[missing] $p" }
    }
    $sdkmanager = Join-Path $AndroidSdk "cmdline-tools\\latest\\bin\\sdkmanager.bat"
    if (Test-Path $sdkmanager) {
        Write-Output ""
        Write-Output "Install missing packages with:"
        Write-Output "  $sdkmanager `"platforms;android-35`" `"build-tools;35.0.0`" `"ndk;27.2.12479018`" `"cmake;3.22.1`""
        Write-Output "  $sdkmanager --licenses"
    }
}

Write-Output ""
Write-Output "Required: JDK 17+ (21 tested), Android SDK Platform 35, build-tools 35.0.0, NDK 27.2.12479018, CMake 3.22.1"
exit 0

