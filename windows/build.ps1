$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Source = Join-Path $Root '..\common'
$Manifest = Get-Content (Join-Path $Source 'Cargo.toml') -Raw
if ($Manifest -notmatch '(?m)^version = "([^"]+)"') {
    throw 'Не удалось определить версию Дьяка из common/Cargo.toml'
}
$Version = $Matches[1]
$Output = Join-Path $Root "Dyak-$Version-windows-x86_64.exe"
$env:CARGO_TARGET_DIR = Join-Path $Root 'build-cache'

Push-Location $Source
try {
    cargo build --locked --release --bin dyak-windows
    Copy-Item -Force (Join-Path $env:CARGO_TARGET_DIR 'release\dyak-windows.exe') $Output
} finally {
    Pop-Location
}

Write-Host "Готово: $Output"
