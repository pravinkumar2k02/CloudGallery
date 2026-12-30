<#
  Builds a demo vault for trying the Windows viewer and for its end-to-end tests.

  1. Generates sample pictures and a short H.264 video (Rust, Windows Media Foundation).
  2. Encrypts them with the Android app's own writer (a Gradle test in core-crypto).

  Output: windows\target\demo-vault\vault   (point the viewer at this folder)
          windows\target\demo-vault\manifest.json   (the demo passphrase and recovery key; test secrets only)
#>
$ErrorActionPreference = 'Stop'
$windows = Split-Path -Parent $PSScriptRoot
$repo = Split-Path -Parent $windows
$media = Join-Path $windows 'target\demo-media'
$out = Join-Path $windows 'target\demo-vault'

Push-Location $windows
try {
    cargo run -q -p cloudgallery-viewer --example make_demo_media -- $media
    if ($LASTEXITCODE -ne 0) { throw 'sample media generation failed' }
} finally { Pop-Location }

Push-Location $repo
try {
    $env:JAVA_TOOL_OPTIONS = '-Djava.net.preferIPv4Stack=true'
    $mediaArg = $media -replace '\\', '/'
    $outArg = $out -replace '\\', '/'
    .\gradlew.bat :core-crypto:test --tests 'app.ptgallery.crypto.InteropFixtureTest' --rerun `
        "-Pptg.demo.media=$mediaArg" "-Pptg.demo.out=$outArg" --console=plain -q
    if ($LASTEXITCODE -ne 0) { throw 'demo vault generation failed' }
} finally { Pop-Location }

Write-Host "Demo vault ready: $out\vault"
Get-Content (Join-Path $out 'manifest.json')
