# Changelog

All notable changes to WiFi VPN are recorded here. The app version is `versionName` in `app/build.gradle.kts`. Release APKs are on [GitHub Releases](https://github.com/offsyanka99/WiFi-VPN/releases).

## [Unreleased]

## [1.6.0] — 2027-01-01

### Protocols

- **OpenVPN and IKEv2/IPsec** join WireGuard. One active profile; the Wi‑Fi policy, retries, alerts, Always-on VPN and lockdown work the same for every protocol. Only one tunnel is ever up: switching protocol stops the old one first.
- **Import or type in** every protocol. Import detects the format (WireGuard `.conf`, OpenVPN `.ovpn`, IKEv2 `key=value` text, strongSwan `.sswan`); the manual editor saves the same text the importer accepts, and a profile that does not parse is never saved. A file that is valid but lacks a secret (OpenVPN password, locked PKCS#12, `.sswan` EAP password) opens the editor with the missing field named.
- **OpenVPN** — the app's own client (Kotlin, no GPL/AGPL code): UDP and TCP, TLS 1.2/1.3, tls-auth / tls-crypt / tls-crypt-v2, AES-GCM and ChaCha20-Poly1305 with cipher negotiation, `P_DATA_V2`, TLS keying-material export (Android 12+), server-initiated renegotiation, `auth-token`, `AUTH_PENDING`, pull filters, IPv6, `net_gateway` exclusions (Android 13+), inline CRLs and `peer-fingerprint`. Scripts and management hooks in a profile are never run and are dropped on import; settings the app cannot honour (static key, proxies, `fragment`, TAP, PKCS#11, OTP challenge, `tls-verify`, plugins, CBC ciphers) are refused with a clear message. Tested against OpenVPN 2.7 in CI.
- **IKEv2/IPsec** — Android's own VPN (`VpnManager`, Android 11+): pre-shared key, EAP-MSCHAPv2 (CA optional; the system trust store is used without one) or RSA certificate. Errors from the platform (authentication, network) reach the retry logic; authentication failures are not retried. The screen says that Android's IKEv2 VPN cannot exclude apps and reports no byte counters.
- **WireGuard** now runs wireguard-go on the app's own tunnel interface. A reconnect hands over to a new interface before the old one closes, so apps never fall back to the unprotected network.

### Connection loss, power, reboot

- **Reconnect** — an OpenVPN or IKEv2 session that dies is reported at once and reconnected without waiting for a health check. Retry attempts are not used up while the phone has no network; a network coming back ends a retry pause at once. After the last attempt a background recovery keeps trying (at once on a new network, otherwise after 1, 2, 5, 10, 15, then every 30 minutes). During retries the tunnel interface stays up, so traffic is held, not leaked.
- **Network switch** — when the best network changes (Wi‑Fi ↔ mobile data), OpenVPN starts a new session on the new network at once instead of waiting for `ping-restart`.
- **WireGuard idle tunnels** are no longer treated as dead: an old handshake only counts when packets were sent and nothing came back. This removes reconnect churn that woke the radio every few minutes.
- **Battery** — transfer counters refresh every 2 s only while the screen is on (45 s otherwise) and widgets are not redrawn while the screen is off; location is passive except while the Wi‑Fi name is hidden; the hidden-name watch backs off to 60 s; IKEv2 uses Android's automatic NAT-T keepalive (Android 14+).
- **Reboot** — when the app is the system's Always-on VPN, Android starting the VPN at boot also starts monitoring. A leftover IKEv2 session from a previous process is stopped before another protocol starts.

### Fixes

- The monitor could stay on "Waiting for peer handshake…" on a working tunnel when a Wi‑Fi update arrived during the connect. Fixed and covered by an on-device test.
- The profile editor kept an imported profile's hidden settings across rotation.
- An uninstalled excluded app no longer stops the tunnel from starting; the app itself is never excluded from its own tunnel.

### Security

- Diagnostic log: a config that fails to parse logs only the error type (the message could quote key material); stack traces keep messages only from this app's own exceptions (library messages can contain server names).
- The profile editor blocks screenshots (`FLAG_SECURE`), secret fields opt out of keyboard learning, and import drafts stay in memory instead of Intent extras.
- Certificate/key pairs are matched by a signature check (an EC key on the same curve no longer passes).
- IP address parsing never falls back to a DNS lookup.
- OpenVPN split tunnels route the VPN's DNS servers into the tunnel.

### Build and tests

- Kotlin Gradle plugin **2.5.0** on AGP 9.5.3 / Gradle 9.9.4, core-ktx **1.20.0**, activity **1.13.1**, AndroidX Test runner **1.7.0** (instrumented smoke tests).
- ~200 JVM unit tests, `scripts/openvpn-interop/run.sh` (OpenVPN 2.7 in Docker, also in CI), and `scripts/device-smoke/run.sh` (all three engines and the monitor loop on an emulator, including a server outage and recovery).
- `THIRD_PARTY_NOTICES.md` and an **About → Open-source licenses** screen.

## [1.5.1] — 2026-12-16

- **SSID:** one poller looks up a hidden network name. The connectivity callback no longer schedules its own retries. The bounded wait before the VPN comes up, and the slower watch after that, still run, and they do not run together. An unknown name is still treated as untrusted once the wait ends.

## [1.5.0] — 2026-12-12

- **Toolchain:** Gradle **9.9.4** (security fixes on the 9.9 line). Distribution checksum stays pinned in the wrapper.
- **Logcat:** bringing the tunnel up logs how many apps are excluded. Package names are logged only when debug logging for `WireGuardManager` is enabled.
- **VPN down:** when connection retries give up, a high-priority notification says traffic is not protected and offers VPN settings. If **Always-on VPN** and **Block connections without VPN** are already on, it says connections stay blocked. Configuration shows whether those two settings are on, and the weekly check reports them when they are readable and off. Retry count and delay are unchanged.
- **About:** the dialog notes that diagnostic logging is off until you turn it on, that network names and the VPN server host are stored as codes, and that the log file is not encrypted.
- **Configuration:** excluded-app names are looked up off the main thread.
- **Keystore:** a new config key uses StrongBox when the device has one, and falls back otherwise. An existing key is not replaced. The key stays usable while the screen is locked, so monitoring can still read the config then.
- **Supply chain:** checksums for `com.wireguard.android:tunnel` are pinned in `gradle/verification-metadata.xml`. Other components are not pinned. Signature verification, an SBOM, and CodeQL are not enabled.
- **VPN stats:** tunnel counters are read off the caller thread. Overlapping polls no longer hold a lock during that read. Samples closer than 200 ms still reuse the previous rate.

## [1.4.14] — 2026-11-30

- **Toolchain:** AGP **9.5.3** and Gradle **9.9.3** (wrapper jar regenerated, distribution checksum pinned in the wrapper)
- **Dependencies:** lifecycle 2.11.1, DataStore preferences **1.3.0**; JVM tests run on Robolectric **4.18.1**
- No user-visible behaviour or UI changes

## [1.4.13] — 2026-10-07

- **Contact:** project email is [hummersoft@mailbox.org](mailto:hummersoft@mailbox.org) (About dialog, diagnostic-log share, and security reports)

## [1.4.12] — 2026-09-25

Includes all changes from the unpublished 1.4.11 test build.

- **Security — fail closed on unknown Wi‑Fi:** a hidden SSID is treated as trusted only when the access point's BSSID / network id positively matches a remembered trusted network; the "sole remembered SSID" fallback is removed
- **Security — bounded SSID wait:** after reboot / app update, the VPN comes up after at most **90 s** if the network name stays hidden (previously waited indefinitely with VPN off); it still turns off as soon as a trusted name appears
- **Trusted Wi‑Fi after reboot:** with auto-start, Android gives a monitor started at boot no location access unless location is allowed **"All the time"**, so the Wi‑Fi name stayed hidden until the app was opened. New **Configuration → Location all the time** switch (with **(i)** help) shows and changes this setting; the app also offers it when auto-start is enabled and after the problem occurs. Without it, opening the app once restores location access for the rest of the session, and the notification / widget say why the name is hidden
- **Diagnostic log privacy:** SSIDs, access point addresses and the VPN server host are replaced with per-device codes; excluded apps logged as a count only; one-time confirmation before the first share; sending no longer re-enables logging. The log now records whether the monitor actually has location access
- **Config:** a saved config that can no longer be decrypted (device security keys changed) is reported as such instead of looking like "no config loaded"
- **Android 17:** `targetSdk` **37**; requests **Nearby devices → local network** access so a VPN server on a private / CGNAT address keeps working, with a clear message if it is denied
- **Reliability:** cancelled VPN connects are no longer logged as failures; retry decisions use typed WireGuard errors instead of message text
- **Performance:** encrypted-config and log-file work moved off the main thread
- **Toolchain:** AGP **9.4.1**, Gradle **9.8**, `compileSdk` **37**; core-ktx 1.19, AppCompat 1.8, WorkManager 2.12, Robolectric 4.17

## [1.4.10] — 2026-08-18

- **Status labels:** monitoring and VPN show **ON** / **OFF** (main screen, 2×2 widget, 4×1 widget)
- **4×1 widget:** first line is tunnel name + **Monitoring: ON/OFF**; second line is **VPN: ON/OFF**; transfer / handshake unchanged

## [1.4.9] — 2026-07-30

- **Peer health:** if handshake is older than ~4 minutes, tear down and reconnect with configured retries; wait for a live handshake before treating VPN as up; status on UI / notification / widgets
- **Boot / SSID:** register location-info network callbacks before policy; location bridge for background SSID; persist trusted association (`networkId`/`BSSID` → SSID); sole-SSID memory only when association key is unavailable (not when key is known but untrusted)
- **Security:** internal auth token for tile/widget/notification start-stop and widget toggle; serialized VPN policy decisions; backup excludes Keystore prefs v2; config import size cap (512 KiB); remove unused `CHANGE_NETWORK_STATE`
- Fix: peer-dead detection no longer resets session clock on stats poll restart

## [1.4.8] — 2026-07-29

- **Toolchain:** AGP **9.3**, Gradle **9.6**, built-in Kotlin, `compileSdk`/`targetSdk` **36**, Gradle version catalog
- Dependency bumps (WireGuard tunnel **1.0.20260102**, Material 1.14, Lifecycle, WorkManager, DataStore, etc.)
- **Security:** WireGuard secrets use **Android Keystore AES-GCM** storage (one-time migration from EncryptedSharedPreferences)
- After **phone reboot** (auto-start only): wait **5 s** before the first Wi‑Fi / cellular policy check; no delay when monitoring starts from UI / tile / widget
- When stopping monitoring **off trusted Wi‑Fi** while the **VPN is on**, show a warning that the connection will not be secure
- Configuration: **Wait between attempts** −/+ steps by **5 s**

## [1.4.7] — 2026-07-17

- **VPN transfer stats** on the main screen while the tunnel is on: download/upload speed, session totals, and last handshake age
- **Home-screen widgets**: show total received / sent and last handshake age when VPN is on
- Stats polled only while the main UI is visible or the monitor notification (tunnel) is active

## [1.4.6] — 2026-07-17

- **Battery**: ignore pure Wi‑Fi RSSI / non-policy `onCapabilitiesChanged` updates (fewer overnight snapshots)
- **Battery**: quieter screen-off SSID-cache logcat (DEBUG, once per association)
- **Battery**: diagnostic log periodic flush **7s → 45s**, still skips disk I/O when the buffer is empty

## [1.4.5] — 2026-07-13

- **4×1 widget**: summary no longer shows Mon on/off (Wi‑Fi · VPN only)
- **2×2 widget**: untrusted Wi‑Fi line no longer truncates with trailing “…” (`other network…`)
- **Configuration**: section **(i)** info icons (next to title) for trusted Wi‑Fi, excluded apps, VPN retries, and diagnostic log; help text moved into the info dialog

## [1.4.4] — 2026-07-12

- **Home-screen widgets**: **2×2** status card and **4×1** compact bar (monitoring, Wi‑Fi, VPN; tunnel name; Start/Stop)
- Widget **Start** uses a translucent trampoline Activity (Android 14+ FGS) without flashing the main UI
- Fix: widget button/state no longer stuck on Start after monitoring starts (wait for service state + reinforced widget updates)
- Widget Stop waits for monitoring to clear before refreshing the surface

## [1.4.3] — 2026-07-12

- Performance / reliability: debounced network decisions, buffered diagnostic log with periodic flush, R8 release builds
- Security: WireGuard config in encrypted storage; backup disabled for secrets
- Fix: after app update on trusted Wi‑Fi, VPN no longer turns on incorrectly (restore monitoring only if it was on; wait for SSID / trusted list)
- APKs published via **GitHub Releases** (not stored in git)
- UI: localized monitoring status strings; richer diagnostics from earlier 1.4.x work

## [1.4.2] — 2026-07-12

- Richer diagnostic log: **permission/battery snapshot**, **SSID redacted / screen-off** flags, **config fingerprint** (no secrets), monitor **start source** (UI / tile / boot)
- **Support summary** line when monitoring starts and when sending the log by email
- Uncaught crashes and key exceptions recorded in the diagnostic log (crashes even if logging is off)

## [1.4.1] — 2026-07-12

- **Enable logging** toggle on the Diagnostic log section (opt-in); Send log / Clear log only active when logging is on
- Turning logging off asks whether to **delete** the log file or **keep** it on the device
- Diagnostic log also records **configuration changes** (WireGuard load/clear, trusted Wi‑Fi, exclusions, retries, auto-start, permissions, etc.)
- Log file soft cap **3 MiB** with streamed rotation (keeps recent half)

## [1.4.0] — 2026-07-12

- **Diagnostic log** for multi-device troubleshooting: Wi‑Fi and cellular changes, SSID, VPN on/off, tunnel connect success/failure, and retry attempts
- Log file can be **sent via email** from Configuration (attachment + device info); optional clear log
- Release/debug APK filenames include the version: `wifi-vpn-<version>-{debug,release}.apk`
- About dialog: removed author line; year shown after the email

## [1.3.1] — 2026-07-11

- VPN retries UI: **−** / **+** text controls (not circular buttons), left-aligned with spacing around the value
- Default VPN retry **attempts = 10**

## [1.3] — 2026-07-11

- **VPN connection retries** configurable on the Configuration page (attempts 1–20, delay 1–120s) before the permission section
- **Weekly permission check** (WorkManager): notifies if location/nearby Wi‑Fi, notifications, VPN permission, or battery exemption is missing or disabled

## [1.2.2] — 2026-07-11

- **Quick Settings tile** subtitle shows **VPN on** / **VPN off** (instead of monitoring text)
- Fix crash when **enabling monitoring from the tile** on Android 14+ (location FGS must start from a foreground Activity; tile now starts via MainActivity)
- Safer FGS start fallback if the location type is rejected

## [1.2.1] — 2026-07-11

- Fix main-screen title overlapping the status bar on Pixel / Android 15+ (edge-to-edge system bar insets)

## [1.2] — 2026-07-11

- **Configuration** extras: **Grant VPN permission**, **Battery optimization** (allow background usage), and **Manage app if unused** (matches system toggle; leave off for reliable monitoring)
- Main screen simplified to status + start/stop monitoring
- **Quick Settings tile**: monochrome white-on-transparent icon; **label** shows tunnel name from the loaded config file; subtitle shows monitoring status
- Tile updates whenever QS is open (non-active `TileService`); note: **wide** tile size is set by the user in system QS edit (apps cannot force default width)
- VPN permission dialogs and messaging remain on the Configuration path

## [1.1.1] — 2026-07-11

- **Quick Settings tile** icon fixed as monochrome white-on-transparent (avoids solid white square)
- Note: tile **width** (small vs wide) is controlled by the system / user

## [1.1] — 2026-07-11

- **Configuration** screen — WireGuard config, trusted Wi‑Fi, excluded apps, and auto-start live on a dedicated page (footer: Configuration · About)
- Clearer **VPN permission** feedback: full dialogs instead of truncated toasts; logcat diagnostics for grant results
- New **app icon** and **Quick Settings tile** icon
- Configuration toolbar spacing so the title clears the system status bar

## [1.0] — 2026-07-10

- Initial release: trusted Wi‑Fi monitoring, WireGuard userspace tunnel, exclusions, auto-start, Quick Settings tile, screen-off SSID handling
