#!/bin/sh
# Inside the reference image: generates WireGuard and IKEv2 material next to the OpenVPN
# PKI from gen.sh, writes the emulator-side client profiles, then (with "serve") runs
# wireguard-go, strongSwan and OpenVPN server-1. 10.0.2.2 is the host as the emulator sees it.
set -eu
cd /work
HOST=${SMOKE_HOST:-10.0.2.2}

if [ "${1:-}" = "gen" ]; then
    umask 077
    wg genkey > wg-server.key
    wg pubkey < wg-server.key > wg-server.pub
    wg genkey > wg-client.key
    wg pubkey < wg-client.key > wg-client.pub
    cat > wg-server.conf <<EOF
[Interface]
PrivateKey = $(cat wg-server.key)
ListenPort = 51820

[Peer]
PublicKey = $(cat wg-client.pub)
AllowedIPs = 10.98.0.2/32
EOF
    cat > client-wg.conf <<EOF
[Interface]
PrivateKey = $(cat wg-client.key)
Address = 10.98.0.2/32
DNS = 10.98.0.1

[Peer]
PublicKey = $(cat wg-server.pub)
AllowedIPs = 10.98.0.0/24
Endpoint = $HOST:51820
EOF
    sed "s/^remote 127.0.0.1 11194$/remote $HOST 11194/" client-1.ovpn > client-emu.ovpn
    cat > swanctl.conf <<EOF
connections {
    phone {
        version = 2
        pools = vpool
        local {
            auth = psk
            id = $HOST
        }
        remote {
            auth = psk
            id = phone@smoke.test
        }
        children {
            net {
                local_ts = 0.0.0.0/0
            }
        }
    }
}
pools {
    vpool {
        addrs = 10.97.0.10-10.97.0.50
        dns = 10.97.0.1
    }
}
secrets {
    ike-phone {
        id-1 = $HOST
        id-2 = phone@smoke.test
        secret = "smoke-test-pre-shared-key"
    }
}
EOF
    printf 'server=%s\nidentity=phone@smoke.test\nauth=psk\npsk=smoke-test-pre-shared-key\n' "$HOST" > client-ipsec.txt
    chmod 644 client-wg.conf client-emu.ovpn client-ipsec.txt
    exit 0
fi

# serve
wireguard-go wg0
wg setconf wg0 /work/wg-server.conf
ip addr add 10.98.0.1/24 dev wg0
ip link set wg0 up
echo "wireguard-go ready"

mkdir -p /etc/swanctl/conf.d
cp /work/swanctl.conf /etc/swanctl/conf.d/smoke.conf
CHARON=/usr/lib/strongswan/charon
[ -x "$CHARON" ] || CHARON=/usr/libexec/ipsec/charon
"$CHARON" > /tmp/charon.log 2>&1 &
for _ in 1 2 3 4 5 6 7 8 9 10; do
    if swanctl --load-all >/dev/null 2>&1; then echo "strongswan ready"; break; fi
    sleep 1
done

exec openvpn --config /work/server-1.conf
