# Installs the Blood toolchain on Windows, checked against the hashes below. The twin of install_blood.sh.
#   tools\ci\install_blood.ps1
$ErrorActionPreference = "Stop"
$version = "0.0.25"
$zipSum = "5a1b0c39c73243f5371d05e60f9f9880255f1d8e3b5069a86c4c77f4bf81b914"
$installerSum = "d9d321a1b85fa34f6dd2ba8ebcf2ab4229d657381c043e84cebd7d6b281574df"

function Get-Checked($url, $sum, $file) {
    Invoke-WebRequest -Uri $url -OutFile $file -MaximumRetryCount 4 -RetryIntervalSec 5
    $got = (Get-FileHash -Algorithm SHA256 $file).Hash.ToLowerInvariant()
    if ($got -ne $sum) { Remove-Item $file; throw "wrong SHA-256 for ${url}: $got, expected $sum" }
}

$tmp = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid())
New-Item -ItemType Directory $tmp | Out-Null
$name = "blood-$version-windows-x86_64.zip"
Get-Checked "https://github.com/anomalyco/blood/releases/download/v$version/$name" $zipSum "$tmp\$name"
Get-Checked "https://raw.githubusercontent.com/anomalyco/blood/v$version/tools/install/install.ps1" $installerSum "$tmp\install.ps1"
[IO.File]::WriteAllText("$tmp\SHA256SUMS.txt", "$zipSum  $name`n")
$root = "$env:LOCALAPPDATA\Programs\Blood"
& "$tmp\install.ps1" -Version $version -ArchivePath "$tmp\$name" -ChecksumsPath "$tmp\SHA256SUMS.txt" -InstallRoot $root -NoPathUpdate -SkipDoctor
Remove-Item -Recurse -Force $tmp
if ($env:GITHUB_PATH) { "$root\bin" >> $env:GITHUB_PATH }
& "$root\bin\blood.exe" --version
if ($LASTEXITCODE -ne 0) { throw "blood does not run" }
