# StellarApp — AstroStacker Android + Observatório Celeste Local Offline

Sistema completo de astrofotografia computacional focado em **mosaico do céu profundo** em duas partes integradas via Wi-Fi local (100% offline):
1. **`android-astrostacker/`** — Aplicativo Android nativo (Kotlin + Jetpack Compose + Camera2 `RAW_SENSOR` + NDK C++17 / OpenCV) que captura sequências RAW manuais, coleta telemetria celeste (Azimute Verdadeiro, Altitude, Roll, Óptica e GPS), alinha estrelas, empilha offline com **Sigma Clipping** e oferece captura guiada com base na cobertura do mosaico.
2. **`backend-web/` + `astro-engine/` + `launcher/`** — Observatório local **100% offline** inspirado no Observatório Vera C. Rubin: servidor **C# ASP.NET Core (.NET 8)** + **SQLite**, motor científico **Python** (Plate Solving híbrido guiado/cego TAN-SIP, fotometria/qualidade por captura, mosaico incremental equiretangular, pirâmide **DeepZoom**, exportação **FITS** com WCS e **HiPS/HEALPix**) e visualizador web interativo com **OpenSeadragon**.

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
│   └── main.py                  # Fila de processamento, anotações, FITS, transientes, HiPS e webhooks
├── backend-web/                 # Servidor ASP.NET Core (.NET 8) + EF Core SQLite + OpenSeadragon UI
│   ├── Program.cs               # Composition root, segurança (CSP, TLS, static access), migrações SQLite
│   ├── Endpoints/               # Minimal APIs organizadas por domínio (Auth, Captures, Overlaps, Layers, Mosaic, Stats, Catalog, Internal, Export)
│   ├── Models/, Data/, Services/# Entidades, DbContext, Auth revogável, Cache de WCS/catálogos, Cobertura esférica
│   └── wwwroot/                 # Interface web offline (OpenSeadragon local em wwwroot/lib/)
├── data/                        # Banco SQLite, catálogos, capturas, WCS, tiles, exports FITS e árvore HiPS
└── launcher/                    # Scripts Windows: iniciar.bat e start_observatory.ps1
```

---

## Segurança & Autenticação

- **Token de Setup Inicial (`data/setup_token.txt`)**: quando ainda não há senha de administrador configurada, o backend gera um token descartável de 8 caracteres (`A-Z2-9`), exibe no console/launcher e grava em `data/setup_token.txt`. O token é **obrigatório** para configurar a senha inicial via LAN (opcional em loopback `localhost`) e o arquivo é removido automaticamente após o setup.
- **Senhas e Sessões**: novas senhas exigem no mínimo **10 caracteres**, armazenadas com **PBKDF2-SHA256 (600.000 iterações)** com atualização transparente de hashes antigos no login. Sessões são rastreadas no servidor (`AdminSessions`) e revogadas no logout ou na troca de senha.
- **Token Interno (`X-Astro-Internal-Token`)**: webhooks em `/api/internal/*` exigem loopback + token compartilhado (`ASTRO_INTERNAL_TOKEN` ou `data/.internal_token`), validado em tempo constante.
- **Arquivos e Uploads**: mesma origem (sem CORS aberto), cabeçalho `Content-Security-Policy` estrito sem origens externas, allowlist de extensões (`.tif`, `.tiff`, `.png`, `.jpg`, `.jpeg`, `.webp`, `.json`) + validação de assinatura de imagem, limites de corpo por rota (2 MB padrão, 512 MB para uploads) e rate limit por IP em uploads LAN não autenticados. Imagens originais em `/captures` e `/api/captures/{id}/download` são restritas ao administrador (público acessa apenas `preview_stretched.jpg`).

---

## Principais Endpoints da API

| Grupo | Rotas | Descrição |
|---|---|---|
| **Auth** | `GET /api/auth/status`, `POST /api/auth/setup`, `login`, `logout`, `change-password` | Autenticação administrativa, setup token e sessões revogáveis |
| **Capturas** | `GET /api/captures`, `GET /api/captures/{id}`, `POST /api/captures/upload`, `upload-batch`, `DELETE`, `download` | Gestão de capturas com métricas de qualidade/fotometria (`limitingMag`, `skyBrightnessMagArcsec2`, `photometricZeroPoint`, `fwhmArcsec`, `elongation`, `qualityScore`, `detectedStars`) |
| **Anotações & FITS** | `GET /api/captures/{id}/annotations?magLimit=6.5`, `GET /api/captures/{id}/export/fits` | Anotações de estrelas/DSOs em coordenadas de pixel e exportação FITS com cabeçalho WCS TAN-SIP |
| **Camadas & Sobreposições** | `GET /api/captures/overlaps`, `POST .../resolve`, `PUT /api/captures/layers` | Controle de ordem, opacidade, feather e resolução de sobreposições (admin) |
| **Mosaico, Transientes & HiPS** | `POST /api/mosaic/reprocess`, `GET /api/transients?a=&b=`, `POST /api/mosaic/export-hips`, `GET /api/mosaic/export-hips/status`, `GET /hips/**`, `GET /mosaic_tiles/**` | Reprocessamento, detecção de transientes entre pares sobrepostos, exportação e entrega estática HiPS/HEALPix e tiles DeepZoom com cache imutável (`?v=`) |
| **Estatísticas & Cobertura** | `GET /api/version`, `GET /api/observatory/stats`, `GET /api/coverage/grid`, `GET /api/stats/timeline` | Polling leve por versão, agregação SQL, mapa de cobertura esférica e histórico temporal/dispositivos/constelações |
| **Catálogos** | `GET /api/catalog/stars?magLimit=5.5`, `GET /api/catalog/deepsky`, `GET /api/observatory/overlays` | Catálogo estelar SQLite cacheável e objetos de céu profundo/constelações |
| **Exportação Pública** | `GET /api/export/captures.csv`, `captures.json`, `footprints.kml` | Exportação de capturas concluídas e footprints sem expor coordenadas GPS |

---

## Primeira Execução (Observatório Local no Windows)

### Pré-requisitos
- **Windows 10/11**
- **.NET 8 SDK (ou superior)** (`dotnet --version`)
- **Python 3.10+** (`python --version`)

### Iniciar com 1 Clique
Execute `launcher\iniciar.bat` (ou via PowerShell: `.\launcher\start_observatory.ps1`).

O script realiza automaticamente:
1. Cria/valida `astro-engine\.venv` usando o marcador `.venv\.deps_ok` (hash de `requirements.txt`), reinstalando apenas se necessário (com suporte a `astro-engine\wheelhouse\` offline).
2. Gera o catálogo estelar offline (`data/star_catalog.db`), constelações/DSOs (`data/deep_sky_catalog.json`) e o manifesto DeepZoom inicial (`data/mosaic_tiles/sky_mosaic.dzi`).
3. Compila o backend **C# ASP.NET Core** em Release apenas quando há alterações no código-fonte (`ASTRO_FORCE_BUILD=1` força recompilação), escolhe automaticamente portas TCP livres para Python e Web (`ASTRO_WEB_PORT` compartilhada entre ambos) e garante consistência de `ASTRO_INTERNAL_TOKEN`.
4. Inicia o motor científico Python (`127.0.0.1`) com monitoramento e reinício automático em caso de queda, e o servidor web HTTPS auto-assinado (`https://*:5000`, dual-stack IPv4 + IPv6).
5. Exibe o token de setup inicial (se `data/setup_token.txt` existir) e os endereços IPv4/IPv6 locais para configurar no app Android **AstroStacker**.

> **Dica de Catálogo Expandido Offline:** O projeto já inclui um catálogo estelar J2000 funcional para ambos os hemisférios. Caso queira expandir para dezenas de milhares de estrelas até magnitude 8.5+, baixe o arquivo CSV do catálogo HYG e execute:
> ```powershell
> astro-engine\.venv\Scripts\python.exe astro-engine\init_catalog.py --import-hyg-csv caminho\hygdata_v3.csv --mag-limit 8.5
> ```

---

## Compilação do App Android (`AstroStacker`)

Consulte o guia dedicado em [android-astrostacker/README.md](android-astrostacker/README.md) para configurar `opencv.sdk.dir` e compilar o APK com Android NDK/CMake.
