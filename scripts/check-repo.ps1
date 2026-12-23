<#
.SYNOPSIS
  Pre-release repository hygiene check for PocketMoE.
#>
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$fail = 0

$required = @(
    "LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md", "README.md", "CONTRIBUTING.md",
    "docs\\architecture.md", "docs\\benchmark.md", "docs\\privacy.md", "docs\\models.md",
    "docs\\build.md", "docs\\testing.md", "docs\\npu-snapdragon.md", "docs\\zipvoice-tts.md",
    "scripts\\fetch-llama-snapdragon.ps1", "scripts\\fetch-llama-snapdragon.py",
    "scripts\\fetch-sherpa-onnx.ps1", "scripts\\fetch-sherpa-onnx.py",
    "scripts\\fetch-zipvoice-model.ps1", "scripts\\fetch-zipvoice-model.py"
)
foreach ($rel in $required) {
    $p = Join-Path $root $rel
    if (Test-Path $p) { Write-Output "[ok] $rel" } else { Write-Output "[FAIL] missing $rel"; $fail++ }
}

$allFiles = Get-ChildItem $root -Recurse -File -ErrorAction SilentlyContinue | Where-Object {
    $_.FullName -notmatch "\\(\.gradle|\.tooling|build|\.cxx|\.git)(\\|$)" -and
    $_.FullName -notmatch "\\llama\.cpp\\" -and
    $_.FullName -notmatch "\\native\\prebuilt\\" -and
    $_.FullName -notmatch "\\__pycache__(\\|$)"
}

$forbidden = $allFiles | Where-Object {
    $_.Extension -in @(".gguf", ".ggml", ".safetensors", ".onnx", ".bin", ".aar", ".bz2", ".wav", ".jks", ".keystore") -or
        $_.Name -eq "keystore.properties"
}
if ($forbidden) { $forbidden | ForEach-Object { Write-Output "[FAIL] forbidden file: $($_.FullName)"; $fail++ } }
else { Write-Output "[ok] no model weights or signing material" }

$big = $allFiles | Where-Object { $_.Length -gt 5MB }
if ($big) { $big | ForEach-Object { Write-Output "[FAIL] file over 5MB: $($_.FullName) ($($_.Length))"; $fail++ } }
else { Write-Output "[ok] no file over 5MB" }

$manifest = Join-Path $root "app\\src\\main\\AndroidManifest.xml"
if (-not (Test-Path $manifest)) { Write-Output "[FAIL] missing AndroidManifest.xml"; $fail++ }
elseif ((Get-Content $manifest -Raw) -match "<uses-permission[^>]*android\.permission\.INTERNET") { Write-Output "[ok] INTERNET permission declared for user-initiated model downloads" }
else { Write-Output "[FAIL] missing INTERNET permission for online model downloads"; $fail++ }

if ($fail -gt 0) { Write-Output "FAILED: $fail check(s)"; exit 1 }

$staleFiles = @(
    (Join-Path $root "README.md"),
    (Join-Path $root "CONTRIBUTING.md"),
    (Join-Path $root "CHANGELOG.md"),
    (Join-Path $root "docs"),
    (Join-Path $root "scripts"),
    (Join-Path $root ".github")
) | ForEach-Object {
    if (Test-Path -LiteralPath $_) {
        Get-ChildItem -LiteralPath $_ -Recurse -File -ErrorAction SilentlyContinue |
            Where-Object {
                $_.FullName -ne $PSCommandPath -and
                $_.Extension -in @(".md", ".ps1", ".py", ".yml", ".yaml")
            }
    }
}
$staleTaskPattern = ':app:(assembleDebug|assembleRelease|testDebugUnitTest|installDebug|lintDebug|externalNativeBuildDebug|connectedDebugAndroidTest)\b'
$stalePathPattern = 'app[\\/]build[\\/]outputs[\\/]apk[\\/](debug|release)([\\/]|$)'
$staleHits = $staleFiles | Select-String -Pattern @($staleTaskPattern, $stalePathPattern)
if ($staleHits) {
    $staleHits | ForEach-Object { Write-Output "[FAIL] stale single-flavor task/path: $($_.Path):$($_.LineNumber): $($_.Line.Trim())" }
    exit 1
}
Write-Output "[ok] no stale single-flavor Gradle tasks or APK paths"
Write-Output "ALL CHECKS PASSED"
