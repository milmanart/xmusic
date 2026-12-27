#requires -Version 5.1
<#
.SYNOPSIS
    Self-tests for unified/tools/sync-mobile.ps1 using isolated temporary fixtures.

.DESCRIPTION
    Builds a throw-away fixture repository under $env:TEMP (mobile/ + unified/), copies
    sync-mobile.ps1 into <fixture>/unified/tools/ and drives it as a child Windows PowerShell
    process (so exit codes and default -RepoRoot / -ManifestPath resolution are tested for real).

    Scenarios covered:
      1  Generate builds the manifest (copy/adapt detection, binary resources, new files unlisted)
         and is idempotent.
      2  Clean Check passes (read-only, manifest and tree untouched).
      3  Upstream drift fails Check (copy and adapt entries, missing upstream).
      4  Modified copy target fails Check (target drift).
      5  Adapted target differing from upstream still passes Check.
      6  Unlisted copy candidate is reported (error by default, warning with -UnlistedAsWarning)
         and Generate records new files / drops removed ones.
      7  Apply copies clean copy entries (upstream drift + missing target), updates manifest hash,
         dry-run writes nothing, adapt targets preserved, upstream tree never modified.
      8  Apply refuses to overwrite locally modified targets (with and without upstream drift).
      9  Invalid / escaping paths and manifests inside mobile/ are rejected without writes;
         missing manifest fails cleanly.
      10 Canonical text hashing (CRLF/LF equivalent for text, binary byte-exact) and flat-layout safety.

    Exit code 0 only if all assertions pass. Temp directory is removed at the end.
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0

$scriptDir = $PSScriptRoot
$syncSource = Join-Path $scriptDir 'sync-mobile.ps1'
if (-not (Test-Path -LiteralPath $syncSource -PathType Leaf)) {
    Write-Output "FATAL: sync-mobile.ps1 not found next to test script: $syncSource"
    exit 1
}

$psExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
if (-not (Test-Path -LiteralPath $psExe -PathType Leaf)) { $psExe = 'powershell.exe' }

$script:PassCount = 0
$script:FailCount = 0
$script:Failures = New-Object System.Collections.Generic.List[string]
$script:Scenario = '(setup)'
$script:FixtureScript = ''

function Set-Scenario {
    param([string]$Name)
    $script:Scenario = $Name
    Write-Output ''
    Write-Output ("=== " + $Name + " ===")
}

function Assert-True {
    param([bool]$Condition, [string]$Name, [string]$Detail = '')
    if ($Condition) {
        $script:PassCount++
        Write-Output ("[PASS] " + $Name)
    } else {
        $script:FailCount++
        [void]$script:Failures.Add($script:Scenario + ' :: ' + $Name)
        Write-Output ("[FAIL] " + $Name)
        if (-not [string]::IsNullOrEmpty($Detail)) {
            $trimmed = $Detail
            if ($trimmed.Length -gt 2500) { $trimmed = $trimmed.Substring(0, 2500) + '...[truncated]' }
            Write-Output ('       --- output ---')
            foreach ($dl in ($trimmed -split "`n")) { Write-Output ('       ' + $dl) }
            Write-Output '       --- end ---'
        }
    }
}

function Get-TestSha {
    param([string]$Path)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [System.IO.File]::ReadAllBytes($Path)
        return ([System.BitConverter]::ToString($sha.ComputeHash($bytes)).Replace('-', '').ToLowerInvariant())
    } finally {
        $sha.Dispose()
    }
}

function Write-AsciiFile {
    param([string]$Path, [string]$Text)
    $dir = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) {
        [void](New-Item -ItemType Directory -Path $dir -Force)
    }
    [System.IO.File]::WriteAllText($Path, $Text, (New-Object System.Text.UTF8Encoding($false)))
}

function Add-AsciiText {
    param([string]$Path, [string]$Text)
    $old = ''
    if (Test-Path -LiteralPath $Path -PathType Leaf) { $old = [System.IO.File]::ReadAllText($Path) }
    Write-AsciiFile -Path $Path -Text ($old + $Text)
}

function Write-BytesFile {
    param([string]$Path, [byte[]]$Bytes)
    $dir = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) {
        [void](New-Item -ItemType Directory -Path $dir -Force)
    }
    [System.IO.File]::WriteAllBytes($Path, $Bytes)
}

function Get-TreeSnapshot {
    param([string]$Root)
    $map = @{}
    $full = [System.IO.Path]::GetFullPath($Root)
    if (Test-Path -LiteralPath $full -PathType Container) {
        foreach ($f in @(Get-ChildItem -LiteralPath $full -Recurse -File -Force)) {
            $rel = $f.FullName.Substring($full.Length + 1).Replace('\', '/')
            $map[$rel] = Get-TestSha -Path $f.FullName
        }
    }
    return $map
}

function Test-SnapshotEqual {
    param($A, $B)
    if ($A.Count -ne $B.Count) { return $false }
    foreach ($k in @($A.Keys)) {
        if (-not $B.ContainsKey($k)) { return $false }
        if ($A[$k] -ne $B[$k]) { return $false }
    }
    return $true
}

function Invoke-Sync {
    param([string[]]$Arguments)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $script:FixtureScript @Arguments 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    $text = ''
    if ($null -ne $raw) {
        $text = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    }
    return [pscustomobject]@{ ExitCode = $code; Output = $text }
}

function Read-TestManifest {
    param([string]$Path)
    $raw = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    return (ConvertFrom-Json -InputObject $raw)
}

function Get-TestEntry {
    param($Doc, [string]$Target)
    foreach ($e in @($Doc.entries)) {
        if ([string]$e.target -eq $Target) { return $e }
    }
    return $null
}

function Get-Mode {
    param($Entry)
    if ($null -eq $Entry) { return '<null>' }
    return [string]$Entry.mode
}

# ---------------------------------------------------------------------------------------------------
# Fixture layout
# ---------------------------------------------------------------------------------------------------

$tempRoot = Join-Path $env:TEMP ('xmusic-sync-test-' + [System.Guid]::NewGuid().ToString('N').Substring(0, 10))
$repo = Join-Path $tempRoot 'repo'
$fixtureMobile = Join-Path $repo 'mobile'
$fixtureUnified = Join-Path $repo 'unified'
$fixtureTools = Join-Path $fixtureUnified 'tools'
$fixtureManifest = Join-Path $fixtureTools 'upstream-manifest.json'
$script:FixtureScript = Join-Path $fixtureTools 'sync-mobile.ps1'

function Get-RepoFile {
    param([string]$Rel)
    return [System.IO.Path]::Combine($repo, $Rel.Replace('/', '\'))
}

$T_PLATFORM = 'base/src/commonMain/kotlin/win/milmanart/xmusic/Platform.kt'
$T_PLATFORM_ANDROID = 'base/src/androidMain/kotlin/win/milmanart/xmusic/Platform.android.kt'
$T_APP = 'ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'
$T_PLAYER_BAR = 'ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt'
$T_PLAYER = 'player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt'
$T_FONT = 'ui/src/commonMain/composeResources/font/onest_bold.ttf'
$T_ARTIST_TEST = 'ui/src/commonTest/kotlin/win/milmanart/xmusic/ui/ArtistLineTest.kt'

$U_PLATFORM = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/Platform.kt'
$U_PLATFORM_ANDROID = 'shared/src/androidMain/kotlin/win/milmanart/xmusic/Platform.android.kt'
$U_APP = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'
$U_PLAYER_BAR = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt'
$U_PLAYER = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt'
$U_FONT = 'shared/src/commonMain/composeResources/font/onest_bold.ttf'
$U_ARTIST_TEST = 'shared/src/commonTest/kotlin/win/milmanart/xmusic/ui/ArtistLineTest.kt'

$platformUp = Get-RepoFile ('mobile/' + $U_PLATFORM)
$platformAndroidUp = Get-RepoFile ('mobile/' + $U_PLATFORM_ANDROID)
$appUp = Get-RepoFile ('mobile/' + $U_APP)
$playerBarUp = Get-RepoFile ('mobile/' + $U_PLAYER_BAR)
$playerUp = Get-RepoFile ('mobile/' + $U_PLAYER)
$fontUp = Get-RepoFile ('mobile/' + $U_FONT)
$artistTestUp = Get-RepoFile ('mobile/' + $U_ARTIST_TEST)

$platformTgt = Get-RepoFile ('unified/' + $T_PLATFORM)
$platformAndroidTgt = Get-RepoFile ('unified/' + $T_PLATFORM_ANDROID)
$appTgt = Get-RepoFile ('unified/' + $T_APP)
$playerBarTgt = Get-RepoFile ('unified/' + $T_PLAYER_BAR)
$playerTgt = Get-RepoFile ('unified/' + $T_PLAYER)
$fontTgt = Get-RepoFile ('unified/' + $T_FONT)
$artistTestTgt = Get-RepoFile ('unified/' + $T_ARTIST_TEST)

$exitCode = 1
try {
    Write-Output 'sync-mobile self-tests'
    Write-Output ("Temp fixture: " + $repo)

    # --- Build fixture ------------------------------------------------------------------------
    [void](New-Item -ItemType Directory -Path $fixtureTools -Force)
    Copy-Item -LiteralPath $syncSource -Destination $script:FixtureScript -Force

    $platformUpText = "package win.milmanart.xmusic`n`nexpect fun platformName(): String`n"
    $appV1Text = "package win.milmanart.xmusic.ui`n`nfun App() { println(`"app-v1`") }`n"
    $playerBarUpText = "package win.milmanart.xmusic.ui`n`ninternal fun playerBarLabel() = `"bar-v1`"`n"
    $playerUpText = "package win.milmanart.xmusic.player`n`nclass Player { internal fun play() {} }`n"
    $artistTestText = "package win.milmanart.xmusic.ui`n`nfun testArtistLine() = true`n"
    $fontBytes = New-Object byte[] 512
    for ($i = 0; $i -lt $fontBytes.Length; $i++) { $fontBytes[$i] = [byte](($i * 37 + 11) % 256) }

    # Upstream (mobile/)
    Write-AsciiFile -Path $platformUp -Text $platformUpText
    Write-AsciiFile -Path $platformAndroidUp -Text "package win.milmanart.xmusic`n`nactual fun platformName(): String = `"Android`"`n"
    Write-AsciiFile -Path $appUp -Text $appV1Text
    Write-AsciiFile -Path $playerBarUp -Text $playerBarUpText
    Write-AsciiFile -Path $playerUp -Text $playerUpText
    Write-AsciiFile -Path $artistTestUp -Text $artistTestText
    Write-BytesFile -Path $fontUp -Bytes $fontBytes
    Write-AsciiFile -Path (Get-RepoFile 'mobile/xcore/README.md') -Text "not shared src`n"
    Write-AsciiFile -Path (Get-RepoFile 'mobile/shared/build/generated/Junk.kt') -Text "package junk`n"

    # Targets (unified/)
    # adapt: platform (public expect + KDoc)
    Write-AsciiFile -Path $platformTgt -Text "package win.milmanart.xmusic`n`n/** Unified: desktop actual added in base/desktopMain. */`nexpect fun platformName(): String`n"
    Write-AsciiFile -Path $platformAndroidTgt -Text "package win.milmanart.xmusic`n`nactual fun platformName(): String = `"Android`"`n"
    # copy: App.kt (byte-identical)
    Write-AsciiFile -Path $appTgt -Text $appV1Text
    # adapt: PlayerBar (public instead of internal)
    Write-AsciiFile -Path $playerBarTgt -Text "package win.milmanart.xmusic.ui`n`nfun playerBarLabel() = `"bar-v1`"`n"
    # adapt: Player (public play)
    Write-AsciiFile -Path $playerTgt -Text "package win.milmanart.xmusic.player`n`nclass Player { fun play() {} }`n"
    # copy: binary composeResources font
    Write-BytesFile -Path $fontTgt -Bytes $fontBytes
    # copy: commonTest
    Write-AsciiFile -Path $artistTestTgt -Text $artistTestText
    # desktopMain actual: identical to an upstream file but must be skipped by Generate
    Write-AsciiFile -Path (Get-RepoFile 'unified/base/src/desktopMain/kotlin/win/milmanart/xmusic/Platform.kt') -Text $platformUpText
    # new files without upstream counterpart: must stay unlisted
    Write-AsciiFile -Path (Get-RepoFile 'unified/ml/src/commonMain/kotlin/win/milmanart/xmusic/ml/MlRuntime.kt') -Text "package win.milmanart.xmusic.ml`n`nclass MlRuntime`n"
    Write-AsciiFile -Path (Get-RepoFile 'unified/ml/src/desktopMain/kotlin/win/milmanart/xmusic/ml/WindowsBridge.kt') -Text "package win.milmanart.xmusic.ml`n`nclass WindowsBridge`n"
    Write-AsciiFile -Path (Get-RepoFile 'unified/base/src/commonMain/kotlin/win/milmanart/xmusic/capability/CapabilityRegistry.kt') -Text "package win.milmanart.xmusic.capability`n`nclass CapabilityRegistry`n"
    Write-AsciiFile -Path (Get-RepoFile 'unified/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/NewThing.kt') -Text "package win.milmanart.xmusic.innertube`n`nclass NewThing`n"

    # --- Scenario 1: Generate -----------------------------------------------------------------
    Set-Scenario '1. Generate: build manifest, detect copy/adapt, idempotent'
    $r = Invoke-Sync -Arguments @('-Mode', 'Generate', '-WhatIf')
    Assert-True ($r.ExitCode -eq 0) 'Generate -WhatIf exits 0' $r.Output
    Assert-True (-not (Test-Path -LiteralPath $fixtureManifest)) 'Generate -WhatIf does not create the manifest' $r.Output
    Assert-True ($r.Output -match 'Dry run: manifest not written') 'Generate -WhatIf reports dry run' $r.Output

    $r = Invoke-Sync -Arguments @('-Mode', 'Generate')
    Assert-True ($r.ExitCode -eq 0) 'Generate exits 0' $r.Output
    Assert-True (Test-Path -LiteralPath $fixtureManifest -PathType Leaf) 'manifest created at default path unified/tools/upstream-manifest.json' $r.Output
    Assert-True ($r.Output -match 'Manifest written:') 'Generate reports manifest written' $r.Output

    $doc = Read-TestManifest -Path $fixtureManifest
    $entries = @($doc.entries)
    Assert-True ($doc.schemaVersion -eq 1) 'manifest schemaVersion = 1'
    Assert-True ($entries.Count -eq 7) "manifest has 7 entries (got $($entries.Count))"
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_PLATFORM)) -eq 'adapt') 'Platform.kt recorded as adapt'
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_APP)) -eq 'copy') 'App.kt recorded as copy'
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_PLAYER_BAR)) -eq 'adapt') 'PlayerBar.kt recorded as adapt'
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_PLAYER)) -eq 'adapt') 'Player.kt recorded as adapt'
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_FONT)) -eq 'copy') 'binary font resource recorded as copy'
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_ARTIST_TEST)) -eq 'copy') 'commonTest ArtistLineTest.kt recorded as copy'
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_PLATFORM_ANDROID)) -eq 'copy') 'androidMain Platform.android.kt recorded as copy'
    Assert-True ($null -eq (Get-TestEntry $doc 'ml/src/commonMain/kotlin/win/milmanart/xmusic/ml/MlRuntime.kt')) 'new ml file stays unlisted'
    Assert-True ($null -eq (Get-TestEntry $doc 'base/src/commonMain/kotlin/win/milmanart/xmusic/capability/CapabilityRegistry.kt')) 'new capability file stays unlisted'
    Assert-True ($null -eq (Get-TestEntry $doc 'base/src/desktopMain/kotlin/win/milmanart/xmusic/Platform.kt')) 'desktopMain file is skipped by Generate'

    $eApp = Get-TestEntry $doc $T_APP
    Assert-True ([string]$eApp.upstream -eq $U_APP) 'upstream path is relative to mobile/'
    Assert-True ([string]$eApp.upstreamSha256 -eq (Get-TestSha -Path $appUp)) 'upstreamSha256 equals upstream file hash'

    $manifestHash1 = Get-TestSha -Path $fixtureManifest
    $r = Invoke-Sync -Arguments @('-Mode', 'Generate')
    Assert-True ($r.ExitCode -eq 0) 'second Generate exits 0' $r.Output
    Assert-True ($r.Output -match 'Manifest unchanged:') 'second Generate reports manifest unchanged' $r.Output
    Assert-True ((Get-TestSha -Path $fixtureManifest) -eq $manifestHash1) 'second Generate leaves manifest bytes identical (idempotent)'

    # --- Scenario 2: Clean Check --------------------------------------------------------------
    Set-Scenario '2. Check: clean tree passes and is read-only'
    $unifiedBefore = Get-TreeSnapshot -Root $fixtureUnified
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'clean Check exits 0' $r.Output
    Assert-True ($r.Output -match 'ok=7 errors=0 warnings=0 unlisted=0 -> PASS') 'Check summary shows 7 ok, 0 errors, PASS' $r.Output
    Assert-True ((Get-TestSha -Path $fixtureManifest) -eq $manifestHash1) 'Check does not modify manifest'
    $unifiedAfter = Get-TreeSnapshot -Root $fixtureUnified
    Assert-True (Test-SnapshotEqual $unifiedBefore $unifiedAfter) 'Check writes nothing under unified/'

    # --- Scenario 3: Upstream drift -----------------------------------------------------------
    Set-Scenario '3. Check: upstream drift fails (copy, adapt, missing upstream)'
    Add-AsciiText -Path $appUp -Text "// upstream change v2`n"
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -ne 0) 'upstream drift on copy entry exits non-zero' $r.Output
    Assert-True ($r.Output -match 'upstream drift' -and $r.Output -match 'App\.kt') 'report names upstream drift for App.kt' $r.Output
    Assert-True ($r.Output -match '-> FAIL') 'summary says FAIL' $r.Output
    Assert-True ((Get-TestSha -Path $fixtureManifest) -eq $manifestHash1) 'failed Check still does not modify manifest'
    Write-AsciiFile -Path $appUp -Text $appV1Text

    Add-AsciiText -Path $platformUp -Text "// upstream expect change`n"
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -ne 0) 'upstream drift on adapt entry exits non-zero' $r.Output
    Assert-True ($r.Output -match 'upstream drift' -and $r.Output -match 'mode=adapt') 'report names upstream drift for adapt entry' $r.Output
    Write-AsciiFile -Path $platformUp -Text $platformUpText

    $savedDir = Join-Path $tempRoot 'saved'
    [void](New-Item -ItemType Directory -Path $savedDir -Force)
    Move-Item -LiteralPath $playerBarUp -Destination (Join-Path $savedDir 'PlayerBar.kt')
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -ne 0) 'missing upstream file exits non-zero' $r.Output
    Assert-True ($r.Output -match 'missing upstream' -and $r.Output -match 'PlayerBar\.kt') 'report names missing upstream' $r.Output
    Move-Item -LiteralPath (Join-Path $savedDir 'PlayerBar.kt') -Destination $playerBarUp

    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'Check passes again after restoring upstream files' $r.Output

    # --- Scenario 4: Modified copy target -----------------------------------------------------
    Set-Scenario '4. Check: locally modified copy target fails (target drift)'
    Add-AsciiText -Path $appTgt -Text "// local edit`n"
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -ne 0) 'modified copy target exits non-zero' $r.Output
    Assert-True ($r.Output -match 'target drift' -and $r.Output -match 'App\.kt') 'report names target drift for App.kt' $r.Output
    Write-AsciiFile -Path $appTgt -Text $appV1Text
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'Check passes again after restoring copy target' $r.Output

    # --- Scenario 5: Adapted target differing from upstream -----------------------------------
    Set-Scenario '5. Check: adapted target differing from upstream still passes'
    Assert-True ((Get-TestSha -Path $playerUp) -ne (Get-TestSha -Path $playerTgt)) 'fixture sanity: Player.kt target differs from upstream'
    Add-AsciiText -Path $playerTgt -Text "// accepted local adaptation`n"
    Assert-True ((Get-TestSha -Path $playerUp) -ne (Get-TestSha -Path $playerTgt)) 'adapted target still differs from upstream'
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'Check passes with further-modified adapt target' $r.Output
    Assert-True ($r.Output -match 'unlisted=0') 'no unlisted candidates reported for clean fixture' $r.Output

    # --- Scenario 6: Unlisted copy candidate + Generate refresh --------------------------------
    Set-Scenario '6. Check: unlisted copy candidate (error/warning) + Generate add/drop'
    $queueUp = Get-RepoFile 'mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/player/QueueWindow.kt'
    $queueTgt = Get-RepoFile 'unified/player/src/commonMain/kotlin/win/milmanart/xmusic/player/QueueWindow.kt'
    $queueText = "package win.milmanart.xmusic.player`n`nclass QueueWindow`n"
    Write-AsciiFile -Path $queueUp -Text $queueText
    Write-AsciiFile -Path $queueTgt -Text $queueText

    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -ne 0) 'unlisted copy candidate fails Check by default' $r.Output
    Assert-True ($r.Output -match 'unlisted copy candidate' -and $r.Output -match 'QueueWindow\.kt') 'report names the unlisted copy candidate' $r.Output

    $r = Invoke-Sync -Arguments @('-Mode', 'Check', '-UnlistedAsWarning')
    Assert-True ($r.ExitCode -eq 0) '-UnlistedAsWarning downgrades unlisted candidate to warning (exit 0)' $r.Output
    Assert-True ($r.Output -match '\[WARN \] unlisted copy candidate' -and $r.Output -match 'warnings=1') 'warning is reported in output' $r.Output

    $r = Invoke-Sync -Arguments @('-Mode', 'Generate')
    Assert-True ($r.ExitCode -eq 0) 'Generate after adding new upstream file exits 0' $r.Output
    $doc = Read-TestManifest -Path $fixtureManifest
    Assert-True (@($doc.entries).Count -eq 8) 'manifest now has 8 entries'
    $eQueue = Get-TestEntry $doc 'player/src/commonMain/kotlin/win/milmanart/xmusic/player/QueueWindow.kt'
    Assert-True ((Get-Mode $eQueue) -eq 'copy') 'QueueWindow.kt generated as copy'
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'Check passes after Generate includes the new file' $r.Output

    Remove-Item -LiteralPath $queueUp -Force
    Remove-Item -LiteralPath $queueTgt -Force
    $r = Invoke-Sync -Arguments @('-Mode', 'Generate')
    Assert-True ($r.ExitCode -eq 0) 'Generate after removing files exits 0' $r.Output
    Assert-True ($r.Output -match '\[DROP \] player/src/commonMain/kotlin/win/milmanart/xmusic/player/QueueWindow\.kt') 'Generate reports dropped entry' $r.Output
    $doc = Read-TestManifest -Path $fixtureManifest
    Assert-True (@($doc.entries).Count -eq 7) 'manifest is back to 7 entries'
    $manifestHashClean = Get-TestSha -Path $fixtureManifest

    # --- Scenario 7: Apply --------------------------------------------------------------------
    Set-Scenario '7. Apply: copies clean copy entries, refreshes manifest, preserves adapt, upstream read-only'
    $adaptSnapshots = @{}
    foreach ($p in @($platformTgt, $playerBarTgt, $playerTgt)) { $adaptSnapshots[$p] = Get-TestSha -Path $p }
    $oldAppHash = Get-TestSha -Path $appUp
    $oldAppTgtHash = Get-TestSha -Path $appTgt

    # a) upstream drift on clean copy entry App.kt
    $appV2Text = $appV1Text + "// upstream change v2`n"
    Write-AsciiFile -Path $appUp -Text $appV2Text
    $newAppHash = Get-TestSha -Path $appUp
    Assert-True ($newAppHash -ne $oldAppHash) 'fixture sanity: upstream App.kt hash changed'
    # b) missing target for clean copy entry Platform.android.kt (upstream unchanged)
    Remove-Item -LiteralPath $platformAndroidTgt -Force
    $androidUpHash = Get-TestSha -Path $platformAndroidUp

    $mobileSnapBefore = Get-TreeSnapshot -Root $fixtureMobile
    $manifestBeforeApply = Get-TestSha -Path $fixtureManifest

    # dry runs write nothing
    foreach ($flag in @('-WhatIf', '-DryRun')) {
        $r = Invoke-Sync -Arguments @('-Mode', 'Apply', $flag)
        Assert-True ($r.ExitCode -eq 0) "Apply $flag exits 0" $r.Output
        Assert-True ($r.Output -match '\[PLAN \] copy') "Apply $flag prints plan" $r.Output
        Assert-True ((Get-TestSha -Path $appTgt) -eq $oldAppTgtHash) "Apply $flag does not modify target App.kt"
        Assert-True (-not (Test-Path -LiteralPath $platformAndroidTgt)) "Apply $flag does not restore missing target"
        Assert-True ((Get-TestSha -Path $fixtureManifest) -eq $manifestBeforeApply) "Apply $flag does not modify manifest"
    }

    # real Apply
    $r = Invoke-Sync -Arguments @('-Mode', 'Apply')
    Assert-True ($r.ExitCode -eq 0) 'Apply exits 0 when there are no conflicts' $r.Output
    Assert-True ($r.Output -match '\[COPY \] unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App\.kt') 'Apply reports copied App.kt' $r.Output
    Assert-True ($r.Output -match '\[COPY \] unified/base/src/androidMain/kotlin/win/milmanart/xmusic/Platform\.android\.kt') 'Apply reports restored Platform.android.kt' $r.Output
    Assert-True ($r.Output -match '\[SKIP \] adapt:') 'Apply reports skipped adapt entries' $r.Output
    Assert-True ((Get-TestSha -Path $appTgt) -eq $newAppHash) 'target App.kt now equals new upstream bytes'
    Assert-True ([System.IO.File]::ReadAllText($appTgt) -eq $appV2Text) 'target App.kt content matches upstream v2'
    Assert-True (Test-Path -LiteralPath $platformAndroidTgt -PathType Leaf) 'missing target Platform.android.kt restored'
    Assert-True ((Get-TestSha -Path $platformAndroidTgt) -eq $androidUpHash) 'restored Platform.android.kt equals upstream'

    $doc = Read-TestManifest -Path $fixtureManifest
    Assert-True ([string](Get-TestEntry $doc $T_APP).upstreamSha256 -eq $newAppHash) 'manifest App.kt upstreamSha256 refreshed to new upstream hash'
    Assert-True ([string](Get-TestEntry $doc $T_PLATFORM_ANDROID).upstreamSha256 -eq $androidUpHash) 'manifest Platform.android.kt hash intact'
    Assert-True (@($doc.entries).Count -eq 7) 'manifest entry count unchanged after Apply'

    $adaptOk = $true
    foreach ($p in $adaptSnapshots.Keys) { if ((Get-TestSha -Path $p) -ne $adaptSnapshots[$p]) { $adaptOk = $false } }
    Assert-True $adaptOk 'adapt targets are byte-identical before/after Apply'
    Assert-True ((Get-Mode (Get-TestEntry $doc $T_PLATFORM)) -eq 'adapt' -and (Get-Mode (Get-TestEntry $doc $T_PLAYER)) -eq 'adapt') 'adapt entries remain mode=adapt in manifest'

    $mobileSnapAfter = Get-TreeSnapshot -Root $fixtureMobile
    Assert-True (Test-SnapshotEqual $mobileSnapBefore $mobileSnapAfter) 'Apply never modifies or adds files under mobile/'
    Assert-True ([System.IO.File]::ReadAllText($appUp) -eq $appV2Text) 'upstream App.kt untouched by Apply'

    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'Check passes after Apply' $r.Output

    $r = Invoke-Sync -Arguments @('-Mode', 'Apply')
    Assert-True ($r.ExitCode -eq 0) 'second Apply on clean tree exits 0' $r.Output
    Assert-True ($r.Output -match 'copied=0 ' -and $r.Output -match 'conflicts=0 errors=0') 'second Apply copies nothing and reports no conflicts' $r.Output

    # --- Scenario 8: Apply conflicts ----------------------------------------------------------
    Set-Scenario '8. Apply: refuses to overwrite locally modified targets'
    # Case A: upstream drifted AND target modified locally
    Write-AsciiFile -Path $appUp -Text ($appV2Text + "// upstream change v3`n")
    Add-AsciiText -Path $appTgt -Text "// local edit (keep me)`n"
    $localAppHash = Get-TestSha -Path $appTgt
    $manifestBeforeConflict = Get-TestSha -Path $fixtureManifest
    $upstreamAppHashV3 = Get-TestSha -Path $appUp
    $mobileSnapBeforeConflict = Get-TreeSnapshot -Root $fixtureMobile

    $r = Invoke-Sync -Arguments @('-Mode', 'Apply')
    Assert-True ($r.ExitCode -ne 0) 'Apply exits non-zero on both-modified conflict' $r.Output
    Assert-True ($r.Output -match 'conflict' -and $r.Output -match 'refusing to overwrite') 'report explains conflict and refusal' $r.Output
    Assert-True ($r.Output -match 'AND upstream mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App\.kt drifted') 'report mentions upstream drift in conflict' $r.Output
    Assert-True ((Get-TestSha -Path $appTgt) -eq $localAppHash) 'locally modified target App.kt is preserved byte-for-byte'
    Assert-True ((Get-TestSha -Path $fixtureManifest) -eq $manifestBeforeConflict) 'manifest unchanged on conflict (baseline kept)'
    Assert-True ((Get-TestSha -Path $appUp) -eq $upstreamAppHashV3) 'upstream App.kt untouched by conflicting Apply'
    Assert-True (Test-SnapshotEqual $mobileSnapBeforeConflict (Get-TreeSnapshot -Root $fixtureMobile)) 'no writes under mobile/ during conflict Apply'

    # cleanup case A: restore target to recorded v2 state and upstream to v2 state
    Write-AsciiFile -Path $appTgt -Text $appV2Text
    Write-AsciiFile -Path $appUp -Text $appV2Text

    # Case B: upstream unchanged, target modified locally
    Add-AsciiText -Path $artistTestTgt -Text "// local test edit`n"
    $localArtistHash = Get-TestSha -Path $artistTestTgt
    $r = Invoke-Sync -Arguments @('-Mode', 'Apply')
    Assert-True ($r.ExitCode -ne 0) 'Apply exits non-zero when only target is locally modified' $r.Output
    Assert-True ($r.Output -match 'conflict' -and $r.Output -match 'ArtistLineTest\.kt') 'report names conflict for ArtistLineTest.kt' $r.Output
    Assert-True ((Get-TestSha -Path $artistTestTgt) -eq $localArtistHash) 'locally modified ArtistLineTest.kt is preserved'
    Write-AsciiFile -Path $artistTestTgt -Text $artistTestText

    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'Check passes after conflicts were resolved manually' $r.Output

    # Case C: partial Apply - clean copy entry is updated while another entry conflicts
    $artistV2Text = $artistTestText + "// upstream test change`n"
    Write-AsciiFile -Path $artistTestUp -Text $artistV2Text
    Write-AsciiFile -Path $appUp -Text ($appV2Text + "// upstream change v3`n")
    Add-AsciiText -Path $appTgt -Text "// local edit v3 (keep me)`n"
    $localAppHashV3 = Get-TestSha -Path $appTgt
    $r = Invoke-Sync -Arguments @('-Mode', 'Apply')
    Assert-True ($r.ExitCode -ne 0) 'partial Apply exits non-zero because one entry conflicts' $r.Output
    Assert-True ($r.Output -match '\[COPY \] unified/ui/src/commonTest/kotlin/win/milmanart/xmusic/ui/ArtistLineTest\.kt') 'clean copy entry is still copied during partial Apply' $r.Output
    Assert-True ($r.Output -match 'conflict' -and $r.Output -match 'App\.kt') 'conflicting entry is reported' $r.Output
    Assert-True ((Get-TestSha -Path $artistTestTgt) -eq (Get-TestSha -Path $artistTestUp)) 'clean copy target ArtistLineTest.kt updated to new upstream bytes' $r.Output
    Assert-True ((Get-TestSha -Path $appTgt) -eq $localAppHashV3) 'conflicting target App.kt preserved byte-for-byte'
    $doc = Read-TestManifest -Path $fixtureManifest
    Assert-True ([string](Get-TestEntry $doc $T_ARTIST_TEST).upstreamSha256 -eq (Get-TestSha -Path $artistTestUp)) 'manifest refreshed for copied ArtistLineTest.kt during partial Apply'
    Assert-True ([string](Get-TestEntry $doc $T_APP).upstreamSha256 -eq $newAppHash) 'manifest baseline for conflicting App.kt stays at previous recorded hash'
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -ne 0 -and $r.Output -match 'conflict' -and $r.Output -match 'App\.kt' -and $r.Output -notmatch 'ArtistLineTest\.kt') 'Check after partial Apply reports only the unresolved App.kt conflict' $r.Output

    # resolve the remaining conflict manually
    Write-AsciiFile -Path $appTgt -Text $appV2Text
    Write-AsciiFile -Path $appUp -Text $appV2Text
    $r = Invoke-Sync -Arguments @('-Mode', 'Check')
    Assert-True ($r.ExitCode -eq 0) 'Check passes after resolving the partial-apply conflict' $r.Output

    # --- Scenario 9: Invalid entries / guards ---------------------------------------------------
    Set-Scenario '9. Guards: invalid paths and manifests inside mobile/ are rejected'
    $badManifestPath = Join-Path $tempRoot 'bad-manifest.json'
    $badTarget = '../mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'
    $badDoc = [ordered]@{
        schemaVersion = 1
        entries = @(
            [ordered]@{
                upstream = $U_APP
                target = $badTarget
                mode = 'copy'
                upstreamSha256 = (Get-TestSha -Path $appUp)
                note = 'path traversal attempt'
            }
        )
    }
    Write-AsciiFile -Path $badManifestPath -Text (ConvertTo-Json -InputObject $badDoc -Depth 5)
    $upstreamAppHashBefore = Get-TestSha -Path $appUp
    $evilPath = Get-RepoFile 'unified/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'
    if (Test-Path -LiteralPath $evilPath) { Remove-Item -LiteralPath $evilPath -Force }

    $r = Invoke-Sync -Arguments @('-Mode', 'Apply', '-ManifestPath', $badManifestPath)
    Assert-True ($r.ExitCode -ne 0) 'Apply rejects escaping target path' $r.Output
    Assert-True ($r.Output -match 'invalid path|invalid entry' -and $r.Output -match '\.\.' ) 'report names invalid entry with traversal segment' $r.Output
    Assert-True ((Get-TestSha -Path $appUp) -eq $upstreamAppHashBefore) 'upstream App.kt not modified by escaping entry'
    Assert-True (-not (Test-Path -LiteralPath $evilPath)) 'no file created from escaping target path'

    $r = Invoke-Sync -Arguments @('-Mode', 'Check', '-ManifestPath', $badManifestPath)
    Assert-True ($r.ExitCode -ne 0) 'Check rejects escaping target path' $r.Output
    Assert-True ($r.Output -match 'invalid entry') 'Check report names invalid entry' $r.Output

    $manifestInMobile = Get-RepoFile 'mobile/evil-manifest.json'
    $r = Invoke-Sync -Arguments @('-Mode', 'Generate', '-ManifestPath', $manifestInMobile)
    Assert-True ($r.ExitCode -ne 0) 'Generate refuses a manifest path inside mobile/' $r.Output
    Assert-True ($r.Output -match 'refusing to use a manifest inside mobile') 'report explains mobile/ is read-only' $r.Output
    Assert-True (-not (Test-Path -LiteralPath $manifestInMobile)) 'no manifest written inside mobile/'

    # isolated -RepoRoot / -ManifestPath invocation
    $copyManifest = Join-Path $tempRoot 'alt-manifest.json'
    Copy-Item -LiteralPath $fixtureManifest -Destination $copyManifest -Force
    $r = Invoke-Sync -Arguments @('-Mode', 'Check', '-RepoRoot', $repo, '-ManifestPath', $copyManifest)
    Assert-True ($r.ExitCode -eq 0) 'Check with explicit -RepoRoot and -ManifestPath exits 0' $r.Output
    Assert-True ($r.Output -match [regex]::Escape($copyManifest)) 'report uses the explicit manifest path' $r.Output

    $r = Invoke-Sync -Arguments @('-Mode', 'Check', '-ManifestPath', (Join-Path $tempRoot 'does-not-exist.json'))
    Assert-True ($r.ExitCode -ne 0) 'Check with missing manifest exits non-zero' $r.Output
    Assert-True ($r.Output -match '\[FATAL\] manifest not found') 'missing manifest produces a fatal message' $r.Output

    # --- Scenario 10: Canonical text hashing and flat-layout safety ----------------------------
    Set-Scenario '10. Hashing: canonical text EOL (CRLF == LF), binary byte-exact, flat-layout guards'
    $crlfRepo = Join-Path $tempRoot 'crlf-repo'
    $crlfTools = Join-Path $crlfRepo 'unified\tools'
    [void](New-Item -ItemType Directory -Path $crlfTools -Force)
    Copy-Item -LiteralPath $syncSource -Destination (Join-Path $crlfTools 'sync-mobile.ps1') -Force
    $crlfUp = Join-Path $crlfRepo 'mobile\shared\src\commonMain\kotlin\win\milmanart\xmusic\qr\Qr.kt'
    $crlfTgt = Join-Path $crlfRepo 'unified\ui\src\commonMain\kotlin\win\milmanart\xmusic\qr\Qr.kt'
    $crlfText = "package win.milmanart.xmusic.qr`r`n`r`nclass Qr`r`n"
    $lfText = "package win.milmanart.xmusic.qr`n`nclass Qr`n"
    Write-AsciiFile -Path $crlfUp -Text $crlfText
    Write-AsciiFile -Path $crlfTgt -Text $crlfText
    Assert-True ((Get-TestSha -Path $crlfUp) -eq (Get-TestSha -Path $crlfTgt)) 'fixture sanity: identical CRLF bytes have equal hashes'
    $crlfScript = Join-Path $crlfTools 'sync-mobile.ps1'

    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Generate 2>&1
        $gCode = $LASTEXITCODE
        $gOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Check 2>&1
        $cCode = $LASTEXITCODE
        $cOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    Assert-True ($gCode -eq 0) 'CRLF fixture Generate exits 0' $gOut
    $crlfDoc = Read-TestManifest -Path (Join-Path $crlfTools 'upstream-manifest.json')
    $crlfEntry = Get-TestEntry $crlfDoc 'ui/src/commonMain/kotlin/win/milmanart/xmusic/qr/Qr.kt'
    Assert-True ((Get-Mode $crlfEntry) -eq 'copy') 'identical CRLF upstream/target recorded as copy'
    Assert-True ($cCode -eq 0) 'Check passes for identical CRLF bytes' $cOut

    # Same text with LF target vs CRLF upstream is the same canonical text (line endings normalized).
    Write-AsciiFile -Path $crlfTgt -Text $lfText
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Check 2>&1
        $cCode = $LASTEXITCODE
        $cOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    Assert-True ($cCode -eq 0) 'LF target vs CRLF upstream (same text) passes Check (canonical EOL hashing)' $cOut

    # Real text change must still be detected.
    Write-AsciiFile -Path $crlfTgt -Text "package win.milmanart.xmusic.qr`n`nclass QrChanged`n"
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Check 2>&1
        $cCode = $LASTEXITCODE
        $cOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    Assert-True ($cCode -ne 0) 'changed text content fails Check as target drift' $cOut
    Assert-True ($cOut -match 'target drift') 'content difference is reported as target drift' $cOut

    # Binary files remain byte-exact: CRLF vs LF bytes in a binary resource differ.
    $binUp = Join-Path $crlfRepo 'mobile\shared\src\commonMain\composeResources\drawable\raw.bin'
    $binTgt = Join-Path $crlfRepo 'unified\ui\src\commonMain\composeResources\drawable\raw.bin'
    [void](New-Item -ItemType Directory -Path (Split-Path -Parent $binUp) -Force)
    [void](New-Item -ItemType Directory -Path (Split-Path -Parent $binTgt) -Force)
    Write-BytesFile -Path $binUp -Bytes ([byte[]]@(0x0D, 0x0A, 0x00, 0xFF))
    Write-BytesFile -Path $binTgt -Bytes ([byte[]]@(0x0A, 0x00, 0xFF))
    # Restore text target to canonical-equal LF content so Generate produces copy for both entries.
    Write-AsciiFile -Path $crlfTgt -Text $lfText
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Generate 2>&1
        $gCode = $LASTEXITCODE
        $gOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    $crlfDoc = Read-TestManifest -Path (Join-Path $crlfTools 'upstream-manifest.json')
    $crlfEntry = Get-TestEntry $crlfDoc 'ui/src/commonMain/kotlin/win/milmanart/xmusic/qr/Qr.kt'
    Assert-True ($gCode -eq 0 -and (Get-Mode $crlfEntry) -eq 'copy') 'CRLF upstream vs LF target regenerates as copy (canonical text)' $gOut
    $binEntry = Get-TestEntry $crlfDoc 'ui/src/commonMain/composeResources/drawable/raw.bin'
    Assert-True ($null -ne $binEntry -and (Get-Mode $binEntry) -eq 'adapt') 'differing binary resource is recorded as adapt' ($crlfDoc | ConvertTo-Json -Compress)
    Assert-True ($binEntry.upstreamSha256 -eq (Get-TestSha -Path $binUp)) 'binary upstream hash is byte-exact raw SHA-256' "entry=$($binEntry.upstreamSha256) raw=$(Get-TestSha -Path $binUp)"

    # Real Apply/restore of a CRLF source into a missing target must pass post-copy canonical verification.
    Remove-Item -LiteralPath $crlfTgt -Force
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Apply 2>&1
        $aCode = $LASTEXITCODE
        $aOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Check 2>&1
        $cCode = $LASTEXITCODE
        $cOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    Assert-True ($aCode -eq 0) 'CRLF Apply restores a missing text target' $aOut
    Assert-True ((Test-Path -LiteralPath $crlfTgt -PathType Leaf) -and ((Get-TestSha -Path $crlfTgt) -eq (Get-TestSha -Path $crlfUp))) 'CRLF Apply copies exact upstream bytes' $aOut
    Assert-True ($cCode -eq 0) 'Check passes after CRLF Apply restore' $cOut

    # Restore missing binary target too; Copy-FileAtomic must still verify binary bytes byte-exactly.
    Remove-Item -LiteralPath $binTgt -Force
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Apply 2>&1
        $aCode = $LASTEXITCODE
        $aOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    Assert-True ($aCode -eq 0 -or $aOut -match 'adapt') 'Apply leaves adapt binary target untouched' $aOut
    Write-BytesFile -Path $binTgt -Bytes ([byte[]]@(0x0D, 0x0A, 0x00, 0xFF))
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Generate 2>&1
        $gCode = $LASTEXITCODE
        $gOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $crlfScript -Mode Check 2>&1
        $cCode = $LASTEXITCODE
        $cOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    $crlfDoc = Read-TestManifest -Path (Join-Path $crlfTools 'upstream-manifest.json')
    $binEntry = Get-TestEntry $crlfDoc 'ui/src/commonMain/composeResources/drawable/raw.bin'
    Assert-True ($gCode -eq 0 -and (Get-Mode $binEntry) -eq 'copy') 'byte-identical binary target regenerates as copy' $gOut
    Assert-True ($cCode -eq 0) 'Check passes for byte-exact binary copy' $cOut

    # --- Scenario 11: Flat layout (main repo) target allowlist + upstream immutability ------------
    Set-Scenario '11. Flat layout: only <module>/src/<sourceSet>/ targets are writable; old/ is protected'
    $flatRepo = Join-Path $tempRoot 'flat-repo'
    $flatTools = Join-Path $flatRepo 'tools'
    [void](New-Item -ItemType Directory -Path $flatTools -Force)
    [void](New-Item -ItemType Directory -Path (Join-Path $flatRepo 'old\xmusic-mobile\shared\src\commonMain\kotlin\win\milmanart\xmusic\ui') -Force)
    [void](New-Item -ItemType Directory -Path (Join-Path $flatRepo 'ui\src\commonMain\kotlin\win\milmanart\xmusic\ui') -Force)
    Write-AsciiFile -Path (Join-Path $flatRepo 'settings.gradle.kts') -Text "rootProject.name = `"flat-fixture`"`n"
    Copy-Item -LiteralPath $syncSource -Destination (Join-Path $flatTools 'sync-mobile.ps1') -Force
    $flatUp = Join-Path $flatRepo 'old\xmusic-mobile\shared\src\commonMain\kotlin\win\milmanart\xmusic\ui\App.kt'
    $flatTgt = Join-Path $flatRepo 'ui\src\commonMain\kotlin\win\milmanart\xmusic\ui\App.kt'
    Write-AsciiFile -Path $flatUp -Text "package win.milmanart.xmusic.ui`n`nclass App`n"
    Write-AsciiFile -Path $flatTgt -Text "package win.milmanart.xmusic.ui`n`nclass App`n"
    $flatScript = Join-Path $flatTools 'sync-mobile.ps1'
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $flatScript -Mode Generate 2>&1
        $gCode = $LASTEXITCODE
        $gOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $flatScript -Mode Check 2>&1
        $cCode = $LASTEXITCODE
        $cOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    Assert-True ($gCode -eq 0 -and $gOut -match 'old\\xmusic-mobile') 'flat layout Generate finds upstream in old/xmusic-mobile' $gOut
    $flatDoc = Read-TestManifest -Path (Join-Path $flatTools 'upstream-manifest.json')
    Assert-True ($flatDoc.upstreamRoot -eq 'old/xmusic-mobile' -and $flatDoc.targetRoot -eq '.') 'flat layout manifest metadata records old/xmusic-mobile -> .' ($flatDoc | ConvertTo-Json -Compress)
    Assert-True ($cCode -eq 0) 'flat layout Check passes' $cOut

    $flatUpHash = Get-TestSha -Path $flatUp
    $flatManifest = Join-Path $flatTools 'upstream-manifest.json'
    $flatDoc = Read-TestManifest -Path $flatManifest
    $flatEntry = Get-TestEntry $flatDoc 'ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'
    $flatSha = $flatEntry.upstreamSha256
    # Invalid file/directory combinations: a parent segment that is a file, and a final target that is a directory.
    $blocker = Join-Path $flatRepo 'ui\src\commonMain\kotlin\win\milmanart\xmusic\blocker'
    Write-AsciiFile -Path $blocker -Text 'not a directory'
    $dirTarget = Join-Path $flatRepo 'ui\src\commonMain\kotlin\win\milmanart\xmusic\DirTarget.kt'
    [void](New-Item -ItemType Directory -Path $dirTarget -Force)
    $badTargets = @(
        'old/xmusic-mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/Evil.kt',
        '.git/config',
        'ui/src/commonMain/../../old/xmusic-mobile/shared/src/Evil.kt',
        'apps/desktop/src/desktopMain/Evil.kt',
        'ui/src/commonMain/kotlin/win/.git/Evil.kt',
        'ui/src/commonMain/kotlin/win/milmanart/xmusic/blocker/Evil.kt',
        'ui/src/commonMain/kotlin/win/milmanart/xmusic/DirTarget.kt'
    )
    foreach ($badT in $badTargets) {
        $bad = [ordered]@{
            schemaVersion = 1
            entries = @(
                [ordered]@{ upstream = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'; target = $badT; mode = 'copy'; upstreamSha256 = $flatSha; note = 'unsafe' }
            )
        }
        $bm = Join-Path $flatTools 'bad.json'
        Write-AsciiFile -Path $bm -Text (ConvertTo-Json -InputObject $bad -Depth 5)
        $ErrorActionPreference = 'Continue'
        try {
            $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $flatScript -Mode Apply -WhatIf -ManifestPath $bm 2>&1
            $aCode = $LASTEXITCODE
            $aOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        } finally {
            $ErrorActionPreference = $prev
        }
        Assert-True ($aCode -ne 0) "Apply rejects unsafe target '$badT'" $aOut
        Assert-True ($aOut -match 'not allowed|invalid path|escapes|reparse|src|must start|not a directory|existing directory|protected \.git') "Apply explains rejection for '$badT'" $aOut
    }
    Assert-True ((Get-TestSha -Path $flatUp) -eq $flatUpHash) 'upstream file in old/ is unchanged after rejected Apply attempts'

    # Junction inside target tree must be rejected (no traversal through reparse points).
    $juncBase = Join-Path $flatRepo 'ui\src\commonMain\kotlin\win\milmanart\xmusic'
    $juncPath = Join-Path $juncBase 'junc'
    if (-not (Test-Path -LiteralPath $juncBase)) { [void](New-Item -ItemType Directory -Path $juncBase -Force) }
    $outsideDir = Join-Path $tempRoot 'outside-junction'
    [void](New-Item -ItemType Directory -Path $outsideDir -Force)
    $junctionOk = $false
    try {
        [void](New-Item -ItemType Junction -Path $juncPath -Target $outsideDir -ErrorAction Stop)
        $junctionOk = $true
    } catch { $junctionOk = $false }
    if ($junctionOk) {
        $jManifest = [ordered]@{
            schemaVersion = 1
            entries = @(
                [ordered]@{ upstream = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'; target = 'ui/src/commonMain/kotlin/win/milmanart/xmusic/junc/Evil.kt'; mode = 'copy'; upstreamSha256 = $flatSha; note = 'junction' }
            )
        }
        $jm = Join-Path $flatTools 'junction.json'
        Write-AsciiFile -Path $jm -Text (ConvertTo-Json -InputObject $jManifest -Depth 5)
        $ErrorActionPreference = 'Continue'
        try {
            $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $flatScript -Mode Apply -ManifestPath $jm 2>&1
            $jCode = $LASTEXITCODE
            $jOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        } finally {
            $ErrorActionPreference = $prev
        }
        Assert-True ($jCode -ne 0) 'Apply rejects target traversing a junction' $jOut
        Assert-True (-not (Test-Path -LiteralPath (Join-Path $outsideDir 'Evil.kt'))) 'rejected junction write does not create outside file' $jOut
        cmd /c rmdir "$juncPath" | Out-Null
    } else {
        Assert-True $false 'could not create junction fixture for safety test'
    }

    # Manifest destination must be protected from mobile/, .git/ and old/.
    $gitDir = Join-Path $flatRepo '.git'
    [void](New-Item -ItemType Directory -Path $gitDir -Force)
    $oldOther = Join-Path $flatRepo 'old\other'
    [void](New-Item -ItemType Directory -Path $oldOther -Force)
    foreach ($protectedManifest in @((Join-Path $gitDir 'manifest.json'), (Join-Path $oldOther 'manifest.json'))) {
        $ErrorActionPreference = 'Continue'
        try {
            $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $flatScript -Mode Generate -ManifestPath $protectedManifest 2>&1
            $pCode = $LASTEXITCODE
            $pOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        } finally {
            $ErrorActionPreference = $prev
        }
        Assert-True ($pCode -ne 0 -and $pOut -match 'refusing') "Generate refuses manifest inside protected path '$protectedManifest'" $pOut
        Assert-True (-not (Test-Path -LiteralPath $protectedManifest)) "protected manifest path was not created: $protectedManifest"
    }
    # External explicit manifests: existing directory or file-as-parent must be rejected too.
    $externalDir = Join-Path $tempRoot 'external-manifest-dir'
    [void](New-Item -ItemType Directory -Path $externalDir -Force)
    $externalFile = Join-Path $tempRoot 'external-manifest-parent'
    Write-AsciiFile -Path $externalFile -Text 'not a directory'
    foreach ($case in @(
        @{ Path = $externalDir; Pattern = 'existing directory' },
        @{ Path = (Join-Path $externalFile 'manifest.json'); Pattern = 'not a directory' }
    )) {
        $ErrorActionPreference = 'Continue'
        try {
            $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $flatScript -Mode Generate -ManifestPath $case.Path 2>&1
            $eCode = $LASTEXITCODE
            $eOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
        } finally {
            $ErrorActionPreference = $prev
        }
        Assert-True ($eCode -ne 0 -and $eOut -match $case.Pattern) "external manifest target rejected: $($case.Path)" $eOut
    }
    Assert-True ((Test-Path -LiteralPath $externalDir -PathType Container) -and -not (Test-Path -LiteralPath (Join-Path $externalDir 'xmanifest.json'))) 'external directory manifest target was not written'

    # A valid first entry that actually needs a copy must still stay untouched when another entry is unsafe.
    Write-AsciiFile -Path $flatUp -Text "package win.milmanart.xmusic.ui`n`nclass AppV2`n"
    $mixed = [ordered]@{
        schemaVersion = 1
        entries = @(
            [ordered]@{ upstream = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'; target = 'ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'; mode = 'copy'; upstreamSha256 = $flatSha; note = 'ok' },
            [ordered]@{ upstream = 'shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt'; target = 'old/xmusic-mobile/shared/src/Evil.kt'; mode = 'copy'; upstreamSha256 = $flatSha; note = 'bad' }
        )
    }
    $mm = Join-Path $flatTools 'mixed.json'
    Write-AsciiFile -Path $mm -Text (ConvertTo-Json -InputObject $mixed -Depth 5)
    $flatTgtBefore = Get-TestSha -Path $flatTgt
    $mmBefore = Get-TestSha -Path $mm
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & $psExe -NoProfile -ExecutionPolicy Bypass -File $flatScript -Mode Apply -ManifestPath $mm 2>&1
        $mCode = $LASTEXITCODE
        $mOut = (@($raw) | ForEach-Object { $_.ToString() }) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    Assert-True ($mCode -ne 0) 'Apply with one unsafe entry aborts before any write' $mOut
    Assert-True ((Get-TestSha -Path $flatTgt) -eq $flatTgtBefore) 'valid entry needing copy is not copied when another entry is unsafe (validate-all-first)' $mOut
    Assert-True ((Get-TestSha -Path $mm) -eq $mmBefore) 'manifest is not refreshed when Apply aborts validation' $mOut

    $exitCode = 0
} catch {
    $script:FailCount++
    [void]$script:Failures.Add($script:Scenario + ' :: unexpected exception: ' + $_.Exception.Message)
    Write-Output ''
    Write-Output ('[FAIL] unexpected exception in scenario "' + $script:Scenario + '": ' + $_.Exception.Message)
    if ($null -ne $_.ScriptStackTrace) { Write-Output $_.ScriptStackTrace }
} finally {
    try {
        if (Test-Path -LiteralPath $tempRoot) {
            Remove-Item -LiteralPath $tempRoot -Recurse -Force
            Write-Output ''
            Write-Output ("Cleaned up temp fixture: " + $tempRoot)
        }
    } catch {
        Write-Output ("[WARN] cleanup failed for " + $tempRoot + ": " + $_.Exception.Message)
    }
}

Write-Output ''
if ($script:FailCount -eq 0) {
    Write-Output ("RESULT: PASS (" + $script:PassCount + " assertions passed, 0 failed)")
    exit 0
} else {
    Write-Output ("RESULT: FAIL (" + $script:PassCount + " assertions passed, " + $script:FailCount + " failed)")
    foreach ($f in $script:Failures) { Write-Output ("  FAILED: " + $f) }
    exit 1
}
