# VortexVPN Mobile (Android APK)

**VortexVPN Mobile** is the dedicated Android edition built with **Kotlin + Jetpack Compose + Xray-core (`libv2ray`) + C `hev-socks5-tunnel`**.

## Download & Install (Android 10+)
1. Go to the **[Latest Releases Page](https://github.com/thenudasahas2008/VortexVPN-Mobile/releases/latest)**.
2. Download **`VortexVPN-v1.0.15.apk`** on your phone.
3. Open the downloaded `.apk` (enable **Install unknown apps** if prompted by Android).
4. Grant VPN connection permission when tapping **CONNECT**, and tap **Allow** on the **Unrestricted Background Battery** banner for maximum resilience across phone calls and Recents swipes.

> **Automatic Updates:** VortexVPN Mobile automatically checks this repository's GitHub Releases when opened and shows a popup with **Download & Install** whenever a newer `.apk` is released. You can also check manually in **Settings -> App Updates -> Check Updates**.

## Key Mobile Features
- **Instant Full-Speed 4G / 5G / Wi-Fi:** `64 KB` per-session `hev-socks5-tunnel` ring buffers (`limit-nofile: 65535`), `1500` standard MTU, and `4 MB` Xray relay buffers for stable high-speed uploads & downloads without memory stalls.
- **Recents Swipe Survival:** Foreground `VpnService` (`stopWithTask="false"`, `START_STICKY`) stays active even if swiped away from Recents - disconnect strictly from inside the app.
- **Phone Call Resilience:** Holds `PARTIAL_WAKE_LOCK` and handles carrier VoLTE / 4G / 5G / Wi-Fi handoffs seamlessly via `ConnectivityManager.NetworkCallback` without dropping the tunnel.
- **Config Import & Tuning:** `vless://`, `vmess://`, `trojan://`, `ss://`, `wireguard://`, WireGuard `.conf`, JSON, Subscription URLs, Clipboard Paste, File import, SNI/Host/Transport/uTLS tuning & Auto-SNI cert mismatch handling.
- **Ookla-Style 270° Speed Test & Site Tester:** Multi-mirror Download/Upload/Ping/Jitter gauge + `online-fix.me` reachability checker.

## Recent Updates (`v1.0.13` - `v1.0.15`)
- **v1.0.15:** Added one-click **Copy** button on Shield and Config cards to export shareable config links (`vless://`, `trojan://`, `ss://`, etc., including tuned edits) directly to clipboard.
- **v1.0.14:** Added automatic silent-stall detection and core tunnel recovery when receive bytes stall with repeated failed health checks.
- **v1.0.13:** Removed Google Play Protect false-positive triggers, migrated Xray v26.12 flat `settings` + TLS SHA-256 pinning (`pinnedPeerCertSha256`), IPv4-only TUN fallback, and explicit VPN permission/establish error reporting.

## Build APK from Source
Requirements: **JDK 17+**, **Android SDK (compileSdk 36 / targetSdk 35)**, and `app/vortexvpn-release.jks` signing keystore.
```powershell
.\gradlew.bat test assembleRelease
# Signed APK output: app\build\outputs\apk\release\app-release.apk
```

## Related Repository
- **Windows PC Edition:** [VortexVPN-PC](https://github.com/thenudasahas2008/VortexVPN-PC)
