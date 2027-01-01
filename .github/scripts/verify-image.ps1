param(
    [Parameter(Mandatory = $true)][string]$ImageDir,
    [string]$ManifestPath = ""
)

# Standalone Wave 5a release layout validator (fail-closed).
# Verifies an extracted xMusic Windows install/portable image:
#   - xMusic.exe, runtime/bin/javaw.exe, versions/<ver>/app/jvmArgs.txt, current.json, manifest.json,
#     xmusic-install.json ownership marker;
#   - no symlink/reparse point anywhere, canonical ancestors checked, no duplicate case-insensitive paths;
#   - current.json strict schema/types/bounds and no stale staging directories;
#   - jvmArgs.txt bounded read, size, relative classpath/native paths, jars and native artifacts exist;
#   - manifest strict non-null object/types/bounds, exact archive/app inventory equality and SHA-256 hashes,
#     optional per-version version-manifest.json validation, and deterministic runtime tree hash.
# Exits 0 when valid, 1 with a list of problems otherwise.

$ErrorActionPreference = "Stop"
$script:Problems = New-Object System.Collections.Generic.List[string]
$script:MaxFiles = 50000
$script:MaxJsonBytes = 16 * 1024 * 1024

function Add-Problem([string]$Message) {
    $script:Problems.Add($Message) | Out-Null
}

function Get-FileSha256Hex([string]$Path) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $stream = [System.IO.File]::OpenRead($Path)
        try { $hash = $sha.ComputeHash($stream) } finally { $stream.Dispose() }
    } finally {
        $sha.Dispose()
    }
    return ([System.BitConverter]::ToString($hash)).Replace("-", "").ToLowerInvariant()
}

function Get-StringSha256Hex([string]$Text) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($Text)
        $hash = $sha.ComputeHash($bytes)
    } finally {
        $sha.Dispose()
    }
    return ([System.BitConverter]::ToString($hash)).Replace("-", "").ToLowerInvariant()
}

function Get-DirectoryTreeSha256([string]$Root, [string[]]$RelativeFiles) {
    [string[]]$sorted = @($RelativeFiles)
    [System.Array]::Sort($sorted, [System.StringComparer]::Ordinal)
    $builder = New-Object System.Text.StringBuilder
    foreach ($rel in $sorted) {
        $full = Join-Path $Root ($rel -replace '/', [System.IO.Path]::DirectorySeparatorChar)
        $line = (Get-FileSha256Hex $full) + "  " + $rel + "`n"
        [void]$builder.Append($line)
    }
    return Get-StringSha256Hex $builder.ToString()
}

function Test-IsReparse([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return $false }
    try {
        $attrs = [System.IO.File]::GetAttributes($Path)
    } catch {
        Add-Problem "cannot inspect attributes for ${Path}: $($_.Exception.Message)"
        return $true
    }
    if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) { return $true }
    try {
        $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
    } catch {
        Add-Problem "cannot inspect item ${Path}: $($_.Exception.Message)"
        return $true
    }
    if ($null -ne $item.LinkType -and $item.LinkType.ToString() -ne "") { return $true }
    return $false
}

function Test-CanonicalAncestors([string]$Path, [string]$Label) {
    $full = [System.IO.Path]::GetFullPath($Path)
    $cur = $full
    while (-not [string]::IsNullOrEmpty($cur)) {
        if (Test-Path -LiteralPath $cur) {
            $attrs = $null
            try {
                $attrs = [System.IO.File]::GetAttributes($cur)
            } catch {
                Add-Problem "cannot inspect $Label ancestor ${cur}: $($_.Exception.Message)"
                return
            }
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                Add-Problem "$Label path contains a link/reparse point ancestor: $cur"
                return
            }
            if (Test-IsReparse $cur) {
                if ($script:Problems.Count -eq 0 -or $script:Problems[$script:Problems.Count - 1] -notmatch [regex]::Escape($cur)) {
                    Add-Problem "$Label path contains a link/reparse point ancestor: $cur"
                }
                return
            }
        }
        $parent = [System.IO.Path]::GetDirectoryName($cur)
        if ([string]::IsNullOrEmpty($parent) -or $parent -eq $cur) { break }
        $cur = $parent
    }
}

function Test-PlainFile([string]$Path, [string]$Label) {
    if (-not [System.IO.File]::Exists($Path)) {
        Add-Problem "$Label is missing: $Path"
        return $false
    }
    if (Test-IsReparse $Path) {
        Add-Problem "$Label is a symlink/reparse point: $Path"
        return $false
    }
    try {
        $attrs = [System.IO.File]::GetAttributes($Path)
    } catch {
        Add-Problem "$Label attributes unavailable: $Path ($($_.Exception.Message))"
        return $false
    }
    if (($attrs -band [System.IO.FileAttributes]::Directory) -ne 0) {
        Add-Problem "$Label is a directory, expected a file: $Path"
        return $false
    }
    return $true
}

function Test-PlainDirectory([string]$Path, [string]$Label) {
    if (-not [System.IO.Directory]::Exists($Path)) {
        Add-Problem "$Label is missing: $Path"
        return $false
    }
    if (Test-IsReparse $Path) {
        Add-Problem "$Label is a symlink/reparse point: $Path"
        return $false
    }
    try {
        $attrs = [System.IO.File]::GetAttributes($Path)
    } catch {
        Add-Problem "$Label attributes unavailable: $Path ($($_.Exception.Message))"
        return $false
    }
    if (($attrs -band [System.IO.FileAttributes]::Directory) -eq 0) {
        Add-Problem "$Label is not a directory: $Path"
        return $false
    }
    return $true
}

function Read-BoundedText([string]$Path, [string]$Label, [long]$MaxBytes) {
    if (-not (Test-PlainFile $Path $Label)) { return $null }
    try {
        $info = [System.IO.FileInfo]::new($Path)
        if ($info.Length -le 0 -or $info.Length -gt $MaxBytes) {
            Add-Problem "$Label must be 1..$MaxBytes bytes (got $($info.Length))"
            return $null
        }
        return [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    } catch {
        Add-Problem "$Label cannot be read: $Path ($($_.Exception.Message))"
        return $null
    }
}

function Read-JsonFile([string]$Path, [string]$Label, [long]$MaxBytes) {
    $text = Read-BoundedText $Path $Label $MaxBytes
    if ($null -eq $text) { return $null }
    try {
        $parsed = $text | ConvertFrom-Json
    } catch {
        Add-Problem "$Label is not valid JSON: $($_.Exception.Message)"
        return $null
    }
    if ($null -eq $parsed -or -not ($parsed -is [System.Management.Automation.PSCustomObject])) {
        Add-Problem "$Label must be a non-null JSON object"
        return $null
    }
    return $parsed
}

function Test-JsonString($Value) { return ($Value -is [string]) }
function Test-JsonBool($Value) { return ($Value -is [bool]) }
function Test-JsonInteger($Value, [long]$Min, [long]$Max) {
    if ($null -eq $Value -or $Value -is [bool] -or $Value -is [string]) { return $false }
    if (-not (($Value -is [int]) -or ($Value -is [long]))) { return $false }
    $number = [long]$Value
    return ($number -ge $Min -and $number -le $Max)
}
function Test-JsonNumber($Value, [double]$Min, [double]$Max) {
    if ($null -eq $Value -or $Value -is [bool] -or $Value -is [string]) { return $false }
    if (-not (($Value -is [int]) -or ($Value -is [long]) -or ($Value -is [double]) -or ($Value -is [decimal]))) {
        return $false
    }
    $number = [double]$Value
    if ([double]::IsNaN($number) -or [double]::IsInfinity($number)) { return $false }
    return ($number -ge $Min -and $number -le $Max)
}

function Test-SafeVersionName([string]$Name) {
    if (-not ($Name -is [string]) -or $Name.Length -lt 1 -or $Name.Length -gt 96) { return $false }
    if ($Name -notmatch '^[A-Za-z0-9][A-Za-z0-9._+-]{0,95}$') { return $false }
    if ($Name.EndsWith(".")) { return $false }
    if ($Name.ToLowerInvariant().EndsWith(".tmp")) { return $false }
    $base = ($Name.Split(".")[0]).ToUpperInvariant()
    if (@("CON", "PRN", "AUX", "NUL") -contains $base) { return $false }
    if ($base -match '^(COM|LPT)[1-9]$') { return $false }
    return $true
}

function Test-SafeRelativePath([string]$Value) {
    if (-not ($Value -is [string]) -or [string]::IsNullOrEmpty($Value) -or $Value.Length -gt 512) { return $false }
    if ($Value.StartsWith("/") -or $Value.StartsWith("\")) { return $false }
    if ($Value -match '^[A-Za-z]:') { return $false }
    if ($Value -match '[\x00-\x1f:]') { return $false }
    if ($Value.Contains('"')) { return $false }
    $segments = $Value -split '[\\/]'
    foreach ($segment in $segments) {
        if ($segment -eq "" -or $segment -eq "..") { return $false }
    }
    return $true
}

function Test-SafeArchivePath([string]$Value) {
    if (-not ($Value -is [string]) -or [string]::IsNullOrEmpty($Value) -or $Value.Length -gt 512) { return $false }
    if ($Value -match '\\') { return $false }
    if ($Value.StartsWith("/")) { return $false }
    if ($Value -notmatch '^[A-Za-z0-9._+/\- ]+$') { return $false }
    $segments = $Value -split '/'
    foreach ($segment in $segments) {
        if ($segment -eq "" -or $segment -eq "." -or $segment -eq "..") { return $false }
    }
    return $true
}

function ConvertTo-RelativeForward([string]$Root, [string]$FullPath) {
    $prefix = $Root.TrimEnd('\', '/') + [System.IO.Path]::DirectorySeparatorChar
    if (-not $FullPath.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) { return $null }
    return $FullPath.Substring($prefix.Length).Replace('\', '/')
}

function Resolve-UnderRoot([string]$Root, [string]$Relative) {
    $platform = $Relative.Replace('/', [System.IO.Path]::DirectorySeparatorChar)
    $full = [System.IO.Path]::GetFullPath((Join-Path $Root $platform))
    $rel = ConvertTo-RelativeForward $Root $full
    if ($null -eq $rel -or $rel -eq "") { return $null }
    return $full
}

function Get-PlainTreeFiles([string]$Root) {
    # Walks only plain directories/files; reports links/reparse points and does not follow them; bounded count.
    $result = New-Object System.Collections.Generic.List[string]
    $stack = New-Object System.Collections.Generic.Stack[string]
    $stack.Push($Root)
    $count = 0
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        $children = @(Get-ChildItem -LiteralPath $dir -Force -ErrorAction Stop)
        foreach ($child in $children) {
            $count++
            if ($count -gt $script:MaxFiles) { throw "image tree exceeds $($script:MaxFiles) entries" }
            if (Test-IsReparse $child.FullName) {
                Add-Problem ("symlink/reparse point is not allowed: " + $child.FullName)
                continue
            }
            if ($child.PSIsContainer) {
                $stack.Push($child.FullName)
            } else {
                $rel = ConvertTo-RelativeForward $Root $child.FullName
                if ($null -eq $rel) {
                    Add-Problem ("entry escapes image root: " + $child.FullName)
                } else {
                    $result.Add($rel) | Out-Null
                }
            }
        }
    }
    return $result
}

function Test-ManifestFileEntry($Entry, [string]$Label) {
    if ($null -eq $Entry -or -not ($Entry -is [System.Management.Automation.PSCustomObject])) {
        Add-Problem "$Label entry must be a JSON object"
        return $false
    }
    $allowed = @("path", "sha256", "size")
    foreach ($prop in @($Entry.PSObject.Properties.Name)) {
        if ($allowed -notcontains $prop) { Add-Problem "$Label has unexpected property: $prop" }
    }
    $ok = $true
    if (-not (Test-JsonString $Entry.path) -or -not (Test-SafeArchivePath $Entry.path)) {
        Add-Problem "$Label path is missing or unsafe"
        $ok = $false
    }
    if (-not (Test-JsonString $Entry.sha256) -or $Entry.sha256 -notmatch '^[0-9a-f]{64}$') {
        Add-Problem "$Label sha256 is missing or malformed"
        $ok = $false
    }
    if (-not (Test-JsonInteger $Entry.size 0 1073741824)) {
        Add-Problem "$Label size is missing or out of range"
        $ok = $false
    }
    return $ok
}

if (-not (Test-Path -LiteralPath $ImageDir -PathType Container)) {
    Write-Host "verify-image: image directory not found: $ImageDir"
    exit 2
}
$root = [System.IO.Path]::GetFullPath($ImageDir).TrimEnd('\', '/')
Test-CanonicalAncestors $root "image root"
Test-PlainDirectory $root "image root"

# ---- Layout presence ----
$launcher = Join-Path $root "xMusic.exe"
if (Test-PlainFile $launcher "xMusic.exe") {
    if ([System.IO.FileInfo]::new($launcher).Length -le 0) { Add-Problem "xMusic.exe is empty" }
}
$javaw = Join-Path $root "runtime/bin/javaw.exe"
if (Test-PlainFile $javaw "runtime/bin/javaw.exe") {
    if ([System.IO.FileInfo]::new($javaw).Length -le 0) { Add-Problem "runtime/bin/javaw.exe is empty" }
}
Test-PlainDirectory (Join-Path $root "runtime") "runtime/"
Test-PlainDirectory (Join-Path $root "runtime/bin") "runtime/bin/"
Test-PlainDirectory (Join-Path $root "versions") "versions/"
$markerPath = Join-Path $root "xmusic-install.json"
$markerText = Read-BoundedText $markerPath "xmusic-install.json" 4096
$expectedMarker = '{"schemaVersion":1,"product":"xMusic","marker":"xmusic-install-v1"}' + "`n"
if ($null -ne $markerText -and $markerText -ne $expectedMarker) {
    Add-Problem "xmusic-install.json ownership marker content is invalid"
}

$currentPath = Join-Path $root "current.json"
if (Test-PlainFile $currentPath "current.json") {
    $currentSize = [System.IO.FileInfo]::new($currentPath).Length
    if ($currentSize -le 0 -or $currentSize -gt (64 * 1024)) {
        Add-Problem "current.json must be 1..65536 bytes (got $currentSize)"
    }
}
if (Test-Path -LiteralPath (Join-Path $root "current.json.tmp")) {
    Add-Problem "stale current.json.tmp must not exist in a verified image"
}

# Walk plain tree; reject links/reparse points and case-insensitive duplicates.
$treeFiles = @()
try {
    $treeFiles = @(Get-PlainTreeFiles $root)
} catch {
    Add-Problem "cannot enumerate image tree: $($_.Exception.Message)"
}
$seenLower = New-Object System.Collections.Generic.HashSet[string]
foreach ($rel in $treeFiles) {
    if (-not $seenLower.Add($rel.ToLowerInvariant())) {
        Add-Problem "duplicate case-insensitive path: $rel"
    }
}

# ---- current.json validation (strict types/non-null object) ----
$selectedVersion = $null
if ([System.IO.File]::Exists($currentPath)) {
    $current = Read-JsonFile $currentPath "current.json" (64 * 1024)
    if ($null -ne $current) {
        $nameSet = @($current.PSObject.Properties.Name)
        if ($nameSet -notcontains "version") {
            Add-Problem "current.json.version is required"
        } else {
            $v = $current.version
            if (-not (Test-JsonString $v) -or -not (Test-SafeVersionName $v)) {
                Add-Problem "current.json.version is not a safe version name"
            } else {
                $selectedVersion = $v
            }
        }
        foreach ($field in @("previous", "rolledBackFrom")) {
            if ($nameSet -contains $field) {
                $value = $current.$field
                if ($null -ne $value) {
                    if (-not (Test-JsonString $value)) {
                        Add-Problem "current.json.$field must be a string or null"
                    } elseif ($value.Length -gt 0 -and -not (Test-SafeVersionName $value)) {
                        Add-Problem "current.json.$field is not a safe version name"
                    }
                }
            }
        }
        if ($nameSet -contains "pending") {
            if (-not (Test-JsonBool $current.pending)) { Add-Problem "current.json.pending must be a boolean" }
        }
        if ($nameSet -contains "tries") {
            if (-not (Test-JsonInteger $current.tries 0 1000)) {
                Add-Problem "current.json.tries must be an integer in 0..1000"
            }
        }
        if ($nameSet -contains "started_at") {
            if (-not (Test-JsonNumber $current.started_at 0.0 9007199254740991.0)) {
                Add-Problem "current.json.started_at is out of range or wrong type"
            }
        }
    }
}

if ($null -ne $selectedVersion) {
    $appDir = Join-Path $root ("versions/" + $selectedVersion + "/app")
    [void](Test-PlainDirectory $appDir "versions/$selectedVersion/app")
    $versionsDir = Join-Path $root "versions"
    if ([System.IO.Directory]::Exists($versionsDir)) {
        foreach ($entry in @(Get-ChildItem -LiteralPath $versionsDir -Force -ErrorAction SilentlyContinue)) {
            if ($entry.PSIsContainer -and ($entry.Name.StartsWith(".") -or $entry.Name.ToLowerInvariant().EndsWith(".tmp"))) {
                Add-Problem "stale staging directory under versions/: $($entry.Name)"
            }
        }
    }
}

# ---- app jvmArgs.txt validation ----
$appRelative = $null
if ($null -ne $selectedVersion) { $appRelative = "versions/$selectedVersion/app" }
if ($null -ne $appRelative) {
    $appDir = Join-Path $root ($appRelative -replace '/', [System.IO.Path]::DirectorySeparatorChar)
    $argFile = Join-Path $appDir "jvmArgs.txt"
    $argText = $null
    if (Test-PlainFile $argFile "$appRelative/jvmArgs.txt") {
        $argText = Read-BoundedText $argFile "$appRelative/jvmArgs.txt" (256 * 1024)
    }
    if ($null -ne $argText) {
        if ([string]::IsNullOrWhiteSpace($argText)) {
            Add-Problem "jvmArgs.txt is empty"
        } else {
            $lines = $argText -split "`r?`n"
            $classpathEntries = $null
            $releaseFlagSeen = $false
            $index = 0
            while ($index -lt $lines.Count) {
                $trimmed = $lines[$index].Trim()
                if ($trimmed -eq "") { $index++; continue }
                $unquoted = $trimmed
                if ($unquoted.Length -ge 2 -and $unquoted.StartsWith('"') -and $unquoted.EndsWith('"')) {
                    $unquoted = $unquoted.Substring(1, $unquoted.Length - 2)
                }
                if ($unquoted -eq "-cp" -or $unquoted -eq "-classpath") {
                    if ($index + 1 -ge $lines.Count) {
                        Add-Problem "jvmArgs.txt -cp has no value"
                    } else {
                        $value = $lines[$index + 1].Trim()
                        if ($value.Length -ge 2 -and $value.StartsWith('"') -and $value.EndsWith('"')) {
                            $value = $value.Substring(1, $value.Length - 2)
                        }
                        $classpathEntries = @($value -split ';')
                    }
                    $index += 2
                    continue
                }
                if ($unquoted -eq "-Dxmusic.release=1") { $releaseFlagSeen = $true }
                foreach ($property in @("-Dxmusic.xcore.dir=", "-Dxmusic.smtc.dir=", "-Dxmusic.focus.worker.dir=", "-Dxmusic.rtc.worker.dir=", "-Dxmusic.video.dir=", "-Djava.library.path=", "-Dcompose.application.resources.dir=")) {
                    if ($unquoted.StartsWith($property)) {
                        $value = $unquoted.Substring($property.Length)
                        if (-not (Test-SafeRelativePath $value)) {
                            Add-Problem "jvmArgs.txt $property must be a safe relative path (got '$value')"
                        }
                    }
                }
                $index++
            }
            if (-not $releaseFlagSeen) {
                Add-Problem "jvmArgs.txt is missing the release defaults flag -Dxmusic.release=1"
            }
            if ($null -eq $classpathEntries -or $classpathEntries.Count -eq 0) {
                Add-Problem "jvmArgs.txt has no -cp/-classpath option"
            } else {
                foreach ($entry in $classpathEntries) {
                    if (-not (Test-SafeRelativePath $entry)) {
                        Add-Problem "jvmArgs.txt classpath entry is not a safe relative path: '$entry'"
                        continue
                    }
                    if (-not $entry.StartsWith("lib/")) {
                        Add-Problem "jvmArgs.txt classpath entry must live under lib/: '$entry'"
                        continue
                    }
                    $jarPath = Join-Path $appDir ($entry -replace '/', [System.IO.Path]::DirectorySeparatorChar)
                    [void](Test-PlainFile $jarPath "classpath jar $entry")
                }
            }
            $normArgText = $argText.Replace('\', '/')
            if ($normArgText -match '(?i)(^|[\s"=;])[A-Za-z]:[\\/]') {
                Add-Problem "jvmArgs.txt contains an absolute drive path"
            }
            if ($normArgText -match 'native/xcore|native/win_smtc|native/win_focus_worker|native/win_rtc|native/win_video') {
                Add-Problem "jvmArgs.txt leaks repository native paths"
            }
        }
    }
    foreach ($dll in @("xcore.dll", "win_smtc.dll", "xmusic-focus-worker.exe", "xmusic-rtc-worker.exe", "xmusic-video-worker.exe")) {
        $dllPath = Join-Path $appDir $dll
        if (Test-Path -LiteralPath $dllPath) {
            [void](Test-PlainFile $dllPath "$appRelative/$dll")
        }
    }
    if ($null -ne $argText -and $argText -match '-Dxmusic\.xcore\.dir=' -and -not [System.IO.File]::Exists((Join-Path $appDir "xcore.dll"))) {
        Add-Problem "jvmArgs.txt references xcore dir but xcore.dll is missing"
    }
    if ($null -ne $argText -and $argText -match '-Dxmusic\.smtc\.dir=' -and -not [System.IO.File]::Exists((Join-Path $appDir "win_smtc.dll"))) {
        Add-Problem "jvmArgs.txt references smtc dir but win_smtc.dll is missing"
    }
    if ($null -ne $argText -and $argText -match '-Dxmusic\.focus\.worker\.dir=' -and -not [System.IO.File]::Exists((Join-Path $appDir "xmusic-focus-worker.exe"))) {
        Add-Problem "jvmArgs.txt references focus worker dir but xmusic-focus-worker.exe is missing"
    }
    if ($null -ne $argText -and $argText -match '-Dxmusic\.rtc\.worker\.dir=' -and -not [System.IO.File]::Exists((Join-Path $appDir "xmusic-rtc-worker.exe"))) {
        Add-Problem "jvmArgs.txt references rtc worker dir but xmusic-rtc-worker.exe is missing"
    }
    if ($null -ne $argText -and $argText -match '-Dxmusic\.video\.dir=' -and -not [System.IO.File]::Exists((Join-Path $appDir "xmusic-video-worker.exe"))) {
        Add-Problem "jvmArgs.txt references video dir but xmusic-video-worker.exe is missing"
    }
    # Optional per-version manifest (shipped by build-release): strict types and exact app inventory/hashes.
    $versionManifestPath = Join-Path $root ("versions/" + $selectedVersion + "/version-manifest.json")
    if (Test-Path -LiteralPath $versionManifestPath) {
        if (Test-PlainFile $versionManifestPath "versions/$selectedVersion/version-manifest.json") {
            $vm = Read-JsonFile $versionManifestPath "version-manifest.json" $script:MaxJsonBytes
            if ($null -ne $vm) {
                if (-not (Test-JsonInteger $vm.schemaVersion 1 1)) { Add-Problem "version-manifest.schemaVersion must be integer 1" }
                if (-not (Test-JsonString $vm.version) -or $vm.version -ne $selectedVersion) {
                    Add-Problem "version-manifest.version does not match selected version"
                }
                if ($null -eq $vm.files -or -not ($vm.files -is [array]) -or @($vm.files).Count -lt 1) {
                    Add-Problem "version-manifest.files must be a non-empty array"
                } else {
                    $vmSeen = New-Object System.Collections.Generic.HashSet[string]
                    $vmSeenLower = New-Object System.Collections.Generic.HashSet[string]
                    $vmPrefix = "versions/" + $selectedVersion + "/app/"
                    foreach ($vmEntry in @($vm.files)) {
                        if (-not (Test-ManifestFileEntry $vmEntry "version-manifest.files")) { continue }
                        $vmRel = $vmEntry.path
                        if (-not ($vmRel -is [string]) -or $vmRel.Contains('/') -or $vmRel.StartsWith('/') -or $vmRel -match '\\' -or $vmRel.Contains('..')) {
                            # Relative app paths such as lib/a.jar legitimately contain '/', so only reject traversal/absolute forms.
                            if (-not (Test-SafeRelativePath $vmRel)) {
                                Add-Problem "version-manifest.files path is unsafe: '$vmRel'"
                                continue
                            }
                        }
                        if (-not (Test-SafeRelativePath $vmRel)) {
                            Add-Problem "version-manifest.files path is unsafe: '$vmRel'"
                            continue
                        }
                        if (-not $vmSeen.Add($vmRel)) { Add-Problem "duplicate version-manifest.files path: $vmRel" }
                        if (-not $vmSeenLower.Add($vmRel.ToLowerInvariant())) {
                            Add-Problem "duplicate case-insensitive version-manifest.files path: $vmRel"
                        }
                        $vmFull = Resolve-UnderRoot $appDir $vmRel
                        if ($null -eq $vmFull) {
                            Add-Problem "version-manifest.files path escapes app directory: $vmRel"
                            continue
                        }
                        if (Test-PlainFile $vmFull ("version manifest file " + $vmRel)) {
                            if ((Get-FileSha256Hex $vmFull) -ne $vmEntry.sha256) {
                                Add-Problem "version-manifest hash mismatch for $vmRel"
                            }
                            if ([long]([System.IO.FileInfo]::new($vmFull).Length) -ne [long]$vmEntry.size) {
                                Add-Problem "version-manifest size mismatch for $vmRel"
                            }
                        }
                        [void]$vmPrefix
                    }
                    $actualAppRel = @($treeFiles | Where-Object { $_.StartsWith($vmPrefix) } | ForEach-Object { $_.Substring($vmPrefix.Length) })
                    if ($actualAppRel.Count -ne $vmSeen.Count) {
                        Add-Problem "version-manifest.files does not exactly match files under $vmPrefix"
                    }
                    foreach ($actualRel in $actualAppRel) {
                        if (-not $vmSeen.Contains($actualRel)) {
                            Add-Problem "app file is missing from version-manifest.files: $actualRel"
                        }
                    }
                }
            }
        }
    }
}

# ---- manifest validation (strict non-null objects/types/bounds/exact inventory) ----
if ([string]::IsNullOrEmpty($ManifestPath)) {
    $ManifestPath = Join-Path $root "manifest.json"
} else {
    $ManifestPath = [System.IO.Path]::GetFullPath($ManifestPath)
}
Test-CanonicalAncestors $ManifestPath "manifest"
if (Test-PlainFile $ManifestPath "manifest.json") {
    $manifest = Read-JsonFile $ManifestPath "manifest.json" $script:MaxJsonBytes
    if ($null -ne $manifest) {
        $mf = $manifest
        $allowedTop = @("schemaVersion", "kind", "version", "minLauncherVersion", "runtime", "app", "launcher", "uninstaller", "icon", "files")
        foreach ($prop in @($mf.PSObject.Properties.Name)) {
            if ($allowedTop -notcontains $prop) { Add-Problem "manifest has unexpected property: $prop" }
        }
        if (-not (Test-JsonInteger $mf.schemaVersion 1 1)) { Add-Problem "manifest.schemaVersion must be integer 1" }
        if (-not (Test-JsonString $mf.kind) -or $mf.kind -ne "full") { Add-Problem "manifest.kind must be 'full'" }
        if (-not (Test-JsonString $mf.version) -or -not (Test-SafeVersionName $mf.version)) {
            Add-Problem "manifest.version is not a safe version name"
        } elseif ($null -ne $selectedVersion -and $mf.version -ne $selectedVersion) {
            Add-Problem "manifest.version ($($mf.version)) does not match current.json.version ($selectedVersion)"
        }
        if ($null -eq $mf.runtime -or -not ($mf.runtime -is [System.Management.Automation.PSCustomObject])) {
            Add-Problem "manifest.runtime must be a non-null object"
        } else {
            $rt = $mf.runtime
            foreach ($prop in @($rt.PSObject.Properties.Name)) {
                if (@("path", "entrypoint", "jreVersion", "sha256") -notcontains $prop) { Add-Problem "manifest.runtime has unexpected property: $prop" }
            }
            if (-not (Test-JsonString $rt.path) -or $rt.path -ne "runtime") { Add-Problem "manifest.runtime.path must be runtime" }
            if (-not (Test-JsonString $rt.entrypoint) -or $rt.entrypoint -ne "runtime/bin/javaw.exe") {
                Add-Problem "manifest.runtime.entrypoint must be runtime/bin/javaw.exe"
            }
            if (-not (Test-JsonString $rt.sha256) -or $rt.sha256 -notmatch '^[0-9a-f]{64}$') {
                Add-Problem "manifest.runtime.sha256 is missing or malformed"
            }
            if ($null -ne $rt.jreVersion) {
                if (-not (Test-JsonString $rt.jreVersion) -or $rt.jreVersion.Length -lt 1 -or $rt.jreVersion.Length -gt 64) {
                    Add-Problem "manifest.runtime.jreVersion must be a 1..64 char string"
                }
            }
        }
        if ($null -eq $mf.app -or -not ($mf.app -is [System.Management.Automation.PSCustomObject])) {
            Add-Problem "manifest.app must be a non-null object"
        } else {
            $app = $mf.app
            foreach ($prop in @($app.PSObject.Properties.Name)) {
                if (@("path", "argFile", "files") -notcontains $prop) { Add-Problem "manifest.app has unexpected property: $prop" }
            }
            if (-not (Test-JsonString $app.path) -or -not (Test-JsonString $app.argFile)) {
                Add-Problem "manifest.app path/argFile must be strings"
            } elseif ($null -ne $mf.version -and (Test-JsonString $mf.version)) {
                if ($app.path -ne ("versions/" + $mf.version + "/app")) { Add-Problem "manifest.app.path does not match version" }
                if ($app.argFile -ne ("versions/" + $mf.version + "/app/jvmArgs.txt")) { Add-Problem "manifest.app.argFile does not match version" }
            }
            if ($null -eq $app.files -or -not ($app.files -is [array])) {
                Add-Problem "manifest.app.files is required and must be an array"
            } elseif (@($app.files).Count -lt 1) {
                Add-Problem "manifest.app.files must not be empty"
            }
        }
        if ($null -eq $mf.launcher -or -not ($mf.launcher -is [System.Management.Automation.PSCustomObject])) {
            Add-Problem "manifest.launcher must be a non-null object"
        } else {
            $launcherObj = $mf.launcher
            foreach ($prop in @($launcherObj.PSObject.Properties.Name)) {
                if (@("path", "sha256", "size") -notcontains $prop) { Add-Problem "manifest.launcher has unexpected property: $prop" }
            }
            if (-not (Test-JsonString $launcherObj.path) -or $launcherObj.path -ne "xMusic.exe") {
                Add-Problem "manifest.launcher.path must be xMusic.exe"
            }
            if (-not (Test-JsonString $launcherObj.sha256) -or $launcherObj.sha256 -notmatch '^[0-9a-f]{64}$') {
                Add-Problem "manifest.launcher.sha256 is malformed"
            }
            if (-not (Test-JsonInteger $launcherObj.size 0 1073741824)) { Add-Problem "manifest.launcher.size is malformed" }
            if (Test-JsonString $launcherObj.sha256) {
                $actualLauncherHash = Get-FileSha256Hex (Join-Path $root "xMusic.exe")
                $actualLauncherSize = [System.IO.FileInfo]::new((Join-Path $root "xMusic.exe")).Length
                if ($launcherObj.sha256 -ne $actualLauncherHash) { Add-Problem "manifest.launcher (xMusic.exe) SHA-256 mismatch" }
                if ((Test-JsonInteger $launcherObj.size 0 1073741824) -and [long]$launcherObj.size -ne $actualLauncherSize) {
                    Add-Problem "manifest.launcher (xMusic.exe) size mismatch"
                }
            }
        }
        foreach ($optional in @("icon", "uninstaller")) {
            $opt = $mf.$optional
            if ($null -ne $opt) {
                if (-not ($opt -is [System.Management.Automation.PSCustomObject])) {
                    Add-Problem "manifest.$optional must be a non-null object"
                } else {
                    $expectedPath = if ($optional -eq "icon") { "xmusic.ico" } else { "Uninstall xMusic.exe" }
                    if (-not (Test-JsonString $opt.path) -or $opt.path -ne $expectedPath) {
                        Add-Problem "manifest.$optional.path must be $expectedPath"
                    }
                    if (-not (Test-JsonString $opt.sha256) -or $opt.sha256 -notmatch '^[0-9a-f]{64}$') {
                        Add-Problem "manifest.$optional.sha256 is malformed"
                    }
                    if (-not (Test-JsonInteger $opt.size 0 1073741824)) { Add-Problem "manifest.$optional.size is malformed" }
                    $optPath = Join-Path $root $expectedPath
                    if (Test-PlainFile $optPath ("manifest.$optional ($expectedPath)")) {
                        if ((Test-JsonString $opt.sha256) -and $opt.sha256 -ne (Get-FileSha256Hex $optPath)) {
                            Add-Problem "manifest.$optional ($expectedPath) SHA-256 mismatch"
                        }
                        if ((Test-JsonInteger $opt.size 0 1073741824) -and [long]$opt.size -ne [System.IO.FileInfo]::new($optPath).Length) {
                            Add-Problem "manifest.$optional ($expectedPath) size mismatch"
                        }
                    }
                }
            }
        }

        $listed = New-Object System.Collections.Generic.HashSet[string]
        $listedLower = New-Object System.Collections.Generic.HashSet[string]
        $listedByPath = @{}
        if ($null -eq $mf.files -or -not ($mf.files -is [array])) {
            Add-Problem "manifest.files is required and must be an array"
        } elseif (@($mf.files).Count -lt 1) {
            Add-Problem "manifest.files must not be empty"
        } else {
            foreach ($entry in @($mf.files)) {
                if (-not (Test-ManifestFileEntry $entry "manifest.files")) { continue }
                $relPath = $entry.path
                if ($relPath -eq "manifest.json") { Add-Problem "manifest.files must not list manifest.json itself"; continue }
                if (-not $listed.Add($relPath)) { Add-Problem "duplicate manifest.files path: $relPath" }
                if (-not $listedLower.Add($relPath.ToLowerInvariant())) {
                    Add-Problem "duplicate case-insensitive manifest.files path: $relPath"
                }
                $listedByPath[$relPath] = $entry
                $full = Resolve-UnderRoot $root $relPath
                if ($null -eq $full) {
                    Add-Problem "manifest.files path escapes image root: $relPath"
                    continue
                }
                if (Test-PlainFile $full ("manifest file " + $relPath)) {
                    $actualSize = [System.IO.FileInfo]::new($full).Length
                    if ([long]$entry.size -ne $actualSize) {
                        Add-Problem "manifest file size mismatch for $relPath"
                    }
                    if ($entry.sha256 -ne (Get-FileSha256Hex $full)) {
                        Add-Problem "manifest file SHA-256 mismatch for $relPath"
                    }
                }
            }
            foreach ($actualRel in $treeFiles) {
                if ($actualRel -eq "manifest.json") { continue }
                if (-not $listed.Contains($actualRel)) {
                    Add-Problem "file is present in image but missing from manifest.files: $actualRel"
                }
            }
            foreach ($listedPath in $listed) {
                if ($listedPath -ne "manifest.json" -and $treeFiles -notcontains $listedPath) {
                    Add-Problem "manifest.files lists a path missing from image: $listedPath"
                }
            }
        }

        if ($null -ne $mf.app -and ($mf.app -is [System.Management.Automation.PSCustomObject]) -and
            $null -ne $mf.app.files -and ($mf.app.files -is [array])) {
            $appSeen = New-Object System.Collections.Generic.HashSet[string]
            $appSeenLower = New-Object System.Collections.Generic.HashSet[string]
            $expectedAppPaths = New-Object System.Collections.Generic.HashSet[string]
            if ($null -ne $mf.version -and (Test-JsonString $mf.version)) {
                $appPrefixCheck = "versions/" + $mf.version + "/app/"
                foreach ($actualRel in $treeFiles) {
                    if ($actualRel.StartsWith($appPrefixCheck)) { [void]$expectedAppPaths.Add($actualRel) }
                }
            }
            $actualAppCount = 0
            foreach ($entry in @($mf.app.files)) {
                if (-not (Test-ManifestFileEntry $entry "manifest.app.files")) { continue }
                $appPath = $entry.path
                if (-not $appSeen.Add($appPath)) { Add-Problem "duplicate manifest.app.files path: $appPath" }
                if (-not $appSeenLower.Add($appPath.ToLowerInvariant())) {
                    Add-Problem "duplicate case-insensitive manifest.app.files path: $appPath"
                }
                if ($null -ne $mf.version -and (Test-JsonString $mf.version) -and
                    -not $appPath.StartsWith("versions/" + $mf.version + "/app/")) {
                    Add-Problem "manifest.app.files path is outside versions/$($mf.version)/app: $appPath"
                }
                if (-not $listed.Contains($appPath)) {
                    Add-Problem "manifest.app.files path is not listed in manifest.files: $appPath"
                } else {
                    $listedEntry = $listedByPath[$appPath]
                    if ($null -eq $listedEntry -or $listedEntry.sha256 -ne $entry.sha256 -or [long]$listedEntry.size -ne [long]$entry.size) {
                        Add-Problem "manifest.app.files entry does not match manifest.files: $appPath"
                    }
                }
                [void]$actualAppCount
            }
            if ($null -ne $mf.version -and (Test-JsonString $mf.version)) {
                $appPrefixCheck = "versions/" + $mf.version + "/app/"
                $actualApp = @($treeFiles | Where-Object { $_.StartsWith($appPrefixCheck) })
                if ($expectedAppPaths.Count -ne $appSeen.Count) {
                    Add-Problem "manifest.app.files does not exactly match files under $appPrefixCheck"
                }
                foreach ($actualRel in $actualApp) {
                    if (-not $appSeen.Contains($actualRel)) {
                        Add-Problem "app file is present but missing from manifest.app.files: $actualRel"
                    }
                }
            }
            $argListed = $false
            foreach ($entry in @($mf.app.files)) {
                if ($null -ne $entry -and (Test-JsonString $entry.path) -and $entry.path -eq $mf.app.argFile) { $argListed = $true }
            }
            if (-not $argListed) { Add-Problem "manifest.app.files must include app.argFile" }
        }

        # runtime tree hash (deterministic sorted path + file hash lines, UTF-8 no BOM).
        if ($null -ne $mf.runtime -and ($mf.runtime -is [System.Management.Automation.PSCustomObject])) {
            $runtimeFiles = @()
            foreach ($rel in $treeFiles) {
                if ($rel.StartsWith("runtime/")) { $runtimeFiles += $rel.Substring("runtime/".Length) }
            }
            if ($runtimeFiles.Count -eq 0) {
                Add-Problem "runtime/ contains no files"
            } else {
                $runtimeHash = Get-DirectoryTreeSha256 (Join-Path $root "runtime") $runtimeFiles
                if (-not (Test-JsonString $mf.runtime.sha256) -or $mf.runtime.sha256 -notmatch '^[0-9a-f]{64}$') {
                    Add-Problem "manifest.runtime.sha256 is malformed"
                } elseif ($mf.runtime.sha256 -ne $runtimeHash) {
                    Add-Problem "manifest.runtime.sha256 does not match runtime tree hash"
                }
            }
        }
    }
}

if ($script:Problems.Count -gt 0) {
    Write-Host "verify-image: FAILED ($($script:Problems.Count) problem(s)) for $root"
    foreach ($problem in $script:Problems) { Write-Host "  - $problem" }
    exit 1
}
Write-Host "verify-image: OK ($root)"
exit 0
