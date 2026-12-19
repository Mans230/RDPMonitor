# Build a portable release without copying runtime state or development files.
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'build.cmd') test
if ($LASTEXITCODE -ne 0) { throw 'Desktop build or checks failed.' }

$bin = Join-Path $PSScriptRoot 'bin'
$exe = Join-Path $bin 'Release\2.1.0\RDPMonitor.exe'
$manifest = [xml](Get-Content -LiteralPath (Join-Path $PSScriptRoot 'app.manifest') -Raw)
$version = [System.Diagnostics.FileVersionInfo]::GetVersionInfo($exe).FileVersion
if ($version -ne $manifest.assembly.assemblyIdentity.version) {
    throw "RDPMonitor.exe version $version does not match app.manifest. Check AssemblyVersion and rebuild."
}
$zip = Join-Path $bin 'RDPMonitor-Windows-x64.zip'
$files = @(
    $exe
    (Join-Path $PSScriptRoot 'README.md')
    (Join-Path $PSScriptRoot '..\LICENSE')
    (Join-Path $PSScriptRoot 'Fonts\Geist-OFL.txt')
    (Join-Path $PSScriptRoot 'Fonts\GeistMono-OFL.txt')
)
$work = Join-Path $PSScriptRoot ("..\test-runtime\windows\package-" + [Guid]::NewGuid().ToString("N"))
$stage = (New-Item -ItemType Directory -Path $work -Force).FullName
$candidate = Join-Path $stage 'RDPMonitor-Windows-x64.zip'
$extracted = Join-Path $stage 'extracted'
Compress-Archive -LiteralPath $files -DestinationPath $candidate -CompressionLevel Optimal
Add-Type -AssemblyName System.IO.Compression.FileSystem
[IO.Compression.ZipFile]::ExtractToDirectory($candidate, $extracted)
foreach ($file in $files) {
    $copy = Join-Path $extracted ([IO.Path]::GetFileName($file))
    if ((Get-FileHash -LiteralPath $file).Hash -ne (Get-FileHash -LiteralPath $copy).Hash) {
        throw "Archive verification failed for $file"
    }
}
$check = Start-Process -FilePath (Join-Path $extracted 'RDPMonitor.exe') -WorkingDirectory $extracted -ArgumentList '--self-test' -WindowStyle Hidden -PassThru
if (-not $check.WaitForExit(30000)) { $check.Kill(); throw 'Desktop self-test timed out.' }
if ($check.ExitCode -ne 0) { throw "Desktop self-test failed ($($check.ExitCode))." }
Write-Output 'Extracted desktop self-test passed.'
if (Test-Path -LiteralPath $zip) { [IO.File]::Replace($candidate, $zip, (Join-Path $stage 'previous.zip')) }
else { [IO.File]::Move($candidate, $zip) }
$hash = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
"$hash  RDPMonitor-Windows-x64.zip" | Set-Content -LiteralPath "$zip.sha256" -Encoding ASCII
Write-Output "Portable desktop build $version at $zip"
Write-Output "SHA-256 $hash"
