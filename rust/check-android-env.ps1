# Pod App Android: verify the local environment for pod-core Android builds (read-only).
#
# Checks:
#   1) Rust toolchain + android targets (rustup target list --installed)
#   2) cargo-ndk availability and version
#   3) ANDROID_NDK_HOME / NDK presence
#   4) version lock: pod-core uniffi == uniffi-bindgen-android uniffi ("=0.33.0")
#   5) pod-core manifest: ffi feature + crate-type ["lib", "cdylib"] + optional uniffi
#   6) pod-core/uniffi.toml: package_name / cdylib_name / android / omit_checksums
#
# Exit code: 0 = all good, 1 = at least one blocker. Writes nothing.
#
# Usage:
#   pwsh -File project-dev/pod-app-android/rust/check-android-env.ps1

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$rustDir = $PSScriptRoot
$podAppAndroid = Split-Path -Parent $rustDir
$projectDev = Split-Path -Parent $podAppAndroid
$podCore = Join-Path $projectDev 'pod-core'
$podCoreManifest = Join-Path $podCore 'Cargo.toml'
$podCoreUniffiToml = Join-Path $podCore 'uniffi.toml'
$bindgenManifest = Join-Path $rustDir 'Cargo.toml'

$failures = New-Object System.Collections.Generic.List[string]

function Report-Ok([string]$Message) { Write-Host ("  [ok]   {0}" -f $Message) -ForegroundColor Green }
function Report-Warn([string]$Message) { Write-Host ("  [warn] {0}" -f $Message) -ForegroundColor Yellow }
function Report-Fail([string]$Message) {
    Write-Host ("  [fail] {0}" -f $Message) -ForegroundColor Red
    $script:failures.Add($Message)
}

Write-Host '== Rust toolchain ==' -ForegroundColor Cyan
if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) {
    Report-Fail 'cargo not found (install Rust; pod-core/rust-toolchain.toml targets stable)'
}
else {
    Report-Ok ("cargo {0} ({1})" -f (& cargo --version), (Get-Command cargo).Source)
    Report-Ok ("rustc {0}" -f (& rustc --version))
}

Write-Host '== Android rust targets ==' -ForegroundColor Cyan
$expectedTargets = @('aarch64-linux-android', 'x86_64-linux-android')
$installedTargets = @()
if (Get-Command rustup -ErrorAction SilentlyContinue) {
    $installedTargets = @(& rustup target list --installed 2>$null)
}
foreach ($triple in $expectedTargets) {
    if ($installedTargets -contains $triple) { Report-Ok "target $triple installed" }
    else { Report-Fail "target $triple missing: rustup target add $triple" }
}

Write-Host '== cargo-ndk ==' -ForegroundColor Cyan
if (Get-Command cargo-ndk -ErrorAction SilentlyContinue) {
    Report-Ok ("cargo-ndk {0}" -f (& cargo ndk --version 2>$null | Select-Object -First 1))
}
else {
    Report-Fail 'cargo-ndk not found: cargo install cargo-ndk --locked'
}

Write-Host '== Android NDK ==' -ForegroundColor Cyan
if ($env:ANDROID_NDK_HOME) {
    if (Test-Path $env:ANDROID_NDK_HOME) { Report-Ok ("ANDROID_NDK_HOME = {0}" -f $env:ANDROID_NDK_HOME) }
    else { Report-Fail ("ANDROID_NDK_HOME points to a missing directory: {0}" -f $env:ANDROID_NDK_HOME) }
}
else {
    Report-Warn 'ANDROID_NDK_HOME not set: cargo-ndk auto-detects the NDK; CI must pin it (android/05 sec. 4.6)'
}

Write-Host '== uniffi version lock ==' -ForegroundColor Cyan
if (-not (Test-Path $podCoreManifest)) { Report-Fail "missing $podCoreManifest" }
if (-not (Test-Path $bindgenManifest)) { Report-Fail "missing $bindgenManifest" }
if ((Test-Path $podCoreManifest) -and (Test-Path $bindgenManifest)) {
    $versionPattern = 'uniffi\s*=\s*\{[^\}]*version\s*=\s*"([^"]+)"'
    # NOTE: manifests are UTF-8 (Chinese comments); read explicitly as UTF-8 so the script
    # works identically under Windows PowerShell 5.1 (ANSI default) and PowerShell 7+.
    $coreVersion = [regex]::Match((Get-Content $podCoreManifest -Raw -Encoding UTF8), $versionPattern).Groups[1].Value
    $bindgenVersion = [regex]::Match((Get-Content $bindgenManifest -Raw -Encoding UTF8), $versionPattern).Groups[1].Value
    if (-not $coreVersion) { Report-Fail 'pod-core/Cargo.toml: cannot find uniffi version' }
    elseif (-not $bindgenVersion) { Report-Fail 'rust/Cargo.toml: cannot find uniffi version' }
    elseif ($coreVersion -ne $bindgenVersion) {
        Report-Fail ("uniffi version mismatch: pod-core={0}, bindgen={1} (must be identical)" -f $coreVersion, $bindgenVersion)
    }
    elseif (-not $coreVersion.StartsWith('=')) {
        Report-Warn ("uniffi version is not pinned with '=': {0}" -f $coreVersion)
    }
    else {
        Report-Ok ("uniffi pinned to {0} on both sides" -f $coreVersion)
    }
}

Write-Host '== pod-core manifest (ffi feature / crate-type) ==' -ForegroundColor Cyan
if (Test-Path $podCoreManifest) {
    $manifest = Get-Content $podCoreManifest -Raw -Encoding UTF8
    if ($manifest -match 'ffi\s*=\s*\[\s*"dep:uniffi"\s*\]') { Report-Ok 'feature ffi = ["dep:uniffi"]' }
    else { Report-Fail 'pod-core/Cargo.toml: feature ffi = ["dep:uniffi"] not found' }
    if ($manifest -match 'optional\s*=\s*true') { Report-Ok 'uniffi declared optional' }
    else { Report-Fail 'pod-core/Cargo.toml: uniffi is not optional' }
    if ($manifest -match 'crate-type\s*=\s*\[[^\]]*"cdylib"') { Report-Ok 'crate-type includes cdylib' }
    else { Report-Fail 'pod-core/Cargo.toml: crate-type missing cdylib' }
}

Write-Host '== pod-core/uniffi.toml ==' -ForegroundColor Cyan
if (-not (Test-Path $podCoreUniffiToml)) { Report-Fail "missing $podCoreUniffiToml" }
else {
    $uniffiToml = Get-Content $podCoreUniffiToml -Raw -Encoding UTF8
    $expected = @(
        @{ Key = 'package_name'; Value = 'com.pod.core' },
        @{ Key = 'cdylib_name'; Value = 'pod_core' },
        @{ Key = 'android'; Value = 'true' },
        @{ Key = 'omit_checksums'; Value = 'false' }
    )
    foreach ($item in $expected) {
        $pattern = ('(?m)^\s*{0}\s*=\s*"?{1}"?\s*$' -f [regex]::Escape($item.Key), [regex]::Escape($item.Value))
        if ($uniffiToml -match $pattern) { Report-Ok ("{0} = {1}" -f $item.Key, $item.Value) }
        else { Report-Fail ("uniffi.toml: expected {0} = {1}" -f $item.Key, $item.Value) }
    }
}

Write-Host ''
if ($failures.Count -eq 0) {
    Write-Host 'environment OK: build-rust.ps1 can run.' -ForegroundColor Green
    exit 0
}
Write-Host ("environment NOT ready: {0} blocker(s)" -f $failures.Count) -ForegroundColor Red
foreach ($failure in $failures) { Write-Host ("  - {0}" -f $failure) -ForegroundColor Red }
exit 1
