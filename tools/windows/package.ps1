# Builds opentalk.exe and packs it with its DLLs.
#   tools\windows\package.ps1 [-Out dist]
# Writes OpenTalk-windows-x64.zip and its .sha256. The folder stays in build\windows\OpenTalk for tests.
# Needs what tools/native/build.sh made (run it in Git Bash).
param([string]$Out = "dist")
$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $true
Set-Location "$PSScriptRoot\..\.."
. "$PSScriptRoot\dev_shell.ps1"

$dir = "build\windows\OpenTalk"
if (Test-Path build\windows) { Remove-Item -Recurse -Force build\windows }
New-Item -ItemType Directory $dir, $Out -Force | Out-Null

Push-Location app
try { blood build opentalk.main -o "..\$dir\opentalk.exe" } finally { Pop-Location }
# ot-net.dll is not loaded by the program: OpenTalk puts it into the local speech server's folder
Copy-Item app\ui\vendor\win\runebridge.dll, app\net\vendor\win-x64\libcurl.dll, build\native\loopback\ot-net.dll $dir
# Blood links the shared C runtime. vcruntime140.dll is not part of Windows; Microsoft allows shipping it next to the program.
$crt = Get-Item "$env:VCToolsRedistDir\x64\Microsoft.VC*.CRT\vcruntime140.dll" | Select-Object -First 1
if (-not $crt) { throw "vcruntime140.dll was not found under $env:VCToolsRedistDir" }
Copy-Item $crt $dir
Copy-Item LICENSE "$dir\LICENSE.txt"
Copy-Item THIRD_PARTY_NOTICES.md "$dir\THIRD_PARTY_NOTICES.txt"

# Every DLL a file asks for must be in the folder or belong to Windows. A missing one shows only on a clean PC.
foreach ($file in Get-ChildItem $dir\* -Include *.exe, *.dll) {
    $names = dumpbin /nologo /dependents $file.FullName | Select-String '^\s+(\S+\.(dll|drv))\s*$' | ForEach-Object { $_.Matches[0].Groups[1].Value }
    foreach ($n in $names) {
        if (Test-Path "$dir\$n") { continue }
        if ($n -match '^(vcruntime|msvcp|concrt|mfc|libgcc|libwinpthread|libstdc)') { throw "$($file.Name) needs $n, which Windows does not have" }
        if ($n -notmatch '^(api|ext)-ms-' -and -not (Test-Path "$env:SystemRoot\System32\$n")) { throw "$($file.Name) needs $n" }
    }
}
$ordinals = dumpbin /nologo /exports "$dir\ot-net.dll" | Out-String
foreach ($e in @(@(2, "bind"), @(3, "closesocket"), @(13, "listen"), @(115, "WSAStartup"))) {
    if ($ordinals -notmatch "(?m)^\s+$($e[0])\s+.*\b$($e[1])\b") { throw "ot-net.dll does not export $($e[1]) as $($e[0]), as the servers ask for it" }
}
# Without a console window of its own the program has no standard output either, unless that is redirected: a write then
# fails. Started from a console it sees that console after AttachConsole(ATTACH_PARENT_PROCESS), called before the first
# output; redirected output stays where it goes. The console does not wait for the program (`start /wait` does).
$headers = dumpbin /nologo /headers "$dir\opentalk.exe" | Out-String
if ($headers -notmatch 'subsystem \(Windows GUI\)') { throw "opentalk.exe would open a console window" }

$zip = Join-Path $Out "OpenTalk-windows-x64.zip"
if (Test-Path $zip) { Remove-Item $zip }
Compress-Archive -Path $dir -DestinationPath $zip -CompressionLevel Optimal
$size = (Get-Item $zip).Length
Write-Host "OpenTalk-windows-x64.zip: $size bytes (budget 30,000,000)"
if ($size -gt 30000000) { throw "over the size budget" }
$hash = (Get-FileHash -Algorithm SHA256 $zip).Hash.ToLowerInvariant()
[IO.File]::WriteAllText((Join-Path (Resolve-Path $Out) "OpenTalk-windows-x64.zip.sha256"), "$hash  OpenTalk-windows-x64.zip`n")
