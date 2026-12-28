# The twin of selftest.sh for Windows: runs `opentalk.exe --selftest` and needs exit code 0 and "selftest ok".
#   tools\ci\selftest.ps1 PROGRAM
# The program has no console, so its output is caught in files.
param([Parameter(Mandatory)][string]$Program)
$ErrorActionPreference = "Stop"
$tmp = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid())
New-Item -ItemType Directory "$tmp\home" | Out-Null
$env:OPENTALK_HOME = "$tmp\home"; $env:OPENTALK_SELFTEST_OUT = "$tmp\log.txt"
$p = Start-Process $Program -ArgumentList "--selftest" -PassThru -RedirectStandardOutput "$tmp\out.txt" -RedirectStandardError "$tmp\err.txt"
$null = $p.Handle # without this PowerShell forgets the exit code
$done = $p.WaitForExit(120000)
if (-not $done) { $p.Kill() }
$text = foreach ($f in "out.txt", "err.txt", "log.txt") { if (Test-Path "$tmp\$f") { Get-Content "$tmp\$f" } }
$text
Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
if (-not $done) { throw "still running after 120 s" }
if ($p.ExitCode -ne 0) { throw "exit code $($p.ExitCode)" }
if ($text -notcontains "selftest ok") { throw "no 'selftest ok'" }
