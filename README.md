# StellarApp — AstroStacker Android + Observatório Celeste Local Offline

Sistema completo de astrofotografia computacional em duas partes integradas via Wi-Fi local:
1. **`android-astrostacker/`** — Aplicativo Android nativo (Kotlin + Jetpack Compose + Camera2 `RAW_SENSOR` + NDK C++17 / OpenCV) que captura sequências RAW manuais, coleta telemetria celeste (Azimute Verdadeiro, Altitude, Roll, Óptica e GPS), alinha estrelas e empilha offline com **Sigma Clipping** por streaming em faixas de memória.
2. **`backend-web/` + `astro-engine/` + `launcher/`** — Observatório local **100% offline** inspirado no Observatório Vera C. Rubin: servidor **C# ASP.NET Core (.NET 8)** + **SQLite**, motor científico **Python** (Plate Solving híbrido guiado/cego + mosaico incremental equiretangular com equalização de fundo e *Feather Blending* + pirâmide **DeepZoom**) e visualizador web interativo com **OpenSeadragon**.

---

## Estrutura do Repositório

```text
StellarApp/
├── android-astrostacker/        # App Android Nativo (Kotlin, Compose, Camera2, C++17 NDK + OpenCV)
│   ├── app/src/main/cpp/        # Motor C++: raw_demosaic, star_align, sigma_stacker, stretch_export, jni_bridge
│   ├── app/src/main/java/...    # Camera2 manual, Intervalômetro, Sensores/GPS, Retrofit Wi-Fi, UI Compose
│   └── README.md                # Guia de configuração do OpenCV Android SDK e build do APK
├── astro-engine/                # Motor Científico Python (FastAPI 127.0.0.1:8011)
│   ├── init_catalog.py          # Gera catálogo offline SQLite (star_catalog.db) + Messier/constelações
│   ├── telemetry_to_radec.py    # Conversão Alt-Az + UTC + GPS -> (RA, Dec) inicial e escala de placa
│   ├── wcs_utils.py             # Projeção tangencial TAN + distorção polinomial SIP
│   ├── plate_solver.py          # Plate solver híbrido (busca guiada + fallback blind all-sky)
│   ├── mosaic_builder.py        # Mosaico incremental em disco (16384x8192 em chunks 1024x1024)
│   ├── tile_generator.py        # Pirâmide DeepZoom (.dzi + tiles 256x256 incrementais)
│   └── main.py                  # Fila de processamento e webhooks de status para C#
├── backend-web/                 # Servidor ASP.NET Core (.NET 8) + EF Core SQLite + OpenSeadragon UI
│   ├── Program.cs               # Minimal APIs, /api/captures/upload, /mosaic_tiles/, static files
│   ├── Models/, Data/, Services/
│   └── wwwroot/                 # Interface web offline (OpenSeadragon local em wwwroot/lib/)
├── data/                        # Banco SQLite, catálogos, capturas recebidas, WCS e tiles gerados
└── launcher/                    # Scripts Windows: iniciar.bat e start_observatory.ps1
```

---

## Primeira Execução (Observatório Local no Windows)

### Pré-requisitos
- **Windows 10/11**
- **.NET 8 SDK (ou superior)** (`dotnet --version`)
- **Python 3.10+** (`python --version`)

### Iniciar com 1 Clique
Execute `launcher\iniciar.bat` (ou via PowerShell: `.\launcher\start_observatory.ps1`).

O script realiza automaticamente:
1. Cria `astro-engine\.venv` e instala as dependências Python (usando `astro-engine\wheelhouse\` se presente para operação sem internet, ou `pip --prefer-binary`).
2. Gera o catálogo estelar offline (`data/star_catalog.db`), constelações/DSOs (`data/deep_sky_catalog.json`) e o manifesto DeepZoom inicial (`data/mosaic_tiles/sky_mosaic.dzi`).
3. Compila o backend **C# ASP.NET Core** (gerando automaticamente o certificado TLS auto-assinado em `data/tls/observatory-https.pfx`) e inicia:
   - Motor científico Python em `http://127.0.0.1:8011` (ou próxima porta livre se ocupada)
   - Servidor web do Observatório em `https://*:5000` (HTTPS auto-assinado, dual-stack IPv4 + IPv6)
4. Exibe o IP local/IPv6 da máquina (ex.: `https://192.168.1.50:5000`) para configurar na aba **Sincronizar** do app Android **AstroStacker** e abre `https://localhost:5000` no navegador.

> **Dica de Catálogo Expandido Offline:** O projeto já inclui um catálogo estelar J2000 funcional para ambos os hemisférios. Caso queira expandir para dezenas de milhares de estrelas até magnitude 8.5+, baixe o arquivo CSV do catálogo HYG e execute:
> ```powershell
> astro-engine\.venv\Scripts\python.exe astro-engine\init_catalog.py --import-hyg-csv caminho\hygdata_v3.csv --mag-limit 8.5
> ```

---

## Compilação do App Android (`AstroStacker`)

Consulte o guia dedicado em [android-astrostacker/README.md](android-astrostacker/README.md) para configurar `opencv.sdk.dir` e compilar o APK com Android NDK/CMake.
