param(
    [Parameter(Mandatory=$true)][string]$Profile,
    [string]$Sdk = (Join-Path $env:LOCALAPPDATA 'OpenIPTV\tizen-studio'),
    [string]$Profiles = (Join-Path $env:LOCALAPPDATA 'OpenIPTV\tizen-studio-data\profile\profiles.xml')
)
$ErrorActionPreference = 'Stop'
$tizenCLI = Join-Path $Sdk 'tools\ide\bin\tizen.bat'
$stage = Join-Path $env:LOCALAPPDATA ('OpenIPTV\build-' + [guid]::NewGuid())
$projectDir = Join-Path $stage 'app'
$packageDir = Join-Path $stage 'package'
$outputDir = Join-Path $env:LOCALAPPDATA 'OpenIPTV\tv-app-out'
New-Item -ItemType Directory -Force -Path $stage, $packageDir, $outputDir | Out-Null
Push-Location $stage
try {
    $prepareArgs = @((Join-Path $PSScriptRoot 'prepare.py'), $projectDir)
    if (Get-Command py -ErrorAction SilentlyContinue) { & py -3 @prepareArgs }
    else { & python @prepareArgs }
    if ($LASTEXITCODE) { throw 'Could not stage widget assets' }
    & $tizenCLI cli-config ('"profiles.path=' + $Profiles + '"')
    if ($LASTEXITCODE) { throw 'Tizen profile configuration failed' }
    & $tizenCLI build-web -- $projectDir
    if ($LASTEXITCODE) { throw 'Tizen web build failed' }
    & $tizenCLI package -t wgt -s $Profile -o $packageDir -- (Join-Path $projectDir '.buildResult')
    if ($LASTEXITCODE) { throw 'Tizen package signing failed' }
    Copy-Item -LiteralPath (Join-Path $packageDir 'OpenIPTV.wgt') -Destination $outputDir -Force
    Write-Output (Join-Path $outputDir 'OpenIPTV.wgt')
} finally {
    Pop-Location
    Remove-Item -LiteralPath $stage -Recurse -Force
}
