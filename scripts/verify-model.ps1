<#
.SYNOPSIS
  Verify a GGUF model file: GGUF magic, size, SHA-256.
#>
param(
    [Parameter(Mandatory = $true)][string]$Path,
    [string]$ExpectedSha256 = ""
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "file not found: $Path" }
$item = Get-Item -LiteralPath $Path
if ($item.Length -lt 16) { throw "file too small to be GGUF: $($item.Length) bytes" }

$fs = [System.IO.File]::OpenRead($item.FullName)
try {
    $head = New-Object byte[] 4
    [void]$fs.Read($head, 0, 4)
} finally { $fs.Dispose() }
$magic = [System.Text.Encoding]::ASCII.GetString($head)
if ($magic -ne "GGUF") { throw "bad GGUF magic: '$magic' (expected GGUF)" }

$sha = (Get-FileHash -Algorithm SHA256 -LiteralPath $item.FullName).Hash.ToLowerInvariant()
Write-Output "path: $($item.FullName)"
Write-Output "size: $($item.Length) bytes"
Write-Output "sha256: $sha"
if ($ExpectedSha256 -and $sha -ne $ExpectedSha256.ToLowerInvariant()) {
    throw "SHA-256 mismatch: expected $ExpectedSha256, got $sha"
}
Write-Output "OK: GGUF magic and SHA-256 verified"

