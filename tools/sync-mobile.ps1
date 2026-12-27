#requires -Version 5.1
<#
.SYNOPSIS
    One-way drift checker and synchronizer: old/xmusic-mobile/ (upstream, read-only) -> repository root
    (flat layout). Legacy mobile/ -> unified/ repositories remain supported for self-tests.

.DESCRIPTION
    Controls drift between the archived old/xmusic-mobile repository (source of truth) and the unified
    KMP project at the repository root. The script NEVER writes to the upstream repository: Check only
    reads, Apply writes only to allow-listed <module>/src/<sourceSet>/ targets and the manifest,
    Generate only writes the manifest.

CONVENTIONS
    - Script location: <repo>/tools/sync-mobile.ps1 (flat layout: upstream old/xmusic-mobile, target .)
      or <repo>/unified/tools/sync-mobile.ps1 (legacy layout: upstream mobile, target unified).
      Repo root is detected from the script location (or override with -RepoRoot).
    - Manifest default: <script dir>/upstream-manifest.json. Override with -ManifestPath.
    - Manifest "upstream" paths are relative to the upstream root (old/xmusic-mobile/ or mobile/), e.g.
        shared/src/commonMain/kotlin/win/milmanart/xmusic/Platform.kt
    - Manifest "target" paths are relative to the target root (repository root or unified/), e.g.
        base/src/commonMain/kotlin/win/milmanart/xmusic/Platform.kt
    - Manifest schemaVersion = 1:
        { "schemaVersion": 1, "upstreamRoot": "old/xmusic-mobile", "targetRoot": ".",
          "entries": [ { "upstream": "...", "target": "...", "mode": "copy"|"adapt",
                         "upstreamSha256": "<64 lowercase hex or null>", "note": "..." } ] }
      A raw array of entries is also accepted when reading.
    - upstreamSha256 is the SHA-256 baseline for drift detection. Text files (.kt, .xml, .json, .md,
      .properties, ...) are hashed canonically with CRLF/CR normalized to LF, so a fresh checkout with
      a different core.autocrlf setting keeps the manifest valid. Binary files are hashed byte-exact.
    - Paths in the manifest use '/' separators.
    - Flat-layout targets are restricted to <module>/src/<sourceSet>/... for known unified modules and
      source sets; old/, .git, traversal and reparse points/junctions are rejected.

MODES
    -Mode Check     Read-only. For every entry:
                      copy : upstream exists, sha256(upstream) == upstreamSha256, target exists and
                             sha256(target) == upstreamSha256.
                      adapt: upstream exists and sha256(upstream) == upstreamSha256, target exists
                             (target bytes are NOT compared; adaptations are accepted).
                    Also scans <target>/<module>/src/{commonMain,commonTest,androidMain,iosMain} for
                    files that share a relative path with an upstream file but are not listed in the
                    manifest ("unlisted copy candidate"). This is an ERROR by default; pass
                    -UnlistedAsWarning to downgrade it to a warning. Never writes anything.

    -Mode Apply     Validates every destination before the first write (one unsafe entry aborts the
                    whole Apply with no changes). Copies only entries with mode == "copy" where the
                    target is missing OR equals the recorded hash (clean). If upstream drifted and the
                    target is clean, the target is updated atomically and the entry's upstreamSha256 is
                    refreshed; the manifest is rewritten atomically. Adapt entries are skipped and
                    reported (not an error). Locally modified targets are never overwritten: reported as
                    a conflict and Apply exits non-zero. -WhatIf / -DryRun prints the plan.

    -Mode Generate  Rebuilds/refreshes the manifest from the current tree. Scans upstream
                    shared/src/{commonMain,commonTest,androidMain,iosMain}/kotlin/win/milmanart/xmusic/**
                    (and composeResources where present) and matches <module>/src/<sourceSet>/<same tail>.
                    Canonically identical text / byte-identical binaries => mode "copy", different
                    bytes => mode "adapt"; upstreamSha256 = current canonical upstream hash. New target
                    files without an upstream counterpart (ml, capability, etc.) stay unlisted;
                    desktopMain/desktopTest are skipped; xcore and build directories are never scanned.
                    Existing notes are preserved while the mode is unchanged. Writes manifest atomically.

    -WhatIf / -DryRun   No writes (Apply, Generate).
    -UnlistedAsWarning  Check: report unlisted copy candidates as warnings instead of errors.
    -RepoRoot <dir>     Repository root (contains old/xmusic-mobile/ or mobile/).
    -ManifestPath <p>   Manifest file path.

USAGE
    powershell -ExecutionPolicy Bypass -File tools\sync-mobile.ps1 -Mode Check
    powershell -ExecutionPolicy Bypass -File tools\sync-mobile.ps1 -Mode Apply -WhatIf
    powershell -ExecutionPolicy Bypass -File tools\sync-mobile.ps1 -Mode Apply
    powershell -ExecutionPolicy Bypass -File tools\sync-mobile.ps1 -Mode Generate
    powershell -ExecutionPolicy Bypass -File tools\test-sync-mobile.ps1

EXIT CODES
    0 = success (Check: no errors, warnings allowed; Apply: no conflicts/errors; Generate: ok)
    1 = drift, missing files, invalid manifest, conflicts or any fatal error

LIMITATIONS
    - One-way only: upstream deletions or renames are never mirrored; Generate drops entries whose
      target disappeared or no longer matches an upstream path (reported as [DROP]).
    - Adapted files are only checked for upstream drift; porting upstream changes into an adapted
      target is manual, then run -Mode Generate to record the new baseline.
    - xcore, androidApp and Gradle build files are out of scope (managed separately).
    - The manifest is a whitelist: target files with no upstream path match are intentionally unlisted.
    - When Apply/Generate rewrite the manifest, entries are normalized to the five schema fields
      (upstream, target, mode, upstreamSha256, note); unknown extra fields are dropped.
    - Scan scope is fixed to source sets commonMain, commonTest, androidMain, iosMain;
      desktopMain/desktopTest are deliberately ignored (new desktop actuals have no upstream).
    - Script source is ASCII-only so Windows PowerShell 5.1 parses it correctly without a BOM.
#>
[CmdletBinding()]
param(
    [ValidateSet('Check', 'Apply', 'Generate')]
    [string]$Mode = 'Check',

    [string]$RepoRoot,

    [string]$ManifestPath,

    [switch]$WhatIf,

    [switch]$DryRun,

    [switch]$UnlistedAsWarning
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0
$script:LayoutUpstreamRoot = 'mobile'
$script:LayoutTargetRoot = 'unified'
$script:LayoutGeneratedBy = 'unified/tools/sync-mobile.ps1'

$script:SourceSets = @('commonMain', 'commonTest', 'androidMain', 'iosMain')
$script:DefaultCopyNote = 'Exact copy of upstream (recorded by Generate).'
$script:DefaultAdaptNote = 'Adapted copy; target differs from upstream. Manual port required when upstream changes.'
$script:SchemaVersion = 1

# ---------------------------------------------------------------------------------------------------
# Generic helpers
# ---------------------------------------------------------------------------------------------------

function Get-Field {
    param($Object, [string]$Name)
    if ($null -eq $Object) { return $null }
    if ($Object -is [System.Collections.IDictionary]) {
        if ($Object.Contains($Name)) { return $Object[$Name] }
        return $null
    }
    $prop = $Object.PSObject.Properties[$Name]
    if ($null -eq $prop) { return $null }
    return $prop.Value
}

function Test-Sha256Hex {
    param($Value)
    if ($null -eq $Value) { return $false }
    if ($Value -isnot [string]) { return $false }
    return ($Value -match '^[0-9a-fA-F]{64}$')
}

$script:TextHashExtensions = @(
    '.kt', '.kts', '.java', '.xml', '.json', '.md', '.txt', '.properties', '.toml', '.gradle',
    '.pro', '.ftl', '.csv', '.js', '.html', '.css', '.yml', '.yaml'
)
function Test-TextHashPath {
    param([string]$Path)
    $ext = [System.IO.Path]::GetExtension($Path)
    if ([string]::IsNullOrEmpty($ext)) { return $false }
    return ($script:TextHashExtensions -contains $ext.ToLowerInvariant())
}

# Canonical text hash: CRLF/CR and LF are equivalent for text files so a fresh checkout with
# different core.autocrlf settings keeps the manifest valid. Binary files are hashed byte-for-byte.
function Get-Sha256Hex {
    param([string]$Path, [string]$ModePath = '')
    if ([string]::IsNullOrWhiteSpace($ModePath)) { $ModePath = $Path }
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $raw = [System.IO.File]::ReadAllBytes($Path)
        if (Test-TextHashPath -Path $ModePath) {
            $out = New-Object System.Collections.Generic.List[byte]($raw.Length)
            $i = 0
            while ($i -lt $raw.Length) {
                $b = $raw[$i]
                if (($b -eq 13) -and (($i + 1) -lt $raw.Length) -and ($raw[$i + 1] -eq 10)) {
                    $i++
                    continue
                }
                if ($b -eq 13) { $out.Add([byte]10) } else { $out.Add([byte]$b) }
                $i++
            }
            $bytes = $sha.ComputeHash($out.ToArray())
        } else {
            $bytes = $sha.ComputeHash($raw)
        }
    } finally {
        $sha.Dispose()
    }
    return ([System.BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant())
}

function Assert-SafeTargetPath {
    param([string]$UnifiedDir, [string]$MobileDir, [string]$TargetRel)
    $allowedModules = @('base', 'net', 'connect', 'audio', 'personalization', 'audiomood', 'offload', 'player', 'ui', 'ml')
    $allowedSets = @('commonMain', 'commonTest', 'androidMain', 'iosMain')
    $parts = $TargetRel.Split('/')
    if ($parts.Count -lt 4) { throw "target path must be <module>/src/<sourceSet>/<file>: $TargetRel" }
    if ($allowedModules -notcontains $parts[0]) { throw "target module '$($parts[0])' is not allowed: $TargetRel" }
    if ($parts[1] -ne 'src') { throw "target path must start with <module>/src/: $TargetRel" }
    if ($allowedSets -notcontains $parts[2]) { throw "target source set '$($parts[2])' is not allowed: $TargetRel" }
    foreach ($segment in $parts) {
        if ($segment -ieq '.git') { throw "target path contains protected .git segment: $TargetRel" }
    }
    $full = Resolve-UnderRoot -Root $UnifiedDir -RelativePath $TargetRel
    if (Test-PathInside -Path $full -Root $MobileDir) {
        throw "target resolves inside the read-only upstream repository: $TargetRel"
    }
    # Reject existing junction/symlink segments and invalid file/directory combinations so writes cannot
    # escape through a reparse point or fail after an earlier entry was already copied.
    $cur = [System.IO.Path]::GetFullPath($UnifiedDir).TrimEnd([char[]]@('\', '/'))
    for ($i = 0; $i -lt $parts.Count; $i++) {
        $seg = $parts[$i]
        $cur = Join-Path $cur $seg
        if (Test-Path -LiteralPath $cur) {
            $attr = [System.IO.File]::GetAttributes($cur)
            if (($attr -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw "target path traverses a reparse point/junction: $TargetRel"
            }
            $isLast = ($i -eq ($parts.Count - 1))
            if (-not $isLast) {
                if (($attr -band [System.IO.FileAttributes]::Directory) -eq 0) {
                    throw "target path parent segment is not a directory: $TargetRel"
                }
            } elseif (($attr -band [System.IO.FileAttributes]::Directory) -ne 0) {
                throw "target path is an existing directory, not a file: $TargetRel"
            }
        }
    }
    return $full
}

function Assert-SafeManifestPath {
    param([string]$ManifestPath, [string]$RepoRoot, [string]$MobileDir)
    $full = [System.IO.Path]::GetFullPath($ManifestPath)
    if (Test-PathInside -Path $full -Root $MobileDir) {
        throw "refusing to use a manifest inside mobile/ (upstream is read-only): $full"
    }
    $repoFull = [System.IO.Path]::GetFullPath($RepoRoot).TrimEnd([char[]]@('\', '/'))
    $insideRepo = Test-PathInside -Path $full -Root $repoFull
    $segments = @()
    $cur = $repoFull
    if ($insideRepo) {
        $rel = $full.Substring($repoFull.Length + 1)
        $segments = $rel.Split([char[]]@('\', '/'), [System.StringSplitOptions]::RemoveEmptyEntries)
        if ($segments.Count -gt 0 -and ($segments[0] -ieq 'old' -or $segments[0] -ieq '.git')) {
            throw "refusing to write a manifest inside protected repository path: $full"
        }
    } else {
        # Explicit manifests outside the repository are allowed (tests/tools), but never under .git.
        $rootPath = [System.IO.Path]::GetPathRoot($full)
        $cur = $rootPath.TrimEnd([char[]]@('\', '/'))
        $segments = $full.Substring($rootPath.Length).Split([char[]]@('\', '/'), [System.StringSplitOptions]::RemoveEmptyEntries)
    }
    for ($i = 0; $i -lt $segments.Count; $i++) {
        $seg = $segments[$i]
        if ($seg -ieq '.git') { throw "refusing to use a manifest inside .git: $full" }
        $cur = $cur + [System.IO.Path]::DirectorySeparatorChar + $seg
        $isLast = ($i -eq ($segments.Count - 1))
        if (Test-Path -LiteralPath $cur) {
            $attr = [System.IO.File]::GetAttributes($cur)
            if ($insideRepo -and (($attr -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
                throw "manifest path traverses a reparse point/junction: $full"
            }
            if (-not $isLast) {
                if (($attr -band [System.IO.FileAttributes]::Directory) -eq 0) {
                    throw "manifest path parent segment is not a directory: $full"
                }
            } elseif (($attr -band [System.IO.FileAttributes]::Directory) -ne 0) {
                throw "manifest path is an existing directory, not a file: $full"
            }
        }
    }
}

function ConvertTo-NormalizedRelativePath {
    param([string]$Path, [string]$Label)
    if ([string]::IsNullOrWhiteSpace($Path)) { throw "invalid path ($Label): empty" }
    $p = $Path.Replace('\', '/')
    if ($p.StartsWith('/') -or $p.Contains(':')) { throw "invalid path ($Label): must be relative without drive or colon: $Path" }
    $parts = $p.Split('/')
    foreach ($seg in $parts) {
        if (($seg -eq '') -or ($seg -eq '.') -or ($seg -eq '..')) {
            throw "invalid path ($Label): '$Path' contains an empty, '.' or '..' segment"
        }
    }
    return ($parts -join '/')
}

function Test-PathInside {
    param([string]$Path, [string]$Root)
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    if ([string]::IsNullOrWhiteSpace($Root)) { return $false }
    $rootFull = [System.IO.Path]::GetFullPath($Root).TrimEnd([char[]]@('\', '/')) + [System.IO.Path]::DirectorySeparatorChar
    $p = [System.IO.Path]::GetFullPath($Path)
    return $p.StartsWith($rootFull, [System.StringComparison]::OrdinalIgnoreCase)
}

function Resolve-UnderRoot {
    param([string]$Root, [string]$RelativePath)
    $native = $RelativePath.Replace('/', [System.IO.Path]::DirectorySeparatorChar)
    $full = [System.IO.Path]::GetFullPath([System.IO.Path]::Combine($Root, $native))
    if (-not (Test-PathInside -Path $full -Root $Root)) {
        throw "path escapes root: $RelativePath"
    }
    return $full
}

function Write-FileAtomic {
    param([string]$Path, [string]$Content)
    $dir = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) {
        [void](New-Item -ItemType Directory -Path $dir -Force)
    }
    $leaf = Split-Path -Leaf $Path
    $tmp = Join-Path $dir ('.' + $leaf + '.tmp-' + [System.Guid]::NewGuid().ToString('N').Substring(0, 10))
    $enc = New-Object System.Text.UTF8Encoding($false)
    try {
        [System.IO.File]::WriteAllText($tmp, $Content, $enc)
        if ([System.IO.File]::Exists($Path)) {
            try {
                [System.IO.File]::Replace($tmp, $Path, $null)
            } catch {
                [System.IO.File]::Copy($tmp, $Path, $true)
                [System.IO.File]::Delete($tmp)
            }
        } else {
            [System.IO.File]::Move($tmp, $Path)
        }
    } finally {
        if ([System.IO.File]::Exists($tmp)) {
            try { [System.IO.File]::Delete($tmp) } catch { }
        }
    }
}

function Copy-FileAtomic {
    param([string]$Source, [string]$Destination, [string]$ExpectedHash)
    $dir = Split-Path -Parent $Destination
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) {
        [void](New-Item -ItemType Directory -Path $dir -Force)
    }
    $leaf = Split-Path -Leaf $Destination
    $tmp = Join-Path $dir ('.' + $leaf + '.sync-tmp-' + [System.Guid]::NewGuid().ToString('N').Substring(0, 10))
    try {
        [System.IO.File]::Copy($Source, $tmp, $true)
        # Hash the temp copy with the destination's extension: the temp name is extension-less and
        # would otherwise be treated as binary, breaking canonical CRLF/LF text verification.
        $tmpHash = Get-Sha256Hex -Path $tmp -ModePath $Destination
        if ($tmpHash -ne $ExpectedHash) {
            throw "post-copy verification failed (temp hash $tmpHash != upstream $ExpectedHash)"
        }
        if ([System.IO.File]::Exists($Destination)) {
            try {
                [System.IO.File]::Replace($tmp, $Destination, $null)
            } catch {
                [System.IO.File]::Copy($tmp, $Destination, $true)
                [System.IO.File]::Delete($tmp)
            }
        } else {
            [System.IO.File]::Move($tmp, $Destination)
        }
    } finally {
        if ([System.IO.File]::Exists($tmp)) {
            try { [System.IO.File]::Delete($tmp) } catch { }
        }
    }
}

# ---------------------------------------------------------------------------------------------------
# Manifest helpers
# ---------------------------------------------------------------------------------------------------

function Read-Manifest {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "manifest not found: $Path (run -Mode Generate first)"
    }
    $raw = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    if ([string]::IsNullOrWhiteSpace($raw)) { throw "manifest is empty: $Path" }
    try {
        $parsed = ConvertFrom-Json -InputObject $raw
    } catch {
        throw "manifest is not valid JSON: $($_.Exception.Message)"
    }

    $schema = $script:SchemaVersion
    $entriesRaw = $null
    $isArray = $false
    if ($null -ne $parsed) {
        if ($parsed -is [System.Array]) {
            $isArray = $true
            $entriesRaw = $parsed
        } else {
            $schemaProp = $parsed.PSObject.Properties['schemaVersion']
            if ($null -eq $schemaProp) { throw "manifest is missing schemaVersion" }
            $schema = 0
            try { $schema = [int]$schemaProp.Value } catch { throw "manifest schemaVersion is not an integer" }
            if ($schema -ne $script:SchemaVersion) {
                throw "unsupported manifest schemaVersion $schema (supported: $($script:SchemaVersion))"
            }
            $entriesProp = $parsed.PSObject.Properties['entries']
            if ($null -eq $entriesProp) { throw "manifest is missing the 'entries' array" }
            $entriesRaw = $entriesProp.Value
            if ($null -eq $entriesRaw) { throw "manifest 'entries' must be an array, got null" }
        }
    } else {
        throw "manifest has no content"
    }
    if (-not $isArray -and ($entriesRaw -isnot [System.Array])) {
        throw "manifest 'entries' must be an array"
    }

    $entries = New-Object System.Collections.Generic.List[object]
    foreach ($item in @($entriesRaw)) {
        if ($null -ne $item) { [void]$entries.Add($item) }
    }
    return [pscustomobject]@{
        SchemaVersion = $schema
        Entries       = $entries.ToArray()
    }
}

function New-NormalizedEntry {
    param($Upstream, $Target, $Mode, $UpstreamSha256, $Note)
    $o = [ordered]@{}
    if ($null -eq $Upstream) { $o['upstream'] = '' } else { $o['upstream'] = [string]$Upstream }
    if ($null -eq $Target) { $o['target'] = '' } else { $o['target'] = [string]$Target }
    if ($null -eq $Mode) { $o['mode'] = '' } else { $o['mode'] = [string]$Mode }
    if ($null -eq $UpstreamSha256) {
        $o['upstreamSha256'] = $null
    } elseif (Test-Sha256Hex $UpstreamSha256) {
        $o['upstreamSha256'] = ([string]$UpstreamSha256).ToLowerInvariant()
    } else {
        $o['upstreamSha256'] = [string]$UpstreamSha256
    }
    if ($null -eq $Note) { $o['note'] = '' } else { $o['note'] = [string]$Note }
    return $o
}

function ConvertTo-ManifestObject {
    param([object[]]$Entries)
    $list = New-Object System.Collections.Generic.List[object]
    foreach ($e in @($Entries)) {
        if ($null -eq $e) { continue }
        $o = New-NormalizedEntry -Upstream (Get-Field $e 'upstream') -Target (Get-Field $e 'target') -Mode (Get-Field $e 'mode') -UpstreamSha256 (Get-Field $e 'upstreamSha256') -Note (Get-Field $e 'note')
        [void]$list.Add($o)
    }
    $doc = [ordered]@{}
    $doc['schemaVersion'] = $script:SchemaVersion
    $doc['upstreamRoot'] = $script:LayoutUpstreamRoot
    $doc['targetRoot'] = $script:LayoutTargetRoot
    $doc['generatedBy'] = $script:LayoutGeneratedBy
    $doc['entries'] = $list.ToArray()
    return $doc
}

function ConvertTo-ManifestJson {
    param($Doc)
    $json = ConvertTo-Json -InputObject $Doc -Depth 6
    return ($json.Replace("`r`n", "`n") + "`n")
}

# ---------------------------------------------------------------------------------------------------
# Discovery helpers (shared by Check unlisted detection and Generate)
# ---------------------------------------------------------------------------------------------------

function Get-UpstreamFiles {
    param([string]$MobileDir)
    $result = New-Object System.Collections.Generic.List[object]
    $srcRoot = Join-Path $MobileDir 'shared\src'
    if (-not (Test-Path -LiteralPath $srcRoot -PathType Container)) {
        throw "upstream source dir not found: $srcRoot"
    }
    foreach ($ss in $script:SourceSets) {
        $ssDir = Join-Path $srcRoot $ss
        if (-not (Test-Path -LiteralPath $ssDir -PathType Container)) { continue }

        $pkgRoot = Join-Path $ssDir 'kotlin\win\milmanart\xmusic'
        if (Test-Path -LiteralPath $pkgRoot -PathType Container) {
            foreach ($f in @(Get-ChildItem -LiteralPath $pkgRoot -Recurse -File -Force)) {
                $rel = $f.FullName.Substring($pkgRoot.Length + 1).Replace('\', '/')
                $key = $ss + '/kotlin/win/milmanart/xmusic/' + $rel
                [void]$result.Add([pscustomobject]@{
                    Key      = $key
                    Upstream = 'shared/src/' + $key
                    FullName = $f.FullName
                })
            }
        }

        $resRoot = Join-Path $ssDir 'composeResources'
        if (Test-Path -LiteralPath $resRoot -PathType Container) {
            foreach ($f in @(Get-ChildItem -LiteralPath $resRoot -Recurse -File -Force)) {
                $rel = $f.FullName.Substring($resRoot.Length + 1).Replace('\', '/')
                $key = $ss + '/composeResources/' + $rel
                [void]$result.Add([pscustomobject]@{
                    Key      = $key
                    Upstream = 'shared/src/' + $key
                    FullName = $f.FullName
                })
            }
        }
    }
    return $result.ToArray()
}

function Get-UnifiedCandidates {
    param([string]$UnifiedDir)
    $result = New-Object System.Collections.Generic.List[object]
    $excluded = @('build', 'native', 'tools', 'docs', 'old', 'gradle', 'apps', '.gradle', '.kotlin')
    $moduleDirs = @(Get-ChildItem -LiteralPath $UnifiedDir -Directory -Force | Where-Object {
        (-not $_.Name.StartsWith('.')) -and ($excluded -notcontains $_.Name)
    } | Sort-Object -Property Name)

    foreach ($mod in $moduleDirs) {
        foreach ($ss in $script:SourceSets) {
            $ssDir = Join-Path $mod.FullName ('src\' + $ss)
            if (-not (Test-Path -LiteralPath $ssDir -PathType Container)) { continue }
            foreach ($sub in @('kotlin\win\milmanart\xmusic', 'composeResources')) {
                $root = Join-Path $ssDir $sub
                if (-not (Test-Path -LiteralPath $root -PathType Container)) { continue }
                $subKey = $sub.Replace('\', '/')
                foreach ($f in @(Get-ChildItem -LiteralPath $root -Recurse -File -Force)) {
                    $rel = $f.FullName.Substring($root.Length + 1).Replace('\', '/')
                    $key = $ss + '/' + $subKey + '/' + $rel
                    [void]$result.Add([pscustomobject]@{
                        Key        = $key
                        Target     = $mod.Name + '/src/' + $key
                        FullName   = $f.FullName
                        Module     = $mod.Name
                        SourceSet  = $ss
                    })
                }
            }
        }
    }
    return $result.ToArray()
}

# ---------------------------------------------------------------------------------------------------
# Mode: Check (read-only)
# ---------------------------------------------------------------------------------------------------

function Invoke-Check {
    param([string]$MobileDir, [string]$UnifiedDir, [string]$ManifestPath, [switch]$UnlistedAsWarning)

    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add('Mode: Check (read-only; nothing is written)')
    $lines.Add("Mobile (upstream): $MobileDir")
    $lines.Add("Unified (target):  $UnifiedDir")
    $lines.Add("Manifest: $ManifestPath")

    if (-not (Test-Path -LiteralPath $MobileDir -PathType Container)) { throw "upstream dir not found: $MobileDir" }
    if (-not (Test-Path -LiteralPath $UnifiedDir -PathType Container)) { throw "unified dir not found: $UnifiedDir" }

    $manifest = Read-Manifest -Path $ManifestPath
    $entries = @($manifest.Entries)

    $errors = 0
    $warnings = 0
    $ok = 0
    $modeCounts = @{ copy = 0; adapt = 0 }
    $problemLines = New-Object System.Collections.Generic.List[string]
    $manifestTargets = @{}
    $seenPairs = @{}
    $idx = 0

    foreach ($e in $entries) {
        $idx++
        $upRaw = Get-Field $e 'upstream'
        $tgtRaw = Get-Field $e 'target'
        $modeRaw = Get-Field $e 'mode'
        $recRaw = Get-Field $e 'upstreamSha256'

        $upRel = $null
        $tgtRel = $null
        $upPath = $null
        $tgtPath = $null
        try {
            $upRel = ConvertTo-NormalizedRelativePath -Path ([string]$upRaw) -Label 'upstream'
            if (-not $upRel.StartsWith('shared/src/', [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "upstream path must start with 'shared/src/': $upRel"
            }
            $tgtRel = ConvertTo-NormalizedRelativePath -Path ([string]$tgtRaw) -Label 'target'
            $upPath = Resolve-UnderRoot -Root $MobileDir -RelativePath $upRel
            $tgtPath = Assert-SafeTargetPath -UnifiedDir $UnifiedDir -MobileDir $MobileDir -TargetRel $tgtRel
        } catch {
            $errors++
            $problemLines.Add("[ERROR] invalid entry #$idx : $($_.Exception.Message)")
            continue
        }

        $pairKey = $upRel.ToLowerInvariant() + '=>' + $tgtRel.ToLowerInvariant()
        if ($seenPairs.ContainsKey($pairKey)) {
            $errors++
            $problemLines.Add("[ERROR] duplicate manifest entry #$idx : mobile/$upRel -> unified/$tgtRel")
            continue
        }
        $seenPairs[$pairKey] = $true
        $manifestTargets[$tgtRel] = $true

        $mode = ''
        if ($null -ne $modeRaw) { $mode = ([string]$modeRaw).ToLowerInvariant() }
        if (($mode -ne 'copy') -and ($mode -ne 'adapt')) {
            $errors++
            $problemLines.Add("[ERROR] invalid entry #$idx : unsupported mode '$modeRaw' for unified/$tgtRel (expected copy or adapt)")
            continue
        }
        $modeCounts[$mode] = $modeCounts[$mode] + 1

        $hasRecorded = Test-Sha256Hex $recRaw
        $recorded = $null
        if ($hasRecorded) { $recorded = ([string]$recRaw).ToLowerInvariant() }

        $upExists = Test-Path -LiteralPath $upPath -PathType Leaf
        $tgtExists = Test-Path -LiteralPath $tgtPath -PathType Leaf
        $upHash = $null
        $tgtHash = $null
        if ($upExists) { $upHash = Get-Sha256Hex -Path $upPath }
        if ($tgtExists) { $tgtHash = Get-Sha256Hex -Path $tgtPath }

        $entryErrors = 0
        if (-not $upExists) {
            $entryErrors++
            $problemLines.Add("[ERROR] missing upstream: mobile/$upRel not found [mode=$mode, target unified/$tgtRel]")
        }
        if (-not $hasRecorded) {
            $entryErrors++
            $problemLines.Add("[ERROR] missing baseline: unified/$tgtRel has no valid upstreamSha256 (64 hex chars); run -Mode Generate or fix the manifest")
        }
        $upDrift = $false
        if ($upExists -and $hasRecorded -and ($upHash -ne $recorded)) { $upDrift = $true }

        if ($mode -eq 'copy') {
            $tgtModified = $false
            if (-not $tgtExists) {
                $entryErrors++
                $problemLines.Add("[ERROR] missing target: unified/$tgtRel not found [mode=copy, upstream mobile/$upRel]")
            } elseif ($hasRecorded -and ($tgtHash -ne $recorded)) {
                $tgtModified = $true
            }
            if ($upDrift -and $tgtModified) {
                $entryErrors++
                $problemLines.Add("[ERROR] conflict: upstream AND target changed for mobile/$upRel -> unified/$tgtRel (recorded=$($recorded.Substring(0,12)), upstream=$($upHash.Substring(0,12)), target=$($tgtHash.Substring(0,12))); manual merge required")
            } elseif ($upDrift) {
                $entryErrors++
                $problemLines.Add("[ERROR] upstream drift: mobile/$upRel changed (recorded=$($recorded.Substring(0,12)), now=$($upHash.Substring(0,12))) [mode=copy, target unified/$tgtRel is clean; run -Mode Apply to update]")
            } elseif ($tgtModified) {
                $entryErrors++
                $problemLines.Add("[ERROR] target drift: unified/$tgtRel differs from recorded upstream hash (recorded=$($recorded.Substring(0,12)), target=$($tgtHash.Substring(0,12))) [mode=copy]; revert the local edit or adapt the file and run -Mode Generate")
            }
        } else {
            if ($upDrift) {
                $entryErrors++
                $problemLines.Add("[ERROR] upstream drift: mobile/$upRel changed (recorded=$($recorded.Substring(0,12)), now=$($upHash.Substring(0,12))) [mode=adapt, target unified/$tgtRel]; manual re-port required, then run -Mode Generate")
            }
            if (-not $tgtExists) {
                $entryErrors++
                $problemLines.Add("[ERROR] missing target: unified/$tgtRel not found [mode=adapt, upstream mobile/$upRel]")
            }
        }

        if ($entryErrors -eq 0) { $ok++ } else { $errors += $entryErrors }
    }

    # Unlisted copy candidates: files in unified/<module>/src/<sourceSet>/<tail> that have an upstream
    # counterpart at mobile/shared/src/<sourceSet>/<tail> but are not listed in the manifest.
    $upstreamFiles = @(Get-UpstreamFiles -MobileDir $MobileDir)
    $upstreamKeys = @{}
    foreach ($u in $upstreamFiles) { $upstreamKeys[$u.Key] = $u.Upstream }

    $candidates = @(Get-UnifiedCandidates -UnifiedDir $UnifiedDir)
    $unlisted = New-Object System.Collections.Generic.List[string]
    foreach ($c in $candidates) {
        if (-not $upstreamKeys.ContainsKey($c.Key)) { continue }
        if ($manifestTargets.ContainsKey($c.Target)) { continue }
        [void]$unlisted.Add($c.Target + ' <= ' + $upstreamKeys[$c.Key])
    }

    foreach ($item in $unlisted) {
        $parts = $item.Split([string[]]@(' <= '), [System.StringSplitOptions]::None)
        $uTarget = $parts[0]
        $uUpstream = $parts[1]
        if ($UnlistedAsWarning) {
            $warnings++
            $problemLines.Add("[WARN ] unlisted copy candidate: unified/$uTarget has the same relative path as upstream mobile/$uUpstream but is not in the manifest (run -Mode Generate)")
        } else {
            $errors++
            $problemLines.Add("[ERROR] unlisted copy candidate: unified/$uTarget has the same relative path as upstream mobile/$uUpstream but is not in the manifest (run -Mode Generate, or pass -UnlistedAsWarning)")
        }
    }

    $failed = ($errors -gt 0)
    $status = 'PASS'
    if ($failed) { $status = 'FAIL' }

    foreach ($pl in $problemLines) { [void]$lines.Add($pl) }
    [void]$lines.Add('')
    [void]$lines.Add("Summary: entries=$($entries.Count) (copy=$($modeCounts['copy']), adapt=$($modeCounts['adapt'])) ok=$ok errors=$errors warnings=$warnings unlisted=$($unlisted.Count) -> $status")

    return [pscustomobject]@{
        Lines    = $lines.ToArray()
        Errors   = $errors
        Warnings = $warnings
        Failed   = $failed
    }
}

# ---------------------------------------------------------------------------------------------------
# Mode: Apply (copy clean copy entries; never overwrite local edits; refresh manifest)
# ---------------------------------------------------------------------------------------------------

function Invoke-Apply {
    param([string]$MobileDir, [string]$UnifiedDir, [string]$ManifestPath, [switch]$DryRun)

    $lines = New-Object System.Collections.Generic.List[string]
    if ($DryRun) {
        $lines.Add('Mode: Apply (DRY RUN: targets and manifest are not written)')
    } else {
        $lines.Add('Mode: Apply (one-way mobile/ -> unified/; mobile/ is never written)')
    }
    $lines.Add("Mobile (upstream, read-only): $MobileDir")
    $lines.Add("Unified (target):            $UnifiedDir")
    $lines.Add("Manifest: $ManifestPath")

    if (-not (Test-Path -LiteralPath $MobileDir -PathType Container)) { throw "upstream dir not found: $MobileDir" }
    if (-not (Test-Path -LiteralPath $UnifiedDir -PathType Container)) { throw "unified dir not found: $UnifiedDir" }

    $manifest = Read-Manifest -Path $ManifestPath
    $entries = @($manifest.Entries)

    # Validate every destination before the first write: a single unsafe entry aborts Apply with no changes.
    foreach ($e in $entries) {
        $tr = ConvertTo-NormalizedRelativePath -Path ([string](Get-Field $e 'target')) -Label 'target'
        [void](Assert-SafeTargetPath -UnifiedDir $UnifiedDir -MobileDir $MobileDir -TargetRel $tr)
    }

    $newEntries = New-Object System.Collections.Generic.List[object]
    $out = New-Object System.Collections.Generic.List[string]
    $conflicts = 0
    $errors = 0
    $copied = 0
    $upToDate = 0
    $skippedAdapt = 0
    $manifestRefreshed = 0
    $idx = 0

    foreach ($e in $entries) {
        $idx++
        $upRaw = Get-Field $e 'upstream'
        $tgtRaw = Get-Field $e 'target'
        $modeRaw = Get-Field $e 'mode'
        $recRaw = Get-Field $e 'upstreamSha256'
        $noteRaw = Get-Field $e 'note'
        $mode = ''
        if ($null -ne $modeRaw) { $mode = ([string]$modeRaw).ToLowerInvariant() }

        $keepEntry = New-NormalizedEntry -Upstream $upRaw -Target $tgtRaw -Mode $modeRaw -UpstreamSha256 $recRaw -Note $noteRaw

        $upRel = $null
        $tgtRel = $null
        $upPath = $null
        $tgtPath = $null
        $pathOk = $true
        try {
            $upRel = ConvertTo-NormalizedRelativePath -Path ([string]$upRaw) -Label 'upstream'
            if (-not $upRel.StartsWith('shared/src/', [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "upstream path must start with 'shared/src/': $upRel"
            }
            $tgtRel = ConvertTo-NormalizedRelativePath -Path ([string]$tgtRaw) -Label 'target'
            $upPath = Resolve-UnderRoot -Root $MobileDir -RelativePath $upRel
            $tgtPath = Assert-SafeTargetPath -UnifiedDir $UnifiedDir -MobileDir $MobileDir -TargetRel $tgtRel
        } catch {
            $pathOk = $false
            $errors++
            $out.Add("[ERROR] invalid entry #$idx : $($_.Exception.Message)")
            [void]$newEntries.Add($keepEntry)
        }
        if (-not $pathOk) { continue }

        if ($mode -eq 'adapt') {
            $skippedAdapt++
            $out.Add("[SKIP ] adapt: mobile/$upRel -> unified/$tgtRel (manual port; target and manifest entry left untouched)")
            [void]$newEntries.Add($keepEntry)
            continue
        }
        if ($mode -ne 'copy') {
            $errors++
            $out.Add("[ERROR] invalid entry #$idx : unsupported mode '$modeRaw' for unified/$tgtRel (expected copy or adapt)")
            [void]$newEntries.Add($keepEntry)
            continue
        }
        if (-not (Test-Sha256Hex $recRaw)) {
            $errors++
            $out.Add("[ERROR] missing baseline: unified/$tgtRel has no valid upstreamSha256; refusing to touch it (run -Mode Generate or fix the manifest)")
            [void]$newEntries.Add($keepEntry)
            continue
        }
        $recorded = ([string]$recRaw).ToLowerInvariant()

        if (-not (Test-Path -LiteralPath $upPath -PathType Leaf)) {
            $errors++
            $out.Add("[ERROR] missing upstream: mobile/$upRel not found for unified/$tgtRel")
            [void]$newEntries.Add($keepEntry)
            continue
        }
        $upHash = Get-Sha256Hex -Path $upPath
        $tgtExists = Test-Path -LiteralPath $tgtPath -PathType Leaf
        $tgtHash = $null
        if ($tgtExists) { $tgtHash = Get-Sha256Hex -Path $tgtPath }

        # Never overwrite a locally modified target (clean target means hash == recorded baseline).
        if ($tgtExists -and ($tgtHash -ne $recorded)) {
            $conflicts++
            if ($upHash -ne $recorded) {
                $out.Add("[ERROR] conflict: unified/$tgtRel locally modified (target=$($tgtHash.Substring(0,12)) != recorded=$($recorded.Substring(0,12))) AND upstream mobile/$upRel drifted (upstream=$($upHash.Substring(0,12))); refusing to overwrite")
            } else {
                $out.Add("[ERROR] conflict: unified/$tgtRel locally modified (target=$($tgtHash.Substring(0,12)) != recorded=$($recorded.Substring(0,12))); upstream unchanged; refusing to overwrite")
            }
            [void]$newEntries.Add($keepEntry)
            continue
        }

        if ($tgtExists -and ($upHash -eq $recorded)) {
            $upToDate++
            $out.Add("[OK   ] up-to-date: unified/$tgtRel")
            [void]$newEntries.Add($keepEntry)
            continue
        }

        # Safe to copy: target is missing, or target is clean (== recorded) and upstream changed.
        if (-not $tgtExists) {
            if ($upHash -eq $recorded) {
                $reason = 'target missing; restored from upstream'
            } else {
                $reason = "target missing; upstream changed $($recorded.Substring(0,12)) -> $($upHash.Substring(0,12))"
            }
        } else {
            $reason = "upstream changed $($recorded.Substring(0,12)) -> $($upHash.Substring(0,12))"
        }
        $hashChanged = ($upHash -ne $recorded)
        $updatedEntry = New-NormalizedEntry -Upstream $upRaw -Target $tgtRaw -Mode 'copy' -UpstreamSha256 $upHash -Note $noteRaw

        if ($DryRun) {
            $copied++
            if ($hashChanged) { $manifestRefreshed++ }
            $out.Add("[PLAN ] copy: unified/$tgtRel <= mobile/$upRel ($reason)")
            [void]$newEntries.Add($updatedEntry)
            continue
        }

        try {
            Copy-FileAtomic -Source $upPath -Destination $tgtPath -ExpectedHash $upHash
            $copied++
            if ($hashChanged) { $manifestRefreshed++ }
            $out.Add("[COPY ] unified/$tgtRel <= mobile/$upRel ($reason)")
            [void]$newEntries.Add($updatedEntry)
        } catch {
            $errors++
            $out.Add("[ERROR] copy failed for unified/$tgtRel : $($_.Exception.Message)")
            [void]$newEntries.Add($keepEntry)
        }
    }

    foreach ($ol in $out) { [void]$lines.Add($ol) }

    $manifestWritten = $false
    if ($manifestRefreshed -gt 0) {
        if ($DryRun) {
            $lines.Add("[PLAN ] manifest would be updated atomically: $manifestRefreshed entry(ies) refreshed with new upstreamSha256")
        } else {
            $doc = ConvertTo-ManifestObject -Entries $newEntries.ToArray()
            $json = ConvertTo-ManifestJson -Doc $doc
            Write-FileAtomic -Path $ManifestPath -Content $json
            $manifestWritten = $true
            $lines.Add("[MANIFEST] updated atomically: $manifestRefreshed entry(ies) refreshed with new upstreamSha256")
        }
    }

    $failed = (($conflicts -gt 0) -or ($errors -gt 0))
    $status = 'PASS'
    if ($failed) { $status = 'FAIL' }

    $lines.Add('')
    $lines.Add("Summary: copied=$copied up-to-date=$upToDate skipped-adapt=$skippedAdapt conflicts=$conflicts errors=$errors manifest-refreshed=$manifestRefreshed -> $status")

    return [pscustomobject]@{
        Lines           = $lines.ToArray()
        Errors          = $errors
        Conflicts       = $conflicts
        Failed          = $failed
        Copied          = $copied
        ManifestWritten = $manifestWritten
    }
}

# ---------------------------------------------------------------------------------------------------
# Mode: Generate (scan both trees and rebuild/refresh the manifest)
# ---------------------------------------------------------------------------------------------------

function Invoke-Generate {
    param([string]$MobileDir, [string]$UnifiedDir, [string]$ManifestPath, [switch]$DryRun)

    $lines = New-Object System.Collections.Generic.List[string]
    if ($DryRun) {
        $lines.Add('Mode: Generate (DRY RUN: manifest is not written)')
    } else {
        $lines.Add('Mode: Generate (scan mobile/shared/src + unified/*/src -> refresh manifest)')
    }
    $lines.Add("Mobile (upstream): $MobileDir")
    $lines.Add("Unified (target):  $UnifiedDir")
    $lines.Add("Manifest: $ManifestPath")

    if (-not (Test-Path -LiteralPath $MobileDir -PathType Container)) { throw "upstream dir not found: $MobileDir" }
    if (-not (Test-Path -LiteralPath $UnifiedDir -PathType Container)) { throw "unified dir not found: $UnifiedDir" }

    $existingByTarget = @{}
    if (Test-Path -LiteralPath $ManifestPath -PathType Leaf) {
        $old = Read-Manifest -Path $ManifestPath
        foreach ($e in @($old.Entries)) {
            $t = [string](Get-Field $e 'target')
            if (-not [string]::IsNullOrWhiteSpace($t)) {
                $existingByTarget[$t.Replace('\', '/')] = $e
            }
        }
    }

    $upstreamFiles = @(Get-UpstreamFiles -MobileDir $MobileDir)
    $upByKey = @{}
    foreach ($u in $upstreamFiles) {
        if ($upByKey.ContainsKey($u.Key)) { $lines.Add("[WARN ] duplicate upstream key $($u.Key)") }
        $upByKey[$u.Key] = $u
    }

    $candidates = @(Get-UnifiedCandidates -UnifiedDir $UnifiedDir)
    $sorted = @($candidates | Sort-Object -Property @{ Expression = { $_.Target.ToLowerInvariant() } })

    $entries = New-Object System.Collections.Generic.List[object]
    $newTargets = @{}
    $upHashCache = @{}
    $matchedKeys = @{}
    $newFiles = New-Object System.Collections.Generic.List[string]
    $byModule = @{}
    $countCopy = 0
    $countAdapt = 0

    foreach ($c in $sorted) {
        if (-not $upByKey.ContainsKey($c.Key)) {
            [void]$newFiles.Add($c.Target)
            continue
        }
        $u = $upByKey[$c.Key]
        $matchedKeys[$c.Key] = $true
        if (-not $upHashCache.ContainsKey($u.Upstream)) {
            $upHashCache[$u.Upstream] = Get-Sha256Hex -Path $u.FullName
        }
        $upHash = $upHashCache[$u.Upstream]
        $tgtHash = Get-Sha256Hex -Path $c.FullName
        $mode = 'adapt'
        if ($upHash -eq $tgtHash) { $mode = 'copy' }

        $note = $null
        if ($existingByTarget.ContainsKey($c.Target)) {
            $ex = $existingByTarget[$c.Target]
            $exMode = ''
            if ($null -ne (Get-Field $ex 'mode')) { $exMode = ([string](Get-Field $ex 'mode')).ToLowerInvariant() }
            $exNote = [string](Get-Field $ex 'note')
            if (($exMode -eq $mode) -and (-not [string]::IsNullOrWhiteSpace($exNote))) { $note = $exNote }
        }
        if ($null -eq $note) {
            if ($mode -eq 'copy') { $note = $script:DefaultCopyNote } else { $note = $script:DefaultAdaptNote }
        }

        $entry = New-NormalizedEntry -Upstream $u.Upstream -Target $c.Target -Mode $mode -UpstreamSha256 $upHash -Note $note
        [void]$entries.Add($entry)
        $newTargets[$c.Target] = $true
        if ($mode -eq 'copy') { $countCopy++ } else { $countAdapt++ }

        $modName = $c.Module
        if (-not $byModule.ContainsKey($modName)) { $byModule[$modName] = @{ copy = 0; adapt = 0 } }
        $mc = $byModule[$modName]
        $mc[$mode] = $mc[$mode] + 1
        $byModule[$modName] = $mc
    }

    $dropped = New-Object System.Collections.Generic.List[string]
    foreach ($key in @($existingByTarget.Keys)) {
        if (-not $newTargets.ContainsKey($key)) {
            $ex = $existingByTarget[$key]
            $exMode = ''
            if ($null -ne (Get-Field $ex 'mode')) { $exMode = [string](Get-Field $ex 'mode') }
            [void]$dropped.Add("$key (was mode=$exMode; target missing or no upstream match)")
        }
    }
    $dropped.Sort()

    $doc = ConvertTo-ManifestObject -Entries $entries.ToArray()
    $json = ConvertTo-ManifestJson -Doc $doc
    $changed = $true
    if (Test-Path -LiteralPath $ManifestPath -PathType Leaf) {
        $oldText = [System.IO.File]::ReadAllText($ManifestPath, [System.Text.Encoding]::UTF8)
        if ($oldText -ceq $json) { $changed = $false }
    }

    $maxList = 80
    $shown = 0
    foreach ($nf in $newFiles) {
        if ($shown -ge $maxList) { break }
        $lines.Add("[NEW  ] unified/$nf (no upstream counterpart; stays unlisted)")
        $shown++
    }
    if ($newFiles.Count -gt $shown) { $lines.Add("[NEW  ] ... and $($newFiles.Count - $shown) more new files (not listed)") }
    foreach ($d in $dropped) { $lines.Add("[DROP ] $d") }

    $unmatchedUpstream = $upstreamFiles.Count - $matchedKeys.Count
    $lines.Add('')
    $lines.Add("Upstream files scanned: $($upstreamFiles.Count) (matched: $($matchedKeys.Count), unmatched: $unmatchedUpstream)")
    $lines.Add("Manifest entries: $($entries.Count) (copy=$countCopy, adapt=$countAdapt)")
    $lines.Add("Target files without upstream counterpart (not listed): $($newFiles.Count)")
    $lines.Add("Dropped manifest entries: $($dropped.Count)")
    if ($byModule.Count -gt 0) {
        $lines.Add('By module:')
        foreach ($m in @($byModule.Keys | Sort-Object)) {
            $mc = $byModule[$m]
            $lines.Add("  $m : copy=$($mc['copy']) adapt=$($mc['adapt']) total=$($mc['copy'] + $mc['adapt'])")
        }
    }

    if ($DryRun) {
        $lines.Add("Dry run: manifest not written (entries=$($entries.Count), would-change=$changed)")
    } elseif ($changed) {
        Write-FileAtomic -Path $ManifestPath -Content $json
        $lines.Add("Manifest written: $ManifestPath")
    } else {
        $lines.Add("Manifest unchanged: $ManifestPath")
    }

    $lines.Add('')
    $lines.Add("Summary: entries=$($entries.Count) copy=$countCopy adapt=$countAdapt new=$($newFiles.Count) dropped=$($dropped.Count) -> PASS")

    return [pscustomobject]@{
        Lines    = $lines.ToArray()
        Errors   = 0
        Conflicts = 0
        Failed   = $false
    }
}

# ---------------------------------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------------------------------

try {
    $scriptDir = $PSScriptRoot
    if ([string]::IsNullOrWhiteSpace($scriptDir)) { throw 'cannot determine script directory (PSScriptRoot is empty)' }
    $cwd = (Get-Location).ProviderPath

    # Layout detection:
    #   flat (current main repo): <root>/tools/sync-mobile.ps1, project at <root>,
    #                             upstream at <root>/old/xmusic-mobile
    #   legacy (old fixture layout used by test-sync-mobile.ps1): <root>/unified/tools/sync-mobile.ps1,
    #                             upstream at <root>/mobile, target at <root>/unified
    $scriptParent = Split-Path -Parent $scriptDir
    $isFlatLayout = Test-Path -LiteralPath (Join-Path $scriptParent 'settings.gradle.kts') -PathType Leaf
    if ($isFlatLayout) {
        $defaultRepoRoot = $scriptParent
        $script:LayoutUpstreamRoot = 'old/xmusic-mobile'
        $script:LayoutTargetRoot = '.'
        $script:LayoutGeneratedBy = 'tools/sync-mobile.ps1'
        $mobileRelative = 'old\xmusic-mobile'
        $unifiedRelative = '.'
    } else {
        $defaultRepoRoot = Split-Path -Parent $scriptParent
        $script:LayoutUpstreamRoot = 'mobile'
        $script:LayoutTargetRoot = 'unified'
        $script:LayoutGeneratedBy = 'unified/tools/sync-mobile.ps1'
        $mobileRelative = 'mobile'
        $unifiedRelative = 'unified'
    }

    if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
        $resolvedRepoRoot = [System.IO.Path]::GetFullPath($defaultRepoRoot)
    } else {
        $resolvedRepoRoot = [System.IO.Path]::GetFullPath([System.IO.Path]::Combine($cwd, $RepoRoot))
    }

    if ([string]::IsNullOrWhiteSpace($ManifestPath)) {
        $resolvedManifest = [System.IO.Path]::GetFullPath((Join-Path $scriptDir 'upstream-manifest.json'))
    } else {
        $resolvedManifest = [System.IO.Path]::GetFullPath([System.IO.Path]::Combine($cwd, $ManifestPath))
    }

    $mobileDir = [System.IO.Path]::GetFullPath((Join-Path $resolvedRepoRoot $mobileRelative))
    $unifiedDir = [System.IO.Path]::GetFullPath((Join-Path $resolvedRepoRoot $unifiedRelative))

    Assert-SafeManifestPath -ManifestPath $resolvedManifest -RepoRoot $resolvedRepoRoot -MobileDir $mobileDir

    $isDryRun = $false
    if ($WhatIf) { $isDryRun = $true }
    if ($DryRun) { $isDryRun = $true }

    $result = $null
    if ($Mode -eq 'Check') {
        $result = Invoke-Check -MobileDir $mobileDir -UnifiedDir $unifiedDir -ManifestPath $resolvedManifest -UnlistedAsWarning:$UnlistedAsWarning
    } elseif ($Mode -eq 'Apply') {
        $result = Invoke-Apply -MobileDir $mobileDir -UnifiedDir $unifiedDir -ManifestPath $resolvedManifest -DryRun:$isDryRun
    } else {
        $result = Invoke-Generate -MobileDir $mobileDir -UnifiedDir $unifiedDir -ManifestPath $resolvedManifest -DryRun:$isDryRun
    }

    foreach ($line in @($result.Lines)) { Write-Output $line }
    if ($result.Failed) { exit 1 }
    exit 0
} catch {
    Write-Output ("[FATAL] " + $_.Exception.Message)
    exit 1
}
