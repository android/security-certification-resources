#!/bin/bash
# Generates a NIAP-profile-compliant test PKI (P-384 / ecdsa-with-SHA384),
# stapled OCSP responses (good, revoked, badsigner, corrupt, sha256), and a
# client CA + client leaf PKCS#12 bundle for mutual TLS (mTLS) tests.
#
# Usage:
#   gen_pki.sh [outdir]
#
# Environment variables:
#   OPENSSL    Path to OpenSSL binary (default: /opt/homebrew/bin/openssl if present, else openssl)
#   OCSP_DAYS  OCSP response validity in days (default: 30)
#   P12_PASS   Password for client.p12 (default: changeit)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DEFAULT_OPENSSL="/opt/homebrew/bin/openssl"
if [ -n "${OPENSSL:-}" ]; then
  O="$OPENSSL"
elif [ -x "$DEFAULT_OPENSSL" ]; then
  O="$DEFAULT_OPENSSL"
else
  O="openssl"
fi

if ! command -v "$O" >/dev/null 2>&1; then
  echo "ERROR: OpenSSL binary not found: $O" >&2
  exit 1
fi

OCSP_DAYS="${OCSP_DAYS:-30}"
P12_PASS="${P12_PASS:-changeit}"
OUT_DIR="${1:-$SCRIPT_DIR/out/pki}"

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
cd "$OUT_DIR"

b64_single_line() {
  base64 < "$1" | tr -d '\r\n' > "$2"
}

# --- 1. Server Root CA (EC P-384, ecdsa-with-SHA384) ---
"$O" ecparam -name secp384r1 -genkey -noout -out ca.key
"$O" req -x509 -new -key ca.key -sha384 -days 3650 \
  -subj "/CN=NIAP Lab Repro Root CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -addext "subjectKeyIdentifier=hash" \
  -out ca.crt
"$O" x509 -in ca.crt -outform DER -out ca.der

# --- 2. Server Leaf (NIAP-compliant: P-384, SHA-384, AKID/SKID, KU digitalSignature, EKU serverAuth, CA:FALSE) ---
"$O" ecparam -name secp384r1 -genkey -noout -out server.key
"$O" req -new -key server.key -subj "/CN=localhost" -out server.csr
cat > server.ext <<'EOF'
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=serverAuth
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid
subjectAltName=DNS:localhost,IP:127.0.0.1
authorityInfoAccess=OCSP;URI:http://127.0.0.1:8888
EOF
"$O" x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
  -sha384 -days 365 -extfile server.ext -out server.crt

# --- 3. Unauthorized OCSP Signer (for badsigner test) ---
"$O" ecparam -name secp384r1 -genkey -noout -out rogue.key
"$O" req -x509 -new -key rogue.key -sha384 -days 3650 \
  -subj "/CN=Rogue OCSP Signer" \
  -addext "basicConstraints=critical,CA:FALSE" \
  -addext "keyUsage=critical,digitalSignature" \
  -addext "extendedKeyUsage=OCSPSigning" \
  -addext "subjectKeyIdentifier=hash" \
  -out rogue.crt

# --- 4. OCSP Responder Index Databases ---
SERVER_SERIAL="$("$O" x509 -in server.crt -noout -serial | cut -d= -f2)"
REV_DATE="$(date -u +%y%m%d%H%M%SZ)"
printf "V\t301231235959Z\t\t%s\tunknown\t/CN=localhost\n" "$SERVER_SERIAL" > index-good.txt
printf "R\t301231235959Z\t%s\t%s\tunknown\t/CN=localhost\n" "$REV_DATE" "$SERVER_SERIAL" > index-revoked.txt

# --- 5. Stapled OCSP Responses ---
"$O" ocsp -issuer ca.crt -cert server.crt -no_nonce -reqout req.der

# good: CA-signed with ecdsa-with-SHA384
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt \
  -rsigner ca.crt -rkey ca.key -rmd sha384 -ndays "$OCSP_DAYS" \
  -respout good.der

# revoked: CA-signed with ecdsa-with-SHA384, status=revoked
"$O" ocsp -reqin req.der -index index-revoked.txt -CA ca.crt \
  -rsigner ca.crt -rkey ca.key -rmd sha384 -ndays "$OCSP_DAYS" \
  -respout revoked.der

# badsigner: status=good, signed by unauthorized rogue key
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt \
  -rsigner rogue.crt -rkey rogue.key -rmd sha384 -ndays "$OCSP_DAYS" \
  -respout badsigner.der

# good-sha256: CA-signed with ecdsa-with-SHA256 (outside approved SHA-384 OCSP algorithm)
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt \
  -rsigner ca.crt -rkey ca.key -rmd sha256 -ndays "$OCSP_DAYS" \
  -respout good-sha256.der

# corrupt: CA-signed good response (no embedded certs) with last signature byte flipped
"$O" ocsp -reqin req.der -index index-good.txt -CA ca.crt \
  -rsigner ca.crt -rkey ca.key -rmd sha384 -ndays "$OCSP_DAYS" \
  -resp_no_certs -respout good-nocerts.der
python3 - <<'PYEOF'
with open('good-nocerts.der', 'rb') as f:
    data = bytearray(f.read())
data[-1] ^= 0x01
with open('corrupt.der', 'wb') as f:
    f.write(bytes(data))
PYEOF

# --- 6. Client CA + Client Leaf (mTLS) ---
"$O" ecparam -name secp384r1 -genkey -noout -out client-ca.key
"$O" req -x509 -new -key client-ca.key -sha384 -days 3650 \
  -subj "/CN=NIAP Lab Repro Client CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -addext "subjectKeyIdentifier=hash" \
  -out client-ca.crt
"$O" x509 -in client-ca.crt -outform DER -out client-ca.der

"$O" ecparam -name secp384r1 -genkey -noout -out client.key
"$O" req -new -key client.key -subj "/CN=niap-test-client" -out client.csr
cat > client.ext <<'EOF'
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=clientAuth
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid
EOF
"$O" x509 -req -in client.csr -CA client-ca.crt -CAkey client-ca.key -CAcreateserial \
  -sha384 -days 365 -extfile client.ext -out client.crt

"$O" pkcs12 -export \
  -inkey client.key \
  -in client.crt \
  -certfile client-ca.crt \
  -name "niap-test-client" \
  -passout "pass:$P12_PASS" \
  -out client.p12

# --- 7. Base64 Encodings for Intent Extras ---
b64_single_line ca.der ca.b64
b64_single_line client-ca.der client-ca.b64
b64_single_line client.p12 client.p12.b64

echo "PKI generated in $OUT_DIR (OpenSSL: $("$O" version), OCSP_DAYS=$OCSP_DAYS)"
