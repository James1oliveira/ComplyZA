# Starts Comply ZA on this laptop: checks PostgreSQL, starts Ollama if needed, then runs the app.
# Run from anywhere:   powershell -ExecutionPolicy Bypass -File "<path to project>\start-local.ps1"
# Stop the app with Ctrl+C. Ollama keeps running in its own minimised window.

Set-Location $PSScriptRoot   # always run from the project folder, wherever this was started

# 1. PostgreSQL (normally starts with Windows)
$pg = Get-Service -Name "postgresql*" -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $pg) {
    Write-Host "PostgreSQL service not found. Is PostgreSQL installed?" -ForegroundColor Red
    exit 1
}
if ($pg.Status -ne "Running") {
    Write-Host "Starting $($pg.Name)..."
    try {
        Start-Service $pg.Name -ErrorAction Stop
    } catch {
        Write-Host "Could not start PostgreSQL. Open PowerShell as Administrator and run: Start-Service $($pg.Name)" -ForegroundColor Red
        exit 1
    }
}
Write-Host "PostgreSQL: running" -ForegroundColor Green

# 2. Ollama (does not start on its own after a restart)
function Test-Ollama {
    try {
        $r = Invoke-WebRequest -Uri "http://127.0.0.1:11434" -UseBasicParsing -TimeoutSec 2
        return $r.StatusCode -eq 200
    } catch {
        return $false
    }
}
if (-not (Test-Ollama)) {
    Write-Host "Starting Ollama..."
    Start-Process -FilePath "ollama" -ArgumentList "serve" -WindowStyle Minimized
    $waited = 0
    while (-not (Test-Ollama) -and $waited -lt 30) {
        Start-Sleep -Seconds 1
        $waited++
    }
    if (-not (Test-Ollama)) {
        Write-Host "Ollama did not start. Try starting it from the Start menu." -ForegroundColor Red
        exit 1
    }
}
Write-Host "Ollama: running" -ForegroundColor Green

# 3. The app
Write-Host "Starting Comply ZA. When you see 'Started ComplyZaApplication', open http://localhost:8080"
mvn spring-boot:run
