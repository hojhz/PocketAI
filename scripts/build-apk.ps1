<#
.SYNOPSIS
  Build a PocketMoE debug or release APK with the local Gradle wrapper.
  Requires JAVA_HOME and ANDROID_HOME to be set. Does not publish.
#>
param(
    [ValidateSet("Cpu", "Npu")]
    [string]$Flavor = "Cpu",
    [ValidateSet("Debug", "Release")]
    [string]$BuildType = "Debug",
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot

if (-not $env:JAVA_HOME) { throw "JAVA_HOME is not set. Point it at a JDK 17+ installation." }
if (-not ($env:ANDROID_HOME -or $env:ANDROID_SDK_ROOT)) { throw "ANDROID_HOME is not set (Android SDK Platform 35)." }

Push-Location $root
try {
    $flavorLower = $Flavor.ToLowerInvariant()
    $buildTypeLower = $BuildType.ToLowerInvariant()
    if (-not $SkipTests) {
        $testTask = ":app:test${Flavor}${BuildType}UnitTest"
        & (Join-Path $root "gradlew.bat") $testTask --no-daemon
        if ($LASTEXITCODE -ne 0) { throw "unit tests failed (exit $LASTEXITCODE)" }
    }
    $assembleTask = ":app:assemble$Flavor$BuildType"
    & (Join-Path $root "gradlew.bat") $assembleTask --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "gradle $assembleTask failed (exit $LASTEXITCODE)" }

    $outDir = Join-Path $root "app\build\outputs\apk\$flavorLower\$buildTypeLower"
    $apk = Get-ChildItem $outDir -Filter "*.apk" -File -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $apk) { throw "no apk found under $outDir" }
    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $apk.FullName).Hash.ToLowerInvariant()
    Write-Output "FLAVOR: $Flavor"
    Write-Output "APK: $($apk.FullName)"
    Write-Output "SIZE: $($apk.Length) bytes"
    Write-Output "SHA-256: $hash"
    if ($BuildType -eq "Release") {
        Write-Output "NOTE: Release APK is unsigned; sign it with a protected release key before distribution."
    }
} finally {
    Pop-Location
}

