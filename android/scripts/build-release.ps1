param(
    [string]$KeystorePath = $env:ANDROID_KEYSTORE_PATH,
    [string]$VersionCode,
    [string]$VersionName
)

$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    throw 'Set ANDROID_KEYSTORE_PATH or pass -KeystorePath.'
}
$env:ANDROID_KEYSTORE_PATH = (Resolve-Path -LiteralPath $KeystorePath).Path
if (-not (Test-Path -LiteralPath $env:ANDROID_KEYSTORE_PATH -PathType Leaf)) {
    throw 'ANDROID_KEYSTORE_PATH must refer to a keystore file.'
}
foreach ($name in @('ANDROID_KEYSTORE_PASSWORD', 'ANDROID_KEY_ALIAS', 'ANDROID_KEY_PASSWORD')) {
    if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name))) {
        throw "Set $name before building the release."
    }
}
$gradleArgs = @('--no-daemon', ':app:assembleRelease', ':app:bundleRelease')
if ($VersionCode) { $gradleArgs += "-PversionCode=$VersionCode" }
if ($VersionName) { $gradleArgs += "-PversionName=$VersionName" }
Push-Location (Join-Path $PSScriptRoot '..')
try {
    & .\gradlew.bat @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw "Release build failed (exit $LASTEXITCODE)." }
} finally {
    Pop-Location
}
