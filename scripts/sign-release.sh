#!/usr/bin/env bash
set -euo pipefail
umask 077
tag=${1:?missing validated tag}
revision=${2:?missing validated revision}
[[ $tag =~ ^v[0-9]+\.[0-9]+\.[0-9]+-auto\.[1-9][0-9]*$ && ${tag##*.} == "$revision" ]]
tools="$ANDROID_HOME/build-tools/36.0.0"
input=app/build/outputs/apk/release/app-release-unsigned.apk
expected=e36ff63986f095cca6714429cee65aa596296e95d71f822fa5cde776a6875f8a
key=$(mktemp)
trap 'rm -f "$key"' EXIT
printf '%s' "${NCELL_KEYSTORE_BASE64:?}" | base64 -d > "$key"
unset NCELL_KEYSTORE_BASE64
mkdir -p dist
name="ncell-auto-$tag.apk"
"$tools/apksigner" sign --ks "$key" --ks-type PKCS12 --ks-key-alias "${NCELL_KEY_ALIAS:?}" \
    --ks-pass env:NCELL_STORE_PASSWORD --key-pass env:NCELL_KEY_PASSWORD \
    --v4-signing-enabled false --out "dist/$name" "$input"
unset NCELL_STORE_PASSWORD NCELL_KEY_PASSWORD
cd dist
cert=$("$tools/apksigner" verify --print-certs "$name" | sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p')
[[ $cert == "$expected" ]] || { echo "Unexpected APK signing certificate" >&2; exit 1; }
info=$("$tools/aapt" dump badging "$name" | sed -n '1p')
[[ $info == "package: name='dev.anishkn.ncell.auto' versionCode='$((10102+revision))' versionName='${tag#v}' "* ]] || {
    echo "Package or version mismatch" >&2; exit 1;
}
sha256sum "$name" > SHA256SUMS
sha256sum -c SHA256SUMS
