param(
    [ValidateRange(1024, 65535)][int]$Port = 8766,
    [ValidateRange(1024, 65535)][int]$VisionPort = 8765
)

$ErrorActionPreference = 'Stop'
$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
if (!$env:CAMPUS_DATABASE_URL) {
    throw 'Set CAMPUS_DATABASE_URL to a local PostgreSQL development database.'
}
if ($Port -eq $VisionPort) { throw 'Use separate ports for Go and the AI service.' }

$python = Join-Path $project '.venv\Scripts\python.exe'
if (!(Test-Path -LiteralPath $python)) {
    $python = (Get-Command python.exe -ErrorAction Stop).Source
}
$go = (Get-Command go.exe -ErrorAction Stop).Source
$env:CAMPUS_DATA_DIR = Join-Path $project 'instance\postgres-dev'
$env:CAMPUS_MEDIA_DIR = Join-Path $env:CAMPUS_DATA_DIR 'media'
$env:CAMPUS_GO_BIND = "127.0.0.1:$Port"
$env:CAMPUS_VISION_DEV_PORT = "$VisionPort"
$env:CAMPUS_VISION_URL = "http://127.0.0.1:$VisionPort"
$env:CAMPUS_SECURE_COOKIE = '0'
$env:CAMPUS_ACCEL_MEDIA = '0'
$env:CAMPUS_DISABLE_DEFAULT_ADMIN = '1'

$random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try {
    $bytes = New-Object byte[] 32
    $random.GetBytes($bytes)
    $env:CAMPUS_VISION_KEY = [Convert]::ToBase64String($bytes)
} finally {
    $random.Dispose()
}

New-Item -ItemType Directory -Force -Path $env:CAMPUS_MEDIA_DIR | Out-Null
$binary = Join-Path $env:CAMPUS_DATA_DIR 'campuscats-dev.exe'
$vision = $null
Push-Location -LiteralPath $project
try {
    & $python -B server/migrate_postgres.py --init
    if ($LASTEXITCODE) { throw 'Could not initialize the PostgreSQL schema.' }
    & $go -C backend build -o $binary .
    if ($LASTEXITCODE) { throw 'Could not build the Go service.' }
    $vision = Start-Process -FilePath $python -ArgumentList '-B', 'server/vision_service.py' `
        -WorkingDirectory $project -WindowStyle Hidden -PassThru
    Write-Host "CampusCats development site http://127.0.0.1:$Port/"
    & $binary
    if ($LASTEXITCODE) { throw 'The Go service exited with an error.' }
} finally {
    if ($vision -and !$vision.HasExited) { Stop-Process -InputObject $vision }
    Pop-Location
}
