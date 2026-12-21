$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$EngineDir = Join-Path $RepoRoot "astro-engine"
$BackendDir = Join-Path $RepoRoot "backend-web"
$DataDir = if ($env:ASTRO_DATA_DIR) { $env:ASTRO_DATA_DIR } else { Join-Path $RepoRoot "data" }
$VenvDir = Join-Path $EngineDir ".venv"
$VenvPython = Join-Path $VenvDir "Scripts\python.exe"
$Wheelhouse = Join-Path $EngineDir "wheelhouse"
$ReqPath = Join-Path $EngineDir "requirements.txt"
$DepsOkMarker = Join-Path $VenvDir ".deps_ok"

New-Item -ItemType Directory -Force -Path $DataDir | Out-Null

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  OBSERVATORIO CELESTE LOCAL - AstroStacker + Vera Rubin UI " -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

# 1. Verify or create Python .venv with requirements hash validity marker (.venv\.deps_ok)
$ReqHash = if (Test-Path $ReqPath) { (Get-FileHash -Path $ReqPath -Algorithm SHA256).Hash } else { "no-req" }
$CurrentMarker = if (Test-Path $DepsOkMarker) { (Get-Content -Path $DepsOkMarker -Raw -ErrorAction SilentlyContinue).Trim() } else { "" }

if (-not (Test-Path $VenvPython) -or ($CurrentMarker -ne $ReqHash)) {
    if (-not (Test-Path $VenvPython)) {
        Write-Host "[1/5] Criando ambiente virtual Python em astro-engine\.venv..." -ForegroundColor Yellow
        python -m venv $VenvDir
        if ($LASTEXITCODE -ne 0) { throw "Falha ao criar ambiente virtual Python." }
        & $VenvPython -m pip install --upgrade pip
    } else {
        Write-Host "[1/5] requirements.txt alterado ou marcador .deps_ok ausente; atualizando dependencias Python..." -ForegroundColor Yellow
    }

    if (Test-Path $Wheelhouse) {
        Write-Host "[1/5] Instalando pacotes Python a partir do wheelhouse offline..." -ForegroundColor Yellow
        & $VenvPython -m pip install --no-index --find-links $Wheelhouse -r $ReqPath
    } else {
        Write-Host "[1/5] Instalando dependencias Python..." -ForegroundColor Yellow
        & $VenvPython -m pip install --prefer-binary -r $ReqPath
    }
    if ($LASTEXITCODE -ne 0) { throw "Falha ao instalar dependencias Python." }

    Set-Content -Path $DepsOkMarker -Value $ReqHash -NoNewline -Encoding ASCII
} else {
    Write-Host "[1/5] Ambiente Python .venv validado (.deps_ok OK)." -ForegroundColor Green
}

# 2. Initialize offline star & deep-sky catalogs if needed
$CatalogDb = Join-Path $DataDir "star_catalog.db"
$DziPath = Join-Path $DataDir "mosaic_tiles\sky_mosaic.dzi"
$DeepSkyCatalog = Join-Path $DataDir "deep_sky_catalog.json"
if (-not (Test-Path $CatalogDb) -or -not (Test-Path $DziPath) -or -not (Test-Path $DeepSkyCatalog)) {
    Write-Host "[2/5] Inicializando catalogos estelar, ceu profundo e DZI offline..." -ForegroundColor Yellow
    & $VenvPython (Join-Path $EngineDir "init_catalog.py")
    if ($LASTEXITCODE -ne 0) { throw "Falha ao inicializar catalogos offline." }
} else {
    Write-Host "[2/5] Catalogos estelar, ceu profundo e DZI ja inicializados." -ForegroundColor Green
}

# 3. Build C# ASP.NET Core project only when Release dll is missing or older than C# sources
$Csproj = Join-Path $BackendDir "AstroObservatory.csproj"
$DllPath = Join-Path $BackendDir "bin\Release\net8.0\AstroObservatory.dll"

$NeedsBuild = $true
if ((Test-Path $DllPath) -and ($env:ASTRO_FORCE_BUILD -ne "1")) {
    $DllTime = (Get-Item $DllPath).LastWriteTimeUtc
    $LatestSource = Get-ChildItem -Path $BackendDir -Recurse -File |
        Where-Object {
            ($_.Extension -eq ".cs" -or $_.Extension -eq ".csproj") -and
            $_.FullName -notmatch '\\(bin|obj|wwwroot)\\'
        } |
        Sort-Object LastWriteTimeUtc -Descending |
        Select-Object -First 1

    if (-not $LatestSource -or $DllTime -ge $LatestSource.LastWriteTimeUtc) {
        $NeedsBuild = $false
    }
}

if ($NeedsBuild) {
    Write-Host "[3/5] Compilando backend C# ASP.NET Core..." -ForegroundColor Yellow
    dotnet build $Csproj -c Release --nologo
    if ($LASTEXITCODE -ne 0) {
        throw "Falha ao compilar AstroObservatory.csproj"
    }
} else {
    Write-Host "[3/5] Binario Release C# atualizado (compilacao ignorada)." -ForegroundColor Green
}

# Ensure consistent ASTRO_INTERNAL_TOKEN shared by Python and C# (contract §1)
if ([string]::IsNullOrWhiteSpace($env:ASTRO_INTERNAL_TOKEN)) {
    $InternalTokenFile = Join-Path $DataDir ".internal_token"
    $InternalToken = $null
    if (Test-Path $InternalTokenFile) {
        $InternalToken = (Get-Content -Path $InternalTokenFile -Raw -ErrorAction SilentlyContinue).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($InternalToken)) {
        $randBytes = New-Object byte[] 32
        $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($randBytes) } finally { $rng.Dispose() }
        $InternalToken = ([System.BitConverter]::ToString($randBytes) -replace "-", "").ToLowerInvariant()
        Set-Content -Path $InternalTokenFile -Value $InternalToken -NoNewline -Encoding ASCII
    }
    $env:ASTRO_INTERNAL_TOKEN = $InternalToken
}

$PythonProc = $null
$DotnetProc = $null

function Find-FreeTcpPort {
    param(
        [int]$StartPort,
        [int]$MaxTries = 50,
        [int[]]$ExcludePorts = @(),
        [switch]$BindAny
    )
    for ($offset = 0; $offset -lt $MaxTries; $offset++) {
        $candidate = $StartPort + $offset
        if ($ExcludePorts -contains $candidate) { continue }
        $listenerV4 = $null
        $listenerV6 = $null
        try {
            $addrV4 = if ($BindAny) { [System.Net.IPAddress]::Any } else { [System.Net.IPAddress]::Loopback }
            $listenerV4 = [System.Net.Sockets.TcpListener]::new($addrV4, $candidate)
            $listenerV4.Start()
            $listenerV4.Stop()

            if ($BindAny) {
                $listenerV6 = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::IPv6Any, $candidate)
                $listenerV6.Start()
                $listenerV6.Stop()
            }
            return $candidate
        } catch {
            if ($listenerV4) { try { $listenerV4.Stop() } catch {} }
            if ($listenerV6) { try { $listenerV6.Stop() } catch {} }
        }
    }
    throw "Nenhuma porta TCP livre encontrada a partir da porta $StartPort."
}

$PreferredWebPort = if ($env:ASTRO_WEB_PORT) { [int]$env:ASTRO_WEB_PORT } else { 5000 }
$PreferredPyPort = if ($env:ASTRO_PYTHON_PORT) { [int]$env:ASTRO_PYTHON_PORT } else { 8011 }
$UseHttps = ($env:ASTRO_DISABLE_HTTPS -ne "1")
$WebScheme = if ($UseHttps) { "https" } else { "http" }

$WebPort = Find-FreeTcpPort -StartPort $PreferredWebPort -BindAny
if ($WebPort -ne $PreferredWebPort) {
    Write-Host "      Porta web $PreferredWebPort ja estava ocupada; usando porta livre $WebPort." -ForegroundColor Yellow
}

$PythonPort = Find-FreeTcpPort -StartPort $PreferredPyPort -ExcludePorts @($WebPort)
if ($PythonPort -ne $PreferredPyPort) {
    Write-Host "      Porta Python $PreferredPyPort ja estava ocupada; usando porta livre $PythonPort." -ForegroundColor Yellow
}

$env:ASTRO_WEB_PORT = "$WebPort"
$env:ASTRO_PYTHON_PORT = "$PythonPort"
$env:ASTRO_PYTHON_URL = "http://127.0.0.1:$PythonPort"
$env:ASTRO_BACKEND_URL = "${WebScheme}://127.0.0.1:$WebPort"

if (-not ("AstroTlsHealthProbe" -as [type])) {
    Add-Type -TypeDefinition @"
using System;
using System.Net;
public static class AstroTlsHealthProbe {
    static AstroTlsHealthProbe() {
        try {
            ServicePointManager.SecurityProtocol |= SecurityProtocolType.Tls12;
        } catch {}
    }
    public static bool Check(string url, bool allowSelfSigned) {
        var req = (HttpWebRequest)WebRequest.Create(url);
        req.Method = "GET";
        req.Timeout = 2000;
        req.ReadWriteTimeout = 2000;
        if (allowSelfSigned) {
            req.ServerCertificateValidationCallback = delegate { return true; };
        }
        using (var resp = (HttpWebResponse)req.GetResponse()) {
            return (int)resp.StatusCode == 200;
        }
    }
}
"@
}

function Test-BackendHealth {
    param(
        [string]$Uri,
        [bool]$AllowSelfSigned = $true
    )
    return [AstroTlsHealthProbe]::Check($Uri, $AllowSelfSigned)
}

function Start-PythonEngine {
    param(
        [int]$Port,
        [int]$MaxWaitIterations = 40
    )
    $proc = Start-Process -FilePath $VenvPython `
        -ArgumentList "-m uvicorn main:app --host 127.0.0.1 --port $Port --log-level warning" `
        -WorkingDirectory $EngineDir `
        -PassThru `
        -NoNewWindow

    $ready = $false
    $healthObj = $null
    for ($i = 0; $i -lt $MaxWaitIterations; $i++) {
        Start-Sleep -Milliseconds 500
        if ($proc.HasExited) {
            return @{ Process = $proc; Ready = $false; Health = $null }
        }
        try {
            $resp = Invoke-WebRequest -Uri "http://127.0.0.1:$Port/health" -UseBasicParsing -TimeoutSec 2
            if ($resp.StatusCode -eq 200) {
                $h = $resp.Content | ConvertFrom-Json
                if ($h.service -eq "astro-observatory-engine") {
                    $ready = $true
                    $healthObj = $h
                    break
                }
            }
        } catch {}
    }
    return @{ Process = $proc; Ready = $ready; Health = $healthObj }
}

try {
    # 4. Start Python scientific engine (127.0.0.1:$PythonPort)
    Write-Host "[4/5] Iniciando motor cientifico Python em http://127.0.0.1:$PythonPort..." -ForegroundColor Yellow
    $pyStart = Start-PythonEngine -Port $PythonPort -MaxWaitIterations 40
    $PythonProc = $pyStart.Process
    if (-not $pyStart.Ready) {
        if ($PythonProc.HasExited) {
            throw "Motor Python encerrou inesperadamente ao iniciar (codigo $($PythonProc.ExitCode))."
        }
        throw "Motor Python nao respondeu como astro-observatory-engine em http://127.0.0.1:$PythonPort/health"
    }
    $pyHealth = $pyStart.Health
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

    # 5. Start C# ASP.NET Core web server bound to *:$WebPort (dual-stack IPv4 + IPv6, HTTPS self-signed by default)
    $TlsLabel = if ($UseHttps) { "HTTPS TLS auto-assinado" } else { "HTTP" }
    Write-Host "[5/5] Iniciando servidor web C# ($TlsLabel) em ${WebScheme}://*:$WebPort (IPv4 + IPv6)..." -ForegroundColor Yellow
    $DotnetProc = Start-Process -FilePath "dotnet" `
        -ArgumentList "`"$DllPath`" --urls ${WebScheme}://*:$WebPort" `
        -WorkingDirectory $BackendDir `
        -PassThru `
        -NoNewWindow

    $webReady = $false
    $HealthUri = "${WebScheme}://127.0.0.1:$WebPort/api/health"
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 500
        if ($DotnetProc.HasExited) {
            throw "Servidor ASP.NET Core encerrou inesperadamente (codigo $($DotnetProc.ExitCode)). Verifique se a porta $WebPort ja esta em uso."
        }
        try {
            if (Test-BackendHealth -Uri $HealthUri -AllowSelfSigned $UseHttps) {
                $webReady = $true
                break
            }
        } catch {}
    }
    if (-not $webReady) {
        throw "Servidor ASP.NET Core nao respondeu em $HealthUri"
    }

    Write-Host ""
    Write-Host "Observatorio pronto!" -ForegroundColor Green
    Write-Host "  Interface Web Local: ${WebScheme}://localhost:$WebPort" -ForegroundColor White
    if ($UseHttps) {
        $CerFile = Join-Path $DataDir "tls\observatory-https.cer"
        Write-Host "  TLS Auto-Assinado:   $CerFile (no 1o acesso do navegador: Avancado -> Prosseguir)" -ForegroundColor DarkCyan
    }

    # Print first-time setup token if data/setup_token.txt exists (contract §2)
    $SetupTokenFile = Join-Path $DataDir "setup_token.txt"
    if (Test-Path $SetupTokenFile) {
        $SetupTokenVal = (Get-Content -Path $SetupTokenFile -Raw -ErrorAction SilentlyContinue).Trim()
        if (-not [string]::IsNullOrWhiteSpace($SetupTokenVal)) {
            Write-Host ""
            Write-Host "  ============================================================" -ForegroundColor Yellow
            Write-Host "  TOKEN DE SETUP INICIAL (LAN): $SetupTokenVal" -ForegroundColor Yellow
            Write-Host "  Arquivo: $SetupTokenFile (removido apos criar a senha)" -ForegroundColor DarkYellow
            Write-Host "  ============================================================" -ForegroundColor Yellow
        }
    }

    $LanIpsV4 = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -ne "127.0.0.1" -and $_.PrefixOrigin -ne "WellKnown" } |
        Select-Object -ExpandProperty IPAddress -Unique
    foreach ($ip in $LanIpsV4) {
        Write-Host "  IPv4 na Rede Wi-Fi (configurar no AstroStacker): ${WebScheme}://${ip}:$WebPort" -ForegroundColor Cyan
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
        Write-Host "  IPv6 na Rede Wi-Fi (configurar no AstroStacker): ${WebScheme}://[${ip6}]:$WebPort" -ForegroundColor Cyan
    }

    Write-Host ""
    Write-Host "Pressione Ctrl+C ou feche esta janela para encerrar o Observatorio." -ForegroundColor DarkGray

    # Monitor both processes; auto-restart Python engine if it exits unexpectedly
    $restartTimestamps = New-Object System.Collections.Generic.List[datetime]
    $maxRestartsPerMinute = 5

    while (-not $DotnetProc.HasExited) {
        Start-Sleep -Seconds 1
        if ($PythonProc -and $PythonProc.HasExited -and -not $DotnetProc.HasExited) {
            $exitCode = $PythonProc.ExitCode
            $now = [datetime]::UtcNow
            $cutoff = $now.AddSeconds(-60)
            for ($k = $restartTimestamps.Count - 1; $k -ge 0; $k--) {
                if ($restartTimestamps[$k] -lt $cutoff) { $restartTimestamps.RemoveAt($k) }
            }

            if ($restartTimestamps.Count -ge $maxRestartsPerMinute) {
                Write-Host "[AVISO] Motor Python encerrou (codigo $exitCode) mais de $maxRestartsPerMinute vezes em 60s. Aguardando 15s antes de tentar novamente..." -ForegroundColor Red
                Start-Sleep -Seconds 15
            } else {
                Write-Host "[AVISO] Motor Python encerrou inesperadamente (codigo $exitCode). Reiniciando automaticamente em http://127.0.0.1:$PythonPort..." -ForegroundColor Yellow
                Start-Sleep -Seconds 2
            }

            if ($DotnetProc.HasExited) { break }
            $restartTimestamps.Add([datetime]::UtcNow)
            $pyRestart = Start-PythonEngine -Port $PythonPort -MaxWaitIterations 30
            $PythonProc = $pyRestart.Process
            if ($pyRestart.Ready) {
                Write-Host "      Motor Python reiniciado com sucesso em http://127.0.0.1:$PythonPort!" -ForegroundColor Green
            } else {
                Write-Host "      Falha ao reinicializar motor Python; nova verificacao em breve." -ForegroundColor Red
            }
        }
    }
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
