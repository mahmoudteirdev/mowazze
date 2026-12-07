# Mowazze Technical Design

This document describes the runtime architecture, session lifecycle, engine routing, persistence schema, and security boundaries of **Mowazze** (`com.mowazze3`).

---

## 1. System Architecture

Mowazze follows unidirectional data flow (UDF) with **Jetpack Compose** at the presentation layer, `ShareRepository` as the single source of truth, and `AdaptiveShareEngine` dynamically delegating hotspot lifecycle, telemetry, and policy enforcement to the active privilege tier.

```mermaid
flowchart LR
  UI["Jetpack Compose UI<br/>(Home, Devices, Settings, Onboarding)"] --> Repo["ShareRepository<br/>(StateFlow & SharedFlow)"]
  Service["ShareService & MowazzeTileService<br/>(Foreground Service + QS Tile)"] --> Repo
  Repo --> Store["DataStoreSettingsStore & AppLocale<br/>(Preferences DataStore + SharedPrefs)"]
  Repo --> Router["AdaptiveShareEngine"]

  Router -->|"No-Root"| P2P["WifiDirectShareEngine<br/>(WifiP2pManager + WakeLock/WifiLock)"]
  P2P --> Proxy["MowazzeProxyServer<br/>(HTTP CONNECT + SOCKS5 + PAC :8245)"]

  Router -->|"Shizuku (API 30+ / 26-29)"| Shizuku["ShizukuShareEngine / Android10ShareEngine<br/>(ITetheringConnector / IConnectivityManager)"]

  Router -->|"Root (uid=0)"| Root["RootShareEngine<br/>(su + RootTetherHelper app_process)"]
  Root --> NetMgr["RootNetworkManager<br/>(iptables/ip6tables MOWAZZE_* chains)"]
```

---

## 2. Critical Session & Diagnostic Flow

When the user taps **Start**, `HomeScreen` checks runtime permissions (`POST_NOTIFICATIONS`, `NEARBY_WIFI_DEVICES` / `ACCESS_FINE_LOCATION` on No-Root), then delegates to `ShareRepository.start()`. Engines return structured `StartResult.Failed(reason, detail)` on errors so the UI renders targeted recovery actions instead of generic failures.

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant UI as HomeScreen
  participant Repo as ShareRepository
  participant Router as AdaptiveShareEngine
  participant Engine as Active Engine (P2P / Shizuku / Root)
  participant FGS as ShareService

  User->>UI: Tap Start Sharing
  UI->>UI: Preflight runtime permissions
  UI->>Repo: start()
  Repo->>Repo: state = ShareState.Starting
  Repo->>Router: start(NetworkConfig)
  Router->>Engine: start(config)

  alt Startup succeeds
    Engine-->>Repo: StartResult.Started
    Repo->>Engine: syncPolicies(blockedIds, blockedIps, speedLimits, maxDevices)
    Repo->>Repo: state = ShareState.On(ssid, clients, hasInternet, downMbps)
    Repo-->>FGS: Foreground service started (connectedDevice)
    loop Telemetry snapshots
      Engine-->>Repo: EngineEvent.Snapshot(clients, hasInternet, downMbps, sessionBytes)
      Repo->>Repo: Update DailyUsage, check 80% / 100% quota alerts
    end
  else Startup fails
    Engine-->>Repo: StartResult.Failed(FailReason, detail)
    Repo->>Repo: state = ShareState.Failed(reason, detail)
    Repo-->>UI: Render ErrorCard + quick fix button & LTR detail
  end
```

---

## 3. Domain & Persistence Model

Mowazze persists user configuration and daily traffic accounting locally via **Jetpack Preferences DataStore** (`DataStoreSettingsStore`), while live session state is held in memory by `ShareRepository`.

```mermaid
erDiagram
  APP_SETTINGS {
    string level "NO_ROOT | SHIZUKU | ROOT"
    string ssid "Hotspot SSID"
    string password "WPA2 Passphrase"
    boolean notifyNewDevice
    long dataQuotaBytes "Nullable daily cap"
    boolean alertQuota80
    boolean autoStopOnQuota
    string themeMode "SYSTEM | LIGHT | DARK"
    int maxDevices "Nullable max clients"
    int ttlValue "Nullable 1..255"
    boolean vpnTethering
    boolean adBlockDns
    string customMac "Nullable spoofed MAC"
  }

  DAILY_USAGE {
    string date "ISO-8601 local date"
    long bytes "Accumulated bytes today"
  }

  SHARE_STATE {
    string status "Off | Starting | On | Failed"
    string failReason "WIFI_OFF | LOCATION_DISABLED | ROOT_DENIED | ..."
    string detail "Diagnostic message"
  }

  CONNECTED_CLIENT {
    string id "MAC or IP identifier"
    string name "Hostname or device kind label"
    string ip "IPv4 address"
    long usageBytesToday
    boolean blocked
    string speedLimit "Optional Mbps cap"
    string kind "PHONE | LAPTOP | TABLET | OTHER"
  }

  APP_SETTINGS ||--o{ CONNECTED_CLIENT : "enforces block & speed policies on"
  APP_SETTINGS ||--|| DAILY_USAGE : "applies quota thresholds to"
  SHARE_STATE ||--o{ CONNECTED_CLIENT : "tracks active"
```

---

## 4. Privilege Tiers & Engine Routing

| Tier | Engine Class | Control Mode | Key System Mechanism |
|---|---|---|---|
| **No-Root** | `WifiDirectShareEngine` | `READ_WRITE` | `WifiP2pManager.createGroup` + embedded `MowazzeProxyServer` (`HTTP CONNECT`, `SOCKS5`, `/proxy.pac`) |
| **Shizuku (Android 11+)** | `ShizukuShareEngine` | `READ_ONLY` | `ITetheringConnector` via `ShizukuBinderWrapper` + `HiddenApiBypass` |
| **Shizuku / System (Android 8–10)** | `Android10ShareEngine` | `NONE` | `IConnectivityManager.startTethering` via Shizuku or `WRITE_SETTINGS` |
| **Root (`su`)** | `RootShareEngine` | `READ_ONLY` | `RootTetherHelper` via `app_process` (`uid=0` / `--as-shell` fallback) + `cmd wifi start-softap` fallback |

---

## 5. Security & Isolation Design

* **Input Validation Before Shell Execution:** `RootNetworkManager` strictly validates MAC addresses (`MAC_REGEX`), interface names (`IFACE_REGEX`), IPv4 octets (`0..255`), and TTL range (`1..255`) before constructing `su -c` commands.
* **Isolated `iptables` Chains:** All kernel rules operate inside dedicated `MOWAZZE_TTL`, `MOWAZZE_VPN`, `MOWAZZE_ADBLOCK`, `MOWAZZE_BLOCK`, and `MOWAZZE_LIMIT` chains, preserving existing system and VPN routing rules.
* **Proxy Access Enforcement:** `MowazzeProxyServer` rejects blocked IPs before tunneling, enforces `maxClients`, and applies token-bucket bandwidth throttling per client IP while exempting `/proxy.pac` discovery.
* **Manifest Hardening:** `android:allowBackup="false"`, `ShareService` is non-exported (`android:exported="false"`), and `MowazzeTileService` requires `android.permission.BIND_QUICK_SETTINGS_TILE`.
