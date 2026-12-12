# Run with PowerShell 7 on Windows after :app:assembleRelease.
param(
    [string]$Sdk = "$env:LOCALAPPDATA\Android\Sdk",
    [ValidateSet("app", "snap")][string]$Module = "app",
    [string]$Output
)
$ErrorActionPreference = "Stop"
$tools = Join-Path $Sdk "build-tools\36.0.0"
$release = Join-Path $PSScriptRoot "..\$Module\build\outputs\apk\release"
$inputApk = Join-Path $release "$Module-release-unsigned.apk"
if (!$Output) {
    $filename = if ($Module -eq "snap") { "Murmur-Key.apk" } else { "Murmur-Beta.apk" }
    $Output = Join-Path $release $filename
}
if (!(Test-Path -LiteralPath $inputApk)) { throw "Build the release APK first." }
$folder = Join-Path $env:LOCALAPPDATA "Murmur\AndroidBetaSigning"
$store = Join-Path $folder "beta.p12"
$credential = Join-Path $folder "password.dpapi"
New-Item -Path $folder -ItemType Directory -Force | Out-Null
if (!(Test-Path -LiteralPath $credential)) {
    if (Test-Path -LiteralPath $store) { throw "Restore the signing credential before proceeding." }
    $secret = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    ConvertTo-SecureString -String $secret -AsPlainText -Force | ConvertFrom-SecureString |
        Set-Content -LiteralPath $credential -NoNewline
}
$password = Get-Content -LiteralPath $credential -Raw | ConvertTo-SecureString
try {
    $env:MURMUR_BETA_STORE_PASSWORD = [Net.NetworkCredential]::new("", $password).Password
    if (!(Test-Path -LiteralPath $store)) {
        & keytool.exe -genkeypair -keystore $store -storetype PKCS12 -alias murmur-beta -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Murmur Android Beta" -storepass:env MURMUR_BETA_STORE_PASSWORD
        if ($LASTEXITCODE) { throw "Key generation failed." }
    }
    & "$tools\zipalign.exe" -c -P 16 4 $inputApk
    if ($LASTEXITCODE) { throw "APK is not aligned." }
    & "$tools\apksigner.bat" sign --ks $store --ks-pass env:MURMUR_BETA_STORE_PASSWORD --v4-signing-enabled false --out $Output $inputApk
    if ($LASTEXITCODE) { throw "Signing failed." }
} finally {
    Remove-Item Env:MURMUR_BETA_STORE_PASSWORD -ErrorAction SilentlyContinue
}
& "$tools\apksigner.bat" verify --verbose --print-certs $Output
if ($LASTEXITCODE) { throw "Signature verification failed." }
