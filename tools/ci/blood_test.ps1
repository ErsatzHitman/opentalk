# Runs the Blood tests on Windows with the Visual Studio environment and the vendored DLLs.
#   tools\ci\blood_test.ps1 [PACKAGES ...]     default: all whose tests Windows can run
$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $true
Set-Location "$PSScriptRoot\..\.."
. "$PSScriptRoot\..\windows\dev_shell.ps1"
$folders = "$PWD\app\ui\vendor\win", "$PWD\app\net\vendor\win-x64"
$env:PATH = ($folders -join ";") + ";$env:PATH"
# Blood starts most tests with only the system folders in PATH, and without the DLLs they end with 0xC0000135. The test
# programs lie in new temporary folders, so System32 is the one place left. Only a machine of GitHub's, which is thrown
# away after the job, gets them there; elsewhere those tests fail unless the DLLs are put there by hand.
if ($env:RUNNER_ENVIRONMENT -eq "github-hosted") {
    foreach ($dll in Get-ChildItem $folders -Filter *.dll) {
        $to = "$env:SystemRoot\System32\$($dll.Name)"
        if (Test-Path $to) { throw "$to is there already: the tests would not run with our own library" }
        Copy-Item $dll.FullName $to
    }
} else { Write-Warning "Tests that need runebridge.dll or libcurl.dll fail here unless both are in System32" }
$packages = if ($args) { $args } else { (python tools\ci\test_packages.py windows) -split " " }
# These draw with Rune. The runners have no graphics driver, so Direct3D's software renderer WARP does it, and each of these
# tests first waits until Rune's largest shader is compiled, which takes WARP many times what a driver needs. Rune gives its
# own such tests up to 300 seconds. The times are printed, so that this limit can come down to what they need.
$draw = @($packages | Where-Object { $_ -in "lookdraw", "pilldraw", "visual" })
$rest = @($packages | Where-Object { $_ -notin $draw })
foreach ($dll in "d3d10warp.dll", "d3dcompiler_47.dll") { "$dll $((Get-Item "$env:SystemRoot\System32\$dll").VersionInfo.ProductVersion)" }
Set-Location app
$PSNativeCommandUseErrorActionPreference = $false # the second run also comes after a failure of the first
$bad = $false
if ($rest) { blood test @rest; if ($LASTEXITCODE) { $bad = $true } }
if ($draw) { blood test @draw --timeout 120 --slowest 50; if ($LASTEXITCODE) { $bad = $true } }
if ($bad) { exit 1 }
