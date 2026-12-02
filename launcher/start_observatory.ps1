$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$EngineDir = Join-Path $RepoRoot "astro-engine"
$BackendDir = Join-Path $RepoRoot "backend-web"
$DataDir = Join-Path $RepoRoot "data"
$VenvDir = Join-Path $EngineDir ".venv"
$VenvPython = Join-Path $VenvDir "Scripts\python.exe"
$Wheelhouse = Join-Path $EngineDir "wheelhouse"

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  OBSERVATORIO CELESTE LOCAL - AstroStacker + Vera Rubin UI " -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

# 1. Verify or create Python .venv
if (-not (Test-Path $VenvPython)) {
    Write-Host "[1/5] Criando ambiente virtual Python em astro-engine\.venv..." -ForegroundColor Yellow
    python -m venv $VenvDir
    & $VenvPython -m pip install --upgrade pip

    $ReqPath = Join-Path $EngineDir "requirements.txt"
    if (Test-Path $Wheelhouse) {
        Write-Host "[1/5] Instalando pacotes Python a partir do wheelhouse offline..." -ForegroundColor Yellow
        & $VenvPython -m pip install --no-index --find-links $Wheelhouse -r $ReqPath
    } else {
        Write-Host "[1/5] Instalando dependencias Python..." -ForegroundColor Yellow
        & $VenvPython -m pip install --prefer-binary -r $ReqPath
    }
} else {
    Write-Host "[1/5] Ambiente Python .venv encontrado." -ForegroundColor Green
}

# 2. Initialize offline star & deep-sky catalogs if needed
$CatalogDb = Join-Path $DataDir "star_catalog.db"
$DziPath = Join-Path $DataDir "mosaic_tiles\sky_mosaic.dzi"
if (-not (Test-Path $CatalogDb) -or -not (Test-Path $DziPath)) {
    Write-Host "[2/5] Inicializando catalogo estelar offline e piramide DeepZoom..." -ForegroundColor Yellow
    & $VenvPython (Join-Path $EngineDir "init_catalog.py")
} else {
    Write-Host "[2/5] Catalogo estelar e DZI ja inicializados." -ForegroundColor Green
}

# 3. Build C# ASP.NET Core project
Write-Host "[3/5] Compilando backend C# ASP.NET Core..." -ForegroundColor Yellow
$Csproj = Join-Path $BackendDir "AstroObservatory.csproj"
dotnet build $Csproj -c Release --nologo
if ($LASTEXITCODE -ne 0) {
    throw "Falha ao compilar AstroObservatory.csproj"
}

$PythonProc = $null
$DotnetProc = $null

try {
    # 4. Start Python scientific engine (127.0.0.1:8001)
    Write-Host "[4/5] Iniciando motor cientifico Python em http://127.0.0.1:8001..." -ForegroundColor Yellow
    $PythonProc = Start-Process -FilePath $VenvPython `
        -ArgumentList "-m uvicorn main:app --host 127.0.0.1 --port 8001 --log-level warning" `
        -WorkingDirectory $EngineDir `
        -PassThru `
        -NoNewWindow

    $pyReady = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            $resp = Invoke-WebRequest -Uri "http://127.0.0.1:8001/health" -UseBasicParsing -TimeoutSec 2
            if ($resp.StatusCode -eq 200) {
                $pyReady = $true
                break
            }
        } catch {}
    }
    if (-not $pyReady) {
        throw "Motor Python nao respondeu em http://127.0.0.1:8001/health"
    }
    Write-Host "      Motor Python online!" -ForegroundColor Green

    # 5. Start C# ASP.NET Core web server bound to 0.0.0.0:5000 (LAN Wi-Fi accessible)
    Write-Host "[5/5] Iniciando servidor web C# em http://0.0.0.0:5000..." -ForegroundColor Yellow
    $DllPath = Join-Path $BackendDir "bin\Release\net8.0\AstroObservatory.dll"
    $DotnetProc = Start-Process -FilePath "dotnet" `
        -ArgumentList "`"$DllPath`" --urls http://0.0.0.0:5000" `
        -WorkingDirectory $BackendDir `
        -PassThru `
        -NoNewWindow

    $webReady = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            $resp = Invoke-WebRequest -Uri "http://127.0.0.1:5000/api/health" -UseBasicParsing -TimeoutSec 2
            if ($resp.StatusCode -eq 200) {
                $webReady = $true
                break
            }
        } catch {}
    }
    if (-not $webReady) {
        throw "Servidor ASP.NET Core nao respondeu em http://127.0.0.1:5000/api/health"
    }

    Write-Host ""
    Write-Host "Observatorio pronto!" -ForegroundColor Green
    Write-Host "  Interface Web Local: http://localhost:5000" -ForegroundColor White

    $LanIps = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -ne "127.0.0.1" -and $_.PrefixOrigin -ne "WellKnown" } |
        Select-Object -ExpandProperty IPAddress -Unique
    foreach ($ip in $LanIps) {
        Write-Host "  IP na Rede Wi-Fi (configurar no AstroStacker): http://${ip}:5000" -ForegroundColor Cyan
    }

    Write-Host ""
    Write-Host "Pressione Ctrl+C ou feche esta janela para encerrar o Observatorio." -ForegroundColor DarkGray

    Start-Process "http://localhost:5000"
    Wait-Process -Id $DotnetProc.Id
}
finally {
    Write-Host ""
    Write-Host "Encerrando servicos do Observatorio..." -ForegroundColor Yellow
    if ($DotnetProc -and -not $DotnetProc.HasExited) {
        Stop-Process -Id $DotnetProc.Id -Force -ErrorAction SilentlyContinue
    }
    if ($PythonProc -and -not $PythonProc.HasExited) {
        Stop-Process -Id $PythonProc.Id -Force -ErrorAction SilentlyContinue
    }
}
