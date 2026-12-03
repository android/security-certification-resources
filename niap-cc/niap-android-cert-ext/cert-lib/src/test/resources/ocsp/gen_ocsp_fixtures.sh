#!/bin/bash
# Generates long-validity (10-year) NIAP-profile-compliant PKI (EC P-384 / SHA-384)
# and stapled OCSP response fixtures for JVM unit tests in cert-lib.
set -euo pipefail

O="${OPENSSL_BIN:-/opt/homebrew/bin/openssl}"
OUT_DIR="$(cd "$(dirname "$0")" && pwd)"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

cd "$TMP_DIR"

# --- Root CA (EC P-384, ecdsa-with-SHA384) ---
"$O" ecparam -name secp384r1 -genkey -noout -out ca.key
"$O" req -x509 -new -key ca.key -sha384 -days 3650 -subj "/CN=NIAP Test Root CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -addext "subjectKeyIdentifier=hash" \
  -out ca.crt

# --- Server leaf (EC P-384, ecdsa-with-SHA384, satisfies NiapCertValidator) ---
"$O" ecparam -name secp384r1 -genkey -noout -out server.key
"$O" req -new -key server.key -subj "/CN=localhost" -out server.csr
cat > server.ext <<EOF
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=serverAuth
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid
subjectAltName=DNS:localhost,IP:127.0.0.1
authorityInfoAccess=OCSP;URI:http://127.0.0.1:8888
EOF
"$O" x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -sha384 -days 3650 \
  -extfile server.ext -out server.crt

# --- Unrelated signer used to forge an OCSP response ---
"$O" ecparam -name secp384r1 -genkey -noout -out rogue.key
"$O" req -x509 -new -key rogue.key -sha384 -days 3650 -subj "/CN=Rogue OCSP Signer" -out rogue.crt

# --- OCSP responder databases ---
SERIAL="$("$O" x509 -in server.crt -noout -serial | cut -d= -f2)"
printf "V\t391231235959Z\t\t%s\tunknown\t/CN=localhost\n" "$SERIAL" > index-good.txt
printf "R\t391231235959Z\t%s\t%s\tunknown\t/CN=localhost\n" "$(date -u +%y%m%d%H%M%SZ)" "$SERIAL" > index-revoked.txt

# --- OCSP responses (-ndays 3650 for long-lived unit test fixtures) ---
"$O" ocsp -issuer ca.crt -cert server.crt -no_nonce -reqout req.der

# good: CA-signed with ecdsa-with-SHA384
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt -rsigner ca.crt -rkey ca.key -rmd sha384 -ndays 3650 -respout good.der

# good-nocerts: CA-signed with ecdsa-with-SHA384, no embedded responder cert
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt -rsigner ca.crt -rkey ca.key -rmd sha384 -ndays 3650 -resp_no_certs -respout good-nocerts.der

# revoked: CA-signed with ecdsa-with-SHA384, status=revoked
"$O" ocsp -reqin req.der -index index-revoked.txt -CA ca.crt -rsigner ca.crt -rkey ca.key -rmd sha384 -ndays 3650 -respout revoked.der

# badsigner: signed by an unauthorized rogue key
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt -rsigner rogue.crt -rkey rogue.key -rmd sha384 -ndays 3650 -respout badsigner.der

# good-sha256: CA-signed good response using ecdsa-with-SHA256 (outside FIA_X509_EXT.1.1)
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt -rsigner ca.crt -rkey ca.key -rmd sha256 -ndays 3650 -respout good-sha256.der

# corrupt: good-nocerts.der with a flipped signature byte
python3 - <<'EOF'
b = bytearray(open('good-nocerts.der', 'rb').read())
b[-1] ^= 0x01
open('corrupt.der', 'wb').write(bytes(b))
EOF

cp ca.crt server.crt good.der good-nocerts.der revoked.der badsigner.der good-sha256.der corrupt.der "$OUT_DIR/"
echo "Generated OCSP test fixtures in $OUT_DIR"
