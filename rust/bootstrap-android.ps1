# Pod App Android: bootstrap Rust Android toolchain + UniFFI dependencies.
#
# What it does (all steps idempotent):
#   1) cargo fetch in the Rust workspace (project-dev) and in the Android bindgen
#      workspace (project-dev/pod-app-android/rust; this is where `uniffi 0.33` lives);
#   2) rustup target add aarch64-linux-android x86_64-linux-android;
#   3) cargo install cargo-ndk --locked.
#
# Mirror handling:
#   - Cargo uses the machine's `$CARGO_HOME/config.toml` (this machine: rsproxy-sparse).
#   - rustup does NOT read Cargo config, so this script sets RUSTUP_DIST_SERVER /
#     RUSTUP_UPDATE_ROOT **for its own child processes only**.
#   - Nothing is written to Windows user/machine env; closing the terminal restores
#     everything. Windows (desktop) builds are unaffected — no "switch back" needed.
#
# Usage (Windows PowerShell 5.1+ / PowerShell 7; any working directory):
#   powershell -NoProfile -ExecutionPolicy Bypass -File project-dev/pod-app-android/rust/bootstrap-android.ps1
#   powershell -NoProfile -ExecutionPolicy Bypass -File ... -Mirror tuna
#   powershell -NoProfile -ExecutionPolicy Bypass -File ... -SkipFetch -SkipTargets   # only cargo-ndk
#   powershell -NoProfile -ExecutionPolicy Bypass -File ... -SkipCargoNdk             # only fetch + targets
#
# If cargo/rustup are not on PATH, the script falls back to $CARGO_HOME\bin.
# Network note: direct access to crates.io/rsproxy may be blocked on this machine;
# turn on the VPN/proxy first if fetch fails with a TLS error.

[CmdletBinding()]
param(
    [ValidateSet('rsproxy', 'tuna', 'none')]
    [string]$Mirror = 'rsproxy',

    [switch]$SkipFetch,
    [switch]$SkipTargets,
    [switch]$SkipCargoNdk
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$rustDir = $PSScriptRoot
$androidDir = Split-Path -Parent $rustDir
$projectDev = Split-Path -Parent $androidDir
$cargoHome = $env:CARGO_HOME
if (-not $cargoHome) { $cargoHome = Join-Path $env:USERPROFILE '.cargo' }

function Resolve-Tool {
    param([string]$Name, [string]$Fallback)
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    if ($Fallback -and (Test-Path $Fallback)) { return $Fallback }
    throw "$Name not found: add it to PATH or set CARGO_HOME (checked $Fallback)"
}

$cargo = Resolve-Tool 'cargo' (Join-Path $cargoHome 'bin\cargo.exe')
$rustup = Resolve-Tool 'rustup' (Join-Path $cargoHome 'bin\rustup.exe')

$targets = @('aarch64-linux-android', 'x86_64-linux-android')

Write-Host ("cargo      : {0}" -f $cargo)
Write-Host ("rustup     : {0}" -f $rustup)
Write-Host ("project-dev: {0}" -f $projectDev)
Write-Host ("rust dir   : {0}" -f $rustDir)
Write-Host ("mirror     : {0} (process-local env only)" -f $Mirror)

switch ($Mirror) {
    'rsproxy' {
        $env:RUSTUP_DIST_SERVER = 'https://rsproxy.cn'
        $env:RUSTUP_UPDATE_ROOT = 'https://rsproxy.cn/rustup'
    }
    'tuna' {
        $env:RUSTUP_DIST_SERVER = 'https://mirrors.tuna.tsinghua.edu.cn/rustup'
        $env:RUSTUP_UPDATE_ROOT = 'https://mirrors.tuna.tsinghua.edu.cn/rustup/rustup'
    }
    'none' {
        Remove-Item Env:RUSTUP_DIST_SERVER -ErrorAction SilentlyContinue
        Remove-Item Env:RUSTUP_UPDATE_ROOT -ErrorAction SilentlyContinue
    }
}

if ($env:RUSTUP_DIST_SERVER) {
    Write-Host ("RUSTUP_DIST_SERVER = {0}" -f $env:RUSTUP_DIST_SERVER)
    Write-Host ("RUSTUP_UPDATE_ROOT = {0}" -f $env:RUSTUP_UPDATE_ROOT)
}

if (-not $SkipFetch) {
    Write-Host '== [1/3] cargo fetch (project-dev + rust/) ==' -ForegroundColor Cyan
    Push-Location $projectDev
    try {
        & $cargo fetch
        if ($LASTEXITCODE -ne 0) { throw "cargo fetch failed in project-dev (exit $LASTEXITCODE)" }
    }
    finally { Pop-Location }

    Push-Location $rustDir
    try {
        # Independent workspace: uniffi 0.33 runtime + bindgen CLI are fetched here.
        & $cargo fetch
        if ($LASTEXITCODE -ne 0) { throw "cargo fetch failed in rust/ (exit $LASTEXITCODE)" }
    }
    finally { Pop-Location }
}
else {
    Write-Host '== [1/3] cargo fetch skipped ==' -ForegroundColor Yellow
}

if (-not $SkipTargets) {
    Write-Host '== [2/3] rustup target add Android ==' -ForegroundColor Cyan
    & $rustup target add @targets
    if ($LASTEXITCODE -ne 0) { throw "rustup target add failed (exit $LASTEXITCODE)" }
    & $rustup target list --installed
}
else {
    Write-Host '== [2/3] rustup targets skipped ==' -ForegroundColor Yellow
}

if (-not $SkipCargoNdk) {
    Write-Host '== [3/3] cargo install cargo-ndk ==' -ForegroundColor Cyan
    & $cargo install cargo-ndk --locked
    if ($LASTEXITCODE -ne 0) { throw "cargo install cargo-ndk failed (exit $LASTEXITCODE)" }
}
else {
    Write-Host '== [3/3] cargo-ndk skipped ==' -ForegroundColor Yellow
}

Write-Host ''
Write-Host 'done. This script changed only its own process env; Windows builds need no switch-back.' -ForegroundColor Green
Write-Host 'Next: powershell -NoProfile -ExecutionPolicy Bypass -File project-dev/pod-app-android/rust/check-android-env.ps1'
