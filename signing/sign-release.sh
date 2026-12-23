#!/usr/bin/env bash
# Sign a release APK with the PocketMedia upload key and the signing-key rotation lineage.
#
#   signing/sign-release.sh <unsigned.apk> <output.apk>
#
# Two keys are used, on purpose:
#   upload key  (new)  signs the APK Signature Scheme v3 block, with the lineage in signing/lineage.bin
#   legacy key  (old)  signs v1 (JAR) and v2 only, because Android 8.1 and older cannot follow a key
#                      rotation and only accept an update signed by the key they already have
# Android 9+ reads the v3 block and sees a valid rotation from the legacy key, so it installs over an
# install made before the rotation. Nothing needs uninstalling.
#
# Env:
#   UPLOAD_KEYSTORE_FILE      path to the upload keystore (PKCS12)
#   UPLOAD_KEYSTORE_PASSWORD  its store password
#   UPLOAD_KEY_ALIAS          key alias in it (default: upload)
#   UPLOAD_KEY_PASSWORD       its key password (default: the store password)
#   LEGACY_KEYSTORE_FILE      path to the legacy keystore
#   LEGACY_KEYSTORE_PASSWORD  its password (default: pocketmedia, it was never a secret)
#   LEGACY_KEY_ALIAS          its alias (default: pocketmedia)
#   ANDROID_BUILD_TOOLS       optional: directory holding apksigner and zipalign
set -euo pipefail

in_apk="${1:?usage: sign-release.sh <unsigned.apk> <output.apk>}"
out_apk="${2:?usage: sign-release.sh <unsigned.apk> <output.apk>}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

for v in UPLOAD_KEYSTORE_FILE UPLOAD_KEYSTORE_PASSWORD LEGACY_KEYSTORE_FILE; do
  [ -n "${!v:-}" ] || { echo "error: $v is not set" >&2; exit 1; }
done
[ -f "$UPLOAD_KEYSTORE_FILE" ] || { echo "error: no upload keystore at $UPLOAD_KEYSTORE_FILE" >&2; exit 1; }
[ -f "$LEGACY_KEYSTORE_FILE" ] || { echo "error: no legacy keystore at $LEGACY_KEYSTORE_FILE" >&2; exit 1; }
[ -f "$here/lineage.bin" ] || { echo "error: $here/lineage.bin is missing" >&2; exit 1; }

export UPLOAD_KEY_ALIAS="${UPLOAD_KEY_ALIAS:-upload}"
export UPLOAD_KEY_PASSWORD="${UPLOAD_KEY_PASSWORD:-$UPLOAD_KEYSTORE_PASSWORD}"
export LEGACY_KEY_ALIAS="${LEGACY_KEY_ALIAS:-pocketmedia}"
export LEGACY_KEYSTORE_PASSWORD="${LEGACY_KEYSTORE_PASSWORD:-pocketmedia}"

# The keystore must be exactly the one this repository was rotated to. A truncated secret or the
# wrong file otherwise fails much later, as an uninstallable release.
expected="$(tr -d '[:space:]' < "$here/keystore.sha256")"
actual="$(sha256sum "$UPLOAD_KEYSTORE_FILE" | cut -d' ' -f1)"
[ "$expected" = "$actual" ] || {
  echo "error: upload keystore does not match signing/keystore.sha256" >&2
  echo "       expected $expected" >&2
  echo "       got      $actual" >&2
  exit 1
}

if [ -n "${ANDROID_BUILD_TOOLS:-}" ]; then
  bt="$ANDROID_BUILD_TOOLS"
else
  sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  [ -n "$sdk" ] || { echo "error: set ANDROID_HOME or ANDROID_BUILD_TOOLS" >&2; exit 1; }
  bt="$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)"
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

"$bt/zipalign" -p -f 4 "$in_apk" "$work/aligned.apk"

"$bt/apksigner" sign \
  --ks "$LEGACY_KEYSTORE_FILE" --ks-key-alias "$LEGACY_KEY_ALIAS" \
  --ks-pass "env:LEGACY_KEYSTORE_PASSWORD" --key-pass "env:LEGACY_KEYSTORE_PASSWORD" \
  --next-signer \
  --ks "$UPLOAD_KEYSTORE_FILE" --ks-key-alias "$UPLOAD_KEY_ALIAS" \
  --ks-pass "env:UPLOAD_KEYSTORE_PASSWORD" --key-pass "env:UPLOAD_KEY_PASSWORD" \
  --lineage "$here/lineage.bin" --rotation-min-sdk-version 28 \
  --v4-signing-enabled false \
  --out "$work/signed.apk" "$work/aligned.apk"

# Refuse to publish anything that is not signed by the upload key. Ask apksigner what Android 9+ sees:
# the label in front of the digest ("Signer #1", "Signer (minSdkVersion=...)") differs between
# apksigner versions, so match the digest alone and require it to be the only signer.
certs_new="$("$bt/apksigner" verify --min-sdk-version 28 --print-certs "$work/signed.apk")"
certs_old="$("$bt/apksigner" verify --min-sdk-version 21 --max-sdk-version 27 --print-certs "$work/signed.apk")"
echo "--- $bt, Android 9+ sees:"; echo "$certs_new"
echo "--- Android 8.1 and older see:"; echo "$certs_old"
signed_fp="$(sed -nE '/[Ss]tamp/d; s/^.*[Ss]igner.*certificate SHA-256 digest: *//p' <<<"$certs_new" \
  | tr 'A-F' 'a-f' | sort -u)"
expected_fp="$(tr -d '[:space:]' < "$here/upload-key-sha256.txt")"
[ "$signed_fp" = "$expected_fp" ] || {
  echo "error: APK is not signed by the upload key (got '$signed_fp', expected '$expected_fp')" >&2
  exit 1
}

# ... and that it carries the rotation, or Android 9+ would treat it as a different app.
lineage_out="$("$bt/apksigner" lineage --in "$work/signed.apk" --print-certs)"
grep -qi "f270f418f210c1d1113c7453546c69a586f497b0e67b60b5b1fd72cb6ce43aec" <<<"$lineage_out" || {
  echo "error: APK has no rotation from the legacy key" >&2; exit 1; }
grep -qi "$expected_fp" <<<"$lineage_out" || {
  echo "error: APK's rotation does not end at the upload key" >&2; exit 1; }

"$bt/apksigner" verify "$work/signed.apk"
mv "$work/signed.apk" "$out_apk"
echo "signed $out_apk"
echo "  upload key  $expected_fp"
echo "  lineage     legacy key -> upload key, rotation from API 28 (Android 9)"
