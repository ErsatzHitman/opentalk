# Runs the Blood tests on Windows with the Visual Studio environment and the vendored DLLs.
#   tools\ci\blood_test.ps1 [PACKAGES ...]
$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $true
Set-Location "$PSScriptRoot\..\.."
. tools\windows\dev_shell.ps1
$env:PATH = "$PWD\app\ui\vendor\win;$PWD\app\net\vendor\win-x64;$env:PATH"
Set-Location app
blood test @args
