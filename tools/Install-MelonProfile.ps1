#requires -Version 5.1
[CmdletBinding(SupportsShouldProcess, ConfirmImpact = 'Medium')]
param(
    [string]$RuntimeJar = (Join-Path $PSScriptRoot '../releases/0.7.1-rc.2/speakersinheads-0.7.1-rc.2.jar'),
    [switch]$AllowPrereleaseOfInstalledVersion
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Read-FabricMetadata([string]$Path) {
    $zip = [IO.Compression.ZipFile]::OpenRead($Path)
    try {
        $entry = $zip.GetEntry('fabric.mod.json')
        if ($null -eq $entry) { return }
        $reader = [IO.StreamReader]::new($entry.Open())
        try { $reader.ReadToEnd() | ConvertFrom-Json } finally { $reader.Dispose() }
    } finally {
        $zip.Dispose()
    }
}

function Get-ModFiles([string]$Directory) {
    # Launchers may keep downloading .part files while the installer runs. They are
    # never candidates for installation and cannot be reliably hashed mid-write.
    Get-ChildItem -LiteralPath $Directory -Force -File | Where-Object { $_.Extension -ine '.part' } | ForEach-Object {
        $file = $_
        $metadata = if ($file.Extension -eq '.jar') { Read-FabricMetadata $file.FullName }
        [pscustomobject]@{
            Name = $file.Name
            Path = $file.FullName
            ModId = $metadata.id
            Version = $metadata.version
            Hash = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256 -ErrorAction Stop).Hash
        }
    }
}

function Assert-GameClosed {
    $java = @(Get-Process -Name java,javaw,java64,javaw64 -ErrorAction SilentlyContinue)
    if ($java.Count) {
        throw "Close Minecraft and other Java processes before installation. Active Java PIDs: $($java.Id -join ', ')."
    }
}

function Compare-ModVersion([string]$Left, [string]$Right) {
    $parts = @($Left -split '-', 2)
    $against = @($Right -split '-', 2)
    $core = ([version]$parts[0]).CompareTo([version]$against[0])
    if ($core -ne 0) { return $core }
    if ($parts.Count -eq 1 -or $against.Count -eq 1) {
        return ($against.Count - $parts.Count)
    }

    $leftIds = $parts[1] -split '\.'
    $rightIds = $against[1] -split '\.'
    for ($i = 0; $i -lt [Math]::Min($leftIds.Count, $rightIds.Count); $i++) {
        $a = $leftIds[$i]
        $b = $rightIds[$i]
        $aNumeric = $a -cmatch '^[0-9]+$'
        $bNumeric = $b -cmatch '^[0-9]+$'
        if ($aNumeric -and $bNumeric) {
            # Compare digit counts before lexical order to avoid integer overflow.
            $a = $a.TrimStart('0')
            $b = $b.TrimStart('0')
            if ($a.Length -ne $b.Length) { return ($a.Length - $b.Length) }
        } elseif ($aNumeric -ne $bNumeric) {
            if ($aNumeric) { return -1 }
            return 1
        }
        $order = [string]::CompareOrdinal($a, $b)
        if ($order -ne 0) { return $order }
    }
    return ($leftIds.Count - $rightIds.Count)
}

$project = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$candidate = Get-Item -LiteralPath $RuntimeJar
$metadata = Read-FabricMetadata $candidate.FullName
if ($candidate.Extension -ne '.jar' -or $candidate.Name -like '*-sources.jar' -or
    $metadata.id -ne 'speakersinheads' -or $metadata.environment -ne 'client' -or
    $metadata.version -notmatch '^\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?$' -or
    $candidate.Name -ne "speakersinheads-$($metadata.version).jar") {
    throw 'Expected a versioned SpeakersInHeads client runtime JAR.'
}
$zip = [IO.Compression.ZipFile]::OpenRead($candidate.FullName)
try {
    $entrypoint = 'dev/klxsh/speakersinheads/SpeakersInHeadsClient.class'
    if (!$zip.GetEntry($entrypoint)) { throw "Runtime class missing: $entrypoint" }
} finally { $zip.Dispose() }

$profile = Join-Path ([Environment]::GetFolderPath('ApplicationData')) 'net.millida.launcher/minecraft/profiles/Minecraft263'
$mods = Get-Item -LiteralPath (Join-Path $profile 'mods')
if (!$mods.PSIsContainer -or ($mods.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    throw 'Minecraft263 mods must be an existing directory without redirection.'
}
if ($candidate.DirectoryName -eq $mods.FullName) { throw 'Pass a candidate outside the active mods folder.' }

$hash = (Get-FileHash -LiteralPath $candidate.FullName -Algorithm SHA256).Hash
$before = @(Get-ModFiles $mods.FullName)
$owned = @($before | Where-Object ModId -eq 'speakersinheads')
$others = @($before | Where-Object ModId -ne 'speakersinheads')
$destination = Join-Path $mods.FullName $candidate.Name
if ($others.Name -contains $candidate.Name) { throw "Another file already occupies $destination" }
if ($owned.Count -eq 1 -and $owned[0].Name -eq $candidate.Name -and $owned[0].Hash -eq $hash) {
    Write-Output "Already installed: $destination"
    return
}
$allowedBase = if ($AllowPrereleaseOfInstalledVersion -and $metadata.version -match '^(\d+\.\d+\.\d+)-rc\.\d+$') {
    $Matches[1]
}
if ($owned | Where-Object {
    (Compare-ModVersion $_.Version $metadata.version) -gt 0 -and $_.Version -ne $allowedBase
}) {
    throw 'Installed mod has a newer version than the candidate.'
}

Write-Output "Runtime $($metadata.version) SHA-256 $hash"
Write-Output "Target $destination"
$owned | Select-Object Name,Version,Hash | Format-Table
if (!$PSCmdlet.ShouldProcess($mods.FullName, "Install SpeakersInHeads $($metadata.version) and back up its previous JARs")) { return }
Assert-GameClosed

$runId = [guid]::NewGuid().ToString('N')
$backup = Join-Path $project "backups/Minecraft263/install-$runId"
$staging = Join-Path $mods.FullName ".speakersinheads-$runId.tmp"
$removed = [Collections.Generic.List[object]]::new()
$published = $false
try {
    if ($owned.Count) {
        New-Item -ItemType Directory -Path $backup | Out-Null
        foreach ($old in $owned) {
            $copy = Join-Path $backup $old.Name
            [IO.File]::Copy($old.Path, $copy, $false)
            if ((Get-FileHash -LiteralPath $copy).Hash -ne $old.Hash) { throw "Invalid backup: $copy" }
        }
    }

    [IO.File]::Copy($candidate.FullName, $staging, $false)
    if ((Get-FileHash -LiteralPath $staging).Hash -ne $hash) { throw 'Staged JAR hash mismatch.' }
    Assert-GameClosed
    foreach ($old in $owned) {
        if ((Get-FileHash -LiteralPath $old.Path).Hash -ne $old.Hash) { throw "Installed mod changed: $($old.Path)" }
        Remove-Item -LiteralPath $old.Path -Confirm:$false -ErrorAction Stop
        $removed.Add($old)
    }
    [IO.File]::Move($staging, $destination)
    $published = $true
    $after = @(Get-ModFiles $mods.FullName)
    $installed = @($after | Where-Object ModId -eq 'speakersinheads')
    $otherSignature = @($others | ForEach-Object { "$($_.Name) $($_.Hash)" })
    $afterSignature = @($after | Where-Object ModId -ne 'speakersinheads' | ForEach-Object { "$($_.Name) $($_.Hash)" })
    if ($installed.Count -ne 1 -or $installed[0].Hash -ne $hash -or
        (Compare-Object -ReferenceObject $otherSignature -DifferenceObject $afterSignature)) {
        throw 'Post-install verification failed.'
    }
} catch {
    if ($published) { Remove-Item -LiteralPath $destination -Confirm:$false -ErrorAction Continue }
    foreach ($old in $removed) {
        [IO.File]::Copy((Join-Path $backup $old.Name), $old.Path, $false)
    }
    throw
} finally {
    if (Test-Path -LiteralPath $staging) { Remove-Item -LiteralPath $staging -Confirm:$false -ErrorAction Continue }
}

Write-Output "Installed: $destination"
if ($owned.Count) { Write-Output "Backup: $backup" }
Write-Output "Verified $($others.Count) other non-.part files by SHA-256; temporary .part downloads were not verified or modified."
