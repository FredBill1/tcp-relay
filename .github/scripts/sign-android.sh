#!/usr/bin/env bash
set -euo pipefail

unsigned_apk=${1:?Pass the unsigned APK}
signed_apk=${2:?Pass the output APK path}
abi=${3:?Pass the expected APK architecture}
mode=${4:?Pass release or test}
tools_dir="${ANDROID_HOME:?}/build-tools/37.0.0"
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/tcp-relay-sign.XXXXXX")
keystore="$work/signing.keystore"
aligned="$work/aligned.apk"

cleanup() {
    for file in "$keystore" "$aligned"; do
        if [[ -f "$file" ]]; then unlink -- "$file"; fi
    done
    rmdir -- "$work"
}
trap cleanup EXIT

case "$mode" in
    release)
        for secret in ANDROID_KEYSTORE_BASE64 ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD; do
            if [[ -z "${!secret:-}" ]]; then
                echo "::error::Missing required Actions secret $secret."
                exit 1
            fi
        done
        (umask 077; printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 --decode > "$keystore")
        unset ANDROID_KEYSTORE_BASE64
        ;;
    test)
        export ANDROID_KEYSTORE_PASSWORD
        ANDROID_KEYSTORE_PASSWORD=$(openssl rand -hex 24)
        export ANDROID_KEY_ALIAS=tcp-relay-test
        export ANDROID_KEY_PASSWORD="$ANDROID_KEYSTORE_PASSWORD"
        (umask 077; keytool -genkeypair -storetype PKCS12 -keystore "$keystore" \
            -storepass:env ANDROID_KEYSTORE_PASSWORD -keypass:env ANDROID_KEY_PASSWORD \
            -alias "$ANDROID_KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 90 \
            -dname 'CN=TCP Relay Test' -noprompt)
        ;;
    *)
        echo "::error::Unknown APK signing mode."
        exit 1
        ;;
esac

"$tools_dir/zipalign" -P 16 -f 4 "$unsigned_apk" "$aligned"
"$tools_dir/apksigner" sign --ks "$keystore" --ks-key-alias "$ANDROID_KEY_ALIAS" \
    --ks-pass env:ANDROID_KEYSTORE_PASSWORD --key-pass env:ANDROID_KEY_PASSWORD \
    --v4-signing-enabled false --out "$signed_apk" "$aligned"
"$tools_dir/apksigner" verify --print-certs "$signed_apk"
"$tools_dir/zipalign" -c -P 16 4 "$signed_apk"

badging=$("$tools_dir/aapt2" dump badging "$signed_apk")
if grep -q '^application-debuggable' <<< "$badging"; then
    echo "::error::The APK is debuggable."
    exit 1
fi

python3 - "$signed_apk" "$abi" <<'PY'
import sys
from zipfile import ZipFile

with ZipFile(sys.argv[1]) as apk:
    abi = sys.argv[2]
    libraries = {path for path in apk.namelist()
                 if path.startswith("lib/") and path.endswith(".so")}
    if {path.split("/")[1] for path in libraries} != {abi}:
        raise SystemExit(f"Unexpected APK native libraries: {sorted(libraries)}")
    if f"lib/{abi}/libtcp_relay_lib.so" not in libraries:
        raise SystemExit(f"Missing TCP Relay native library for {abi}")
PY
