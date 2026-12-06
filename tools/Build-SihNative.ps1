#requires -Version 5.1
[CmdletBinding()]
param(
    [switch]$Offline,
    [string]$GradleCache = ''
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$previous = $env:GRADLE_USER_HOME
$previousLoopback = $env:SIH_OPENAL_LOOPBACK
$clientVersion = ((Get-Content -LiteralPath (Join-Path $root 'gradle.properties') | Where-Object { $_ -match '^mod_version=' } | Select-Object -First 1) -split '=', 2)[1].Trim()
if ($clientVersion -notmatch '^[0-9]+\.[0-9]+\.[0-9]+[A-Za-z0-9.\-]*$') { throw 'Invalid client version in gradle.properties.' }
try {
    $env:GRADLE_USER_HOME = if ($GradleCache) { [IO.Path]::GetFullPath($GradleCache) } else { Join-Path $root '.gradle/melon-validation-cache' }
    $env:SIH_OPENAL_LOOPBACK = '1'
    $arguments = @('--no-daemon')
    if ($Offline) { $arguments += '--offline' }
    $gradle = Join-Path $root 'gradlew.bat'
    if ($Offline) {
        $cachedDistribution = Get-ChildItem -LiteralPath (Join-Path $root '.gradle/melon-validation-cache/wrapper/dists/gradle-9.7.0-bin') -Filter 'gradle.bat' -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cachedDistribution) { $gradle = $cachedDistribution.FullName }
    }
    Push-Location $root
    try {
        & $gradle -p sih-core build @arguments
        if ($LASTEXITCODE -ne 0) { throw 'SIH Core build failed.' }
        & $gradle build "-Pmod_version=$clientVersion" @arguments
        if ($LASTEXITCODE -ne 0) { throw 'SIH client build failed.' }
    } finally { Pop-Location }
} finally {
    $env:GRADLE_USER_HOME = $previous
    $env:SIH_OPENAL_LOOPBACK = $previousLoopback
}
