# Third-party notices

WiFi VPN ships the components below inside its APK. Each keeps its own license; the full
license texts are linked. The same list is shown in the app under **About → Open-source
licenses**.

| Component | Version | Used for | License |
|---|---|---|---|
| WireGuard tunnel library for Android (`com.wireguard.android:tunnel`) | 1.0.20260102 (checksummed in `gradle/verification-metadata.xml`) | WireGuard configuration model, key handling, JNI bridge | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) — Copyright © WireGuard LLC |
| wireguard-go (`libwg-go.so`, inside the library above) | as bundled | WireGuard protocol implementation | [MIT](https://opensource.org/license/mit) — Copyright © WireGuard LLC |
| Go standard library / runtime (compiled into `libwg-go.so`) | as bundled | runtime of wireguard-go | [BSD-3-Clause](https://opensource.org/license/bsd-3-clause) — Copyright © The Go Authors |
| AndroidX (core, appcompat, activity, lifecycle, datastore, work, security-crypto, constraintlayout, recyclerview) | see `gradle/libs.versions.toml` | Android app framework | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) — Copyright © The Android Open Source Project |
| Material Components for Android | see `gradle/libs.versions.toml` | UI | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) — Copyright © Google LLC |
| Kotlin standard library, kotlinx.coroutines | see `gradle/libs.versions.toml` | language runtime | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) — Copyright © JetBrains s.r.o. and contributors |
| Google Tink (transitive, via security-crypto; used once to migrate old encrypted settings) | as resolved | legacy settings migration | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) — Copyright © Google LLC |

## Not shipped

- **OpenVPN**: the app's OpenVPN client is an independent implementation of the protocol
  (`app/src/main/java/com/wifivpn/app/vpn/openvpn`). No source from OpenVPN 2 (GPL-2.0),
  OpenVPN 3 (AGPL-3.0 / MPL-2.0) or OpenVPN for Android / ics-openvpn (GPL-2.0-or-later) is
  included, so their terms do not apply to the APK.
- **IKEv2/IPsec** runs in Android's platform VPN (`android.net.VpnManager`); no IPsec library is
  bundled.
- OpenVPN 2.x, wireguard-go, wireguard-tools and strongSwan appear only inside the Docker image
  that the test scripts in `scripts/` build locally. They are not distributed with the app.

## Trademarks

WireGuard is a registered trademark of Jason A. Donenfeld. OpenVPN is a registered trademark
of OpenVPN Inc. This app is not affiliated with or endorsed by either.
