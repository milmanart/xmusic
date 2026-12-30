param(
    [Parameter(Mandatory = $true)][string]$ImageDir,
    [string]$ManifestPath = ""
)

# Standalone Wave 5a release layout validator (no workflow changes required).
# Verifies an extracted xMusic Windows install/portable image:
#   - xMusic.exe, runtime/bin/javaw.exe, versions/<ver>/app/jvmArgs.txt, current.json, manifest.json;
#   - no symlink/reparse point anywhere and no duplicate case-insensitive paths;
#   - current.json schema/safe version/atomic rules and no stale staging directories;
#   - jvmArgs.txt size, relative classpath/native paths, jars/native artifacts exist (no absolute/repo/build paths);
#   - manifest schema, file inventory, SHA-256 hashes/sizes and runtime tree hash.
# Exits 0 when valid, 1 with a list of problems otherwise.

$ErrorActionPreference = "Stop"
$script:Problems = New-Object System.Collections.Generic.List[string]

function Add-Problem([string]$Message) {
    $script:Problems.Add($Message) | Out-Null
}

function Get-FileSha256Hex([string]$Path) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $stream = [System.IO.File]::OpenRead($Path)
        try {
            $hash = $sha.ComputeHash($stream)
        } finally {
            $stream.Dispose()
        }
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
    try {
        $attrs = [System.IO.File]::GetAttributes($Path)
        if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) { return $true }
    } catch {
    }
    try {
        $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
        if ($null -ne $item.LinkType -and $item.LinkType.ToString() -ne "") { return $true }
    } catch {
    }
    return $false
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
    $attrs = [System.IO.File]::GetAttributes($Path)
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
    return $true
}

function Test-SafeVersionName([string]$Name) {
    if ($null -eq $Name -or $Name.Length -lt 1 -or $Name.Length -gt 96) { return $false }
    if ($Name -notmatch '^[A-Za-z0-9][A-Za-z0-9._+-]{0,95}$') { return $false }
    if ($Name.EndsWith(".")) { return $false }
    if ($Name.ToLowerInvariant().EndsWith(".tmp")) { return $false }
    $base = ($Name.Split(".")[0]).ToUpperInvariant()
    if (@("CON", "PRN", "AUX", "NUL") -contains $base) { return $false }
    if ($base -match '^(COM|LPT)[1-9]$') { return $false }
    return $true
}

function Test-SafeRelativePath([string]$Value) {
    if ([string]::IsNullOrEmpty($Value) -or $Value.Length -gt 512) { return $false }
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
    if ([string]::IsNullOrEmpty($Value) -or $Value.Length -gt 512) { return $false }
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
    # Walks only plain directories/files; reports links/reparse points and does not follow them.
    $result = New-Object System.Collections.Generic.List[string]
    $stack = New-Object System.Collections.Generic.Stack[string]
    $stack.Push($Root)
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        $children = @(Get-ChildItem -LiteralPath $dir -Force -ErrorAction Stop)
        foreach ($child in $children) {
            if (Test-IsReparse $child.FullName) {
                Add-Problem ("symlink/reparse point is not allowed: " + (ConvertTo-RelativeForward $Root $child.FullName))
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

function Read-JsonFile([string]$Path, [string]$Label) {
    try {
        $text = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    } catch {
        Add-Problem "$Label cannot be read: $Path"
        return $null
    }
    try {
        return ($text | ConvertFrom-Json)
    } catch {
        Add-Problem "$Label is not valid JSON: $($_.Exception.Message)"
        return $null
    }
}

function Test-ManifestHashEntry($Entry, [string]$Label, [string]$ActualPath) {
    if ($null -eq $Entry) { return }
    if (-not (Test-PlainFile $ActualPath $Label)) { return }
    $actualSize = [System.IO.FileInfo]::new($ActualPath).Length
    if ($null -eq $Entry.size -or [long]$Entry.size -ne $actualSize) {
        Add-Problem "$Label size mismatch in manifest (expected $($Entry.size), actual $actualSize)"
    }
    $actualHash = Get-FileSha256Hex $ActualPath
    if ($null -eq $Entry.sha256 -or $Entry.sha256.ToString() -ne $actualHash) {
        Add-Problem "$Label SHA-256 mismatch in manifest"
    }
}

if (-not (Test-Path -LiteralPath $ImageDir -PathType Container)) {
    Write-Host "verify-image: image directory not found: $ImageDir"
    exit 2
}
$root = [System.IO.Path]::GetFullPath($ImageDir).TrimEnd('\', '/')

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
$treeFiles = Get-PlainTreeFiles $root
$seenLower = New-Object System.Collections.Generic.HashSet[string]
foreach ($rel in $treeFiles) {
    if (-not $seenLower.Add($rel.ToLowerInvariant())) {
        Add-Problem "duplicate case-insensitive path: $rel"
    }
}

# ---- current.json validation ----
$selectedVersion = $null
if ([System.IO.File]::Exists($currentPath)) {
    $current = Read-JsonFile $currentPath "current.json"
    if ($null -ne $current) {
        $nameSet = @($current.PSObject.Properties.Name)
        if ($nameSet -notcontains "version") {
            Add-Problem "current.json.version is required"
        } else {
            $v = $current.version
            if (-not ($v -is [string]) -or -not (Test-SafeVersionName $v)) {
                Add-Problem "current.json.version is not a safe version name"
            } else {
                $selectedVersion = $v
            }
        }
        foreach ($field in @("previous", "rolledBackFrom")) {
            if ($nameSet -contains $field) {
                $value = $current.$field
                if ($null -ne $value) {
                    if (-not ($value -is [string])) {
                        Add-Problem "current.json.$field must be a string or null"
                    } elseif ($value.Length -gt 0 -and -not (Test-SafeVersionName $value)) {
                        Add-Problem "current.json.$field is not a safe version name"
                    }
                }
            }
        }
        if ($nameSet -contains "pending") {
            if (-not ($current.pending -is [bool])) { Add-Problem "current.json.pending must be a boolean" }
        }
        if ($nameSet -contains "tries") {
            $tries = $current.tries
            if (-not (($tries -is [int]) -or ($tries -is [long]) -or ($tries -is [double]) -or ($tries -is [decimal]))) {
                Add-Problem "current.json.tries must be an integer"
            } elseif ([double]$tries -lt 0 -or [double]$tries -gt 1000 -or [math]::Floor([double]$tries) -ne [double]$tries) {
                Add-Problem "current.json.tries must be an integer in 0..1000"
            }
        }
        if ($nameSet -contains "started_at") {
            $started = $current.started_at
            if (-not (($started -is [int]) -or ($started -is [long]) -or ($started -is [double]) -or ($started -is [decimal]))) {
                Add-Problem "current.json.started_at must be a number"
            } elseif ([double]$started -lt 0 -or [double]$started -gt 9007199254740991.0) {
                Add-Problem "current.json.started_at is out of range"
            }
        }
    }
}

if ($null -ne $selectedVersion) {
    $appDir = Join-Path $root ("versions/" + $selectedVersion + "/app")
    if (-not (Test-PlainDirectory $appDir "versions/$selectedVersion/app")) { }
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
        $argSize = [System.IO.FileInfo]::new($argFile).Length
        if ($argSize -le 0 -or $argSize -gt (256 * 1024)) {
            Add-Problem "jvmArgs.txt must be 1..262144 bytes (got $argSize)"
        }
        $argText = [System.IO.File]::ReadAllText($argFile, [System.Text.Encoding]::UTF8)
        if ([string]::IsNullOrWhiteSpace($argText)) {
            Add-Problem "jvmArgs.txt is empty"
        } else {
            $lines = $argText -split "`r?`n"
            $classpathEntries = $null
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
                    if (-not (Test-PlainFile $jarPath "classpath jar $entry")) { }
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
            if (-not (Test-PlainFile $dllPath "$appRelative/$dll")) { }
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
}

# ---- manifest validation ----
if ([string]::IsNullOrEmpty($ManifestPath)) {
    $ManifestPath = Join-Path $root "manifest.json"
} else {
    $ManifestPath = [System.IO.Path]::GetFullPath($ManifestPath)
}
if (Test-PlainFile $ManifestPath "manifest.json") {
    $manifest = Read-JsonFile $ManifestPath "manifest.json"
    if ($null -ne $manifest) {
        $mf = $manifest
        if ($mf.schemaVersion -ne 1) { Add-Problem "manifest.schemaVersion must be 1" }
        if ($mf.kind -ne "full") { Add-Problem "manifest.kind must be 'full'" }
        if (-not ($mf.version -is [string]) -or -not (Test-SafeVersionName $mf.version)) {
            Add-Problem "manifest.version is not a safe version name"
        } elseif ($null -ne $selectedVersion -and $mf.version -ne $selectedVersion) {
            Add-Problem "manifest.version ($($mf.version)) does not match current.json.version ($selectedVersion)"
        }
        if ($null -eq $mf.runtime -or $mf.runtime.path -ne "runtime" -or $mf.runtime.entrypoint -ne "runtime/bin/javaw.exe") {
            Add-Problem "manifest.runtime path/entrypoint is invalid"
        }
        if ($null -eq $mf.app -or $null -eq $mf.app.path -or $null -eq $mf.app.argFile) {
            Add-Problem "manifest.app is incomplete"
        } elseif ($null -ne $mf.version) {
            if ($mf.app.path -ne ("versions/" + $mf.version + "/app")) { Add-Problem "manifest.app.path does not match version" }
            if ($mf.app.argFile -ne ("versions/" + $mf.version + "/app/jvmArgs.txt")) { Add-Problem "manifest.app.argFile does not match version" }
        }
        if ($null -eq $mf.launcher -or $mf.launcher.path -ne "xMusic.exe") {
            Add-Problem "manifest.launcher.path must be xMusic.exe"
        } else {
            Test-ManifestHashEntry $mf.launcher "manifest.launcher (xMusic.exe)" (Join-Path $root "xMusic.exe")
        }
        if ($null -ne $mf.icon) {
            if ($mf.icon.path -ne "xmusic.ico") {
                Add-Problem "manifest.icon.path must be xmusic.ico"
            } else {
                Test-ManifestHashEntry $mf.icon "manifest.icon (xmusic.ico)" (Join-Path $root "xmusic.ico")
            }
        }
        if ($null -ne $mf.uninstaller) {
            if ($mf.uninstaller.path -ne "Uninstall xMusic.exe") {
                Add-Problem "manifest.uninstaller.path must be 'Uninstall xMusic.exe'"
            } else {
                Test-ManifestHashEntry $mf.uninstaller "manifest.uninstaller (Uninstall xMusic.exe)" (Join-Path $root "Uninstall xMusic.exe")
            }
        }

        $listed = New-Object System.Collections.Generic.HashSet[string]
        $listedLower = New-Object System.Collections.Generic.HashSet[string]
        $listedByPath = @{}
        if ($null -ne $mf.files) {
            foreach ($entry in @($mf.files)) {
                if ($null -eq $entry -or $null -eq $entry.path) {
                    Add-Problem "manifest.files entry is incomplete"
                    continue
                }
                $relPath = [string]$entry.path
                if (-not (Test-SafeArchivePath $relPath)) {
                    Add-Problem "manifest.files path is unsafe: '$relPath'"
                    continue
                }
                if ($relPath -eq "manifest.json") { continue }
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
                    if ($null -eq $entry.size -or [long]$entry.size -ne $actualSize) {
                        Add-Problem "manifest file size mismatch for $relPath"
                    }
                    if ($null -eq $entry.sha256 -or $entry.sha256.ToString() -notmatch '^[0-9a-f]{64}$') {
                        Add-Problem "manifest file sha256 is malformed for $relPath"
                    } elseif ($entry.sha256.ToString() -ne (Get-FileSha256Hex $full)) {
                        Add-Problem "manifest file SHA-256 mismatch for $relPath"
                    }
                }
            }
            # Complete archive inventory: every file except manifest.json must be listed.
            foreach ($actualRel in $treeFiles) {
                if ($actualRel -eq "manifest.json") { continue }
                if (-not $listed.Contains($actualRel)) {
                    Add-Problem "file is present in image but missing from manifest.files: $actualRel"
                }
            }
            # app.files entries must be present in the archive inventory and under the app directory.
            if ($null -ne $mf.app -and $null -ne $mf.app.files) {
                if (@($mf.app.files).Count -lt 1) { Add-Problem "manifest.app.files must not be empty" }
                foreach ($entry in @($mf.app.files)) {
                    if ($null -eq $entry -or $null -eq $entry.path) {
                        Add-Problem "manifest.app.files entry is incomplete"
                        continue
                    }
                    $appPath = [string]$entry.path
                    if (-not (Test-SafeArchivePath $appPath)) {
                        Add-Problem "manifest.app.files path is unsafe: '$appPath'"
                        continue
                    }
                    if ($null -ne $mf.version -and -not $appPath.StartsWith("versions/" + $mf.version + "/app/")) {
                        Add-Problem "manifest.app.files path is outside versions/$($mf.version)/app: $appPath"
                    }
                    if (-not $listed.Contains($appPath)) {
                        Add-Problem "manifest.app.files path is not listed in manifest.files: $appPath"
                    } else {
                        $listedEntry = $listedByPath[$appPath]
                        if ($null -eq $listedEntry -or $listedEntry.sha256 -ne $entry.sha256 -or
                            [long]$listedEntry.size -ne [long]$entry.size) {
                            Add-Problem "manifest.app.files entry does not match manifest.files: $appPath"
                        }
                    }
                    if (-not $appPath.EndsWith("/jvmArgs.txt") -and -not $appPath.EndsWith(".jar") -and -not $appPath.EndsWith(".dll")) {
                        # Other app files are allowed; only inventory consistency is enforced.
                    }
                }
                $argListed = $false
                foreach ($entry in @($mf.app.files)) {
                    if ($null -ne $entry -and $entry.path -eq $mf.app.argFile) { $argListed = $true }
                }
                if (-not $argListed) { Add-Problem "manifest.app.files must include app.argFile" }
            }
        } else {
            Add-Problem "manifest.files is missing"
        }

        # runtime tree hash (deterministic sorted path + file hash lines, UTF-8 no BOM).
        if ($null -ne $mf.runtime) {
            $runtimeFiles = @()
            foreach ($rel in $treeFiles) {
                if ($rel.StartsWith("runtime/")) { $runtimeFiles += $rel.Substring("runtime/".Length) }
            }
            if ($runtimeFiles.Count -eq 0) {
                Add-Problem "runtime/ contains no files"
            } else {
                $runtimeHash = Get-DirectoryTreeSha256 (Join-Path $root "runtime") $runtimeFiles
                if ($null -eq $mf.runtime.sha256 -or $mf.runtime.sha256.ToString() -notmatch '^[0-9a-f]{64}$') {
                    Add-Problem "manifest.runtime.sha256 is malformed"
                } elseif ($mf.runtime.sha256.ToString() -ne $runtimeHash) {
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
