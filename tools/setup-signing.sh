#!/bin/sh
set -eu
umask 077
cd "$(dirname "$0")/.."
dir="signing/private/ytab"
[ ! -L "$dir" ] && [ ! -L "$dir/release.p12" ] && [ ! -L "$dir/password" ] || exit 1
mkdir -p "$dir"
chmod 700 "$dir"
if [ -s "$dir/release.p12" ] && [ -s "$dir/password" ]; then
    chmod 600 "$dir/release.p12" "$dir/password"
    exit 0
fi
if [ -e "$dir/release.p12" ] || [ -e "$dir/password" ] || [ -f "$dir/certificate.sha256" ]; then
    echo "Restore the existing signing files in $dir before building an update." >&2
    exit 1
fi
openssl rand -hex 32 >"$dir/password"
keytool -genkeypair -alias ytab -keyalg EC -groupname secp256r1 -validity 12000 \
  -storetype PKCS12 -keystore "$dir/release.p12" -storepass:file "$dir/password" \
  -dname "CN=YTab Local"
keytool -exportcert -alias ytab -keystore "$dir/release.p12" -storepass:file "$dir/password" \
  | sha256sum | cut -d' ' -f1 >"$dir/certificate.sha256"
