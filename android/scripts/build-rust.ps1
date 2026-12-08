# Developer convenience only: Gradle does NOT call this script; the BuildRustJni task runs `cargo ndk` directly.
# Usage: scripts\build-rust.ps1 [-OutDir <dir>] [-Abis arm64-v8a,x86_64]
param(
    [string]$OutDir = (Join-Path $PSScriptRoot '..\rust\jniLibs'),
    [string[]]$Abis = @('arm64-v8a', 'x86_64')
)
$ErrorActionPreference = 'Stop'
# Extra PATH entries (e.g. a mingw-w64 bin dir providing dlltool on a windows-gnu host) via OPENTALK_RUST_EXTRA_PATH.
$extra = if ($env:OPENTALK_RUST_EXTRA_PATH) { "$env:OPENTALK_RUST_EXTRA_PATH;" } else { '' }
$env:PATH = "$HOME\.cargo\bin;$extra$env:PATH"
if (-not $env:ANDROID_HOME) { throw 'Set ANDROID_HOME to your Android SDK directory.' }
if (-not $env:ANDROID_NDK_HOME) { $env:ANDROID_NDK_HOME = Join-Path $env:ANDROID_HOME 'ndk\28.2.13676358' }
$targets = @()
foreach ($a in $Abis) { $targets += @('-t', $a) }
Push-Location (Join-Path $PSScriptRoot '..\rust')
try { cargo ndk @targets -o $OutDir build --release } finally { Pop-Location }
