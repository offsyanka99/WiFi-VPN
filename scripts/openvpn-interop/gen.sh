#!/bin/sh
# Generates a throw-away PKI, wrap keys, four server configs, and the matching inline client
# profiles in the current directory. Runs inside the interop image (OpenSSL 3 + OpenVPN 2.x).
set -eu

ec_key_cert() { # name subject extfile
    openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -keyout "$1.key" \
        -out "$1.csr" -subj "$2" 2>/dev/null
    openssl x509 -req -sha256 -days 30 -in "$1.csr" -CA ca.crt -CAkey ca.key -set_serial "$4" \
        -out "$1.crt" -extfile "$3" 2>/dev/null
}

openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -sha256 -days 30 \
    -keyout ca.key -out ca.crt -subj "/CN=WiFi VPN Interop CA" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" 2>/dev/null

printf 'basicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature,keyAgreement\nextendedKeyUsage=serverAuth\n' > server.ext
ec_key_cert server "/O=Interop/CN=interop-server" server.ext 0x1001

# RSA client key in the traditional PKCS#1 form, to exercise that import path.
openssl genrsa -traditional -out client.key 2048 2>/dev/null
openssl req -new -key client.key -out client.csr -subj "/CN=interop-client" 2>/dev/null
printf 'basicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=clientAuth\n' > client.ext
openssl x509 -req -sha256 -days 30 -in client.csr -CA ca.crt -CAkey ca.key -set_serial 0x2001 \
    -out client.crt -extfile client.ext 2>/dev/null

cat > ca.cnf <<'EOF'
[ ca ]
default_ca = CA_default
[ CA_default ]
database = index.txt
crlnumber = crlnumber
default_md = sha256
default_crl_days = 30
certificate = ca.crt
private_key = ca.key
EOF
: > index.txt
echo 01 > crlnumber
openssl ca -batch -config ca.cnf -gencrl -out crl-empty.pem 2>/dev/null
openssl ca -batch -config ca.cnf -revoke server.crt 2>/dev/null
openssl ca -batch -config ca.cnf -gencrl -out crl-revoked.pem 2>/dev/null

openvpn --genkey secret tc.key >/dev/null
openvpn --genkey secret ta.key >/dev/null
openvpn --genkey tls-crypt-v2-server v2s.key >/dev/null
openvpn --tls-crypt-v2 v2s.key --genkey tls-crypt-v2-client v2c.key >/dev/null

# Self-signed pair for peer-fingerprint mode (no CA at all).
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -sha256 -days 30 \
    -keyout pf-server.key -out pf-server.crt -subj "/CN=pf-server" 2>/dev/null
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -sha256 -days 30 \
    -keyout pf-client.key -out pf-client.crt -subj "/CN=pf-client" 2>/dev/null
fp() { openssl x509 -in "$1" -noout -fingerprint -sha256 | cut -d= -f2; }

cat > check.sh <<'EOF'
#!/bin/sh
[ "$(sed -n 1p "$1")" = "alice" ] && [ "$(sed -n 2p "$1")" = "s3cret pass" ]
EOF
chmod +x check.sh

common_server() { # subnet-octet
    cat <<EOF
dev tun
topology subnet
server 10.99.$1.0 255.255.255.0
dh none
keepalive 10 60
verb 3
EOF
}

{ echo "port 1194"; echo "proto udp"; common_server 1
  cat <<'EOF'
ca /work/ca.crt
cert /work/server.crt
key /work/server.key
tls-crypt /work/tc.key
data-ciphers AES-256-GCM:AES-128-GCM:CHACHA20-POLY1305
reneg-sec 10
push "dhcp-option DNS 10.99.1.1"
push "route 10.99.101.0 255.255.255.0"
EOF
} > server-1.conf

{ echo "port 1195"; echo "proto tcp-server"; common_server 2
  cat <<'EOF'
ca /work/ca.crt
cert /work/server.crt
key /work/server.key
tls-auth /work/ta.key 0
auth SHA256
data-ciphers AES-128-GCM
verify-client-cert none
username-as-common-name
script-security 2
tmp-dir /tmp
auth-user-pass-verify /work/check.sh via-file
EOF
} > server-2.conf

{ echo "port 1196"; echo "proto udp"; common_server 3
  cat <<'EOF'
ca /work/ca.crt
cert /work/server.crt
key /work/server.key
tls-crypt-v2 /work/v2s.key
data-ciphers CHACHA20-POLY1305
compress stub-v2
EOF
} > server-3.conf

{ echo "port 1197"; echo "proto udp"; common_server 4
  echo "cert /work/pf-server.crt"
  echo "key /work/pf-server.key"
  echo "<peer-fingerprint>"; fp pf-client.crt; echo "</peer-fingerprint>"
} > server-4.conf

inline() { # tag file
    echo "<$1>"; cat "$2"; echo "</$1>"
}

client_head() { # proto port
    cat <<EOF
client
dev tun
proto $1
remote 127.0.0.1 $2
nobind
resolv-retry infinite
persist-key
persist-tun
verb 3
EOF
}

{ client_head udp 11194
  echo "remote-cert-tls server"
  echo "verify-x509-name interop-server name"
  inline ca ca.crt; inline cert client.crt; inline key client.key; inline tls-crypt tc.key
  inline crl-verify crl-empty.pem
} > client-1.ovpn

{ client_head udp 11194
  echo "remote-cert-tls server"
  inline ca ca.crt; inline cert client.crt; inline key client.key; inline tls-crypt tc.key
  inline crl-verify crl-revoked.pem
} > client-1-revoked.ovpn

for variant in ok wrong; do
    password="s3cret pass"
    [ "$variant" = wrong ] && password="not the password"
    { client_head tcp 11195
      echo "remote-cert-tls server"
      echo "auth SHA256"
      echo "key-direction 1"
      inline ca ca.crt; inline tls-auth ta.key
      echo "<auth-user-pass>"; echo "alice"; echo "$password"; echo "</auth-user-pass>"
    } > "client-2-$variant.ovpn"
done

{ client_head udp 11196
  echo "remote-cert-tls server"
  echo "compress stub-v2"
  echo "data-ciphers CHACHA20-POLY1305:AES-256-GCM"
  inline ca ca.crt; inline cert client.crt; inline key client.key; inline tls-crypt-v2 v2c.key
} > client-3.ovpn

{ client_head udp 11197
  echo "<peer-fingerprint>"; fp pf-server.crt; echo "</peer-fingerprint>"
  inline cert pf-client.crt; inline key pf-client.key
} > client-4.ovpn

echo "generated $(ls | wc -l) files"
