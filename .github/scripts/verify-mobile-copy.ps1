param(
    [string]$RepoRoot = "."
)

$ErrorActionPreference = "Stop"
$manifestPath = Join-Path $RepoRoot "tools/upstream-manifest.json"
$manifest = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
$entries = @($manifest.entries)
$copy = @($entries | Where-Object { $_.mode -eq "copy" })
$failures = 0
$upstreamRoot = Join-Path $RepoRoot "old/xmusic-mobile"

foreach ($e in $copy) {
    $up = Join-Path $upstreamRoot $e.upstream
    $tg = Join-Path $RepoRoot $e.target
    if (-not (Test-Path -LiteralPath $up -PathType Leaf)) {
        Write-Host ("MISSING upstream: " + $e.upstream)
        $failures++
        continue
    }
    if (-not (Test-Path -LiteralPath $tg -PathType Leaf)) {
        Write-Host ("MISSING target: " + $e.target)
        $failures++
        continue
    }
    $hu = (Get-FileHash -LiteralPath $up -Algorithm SHA256).Hash.ToLowerInvariant()
    $ht = (Get-FileHash -LiteralPath $tg -Algorithm SHA256).Hash.ToLowerInvariant()
    # Raw byte identity (independent of the EOL-normalized hashes checked by sync-mobile.ps1).
    if ($hu -ne $ht) {
        Write-Host ("COPY BYTES DIFFER: " + $e.target)
        $failures++
    }
}

if ($entries.Count -ne 114 -or $copy.Count -ne 73) {
    Write-Host ("Unexpected manifest inventory: entries=" + $entries.Count + " copy=" + $copy.Count)
    exit 1
}
if ($failures -ne 0) {
    Write-Host ("Mobile copy verification FAILED: " + $failures + " problem(s)")
    exit 1
}
Write-Host ("Mobile copy verification PASS: 114 entries, 73 byte-identical copies")
exit 0
