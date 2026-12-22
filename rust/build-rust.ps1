# Pod App Android: build pod-core for Android and generate UniFFI Kotlin bindings.
#
# Two steps (android/05-UniFFI reference, section 4.3):
#   1) cargo ndk -t <abi>... -o <jniLibs> build --manifest-path <pod-core>/Cargo.toml --features ffi [--release]
#   2) cargo run -- generate <libpod_core.so> --crate pod_core --language kotlin
#        --out-dir <kotlinOut> --no-format --config <rust>/uniffi-global.toml
#
# Notes:
#   - .so and generated Kotlin are build artifacts and must NOT be committed
#     (pod-app-android/.gitignore already excludes app/src/main/jniLibs and com/pod/core).
#   - Kotlin config is pod-core/uniffi.toml (single source of truth); this script only
#     locates the crate root through rust/uniffi-global.toml ([crate-roots]).
#   - uniffi runtime (pod-core) and uniffi-bindgen-android are pinned to the same "=0.33.0".
#   - Prerequisites: `rustup target add aarch64-linux-android x86_64-linux-android`,
#     `cargo install cargo-ndk --locked`, and a pinned ANDROID_NDK_HOME (CI requirement).
#
# Usage (any working directory):
#   pwsh -File project-dev/pod-app-android/rust/build-rust.ps1
#   pwsh -File ... -Configuration debug -Abis arm64-v8a
#   pwsh -File ... -SkipBuild -KotlinOutDir <tmp dir>   # regenerate bindings only
#   pwsh -File ... -SkipBindings                        # .so only

[CmdletBinding()]
param(
    [ValidateSet('release', 'debug')]
    [string]$Configuration = 'release',

    [string[]]$Abis = @('arm64-v8a', 'x86_64'),

    # Default: project-dev/pod-app-android/app/src/main/jniLibs
    [string]$JniLibsDir = '',

    # Default: project-dev/pod-app-android/app/src/main/java
    # Generated file lands in <dir>/com/pod/core/pod_core.kt.
    [string]$KotlinOutDir = '',

    # Optional CARGO_TARGET_DIR override (shared/CI target cache); empty = keep current env.
    [string]$TargetDir = '',

    [switch]$SkipBuild,
    [switch]$SkipBindings
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$rustDir = $PSScriptRoot
$podAppAndroid = Split-Path -Parent $rustDir
$projectDev = Split-Path -Parent $podAppAndroid
$podCore = Join-Path $projectDev 'pod-core'
$podCoreManifest = Join-Path $podCore 'Cargo.toml'
$globalConfig = Join-Path $rustDir 'uniffi-global.toml'

if (-not (Test-Path $podCoreManifest)) { throw "pod-core Cargo.toml not found: $podCoreManifest" }
if (-not (Test-Path $globalConfig)) { throw "uniffi global config not found: $globalConfig" }
if (-not $JniLibsDir) { $JniLibsDir = Join-Path $podAppAndroid 'app\src\main\jniLibs' }
if (-not $KotlinOutDir) { $KotlinOutDir = Join-Path $podAppAndroid 'app\src\main\java' }
if ($TargetDir) { $env:CARGO_TARGET_DIR = $TargetDir }

$abiTriples = @{
    'arm64-v8a'   = 'aarch64-linux-android'
    'armeabi-v7a' = 'armv7-linux-androideabi'
    'x86_64'      = 'x86_64-linux-android'
    'x86'         = 'i686-linux-android'
}

Write-Host '[1/3] checking toolchain ...' -ForegroundColor Cyan
$cargo = (Get-Command cargo -ErrorAction SilentlyContinue)
if (-not $cargo) { throw 'cargo not found: install Rust (pod-core/rust-toolchain.toml targets stable).' }
foreach ($abi in $Abis) {
    if (-not $abiTriples.ContainsKey($abi)) { throw "unknown ABI: $abi (supported: $($abiTriples.Keys -join ', '))" }
}
if (-not $SkipBuild) {
    if (-not (Get-Command cargo-ndk -ErrorAction SilentlyContinue)) {
        throw 'cargo-ndk not found: cargo install cargo-ndk --locked (android/05 sec. 4.6).'
    }
    $installedTargets = & rustup target list --installed 2>$null
    foreach ($abi in $Abis) {
        $triple = $abiTriples[$abi]
        if ($installedTargets -notcontains $triple) { throw "missing rust target ${triple}: rustup target add ${triple}" }
    }
    if (-not $env:ANDROID_NDK_HOME) {
        Write-Warning 'ANDROID_NDK_HOME is not set: cargo-ndk will auto-detect the NDK; CI must pin it (android/05 sec. 4.6).'
    }
}
Write-Host ("  cargo       : {0}" -f $cargo.Source)
Write-Host ("  profile     : {0}" -f $Configuration)
Write-Host ("  abis        : {0}" -f ($Abis -join ', '))
Write-Host ("  jniLibs dir : {0}" -f $JniLibsDir)
Write-Host ("  kotlin out  : {0}" -f $KotlinOutDir)

if (-not $SkipBuild) {
    Write-Host '[2/3] cargo ndk build -p pod-core --features ffi ...' -ForegroundColor Cyan
    $cargoNdkArgs = @('ndk')
    foreach ($abi in $Abis) { $cargoNdkArgs += @('-t', $abi) }
    $cargoNdkArgs += @('-o', $JniLibsDir, 'build', '--manifest-path', $podCoreManifest, '--features', 'ffi')
    if ($Configuration -eq 'release') { $cargoNdkArgs += '--release' }

    Push-Location $podCore
    try {
        & cargo @cargoNdkArgs
        if ($LASTEXITCODE -ne 0) { throw "cargo ndk build failed (exit $LASTEXITCODE)" }
    }
    finally { Pop-Location }
}
else {
    Write-Host '[2/3] skipped .so build (-SkipBuild)' -ForegroundColor Yellow
}

if (-not $SkipBindings) {
    Write-Host '[3/3] generating Kotlin bindings ...' -ForegroundColor Cyan
    $primarySo = Join-Path (Join-Path $JniLibsDir $Abis[0]) 'libpod_core.so'
    if (-not (Test-Path $primarySo)) {
        throw "native library not found: $primarySo (build first, or pass -JniLibsDir)."
    }

    # Run inside this crate directory so the bindgen process cwd is a cargo package
    # (uniffi 0.33 always adds a cargo-metadata layer; the [crate-roots] config layer
    # then locates pod-core/uniffi.toml explicitly).
    Push-Location $rustDir
    try {
        & cargo run -- generate $primarySo --crate pod_core --language kotlin --out-dir $KotlinOutDir --no-format --config $globalConfig
        if ($LASTEXITCODE -ne 0) { throw "uniffi bindgen failed (exit $LASTEXITCODE)" }
    }
    finally { Pop-Location }

    $generated = Join-Path $KotlinOutDir 'com\pod\core\pod_core.kt'
    if (-not (Test-Path $generated)) {
        throw "generated bindings not found: $generated (check package_name in pod-core/uniffi.toml)."
    }
    Write-Host ("  generated: {0}" -f $generated)
}
else {
    Write-Host '[3/3] skipped Kotlin bindings (-SkipBindings)' -ForegroundColor Yellow
}

Write-Host 'artifacts:' -ForegroundColor Cyan
foreach ($abi in $Abis) {
    $so = Join-Path (Join-Path $JniLibsDir $abi) 'libpod_core.so'
    if (Test-Path $so) {
        Write-Host ("  {0,-12} {1,10:N0} bytes  {2}" -f $abi, (Get-Item $so).Length, $so)
    }
    else {
        Write-Host ("  {0,-12} (missing)" -f $abi) -ForegroundColor Yellow
    }
}
Write-Host 'done. Gradle still needs: jniLibs source set, generated Kotlin source dir, JNA aar (android/05 sec. 4.4).'
