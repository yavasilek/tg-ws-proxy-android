# Local Windows signing. Gradle and CI never receive release passwords.
param(
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version,
    [Parameter(Mandatory)][ValidateRange(144,2147483647)][int]$Code,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [string]$KeyDirectory = "$env:LOCALAPPDATA\TGWS-Signing"
)
$ErrorActionPreference = 'Stop'
$temp = $null
$root = Split-Path $PSScriptRoot -Parent
Push-Location $root
try {
    $revision = git rev-parse HEAD
    if ($LASTEXITCODE -or (git status --porcelain -- app src Cargo.lock Cargo.toml tools gradle)) {
        throw 'Commit the release inputs before signing.'
    }
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
    $bt = "$sdk\build-tools\36.0.0"
    $strip = "$sdk\ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe"
    $source = 'app\build\outputs\apk\universal\release\app-universal-release-unsigned.apk'
    $output = Join-Path $OutputDirectory "tg-ws-proxy-android-$Version-universal.apk"
    if (Test-Path -LiteralPath $output) { throw 'Refusing to overwrite an existing APK.' }
    $temp = "$output.$([guid]::NewGuid()).apk"
    $rotate = $Code -ge 145
    if (($Code -eq 144 -and $Version -ne '1.3.14') -or ($rotate -and [version]$Version -lt [version]'1.3.15')) {
        throw 'Unexpected release version.'
    }
    $options = @('sign','--v1-signing-enabled','true','--v2-signing-enabled','true',
        '--v3-signing-enabled','true','--v4-signing-enabled','false','--out',$temp)
    $keys = @('legacy')
    if ($rotate) {
        $keys += 'production'
        $options += @('--rotation-min-sdk-version','33','--lineage',"$KeyDirectory\lineage.bin")
    }
    try {
        foreach ($id in $keys) {
            $sec = Get-Content -LiteralPath "$KeyDirectory\$id.dpapi" | ConvertTo-SecureString
            [Environment]::SetEnvironmentVariable("TGWS_$id",[Net.NetworkCredential]::new('',$sec).Password,'Process')
            if ($id -eq 'production') { $options += '--next-signer' }
            $options += @('--ks',"$KeyDirectory\$id.p12",'--ks-pass',"env:TGWS_$id")
        }
        & "$bt\apksigner.bat" @options $source
        if ($LASTEXITCODE) { throw 'Signing failed.' }
    } finally {
        foreach ($id in $keys) { [Environment]::SetEnvironmentVariable("TGWS_$id",$null,'Process') }
    }
    python tools/check_release.py $temp $bt $revision $Version $Code --strip $strip
    if ($LASTEXITCODE) { throw 'Verification failed.' }
    Move-Item -LiteralPath $temp -Destination $output
} finally {
    if ($temp -and (Test-Path -LiteralPath $temp)) { Remove-Item -LiteralPath $temp }
    Pop-Location
}
