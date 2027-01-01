<#
.SYNOPSIS
  Builds the Windows viewer and packs the portable zip: dist\CloudGallery-Windows-<version>-portable.zip

.DESCRIPTION
  The zip holds cloudgallery.exe, a short README.txt and THIRD_PARTY_LICENSES.txt (the licence
  texts of every Rust crate linked into the exe). Run from anywhere:  windows\tools\package.ps1
#>
param([switch]$SkipBuild)

$ErrorActionPreference = 'Stop'
$windows = Split-Path -Parent $PSScriptRoot
Set-Location $windows

$version = (Select-String -Path 'Cargo.toml' -Pattern '^version\s*=\s*"([^"]+)"' | Select-Object -First 1).Matches[0].Groups[1].Value
if (-not $SkipBuild) {
    # Windows PowerShell 5.1 treats anything a program writes to stderr as an error under 'Stop',
    # and cargo prints its progress there, so relax that for the call and check the exit code.
    $ErrorActionPreference = 'Continue'
    cargo build --release -p cloudgallery-viewer
    $code = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    if ($code -ne 0) { throw 'cargo build failed' }
}
$exe = Join-Path $windows 'target\release\cloudgallery.exe'
if (-not (Test-Path $exe)) { throw "missing $exe" }

# --- licences of everything linked into the exe ---
Write-Host 'Collecting licences...'
$meta = (cargo metadata --format-version 1 --filter-platform x86_64-pc-windows-msvc) -join "`n" | ConvertFrom-Json
$packages = @{}
foreach ($p in $meta.packages) { $packages[$p.id] = $p }
$nodes = @{}
foreach ($n in $meta.resolve.nodes) { $nodes[$n.id] = $n }
$root = ($meta.packages | Where-Object { $_.name -eq 'cloudgallery-viewer' }).id
$seen = New-Object 'System.Collections.Generic.HashSet[string]'
$stack = New-Object 'System.Collections.Generic.Stack[string]'
$stack.Push($root)
while ($stack.Count -gt 0) {
    $id = $stack.Pop()
    if (-not $seen.Add($id)) { continue }
    foreach ($dep in $nodes[$id].deps) {
        # Only normal dependencies end up in the exe (not dev- or build-only ones).
        if ($dep.dep_kinds | Where-Object { $null -eq $_.kind }) { $stack.Push($dep.pkg) }
    }
}
$workspace = @('cloudgallery-viewer', 'ptg-core', 'ptg-telegram')
$crates = $seen | ForEach-Object { $packages[$_] } | Where-Object { $workspace -notcontains $_.name } | Sort-Object name, version
$byText = @{}
$summary = New-Object System.Text.StringBuilder
foreach ($crate in $crates) {
    $license = if ($crate.license) { $crate.license } else { 'see licence files' }
    [void]$summary.AppendLine(('{0} {1} - {2}' -f $crate.name, $crate.version, $license))
    $dir = Split-Path -Parent $crate.manifest_path
    $files = Get-ChildItem -LiteralPath $dir -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^(LICEN[CS]E|COPYING|UNLICENSE|NOTICE)' }
    foreach ($file in $files) {
        $text = (Get-Content -LiteralPath $file.FullName -Raw -Encoding UTF8).Trim()
        if (-not $text) { continue }
        $sha = [System.BitConverter]::ToString([System.Security.Cryptography.SHA256]::Create().ComputeHash([System.Text.Encoding]::UTF8.GetBytes($text)))
        if (-not $byText.ContainsKey($sha)) { $byText[$sha] = @{ Text = $text; Crates = New-Object System.Collections.Generic.List[string] } }
        $byText[$sha].Crates.Add("$($crate.name) $($crate.version)")
    }
}
$licenses = New-Object System.Text.StringBuilder
[void]$licenses.AppendLine("Cloud Gallery for Windows $version contains the open-source Rust crates listed below.")
[void]$licenses.AppendLine('Each is used under the licence named after it (where it offers a choice, the permissive one).')
[void]$licenses.AppendLine('The licence texts follow the list. Cloud Gallery itself is not part of this list.')
[void]$licenses.AppendLine()
[void]$licenses.AppendLine('=== Crates ===')
[void]$licenses.Append($summary.ToString())
foreach ($entry in $byText.Values | Sort-Object { $_.Crates[0] }) {
    [void]$licenses.AppendLine()
    [void]$licenses.AppendLine(('=' * 78))
    [void]$licenses.AppendLine('Applies to: ' + (($entry.Crates | Sort-Object -Unique) -join ', '))
    [void]$licenses.AppendLine(('=' * 78))
    [void]$licenses.AppendLine($entry.Text)
}

# --- stage and zip ---
$dist = Join-Path $windows 'dist'
$stage = Join-Path $dist 'stage'
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force -Path $stage | Out-Null
Copy-Item $exe (Join-Path $stage 'cloudgallery.exe')
[System.IO.File]::WriteAllText((Join-Path $stage 'THIRD_PARTY_LICENSES.txt'), $licenses.ToString(), (New-Object System.Text.UTF8Encoding($false)))
$readme = @"
Cloud Gallery for Windows $version  (portable)
============================================

Run cloudgallery.exe. Nothing is installed. Everything the program saves goes into a folder
named "data" next to the exe (or into %LOCALAPPDATA%\CloudGallery if that is not writable).
Delete the exe and that folder to remove it completely.

1. Choose where your backup is: your Telegram account (Saved Messages or your private
   channel; needs your own api_id / api_hash from https://my.telegram.org/apps), or a folder
   of .ptg files.
2. Enter the same passphrase or recovery key you set up in the Android app. The first time
   takes a while with a big backup; later starts open straight away. Tick "Keep this PC
   unlocked" to be asked for the passphrase only once.
3. Browse. Click a picture or video to open it. Esc goes back. "Save copy..." writes the
   decrypted original; the Select button picks many pictures to save together. Thumbnail
   size: the - / + buttons, the slider, or Ctrl and the mouse wheel over the pictures.
4. The Upload button (a menu: pictures and videos, or a whole folder; also Ctrl+U, or dropping
   files on the window) adds pictures and videos from this PC to the backup: they are
   encrypted here and sent to the same place. The phone lists them by itself (app version
   1.10.0 or newer), or after Restore > Recovery scan.
5. To have the program ask for a password of its own when it opens: Settings > Security >
   Set a password. It is separate from your backup's passphrase.

It never changes or deletes anything that is already in your backup.

Not audited. Signing in to Telegram and browsing have been used on a real account;
uploading to Telegram has not been tried on one yet, so start with one small photo.
If Telegram asks the program to wait, it waits and carries on by itself. Opening a folder of
.ptg files does not need Telegram.
Full notes: https://github.com/pravinkumar2k02/CloudGallery (windows\README.md).

Open-source licences: THIRD_PARTY_LICENSES.txt
"@
[System.IO.File]::WriteAllText((Join-Path $stage 'README.txt'), $readme.Replace("`r`n", "`n").Replace("`n", "`r`n"), (New-Object System.Text.UTF8Encoding($false)))

$zip = Join-Path $dist "CloudGallery-Windows-$version-portable.zip"
if (Test-Path $zip) { Remove-Item -Force $zip }
Compress-Archive -Path (Join-Path $stage '*') -DestinationPath $zip -CompressionLevel Optimal
Remove-Item -Recurse -Force $stage
$hash = (Get-FileHash -Algorithm SHA256 $zip).Hash.ToLower()
Write-Host ("{0}  {1:N1} MB" -f $zip, ((Get-Item $zip).Length / 1MB))
Write-Host "SHA-256 $hash"
