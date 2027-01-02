param(
    [Parameter(Mandatory = $true)][string]$ZipPath,
    [string]$AppSourceDir = ""
)

# Strict OTA update-payload gate mirroring the installed Windows updater's SafeZipExtractor /
# validateExtractedLayout rules (0.6.1+):
#   - archive is a plain bounded .zip (<= 350 MiB) with <= 10000 entries and <= 1 GiB expanded;
#   - only forward-slash `app/...` entries, no root launcher/manifest/current/runtime/versions files, no
#     backslashes/zip-slip/reserved names/case-collisions, stored/deflate-compatible, per-entry ratio <= 100;
#   - extracted `app/jvmArgs.txt` is bounded strict UTF-8, all classpath/native paths are relative and every
#     classpath jar + required native worker exists;
#   - optionally verifies the extracted payload is byte-for-byte identical to a verified release app image.
# Exits 0 when valid, 1 with a list of problems otherwise.

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$script:Problems = New-Object System.Collections.Generic.List[string]
$script:Sep = [System.IO.Path]::DirectorySeparatorChar.ToString()
$script:MaxArchiveBytes = 350L * 1024 * 1024
$script:MaxUnpackedBytes = 1024L * 1024 * 1024
$script:MaxEntries = 10000
$script:MaxEntryNameChars = 512
$script:MaxSegmentChars = 255
$script:MaxCompressionRatio = 100.0
$script:MaxJvmArgsBytes = 256L * 1024
$script:ReservedDeviceNames = @("CON", "PRN", "AUX", "NUL") +
    (1..9 | ForEach-Object { "COM$_" }) + (1..9 | ForEach-Object { "LPT$_" })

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

function Remove-SurroundingQuotes([string]$Value) {
    if ($Value.Length -ge 2 -and $Value.StartsWith('"') -and $Value.EndsWith('"')) {
        return $Value.Substring(1, $Value.Length - 2)
    }
    return $Value
}

function Test-SafeRelativePath([string]$Value, [bool]$AllowDot) {
    if ([string]::IsNullOrEmpty($Value) -or $Value.Length -gt 512) { return $false }
    if ($AllowDot -and $Value -eq ".") { return $true }
    if ($Value.StartsWith("/") -or $Value.StartsWith("\")) { return $false }
    if ($Value -match '^[A-Za-z]:') { return $false }
    if ($Value -match '[\x00-\x1f\x7f:]') { return $false }
    if ($Value.Contains('"')) { return $false }
    foreach ($segment in ($Value -split '[/\\]')) {
        if ($segment -eq "" -or $segment -eq "." -or $segment -eq "..") { return $false }
    }
    return $true
}

function Test-EntryPath([string]$RawName, [bool]$IsDirectory) {
    if ([string]::IsNullOrEmpty($RawName) -or $RawName.Length -gt $script:MaxEntryNameChars) {
        Add-Problem "entry name is empty or exceeds $($script:MaxEntryNameChars) chars"
        return $null
    }
    if ($RawName -match '[\x00-\x1f\x7f]') {
        Add-Problem "entry name contains a control character: $RawName"
        return $null
    }
    if ($RawName.Contains('\') -or $RawName.Contains(':')) {
        Add-Problem "entry name must use forward slashes and no drive/stream colon: $RawName"
        return $null
    }
    if ($RawName.StartsWith("/")) {
        Add-Problem "entry name must not be rooted: $RawName"
        return $null
    }
    $trimmed = if ($IsDirectory -and $RawName.EndsWith("/")) { $RawName.Substring(0, $RawName.Length - 1) } else { $RawName }
    if ($trimmed.Length -eq 0) {
        Add-Problem "entry name is empty"
        return $null
    }
    $segments = $trimmed -split '/'
    $ok = $true
    foreach ($segment in $segments) {
        if ($segment -eq "" -or $segment -eq "." -or $segment -eq "..") {
            Add-Problem "entry contains an empty/dot/dot-dot path segment: $RawName"
            $ok = $false
        } elseif ($segment.Length -gt $script:MaxSegmentChars) {
            Add-Problem "entry segment exceeds $($script:MaxSegmentChars) chars: $RawName"
            $ok = $false
        } elseif ($segment.EndsWith(".") -or $segment.EndsWith(" ") -or $segment.StartsWith(" ")) {
            Add-Problem "entry segment has leading/trailing space or dot: $RawName"
            $ok = $false
        } elseif ($segment -match '[<>"|?*]') {
            Add-Problem "entry segment has a Windows-invalid character: $RawName"
            $ok = $false
        } elseif ($script:ReservedDeviceNames -contains ($segment.Split('.')[0].ToUpperInvariant())) {
            Add-Problem "entry segment uses a reserved Windows device name: $RawName"
            $ok = $false
        }
    }
    if (-not $ok) { return $null }
    if ($segments[0] -ne "app") {
        Add-Problem "OTA update payload may contain only app/... entries; found: $RawName"
        return $null
    }
    if (-not $IsDirectory -and $segments.Count -lt 2) {
        Add-Problem "entry app must be a directory, not a file"
        return $null
    }
    $lower = $trimmed.ToLowerInvariant()
    if ($lower -eq "app/manifest.json" -or $lower -eq "app/current.json" -or
        $lower -eq "app/version-manifest.json" -or $lower -eq "app/xmusic-install.json") {
        Add-Problem "release metadata must not be inside the update payload app tree: $RawName"
        return $null
    }
    return $trimmed
}

function Resolve-UnderApp([string]$AppDir, [string]$RelativeDir, [string]$FileName) {
    $root = [System.IO.Path]::GetFullPath($AppDir).TrimEnd('\', '/')
    $relative = $RelativeDir.Replace('/', $script:Sep)
    $dir = [System.IO.Path]::GetFullPath((Join-Path $root $relative))
    if (-not ($dir -ieq $root) -and -not $dir.StartsWith($root + $script:Sep, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $false
    }
    if (-not [System.IO.Directory]::Exists($dir)) { return $false }
    return [System.IO.File]::Exists((Join-Path $dir $FileName))
}

function Get-RelativeForward([string]$Root, [string]$FullName) {
    $prefix = [System.IO.Path]::GetFullPath($Root).TrimEnd('\', '/') + $script:Sep
    if (-not $FullName.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) { return $null }
    return $FullName.Substring($prefix.Length).Replace($script:Sep, '/')
}

$zip = $null
$tempRoot = $null
try {
    if (-not [System.IO.File]::Exists($ZipPath)) {
        Add-Problem "update payload zip is missing: $ZipPath"
    } else {
        $info = [System.IO.FileInfo]::new($ZipPath)
        if ($info.Length -le 0 -or $info.Length -gt $script:MaxArchiveBytes) {
            Add-Problem "update payload zip must be 1..$($script:MaxArchiveBytes) bytes (got $($info.Length))"
        }
    }

    if ($script:Problems.Count -eq 0) {
        try {
            $zip = [System.IO.Compression.ZipFile]::OpenRead($ZipPath)
        } catch {
            Add-Problem "cannot open update payload zip: $($_.Exception.Message)"
        }
    }

    $validated = New-Object System.Collections.Generic.List[object]
    if ($null -ne $zip) {
        $entries = @($zip.Entries)
        if ($entries.Count -lt 1 -or $entries.Count -gt $script:MaxEntries) {
            Add-Problem "update payload entry count must be 1..$($script:MaxEntries) (got $($entries.Count))"
        }
        $totalUnpacked = [long]0
        foreach ($entry in $entries) {
            $rawName = $entry.FullName
            $ext = [int64]$entry.ExternalAttributes
            $unixMode = [int](($ext -shr 16) -band 0xFFFF)
            $fileType = $unixMode -band 0xF000
            if ($fileType -ne 0 -and $fileType -ne 0x8000 -and $fileType -ne 0x4000) {
                Add-Problem "entry has unsupported unix file type (0x$($fileType.ToString('X4'))): $rawName"
            }
            if (($ext -band 0x400) -ne 0) {
                Add-Problem "entry is marked as a reparse point: $rawName"
            }
            $rawEndsWithSlash = $rawName.EndsWith("/")
            $attrDirectory = ($fileType -eq 0x4000) -or (($ext -band 0x10) -ne 0)
            if ($fileType -eq 0x8000 -and $rawEndsWithSlash) {
                Add-Problem "regular-file entry ends with slash: $rawName"
            }
            $isDirectory = $rawEndsWithSlash -or $attrDirectory
            $path = Test-EntryPath $rawName $isDirectory
            if ($null -eq $path) { continue }
            $length = [long]$entry.Length
            $compressed = [long]$entry.CompressedLength
            if ($isDirectory) {
                if ($length -ne 0 -or $compressed -ne 0) {
                    Add-Problem "directory entry must be empty: $rawName"
                }
            } else {
                if ($length -gt $script:MaxUnpackedBytes) {
                    Add-Problem "entry expands beyond $($script:MaxUnpackedBytes) bytes: $rawName"
                }
                $totalUnpacked += $length
                if ($totalUnpacked -gt $script:MaxUnpackedBytes) {
                    Add-Problem "update payload expands beyond $($script:MaxUnpackedBytes) bytes"
                }
                if ($length -gt 0) {
                    if ($compressed -le 0) {
                        Add-Problem "entry has zero compressed size despite non-zero length: $rawName"
                    } else {
                        $ratio = [double]$length / [double]$compressed
                        if ($ratio -gt $script:MaxCompressionRatio) {
                            Add-Problem "entry compression ratio $([Math]::Round($ratio, 2)) exceeds $($script:MaxCompressionRatio): $rawName"
                        }
                    }
                }
            }
            $validated.Add([pscustomobject]@{
                Entry = $entry
                Path = $path
                IsDirectory = $isDirectory
                Length = $length
            }) | Out-Null
        }

        $seen = @{}
        foreach ($item in $validated) {
            $key = $item.Path.ToLowerInvariant()
            if ($seen.ContainsKey($key)) {
                Add-Problem "duplicate/case-colliding entry path: $($item.Path)"
            } else {
                $seen[$key] = $item.IsDirectory
            }
        }
        foreach ($item in $validated) {
            $segments = $item.Path -split '/'
            $prefix = ""
            for ($i = 0; $i -lt $segments.Count - 1; $i++) {
                if ($i -gt 0) { $prefix += "/" }
                $prefix += $segments[$i]
                $key = $prefix.ToLowerInvariant()
                if ($seen.ContainsKey($key) -and -not $seen[$key]) {
                    Add-Problem "entry path has a file as an ancestor directory: $($item.Path)"
                    break
                }
            }
        }
    }

    if ($script:Problems.Count -eq 0) {
        $tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("xmusic-update-verify-" + [Guid]::NewGuid().ToString("N"))
        [void][System.IO.Directory]::CreateDirectory($tempRoot)
        $tempFull = [System.IO.Path]::GetFullPath($tempRoot).TrimEnd('\', '/') + $script:Sep
        foreach ($item in $validated) {
            $target = [System.IO.Path]::GetFullPath((Join-Path $tempRoot ($item.Path.Replace('/', $script:Sep))))
            if (-not $target.StartsWith($tempFull, [System.StringComparison]::OrdinalIgnoreCase)) {
                Add-Problem "entry escapes update staging directory: $($item.Path)"
                continue
            }
            if ($item.IsDirectory) {
                [void][System.IO.Directory]::CreateDirectory($target)
                continue
            }
            $parent = [System.IO.Path]::GetDirectoryName($target)
            [void][System.IO.Directory]::CreateDirectory($parent)
            if ([System.IO.File]::Exists($target)) {
                Add-Problem "duplicate extracted file path: $($item.Path)"
                continue
            }
            $inStream = $null
            $outStream = $null
            try {
                $inStream = $item.Entry.Open()
                $outStream = [System.IO.File]::Open($target, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
                $buffer = New-Object byte[] 65536
                $written = [long]0
                while ($true) {
                    $read = $inStream.Read($buffer, 0, $buffer.Length)
                    if ($read -le 0) { break }
                    $written += $read
                    if ($written -gt $item.Length -or $written -gt $script:MaxUnpackedBytes) {
                        throw "extracted bytes exceed declared/global limit"
                    }
                    $outStream.Write($buffer, 0, $read)
                }
                if ($written -ne $item.Length) {
                    Add-Problem "entry expanded size mismatch for $($item.Path) (expected $($item.Length), got $written)"
                }
            } catch {
                Add-Problem "failed to extract $($item.Path): $($_.Exception.Message)"
            } finally {
                if ($null -ne $inStream) { try { $inStream.Dispose() } catch {} }
                if ($null -ne $outStream) { try { $outStream.Dispose() } catch {} }
            }
        }

        if ($script:Problems.Count -eq 0) {
            $topLevel = @(Get-ChildItem -LiteralPath $tempRoot -Force -ErrorAction Stop)
            foreach ($child in $topLevel) {
                if ($child.Name -cne "app") {
                    Add-Problem "unexpected top-level entry in update payload: $($child.Name)"
                }
            }
            $appDir = Join-Path $tempRoot "app"
            if (-not [System.IO.Directory]::Exists($appDir)) {
                Add-Problem "update payload has no app/ directory"
            } else {
                $argPath = Join-Path $appDir "jvmArgs.txt"
                if (-not [System.IO.File]::Exists($argPath)) {
                    Add-Problem "update payload is missing app/jvmArgs.txt"
                } else {
                    $argInfo = [System.IO.FileInfo]::new($argPath)
                    if ($argInfo.Length -le 0 -or $argInfo.Length -gt $script:MaxJvmArgsBytes) {
                        Add-Problem "app/jvmArgs.txt must be 1..$($script:MaxJvmArgsBytes) bytes (got $($argInfo.Length))"
                    } else {
                        $argBytes = [System.IO.File]::ReadAllBytes($argPath)
                        $argText = $null
                        try {
                            $strictUtf8 = [System.Text.UTF8Encoding]::new($false, $true)
                            $argText = $strictUtf8.GetString($argBytes)
                        } catch {
                            Add-Problem "app/jvmArgs.txt is not valid UTF-8"
                        }
                        if ($null -ne $argText) {
                            if ([string]::IsNullOrWhiteSpace($argText)) {
                                Add-Problem "app/jvmArgs.txt is blank"
                            }
                            if ($argText.Contains([char]0)) {
                                Add-Problem "app/jvmArgs.txt contains NUL"
                            }
                            if ($argText -match '(?i)(^|[\s"=;])[A-Za-z]:[\\/]') {
                                Add-Problem "app/jvmArgs.txt contains an absolute drive path"
                            }
                            $lines = New-Object System.Collections.Generic.List[string]
                            foreach ($rawLine in ($argText -split "\r?\n")) {
                                $trimmedLine = $rawLine.Trim()
                                if ($trimmedLine.Length -gt 0) { $lines.Add($trimmedLine) | Out-Null }
                            }
                            $classpath = $null
                            $pathProperties = @(
                                "-Dxmusic.xcore.dir=", "-Dxmusic.smtc.dir=",
                                "-Dxmusic.focus.worker.dir=", "-Dxmusic.rtc.worker.dir=", "-Dxmusic.video.dir=",
                                "-Djava.library.path=", "-Dcompose.application.resources.dir="
                            )
                            $nativeRequirements = @{
                                "-Dxmusic.xcore.dir=" = "xcore.dll"
                                "-Dxmusic.smtc.dir=" = "win_smtc.dll"
                                "-Dxmusic.focus.worker.dir=" = "xmusic-focus-worker.exe"
                                "-Dxmusic.rtc.worker.dir=" = "xmusic-rtc-worker.exe"
                                "-Dxmusic.video.dir=" = "xmusic-video-worker.exe"
                            }
                            $index = 0
                            while ($index -lt $lines.Count) {
                                $line = Remove-SurroundingQuotes $lines[$index]
                                if ($line.StartsWith("/") -or $line.StartsWith("\")) {
                                    Add-Problem "app/jvmArgs.txt contains a rooted argument: $line"
                                }
                                if ($line.StartsWith("-D") -and $line.Contains("=")) {
                                    $value = $line.Substring($line.IndexOf("=") + 1)
                                    if ($value.StartsWith("/") -or $value.StartsWith("\") -or
                                        $value -match '^[A-Za-z]:' -or (($value -split '[/\\]') -contains "..")) {
                                        Add-Problem "app/jvmArgs.txt -D value must be relative and traversal-free: $line"
                                    }
                                }
                                if ($line -eq "-cp" -or $line -eq "-classpath") {
                                    if ($index + 1 -ge $lines.Count) {
                                        Add-Problem "app/jvmArgs.txt $line has no value"
                                    } else {
                                        $value = Remove-SurroundingQuotes $lines[$index + 1].Trim()
                                        $classpath = @($value -split ';')
                                    }
                                    $index += 2
                                    continue
                                }
                                $inlineCp = $null
                                if ($line.StartsWith("-cp=")) {
                                    $inlineCp = $line.Substring(4)
                                } elseif ($line.StartsWith("-classpath=")) {
                                    $inlineCp = $line.Substring(11)
                                }
                                if ($null -ne $inlineCp) {
                                    $classpath = @((Remove-SurroundingQuotes $inlineCp) -split ';')
                                    $index++
                                    continue
                                }
                                foreach ($property in $pathProperties) {
                                    if ($line.StartsWith($property)) {
                                        $value = $line.Substring($property.Length)
                                        if (-not (Test-SafeRelativePath $value $true)) {
                                            Add-Problem "app/jvmArgs.txt $property must be a safe relative path (got '$value')"
                                        } elseif ($nativeRequirements.ContainsKey($property)) {
                                            $requiredName = $nativeRequirements[$property]
                                            if (-not (Resolve-UnderApp $appDir $value $requiredName)) {
                                                Add-Problem "app/jvmArgs.txt $property references missing $requiredName"
                                            }
                                        }
                                        break
                                    }
                                }
                                $index++
                            }
                            if ($null -eq $classpath -or $classpath.Count -eq 0) {
                                Add-Problem "app/jvmArgs.txt has no -cp/-classpath value"
                            } else {
                                $appRoot = [System.IO.Path]::GetFullPath($appDir).TrimEnd('\', '/') + $script:Sep
                                $jarCount = 0
                                foreach ($entry in $classpath) {
                                    if (-not (Test-SafeRelativePath $entry $false)) {
                                        Add-Problem "classpath entry is not a safe relative path: '$entry'"
                                        continue
                                    }
                                    if (-not $entry.StartsWith("lib/", [System.StringComparison]::Ordinal) -or
                                        -not $entry.ToLowerInvariant().EndsWith(".jar")) {
                                        Add-Problem "classpath entry must be lib/*.jar: '$entry'"
                                        continue
                                    }
                                    $jarPath = [System.IO.Path]::GetFullPath((Join-Path $appDir ($entry.Replace('/', $script:Sep))))
                                    if (-not $jarPath.StartsWith($appRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
                                        Add-Problem "classpath entry escapes app/: '$entry'"
                                        continue
                                    }
                                    if (-not [System.IO.File]::Exists($jarPath)) {
                                        Add-Problem "classpath jar is missing from update payload: $entry"
                                    } else {
                                        $jarCount++
                                    }
                                }
                                if ($jarCount -eq 0) {
                                    Add-Problem "app/jvmArgs.txt declares no existing classpath jars"
                                }
                            }
                            $hasMainClass = $false
                            foreach ($rawLine in $lines) {
                                if ((Remove-SurroundingQuotes $rawLine) -eq "win.milmanart.xmusic.desktop.MainKt") {
                                    $hasMainClass = $true
                                    break
                                }
                            }
                            if (-not $hasMainClass) {
                                Add-Problem "app/jvmArgs.txt has no win.milmanart.xmusic.desktop.MainKt entry point"
                            }
                        }
                    }
                }

                if ($AppSourceDir -ne "") {
                    if (-not [System.IO.Directory]::Exists($AppSourceDir)) {
                        Add-Problem "source app image for payload comparison is missing: $AppSourceDir"
                    } else {
                        $expected = @{}
                        foreach ($item in @(Get-ChildItem -LiteralPath $AppSourceDir -Recurse -Force -ErrorAction Stop)) {
                            if (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                                Add-Problem "source app image contains a reparse point: $($item.FullName)"
                                continue
                            }
                            if ($item.PSIsContainer) { continue }
                            $rel = Get-RelativeForward $AppSourceDir $item.FullName
                            if ($null -eq $rel) {
                                Add-Problem "source app file escapes source root: $($item.FullName)"
                            } else {
                                $expected["app/$rel"] = $item
                            }
                        }
                        $actual = @{}
                        foreach ($item in @(Get-ChildItem -LiteralPath $appDir -Recurse -Force -ErrorAction Stop)) {
                            if ($item.PSIsContainer) { continue }
                            $rel = Get-RelativeForward $appDir $item.FullName
                            if ($null -eq $rel) {
                                Add-Problem "extracted app file escapes app root: $($item.FullName)"
                            } else {
                                $actual["app/$rel"] = $item
                            }
                        }
                        foreach ($key in @($expected.Keys)) {
                            if (-not $actual.ContainsKey($key)) {
                                Add-Problem "update payload is missing verified release app file: $key"
                                continue
                            }
                            if ([long]$expected[$key].Length -ne [long]$actual[$key].Length) {
                                Add-Problem "update payload file size differs from release app image: $key"
                            } elseif ((Get-FileSha256Hex $expected[$key].FullName) -ne (Get-FileSha256Hex $actual[$key].FullName)) {
                                Add-Problem "update payload file SHA-256 differs from release app image: $key"
                            }
                        }
                        foreach ($key in @($actual.Keys)) {
                            if (-not $expected.ContainsKey($key)) {
                                Add-Problem "update payload contains a file absent from release app image: $key"
                            }
                        }
                    }
                }
            }
        }
    }
} catch {
    Add-Problem "unexpected verifier failure: $($_.Exception.Message)"
} finally {
    if ($null -ne $zip) { try { $zip.Dispose() } catch {} }
    if ($null -ne $tempRoot -and [System.IO.Directory]::Exists($tempRoot)) {
        try { Remove-Item -LiteralPath $tempRoot -Recurse -Force } catch {}
    }
}

if ($script:Problems.Count -gt 0) {
    Write-Host "verify-update-payload: FAILED ($($script:Problems.Count) problem(s)) for $ZipPath"
    foreach ($problem in $script:Problems) {
        Write-Host "  - $problem"
    }
    exit 1
}
Write-Host "verify-update-payload: OK ($ZipPath)"
exit 0
