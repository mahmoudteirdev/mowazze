<p align="center">
  <img src="docs/readme/header.svg" alt="Mowazze - Wi-Fi & Hotspot Sharing Engine" width="100%" />
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android Version" />
  <img src="https://img.shields.io/badge/Kotlin-2.0.0-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Jetpack%20Compose-1.7-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white" alt="Compose" />
  <img src="https://img.shields.io/badge/Shizuku-API%20v23-2B579A?style=for-the-badge" alt="Shizuku" />
  <img src="https://img.shields.io/badge/Root-Magisk%20%7C%20KernelSU%20%7C%20APatch-E53935?style=for-the-badge" alt="Root" />
  <img src="https://img.shields.io/badge/Tests-107%20Passing-00C853?style=for-the-badge" alt="Tests" />
  <img src="https://img.shields.io/badge/Release-v1.1.1-0D9488?style=for-the-badge" alt="Release" />
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue?style=for-the-badge" alt="License" />
</p>

---

## 📖 Overview

**Mowazze** (`موزّع`) is an advanced, production-grade Android hotspot and Wi-Fi repeater engine crafted with **Jetpack Compose (Material 3)** and **Kotlin Coroutines**.

Designed to overcome OEM restrictions (such as Samsung devices turning off Wi-Fi when activating a native hotspot), Mowazze operates seamlessly across **three distinct permission tiers: No-Root, Shizuku, and Root**. It combines a dual-protocol (**HTTP/HTTPS + SOCKS5**) Wi-Fi Direct proxy repeater, privileged Shizuku tethering, and a native `uid=0` Root engine with isolated `iptables` chains—including carrier TTL mangling, VPN hotspot sharing (`tun+` / `wg+`), IPv4+IPv6 DNS AdBlock, MAC spoofing, and kernel bandwidth throttling.

---

## ✨ Key Features

### 1. Three Permission Tiers (Adaptive Sharing Architecture)

* **No-Root (Wi-Fi Direct & HTTP/SOCKS5 Proxy Repeater):**
  * Repeats an existing Wi-Fi network over **Wi-Fi Direct (P2P Group)** without disconnecting your phone from Wi-Fi.
  * Embedded coroutine proxy server multiplexing **HTTP/HTTPS `CONNECT`** and **SOCKS5 (RFC 1928)** on port `8245` (with automatic ephemeral fallback if busy).
  * Built-in Proxy Auto-Configuration (PAC) file served at `http://192.168.49.1:8245/proxy.pac` plus one-tap copy cards.
  * Screen-off resilience via `WifiLock` & `Partial WakeLock`, Wi-Fi/Location/Permission preflight diagnostics, and stabilized P2P group retry & polling.
  * Tracks per-client bytes through the proxy and enforces proxy IP blocking, max concurrent client caps, and token-bucket rate limits.
* **Shizuku (Privileged Native Tethering):**
  * Direct invocation of Android's private `ITetheringConnector` / `IConnectivityManager` through **Shizuku API v23**, creating a system-level hotspot without root.
  * Accurate read-only credential syncing (`getSoftApConfiguration`) and instant one-tap fallback to Wi-Fi Direct if the OEM blocks Wi-Fi upstream tethering.
* **Root Mode (`RootShareEngine` & Kernel Tools):**
  * Dedicated `uid=0` engine launching system tethering via `app_process` (`RootTetherHelper` with automatic `--as-shell` UID 2000 fallback) and `cmd wifi start-softap` fallback.
  * Real-time interface byte counters (`/sys/class/net/<iface>/statistics/`) and live client discovery via `ip neigh` + DHCP hostname resolution (`dnsmasq.leases`).
  * Isolated custom `iptables` chains (`MOWAZZE_*`) that never clobber existing system or VPN rules:
    * **Carrier Tethering Bypass (TTL & HL):** Preset (`64`, `65`, `128`) or custom (`1–255`) TTL mangling for IPv4 & IPv6.
    * **VPN Hotspot Sharing:** NAT masquerading and forwarding for both `tun+` and WireGuard `wg+` interfaces.
    * **Network-wide AdBlock:** Redirects IPv4 DNS (port 53) to AdGuard DNS (`94.140.14.14`) and rejects IPv6 DNS leaks.
    * **Hardware MAC Changer & Spoofer:** Auto-detects the active Wi-Fi interface, randomizes or applies custom MAC addresses, and restores the original on tap.
    * **Kernel Blocking & Throttling:** MAC packet drops (`MOWAZZE_BLOCK`) and `xt_hashlimit` bandwidth caps per client IP (`MOWAZZE_LIMIT`).

---

### 2. Device Management & Quota Protection

* **Real-time Client Discovery:** Displays device hostnames/types (Phone, Laptop, Tablet), IP addresses (or MAC fallback), active speed limit badges, and per-client proxy usage.
* **Per-device Bandwidth Throttling:** Throttle individual client speeds (1, 2, 5, 10 Mbps, or Unlimited).
* **Instant Client Blocking & Undo:** Immediate connection blocking with an interactive Snackbar undo action.
* **Max Client Caps:** Restrict simultaneous connections (1, 2, 3, 5, 8, 10, or Unlimited).
* **Daily Data Quota (80% Alert & 100% Auto-Stop):**
  * Configurable daily quota (1, 2, 5, 10 GB, or Unlimited) persisted in Jetpack DataStore.
  * Threshold alert at 80% and full-quota alert + optional **automatic session stop at 100%**.

---

### 3. Rapid Connect, Quick Settings & Modern UX

* **Quick Settings Tile (`MowazzeTileService`):** One-tap hotspot toggle and live client counter directly in the Android Quick Settings shade.
* **Full-Screen High-Brightness QR Code:** High-contrast QR dialog that temporarily raises screen brightness to maximum for instant scanning.
* **In-App Theme & Language Switchers:** Choose **System / Light / Dark** themes and **System / Arabic RTL / English** live inside Settings.
* **Large Screen & Tablet Dual-Pane:** Responsive layout utilizing `NavigationRail` and master-detail panes above 840dp.

---

## 📊 Capabilities Matrix

| Feature / Capability | No-Root Mode | Shizuku Mode | Root Mode |
|---|:---:|:---:|:---:|
| **Share Active Wi-Fi (Repeater)** | ✔ (Wi-Fi Direct) | ✔ (OEM dependent) | ✔ (Full Stack) |
| **Native System Hotspot** | ❌ (Manual setup) | ✔ (Automatic) | ✔ (`uid=0` Helper) |
| **Protocols Supported** | HTTP/S + SOCKS5 + PAC | System NAT | System NAT |
| **Connected Client Detection** | ✔ (P2P + Proxy IP) | ✔ (`ip neigh`) | ✔ (`ip neigh` + DHCP names) |
| **Per-Device Usage Tracking** | ✔ (via Proxy) | ❌ (OS restricted) | ⏳ (Total interface stats) |
| **Bandwidth & Speed Limiting** | ❌ (System hotspot; Proxy caps supported) | ❌ (UI list only) | ✔ (`iptables xt_hashlimit`) |
| **Device Blocking** | ❌ (Upgrade sheet) | ❌ (UI list only) | ✔ (Kernel `iptables` MAC drop) |
| **Carrier TTL Bypass & Custom TTL** | ❌ | ❌ | ✔ (`iptables` & `ip6tables`) |
| **Share Active VPN (`tun+` / `wg+`)** | ❌ | ❌ | ✔ (Isolated NAT chains) |
| **Network AdBlock + IPv6 Leak Block** | ❌ | ❌ | ✔ (DNS Redirection) |
| **Hardware MAC Address Changer** | ❌ | ❌ | ✔ (Auto-detected iface) |

---

## 🏗️ Architecture & Project Structure

The project follows Clean Architecture principles with unidirectional data flow (`StateFlow` / Coroutines):

```text
com.mowazze3
├── data/
│   ├── proxy/               # Dual HTTP/HTTPS + SOCKS5 embedded proxy (MowazzeProxyServer)
│   ├── root/                # Root iptables manager & uid=0 app_process helper (RootNetworkManager, RootTetherHelper)
│   ├── AdaptiveShareEngine  # Routes dynamically between Root, Shizuku, Android10, and WifiDirect engines
│   ├── RootShareEngine      # Native su hotspot controller, /sys counters, and DHCP hostname lookup
│   ├── WifiDirectShareEngine# Wi-Fi Direct P2P Group repeater engine with WakeLock/WifiLock
│   ├── ShizukuShareEngine   # Privileged tethering engine powered by Shizuku API (Android 11+)
│   ├── Android10ShareEngine # System tethering engine for Android 8–10
│   ├── DataStoreSettings    # Jetpack DataStore persistence for network, quotas, theme, & policies
│   └── ShareRepository      # Single Source of Truth orchestrating sessions, quotas, & policy sync
├── domain/                  # Pure Kotlin models, validation, capabilities, and daily quota logic
├── service/                 # ShareService foreground service & MowazzeTileService Quick Settings tile
└── ui/
    ├── home/                # Home screen, full-screen QR dialog, proxy & PAC setup cards
    ├── devices/             # Client list, quota progress card, speed limits, and blocking sheets
    ├── settings/            # Settings, theme/language pickers, network config, & RootToolsSheet
    ├── onboarding/          # First-run wizard, modern root/Shizuku probing, & linking steps
    └── theme/               # Material 3 Light/Dark color schemes, typography, shapes, & tokens
```

---

## 🛠️ Building & Development

### Prerequisites
* **Android Studio:** Hedgehog (2023.1.1) or newer
* **JDK:** Java 17 or Java 21
* **Android SDK:** Compile SDK 37, Min SDK 26 (Android 8.0 Oreo)

### Build Commands (PowerShell)
```powershell
# Ensure JAVA_HOME points to JDK 17/21
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-21.0.13.103-hotspot"

# Run all 107 unit tests
.\gradlew.bat test

# Build debug APK
.\gradlew.bat assembleDebug

# Build signed release APK
.\gradlew.bat assembleRelease
```

### Installing via ADB
```powershell
adb install -r app\build\outputs\apk\release\app-release.apk
```

---

## 📦 Releases

Download pre-compiled and signed APK packages directly from the [GitHub Releases](https://github.com/mahmoudteirdev/mowazze/releases) page.

* **Latest Release:** `v1.1.1`
* **Package Name:** `com.mowazze3`
* **Signature Scheme:** APK Signature Scheme v2 (Signed & Verified)

---

## 📄 License

This project is licensed under the **Apache License, Version 2.0**.
Included fonts (`IBM Plex Sans Arabic`) are licensed under the **SIL Open Font License (OFL 1.1)**.
