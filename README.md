[![Buy Me a Coffee](https://img.shields.io/badge/Buy%20Me%20a%20Coffee-hummersoft-FFDD00?logo=buymeacoffee&logoColor=black)](https://buymeacoffee.com/hummersoft)

# WiFi VPN

**Version 1.6.0**

Android app that monitors **trusted Wi‑Fi networks** in the background and automatically controls a VPN tunnel — **WireGuard**, **OpenVPN** or **IKEv2/IPsec**:

| Network state | VPN action |
|---------------|------------|
| Connected to a **trusted** SSID | VPN **off** |
| Other Wi‑Fi, or no Wi‑Fi | VPN **on** |

Built with **Kotlin + Jetpack** (AGP 9 built-in Kotlin, Foreground Service, ConnectivityManager, DataStore, Material 3), the official WireGuard tunnel library (`com.wireguard.android:tunnel`), an OpenVPN client written for this app in Kotlin, and Android's own IKEv2 VPN (`VpnManager`).

## Screenshots

| Main | Configuration | About |
|:----:|:-------------:|:-----:|
| ![Main screen — monitoring on](docs/screenshots/main-monitoring.png) | ![Configuration](docs/screenshots/configuration.png) | ![About dialog](docs/screenshots/about-1.4.0.png) |

| Home-screen widgets (2×2 + 4×1) |
|:------------------------------:|
| ![Home-screen widgets — 2×2 status and 4×1 bar](docs/screenshots/widgets-1.4.4.png) |

- **Main** — status card (monitoring, Wi‑Fi, VPN, active profile and protocol), VPN transfer stats while the tunnel is on, and start/stop control  
- **Configuration** — VPN profile (import or edit), trusted networks, exclusions, retries, Always-on VPN / block connections without VPN, permissions, and diagnostic log (section **(i)** help)  
- **About** — app name, version, contact email, year, open-source licenses, and a short note on the diagnostic log  
- **Widgets** — 2×2 status card and 4×1 compact bar (profile name + **Monitoring: ON/OFF**, then **VPN: ON/OFF**, session totals + handshake age when a WireGuard VPN is on, Start/Stop)  


## Contact

- **Email:** [hummersoft@mailbox.org](mailto:hummersoft@mailbox.org)

## Download

Signed release APKs are published as **[GitHub Release assets](https://github.com/offsyanka99/WiFi-VPN/releases)** (not stored in git, to keep the repository small). Only the **current** release and up to **two previous** versions are kept for download.

| Version | Download |
|---------|----------|
| **Latest** | [Releases](https://github.com/offsyanka99/WiFi-VPN/releases/latest) |
| **1.6.0** | [v1.6.0](https://github.com/offsyanka99/WiFi-VPN/releases/tag/v1.6.0) |
| **1.5.1** | [v1.5.1](https://github.com/offsyanka99/WiFi-VPN/releases/tag/v1.5.1) |
| **1.5.0** | [v1.5.0](https://github.com/offsyanka99/WiFi-VPN/releases/tag/v1.5.0) |

Install with:

```bash
# After downloading the APK from the GitHub release page:
adb install -r wifi-vpn-1.6.0-release.apk
```

## Changelog

Release history is in [CHANGELOG.md](CHANGELOG.md). The current app version is **1.6.0**.

## Branches

| Branch | Purpose |
|--------|---------|
| **`release/1.0`** | Stable **v1.0** release line (bugfixes only if needed) |
| **`main`** | Ongoing development for future versions |

Download tags currently published: `v1.6.0` / `v1.5.1` / `v1.5.0`. Older notes are in [CHANGELOG.md](CHANGELOG.md).

## Features

- **Three VPN protocols, one app, one tunnel at a time** — WireGuard, OpenVPN (UDP and TCP) and IKEv2/IPsec. Every protocol can be **imported from a file** or **typed in** on a form; both save the same profile text
- **Configuration** page for the VPN profile, trusted networks, app exclusions, VPN retries, VPN permission, Always-on VPN and block connections without VPN, battery optimization, unused-app setting, auto-start, location all the time, and diagnostic log
- **Trusted Wi‑Fi list** — add SSIDs manually or from the current network; VPN turns off only on those networks
- **Foreground service** with a persistent status notification while monitoring
- **One app-owned `VpnService`** builds the tunnel interface for WireGuard (userspace Go backend) and OpenVPN; IKEv2 runs in Android's platform VPN
- Profiles and all their secrets (keys, passwords, certificates) in **Android Keystore–backed encrypted storage** (not plain backup)
- **Exclude apps** from the VPN (e.g. Android Auto); multi-select list with search (WireGuard and OpenVPN — Android's IKEv2 VPN cannot exclude apps, and the app says so)
- Configurable **VPN connect retries** (attempts + delay) with progress in the notification; attempts are not used up while the phone has no network at all
- **Lost-connection detection and automatic reconnect** per protocol, immediate reconnect when a network returns, and a background recovery with growing pauses after the retries give up (see [Connection loss, power and reboot](#connection-loss-power-and-reboot))
- **Diagnostic log** (opt-in; network / VPN / tunnel / config events) with email share for troubleshooting; network names, access point addresses and the VPN server host are pseudonymised; keys, passwords and certificates are never written
- **Weekly permission check** with alert notification if critical permissions are disabled
- **Auto-start after reboot** (optional switch; requires a profile + at least one trusted SSID); also starts when Android launches the app as the **Always-on VPN**
- **Location all the time** switch (optional) so trusted Wi‑Fi is recognised right after a reboot without opening the app
- **Battery optimization** exemption request and **Manage app if unused** shortcut (system settings)
- **Quick Settings tile** to start/stop monitoring (label = profile name when loaded)
- **VPN transfer stats** (main screen): live download/upload speed and session totals for WireGuard and OpenVPN, last handshake age for WireGuard; IKEv2 shows that Android does not report counters instead of zeros
- **Home-screen widgets** (2×2 status and 4×1 bar) to glance **Monitoring: ON/OFF**, Wi‑Fi, **VPN: ON/OFF**, session totals when VPN is on, and start/stop
- Location / nearby Wi‑Fi permission (needed to read SSIDs), and notification permission
- **Fail closed** — a Wi‑Fi network that cannot be identified is treated as untrusted (VPN on); during reconnect attempts the tunnel interface stays up, so apps are not silently moved to the unprotected network
- **Screen off / locked** — monitor keeps a correct trusted/untrusted decision when the system redacts the SSID; VPN still turns on after leaving trusted Wi‑Fi

## Protocols

| | WireGuard | OpenVPN | IKEv2/IPsec |
|---|---|---|---|
| Import | `.conf` (`[Interface]` / `[Peer]`, several peers kept) | `.ovpn` with inline `<ca>`, `<cert>`/`<key>` or `<pkcs12>`, `<tls-auth>`, `<tls-crypt>`, `<tls-crypt-v2>`, `<auth-user-pass>`, `<crl-verify>`, `<peer-fingerprint>`, `<connection>` blocks | `key=value` text (`server`, `identity`, `username`/`eap_identity`, `password`, `psk`, `auth`, `<ca>`/`<cert>`/`<key>`) or a strongSwan **`.sswan`** file |
| Manual form | private key (with generator), addresses, DNS, MTU, peer key, pre-shared key, endpoint, allowed IPs, keepalive | server, port, UDP/TCP, CA, certificate + key (PEM or PKCS#12), username/password, tls-auth / tls-crypt / tls-crypt-v2 key, route all traffic | server, IKE identity, one of: pre-shared key, EAP-MSCHAPv2 username + password (+ optional CA), certificate + private key (PEM or PKCS#12) |
| Engine | wireguard-go on the app's TUN | the app's own Kotlin OpenVPN client on the app's TUN | Android platform VPN (`VpnManager`, `Ikev2VpnProfile`) |
| Android | 8.0+ | 8.0+ | 11+ on devices with the IPsec tunnel feature |
| Per-app exclusions | yes | yes | no (platform limitation) |
| Health signal | recent handshake; idle tunnels are not "dead" | push reply + traffic; ping / ping-restart from the server | platform state (Android 13+) and the VPN network |

OpenVPN details: TLS 1.2/1.3 control channel that trusts only the profile's CA (or a pinned `peer-fingerprint`), `remote-cert-tls`, `verify-x509-name`, `remote-cert-eku`, `ns-cert-type` and inline CRLs; AES-256-GCM, AES-128-GCM and ChaCha20-Poly1305 data channel with negotiation (NCP), `P_DATA_V2` / peer-id, TLS keying-material export (`tls-ekm`, Android 12+) or the TLS PRF, server-initiated renegotiation, `auth-token`, `AUTH_PENDING`, `pull-filter`, `route-nopull`, `redirect-gateway` (incl. IPv6), `route` / `route-ipv6` / `net_gateway` (Android 13+), DNS from `dhcp-option` and the 2.6 `dns` option, `explicit-exit-notify`. Compression is never used: only the no-compression framing of `comp-lzo` / `compress` is spoken (VORACLE-safe).

Not supported in OpenVPN profiles (import stops with a clear message): static-key mode (`secret`), HTTP/SOCKS proxies, `fragment`, TAP, PKCS#11, one-time-password `static-challenge`, script-based server checks (`tls-verify`), plugins, and non-AEAD (CBC) data ciphers. Script and management hooks (`up`, `down`, `script-security`, `management`, `log`, …) are never run and are dropped on import, as other Android clients do.

The plan behind this work, with the corrections found while implementing it, is in [docs/multi-protocol-plan.md](docs/multi-protocol-plan.md).

## Requirements

- Android 8.0+ (API 26); IKEv2/IPsec needs Android 11+ (API 30) and the device's IPsec tunnel feature
- A WireGuard, OpenVPN (2.4 or newer, or OpenVPN 3 / Access Server) or IKEv2 server and its client profile
- JDK 17, Android SDK **37** (`platforms;android-37.0`), Gradle **9.9.4** / AGP **9.5.3**, Kotlin **2.5.0**

## Toolchain (this machine)

| Component | Location |
|-----------|----------|
| JDK 17 (Ubuntu OpenJDK, apt package) | `/usr/lib/jvm/java-17-openjdk-amd64` |
| Android SDK: cmdline-tools, platform 37.0, Build-Tools 36.0.0, platform-tools | `~/Android/Sdk` |
| `local.properties` | `sdk.dir=/home/yurik/Android/Sdk` |
| `JAVA_HOME`, `ANDROID_HOME`, `PATH` (`adb`, `sdkmanager`, `aapt2`, `apksigner`) | end of `~/.bashrc` |

Gradle only needs `local.properties`; the `~/.bashrc` exports put the SDK command-line tools on `PATH` in a new terminal. Gradle itself always comes from the wrapper — do not install a system Gradle.

Reinstall the toolchain on a fresh machine:

```bash
sudo apt install -y openjdk-17-jdk-headless
mkdir -p ~/Android/Sdk/cmdline-tools
curl -sLO https://dl.google.com/android/repository/commandlinetools-linux-16111833_latest.zip
unzip -q commandlinetools-linux-16111833_latest.zip -d /tmp/clt
mv /tmp/clt/cmdline-tools ~/Android/Sdk/cmdline-tools/latest
~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root="$HOME/Android/Sdk" \
  "platforms;android-37.0" "build-tools;36.0.0" "platform-tools"
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
```

### Build from CLI

```bash
cd /path/to/WiFi-VPN
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/wifi-vpn-<version>-debug.apk
adb install -r app/build/outputs/apk/debug/wifi-vpn-1.6.0-debug.apk
```

### Tests

JVM unit tests (JUnit 4 + Robolectric, ~200 tests) cover profile import and the manual forms for
all three protocols, the OpenVPN parser, push handling, TLS checks (CRL, fingerprints,
`verify-x509-name`), control-channel wrapping, data-channel AEAD and framing, the TLS PRF (known
answer checked against OpenSSL), PEM/PKCS#12 handling, config helpers, the keystore key spec,
SSID normalization, the trusted/untrusted VPN action, transfer formatting, diagnostic-log
rotation and redaction, intent auth, and error classification:

```bash
./gradlew :app:testDebugUnitTest
# Report: app/build/reports/tests/testDebugUnitTest/index.html
```

**OpenVPN interoperability** — runs the app's OpenVPN client against real OpenVPN 2.7 servers in
Docker (UDP and TCP; tls-auth, tls-crypt, tls-crypt-v2; AES-GCM and ChaCha20; stub-v2 framing;
certificate and password login; inline CRL incl. a revoked server; peer-fingerprint without a
CA; server-initiated renegotiation; `AUTH_FAILED`). Every case pings the server through the
encrypted data channel. Also runs in CI:

```bash
scripts/openvpn-interop/run.sh
```

**On-device smoke test** — with an emulator or device attached (`adb devices`), brings each
engine up for real against WireGuard (wireguard-go), OpenVPN and strongSwan (IKEv2) servers in
Docker, then runs the whole monitor loop: untrusted Wi‑Fi → tunnel up, trusted Wi‑Fi → tunnel
down, and a paused server → lost session detected → reconnect when the server is back:

```bash
scripts/device-smoke/run.sh
```

Release builds use signing from `keystore.properties` (see `app/build.gradle.kts`). Keystore files and that properties file are gitignored.

`gradle/verification-metadata.xml` checksums `com.wireguard.android:tunnel` (the userspace backend). Other Gradle components are not pinned yet.

```bash
# Signed release APK (requires keystore.properties + keystore file)
./gradlew :app:assembleRelease

# Output:
#   app/build/outputs/apk/release/wifi-vpn-1.6.0-release.apk

adb install -r app/build/outputs/apk/release/wifi-vpn-1.6.0-release.apk

# Publish to GitHub (example) — do not commit the APK:
gh release create v1.6.0 \
  app/build/outputs/apk/release/wifi-vpn-1.6.0-release.apk \
  --title "1.6.0" \
  --notes "See CHANGELOG.md."
```

Current version: **1.6.0** (`versionCode` 33). Build outputs under `app/build/` are gitignored. APKs are distributed via **GitHub Releases**, not the git tree.

## Setup

1. Open this folder in Android Studio (optional) **or** use Gradle CLI above.
2. Sync Gradle and build the `app` module.
3. Install on a device with USB debugging (VPN APIs required; physical device recommended).
4. Open **Configuration** → **VPN profile** and either tap **Import** to pick a WireGuard `.conf`, an OpenVPN `.ovpn`, an IKEv2 `key=value` profile or a strongSwan `.sswan`, or tap **Create / edit** and type the settings in. The protocol is detected from the file; if something is missing (an OpenVPN password, the PKCS#12 password, the EAP password of a `.sswan`), the editor opens and asks for it. Examples:

```ini
# WireGuard
[Interface]
PrivateKey = <your-client-private-key>
Address = 10.0.0.2/32
DNS = 1.1.1.1

[Peer]
PublicKey = <server-public-key>
AllowedIPs = 0.0.0.0/0, ::/0
Endpoint = vpn.example.com:51820
```

```ini
# IKEv2 (EAP username + password; without <ca> the server must chain to a system CA)
server = vpn.example.com
username = alice
password = secret
```

An OpenVPN profile must carry its files inline (`<ca>`, `<cert>`, `<key>`, `<tls-crypt>` …): the app cannot read other files a profile points to.

5. Still in **Configuration**, add at least one **trusted Wi‑Fi** (type the SSID or use **Add current network**). Grant location / nearby Wi‑Fi permission if prompted.
6. Optionally choose **Exclude applications from VPN** (WireGuard and OpenVPN).
7. Tap **Grant VPN permission** (system dialog; for IKEv2 Android also asks to approve the profile). Enable **Battery optimization** exemption and leave **Manage app if unused** off for reliable background work. Optionally enable **Auto-start after reboot** — if you do, also turn on **Location all the time** so trusted Wi‑Fi is recognised right after a reboot.
8. On the main screen, tap **Start monitoring**. Optionally add the **WiFi VPN** Quick Settings tile (on Android 16, make the tile **wide** in QS edit if you want the profile name visible next to the icon).

## How it works

```
MainActivity / Quick Settings tile / widgets / BootReceiver / Always-on VPN start
    │  start-stop; profile + settings via ConfigurationActivity / ProfileEditorActivity
    ▼
WifiMonitorService  (foreground, location|specialUse, persistent notification)
    │  WifiConnectivityMonitor: connected? SSID? trusted?
    ▼
TunnelController  (exactly one engine active; a mutex serialises up/down)
    ├── WireGuardEngine ── wireguard-go (wgTurnOn) ─┐
    ├── OpenVpnEngine  ── OvpnSession (Kotlin)   ─┤── TunnelVpnService (the app's only VpnService:
    │                                              │    TUN, routes, DNS, MTU, excluded apps)
    └── IpsecEngine    ── VpnManager + Ikev2VpnProfile (Android's platform VPN, no TUN in the app)
```

- The monitor never talks to an engine. It asks the controller for `up(profile, excludedApps)`, `down()`, `health()` and counters.
- Switching protocol stops the old engine first; two engines never touch the VPN at once. Replacing the profile while monitoring reconnects with the new one.
- WireGuard and OpenVPN replace a session **without tearing the interface down** (WireGuard hands over to a new Go device on a new TUN; OpenVPN keeps its TUN until the new session pushes different settings), so apps never fall back to the unprotected network during a reconnect.
- Server names are resolved on the underlying network, not through a possibly dead tunnel.

Policy (see `WifiMonitorService`):

- Connected to a **trusted** SSID → VPN off  
- Any other Wi‑Fi, or no Wi‑Fi → VPN on  

Preferences (trusted SSIDs, exclusions, auto-start, monitoring flag, retries) live in **DataStore**. The profile text with all its secrets uses **Keystore-backed** encrypted prefs; only the protocol name is stored next to it. A new key is StrongBox-backed when the device has one. The key stays usable while the screen is locked, so a restarted monitor can still read the profile.

## Connection loss, power and reboot

**Detecting a lost connection**

| Protocol | How a dead session is noticed |
|---|---|
| WireGuard | Health check every 45 s: a handshake younger than 4 min is healthy. An old handshake is only a problem when packets were sent and nothing came back — an idle tunnel is not reconnected (that used to wake the radio for nothing). |
| OpenVPN | The session itself: the server's `ping` / `ping-restart`, `RESTART` / `HALT` control messages, exit notifications, TCP close. A dead session reports itself at once; the monitor reconnects without waiting for the next health check. |
| IKEv2 | Android's VPN state (Android 13+), the VPN network appearing/disappearing, and platform error events (authentication failures are not retried). |
| All | Another VPN app taking over, or the user disconnecting in system settings (`onRevoke`). |

**Reconnecting** — the configured attempts (Configuration → VPN connection retries) run with the tunnel interface still up, so traffic is held rather than leaked. Attempts are not used up while the phone has no network at all: the monitor waits for a network, and a network coming back (or becoming validated) ends a retry pause immediately. When the attempts are exhausted the tunnel goes down, a high-priority alert says traffic is not protected (or stays blocked with Always-on + lockdown), and a background recovery keeps trying — at once when a network appears, otherwise after 1, 2, 5, 10, 15 and then every 30 minutes. Errors that retries cannot fix (wrong password, rejected certificate, missing VPN permission, unsupported profile) stop retries and say why.

**Switching networks** — WireGuard roams on its own and IKEv2 uses MOBIKE. An OpenVPN socket is tied to the old path, so when the best underlying network changes (Wi‑Fi ↔ mobile data) a new session starts on the new network at once, on the same tunnel interface, instead of waiting a minute or more for `ping-restart`.

**Power** — nothing polls on a fast timer:

- Transfer counters refresh every 2 s only while the screen is on and the protocol has counters; otherwise the 45 s health check is the only timer, and widgets are not redrawn while the screen is off.
- The OpenVPN client sleeps in `poll(2)` on the tunnel interface and schedules one timer for the next protocol deadline (ping, retransmit, renegotiation). Keepalive intervals are the ones the server pushes, as OpenVPN requires.
- WireGuard sends no keepalives unless the profile sets `PersistentKeepalive` (the form says it costs battery). IKEv2 uses Android's automatic NAT-T keepalive timer (Android 14+).
- Location is read passively; an active location request runs only while the Wi‑Fi name is hidden and stops after two minutes. The hidden-name watch slows from 5 s to 60 s.
- Retry pauses and the background recovery wait for network callbacks instead of polling.

**After a reboot** — with **Auto-start after reboot** on, monitoring resumes from `BOOT_COMPLETED` (and after an app update). If this app is the system's **Always-on VPN**, Android starts its VPN service at boot and that also starts monitoring. The first policy decision waits a few seconds for Wi‑Fi to associate, then up to 90 s for a hidden network name (with **Location all the time**); a name that stays hidden is treated as untrusted. A stale IKEv2 session left by the previous process is stopped before another protocol starts. If Android restarts the monitor after killing it, it resumes the same way.

SSID detection notes:

- The monitor service uses foreground-service types **`location|specialUse`** so SSID can still be read while the screen is off (while-in-use location permission).
- **After a reboot** (auto-start), Android grants a monitor started in the background no location access unless location is allowed **"All the time"**. Without it the SSID, BSSID and network id are all hidden until the app is opened once; opening it restores access for the rest of the session.
- If the OS redacts the SSID on lock, the last known name is reused **only** while still associated to the same network (`networkId` / BSSID, supplicant `COMPLETED`). Cache is dropped on disconnect or network change so VPN turns on promptly when you leave trusted Wi‑Fi.
- A remembered trusted network is recognised from memory only on a positive BSSID / `networkId` match. If nothing identifies the network, it is treated as **untrusted** (VPN on).

## Permissions

| Permission | Why |
|------------|-----|
| `INTERNET` | Tunnel traffic |
| `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` | Detect Wi‑Fi |
| `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` | Read current SSID (Android requirement) |
| `ACCESS_BACKGROUND_LOCATION` (optional) | "Allow all the time": read SSID after a reboot without opening the app |
| `NEARBY_WIFI_DEVICES` | Read SSID on Android 13+ without full location use |
| `ACCESS_LOCAL_NETWORK` | Android 17+: reach a VPN server on a private / CGNAT address |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_LOCATION` / `FOREGROUND_SERVICE_SPECIAL_USE` | Keep monitor alive; location type so SSID remains readable with screen off |
| `POST_NOTIFICATIONS` | Status notification (Android 13+) |
| `RECEIVE_BOOT_COMPLETED` | Resume monitoring after reboot when auto-start is on |
| `WAKE_LOCK` | Reliable service work around sleep |
| `QUERY_ALL_PACKAGES` | List installed apps for VPN exclusion |
| `BIND_VPN_SERVICE` (system) | The app's `TunnelVpnService` (WireGuard and OpenVPN); IKEv2 runs in Android's platform VPN |
| `BIND_QUICK_SETTINGS_TILE` (system) | Quick Settings tile |

## Notes

- Battery optimizers can still kill background work; exclude the app if needed.
- Only one VPN can be active on Android; another VPN app will conflict. If another app takes the VPN over, monitoring reports it and asks for the VPN permission again instead of fighting for it.
- WireGuard `AllowedIPs = 0.0.0.0/0`, OpenVPN `redirect-gateway` and IKEv2 (always) route all traffic through the tunnel; the profile card says in plain words whether a profile is a full or a split tunnel. On an OpenVPN split tunnel the VPN's DNS servers are routed into the tunnel so lookups do not leak.
- SSID reading often needs **location services enabled** on the device, not only the runtime permission.
- Test by leaving a trusted home Wi‑Fi (or turning Wi‑Fi off on mobile data) and watching the notification switch to “Other Wi‑Fi — VPN active” or “No Wi‑Fi — VPN active”.
- Changes to excluded apps apply the **next** time the tunnel starts. They do not apply to IKEv2.
- An imported password-protected PKCS#12 bundle is unlocked once in the editor and stored as PEM: a VPN that starts on its own after a reboot has nobody to type a passphrase. Encrypted PEM private keys are refused for the same reason.
- Diagnostic logging is off until you turn it on. The log never includes private keys, pre-shared keys, passwords, certificates or the profile text. Network names, access point addresses and the VPN server host appear only as per-device codes. The log file is not encrypted.
- Location is used only to read the Wi‑Fi name. Your position is never stored, logged or sent.

## License

Use freely for personal projects.

No copyleft engine is linked into the app, so no license change was needed to add the two new protocols:

- **OpenVPN** support is an independent implementation of the OpenVPN protocol written for this app (`app/src/main/java/com/wifivpn/app/vpn/openvpn`). It contains no code from OpenVPN 2, OpenVPN 3 or OpenVPN for Android (ics-openvpn), whose GPL/AGPL terms would otherwise apply.
- **IKEv2/IPsec** uses Android's built-in VPN (`VpnManager`); strongSwan is used only as a test server, never shipped.
- Third-party components in the APK and their licenses (Apache-2.0 WireGuard tunnel library, MIT wireguard-go, BSD-3-Clause Go runtime, Apache-2.0 AndroidX / Material / Kotlin) are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and in the app under **About → Open-source licenses**.

WireGuard is a registered trademark of Jason A. Donenfeld. OpenVPN is a registered trademark of OpenVPN Inc.; this app is not affiliated with or endorsed by OpenVPN Inc.
