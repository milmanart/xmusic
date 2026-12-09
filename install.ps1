# xMusic setup: Python environment, dependencies, the vocal-removal model, a desktop shortcut.
# Run from the project folder:  powershell -ExecutionPolicy Bypass -File .\install.ps1
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
Set-Location $root

function Need($name, $winget) {
    if (-not (Get-Command $name -ErrorAction SilentlyContinue)) {
        Write-Host "Нужен $name. Установите: winget install $winget" -ForegroundColor Yellow
        return $false
    }
    return $true
}

$ok = (Need "ffmpeg" "Gyan.FFmpeg") -and (Need "deno" "DenoLand.Deno")
if (-not $ok) { Write-Host "Поставьте недостающее и запустите install.ps1 ещё раз."; exit 1 }

$py = $null
foreach ($v in "3.12", "3.13") { try { & py "-$v" -c "import sys" 2>$null; if ($LASTEXITCODE -eq 0) { $py = $v; break } } catch {} }
if (-not $py) { Write-Host "Нужен Python 3.12 или 3.13: winget install Python.Python.3.12" -ForegroundColor Yellow; exit 1 }

if (-not (Test-Path .venv)) { & py "-$py" -m venv .venv }
& .\.venv\Scripts\python.exe -m pip install --upgrade pip -q
& .\.venv\Scripts\python.exe -m pip install -r requirements.txt -q
if ($LASTEXITCODE -ne 0) { throw "pip install failed" }

# The model (56 MB, checked by SHA-256) is fetched by the app the first time «Без вокала» is switched on;
# do it now so the first switch-on is instant.
& .\.venv\Scripts\python.exe -c "from xmusic.separation.mdx import find_model, download_model; from xmusic.separation.models import MODELS, DEFAULT_MODEL; m = MODELS[DEFAULT_MODEL]; p = find_model(m) or download_model(m); print('model:', p)"

$desktop = [Environment]::GetFolderPath("Desktop")
$shell = New-Object -ComObject WScript.Shell
$lnk = $shell.CreateShortcut((Join-Path $desktop "xMusic.lnk"))
$lnk.TargetPath = Join-Path $root ".venv\Scripts\pythonw.exe"
$lnk.Arguments = "-m xmusic"
$lnk.WorkingDirectory = $root
$lnk.IconLocation = (Join-Path $root "xmusic\ui\xmusic.ico") + ",0"
$lnk.Description = "xMusic — YouTube Music для Windows"
$lnk.Save()
Write-Host "Готово: ярлык xMusic на рабочем столе." -ForegroundColor Green
