# ==============================================================================
# OmniLink Build Release & Distribution Packaging Script
# ==============================================================================

$ErrorActionPreference = "Stop"

Write-Host "[+] Building OmniLink in release mode..." -ForegroundColor Cyan
cargo build --release --workspace

$distDir = "dist"
if (-not (Test-Path $distDir)) {
    New-Item -ItemType Directory -Path $distDir -Force | Out-Null
}

Write-Host "[+] Packaging Portable Windows Bundle..." -ForegroundColor Yellow
$version = [regex]::Match((Get-Content Cargo.toml -Raw), '(?m)^version = "([^"]+)"').Groups[1].Value
$zipFile = "$distDir\omnilink-v$version-windows-x64.zip"
if (Test-Path $zipFile) { Remove-Item $zipFile -Force -ErrorAction SilentlyContinue }

Compress-Archive -Path @(
    "target\release\omnilink-app.exe",
    "target\release\omnilink-mcp.exe",
    "scripts\install.ps1",
    "README.md"
) -DestinationPath $zipFile -Force

Write-Host "[+] Done! Output available at: $zipFile" -ForegroundColor Green
