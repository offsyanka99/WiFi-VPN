# Test fixtures

Throw-away certificates and keys used only by unit tests. They protect nothing and must never
be used for a real VPN. Regenerate with OpenSSL 3 (100-year validity so tests do not expire):

- `ca.crt` — P-256 test CA (its key was deleted after signing).
- `server.crt` / `server.key` — `CN=vpn-server,emailAddress=ops@example.com,O=Example,C=US`,
  EKU serverAuth; `server.sha256` is its SHA-256 fingerprint.
- `client-only.crt` / `.key` — EKU clientAuth only (must fail `remote-cert-tls server`).
- `user-rsa.crt` with `user-rsa-pkcs1.key` / `user-rsa-pkcs8.key` — RSA 2048, SAN
  `alice@example.com`; `user.p12` bundles them (password `p12pass`).
- `ec-sec1.key`, `other-ec-sec1.key` — SEC1 EC keys (key/certificate mismatch cases).
- `encrypted.key` — PKCS#8 encrypted with `secret` (must be rejected).
- `crl-empty.pem`, `crl-revoked.pem` — CRLs from the test CA; the second revokes `server.crt`.
- `static.key` — OpenVPN 2048-bit static key (tls-auth / tls-crypt).
