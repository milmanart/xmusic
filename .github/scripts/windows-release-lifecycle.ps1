param(
    [string]$DistDir = "dist\windows",
    [string]$FirstVersion = "0.6.0",
    [string]$SecondVersion = "0.6.3",
    [string]$ResultsDir = "results\release-lifecycle"
)

# Disposable Windows release lifecycle gate: extracted ZIP verification, launcher smoke through xMusic.exe,
# shipped xMusicSetup.exe install -> upgrade -> separate confirmation, malformed/partial fixtures, quiet
# uninstall through Uninstall xMusic.exe (self-removal helper) and a confirmed-wipe uninstall. Never touches
# repository old/ or tools/.

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = [System.IO.Path]::GetFullPath((Join-Path $scriptDir "..\.."))

function Fail([string]$Message) { throw "release-lifecycle: $Message" }

# Prefer PowerShell 7 for the smoke helper: Windows PowerShell 5.1 returns a null ExitCode on some
# Start-Process -PassThru handles, while pwsh exposes the real launcher exit code.
$smokeHost = (Get-Command pwsh.exe -ErrorAction SilentlyContinue | Select-Object -First 1)
if ($null -eq $smokeHost) { $smokeHost = (Get-Command pwsh -ErrorAction SilentlyContinue | Select-Object -First 1) }
if ($null -eq $smokeHost) { $smokeHost = (Get-Command powershell.exe -ErrorAction SilentlyContinue | Select-Object -First 1) }
if ($null -eq $smokeHost) { Fail "no PowerShell host found for smoke helper" }

function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { Fail $Message }
}

function Wait-For([scriptblock]$Condition, [int]$TimeoutSeconds, [string]$Label) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $Condition) { return }
        Start-Sleep -Milliseconds 250
    }
    Fail "timed out waiting for $Label"
}

function Read-Current([string]$Root) {
    $path = Join-Path $Root "current.json"
    Assert-True (Test-Path -LiteralPath $path -PathType Leaf) "current.json missing: $path"
    return (Get-Content -LiteralPath $path -Raw | ConvertFrom-Json)
}

function Invoke-GuiWait([string]$FilePath, [string[]]$Arguments) {
    # The shipped setup/uninstaller is a Windows GUI-subsystem executable (WinExe). PowerShell's call operator
    # returns before a GUI process exits, so use Start-Process -Wait and expose its real exit code.
    $quoted = @()
    foreach ($a in $Arguments) {
        if ($a -match '[\s"]') { $quoted += '"' + ($a -replace '"', '\"') + '"' } else { $quoted += $a }
    }
    $p = Start-Process -FilePath $FilePath -ArgumentList $quoted -Wait -PassThru
    if ($null -eq $p -or $null -eq $p.ExitCode) { Fail "could not launch $FilePath" }
    $global:LASTEXITCODE = $p.ExitCode
}

function Invoke-VerifyImage([string]$ImageDir, [bool]$ExpectOk) {
    $verify = Join-Path $repoRoot ".github\scripts\verify-image.ps1"
    $output = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $verify -ImageDir $ImageDir 2>&1 | Out-String
    $code = $LASTEXITCODE
    if ($ExpectOk) {
        Assert-True ($code -eq 0) "verify-image rejected valid image ${ImageDir}: $output"
    } else {
        Assert-True ($code -ne 0) "verify-image unexpectedly accepted malformed/partial image ${ImageDir}"
    }
}

function Invoke-VerifyUpdatePayload([string]$UpdateZipPath, [string]$AppSourceDir) {
    $verify = Join-Path $repoRoot ".github\scripts\verify-update-payload.ps1"
    Assert-True (Test-Path -LiteralPath $verify -PathType Leaf) "verify-update-payload.ps1 missing: $verify"
    $output = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $verify -ZipPath $UpdateZipPath -AppSourceDir $AppSourceDir 2>&1 | Out-String
    $code = $LASTEXITCODE
    Assert-True ($code -eq 0) "verify-update-payload rejected OTA payload ${UpdateZipPath}: $output"
}

$distRoot = if ([System.IO.Path]::IsPathRooted($DistDir)) { $DistDir } else { Join-Path $repoRoot $DistDir }
$resultsRoot = if ([System.IO.Path]::IsPathRooted($ResultsDir)) { $ResultsDir } else { Join-Path $repoRoot $ResultsDir }
New-Item -ItemType Directory -Force -Path $resultsRoot | Out-Null
$workRoot = Join-Path $resultsRoot "work"
if (Test-Path -LiteralPath $workRoot) {
    if (Test-Path -LiteralPath $workRoot -PathType Container) {
        Remove-Item -LiteralPath $workRoot -Recurse -Force
    } else {
        Remove-Item -LiteralPath $workRoot -Force
    }
}
New-Item -ItemType Directory -Force -Path $workRoot | Out-Null

$firstZip = Join-Path $distRoot ("xMusic-" + $FirstVersion + "-win-x64.zip")
$secondZip = Join-Path $distRoot ("xMusic-" + $SecondVersion + "-win-x64.zip")
$firstUpdateZip = Join-Path $distRoot ("xMusic-" + $FirstVersion + "-win-x64-update.zip")
$secondUpdateZip = Join-Path $distRoot ("xMusic-" + $SecondVersion + "-win-x64-update.zip")
$setupExe = Join-Path $distRoot "xMusicSetup.exe"
Assert-True (Test-Path -LiteralPath $firstZip -PathType Leaf) "first release zip missing: $firstZip"
Assert-True (Test-Path -LiteralPath $secondZip -PathType Leaf) "second release zip missing: $secondZip"
Assert-True (Test-Path -LiteralPath $firstUpdateZip -PathType Leaf) "first OTA update payload zip missing: $firstUpdateZip"
Assert-True (Test-Path -LiteralPath $secondUpdateZip -PathType Leaf) "second OTA update payload zip missing: $secondUpdateZip"
Assert-True (Test-Path -LiteralPath $setupExe -PathType Leaf) "xMusicSetup.exe missing: $setupExe"

$image1 = Join-Path $workRoot "image-first"
$image2 = Join-Path $workRoot "image-second"
Expand-Archive -LiteralPath $firstZip -DestinationPath $image1 -Force
Expand-Archive -LiteralPath $secondZip -DestinationPath $image2 -Force
Assert-True (Test-Path -LiteralPath (Join-Path $image1 "runtime\bin\javaw.exe") -PathType Leaf) "extracted release lacks runtime/bin/javaw.exe"
Assert-True (Test-Path -LiteralPath (Join-Path $image1 "Uninstall xMusic.exe") -PathType Leaf) "extracted release lacks Uninstall xMusic.exe"
Assert-True (Test-Path -LiteralPath (Join-Path $image1 "xmusic-install.json") -PathType Leaf) "extracted release lacks ownership marker"
Invoke-VerifyImage $image1 $true
Invoke-VerifyImage $image2 $true
# OTA compatibility gate (installed 0.6.1 SafeZipExtractor rules): only app/**, forward slashes, relative
# jvmArgs with all classpath jars/natives, no root manifest/current/runtime/versions, exact app-image match.
Invoke-VerifyUpdatePayload $firstUpdateZip (Join-Path $image1 ("versions\" + $FirstVersion + "\app"))
Invoke-VerifyUpdatePayload $secondUpdateZip (Join-Path $image2 ("versions\" + $SecondVersion + "\app"))

# 1. Launcher smoke through the shipped xMusic.exe (verifies explicit std handle forwarding / stdout metrics).
# Use a separate extracted copy: launching creates the lock file, while install source validation expects the
# pristine release inventory.
$smokeScript = Join-Path $repoRoot ".github\scripts\windows-smoke.ps1"
$portableSmokeRoot = Join-Path $workRoot "portable-smoke"
Expand-Archive -LiteralPath $firstZip -DestinationPath $portableSmokeRoot -Force
& $smokeHost.Source -NoProfile -ExecutionPolicy Bypass -File $smokeScript `
    -ExePath (Join-Path $portableSmokeRoot "xMusic.exe") `
    -OutDir (Join-Path $resultsRoot "smoke-portable") `
    -SmokeMs 3000
Assert-True ($LASTEXITCODE -eq 0) "portable xMusic.exe smoke failed"

# 2. Fresh install through xMusicSetup.exe (shell hooks + legacy migration via desktop CLI).
$installRoot = Join-Path $workRoot "installed"
$legacySource = Join-Path $workRoot "legacy-xMusic"
$migratedProfile = Join-Path $workRoot "migrated-profile"
New-Item -ItemType Directory -Force -Path $legacySource | Out-Null
[System.IO.File]::WriteAllText((Join-Path $legacySource "prefs.json"), '{"theme":"legacy"}')
Invoke-GuiWait -FilePath $setupExe -Arguments @("--install", $image1, "--root", $installRoot, "--version", $FirstVersion,
    "--shortcuts", "startmenu", "--migrate-legacy", $legacySource, "--profile", $migratedProfile,
    "--consent", "--wipe-legacy", "--confirm-wipe-legacy", "--backup-id", "lifecycle-backup")
Assert-True ($LASTEXITCODE -eq 0) "xMusicSetup.exe install failed"
$backupManifest = Join-Path $migratedProfile "legacy-backup\lifecycle-backup\legacy-backup-manifest.json"
$backupPrefs = Join-Path $migratedProfile "legacy-backup\lifecycle-backup\prefs.json"
Assert-True (Test-Path -LiteralPath $backupManifest -PathType Leaf) "legacy migration backup manifest missing"
Assert-True (Test-Path -LiteralPath $backupPrefs -PathType Leaf) "legacy migration backup file missing"
Assert-True (-not (Test-Path -LiteralPath $legacySource)) "confirmed legacy wipe did not remove source through shipped entry point"
Assert-True (Test-Path -LiteralPath (Join-Path $installRoot "xMusic.exe") -PathType Leaf) "installed xMusic.exe missing"
Assert-True (Test-Path -LiteralPath (Join-Path $installRoot "runtime\bin\javaw.exe") -PathType Leaf) "installed runtime/bin/javaw.exe missing"
Assert-True (Test-Path -LiteralPath (Join-Path $installRoot "xmusic-install.json") -PathType Leaf) "installed ownership marker missing"
$state1 = Read-Current $installRoot
Assert-True ($state1.version -eq $FirstVersion) "fresh install state version mismatch: $($state1.version)"
Assert-True (-not $state1.pending) "fresh install must not be pending"
$uninstallKey = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic"
Assert-True (Test-Path -LiteralPath $uninstallKey) "install did not register HKCU uninstall key"
$reg = Get-ItemProperty -LiteralPath $uninstallKey
Assert-True ($reg.InstallLocation -ieq $installRoot) "registered InstallLocation mismatch: $($reg.InstallLocation)"

& $smokeHost.Source -NoProfile -ExecutionPolicy Bypass -File $smokeScript `
    -ExePath (Join-Path $installRoot "xMusic.exe") `
    -OutDir (Join-Path $resultsRoot "smoke-installed") `
    -SmokeMs 3000
Assert-True ($LASTEXITCODE -eq 0) "installed xMusic.exe smoke failed"

# 3. Upgrade through xMusicSetup.exe (pending upgrade preserves last confirmed version).
Invoke-GuiWait -FilePath $setupExe -Arguments @("--install", $image2, "--root", $installRoot, "--version", $SecondVersion, "--shortcuts", "startmenu")
Assert-True ($LASTEXITCODE -eq 0) "xMusicSetup.exe upgrade failed"
$state2 = Read-Current $installRoot
Assert-True ($state2.version -eq $SecondVersion) "upgrade state version mismatch: $($state2.version)"
Assert-True ($state2.previous -eq $FirstVersion) "upgrade previous version mismatch: $($state2.previous)"
Assert-True ($state2.pending) "upgrade must be pending until confirmed"
Assert-True (Test-Path -LiteralPath (Join-Path $installRoot ("versions\" + $FirstVersion)) -PathType Container) "upgrade pruned confirmed previous version"
Assert-True (Test-Path -LiteralPath (Join-Path $installRoot ("versions\" + $SecondVersion)) -PathType Container) "upgrade target version missing"

# 4. Separate confirmation check through the shipped launcher (smoke intentionally does not confirm).
$confirmOut = Join-Path $resultsRoot "confirm-stdout.log"
$confirmErr = Join-Path $resultsRoot "confirm-stderr.log"
$confirm = Start-Process -FilePath (Join-Path $installRoot "xMusic.exe") `
    -ArgumentList @("--xmusic-confirm-and-exit", "--expect-version", $SecondVersion) `
    -WorkingDirectory $installRoot `
    -RedirectStandardOutput $confirmOut `
    -RedirectStandardError $confirmErr `
    -PassThru
if (-not $confirm.WaitForExit(30000)) {
    try { $confirm.Kill($true) } catch {}
    Fail "launcher confirmation command timed out"
}
Assert-True ($confirm.ExitCode -eq 0) "launcher confirmation exited with $($confirm.ExitCode): $(Get-Content -LiteralPath $confirmErr -Raw -ErrorAction SilentlyContinue)"
$state3 = Read-Current $installRoot
Assert-True (-not $state3.pending) "confirmation did not clear pending"
Assert-True ($state3.tries -eq 0) "confirmation did not clear tries"

# 4b. Real OTA payload applied to a copy of the installed release layout (no root launcher promotion), then
#     confirmed and launched through the shipped launcher - this is the exact layout DesktopUpdater creates.
$otaRoot = Join-Path $workRoot "ota-installed-copy"
New-Item -ItemType Directory -Force -Path $otaRoot | Out-Null
Copy-Item -Path (Join-Path $image1 "*") -Destination $otaRoot -Recurse -Force
$otaPayloadStage = Join-Path $workRoot "ota-payload-stage"
New-Item -ItemType Directory -Force -Path $otaPayloadStage | Out-Null
Expand-Archive -LiteralPath $secondUpdateZip -DestinationPath $otaPayloadStage -Force
Assert-True (Test-Path -LiteralPath (Join-Path $otaPayloadStage "app\jvmArgs.txt") -PathType Leaf) "OTA update payload lacks app/jvmArgs.txt after extraction"
Assert-True (-not (Test-Path -LiteralPath (Join-Path $otaPayloadStage "manifest.json"))) "OTA update payload must not contain root manifest.json"
Assert-True (-not (Test-Path -LiteralPath (Join-Path $otaPayloadStage "current.json"))) "OTA update payload must not contain root current.json"
Assert-True (-not (Test-Path -LiteralPath (Join-Path $otaPayloadStage "xMusic.exe"))) "OTA update payload must not contain root xMusic.exe"
$otaVersionDir = Join-Path $otaRoot ("versions\" + $SecondVersion)
New-Item -ItemType Directory -Force -Path $otaVersionDir | Out-Null
Move-Item -LiteralPath (Join-Path $otaPayloadStage "app") -Destination (Join-Path $otaVersionDir "app")
$otaCurrentJson = '{"version":"' + $SecondVersion + '","previous":"' + $FirstVersion +
    '","pending":true,"tries":0,"started_at":0,"rolledBackFrom":""}' + "`n"
[System.IO.File]::WriteAllText((Join-Path $otaRoot "current.json"), $otaCurrentJson, (New-Object System.Text.UTF8Encoding($false)))
$otaConfirmOut = Join-Path $resultsRoot "ota-confirm-stdout.log"
$otaConfirmErr = Join-Path $resultsRoot "ota-confirm-stderr.log"
$otaConfirm = Start-Process -FilePath (Join-Path $otaRoot "xMusic.exe") `
    -ArgumentList @("--xmusic-confirm-and-exit", "--expect-version", $SecondVersion) `
    -WorkingDirectory $otaRoot `
    -RedirectStandardOutput $otaConfirmOut `
    -RedirectStandardError $otaConfirmErr `
    -PassThru
if (-not $otaConfirm.WaitForExit(30000)) {
    try { $otaConfirm.Kill($true) } catch {}
    Fail "OTA payload launcher confirmation command timed out"
}
Assert-True ($otaConfirm.ExitCode -eq 0) "OTA payload launcher confirmation exited with $($otaConfirm.ExitCode): $(Get-Content -LiteralPath $otaConfirmErr -Raw -ErrorAction SilentlyContinue)"
$stateOta = Read-Current $otaRoot
Assert-True ($stateOta.version -eq $SecondVersion) "OTA payload version mismatch: $($stateOta.version)"
Assert-True (-not $stateOta.pending) "OTA payload confirmation did not clear pending"
& $smokeHost.Source -NoProfile -ExecutionPolicy Bypass -File $smokeScript `
    -ExePath (Join-Path $otaRoot "xMusic.exe") `
    -OutDir (Join-Path $resultsRoot "smoke-ota-updated") `
    -SmokeMs 3000
Assert-True ($LASTEXITCODE -eq 0) "smoke launch of OTA-updated installed layout failed"

# 5. Malformed/partial activation fixtures are rejected fail-closed.
$badImage = Join-Path $workRoot "bad-image"
New-Item -ItemType Directory -Force -Path $badImage | Out-Null
Copy-Item -Path (Join-Path $image1 "*") -Destination $badImage -Recurse -Force
$firstJar = Get-ChildItem -LiteralPath (Join-Path $badImage ("versions\" + $FirstVersion + "\app\lib")) -Filter "*.jar" |
    Select-Object -First 1
Assert-True ($null -ne $firstJar) "release app has no classpath jar fixture"
Remove-Item -LiteralPath $firstJar.FullName -Force
Invoke-VerifyImage $badImage $false
$badRoot = Join-Path $workRoot "bad-install"
Invoke-GuiWait -FilePath $setupExe -Arguments @("--install", $badImage, "--root", $badRoot, "--version", $FirstVersion, "--shortcuts", "startmenu")
Assert-True ($LASTEXITCODE -ne 0) "installer accepted a partial release image missing a classpath jar"
Assert-True (-not (Test-Path -LiteralPath (Join-Path $badRoot "current.json"))) "failed partial install activated current.json"
$badManifest = Join-Path $workRoot "bad-manifest-image"
New-Item -ItemType Directory -Force -Path $badManifest | Out-Null
Copy-Item -Path (Join-Path $image1 "*") -Destination $badManifest -Recurse -Force
Set-Content -LiteralPath (Join-Path $badManifest "manifest.json") -Value "null" -Encoding Ascii
Invoke-VerifyImage $badManifest $false
Invoke-GuiWait -FilePath $setupExe -Arguments @("--install", $badManifest, "--root", $badRoot, "--version", $FirstVersion, "--shortcuts", "startmenu")
Assert-True ($LASTEXITCODE -ne 0) "installer accepted a malformed null manifest"

# 6. Quiet uninstall through shipped Uninstall xMusic.exe (self-removal helper outside the running uninstaller).
$uninstaller = Join-Path $installRoot "Uninstall xMusic.exe"
$startMenuLnk = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\xMusic.lnk"
Invoke-GuiWait -FilePath $uninstaller -Arguments @("--uninstall", "--quiet", "--root", $installRoot, "--shortcuts", "startmenu")
Assert-True ($LASTEXITCODE -eq 0) "silent uninstall wrapper launch failed"
Wait-For { -not (Test-Path -LiteralPath $installRoot) } 90 "install root removal by self-removal helper"
Wait-For { -not (Test-Path -LiteralPath $uninstallKey) } 30 "HKCU uninstall key removal"
Wait-For { -not (Test-Path -LiteralPath $startMenuLnk) } 15 "start menu shortcut removal"

# 7. Confirmed wipe through shipped Uninstall xMusic.exe limited to a recognized profile directory.
$installRoot2 = Join-Path $workRoot "installed-wipe"
Invoke-GuiWait -FilePath $setupExe -Arguments @("--install", $image1, "--root", $installRoot2, "--version", $FirstVersion, "--shortcuts", "startmenu")
Assert-True ($LASTEXITCODE -eq 0) "second install for wipe lifecycle failed"
$profileRoot = Join-Path $env:LOCALAPPDATA "xMusic-Unified"
if (Test-Path -LiteralPath $profileRoot) {
    Fail "refusing to run confirmed-wipe lifecycle against an existing profile: $profileRoot"
}
New-Item -ItemType Directory -Force -Path $profileRoot | Out-Null
$probe = Join-Path $profileRoot "wipe-lifecycle-probe.txt"
[System.IO.File]::WriteAllText($probe, "probe")
$uninstaller2 = Join-Path $installRoot2 "Uninstall xMusic.exe"
Invoke-GuiWait -FilePath $uninstaller2 -Arguments @("--uninstall", "--quiet", "--root", $installRoot2,
    "--wipe", "--confirm-wipe", "--user-data", $profileRoot, "--shortcuts", "startmenu")
Assert-True ($LASTEXITCODE -eq 0) "confirmed wipe uninstall wrapper launch failed"
Wait-For { -not (Test-Path -LiteralPath $installRoot2) } 90 "wipe install root removal"
Wait-For { -not (Test-Path -LiteralPath $profileRoot) } 30 "confirmed profile wipe"
Wait-For { -not (Test-Path -LiteralPath $uninstallKey) } 30 "HKCU uninstall key removal after wipe"

# 8. Double-click/self-contained installer path: no --install argument; embedded ZIP installs and stays
#    installed. --no-launch is test-only so CI does not start a GUI app; default user flow launches xMusic.exe.
$selfRoot = Join-Path $workRoot "self-embedded-install"
Invoke-GuiWait -FilePath $setupExe -Arguments @("--root", $selfRoot, "--shortcuts", "startmenu", "--no-launch")
Assert-True ($LASTEXITCODE -eq 0) "self-extracting xMusicSetup.exe install failed"
$stateSelf = Read-Current $selfRoot
Assert-True ($stateSelf.version -eq $SecondVersion) "self-extracting install version mismatch: $($stateSelf.version)"
Assert-True (Test-Path -LiteralPath (Join-Path $selfRoot "xMusic.exe") -PathType Leaf) "self-extracting install lacks xMusic.exe"
Assert-True (Test-Path -LiteralPath (Join-Path $selfRoot ("versions\" + $SecondVersion + "\app\jvmArgs.txt")) -PathType Leaf) "self-extracting install lacks app image"
$uninstallerSelf = Join-Path $selfRoot "Uninstall xMusic.exe"
Invoke-GuiWait -FilePath $uninstallerSelf -Arguments @("--uninstall", "--quiet", "--root", $selfRoot, "--shortcuts", "startmenu")
Assert-True ($LASTEXITCODE -eq 0) "self-extracting test uninstall failed"
Wait-For { -not (Test-Path -LiteralPath $selfRoot) } 90 "self-extracting test install root removal"
Wait-For { -not (Test-Path -LiteralPath $uninstallKey) } 30 "HKCU uninstall key removal after self-extracting test"

Write-Host "release-lifecycle: OK (install, launch smoke, upgrade, confirmation, OTA payload confirm+smoke, malformed/partial fixtures, quiet uninstall, confirmed wipe, self-extracting installer)"
exit 0
