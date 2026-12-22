param([Parameter(Mandatory)][ValidateRange(1,2100000000)][int]$BuildNumber)
$ErrorActionPreference = 'Stop'
$dir = Join-Path $env:LOCALAPPDATA 'SightLine'
$tools = Join-Path $env:LOCALAPPDATA 'Android\Sdk\build-tools\36.0.0'
$release = Join-Path $PSScriptRoot 'app\build\outputs\apk\release'
$metadata = Get-Content (Join-Path $release 'output-metadata.json') -Raw | ConvertFrom-Json
$item = $metadata.elements[0]
if ($metadata.applicationId -ne 'dev.sightline' -or $item.versionCode -ne $BuildNumber) {
    throw 'Check the release package and build number.'
}
$apk = Join-Path $PSScriptRoot "SightLine-$BuildNumber.apk"
$inputApk = Join-Path $release $item.outputFile
$password = Get-Content (Join-Path $dir 'release.dpapi') | ConvertTo-SecureString
try {
    $env:SL_STORE_PASS = [System.Net.NetworkCredential]::new('', $password).Password
    & "$tools\apksigner.bat" sign --ks "$dir\release.p12" --ks-key-alias sightline --ks-pass env:SL_STORE_PASS --v4-signing-enabled false --out $apk $inputApk
    if ($LASTEXITCODE) { throw 'Signing failed' }
} finally {
    Remove-Item Env:SL_STORE_PASS -ErrorAction SilentlyContinue
}
& "$tools\apksigner.bat" verify --verbose --print-certs $apk
if ($LASTEXITCODE) { throw 'Signature verification failed' }
& "$tools\zipalign.exe" -c -P 16 4 $apk
if ($LASTEXITCODE) { throw 'Alignment verification failed' }
Get-FileHash $apk -Algorithm SHA256 | Format-List
