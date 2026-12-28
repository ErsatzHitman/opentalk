# Dot-source this: gives the session Visual Studio's x64 compiler settings (LIB, INCLUDE, VCToolsRedistDir) and LLVM.
#   . tools\windows\dev_shell.ps1
$ErrorActionPreference = "Stop"
if (-not $env:VCToolsRedistDir) {
    $vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
    $vs = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (-not $vs) { throw "Visual Studio Build Tools with the C++ workload are not installed" }
    Import-Module "$vs\Common7\Tools\Microsoft.VisualStudio.DevShell.dll"
    Enter-VsDevShell -VsInstallPath $vs -SkipAutomaticLocation -DevCmdArguments "-arch=amd64 -host_arch=amd64" | Out-Null
}
# Before Visual Studio's own Clang, which may lack lld-link
if (Test-Path "$env:ProgramFiles\LLVM\bin\lld-link.exe") { $env:PATH = "$env:ProgramFiles\LLVM\bin;$env:PATH" }
clang --version | Select-Object -First 1
$env:BLOOD_CPU = "x86-64" # the default needs AVX2, which PCs before 2013 and some newer Pentiums lack
