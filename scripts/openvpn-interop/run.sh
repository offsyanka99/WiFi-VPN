#!/usr/bin/env bash
# OpenVPN interoperability test: runs the app's pure-Kotlin OpenVPN client (JVM unit test
# OpenVpnInteropTest) against real OpenVPN 2.x servers in Docker.
#
# Covers UDP and TCP, tls-auth / tls-crypt / tls-crypt-v2, certificate and password login,
# AES-GCM and ChaCha20-Poly1305, stub-v2 framing, inline CRL, peer-fingerprint without a CA,
# server-initiated renegotiation, and AUTH_FAILED. Needs only Docker and the Android SDK.
#
#   scripts/openvpn-interop/run.sh
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
HERE="$ROOT/scripts/openvpn-interop"
OUT="$ROOT/build/openvpn-interop"
IMAGE=wifivpn-openvpn-interop
NAME=wifivpn-openvpn-interop

cleanup() {
    docker rm -f "$NAME" >/dev/null 2>&1 || true
}
trap cleanup EXIT

rm -rf "$OUT"
mkdir -p "$OUT"
docker build -q -t "$IMAGE" "$HERE" >/dev/null
docker run --rm --user "$(id -u):$(id -g)" -v "$OUT:/work" -w /work "$IMAGE" sh /opt/interop/gen.sh

cleanup
docker run -d --name "$NAME" --cap-add NET_ADMIN --device /dev/net/tun -v "$OUT:/work:ro" \
    -p 127.0.0.1:11194:1194/udp -p 127.0.0.1:11195:1195/tcp \
    -p 127.0.0.1:11196:1196/udp -p 127.0.0.1:11197:1197/udp \
    "$IMAGE" sh /opt/interop/serve.sh >/dev/null

ready=0
for _ in $(seq 1 60); do
    ready=$(docker logs "$NAME" 2>&1 | grep -c 'Initialization Sequence Completed' || true)
    if [[ "$ready" -ge 4 ]]; then
        break
    fi
    if [[ "$(docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null || true)" != "true" ]]; then
        break
    fi
    sleep 1
done
if [[ "$ready" -lt 4 ]]; then
    echo "::error::OpenVPN servers did not start ($ready/4)"
    docker logs "$NAME" 2>&1 | tail -n 80
    exit 1
fi

set +e
(cd "$ROOT" && OVPN_INTEROP_DIR="$OUT" ./gradlew :app:testDebugUnitTest --rerun \
    --tests 'com.wifivpn.app.vpn.openvpn.OpenVpnInteropTest' --console=plain)
status=$?
set -e
if [[ "$status" -ne 0 ]]; then
    echo "---- server log (tail) ----"
    docker logs "$NAME" 2>&1 | tail -n 120
fi
exit "$status"
