# Multi-protocol support

High-level plan for adding VPN protocols besides WireGuard. This is a product and architecture plan, not an implementation spec.

## Implementation status (1.6.0, 2027-01-01)

All phases except the optional Phase 4 (obfuscation) are implemented: WireGuard, OpenVPN (UDP and TCP) and IKEv2/IPsec, each importable and editable on a form, behind one `TunnelController` and the unchanged Wi‑Fi policy. What was built differs from the plan below where the plan was wrong or where a better option existed; the plan text is kept as written for the record.

| Plan said | What is true / what was done |
|---|---|
| `setAuthUsernamePassword` requires a server CA; "a password with no CA is not a valid profile". | The CA argument is nullable. Without it the platform validates the server against the system trust store, which is what profiles for public-CA servers need. The form makes the CA optional for EAP. |
| IKEv2 health is `VpnProfileState`. | `VpnProfileState` / `getProvisionedVpnProfileState()` exist only from API 33. On API 30–32 health comes from the app-owned VPN network appearing and disappearing. Platform error events (`ACTION_VPN_MANAGER_EVENT`, API 33) are delivered to a non-exported `Service` declared for that action, not to a broadcast receiver. |
| (not mentioned) | `Ikev2VpnProfile` is metered by default. The builder now calls `setMetered(false)` so the VPN inherits meteredness from the underlying network, and `setBypassable(false)`. On Android 14+ the automatic NAT-T keepalive and IP-version selection are enabled (fewer wake-ups). |
| `eap_identity` is an IKE identity key. | In strongSwan and `.sswan` files `eap_identity` / `eap_id` is the EAP user name. It maps to the username; the IKE identity defaults to it when none is given. |
| `GoBackend$VpnService` stays the WireGuard service, and at the same time "the app should own one `VpnService`". | Both cannot hold. The app now declares one `TunnelVpnService`; `GoBackend$VpnService` is removed from the merged manifest (`tools:node="remove"`). WireGuard runs through the library's JNI entry points (`wgTurnOn` with the app's TUN fd, `wgGetConfig`, `wgGetSocketV4/V6`, `wgTurnOff`), reached by reflection because they are private in `GoBackend`; R8 keeps `com.wireguard.**`, and the tunnel version stays checksummed. This also gives a seamless handover on reconnect. |
| OpenVPN needs OpenVPN 3 (AGPL/MPL) or ics-openvpn (GPL), so the program must first become AGPL-3.0-or-later. | A protocol is not copyrightable. The app implements the OpenVPN client protocol itself in Kotlin (`vpn/openvpn`): reliability layer, TLS via the platform `SSLEngine`, key method 2, push, AEAD data channel, renegotiation. No GPL/AGPL code is linked, so no license change was needed. Interoperability is proven against OpenVPN 2.7 in CI (`scripts/openvpn-interop`). |
| OpenVPN key derivation (implicit). | OpenVPN 2.6+ servers prefer `tls-ekm` (RFC 5705 export). Android exposes it through `android.net.ssl.SSLEngines.exportKeyingMaterial` from API 31 only; older devices do not announce `IV_PROTO_TLS_KEY_EXPORT` and the TLS 1.0 PRF path is used. Both are tested (JVM interop uses the PRF, the Android 15 emulator uses EKM). |
| "Reject unknown or unsafe directives before saving." | Rejecting `up`, `down`, `script-security`, `management`, `log`, … breaks most real-world profiles, and the app never executes them anyway. Those hooks are dropped on import (as OpenVPN for Android and OpenVPN Connect do). Directives whose silent loss would weaken security or change routing (`tls-verify`, plugins, `secret`, proxies, `fragment`, TAP, PKCS#11, `static-challenge`, CBC-only ciphers, `ifconfig`) are rejected with a message. |
| OpenVPN profiles need a `<ca>`. | `peer-fingerprint` (OpenVPN 2.6) pins the server certificate without a CA; it is supported, and so are inline `<crl-verify>` CRLs. |
| (not mentioned) | A password-protected `<pkcs12>` cannot be unlocked at connect time (no one is there after a reboot). The editor asks for the password once and stores PEM. |
| (not mentioned) | On a network change OpenVPN's socket is stuck on the old path until `ping-restart`. The app starts a new session on the new network at once (best-matching network callback on API 31+, a ranking of non-VPN networks before that); WireGuard roams by itself and IKEv2 uses MOBIKE. |
| (not mentioned) | An OpenVPN split tunnel that pushes DNS servers outside its routes breaks (or leaks) lookups on Android; those resolvers are routed into the tunnel, as OpenVPN for Android does. |
| Only per-app exclusions are a routing concern for IPsec. | Confirmed: the platform profile has no route list or app exclusions. The IKEv2 form and the profile card say so. |

Verification: JVM unit tests for every parser and crypto component, OpenVPN interop against real servers, and an instrumented smoke test on an Android 15 emulator that brings all three engines up and runs the monitor through untrusted → trusted Wi‑Fi and a server outage with recovery (`scripts/device-smoke/run.sh`).

**App today:** WiFi VPN turns a WireGuard tunnel off on trusted SSIDs and on otherwise. The tunnel is the official userspace backend (`com.wireguard.android:tunnel`, `GoBackend`). `WifiMonitorService` decides when the tunnel should be up. `WireGuardManager` is the only thing that can bring it up or down. Android allows one VPN per user, and `GoBackend` owns `VpnService`. None of that has changed. IPsec is planned here and is not in the 1.5.1 release.

**Product decision (2026-12-30):** IPsec (IKEv2) is in scope. Every protocol the app supports must be set up two ways: import a file the user already has, and type the settings in the UI. An earlier draft of this plan left IKEv2 out unless a user base appeared. That line is withdrawn.

## What stays the product

Leading clients do not rebuild the app around each protocol. Mullvad, Proton VPN, and IVPN keep one session: connect, disconnect, kill switch, split tunnel, and a status screen. The protocol is a setting under that session.

For this app the session is already defined:

- Trusted Wi-Fi, or a remembered association that matches the live BSSID or network id: tunnel down.
- Any other network, or a network that cannot be identified: tunnel up.
- Retries, the give-up alert, Always-on VPN, and Block connections without VPN stay as they are. Those are properties of the Android VPN, not of WireGuard.

A new protocol must plug into that decision. It must not grow a second monitor, a second foreground service, or a second notion of "up".

## Which protocols, and in what order

Privacy clients have converged on a short list. WireGuard stays the default. IPsec is the next protocol because it is the one this product will add, using Android's own IKEv2 stack rather than an embedded engine. OpenVPN remains the compatibility protocol for networks that block UDP. Obfuscation is a separate problem from "add another clear protocol".

| Order | Protocol | Why it earns a place here | What the leaders do |
|---|---|---|---|
| Already shipped | WireGuard | Default for new servers. Small config, roaming, the counters this app already shows. | Mullvad, Proton, and IVPN default to it. The official WireGuard app speaks nothing else. |
| 1 | IPsec (IKEv2) | Many corporate and older privacy profiles are still IKEv2. Android has offered a platform profile since API 30, so the app does not have to embed another stack. | Proton and IVPN have offered IKEv2. Several privacy vendors have since retired it. This app adds it because the profile is a file or a form the user already has, not because of a feature grid. |
| 2 | OpenVPN (UDP, then TCP) | The config people still have. UDP is the normal mode. TCP is the fallback when UDP is blocked. | Proton and IVPN expose both, with UDP first. TCP is not the default, because it is slower and can collapse under loss. |
| 3 | Obfuscated WireGuard or OpenVPN, only if a real network blocks the clear protocol | Censorship and captive filters, not a new VPN. | Proton Stealth, Mullvad's bridge work, and AmneziaWG sit on top of a protocol the app already runs. They are not imported as a third tunnel type on day one. |
| Out of scope | Proprietary stacks (NordLynx, Lightway, a private control plane) | Those are account systems, not bring-your-own configs. | This app imports a file the user already has, or the same fields typed in. |

Do not ship three engines in one release. Ship IPsec behind the same on/off decision, with import and a manual form for both WireGuard and IPsec. Decide OpenVPN only after that, and only once the program is under the license in [Supply chain and licenses](#supply-chain-and-licenses).

## Import and manual setup

Every protocol the app supports is configured both ways. Import is not a substitute for the form, and the form is not a substitute for import.

- **Import** accepts the file the user already has, detects the format, validates it, and saves it. The existing size cap stays.
- **Manual setup** is a form for that protocol. Saving the form writes the same kind of profile import would have written. The existing parser must accept what the form saved.
- The configuration screen stays a summary: protocol, display name, load, edit, and clear. The fields live on their own screen. The configuration page is already long.
- There is one active profile. Saving either way replaces it. A profile that does not parse is not saved. If the saved secrets cannot be decrypted, the config stays unreadable and the tunnel does not pretend it can start. Existing installs with no protocol flag stay WireGuard.

| Protocol | Import | Manual fields |
|---|---|---|
| WireGuard | `.conf` with `[Interface]` and `[Peer]`. Keep the current picker. | Private key, addresses, optional DNS, optional MTU, peer public key, optional pre-shared key, endpoint, allowed IPs, optional persistent keepalive. Save standard wg-quick text. |
| IPsec (IKEv2) | A text profile of `key=value` lines. Recognize common names (`server` / `remote` / `right`, `identity` / `eap_identity` / `leftid`, `username`, `password`, `psk` / `presharedkey`) and a PEM CA when present. Do not invent a private binary container. | Server, IKE identity, and one auth mode: pre-shared key, or username, password, and a PEM CA certificate. A digital-signature mode (user certificate, private key, and CA) may be added if it stays a single clear choice. |
| OpenVPN, when that protocol is added | `.ovpn`, including inline keys and a separate username/password. Reject unknown or unsafe directives before saving. | Remote, port, UDP or TCP, and the credentials that profile needs (certificates and keys, or username and password). Same rule: the form saves text the importer accepts. |

The app must not silently rewrite a split tunnel into a full tunnel, or the reverse. WireGuard split versus full comes from `AllowedIPs`. OpenVPN split versus full comes from `redirect-gateway` or route lines. Say which one is saved, in plain language.

## IPsec on Android

Use the platform profile, not an embedded IPsec stack.

- `android.net.Ikev2VpnProfile` and `android.net.VpnManager` (API 30, Android 11). Below that, fail with a clear message that IPsec needs Android 11. Do not crash.
- The builder takes a server and an IKE identity. Pre-shared key auth is `setAuthPsk`. Username/password auth is `setAuthUsernamePassword`, and that method requires a server CA certificate. A password with no CA is not a valid profile.
- `provisionVpnProfile` returns an intent the user must approve the first time. After that, `startProvisionedVpnProfile` and `stopProvisionedVpnProfile` start and stop the session. `deleteProvisionedVpnProfile` runs when the profile is cleared or replaced.
- Health is `VpnProfileState`. `STATE_CONNECTED` means the session is up. `STATE_FAILED` is a failure the existing retry path can see. Do not wait for a WireGuard handshake, and do not invent handshake timestamps. The platform profile does not expose WireGuard byte counters, so the main screen must not fake them.
- Only one VPN can be up. Starting IPsec tears the WireGuard tunnel down first. Starting WireGuard stops the provisioned IPsec profile first.
- The platform profile has no per-app exclusion method. The exclusion list stays in effect for WireGuard. The IPsec screen says the tunnel is for all apps. Do not pretend excluded apps bypass IPsec.
- The simple platform profile does not take an arbitrary route list. Do not offer a split-tunnel field the API cannot apply. Local-network exclusion, when exposed, is the platform flag for that, and the UI names it as such.
- No new native library and no new checksum for this path. strongSwan is a separate choice, and only after the AGPL change in [Supply chain and licenses](#supply-chain-and-licenses). `GoBackend$VpnService` stays the WireGuard service. Do not declare a second app `VpnService` for platform IPsec. The system owns that IKEv2 VPN for this package through `VpnManager`.

This is the exception to "one app-owned `VpnService` that hands every engine a TUN fd". WireGuard and OpenVPN can share a TUN the app opened. Platform IKEv2 cannot. The Wi-Fi monitor still decides when a tunnel should exist. It does not become the VPN service.

## Shape used by the multi-protocol clients

### One controller, many engines

`WifiMonitorService` should depend on a tunnel controller, not on `WireGuardManager` directly. The controller has one active engine:

- `prepare()` for the system VPN consent dialog. One consent covers the app. IPsec's first-time provision intent is part of that prepare step, not a second product.
- `up(profile, excludedApps)` and `down()`. Excluded apps are passed through for WireGuard and ignored for platform IPsec, with the reason visible to the user.
- A state flow: down, connecting, up, failed.
- Counters the main screen and widgets already understand, when the engine has them. WireGuard does. Platform IPsec does not, and the UI says so instead of showing zeros as if they were measured.
- A health signal the retry logic can trust. WireGuard health is a recent handshake. IPsec health is `STATE_CONNECTED`. OpenVPN health is a live control channel, or ping-restart, not a handshake timestamp. The UI may show "last handshake" only for WireGuard.

Switching protocol or profile tears the current tunnel down before the next one comes up. Two engines must never call into the VPN at once.

### One `VpnService` for engines the app embeds

Android binds Always-on VPN and lockdown to the app. `GoBackend` currently is the WireGuard VPN service, and it builds the TUN interface itself. That is why the app cannot set blocking mode, and why per-app exclusions are written into the WireGuard interface config.

Before OpenVPN is added, the app should own one `VpnService` and hand that engine a TUN file descriptor, or an equivalent narrow API. The service is the only place that, for those engines:

- calls `VpnService.Builder` and `establish`
- applies `addDisallowedApplication` for the exclusion list
- sets routes, addresses, DNS, and MTU from the active profile
- keeps the foreground-service and Always-on relationship stable across a protocol change

WireGuard's Go backend can run against a TUN fd the app already opened (`wgTurnOn` in the upstream userspace library). Prefer that over a second `VpnService` subclass. OpenVPN's data channel should use the same fd. Do not put `ics-openvpn`'s service and `GoBackend$VpnService` in the manifest together.

Platform IKEv2 does not use that fd. See [IPsec on Android](#ipsec-on-android).

The Wi-Fi monitor stays a separate foreground service (`location|specialUse`). It is not the VPN service. That split is already right; keep it.

### One profile store, protocol-specific secrets

A profile is the unit the user saves and the monitor starts. It records:

- a display name
- the protocol (`wireguard` or `ipsec`; later `openvpn`)
- the non-secret settings the UI needs (endpoint or server, address, DNS, whether the profile is the active one)
- a reference to secrets, not the secrets themselves

The protocol value is not a secret. It can live in DataStore. Default is `wireguard` so a config saved by today's app still starts as WireGuard.

Secrets stay in the existing Keystore-backed prefs: WireGuard private keys and pre-shared keys, and IPsec pre-shared keys, passwords, and private keys. The raw profile text stays in that store, as the WireGuard config does today. A new key still requests StrongBox and stays usable while the screen is locked, for the same reason as today: the monitor must read the config after a restart on the lock screen. Do not set an unlock requirement on these keys.

Validate before saving. A profile that does not parse never becomes the active profile. Keep the current behavior when the saved secrets cannot be decrypted: show the config as unreadable, do not pretend the tunnel can start.

There is one active profile. A profile list can come later. The monitor does not need it.

### Routes, DNS, and exclusions

Per-app exclusions are a product feature for engines the app builds a TUN for. Apply them in that `VpnService`, so OpenVPN and WireGuard cannot drift apart. They do not apply to platform IPsec. Say that on the IPsec form.

DNS comes from the profile when the engine can set it. WireGuard already does. If a profile sets DNS, the VPN builder uses it. If it does not, leave the behavior explicit in the UI rather than inventing a resolver. Do not add an IPsec DNS field the platform profile cannot apply.

### Logging and support

The diagnostic log stays opt-in, plaintext, and redacted. Extend redaction to each new protocol rather than adding a second log:

- server host, WireGuard endpoint host, OpenVPN remote, and any proxy host are stored as codes
- private keys, pre-shared keys, passwords, certificates, and `tls-crypt` keys are never written
- the share action still sends the redacted log

Handshake age, retry reasons, and "session not healthy" need a protocol tag so a support log is readable. An IPsec failure uses the platform error class and code, not a WireGuard reason.

### VPN libraries

These are the free ways to add IPsec or OpenVPN on Android. None of the third-party rows is a Maven dependency this app already uses. "Free" means the source is available at no charge. It does not mean the current "personal projects" grant can absorb them.

| Library | Protocol | What it is | Its license | What this app must do |
|---|---|---|---|---|
| `VpnManager` + `Ikev2VpnProfile` (API 30) | IKEv2 | Android platform API. The system owns the VPN. No extra artifact. | Android SDK | No license change. This is the IPsec engine in [IPsec on Android](#ipsec-on-android). |
| `android.net.ipsec.ike` (`IkeSession`, API 31) | IKEv2 | Android platform API. The app still builds the TUN, so exclusions and routes stay in the app. Needs `FEATURE_IPSEC_TUNNELS`. | Android SDK | No license change. More code than `VpnManager`, and Android 12 or newer. |
| `com.wireguard.android:tunnel` | WireGuard | Already shipped. Userspace Go backend. | Apache-2.0 | Keep its copyright and license notices. Checksums stay in `gradle/verification-metadata.xml`. |
| [strongSwan](https://github.com/strongswan/strongswan) Android client (`src/frontends/android`) | IKEv2 | An app plus `libcharon` and userspace `libipsec`, not a published library. IKEv2 only. EAP, split tunnel, and per-app VPN. | GPL-2.0-or-later. Linking it makes one combined work. A paid non-GPL license for most components is sold by secunet. | See the required license below. Do not elect GPL-2.0 only: that does not combine with the Apache-2.0 WireGuard library. |
| [OpenVPN 3](https://github.com/OpenVPN/openvpn3) | OpenVPN | C++ client library. The app still writes the `VpnService` glue. | AGPL-3.0 or MPL-2.0, at the distributor's choice. OpenVPN Inc. does not sell a license that drops that choice. | AGPL-3.0-or-later if taken under AGPL. MPL-2.0 lets the rest of the app stay under another license only when no GPL engine is also linked, and the MPL source must be shipped. Some files have carried a GPL-only header; check the version that is pinned. |
| [ics-openvpn](https://github.com/schwabe/ics-openvpn) (OpenVPN for Android) | OpenVPN | A full client. The author says it is not a library. Using the `de.blinkt.openvpn` classes is a derivative of that app. | GPL-2.0-or-later, plus that derivative-work term. A paid non-GPL license for a closed UI comes from the author, not from OpenVPN Inc. The remote-control example is Apache-2.0 and only drives a separate installed app. | Same required license as strongSwan. Intent control of the separate app does not put its license on this one, and it is a second VPN, so it does not fit the one-tunnel rule. |
| [OpenVPN 2](https://github.com/OpenVPN/openvpn) | OpenVPN | The classic daemon. | GPL-2.0, not "or later" on the program sources, with an OpenSSL linking exception and an exception for Apache-2.0 libraries. | Do not vendor it. GPL-2.0-only code does not combine with an AGPL-3.0 program. Use OpenVPN 3. |

Calling the platform APIs is not "linking a third-party library". Copying strongSwan, ics-openvpn, or OpenVPN into this repository, or shipping their native code in the APK, is.

### Supply chain and licenses

This is a gate, not a follow-up. WireGuard is already checksummed in `gradle/verification-metadata.xml`. Any new native library gets the same treatment for the artifacts that ship in the APK, plus the existing `useLegacyPackaging` requirement so native loads keep working on targetSdk 37. Platform IKEv2 adds no artifact.

**Required license for a third-party engine.** Before this repository links strongSwan, ics-openvpn, or OpenVPN 3, license the program under the **GNU Affero General Public License v3.0 or later**. That is the free license that can hold all of these in one APK:

- Apache-2.0 code, including `com.wireguard.android:tunnel`, may be included. Keep the Apache notices. The WireGuard code stays Apache-2.0.
- strongSwan and ics-openvpn are GPL-2.0-or-later. Choose GPL-3.0 for those parts. GPL-3.0 may then be combined with AGPL-3.0; the AGPL network term applies to the combination.
- OpenVPN 3 taken under AGPL-3.0 matches that same license. Taken under MPL-2.0, ship the MPL source. Do not also describe the app as "personal projects only".
- Publish the corresponding source with every release that contains those engines.

GPL-2.0 alone is not enough. It does not combine with the Apache-2.0 WireGuard library, and it cannot include AGPL-3.0 OpenVPN 3.

Platform IKEv2 does not need this change. Prefer it for IPsec so the app does not take on AGPL just to gain a protocol Android already implements. A paid strongSwan or ics-openvpn license is the other way to embed that code without AGPL. There is no paid escape from OpenVPN 3's AGPL-or-MPL choice.

Also:

- Pin the chosen version. Do not float it.
- Do not copy a commercial client's obfuscation or transport.
- Do not put `ics-openvpn`'s service and `GoBackend$VpnService` in the manifest together.
- If the AGPL (or a paid license) is not acceptable, stop after platform IPsec and do not add OpenVPN.

## Rollout

### Phase 0 — Seam, no new protocol

Introduce the controller and move `WireGuardManager` behind it. `WifiMonitorService`, widgets, the tile, and the notification talk only to the controller. Behavior of a WireGuard profile stays the same, including exclusions, stats, the 200 ms rate rule, retries, and the give-up alert.

This phase is done when the existing unit tests pass and a WireGuard-only build has no user-visible change.

### Phase 1 — IPsec, and a manual form for each shipped protocol

Add the IPsec profile above, the platform start/stop path, and manual editors for WireGuard and IPsec. Import of both formats stays. The monitor uses the same up/down rules. Health for an IPsec retry comes from `VpnProfileState`, not from a fake handshake.

Configuration shows the active protocol and refuses to start a profile the engine cannot load, including an IPsec profile on Android 8 through 10. The give-up notification stays protocol-agnostic: traffic is not protected, with the existing Always-on / lockdown wording.

### Phase 2 — OpenVPN UDP

Add `.ovpn` import, the matching manual form, and one OpenVPN engine, only after the program is licensed AGPL-3.0-or-later (or a paid ics-openvpn license is in hand). The engine is OpenVPN 3, not OpenVPN 2. UDP remotes. The monitor uses the same up/down rules. Health for retry comes from the OpenVPN session, not from a fake handshake.

### Phase 3 — OpenVPN TCP

TCP is a per-profile or per-remote choice, not a silent fallback that hides a UDP failure. If both exist, the user can see which one is in use. Automatic "try UDP, then TCP" is a later option and must have a timeout so the monitor does not sit in connecting forever.

### Phase 4 — Only with evidence

Add an obfuscated transport only after logs or user reports show that clear WireGuard, IPsec, and OpenVPN are blocked on networks the user cares about. Reuse an engine the app already runs. Do not add a new tunnel type in this phase by default.

## What not to do

- Do not merge protocol code into `WifiMonitorService`. The Wi-Fi decision is already the hard part of this app.
- Do not run a second poller, a second retry policy, or a second exclusion list per protocol.
- Do not store IPsec or OpenVPN passwords, pre-shared keys, or private keys in DataStore or in the diagnostic file.
- Do not drop WireGuard, or route WireGuard through a third-party wrapper, to make another protocol easier.
- Do not treat Shadowsocks, a proxy, or a proprietary stack as part of this delivery.
- Do not embed strongSwan, ics-openvpn, or OpenVPN 3 while the program is still under the "personal projects" line. AGPL-3.0-or-later comes first.
- Do not vendor OpenVPN 2.
- Do not declare a second app `VpnService` for platform IPsec. strongSwan, if added later under AGPL, brings its own service and must not run at the same time as `GoBackend$VpnService`.
- Do not parse an IPsec profile as a WireGuard config, or the reverse.
- Do not claim per-app exclusions work for platform IPsec.
- Do not change Always-on VPN or lockdown behavior. The app still cannot set those itself.

## Done when

- A WireGuard profile can be imported or typed in, and an IPsec profile can be imported or typed in. Each can be brought up and down by the existing Wi-Fi policy.
- Only one of them is up at a time. Switching profiles tears the previous tunnel down.
- Excluded apps bypass the VPN for WireGuard. The IPsec UI says they do not.
- The main screen shows session totals for WireGuard. It does not invent totals or a handshake age for IPsec.
- On Android 8 through 10, an IPsec profile is saved if it is valid and refused at start with a clear message.
- Retries give up into the same high-priority notification.
- Secrets and server names stay out of the shared log in the same way they do today.
- Any new native dependency, if OpenVPN or strongSwan is added later, is checksummed, and the program is AGPL-3.0-or-later with source published beside the release. Platform IPsec needs neither.
