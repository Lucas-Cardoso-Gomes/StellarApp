# AstroStacker (Android Nativo — Kotlin + C++17 NDK + OpenCV)

Aplicativo Android para captura RAW de longa/média exposição, alinhamento estelar por asterismos triangulares + RANSAC, empilhamento offline via **Sigma Clipping** com streaming por faixas em C++17 e sincronização via Wi-Fi com o Observatório Local.

---

## Pré-requisitos
1. **Android Studio** (Ladybug 2024.2+ ou mais recente).
2. **Android SDK Platform 35** (`compileSdk = 35`, `minSdk = 26`).
3. **Android NDK `27.0.12077973`** e **CMake `3.22.1`** (instaláveis em *Settings → Languages & Frameworks → Android SDK → SDK Tools*).
4. **OpenCV for Android SDK (4.8.0 – 4.10.0)**:
   - Baixe o pacote oficial `opencv-4.x.x-android-sdk.zip` em `https://opencv.org/releases/`.
   - Extraia em uma pasta local, por exemplo `C:\SDKs\OpenCV-android-sdk`.

---

## Configuração do OpenCV Android SDK no Projeto

1. Crie ou edite o arquivo `android-astrostacker/local.properties` (ignorado pelo Git) adicionando `sdk.dir` e `opencv.sdk.dir`:

```properties
sdk.dir=C:\\Users\\SEU_USUARIO\\AppData\\Local\\Android\\Sdk
opencv.sdk.dir=C:/SDKs/OpenCV-android-sdk/sdk/native/jni
```

> **Dica:** Use barras normais (`/`) ou barras invertidas duplas (`\\`) para `opencv.sdk.dir`. O `app/build.gradle.kts` repassa `-DOpenCV_DIR=...` automaticamente ao `CMakeLists.txt`.

2. Caso prefira usar variável de ambiente global em vez de `local.properties`:
   - Defina `OPENCV_ANDROID_SDK=C:\SDKs\OpenCV-android-sdk` (o Gradle buscará `$OPENCV_ANDROID_SDK/sdk/native/jni`).

---

## Compilação do APK

### Via Android Studio
1. Abra a pasta `android-astrostacker/` no Android Studio.
2. Aguarde o *Gradle Sync* configurar o CMake e vincular o OpenCV (`arm64-v8a`, `armeabi-v7a`).
3. Conecte um dispositivo Android físico com suporte a Camera2 `RAW_SENSOR` (`FULL` ou `LEVEL_3`).
4. Clique em **Build → Build Bundle(s) / APK(s) → Build APK(s)** (ou **Run**).

### Via Linha de Comando (Windows PowerShell)
Dentro de `android-astrostacker/` (com Gradle Wrapper ou Gradle instalado):
```powershell
./gradlew assembleDebug
```
O APK gerado ficará em:
`android-astrostacker/app/build/outputs/apk/debug/app-debug.apk`

Instale no dispositivo conectado via ADB:
```powershell
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
