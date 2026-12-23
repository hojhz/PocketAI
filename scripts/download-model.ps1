<#
.SYNOPSIS
  Download a GGUF model from the address you supply, then verify its SHA-256.
  PocketMoE never bundles model weights. Only use URLs from the model's original publisher.
#>
param(
    [Parameter(Mandatory = $true)][string]$Url,
    [Parameter(Mandatory = $true)][string]$OutFile,
    [Parameter(Mandatory = $true)][string]$ExpectedSha256
)

$ErrorActionPreference = "Stop"
if (Test-Path -LiteralPath $OutFile) { throw "refusing to overwrite: $OutFile" }
Write-Output "Downloading: $Url"
Invoke-WebRequest -Uri $Url -OutFile $OutFile -UseBasicParsing
& (Join-Path $PSScriptRoot "verify-model.ps1") -Path $OutFile -ExpectedSha256 $ExpectedSha256
if ($LASTEXITCODE -ne 0) { throw "model verification failed" }

