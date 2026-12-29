#!/usr/bin/env bash
# Only this step receives the signing key. Never run dependency installers with it.
set -euo pipefail
cd "$(dirname "$0")/.."
bt=${BUILD_TOOLS:-${ANDROID_HOME:?}/build-tools/35.0.0}
: "${VPSLINK_KEYSTORE_B64:?Missing VPSLINK_KEYSTORE_B64}"
umask 077
key=$(mktemp "${RUNNER_TEMP:-/tmp}/vpslink.XXXXXXXX")
trap 'rm -f "$key"' EXIT
printf '%s' "$VPSLINK_KEYSTORE_B64" | base64 --decode > "$key"
unset VPSLINK_KEYSTORE_B64
# Existing installs use the original Android test keystore, with the standard
# local password. The keystore itself is the secret. Support a rewrapped key too.
export VPSLINK_STOREPASS=${VPSLINK_STOREPASS:-android}
for abi in arm64-v8a x86_64; do
    apk="VPSLink-$abi.apk"
    java -jar "$bt/lib/apksigner.jar" sign --ks "$key" --ks-pass env:VPSLINK_STOREPASS \
        --out "build/$apk" "build/unsigned/$apk"
    "$bt/zipalign" -c -P 16 4 "build/$apk"
done
