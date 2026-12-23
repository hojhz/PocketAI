<#
.SYNOPSIS
  Download, verify and unpack a model directory for PocketMoE ZipVoice TTS.

.DESCRIPTION
  Windows wrapper for fetch-zipvoice-model.py. The script fetches the pinned
  ZipVoice-Distill FP32 archive and vocos_24khz.onnx, verifies both SHA-256
  values, and creates a directory that can be selected by Android's SAF folder
  picker. Run with --help to see all options.

.EXAMPLE
  .\scripts\fetch-zipvoice-model.ps1

.EXAMPLE
  .\scripts\fetch-zipvoice-model.ps1 --mirror-prefix https://gh-proxy.com/
#>
[CmdletBinding()]
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Arguments = @()
)

$ErrorActionPreference = "Stop"
$pythonScript = Join-Path $PSScriptRoot "fetch-zipvoice-model.py"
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
    throw "ZipVoice model staging failed with exit code $LASTEXITCODE"
}
