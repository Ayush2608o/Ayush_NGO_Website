Write-Host "===================================================" -ForegroundColor Cyan
Write-Host "    Starting Asha Foundation Java Backend" -ForegroundColor Green
Write-Host "===================================================" -ForegroundColor Cyan

$driverDirectory = Join-Path $env:USERPROFILE ".ayush-ngo-data\drivers"
$sqliteJar = Join-Path $driverDirectory "sqlite-jdbc-3.54.1.0.jar"
$slf4jJar = Join-Path $driverDirectory "slf4j-api-2.0.17.jar"
New-Item -ItemType Directory -Force -Path $driverDirectory | Out-Null
if (-not (Test-Path $sqliteJar)) {
    Write-Host "Downloading SQLite database driver (first run only)..." -ForegroundColor Yellow
    Invoke-WebRequest -Uri "https://repo.maven.apache.org/maven2/org/xerial/sqlite-jdbc/3.54.1.0/sqlite-jdbc-3.54.1.0.jar" -OutFile $sqliteJar
}
if (-not (Test-Path $slf4jJar)) {
    Invoke-WebRequest -Uri "https://repo.maven.apache.org/maven2/org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar" -OutFile $slf4jJar
}

if (-not (Test-Path "bin")) {
    New-Item -ItemType Directory -Path "bin" | Out-Null
}

Write-Host "Compiling Java Backend (backend/NgoServer.java)..." -ForegroundColor Yellow
& javac -encoding UTF-8 -d bin backend\NgoServer.java

if ($LASTEXITCODE -eq 0) {
    Write-Host "Compilation successful!" -ForegroundColor Green
    Write-Host "Starting NgoServer on http://localhost:8085 ..." -ForegroundColor Cyan
    if (-not $env:PORT) { $env:PORT = "8085" }
    if (-not $env:FRONTEND_ORIGIN) { $env:FRONTEND_ORIGIN = "http://localhost:8085" }
    & java -cp "bin;$sqliteJar;$slf4jJar" backend.NgoServer
} else {
    Write-Host "Compilation failed. Install JDK 17+ and make sure javac is on PATH." -ForegroundColor Red
    exit $LASTEXITCODE
}
