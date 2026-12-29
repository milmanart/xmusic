param(
    [Parameter(Mandatory = $true)][string]$ExePath,
    [string]$OutDir = "results",
    [int]$SmokeMs = 6000
)

$ErrorActionPreference = "Stop"

function Write-Summary([string[]]$Lines) {
    $Lines | Set-Content -Path (Join-Path $OutDir "windows-smoke-summary.txt") -Encoding utf8
    $Lines | ForEach-Object { Write-Host $_ }
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$stdoutPath = Join-Path $OutDir "smoke-stdout.log"
$stderrPath = Join-Path $OutDir "smoke-stderr.log"
$metricsPath = Join-Path $OutDir "smoke-metrics.json"
$screenshotPath = Join-Path $OutDir "smoke-screenshot.png"
$errorLogPath = Join-Path $OutDir "smoke-error.txt"

$proc = $null
$summary = [System.Collections.Generic.List[string]]::new()

try {
    if (-not (Test-Path $ExePath)) { throw "EXE not found: $ExePath" }
    Write-Host "Launching EXE: $ExePath (smoke ${SmokeMs}ms)"

    $proc = Start-Process -FilePath $ExePath `
        -ArgumentList "--smoke-exit-ms=$SmokeMs" `
        -WorkingDirectory (Split-Path -Parent $ExePath) `
        -RedirectStandardOutput $stdoutPath `
        -RedirectStandardError $stderrPath `
        -PassThru

    # Screenshot capture is best-effort: hosted Windows runners do not expose a usable interactive window
    # surface for every jpackage process, and the smoke gate is the app exit code + rendered-frame metrics.
    $windowHandle = [IntPtr]::Zero
    try {
        Add-Type -AssemblyName System.Drawing
        Add-Type @"
using System;
using System.Runtime.InteropServices;
using System.Text;
public static class XMusicWin32 {
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
    public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
    [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hWnd);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr hwnd, IntPtr hdcBlt, uint nFlags);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);

    private static IntPtr best;
    private static long bestScore;
    private static bool Callback(IntPtr hWnd, IntPtr lParam) {
        uint pid;
        GetWindowThreadProcessId(hWnd, out pid);
        if (pid != (uint)(int)lParam) return true;
        RECT r;
        if (!GetWindowRect(hWnd, out r)) return true;
        long w = r.Right - r.Left;
        long h = r.Bottom - r.Top;
        if (w <= 0 || h <= 0) return true;
        long score = w * h + (IsWindowVisible(hWnd) ? 1000000000L : 0);
        if (score > bestScore) { bestScore = score; best = hWnd; }
        return true;
    }
    public static IntPtr FindWindowForProcess(int processId) {
        best = IntPtr.Zero;
        bestScore = 0;
        EnumWindows(Callback, new IntPtr(processId));
        return best;
    }
    public static string Describe(IntPtr hWnd) {
        var sb = new StringBuilder(512);
        GetWindowText(hWnd, sb, sb.Capacity);
        RECT r;
        GetWindowRect(hWnd, out r);
        return "hwnd=" + hWnd + " visible=" + IsWindowVisible(hWnd) + " title='" + sb + "' rect=" + (r.Right - r.Left) + "x" + (r.Bottom - r.Top);
    }
}
"@
        $windowDeadline = (Get-Date).AddSeconds(30)
        while ((Get-Date) -lt $windowDeadline) {
            if ($proc.HasExited) { break }
            $windowHandle = [XMusicWin32]::FindWindowForProcess($proc.Id)
            if ($windowHandle -ne [IntPtr]::Zero) { break }
            Start-Sleep -Milliseconds 200
        }
        if ($windowHandle -ne [IntPtr]::Zero) {
            Write-Host "Found main window: $([XMusicWin32]::Describe($windowHandle))"
            Start-Sleep -Milliseconds 800
            $rect = New-Object XMusicWin32+RECT
            if ([XMusicWin32]::GetWindowRect($windowHandle, [ref]$rect)) {
                $width = $rect.Right - $rect.Left
                $height = $rect.Bottom - $rect.Top
                Write-Host "Main window handle=$windowHandle rect=${width}x${height} at ($($rect.Left),$($rect.Top))"
                if ($width -gt 0 -and $height -gt 0) {
                    $bmp = New-Object System.Drawing.Bitmap($width, $height)
                    $graphics = [System.Drawing.Graphics]::FromImage($bmp)
                    try {
                        $hdc = $graphics.GetHdc()
                        $captured = $false
                        try { $captured = [XMusicWin32]::PrintWindow($windowHandle, $hdc, 2) } finally { $graphics.ReleaseHdc($hdc) }
                        if (-not $captured) {
                            Write-Warning "PrintWindow returned false; falling back to CopyFromScreen"
                            $graphics.CopyFromScreen($rect.Left, $rect.Top, 0, 0, (New-Object System.Drawing.Size($width, $height)))
                        }
                        $bmp.Save($screenshotPath, [System.Drawing.Imaging.ImageFormat]::Png)
                    } finally {
                        $graphics.Dispose()
                        $bmp.Dispose()
                    }
                }
            }
        } else {
            Write-Warning "No top-level window for pid=$($proc.Id) was observed; skipping screenshot"
        }
    } catch {
        Write-Warning "Screenshot capture skipped: $_"
    }

    if (-not $proc.WaitForExit(30000)) {
        try { $proc.Kill($true) } catch { try { $proc.Kill() } catch {} }
        throw "EXE did not exit within 30s after smoke run"
    }
    $exitCode = $proc.ExitCode
    Write-Host "EXE exit code: $exitCode"
    $summary.Add("EXE=$ExePath")
    $summary.Add("EXIT_CODE=$exitCode")
    if ($exitCode -ne 0) {
        $stderr = if (Test-Path $stderrPath) { Get-Content $stderrPath -Raw -ErrorAction SilentlyContinue } else { "" }
        if ($null -eq $stderr) { $stderr = "" }
        throw "EXE exited with code $exitCode; stderr tail: $($stderr.Substring([Math]::Max(0, $stderr.Length - 1500)))"
    }

    $stdout = if (Test-Path $stdoutPath) { Get-Content $stdoutPath -ErrorAction SilentlyContinue } else { @() }
    $jsonLine = $stdout | Where-Object { $_ -match '^\s*\{"event":"xmusic\.desktop\.smoke"' } | Select-Object -Last 1
    if (-not $jsonLine) {
        throw "Smoke metrics JSON line not found in stdout: $stdoutPath"
    }
    $metrics = $jsonLine | ConvertFrom-Json
    $metrics | ConvertTo-Json -Depth 8 | Set-Content -Path $metricsPath -Encoding utf8
    if ($metrics.event -ne "xmusic.desktop.smoke") { throw "Unexpected smoke event: $($metrics.event)" }
    if ($null -eq $metrics.firstFrameMs -or $metrics.firstFrameMs -lt 0) { throw "Invalid firstFrameMs in smoke metrics" }
    if (-not $metrics.pid) { throw "Missing pid in smoke metrics" }
    if ($metrics.audioEngine -ne "Ready") {
        throw "Smoke finished without a ready native audio engine (audioEngine=$($metrics.audioEngine), xcore=$($metrics.xcoreVersion))"
    }
    if (-not ($metrics.xcoreVersion -match '^xcore\s+\d')) {
        throw "Smoke metrics carry no valid xcore version: $($metrics.xcoreVersion)"
    }
    Write-Host ("Smoke metrics: event={0} pid={1} firstFrameMs={2} audioEngine={3} xcore={4}" -f `
        $metrics.event, $metrics.pid, $metrics.firstFrameMs, $metrics.audioEngine, $metrics.xcoreVersion)
    $summary.Add("EVENT=$($metrics.event)")
    $summary.Add("FIRST_FRAME_MS=$($metrics.firstFrameMs)")
    $summary.Add("AUDIO_ENGINE=$($metrics.audioEngine)")
    $summary.Add("XCORE_VERSION=$($metrics.xcoreVersion)")

    if (Test-Path $screenshotPath) {
        $length = (Get-Item $screenshotPath).Length
        if ($length -ge 5000) {
            $summary.Add("SCREENSHOT=$screenshotPath ($length bytes)")
        } else {
            Write-Warning "Screenshot is unexpectedly small ($length bytes); continuing without it"
            $summary.Add("SCREENSHOT=SKIPPED (too small)")
        }
    } else {
        Write-Warning "Application screenshot was not captured; continuing (best-effort)"
        $summary.Add("SCREENSHOT=SKIPPED")
    }

    $summary.Add("RESULT=PASS")
    Write-Summary $summary
    exit 0
} catch {
    $message = "$_"
    $summary.Add("RESULT=FAIL")
    $summary.Add("ERROR=$message")
    $message | Set-Content -Path $errorLogPath -Encoding utf8
    try { Write-Summary $summary } catch {}
    Write-Error $message
    exit 1
} finally {
    if ($null -ne $proc -and -not $proc.HasExited) {
        try { $proc.Kill($true) } catch { try { $proc.Kill() } catch {} }
    }
}
