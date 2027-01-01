#!/usr/bin/env bash
# On-device smoke test: brings WireGuard, OpenVPN and platform IKEv2 up for real on a running
# emulator (or a device that can reach this host as 10.0.2.2 / SMOKE_HOST), against servers in
# Docker, through the instrumented test EngineSmokeTest.
#
#   scripts/device-smoke/run.sh            # emulator must already be booted (adb devices)
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
IMAGE_DIR="$ROOT/scripts/openvpn-interop"
HERE="$ROOT/scripts/device-smoke"
OUT="$ROOT/build/device-smoke"
IMAGE=wifivpn-openvpn-interop
NAME=wifivpn-device-smoke
ADB=${ADB:-adb}
PKG=com.wifivpn.app

cleanup() {
    docker rm -f "$NAME" >/dev/null 2>&1 || true
}
# SMOKE_KEEP=1 leaves the servers running afterwards (for debugging on the device).
if [[ "${SMOKE_KEEP:-0}" != "1" ]]; then
    trap cleanup EXIT
fi
CLASSES=${SMOKE_CLASSES:-com.wifivpn.app.EngineSmokeTest,com.wifivpn.app.MonitorFlowSmokeTest}

rm -rf "$OUT"
mkdir -p "$OUT"
docker build -q -t "$IMAGE" "$IMAGE_DIR" >/dev/null
docker run --rm --user "$(id -u):$(id -g)" -v "$OUT:/work" -v "$HERE:/opt/smoke:ro" -w /work "$IMAGE" \
    sh -c 'sh /opt/interop/gen.sh >/dev/null && sh /opt/smoke/servers.sh gen'

cleanup
docker run -d --name "$NAME" --cap-add NET_ADMIN --device /dev/net/tun \
    -v "$OUT:/work:ro" -v "$HERE:/opt/smoke:ro" \
    -p 127.0.0.1:11194:1194/udp -p 127.0.0.1:51820:51820/udp \
    -p 127.0.0.1:500:500/udp -p 127.0.0.1:4500:4500/udp \
    "$IMAGE" sh /opt/smoke/servers.sh serve >/dev/null

for _ in $(seq 1 30); do
    if docker logs "$NAME" 2>&1 | grep -q 'Initialization Sequence Completed'; then
        break
    fi
    sleep 1
done
docker logs "$NAME" 2>&1 | grep -E 'ready|Initialization Sequence' || true

(cd "$ROOT" && ./gradlew :app:installDebug :app:installDebugAndroidTest --console=plain -q)
"$ADB" shell appops set "$PKG" ACTIVATE_VPN allow
"$ADB" shell appops set "$PKG" ACTIVATE_PLATFORM_VPN allow
for perm in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do
    "$ADB" shell pm grant "$PKG" "android.permission.$perm" 2>/dev/null || true
done

b64() { base64 -w0 "$1"; }

# Outage orchestration for MonitorFlowSmokeTest: drop the OpenVPN server's traffic when the
# test says "ready", restore it once the test reports "detected" (or after 150 s).
# A firewall drop, not `docker pause`: with data-channel offload (DCO) the server's kernel keeps
# answering pings while the process is frozen, so a paused server still looks alive.
block() {
    # Both directions: with only inbound dropped, the server would keep pinging the client.
    docker exec "$NAME" iptables "$1" INPUT -p udp --dport 1194 -j DROP
    docker exec "$NAME" iptables "$1" OUTPUT -p udp --sport 1194 -j DROP
}
outage() {
    local deadline
    deadline=$((SECONDS + 600))
    while (( SECONDS < deadline )); do
        if "$ADB" logcat -d -s SmokeOutage:I 2>/dev/null | grep -q 'ready'; then
            echo "[outage] server unreachable"
            block -I
            local until=$((SECONDS + 150))
            while (( SECONDS < until )); do
                if "$ADB" logcat -d -s SmokeOutage:I 2>/dev/null | grep -q 'detected'; then
                    break
                fi
                sleep 2
            done
            echo "[outage] server reachable again"
            block -D
            return 0
        fi
        sleep 2
    done
}

"$ADB" logcat -c
outage &
OUTAGE_PID=$!
set +e
"$ADB" shell am instrument -w -r \
    -e class "$CLASSES" \
    -e outage 1 \
    -e wg "$(b64 "$OUT/client-wg.conf")" \
    -e ovpn "$(b64 "$OUT/client-emu.ovpn")" \
    -e ipsec "$(b64 "$OUT/client-ipsec.txt")" \
    "$PKG.test/androidx.test.runner.AndroidJUnitRunner" | tee "$OUT/instrument.txt"
set -e
kill "$OUTAGE_PID" 2>/dev/null || true
block -D 2>/dev/null || true
if grep -qE 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$OUT/instrument.txt" || \
    ! grep -q '^OK ' "$OUT/instrument.txt"; then
    echo "---- server log (tail) ----"
    docker logs "$NAME" 2>&1 | tail -n 60
    docker exec "$NAME" tail -n 40 /tmp/charon.log 2>/dev/null || true
    echo "---- app diagnostic log (tail) ----"
    "$ADB" shell run-as "$PKG" tail -n 80 files/logs/wifi-vpn-diagnostic.log 2>/dev/null || true
    exit 1
fi
