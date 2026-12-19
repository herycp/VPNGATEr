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
[📊 Status & Monitoring](#-status--traffic-monitoring) •
[🏗️ Structure](#-project-structure) •
[🚀 Build & Release](#-build--release-automation)

</div>

---

## ✨ Key Features

- **🚫 Ad-Free & Lean** — Legacy ad SDKs and unused layouts are removed so `DataUtil.hasAds()` returns `false` out of the box[span_0](start_span)[span_0](end_span)[span_1](start_span)[span_1](end_span).
- **🌐 Multi-Protocol VPN** — Connect using **OpenVPN**, **SoftEther VPN**, **MS-SSTP**, or **L2TP/IPsec** (on supported Android versions) from the server detail view[span_2](start_span)[span_2](end_span)[span_3](start_span)[span_3](end_span)[span_4](start_span)[span_4](end_span).
- **📡 Dynamic Mirror Sources (`mirrors.json`)** — Add, swap, or retire CSV/JSON feeds from GitHub without rebuilding the APK[span_5](start_span)[span_5](end_span).
- **⚡ Progress-Tracked Loading** — Background fetching and parsing with **0%–100%** progress indicators, stage labels, and duplicate-request guards when switching tabs[span_6](start_span)[span_6](end_span).
- **🎛️ Filtering, Sorting & Preferences** — Grouped dark-card settings for *API & Server Filters*, *Connection & Security* (including **Trust All VPNGate Certificates**), and *Notifications & Cache*[span_7](start_span)[span_7](end_span).
- **📈 Live Traffic & Route View** — Real-time `TrafficGraphView` telemetry and route preview in the **Status** tab[span_8](start_span)[span_8](end_span)[span_9](start_span)[span_9](end_span).
- **📝 Real-Time Diagnostic Logs** — Inspect API responses, CSV/JSON parsing, and VPN state updates via `AppLogger`[span_10](start_span)[span_10](end_span)[span_11](start_span)[span_11](end_span).

---

## 🔌 Supported Protocols

| Protocol | Mode | Notes |
| :--- | :---: | :--- |
| **OpenVPN** | TCP / UDP | Uses server `.ovpn` profiles with custom DNS and split-tunneling support[span_12](start_span)[span_12](end_span). |
| **SoftEther VPN** | TCP / UDP | Tracks handshake and session states through `TLS_HANDSHAKE` and `CONNECTED`[span_13](start_span)[span_13](end_span). |
| **MS-SSTP** | TCP (SSL) | Integrates with `SstpVpnService` / `OscPrefKey` settings and split-tunneling[span_14](start_span)[span_14](end_span). |
| **L2TP/IPsec** | UDP | Available on Android versions below Android 13 (API 33)[span_15](start_span)[span_15](end_span). |

> ⚠️ **Security Notice**  
> VPN Gate nodes are run by public volunteers[span_16](start_span)[span_16](end_span)[span_17](start_span)[span_17](end_span). Enabling **Trust All VPNGate Certificates** bypasses CA validation to help reach self-signed endpoints, which increases exposure to man-in-the-middle (MITM) attacks—use with caution[span_18](start_span)[span_18](end_span)[span_19](start_span)[span_19](end_span).

---

## 📡 Dynamic Mirror System

Store your upstream feed list in a single **`mirrors.json`** file in your repository to update sources without shipping a new APK[span_20](start_span)[span_20](end_span).

```json
{
  "updated_at": "2026-12-19",
  "mirrors": [
    {
      "id": "official",
      "name": "VPN Gate Official (Auto HTTPS/HTTP)",
      "type": "csv",
      "url": "[https://www.vpngate.net/api/iphone/](https://www.vpngate.net/api/iphone/)"
    },
    {
      "id": "svg8bit_csv",
      "name": "svg8bit Mirror (Standard CSV)",
      "type": "csv",
      "url": "[https://raw.githubusercontent.com/svg8bit/vpngate-pool/refs/heads/main/servers.csv](https://raw.githubusercontent.com/svg8bit/vpngate-pool/refs/heads/main/servers.csv)"
    },
    {
      "id": "fdciabdul_json",
      "name": "fdciabdul Scraper (Full JSON)",
      "type": "json",
      "url": "[https://raw.githubusercontent.com/fdciabdul/Vpngate-Scraper-API/refs/heads/main/json/data.json](https://raw.githubusercontent.com/fdciabdul/Vpngate-Scraper-API/refs/heads/main/json/data.json)"
    },
    {
      "id": "badlucknoman_json",
      "name": "badlucknoman API (Compact JSON)",
      "type": "json",
      "url": "[https://raw.githubusercontent.com/badlucknoman/vpngate-api/refs/heads/main/servers.json](https://raw.githubusercontent.com/badlucknoman/vpngate-api/refs/heads/main/servers.json)"
    }
  ]
}
