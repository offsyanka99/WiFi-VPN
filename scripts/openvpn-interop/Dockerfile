# Reference servers (OpenVPN 2.x, wireguard-go, strongSwan) and OpenSSL for the interop and
# device smoke tests (see run.sh here and ../device-smoke/run.sh).
FROM alpine:3
RUN apk add --no-cache openvpn openssl wireguard-go wireguard-tools-wg strongswan iptables
COPY gen.sh serve.sh /opt/interop/
