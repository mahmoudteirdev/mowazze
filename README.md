<p align="center">
  <img src="docs/readme/header.svg" alt="Mowazze — Adaptive Wi-Fi & Hotspot Sharing Engine" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/mahmoudteirdev/mowazze/releases/latest">
    <img src="https://img.shields.io/badge/Release-v1.1.1-0D9488?style=flat-square" alt="Release v1.1.1" />
  </a>
  <img src="https://img.shields.io/badge/Android-API%2026%2B%20(8.0%2B)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android API 26+" />
  <img src="https://img.shields.io/badge/Kotlin-2.4.21-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.4.21" />
  <img src="https://img.shields.io/badge/Compose%20BOM-2026.09.00-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
  <img src="https://img.shields.io/badge/Tests-107%20Passing-00C853?style=flat-square" alt="107 Unit Tests Passing" />
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue?style=flat-square" alt="Apache 2.0 License" />
</p>

---

## Table of Contents

- [Visual Preview](#-visual-preview)
- [About The Project](#-about-the-project)
- [System Architecture](#%EF%B8%8F-system-architecture)
- [Tech Stack & Screens Matrix](#-tech-stack--screens-matrix)
- [Getting Started & Build](#-getting-started--build)
- [Security, Testing & Documentation](#%EF%B8%8F-security-testing--documentation)
- [GitHub History & License](#-github-history--license)

---

## 📸 Visual Preview

| Home & Proxy Setup | Devices & Daily Quota | Settings & Root Tools |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home-sharing.png" alt="Home & Proxy Setup" width="240" /> | <img src="docs/screenshots/devices-dashboard.png" alt="Devices & Daily Quota" width="240" /> | <img src="docs/screenshots/settings-view.png" alt="Settings & Root Tools" width="240" /> |

---

## 👨‍💻 About The Project

```yaml
project:
  name: Mowazze (موزّع)
  version: 1.1.1
  author: Mahmoud Teir
  github: https://github.com/mahmoudteirdev/mowazze
  purpose: >
    Adaptive Android hotspot and Wi-Fi repeater engine engineered to overcome OEM
    tethering restrictions (such as Samsung disabling Wi-Fi when enabling a native
    hotspot) across No-Root, Shizuku, and Root privilege tiers.

architecture:
  ui: Jetpack Compose + Material 3 (Native RTL Arabic & English)
  state: StateFlow + Kotlin Coroutines (ShareRepository Single Source of Truth)
  persistence: Jetpack Preferences DataStore + SharedPreferences (Locale)
  engines:
    no_root: WifiDirectShareEngine + MowazzeProxyServer (HTTP CONNECT, SOCKS5, PAC)
    shizuku: ShizukuShareEngine (API 30+) / Android10ShareEngine (API 26-29)
    root: RootShareEngine + RootTetherHelper (app_process uid=0) + RootNetworkManager

key_capabilities:
  - Embedded dual-protocol proxy (HTTP/HTTPS CONNECT + SOCKS5 + /proxy.pac on port 8245)
  - Privileged native tethering via Shizuku API v23 or Root su with --as-shell fallback
  - Real-time client discovery, per-device speed limits, MAC blocking & daily data quotas
  - Isolated iptables chains for TTL mangling, VPN sharing (tun+/wg+), AdBlock & MAC spoof
  - Actionable startup failure diagnostics with one-tap recovery actions
```

---

## 🗺️ System Architecture

Mowazze routes UI actions through `ShareRepository` into `AdaptiveShareEngine`, selecting the active engine based on the user's configured privilege tier. Full sequence and domain diagrams are available in [Technical Design](docs/TECHNICAL_DESIGN.md).

```mermaid
flowchart LR
  User["User / Compose UI<br/>(Home, Devices, Settings)"] --> Repo["ShareRepository<br/>(StateFlow & Events)"]
  Service["ShareService & QS Tile<br/>(Foreground Service)"] --> Repo
  Repo --> Store["Preferences DataStore<br/>& AppLocale"]
  Repo --> Router["AdaptiveShareEngine"]
  Router -->|"No-Root"| P2P["WifiDirectShareEngine<br/>+ MowazzeProxyServer (:8245)"]
  Router -->|"Shizuku"| Shizuku["ShizukuShareEngine<br/>/ Android10ShareEngine"]
  Router -->|"Root (su)"| Root["RootShareEngine<br/>+ RootTetherHelper + iptables"]
```

---

## 🧰 Tech Stack & Screens Matrix

### Core Technologies

<p align="left">
  <img src="https://cdn.jsdelivr.net/gh/devicons/devicon/icons/kotlin/kotlin-original.svg" alt="Kotlin" width="36" height="36" />
  <img src="https://cdn.jsdelivr.net/gh/devicons/devicon/icons/android/android-original.svg" alt="Android" width="36" height="36" />
  <img src="https://cdn.jsdelivr.net/gh/devicons/devicon/icons/jetpackcompose/jetpackcompose-original.svg" alt="Jetpack Compose" width="36" height="36" />
  <img src="https://cdn.jsdelivr.net/gh/devicons/devicon/icons/gradle/gradle-original.svg" alt="Gradle" width="36" height="36" />
  <img src="https://cdn.jsdelivr.net/gh/devicons/devicon/icons/java/java-original.svg" alt="Java 17+" width="36" height="36" />
  <img src="https://cdn.jsdelivr.net/gh/devicons/devicon/icons/linux/linux-original.svg" alt="Linux iptables" width="36" height="36" />
</p>

![Coroutines](https://img.shields.io/badge/Kotlin_Coroutines-1.11.0-7F52FF?style=flat-square)
![DataStore](https://img.shields.io/badge/Preferences_DataStore-1.1.7-3DDC84?style=flat-square)
![Shizuku](https://img.shields.io/badge/Shizuku_API-13.1.5-2B579A?style=flat-square)
![ZXing](https://img.shields.io/badge/ZXing_QR-3.5.3-0D9488?style=flat-square)
![HiddenApiBypass](https://img.shields.io/badge/HiddenApiBypass-4.3-475569?style=flat-square)

### Screens & Modules Matrix

| Screen / Module | Purpose | Privilege Tier |
|---|---|---|
| `Onboarding / Levels` (`OnboardingScreen`) | Device capability probe (`su`, Shizuku, Wi-Fi Direct) and mode selection | All Tiers |
| `Home / Sharing` (`HomeScreen`) | Start/stop toggle, live throughput, high-brightness QR dialog, proxy card & failure diagnostics | All Tiers |
| `Connected Devices` (`DevicesScreen`) | Live client list, daily data quota progress bar, speed caps & block/unblock controls | All Tiers (kernel enforcement on Root) |
| `Settings & Network` (`SettingsScreen`) | SSID/password config, Light/Dark/System theme, Arabic/English switcher & 80%/100% quota rules | All Tiers |
| `Root Tools Sheet` (`RootToolsSheet`) | Carrier TTL bypass (`1–255`), VPN hotspot (`tun+`/`wg+`), DNS AdBlock & hardware MAC changer | Root Only (`su`) |
| `Quick Settings Tile` (`MowazzeTileService`) | One-tap hotspot toggle and active client count in Android Quick Settings | System Quick Settings |

---

## 🚀 Getting Started & Build

### 1. Prerequisites
* **Android Studio:** Hedgehog (2023.1.1) or newer
* **JDK:** Java 17 or Java 21
* **Android SDK:** `compileSdk = 37`, `minSdk = 26` (Android 8.0+), `targetSdk = 36`

### 2. Clone the Repository
```powershell
git clone https://github.com/mahmoudteirdev/mowazze.git
cd mowazze
```

### 3. Build, Test & Verify
```powershell
# Point JAVA_HOME to JDK 17 or JDK 21
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-21.0.13.103-hotspot"

# Run all 107 unit tests
.\gradlew.bat test

# Build debug APK
.\gradlew.bat assembleDebug

# Build signed release APK (uses app/release.keystore configured in app/build.gradle.kts)
.\gradlew.bat assembleRelease
```

### 4. Install & Debug Fake Engine (Optional)
```powershell
# Install signed release build (or download Mowazze-v1.1.1.apk from GitHub Releases)
adb install -r app\build\outputs\apk\release\app-release.apk

# Debug-only: enable FakeShareEngine to preview all UI states without hardware tethering
adb shell run-as com.mowazze3 touch files/use_fake_engine
```

---

## 🛡️ Security, Testing & Documentation

* **Shell Input Validation:** `RootNetworkManager` strictly validates MAC addresses (`MAC_REGEX`), interface names (`IFACE_REGEX`), IPv4 octets (`0..255`), and TTL bounds (`1..255`) before executing `su -c` commands.
* **Isolated Firewall Chains:** Root operations use dedicated `MOWAZZE_TTL`, `MOWAZZE_VPN`, `MOWAZZE_ADBLOCK`, `MOWAZZE_BLOCK`, and `MOWAZZE_LIMIT` chains so existing system or VPN rules are never flushed.
* **Proxy Access Control:** `MowazzeProxyServer` enforces blocked IP rejection, `maxClients` limits, and per-IP token-bucket bandwidth throttling.
* **Manifest & Release Integrity:** `android:allowBackup="false"`, `ShareService` is `exported="false"`, `MowazzeTileService` requires `BIND_QUICK_SETTINGS_TILE`, and release builds are verified with **APK Signature Scheme v2**.
* **Automated Tests:** `107` unit tests across `9` test suites covering domain validation, proxy tunneling, daily quotas, locale wrapping, onboarding state, and repository failure diagnostics.

### Project Documentation
- [Technical Design](docs/TECHNICAL_DESIGN.md)
- [Device Feasibility Results](docs/spikes/RESULTS.md)
- [Developer Handoff Specification](HANDOFF.md)
- [Implementation Roadmap](ROADMAP.md)

---

## 📈 GitHub History & License

<p align="center">
  <img src="https://img.shields.io/github/last-commit/mahmoudteirdev/mowazze?style=flat-square&color=0D9488" alt="Last Commit" />
  <img src="https://img.shields.io/github/stars/mahmoudteirdev/mowazze?style=flat-square&color=FFB020" alt="GitHub Stars" />
  <img src="https://img.shields.io/github/downloads/mahmoudteirdev/mowazze/total?style=flat-square&color=1D4ED8" alt="Total Release Downloads" />
</p>

<p align="center">
  <img src="https://streak-stats.demolab.com?user=mahmoudteirdev&theme=transparent&hide_border=true" alt="Mahmoud Teir GitHub Streak" />
</p>

* **Author:** Mahmoud Teir ([@mahmoudteirdev](https://github.com/mahmoudteirdev))
* **Latest Release:** [`v1.1.1`](https://github.com/mahmoudteirdev/mowazze/releases/tag/v1.1.1) (`Mowazze-v1.1.1.apk`)
* **License:** Licensed under the **Apache License, Version 2.0**. Bundled `IBM Plex Sans Arabic` font files are licensed under the **SIL Open Font License (OFL 1.1)**.
