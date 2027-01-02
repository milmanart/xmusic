param(
    [string]$Version = "0.6.3",
    [string]$Configuration = "Release",
    [string]$OutputDir = "",
    [string]$XcoreDir = "",
    [string]$SmtcDir = "",
    [string]$FocusDir = "",
    [string]$RtcDir = "",
    [string]$VideoDir = "",
    [string]$RuntimeDir = "",
    [switch]$SkipLauncherBuild,
    [switch]$SkipGradle,
    [switch]$SkipTests,
    [switch]$AllowMissingNative
)

# Wave 5a Windows release orchestrator (unsigned dev layout; signing is an owner decision, see README.md).
# Steps: CMake launcher/setup/uninstaller build + portable tests -> Gradle relocatable app image + verify +
# dedicated release jlink runtime retaining javaw.exe -> assemble into fresh owned staging directory ->
# verify-image.ps1 -> unsigned zip + SHA-256 sidecar + Wave 5b handoff metadata -> publish by rename.
# No signing certificate, key material or latest.json signature is produced here.

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = [System.IO.Path]::GetFullPath((Join-Path $scriptDir "..\.."))
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$markerContent = '{"schemaVersion":1,"product":"xMusic","marker":"xmusic-install-v1"}' + "`n"

function Fail([string]$Message) {
    throw "build-release: $Message"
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
        $bytes = $utf8NoBom.GetBytes($Text)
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
        [void]$builder.Append((Get-FileSha256Hex $full) + "  " + $rel + "`n")
    }
    return Get-StringSha256Hex $builder.ToString()
}

function Test-IsReparse([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return $false }
    try {
        $attrs = [System.IO.File]::GetAttributes($Path)
    } catch {
        Fail "cannot inspect attributes for ${Path}: $($_.Exception.Message)"
    }
    if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) { return $true }
    try {
        $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
    } catch {
        Fail "cannot inspect item ${Path}: $($_.Exception.Message)"
    }
    if ($null -ne $item.LinkType -and $item.LinkType.ToString() -ne "") { return $true }
    return $false
}

function Assert-NoReparse([string]$Path, [string]$Label) {
    if (Test-IsReparse $Path) { Fail "$Label is a link/reparse point: $Path" }
}

function Assert-CanonicalAncestors([string]$Path, [string]$Label) {
    $full = [System.IO.Path]::GetFullPath($Path)
    $cur = $full
    while (-not [string]::IsNullOrEmpty($cur)) {
        if (Test-Path -LiteralPath $cur) {
            if (Test-IsReparse $cur) { Fail "$Label path contains a link/reparse point: $cur" }
        }
        $parent = [System.IO.Path]::GetDirectoryName($cur)
        if ([string]::IsNullOrEmpty($parent) -or $parent -eq $cur) { break }
        $cur = $parent
    }
}

function Assert-PlainTreeNoReparse([string]$Root) {
    if (-not (Test-Path -LiteralPath $Root)) { return }
    if (Test-IsReparse $Root) { Fail "tree root is a link/reparse point: $Root" }
    $stack = New-Object System.Collections.Generic.Stack[string]
    $stack.Push($Root)
    $count = 0
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        foreach ($child in @(Get-ChildItem -LiteralPath $dir -Force -ErrorAction Stop)) {
            $count++
            if ($count -gt 200000) { Fail "refusing to inspect oversized existing output tree: $Root" }
            if (Test-IsReparse $child.FullName) { Fail "existing output contains link/reparse point: $($child.FullName)" }
            if ($child.PSIsContainer) { $stack.Push($child.FullName) }
        }
    }
}

function Copy-PlainTree([string]$Source, [string]$Destination) {
    if (-not [System.IO.Directory]::Exists($Source)) { Fail "source directory missing: $Source" }
    if (Test-IsReparse $Source) { Fail "source directory is a link/reparse point: $Source" }
    [void][System.IO.Directory]::CreateDirectory($Destination)
    foreach ($child in @(Get-ChildItem -LiteralPath $Source -Force)) {
        if (Test-IsReparse $child.FullName) { Fail "refusing to copy link/reparse point: $($child.FullName)" }
        $target = Join-Path $Destination $child.Name
        if ($child.PSIsContainer) {
            Copy-PlainTree $child.FullName $target
        } else {
            [System.IO.File]::Copy($child.FullName, $target, $false)
        }
    }
}

function Get-PlainTreeFiles([string]$Root) {
    $result = New-Object System.Collections.Generic.List[string]
    $stack = New-Object System.Collections.Generic.Stack[string]
    $stack.Push($Root)
    $seen = 0
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        foreach ($child in @(Get-ChildItem -LiteralPath $dir -Force)) {
            $seen++
            if ($seen -gt 50000) { Fail "release tree exceeds 50000 entries" }
            if (Test-IsReparse $child.FullName) { Fail "link/reparse point in release tree: $($child.FullName)" }
            if ($child.PSIsContainer) {
                $stack.Push($child.FullName)
            } else {
                $prefix = $Root.TrimEnd('\', '/') + [System.IO.Path]::DirectorySeparatorChar
                if (-not $child.FullName.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
                    Fail "entry escapes release root: $($child.FullName)"
                }
                $result.Add($child.FullName.Substring($prefix.Length).Replace('\', '/')) | Out-Null
            }
        }
    }
    return $result
}

function Test-SafeVersionName([string]$Name) {
    if ([string]::IsNullOrEmpty($Name) -or $Name.Length -gt 96) { return $false }
    if ($Name -notmatch '^[A-Za-z0-9][A-Za-z0-9._+-]{0,95}$') { return $false }
    if ($Name.EndsWith(".") -or $Name.ToLowerInvariant().EndsWith(".tmp")) { return $false }
    $base = ($Name.Split(".")[0]).ToUpperInvariant()
    if (@("CON", "PRN", "AUX", "NUL") -contains $base) { return $false }
    if ($base -match '^(COM|LPT)[1-9]$') { return $false }
    return $true
}

function Find-BuiltExe([string]$BuildDir, [string]$FileName, [string]$Configuration) {
    $candidates = @(
        (Join-Path $BuildDir (Join-Path $Configuration $FileName)),
        (Join-Path $BuildDir $FileName)
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
    }
    $found = @(Get-ChildItem -LiteralPath $BuildDir -Recurse -Filter $FileName -ErrorAction SilentlyContinue |
        Select-Object -First 1)
    if ($found.Count -gt 0) { return $found[0].FullName }
    return $null
}

function Publish-PlainFile([string]$Source, [string]$Destination, [string]$Label) {
    $parent = Split-Path -Parent $Destination
    [void][System.IO.Directory]::CreateDirectory($parent)
    Assert-CanonicalAncestors $parent $Label
    if (Test-Path -LiteralPath $Destination) {
        if (Test-IsReparse $Destination) { Fail "refusing to replace link/reparse output $Label : $Destination" }
        if ([System.IO.Directory]::Exists($Destination)) { Fail "output $Label is a directory: $Destination" }
        [System.IO.File]::Delete($Destination)
    }
    [System.IO.File]::Move($Source, $Destination)
}

if (-not (Test-SafeVersionName $Version)) { Fail "invalid version name: $Version" }

# ---- 1. Native launcher/setup/uninstaller (CMake) ----
$launcherDir = Join-Path $repoRoot "native\win_launcher"
$launcherBuild = Join-Path $launcherDir "build"
if (-not $SkipLauncherBuild) {
    $cmake = (Get-Command cmake.exe -ErrorAction SilentlyContinue | Select-Object -First 1)
    if ($null -eq $cmake) { $cmake = Get-Command cmake -ErrorAction SilentlyContinue | Select-Object -First 1 }
    if ($null -eq $cmake) { Fail "cmake was not found in PATH" }
    & $cmake.Source -S $launcherDir -B $launcherBuild "-DCMAKE_BUILD_TYPE=$Configuration"
    if ($LASTEXITCODE -ne 0) { Fail "CMake configure failed" }
    & $cmake.Source --build $launcherBuild --config $Configuration
    if ($LASTEXITCODE -ne 0) { Fail "CMake build failed" }
    if (-not $SkipTests) {
        $ctest = (Get-Command ctest.exe -ErrorAction SilentlyContinue | Select-Object -First 1)
        if ($null -eq $ctest) { $ctest = Get-Command ctest -ErrorAction SilentlyContinue | Select-Object -First 1 }
        if ($null -eq $ctest) { Fail "ctest was not found in PATH" }
        # Runs launcher_tests and installer_tests plus the remaining native CTest targets.
        & $ctest.Source --test-dir $launcherBuild -C $Configuration --output-on-failure
        if ($LASTEXITCODE -ne 0) { Fail "launcher/installer core tests failed" }
    }
}
$launcherExe = Find-BuiltExe $launcherBuild "xMusic.exe" $Configuration
$uninstallerExe = Find-BuiltExe $launcherBuild "Uninstall xMusic.exe" $Configuration
$setupExe = Find-BuiltExe $launcherBuild "xMusicSetup.exe" $Configuration
if ($null -eq $launcherExe -or -not (Test-Path -LiteralPath $launcherExe -PathType Leaf)) {
    Fail "xMusic.exe was not produced under $launcherBuild (run without -SkipLauncherBuild on Windows)"
}
if ($null -eq $uninstallerExe -or -not (Test-Path -LiteralPath $uninstallerExe -PathType Leaf)) {
    Fail "Uninstall xMusic.exe was not produced under $launcherBuild"
}
if ($null -eq $setupExe -or -not (Test-Path -LiteralPath $setupExe -PathType Leaf)) {
    Fail "xMusicSetup.exe was not produced under $launcherBuild"
}

# ---- 1b. C# WebView2 wizard host (embeds UI, WebView2 assets and the native engine as the setup/uninstaller) ----
$wizardProj = Join-Path $scriptDir "wizard\XMusicSetup.csproj"
if (-not (Test-Path -LiteralPath $wizardProj -PathType Leaf)) { Fail "wizard project missing: $wizardProj" }
$dotnet = (Get-Command dotnet.exe -ErrorAction SilentlyContinue | Select-Object -First 1)
if ($null -eq $dotnet) { $dotnet = Get-Command dotnet -ErrorAction SilentlyContinue | Select-Object -First 1 }
if ($null -eq $dotnet) { Fail "dotnet was not found in PATH (required for the Windows setup/uninstaller wizard)" }
$wizardOutDir = Join-Path $scriptDir ("wizard\bin\" + $Configuration + "\net48")
& $dotnet.Source build $wizardProj -c $Configuration -nologo -v:q "-p:EngineExe=$setupExe"
if ($LASTEXITCODE -ne 0) { Fail "dotnet build of the setup wizard failed" }
$wizardHostExe = Join-Path $wizardOutDir "xMusicSetup.exe"
if (-not (Test-Path -LiteralPath $wizardHostExe -PathType Leaf)) {
    Fail "wizard host was not produced at $wizardHostExe"
}

# ---- 2. Relocatable app image + dedicated jlink runtime (Gradle) ----
$requireNative = -not $AllowMissingNative
$gradlew = Join-Path $repoRoot "gradlew.bat"
$releaseRuntimeDefault = Join-Path $repoRoot "apps\desktop\build\release\runtime"
if (-not $SkipGradle) {
    if (-not (Test-Path -LiteralPath $gradlew -PathType Leaf)) { Fail "gradlew.bat not found at $gradlew" }
    $gradleArgs = @(
        "--console=plain",
        ":apps:desktop:stageReleaseAppImage",
        ":apps:desktop:verifyReleaseAppImage",
        ":apps:desktop:stageReleaseRuntime",
        "-PreleaseVersion=$Version",
        "-PrequireReleaseNative=$($requireNative.ToString().ToLowerInvariant())"
    )
    if ($XcoreDir -ne "") { $gradleArgs += "-PxcoreDir=$XcoreDir" }
    if ($SmtcDir -ne "") { $gradleArgs += "-PsmtcDir=$SmtcDir" }
    if ($FocusDir -ne "") { $gradleArgs += "-PfocusDir=$FocusDir" }
    if ($RtcDir -ne "") { $gradleArgs += "-PrtcDir=$RtcDir" }
    if ($VideoDir -ne "") { $gradleArgs += "-PvideoDir=$VideoDir" }
    & $gradlew @gradleArgs
    if ($LASTEXITCODE -ne 0) { Fail "Gradle release build failed" }
}
$appSource = Join-Path $repoRoot ("apps\desktop\build\release\versions\" + $Version + "\app")
if (-not (Test-Path -LiteralPath $appSource -PathType Container)) { Fail "release app image missing: $appSource" }
if (-not (Test-Path -LiteralPath (Join-Path $appSource "jvmArgs.txt") -PathType Leaf)) {
    Fail "release app image has no jvmArgs.txt: $appSource"
}
if ($requireNative) {
    foreach ($artifact in @("xcore.dll", "win_smtc.dll", "xmusic-focus-worker.exe", "xmusic-rtc-worker.exe", "xmusic-video-worker.exe")) {
        if (-not (Test-Path -LiteralPath (Join-Path $appSource $artifact) -PathType Leaf)) {
            Fail "required native artifact missing from app image: $artifact"
        }
    }
}

$runtimeSource = $null
if ($RuntimeDir -ne "") {
    $runtimeSource = [System.IO.Path]::GetFullPath($RuntimeDir)
} else {
    $runtimeSource = [System.IO.Path]::GetFullPath($releaseRuntimeDefault)
}
if (Test-IsReparse $runtimeSource) { Fail "runtime source is a link/reparse point: $runtimeSource" }
$javawPath = Join-Path $runtimeSource "bin\javaw.exe"
if (-not (Test-Path -LiteralPath $javawPath -PathType Leaf)) {
    Fail "dedicated release runtime/bin/javaw.exe is missing: $runtimeSource (run stageReleaseRuntime)"
}
if ((Get-Item -LiteralPath $javawPath).Length -le 0) { Fail "runtime/bin/javaw.exe is empty" }

# ---- 3. Assemble release image in fresh owned staging, verify, then publish ----
$outRoot = if ($OutputDir -ne "") { [System.IO.Path]::GetFullPath($OutputDir) } else { Join-Path $repoRoot "dist\windows" }
Assert-CanonicalAncestors $outRoot "output root"
[void][System.IO.Directory]::CreateDirectory($outRoot)
Assert-NoReparse $outRoot "output root"
$imageName = "xMusic-$Version-win-x64"
$imageDir = Join-Path $outRoot $imageName
if (-not $imageDir.StartsWith($outRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
    Fail "output image path escapes output directory"
}
$runId = [Guid]::NewGuid().ToString("N")
$stagingDir = Join-Path $outRoot (".xmusic-stage-" + $runId)
$zipStagingPath = Join-Path $outRoot ("." + $imageName + "." + $runId + ".zip")
$sidecarStagingPath = Join-Path $outRoot ("." + $imageName + "." + $runId + ".zip.sha256")
$handoffStagingPath = Join-Path $outRoot ("." + $imageName + "." + $runId + ".release.json")
$zipPath = Join-Path $outRoot ($imageName + ".zip")
$sidecarPath = $zipPath + ".sha256"
$handoffPath = Join-Path $outRoot ($imageName + ".release.json")
# OTA update payload: root app/** only (contents of versions/<ver>/app), forward-slash entries, no root
# launcher/manifest/current/runtime. This is the archive the in-app DesktopUpdater/SafeZipExtractor consumes.
$updateImageName = $imageName + "-update"
$updateZipStagingPath = Join-Path $outRoot ("." + $updateImageName + "." + $runId + ".zip")
$updateSidecarStagingPath = Join-Path $outRoot ("." + $updateImageName + "." + $runId + ".zip.sha256")
$updateHandoffStagingPath = Join-Path $outRoot ("." + $updateImageName + "." + $runId + ".release.json")
$updateZipPath = Join-Path $outRoot ($updateImageName + ".zip")
$updateSidecarPath = $updateZipPath + ".sha256"
$updateHandoffPath = Join-Path $outRoot ($updateImageName + ".release.json")
$backupImageDir = Join-Path $outRoot ("." + $imageName + ".previous-" + $runId)

try {
    [void][System.IO.Directory]::CreateDirectory($stagingDir)
    Assert-NoReparse $stagingDir "release staging directory"
    [void][System.IO.Directory]::CreateDirectory((Join-Path $stagingDir "versions"))
    [void][System.IO.Directory]::CreateDirectory((Join-Path $stagingDir ("versions\" + $Version)))
    Copy-PlainTree $appSource (Join-Path $stagingDir ("versions\" + $Version + "\app"))
    Copy-PlainTree $runtimeSource (Join-Path $stagingDir "runtime")
    [System.IO.File]::Copy($launcherExe, (Join-Path $stagingDir "xMusic.exe"), $false)
    # Shipped uninstaller: the same wizard host without payload plus the XMUNIN01 trailer marker.
    $uninstallerPath = Join-Path $stagingDir "Uninstall xMusic.exe"
    [System.IO.File]::Copy($wizardHostExe, $uninstallerPath, $false)
    $uninstallerWriter = [System.IO.File]::Open($uninstallerPath, [System.IO.FileMode]::Append, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
    try {
        $markerBytes = [System.Text.Encoding]::ASCII.GetBytes("XMUNIN01")
        $uninstallerWriter.Write($markerBytes, 0, $markerBytes.Length)
        $uninstallerWriter.Flush($true)
    } finally {
        $uninstallerWriter.Dispose()
    }
    $optionalIcon = Join-Path $scriptDir "xmusic.ico"
    if (Test-Path -LiteralPath $optionalIcon -PathType Leaf) {
        if (Test-IsReparse $optionalIcon) { Fail "xmusic.ico is a link/reparse point" }
        [System.IO.File]::Copy($optionalIcon, (Join-Path $stagingDir "xmusic.ico"), $false)
    }
    [System.IO.File]::WriteAllText((Join-Path $stagingDir "xmusic-install.json"), $markerContent, $utf8NoBom)

    # current.json: portable/full image is not pending (fresh selection, no previous). Write temp + rename.
    $nowSeconds = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $currentJson = '{"version":"' + $Version + '","previous":"","pending":false,"tries":0,"started_at":' +
        [string]$nowSeconds + ',"rolledBackFrom":""}' + "`n"
    $currentTmp = Join-Path $stagingDir ("current.json." + $runId + ".tmp")
    $currentPath = Join-Path $stagingDir "current.json"
    [System.IO.File]::WriteAllText($currentTmp, $currentJson, $utf8NoBom)
    [System.IO.File]::Move($currentTmp, $currentPath)

    # Per-version manifest (app inventory/hashes) used to validate recovery/rollback candidates.
    $appDirStaged = Join-Path $stagingDir ("versions\" + $Version + "\app")
    $stagedAppRel = @(Get-PlainTreeFiles $appDirStaged)
    [string[]]$stagedAppSorted = $stagedAppRel
    [System.Array]::Sort($stagedAppSorted, [System.StringComparer]::Ordinal)
    $versionFiles = New-Object System.Collections.Generic.List[object]
    foreach ($rel in $stagedAppSorted) {
        $fullApp = Join-Path $appDirStaged ($rel -replace '/', '\')
        $versionFiles.Add([ordered]@{
            path = $rel
            sha256 = (Get-FileSha256Hex $fullApp)
            size = [long]([System.IO.FileInfo]::new($fullApp).Length)
        }) | Out-Null
    }
    if ($versionFiles.Count -lt 1) { Fail "version app inventory is empty" }
    $versionManifest = [ordered]@{
        schemaVersion = 1
        version = $Version
        files = $versionFiles.ToArray()
    }
    $versionManifestJson = ($versionManifest | ConvertTo-Json -Depth 8) + "`n"
    [System.IO.File]::WriteAllText(
        (Join-Path $stagingDir ("versions\" + $Version + "\version-manifest.json")),
        $versionManifestJson,
        $utf8NoBom
    )

    # ---- 4. Release manifest with SHA-256 hashes (schema: release-manifest.schema.json) ----
    $allRel = @(Get-PlainTreeFiles $stagingDir)
    [string[]]$sortedRel = $allRel
    [System.Array]::Sort($sortedRel, [System.StringComparer]::Ordinal)
    $fileEntries = New-Object System.Collections.Generic.List[object]
    $filesByPath = @{}
    foreach ($rel in $sortedRel) {
        if ($rel -eq "manifest.json") { continue }
        $full = Join-Path $stagingDir ($rel -replace '/', '\')
        $entry = [ordered]@{
            path = $rel
            sha256 = (Get-FileSha256Hex $full)
            size = [long]([System.IO.FileInfo]::new($full).Length)
        }
        $fileEntries.Add($entry) | Out-Null
        $filesByPath[$rel] = $entry
    }

    $runtimeRel = @()
    foreach ($rel in $sortedRel) {
        if ($rel.StartsWith("runtime/")) { $runtimeRel += $rel.Substring("runtime/".Length) }
    }
    if ($runtimeRel.Count -eq 0) { Fail "runtime image contains no files" }
    $runtimeHash = Get-DirectoryTreeSha256 (Join-Path $stagingDir "runtime") $runtimeRel
    $jreVersion = $null
    $releaseFile = Join-Path $stagingDir "runtime\release"
    if (Test-Path -LiteralPath $releaseFile -PathType Leaf) {
        if ((Get-Item -LiteralPath $releaseFile).Length -gt 1024 * 1024) { Fail "runtime/release is unexpectedly large" }
        $releaseText = [System.IO.File]::ReadAllText($releaseFile)
        if ($releaseText -match 'JAVA_VERSION="([^"]+)"') { $jreVersion = $Matches[1] }
    }

    $appPrefix = "versions/$Version/app/"
    $appEntries = @()
    foreach ($entry in $fileEntries) {
        if ($entry.path.StartsWith($appPrefix)) { $appEntries += $entry }
    }
    if ($appEntries.Count -lt 1) { Fail "manifest app.files is empty" }

    $runtimeManifest = [ordered]@{
        path = "runtime"
        entrypoint = "runtime/bin/javaw.exe"
        sha256 = $runtimeHash
    }
    if ($null -ne $jreVersion -and $jreVersion -ne "") { $runtimeManifest["jreVersion"] = $jreVersion }
    $appManifest = [ordered]@{
        path = ("versions/" + $Version + "/app")
        argFile = ("versions/" + $Version + "/app/jvmArgs.txt")
        files = $appEntries
    }
    $launcherEntry = $filesByPath["xMusic.exe"]
    if ($null -eq $launcherEntry) { Fail "xMusic.exe missing from release inventory" }
    $manifest = [ordered]@{
        schemaVersion = 1
        kind = "full"
        version = $Version
        runtime = $runtimeManifest
        app = $appManifest
        launcher = [ordered]@{
            path = "xMusic.exe"
            sha256 = $launcherEntry.sha256
            size = $launcherEntry.size
        }
        files = $fileEntries.ToArray()
    }
    if ($filesByPath.ContainsKey("xmusic.ico")) {
        $iconEntry = $filesByPath["xmusic.ico"]
        $manifest["icon"] = [ordered]@{ path = "xmusic.ico"; sha256 = $iconEntry.sha256; size = $iconEntry.size }
    }
    $uninstallerEntry = $filesByPath["Uninstall xMusic.exe"]
    if ($null -eq $uninstallerEntry) { Fail "Uninstall xMusic.exe missing from release inventory" }
    $manifest["uninstaller"] = [ordered]@{
        path = "Uninstall xMusic.exe"
        sha256 = $uninstallerEntry.sha256
        size = $uninstallerEntry.size
    }
    $manifestJson = ($manifest | ConvertTo-Json -Depth 12) + "`n"
    [System.IO.File]::WriteAllText((Join-Path $stagingDir "manifest.json"), $manifestJson, $utf8NoBom)
    [long]$unpackedBytes = 0
    foreach ($entry in $fileEntries) { $unpackedBytes += [long]$entry.size }
    $unpackedBytes += [long][System.Text.Encoding]::UTF8.GetByteCount($manifestJson)
    $unpackedMb = [long][System.Math]::Ceiling($unpackedBytes / 1000000.0)

    # ---- 5. Validate assembled staging image before publishing anything ----
    $verifier = Join-Path $repoRoot ".github\scripts\verify-image.ps1"
    if (-not (Test-Path -LiteralPath $verifier -PathType Leaf)) { Fail "verify-image.ps1 missing: $verifier" }
    & $verifier -ImageDir $stagingDir
    if ($LASTEXITCODE -ne 0) { Fail "verify-image.ps1 rejected the assembled image" }

    # ---- 6. Unsigned zip + SHA-256 sidecar + Wave 5b handoff metadata ----
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [System.IO.Compression.ZipFile]::CreateFromDirectory(
        $stagingDir,
        $zipStagingPath,
        [System.IO.Compression.CompressionLevel]::Optimal,
        $false
    )
    $zipHash = Get-FileSha256Hex $zipStagingPath
    $zipSize = (Get-Item -LiteralPath $zipStagingPath).Length
    [System.IO.File]::WriteAllText($sidecarStagingPath, ($zipHash + "  " + (Split-Path -Leaf $zipPath) + "`n"), $utf8NoBom)
    $handoff = [ordered]@{
        version = $Version
        file = (Split-Path -Leaf $zipPath)
        size = [long]$zipSize
        sha256 = $zipHash
    }
    [System.IO.File]::WriteAllText($handoffStagingPath, (($handoff | ConvertTo-Json) + "`n"), $utf8NoBom)

    # ---- 6b. OTA update payload zip (app/** only, forward slashes) + strict installed-updater gate ----
    Add-Type -AssemblyName System.IO.Compression
    $updateStream = [System.IO.File]::Open(
        $updateZipStagingPath,
        [System.IO.FileMode]::CreateNew,
        [System.IO.FileAccess]::ReadWrite,
        [System.IO.FileShare]::None
    )
    try {
        $updateArchive = [System.IO.Compression.ZipArchive]::new(
            $updateStream,
            [System.IO.Compression.ZipArchiveMode]::Create,
            $true
        )
        try {
            foreach ($rel in $stagedAppSorted) {
                if ($rel.Contains('\')) { Fail "app image file has a backslash path: $rel" }
                $entryName = "app/" + $rel
                $sourceFile = Join-Path $appDirStaged ($rel -replace '/', '\')
                $entry = $updateArchive.CreateEntry($entryName, [System.IO.Compression.CompressionLevel]::Optimal)
                $inputStream = [System.IO.File]::OpenRead($sourceFile)
                try {
                    $entryStream = $entry.Open()
                    try { $inputStream.CopyTo($entryStream) } finally { $entryStream.Dispose() }
                } finally {
                    $inputStream.Dispose()
                }
            }
        } finally {
            $updateArchive.Dispose()
        }
    } finally {
        $updateStream.Dispose()
    }
    if ((Get-Item -LiteralPath $updateZipStagingPath).Length -le 0) {
        Fail "update payload zip is empty"
    }
    $updateVerifier = Join-Path $repoRoot ".github\scripts\verify-update-payload.ps1"
    if (-not (Test-Path -LiteralPath $updateVerifier -PathType Leaf)) {
        Fail "verify-update-payload.ps1 missing: $updateVerifier"
    }
    & $updateVerifier -ZipPath $updateZipStagingPath -AppSourceDir $appDirStaged
    if ($LASTEXITCODE -ne 0) { Fail "verify-update-payload.ps1 rejected the update payload zip" }
    $updateZipHash = Get-FileSha256Hex $updateZipStagingPath
    $updateZipSize = (Get-Item -LiteralPath $updateZipStagingPath).Length
    [System.IO.File]::WriteAllText(
        $updateSidecarStagingPath,
        ($updateZipHash + "  " + (Split-Path -Leaf $updateZipPath) + "`n"),
        $utf8NoBom
    )
    $updateHandoff = [ordered]@{
        version = $Version
        file = (Split-Path -Leaf $updateZipPath)
        size = [long]$updateZipSize
        sha256 = $updateZipHash
        kind = "update-payload"
    }
    [System.IO.File]::WriteAllText(
        $updateHandoffStagingPath,
        (($updateHandoff | ConvertTo-Json) + "`n"),
        $utf8NoBom
    )

    # Publish: verify existing targets are plain, move staging into place, then remove old backup.
    if (Test-Path -LiteralPath $imageDir) {
        if (Test-IsReparse $imageDir) { Fail "refusing to replace link/reparse output: $imageDir" }
        Assert-PlainTreeNoReparse $imageDir
        if (Test-Path -LiteralPath $backupImageDir) { Fail "backup output path already exists: $backupImageDir" }
        [System.IO.Directory]::Move($imageDir, $backupImageDir)
    }
    try {
        [System.IO.Directory]::Move($stagingDir, $imageDir)
    } catch {
        if ((-not (Test-Path -LiteralPath $imageDir)) -and (Test-Path -LiteralPath $backupImageDir)) {
            [System.IO.Directory]::Move($backupImageDir, $imageDir)
        }
        throw
    }
    Publish-PlainFile $zipStagingPath $zipPath "release zip"
    Publish-PlainFile $sidecarStagingPath $sidecarPath "zip checksum sidecar"
    Publish-PlainFile $handoffStagingPath $handoffPath "Wave 5b handoff metadata"
    Publish-PlainFile $updateZipStagingPath $updateZipPath "update payload zip"
    Publish-PlainFile $updateSidecarStagingPath $updateSidecarPath "update zip checksum sidecar"
    Publish-PlainFile $updateHandoffStagingPath $updateHandoffPath "update payload handoff metadata"
    $setupDest = Join-Path $outRoot "xMusicSetup.exe"
    $setupStagingPath = Join-Path $outRoot ("." + $imageName + "." + $runId + ".xMusicSetup.exe")
    # Self-extracting WebView2 wizard: host exe + release ZIP + manifest JSON + trailing sizes/magic XMSETUP1
    # (read in place without unpacking to %TEMP% first). Double-click opens the interactive wizard; explicit
    # --install/--uninstall/--root arguments serve the release lifecycle gate and advanced/headless use.
    $stubBytes = [System.IO.File]::ReadAllBytes($wizardHostExe)
    $payloadManifest = '{"version":"' + $Version + '","sha256":"' + $zipHash + '","unpacked_mb":' + [string]$unpackedMb + '}'
    $payloadManifestBytes = $utf8NoBom.GetBytes($payloadManifest)
    $zipReader = [System.IO.File]::OpenRead($zipPath)
    $setupWriter = [System.IO.File]::Open($setupStagingPath, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
    try {
        $setupWriter.Write($stubBytes, 0, $stubBytes.Length)
        $zipReader.CopyTo($setupWriter)
        $setupWriter.Write($payloadManifestBytes, 0, $payloadManifestBytes.Length)
        $setupWriter.Write([System.BitConverter]::GetBytes([int64]$payloadManifestBytes.Length), 0, 8)
        $setupWriter.Write([System.BitConverter]::GetBytes([int64]$zipSize), 0, 8)
        $setupWriter.Write([System.Text.Encoding]::ASCII.GetBytes("XMSETUP1"), 0, 8)
        $setupWriter.Flush($true)
    } finally {
        $setupWriter.Dispose()
        $zipReader.Dispose()
    }
    Publish-PlainFile $setupStagingPath $setupDest "setup executable"
    if (Test-Path -LiteralPath $backupImageDir) {
        Assert-PlainTreeNoReparse $backupImageDir
        Remove-Item -LiteralPath $backupImageDir -Recurse -Force
    }
} catch {
    if ((Test-Path -LiteralPath $stagingDir) -and -not (Test-IsReparse $stagingDir)) {
        try { Remove-Item -LiteralPath $stagingDir -Recurse -Force } catch {}
    }
    foreach ($leftover in @(
        $zipStagingPath,
        $sidecarStagingPath,
        $handoffStagingPath,
        $updateZipStagingPath,
        $updateSidecarStagingPath,
        $updateHandoffStagingPath,
        (Join-Path $outRoot ("." + $imageName + "." + $runId + ".xMusicSetup.exe"))
    )) {
        if (Test-Path -LiteralPath $leftover -PathType Leaf) {
            try { [System.IO.File]::Delete($leftover) } catch {}
        }
    }
    throw
}

Write-Host "build-release: OK (unsigned dev layout)"
Write-Host "  image:  $imageDir"
Write-Host "  setup:  $(Join-Path $outRoot 'xMusicSetup.exe')"
Write-Host "  zip:    $zipPath ($zipSize bytes)"
Write-Host "  sha256: $zipHash"
Write-Host "  update: $updateZipPath ($updateZipSize bytes)"
Write-Host "  update sha256: $updateZipHash"
Write-Host "  manifest runtime.sha256: $runtimeHash"
Write-Host "  handoff: $handoffPath (Wave 5b signs latest.json externally; no signing performed here)"
Write-Host "  update handoff: $updateHandoffPath (publish latest.json for the update payload, not the full release zip)"
exit 0
