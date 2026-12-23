#!/usr/bin/env bash
set -euo pipefail

# Generate JetBrains Marketplace plugin-signing material outside the repository.
# Usage: scripts/marketplace/generate-signing-key.sh [output-dir]
# Default output: ~/.config/msf-marketplace
out="${1:-$HOME/.config/msf-marketplace}"

if [[ -e "$out/private.pem" || -e "$out/chain.crt" ]]; then
  echo "Refusing to overwrite existing signing material in: $out" >&2
  exit 1
fi

command -v openssl >/dev/null 2>&1 || { echo "openssl is required" >&2; exit 1; }

mkdir -p "$out"
chmod 700 "$out"

read -r -s -p "Private key password (used during generation): " pass
echo
if [[ -z "$pass" ]]; then
  echo "Password must not be empty" >&2
  exit 1
fi

# Same sequence as JetBrains docs: encrypted key -> RSA PEM -> self-signed certificate chain.
openssl genpkey -aes-256-cbc -algorithm RSA \
  -out "$out/private_encrypted.pem" -pkeyopt rsa_keygen_bits:4096 \
  -pass "pass:$pass"
openssl rsa -in "$out/private_encrypted.pem" -out "$out/private.pem" -passin "pass:$pass"
openssl req -key "$out/private.pem" -new -x509 -days 3650 \
  -out "$out/chain.crt" -subj "/CN=Shuora"

chmod 600 "$out/private_encrypted.pem" "$out/private.pem" "$out/chain.crt"

cat <<EOF
Signing material generated in: $out

Add these environment variables (raw PEM or single-line Base64 both work):
  export CERTIFICATE_CHAIN="\$(base64 -w0 "$out/chain.crt")"
  export PRIVATE_KEY="\$(base64 -w0 "$out/private.pem")"
  # PRIVATE_KEY_PASSWORD is optional for the unencrypted private.pem produced above.

Keep private.pem / private_encrypted.pem secret and never commit them.
EOF