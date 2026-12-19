VPNGATEr
Klien VPN Android multi-protokol untuk daftar server publik VPN Gate (vpngate.net) yang mendukung OpenVPN (TCP/UDP), SoftEther (TCP/UDP), MS-SSTP, serta opsi L2TP (pada Android versi yang didukung).
> ⚠️ Catatan Keamanan & Penggunaan
> Server VPN Gate dioperasikan oleh relawan publik. Mengaktifkan opsi Percayai Semua Sertifikat VPNGate melewati validasi otoritas sertifikat (CA) untuk membantu koneksi dengan sertifikat self-signed, namun meningkatkan risiko man-in-the-middle (MITM)—gunakan secara bijak.
> 
Fitur Utama
 * Multi-Protokol VPN: Koneksi lewat OpenVPN, SoftEther, MS-SSTP, dan L2TP (dengan split-tunneling / pengecualian aplikasi).
 * Sumber API & Mirror Fleksibel: Mendukung endpoint resmi ([https://www.vpngate.net/api/iphone/](https://www.vpngate.net/api/iphone/) / fallback HTTP) serta indeks mirror berbasis JSON/CSV (seperti skema servers.csv dan JSON servers dari repositori komunitas).
 * Filter & Urutan Server: Penyaringan negara bawaan, pengaturan sertakan server UDP, serta pengurutan berbasis skor/performa di sisi klien.
 * Preferensi Modern & Diagnostik: Pengaturan terkelompok (API & Filter, Koneksi & Keamanan, Notifikasi & Cache), pemantauan status/statistik trafik, serta pencatatan log diagnostik.
Struktur Proyek (Ringkas)
VPNGATEr/
├── .github/workflows/          # Workflow CI/CD (build, release APK, GitHub Pages)
├── app/src/main/
│   ├── java/com/vpngater/app/
│   │   ├── activities/         # MainActivity, DetailActivity, L2TPConnectActivity
│   │   ├── fragment/           # SettingFragment, LogFragment, StatusFragment
│   │   ├── models/             # VPNGateConnection, VPNGateConnectionList
│   │   ├── utils/              # DataUtil, AppPrefs, MirrorParser, AppLogger
│   │   └── viewmodels/         # ConnectionListViewModel
│   └── res/layout/             # Layout XML (termasuk fragment_setting.xml)
└── README.md

Build & Rilis
Build Lokal (Gradle)
chmod +x gradlew
./gradlew assembleFreeDebug

Otomatisasi GitHub Actions
 * Release APK: Dorong tag v* (misalnya v1.0.0) atau jalankan workflow manual untuk memublikasikan APK ke GitHub Releases.
 * GitHub Pages (Opsional): Publikasikan aset statis/indeks mirror (seperti mirrors.json / source-link.json) dari folder docs/.
Konfigurasi Mirror (mirrors.json)
Contoh struktur indeks mirror untuk memperbarui daftar sumber tanpa rebuild APK:
{
  "updated_at": "2026-12-19",
  "mirrors": [
    {
      "id": "official",
      "name": "VPN Gate Resmi (Auto HTTPS/HTTP)",
      "type": "csv",
      "url": "https://www.vpngate.net/api/iphone/"
    }
  ]
}

Lisensi & Kredit
 * Data server berasal dari proyek publik VPN Gate (vpngate.net).
 * Komponen protokol pihak ketiga mengikuti lisensi masing-masing pustaka di dalam reposito
 * ri.
