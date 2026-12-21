# AstroStacker v2.0.0 (Android Nativo — Kotlin + C++17 NDK + OpenCV)

Aplicativo Android para captura RAW de longa/média exposição, alinhamento estelar por asterismos triangulares + RANSAC, empilhamento offline via **Sigma Clipping** (paralelizado com `cv::parallel_for_` e modo automático 2-passos sem temporários em disco), subtração de **Master Dark**, captura guiada de lacunas no céu, planejador automático de mosaico e sincronização segura via Wi-Fi com o Observatório Local (StellarApp).

---

## Principais Recursos (v2.0.0)
- **Estabilidade de Captura**: bloqueio de troca de abas durante captura/empilhamento, mutex na abertura da câmera, timeout por frame, tolerância a falhas isoladas de frame e preservação dos RAWs em caso de interrupção.
- **Empilhamento NDK Otimizado**: `try/catch` em todos os pontos JNI, cancelamento nativo imediato, paralelização com `cv::parallel_for_`, verificação de espaço livre em disco e fallback automático para empilhamento **2-passos sem arquivos temporários** em sequências longas.
- **Darks / Bias**: fluxo dedicado *"Capturar darks"* (mediana em RAW16 salva por câmera/exposição/ISO) subtraído automaticamente em `loadAndDemosaicRaw16` antes do filtro de hot pixels.
- **Qualidade Pré-Upload**: contagem de estrelas e FWHM mediano (px) calculados no frame de referência, gravados em `telemetry.json` e exibidos com alerta de nuvens/desfoque.
- **Telemetria Completa (Contrato §6)**: `gps_fix`, `fix_age_sec`, `accuracy_m`, orientação estável próxima ao zênite via matriz de rotação, cache de `GeomagneticField`, pior acurácia de sensores, desvios padrão de apontamento, timestamp de meio de exposição, `focal_length_35mm_equiv` e dimensões da imagem.
- **Preset Mosaico (Regra NPF)**: substitui o antigo preset Lua, calculando automaticamente a exposição sem arrasto pela regra NPF (fallback regra dos 500) limitada pelo HAL da câmera.
- **Guia de Lacunas & Plano de Mosaico Automático**: consulta `GET /api/coverage/grid` (fallback `GET /api/captures`), projeta células descobertas em Alt/Az no HUD do visor com seta direcional e % de cobertura do FOV; gera grades de mosaico com 30% de sobreposição (*Região atual 3×3*, *Céu acima de 30°*, *Faixa galáctica visível*) com disparo automático quando apontado e estável no giroscópio por 2 s.
- **Calibração da Bússola por Plate-Solve**: compara o RA/Dec resolvido no servidor com a telemetria capturada e mantém a mediana robusta de offset por aparelho, além de avisar para calibrar em 8 quando o magnetômetro tem baixa precisão.
- **Rede Segura e Resiliente**: fixação de certificado TLS **TOFU** (SHA-256 por host com alerta em caso de troca), sem fallback silencioso HTTPS→HTTP, retry automático com backoff exponencial via **WorkManager**, estado persistido em `sync.json`, polling de status e métricas fotométricas (`GET /api/captures/{id}`), e envio em lote (`POST /api/captures/upload-batch`).
- **Modo Noturno Vermelho Real**: filtro de hardware somente no canal vermelho aplicado também sobre o `TextureView` do visor e previews, com brilho reduzido da tela.

---

## Pré-requisitos
1. **Android Studio** (Ladybug 2024.2+ ou mais recente).
2. **JDK 17 ou 21** (ex.: JBR 21; Gradle 8.9 não é compatível com JDK 25).
3. **Android SDK Platform 35** (`compileSdk = 35`, `minSdk = 26`).
4. **Android NDK `27.0.12077973`** e **CMake `3.22.1`**.
5. **OpenCV for Android SDK (4.8.0 – 4.10.0)** extraído localmente.

---

## Configuração do OpenCV Android SDK no Projeto

Configure `android-astrostacker/local.properties` (ignorado pelo Git):

```properties
sdk.dir=C:\\Users\\SEU_USUARIO\\AppData\\Local\\Android\\Sdk
opencv.sdk.dir=C:/SDKs/OpenCV-android-sdk/sdk/native/jni
```

---

## Compilação do APK (Windows PowerShell)

Dentro de `android-astrostacker/`:

```powershell
$env:JAVA_HOME = 'C:\Users\SEU_USUARIO\.jdks\jbr-21.0.11'  # ou JDK 17/21
.\gradlew.bat assembleDebug --console=plain
```

O APK debug gerado fica em:
- `android-astrostacker/app/build/outputs/apk/debug/app-debug.apk`
- Cópia de distribuição: `android-astrostacker/dist/AstroStacker-2.0.0-debug.apk`

Instalação via ADB:
```powershell
adb install -r dist/AstroStacker-2.0.0-debug.apk
```
