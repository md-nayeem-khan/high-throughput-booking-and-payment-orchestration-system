#!/usr/bin/env sh
# Prints a one-hour token for running a service locally, without an identity provider.
# The key pair is created on first use in target/dev-idp. Usage: dev-token.sh [user] [role]
set -eu
dir="$(dirname "$0")/../../target/dev-idp"
mkdir -p "$dir"
if [ ! -f "$dir/private.pem" ]; then
  openssl genrsa -out "$dir/private.pem" 2048 2>/dev/null
  openssl rsa -in "$dir/private.pem" -pubout -out "$dir/public.pem" 2>/dev/null
fi
encode() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
header=$(printf '{"alg":"RS256","typ":"JWT"}' | encode)
claims=$(printf '{"iss":"https://idp.local","sub":"%s","roles":["%s"],"exp":%s}' \
  "${1:-dev-user}" "${2:-USER}" "$(($(date +%s) + 3600))" | encode)
signature=$(printf '%s.%s' "$header" "$claims" | openssl dgst -sha256 -sign "$dir/private.pem" -binary | encode)
printf '%s.%s.%s\n' "$header" "$claims" "$signature"
