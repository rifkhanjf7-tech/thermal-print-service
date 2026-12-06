# Anysoft Thermal Print — Android Print Service for Bluetooth Thermal Printers

An Android **Print Service** (`android.printservice.PrintService`) that lets any
Android app print to a Bluetooth Classic (SPP) thermal printer — 58mm and 80mm
rolls — exactly like printing to a normal printer.

## What it does

1. **Registers as a system print service.** After install, it appears in
   Android Settings → Printing as **"Anysoft Thermal Print"**. Any app
   (Chrome, POS, invoices, Gmail…) can print to it.
2. **Two paper sizes.** The print dialog offers:
   - **58mm Thermal** — 384 dots wide at 203 DPI (~48mm printable)
   - **80mm Thermal** — 576 dots wide at 203 DPI (~72mm printable)
3. **PDF → thermal.** Each print job's PDF pages are rendered with
   `PdfRenderer` into bitmaps scaled cleanly to the roll width, flattened
   onto a white background (transparent PDF backgrounds would print black),
   converted to monochrome ESC/POS raster data (`GS v 0`), and sent over
   Bluetooth SPP to the saved printer — then feed + cut.
4. **Printer setup UI.** `MainActivity` requests the Android 12+
   `BLUETOOTH_CONNECT` / `BLUETOOTH_SCAN` runtime permissions (legacy
   `BLUETOOTH` / `BLUETOOTH_ADMIN` below Android 12), lists paired devices,
   saves the chosen printer's MAC in `SharedPreferences`, offers a paper-size
   default, a test print, and a button that opens system Print Settings.

No third-party ESC/POS library is used. The ESC/POS bytes are plain helpers in
`EscPosHelper.kt`, so the project has no JitPack dependency to resolve.
(If you prefer it, `com.github.DantSu:ESCPOS-ThermalPrinter-Android` can be
added later — the `BluetoothPrinterManager.printBytes()` call is the single
place that sends bytes to the printer.)

## Project structure

```
thermal-print-service/
├── settings.gradle.kts
├── build.gradle.kts                 # AGP 8.5.2, Kotlin 1.9.24
├── gradle.properties
├── gradle/wrapper/gradle-wrapper.properties   # Gradle 8.7
└── app/
    ├── build.gradle.kts             # compileSdk 34, minSdk 26, targetSdk 34
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml      # PrintService + Bluetooth permissions
        ├── res/
        │   ├── xml/printservice.xml
        │   ├── layout/activity_main.xml
        │   ├── values/{strings,colors,themes}.xml
        │   ├── drawable/ic_launcher_foreground.xml
        │   └── mipmap-anydpi-v26/{ic_launcher,ic_launcher_round}.xml
        └── java/com/anysoft/thermalprint/
            ├── MainActivity.kt                 # setup UI + test print
            ├── ThermalPrintService.kt          # PrintService + job handling
            ├── ThermalPrinterDiscoverySession.kt # virtual printer + paper sizes
            ├── BluetoothPrinterManager.kt      # SPP connect + preferences
            └── EscPosHelper.kt                 # ESC/POS raster helpers
```

## Build

Requirements: **Android Studio Hedgehog (2023.1.1) or newer**, **JDK 17**,
Android SDK with **API 34** installed.

**Android Studio (recommended)**

1. Open this folder in Android Studio. It will download the Gradle wrapper
   (8.7) and sync the project — internet is required the first time so Gradle
   can download the Android Gradle Plugin, Kotlin, and AndroidX libraries.
2. Run ▶ on a phone (or `app` configuration). The debug APK lands in
   `app/build/outputs/apk/debug/app-debug.apk`.

**Command line**

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

> Note: the APK cannot be built on this project's cloud VM — Gradle's
> dependency downloads are blocked there (Java cannot reach Maven hosts),
> which is why no APK is bundled here. Build it in Android Studio on a PC,
> or with GitHub Actions — the workflow file is already included at
> `.github/workflows/android.yml`. Steps:
>
> 1. On github.com, create a new repository (e.g. `thermal-print-service`).
> 2. Extract this zip on your PC, then on the repo page choose
>    "uploading an existing file" and drag in all the extracted files
>    (including the `.github` folder) → Commit.
> 3. Open the repo's **Actions** tab — the "Build APK" workflow runs
>    automatically on that push (or run it manually via Run workflow).
> 4. When it finishes, open the run and download the
>    **thermal-print-service-debug-apk** artifact — it contains
>    `app-debug.apk`. Install it on your phone.
>
> Muse cannot push to GitHub directly (no GitHub login in this workspace),
> so the upload step is yours — the workflow itself is ready.

## Use it on the phone

1. **Pair the printer first:** Android Settings → Bluetooth → pair the
   thermal printer (most appear as `MPT-II`, `POS-58`, `XPrinter`, etc.).
2. Open **Anysoft Thermal Print** → grant Bluetooth permission → tap the
   printer in the list to save it → pick the default paper size (58mm/80mm).
3. Tap **Test print** — a small receipt should print.
4. Tap **Open Print Settings** → enable **Anysoft Thermal Print**.
5. Print from any app (e.g. Chrome → Share → Print, or an invoice app) →
   choose **Anysoft Thermal Printer** → pick **58mm Thermal** or
   **80mm Thermal** in the paper-size list → Print.

## How a job flows

```
App prints (PDF) → Android print framework → ThermalPrintService.onPrintJobQueued
  → media size from job (58mm = 384 dots / 80mm = 576 dots)
  → PdfRenderer renders each page → bitmap at roll width
  → flatten onto white → monochrome threshold → GS v 0 raster chunks
  → RFCOMM socket to saved MAC (SPP UUID 00001101-0000-1000-8000-00805F9B34B)
  → ESC @ + raster + feed + cut → job.complete()
```

A failed job (no printer saved, Bluetooth off, connection refused, bad PDF)
is failed with a readable reason instead of hanging.

## Troubleshooting

| Symptom | Check |
|---|---|
| Printer not in the list | Pair it in Android Bluetooth settings first; tap **Refresh**. On Android 12+ the app needs `BLUETOOTH_CONNECT` — grant it. |
| Service missing in Print Settings | The app must be installed and the service enabled in Settings → Printing. Reopen the app once after install. |
| Test print fails to connect | Printer on and in range? Still paired? Some printers accept only one Bluetooth connection — disconnect it from any other phone/app first. |
| Print comes out blank / black | The PDF had a transparent or dark background. The service flattens onto white; if an app prints a dark page, use the app's light theme. |
| Print is too narrow / wide | Pick the matching paper size (58mm vs 80mm) in the print dialog. The default in the app is only a fallback. |
| Paper doesn't cut | Many cheap 58mm printers have no cutter — the `GS V 0` cut command is then ignored harmlessly. |
| Text prints as garbage | The test receipt uses plain ASCII. ESC/POS text uses the printer's default code page (usually CP437); non-Latin text must go through the PDF → raster path, which is what print jobs use. |

## Notes

- **minSdk 26** (Android 8.0). `PdfRenderer` needs API 21+, and the modern
  Bluetooth permission model is cleanest from 26 up.
- Only **paired** devices are listed, so no location permission and no BLE
  scan are needed.
- The print service reads the paper size from each job's print attributes,
  so the choice in the print dialog always wins over the app's default.
