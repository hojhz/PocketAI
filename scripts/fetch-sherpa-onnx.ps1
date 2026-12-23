<#
.SYNOPSIS
  Download, verify and stage the pinned sherpa-onnx Android AAR.

.DESCRIPTION
  Windows wrapper for fetch-sherpa-onnx.py. Run with --help to see all
  options, including --mirror-prefix, --aar and --force.

.EXAMPLE
  .\scripts\fetch-sherpa-onnx.ps1

.EXAMPLE
  .\scripts\fetch-sherpa-onnx.ps1 --mirror-prefix https://gh-proxy.com/
#>
[CmdletBinding()]
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Arguments = @()
)

$ErrorActionPreference = "Stop"
$pythonScript = Join-Path $PSScriptRoot "fetch-sherpa-onnx.py"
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

& $pythonExe @pythonPrefix $pythonScript @Arguments
if ($LASTEXITCODE -ne 0) {
    throw "sherpa-onnx AAR staging failed with exit code $LASTEXITCODE"
}
