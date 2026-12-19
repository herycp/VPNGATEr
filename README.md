<div align="center">

# 🛡️ VPNGATEr

**Modern, Lightweight, Multi-Protocol Android VPN Client for VPN Gate**

[![Build & Release](https://img.shields.io/github/actions/workflow/status/USERNAME/VPNGATEr/release.yml?style=for-the-badge&logo=githubactions&logoColor=white&label=Build)](https://github.com/USERNAME/VPNGATEr/actions)
[![Release](https://img.shields.io/github/v/release/USERNAME/VPNGATEr?style=for-the-badge&logo=android&logoColor=white&color=38BDF8)](https://github.com/USERNAME/VPNGATEr/releases)
[![Platform](https://img.shields.io/badge/Platform-Android%207.0%2B-34D399?style=for-the-badge&logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-Android-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](#)
[![Ads Free](https://img.shields.io/badge/Ads-Free-F97316?style=for-the-badge)](#)

*Ad-free • Dynamic CSV/JSON mirrors • Progress-tracked loading • Real-time diagnostic logs*

---

[✨ Features](#-key-features) •
[🔌 Protocols](#-supported-protocols) •
[📡 Mirrors](#-dynamic-mirror-system) •
[📊 Status & Monitoring](#-status--monitoring) •
[🏗️ Structure](#-project-structure) •
[🚀 Build & Release](#-build--release-automation)

</div>

---

## ✨ Key Features

- **🚫 Ad-Free & Lean** — Legacy ad SDKs and unused layouts are removed so `DataUtil.hasAds()` returns `false` out of the box.
- **🌐 Multi-Protocol VPN** — Connect using **OpenVPN**, **SoftEther VPN**, **MS-SSTP**, or **L2TP/IPsec** (on supported Android versions) from the server detail view.
- **📡 Dynamic Mirror Sources (`mirrors.json`)** — Add, swap, or retire CSV/JSON feeds from GitHub without rebuilding the APK.
- **⚡ Progress-Tracked Loading** — Background fetching and parsing with **0%–100%** progress indicators, stage labels, and duplicate-request guards when switching tabs.
- **🎛️ Filtering, Sorting & Preferences** — Grouped dark-card settings for *API & Server Filters*, *Connection & Security* (including **Trust All VPNGate Certificates**), and *Notifications & Cache*.
- **📈 Live Traffic & Route View** — Real-time `TrafficGraphView` telemetry and route preview in the **Status** tab.
- **📝 Real-Time Diagnostic Logs** — Inspect API responses, CSV/JSON parsing, and VPN state updates via `AppLogger`.

---

## 🔌 Supported Protocols

| Protocol | Mode | Notes |
| :--- | :---: | :--- |
| **OpenVPN** | TCP / UDP | Uses server `.ovpn` profiles with custom DNS and split-tunneling support. |
| **SoftEther VPN** | TCP / UDP | Tracks handshake and session states through `TLS_HANDSHAKE` and `CONNECTED`. |
| **MS-SSTP** | TCP (SSL) | Integrates with `SstpVpnService` / `OscPrefKey` settings and split-tunneling. |
| **L2TP/IPsec** | UDP | Available on Android versions below Android 13 (API 33). |

> ⚠️ **Security Notice**  
> VPN Gate nodes are run by public volunteers. Enabling **Trust All VPNGate Certificates** bypasses CA validation to help reach self-signed endpoints, which increases exposure to man-in-the-middle (MITM) attacks—use with caution.

---

## 📡 Dynamic Mirror System

Store your upstream feed list in a single **`mirrors.json`** file in your repository to update sources without shipping a new APK.

```json
{
  "updated_at": "2026-12-19",
  "mirrors": [
    {
      "id": "official",
      "name": "VPN Gate Official (Auto HTTPS/HTTP)",
      "type": "csv",
      "url": "https://www.vpngate.net/api/iphone/"
    },
    {
      "id": "svg8bit_csv",
      "name": "svg8bit Mirror (Standard CSV)",
      "type": "csv",
      "url": "https://raw.githubusercontent.com/svg8bit/vpngate-pool/refs/heads/main/servers.csv"
    },
    {
      "id": "fdciabdul_json",
      "name": "fdciabdul Scraper (Full JSON)",
      "type": "json",
      "url": "https://raw.githubusercontent.com/fdciabdul/Vpngate-Scraper-API/refs/heads/main/json/data.json"
    },
    {
      "id": "badlucknoman_json",
      "name": "badlucknoman API (Compact JSON)",
      "type": "json",
      "url": "https://raw.githubusercontent.com/badlucknoman/vpngate-api/refs/heads/main/servers.json"
    }
  ]
}
```

### Auto-Detected Formats in `MirrorParser.kt`

1. **Standard VPN Gate CSV** (`*vpn_servers` / `#HostName,IP,...`).
2. **Full JSON Schema** (`servers` array with `hostname`, `ip`, `countrylong`, `openvpn_configdata_base64`, etc.).
3. **Compact JSON Schema** (`servers` array with `host`, `ip`, `country`, `ovpn_base64`, etc.).

---

## 📊 Status & Monitoring

- **`TrafficGraphView`** — Dual-series custom canvas chart for live download and upload throughput.
- **`StatusFragment`** — Displays active protocol/IP state, route preview in `WebView`, and tunneling controls (LAN bypass, custom MTU, and app filter).

---

## 🏗️ Project Structure

```text
VPNGATEr/
├── .github/workflows/
│   ├── release.yml                  # Build & publish APK to GitHub Releases
│   ├── pages.yml                    # Deploy static assets / mirrors.json to GitHub Pages
│   └── cleanup-unused-files.yml     # Automated cleanup for legacy files
├── app/src/main/
│   ├── java/com/vpngater/app/
│   │   ├── activities/              # MainActivity, DetailActivity, L2TPConnectActivity
│   │   ├── fragments/               # HomeFragment, SettingFragment, LogFragment, StatusFragment
│   │   ├── models/                  # VPNGateConnection, VPNGateConnectionList
│   │   ├── utils/                   # DataUtil, MirrorParser, AppLogger, ExcludeAppsManager
│   │   ├── viewmodels/              # ConnectionListViewModel
│   │   └── views/                   # TrafficGraphView
│   └── res/layout/                  # activity_detail, activity_main, fragment_home, fragment_setting, fragment_status
└── README.md
```

---

## 🚀 Build & Release Automation

### 1. Local Build

```bash
git clone --recurse-submodules https://github.com/USERNAME/VPNGATEr.git
cd VPNGATEr
chmod +x gradlew
./gradlew assembleFreeDebug
```

### 2. GitHub Actions Releases

- **Tag push:**
  ```bash
  git tag v1.0.0
  git push origin v1.0.0
  ```
- **Manual trigger:** Open **Actions** → **Release APK to GitHub** → **Run workflow**.

---

## 🙏 Credits & License

- Server lists are provided by the public **[VPN Gate](https://www.vpngate.net/)** project.
- Third-party protocol components (**OpenVPN**, **SoftEther**, **Open-SSTP-Client**) follow their respective repository licenses.

<div align="center">
  <sub>Built for cleaner, more transparent VPN connections on Android.</sub>
</div>
