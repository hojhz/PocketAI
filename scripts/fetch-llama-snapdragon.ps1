<#
.SYNOPSIS
  Download, verify and stage the pinned llama.cpp Snapdragon prebuilt package.

.DESCRIPTION
  Windows entry point for fetch-llama-snapdragon.py. Python 3.8+ is
  required. The archive SHA-256, upstream commit and selected libraries are
  pinned in the Python script. Large binaries are staged under native/prebuilt,
  which is ignored by git.

.EXAMPLE
  .\scripts\fetch-llama-snapdragon.ps1

.EXAMPLE
  .\scripts\fetch-llama-snapdragon.ps1 `
      -Archive .\downloads\llama-b13604-bin-android-arm64-snapdragon.tar.gz `
      -Destination .\native\prebuilt\llama-b13604
#>
[CmdletBinding()]
param(
    [string]$Destination,
    [string]$CacheDir,
    [string]$Archive,
    [switch]$Force
)

$ErrorActionPreference = "Stop"
$pythonScript = Join-Path $PSScriptRoot "fetch-llama-snapdragon.py"
if (-not (Test-Path -LiteralPath $pythonScript -PathType Leaf)) {
    throw "missing Python helper: $pythonScript"
}

$pythonExe = $null
$pythonPrefix = @()
$pyLauncher = Get-Command "py.exe" -ErrorAction SilentlyContinue
if ($null -ne $pyLauncher) {
    $pythonExe = $pyLauncher.Source
    $pythonPrefix = @("-3")
} else {
    $python = Get-Command "python.exe" -ErrorAction SilentlyContinue
    if ($null -eq $python) {
        $python = Get-Command "python" -ErrorAction SilentlyContinue
    }
    if ($null -ne $python) {
        $pythonExe = $python.Source
    }
}
if ($null -eq $pythonExe) {
    throw "Python 3.8+ is required. Install Python from https://www.python.org/downloads/ and retry."
}

$arguments = @($pythonScript)
if (-not [string]::IsNullOrWhiteSpace($Destination)) {
    $arguments += @("--dest", $Destination)
}
if (-not [string]::IsNullOrWhiteSpace($CacheDir)) {
    $arguments += @("--cache-dir", $CacheDir)
}
if (-not [string]::IsNullOrWhiteSpace($Archive)) {
    $arguments += @("--archive", $Archive)
}
if ($Force) {
    $arguments += "--force"
}

& $pythonExe @pythonPrefix @arguments
if ($LASTEXITCODE -ne 0) {
    throw "Snapdragon prebuilt staging failed with exit code $LASTEXITCODE"
}
