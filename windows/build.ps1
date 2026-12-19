$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Source = Join-Path $Root '..\common'
$env:CARGO_TARGET_DIR = Join-Path $Root 'build-cache'

Push-Location $Source
try {
    cargo build --locked --release
    Copy-Item -Force (Join-Path $env:CARGO_TARGET_DIR 'release\dyak-windows.exe') (Join-Path $Root 'Дьяк.exe')
} finally {
    Pop-Location
}

Write-Host "Готово: $(Join-Path $Root 'Дьяк.exe')"
