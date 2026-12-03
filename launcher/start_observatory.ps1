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

function Find-FreeTcpPort {
    param(
        [int]$StartPort,
        [int]$MaxTries = 50
    )
    for ($offset = 0; $offset -lt $MaxTries; $offset++) {
        $candidate = $StartPort + $offset
        $listener = $null
        try {
            $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, $candidate)
            $listener.Start()
            $listener.Stop()
            return $candidate
        } catch {
            if ($listener) {
                try { $listener.Stop() } catch {}
            }
        }
    }
    throw "Nenhuma porta TCP livre encontrada a partir da porta $StartPort."
}

$PreferredPyPort = if ($env:ASTRO_PYTHON_PORT) { [int]$env:ASTRO_PYTHON_PORT } else { 8011 }
$WebPort = if ($env:ASTRO_WEB_PORT) { [int]$env:ASTRO_WEB_PORT } else { 5000 }
$PythonPort = Find-FreeTcpPort -StartPort $PreferredPyPort
if ($PythonPort -ne $PreferredPyPort) {
    Write-Host "      Porta $PreferredPyPort ja estava ocupada; usando porta livre $PythonPort para o motor Python." -ForegroundColor Yellow
}

$env:ASTRO_PYTHON_PORT = "$PythonPort"
$env:ASTRO_PYTHON_URL = "http://127.0.0.1:$PythonPort"
$env:ASTRO_BACKEND_URL = "http://127.0.0.1:$WebPort"

try {
    # 4. Start Python scientific engine (127.0.0.1:$PythonPort)
    Write-Host "[4/5] Iniciando motor cientifico Python em http://127.0.0.1:$PythonPort..." -ForegroundColor Yellow
    $PythonProc = Start-Process -FilePath $VenvPython `
        -ArgumentList "-m uvicorn main:app --host 127.0.0.1 --port $PythonPort --log-level warning" `
        -WorkingDirectory $EngineDir `
        -PassThru `
        -NoNewWindow

    $pyReady = $false
    $pyHealth = $null
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Milliseconds 500
        if ($PythonProc.HasExited) {
            throw "Motor Python encerrou inesperadamente ao iniciar (codigo $($PythonProc.ExitCode))."
        }
        try {
            $resp = Invoke-WebRequest -Uri "http://127.0.0.1:$PythonPort/health" -UseBasicParsing -TimeoutSec 2
            if ($resp.StatusCode -eq 200) {
                $health = $resp.Content | ConvertFrom-Json
                if ($health.service -eq "astro-observatory-engine") {
                    $pyReady = $true
                    $pyHealth = $health
                    break
                }
            }
        } catch {}
    }
    if (-not $pyReady) {
        throw "Motor Python nao respondeu como astro-observatory-engine em http://127.0.0.1:$PythonPort/health"
    }
    Write-Host "      Motor Python online em http://127.0.0.1:$PythonPort!" -ForegroundColor Green
    if ($pyHealth -and $pyHealth.hardware) {
        $hw = $pyHealth.hardware
        if ($hw.using_gpu) {
            $profInfo = if ($hw.tuning_summary) { " [$($hw.hardware_profile): $($hw.tuning_summary)]" } else { "" }
            Write-Host "      Aceleracao GPU ativa ($($hw.active_backend)): $($hw.device_name) ($($hw.global_mem_mb) MB)$profInfo" -ForegroundColor Cyan
        } elseif ($hw.fallback_active) {
            Write-Host "      Aceleracao em Fallback CPU: $($hw.device_name) ($($hw.fallback_reason))" -ForegroundColor Yellow
        } else {
            Write-Host "      Modo CPU ativo: $($hw.device_name)" -ForegroundColor DarkGray
        }
    }

    # 5. Start C# ASP.NET Core web server bound to *:$WebPort (dual-stack IPv4 + IPv6, LAN Wi-Fi accessible)
    Write-Host "[5/5] Iniciando servidor web C# em http://*:$WebPort (IPv4 + IPv6)..." -ForegroundColor Yellow
    $DllPath = Join-Path $BackendDir "bin\Release\net8.0\AstroObservatory.dll"
    $DotnetProc = Start-Process -FilePath "dotnet" `
        -ArgumentList "`"$DllPath`" --urls http://*:$WebPort" `
        -WorkingDirectory $BackendDir `
        -PassThru `
        -NoNewWindow

    $webReady = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 500
        if ($DotnetProc.HasExited) {
            throw "Servidor ASP.NET Core encerrou inesperadamente (codigo $($DotnetProc.ExitCode)). Verifique se a porta $WebPort ja esta em uso."
        }
        try {
            $resp = Invoke-WebRequest -Uri "http://127.0.0.1:$WebPort/api/health" -UseBasicParsing -TimeoutSec 2
            if ($resp.StatusCode -eq 200) {
                $webReady = $true
                break
            }
        } catch {}
    }
    if (-not $webReady) {
        throw "Servidor ASP.NET Core nao respondeu em http://127.0.0.1:$WebPort/api/health"
    }

    Write-Host ""
    Write-Host "Observatorio pronto!" -ForegroundColor Green
    Write-Host "  Interface Web Local: http://localhost:$WebPort" -ForegroundColor White

    $LanIpsV4 = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -ne "127.0.0.1" -and $_.PrefixOrigin -ne "WellKnown" } |
        Select-Object -ExpandProperty IPAddress -Unique
    foreach ($ip in $LanIpsV4) {
        Write-Host "  IPv4 na Rede Wi-Fi (configurar no AstroStacker): http://${ip}:$WebPort" -ForegroundColor Cyan
    }

    $LanIpsV6 = Get-NetIPAddress -AddressFamily IPv6 -ErrorAction SilentlyContinue |
        Where-Object {
            $_.IPAddress -ne "::1" -and
            $_.IPAddress -notlike "fe80:*" -and
            $_.PrefixOrigin -ne "WellKnown" -and
            $_.AddressState -eq "Preferred"
        } |
        ForEach-Object { ($_.IPAddress -split '%')[0] } |
        Select-Object -Unique
    foreach ($ip6 in $LanIpsV6) {
        Write-Host "  IPv6 na Rede Wi-Fi (configurar no AstroStacker): http://[${ip6}]:$WebPort" -ForegroundColor Cyan
    }

    Write-Host ""
    Write-Host "Pressione Ctrl+C ou feche esta janela para encerrar o Observatorio." -ForegroundColor DarkGray

    Start-Process "http://localhost:$WebPort"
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
