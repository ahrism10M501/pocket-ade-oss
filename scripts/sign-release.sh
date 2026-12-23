#!/usr/bin/env bash
# Signs a Pocket ADE release with the owner's release key and publishes it to artifacts/.
# Run it yourself in a terminal: the key's password is typed at the prompts and never stored,
# so an agent working on this PC cannot sign an APK the phone would accept as an update.
#
#   scripts/sign-release.sh [unsigned.apk]   # default: the release build of this checkout
#
# The first run creates the key (~/.config/pocket-ade/release.p12) and a lineage that rotates the
# app from the old debug-key signature. Phones update in place once, then refuse debug-signed APKs.
# Back up release.p12 and release.lineage and remember the password: without them the next update
# can only be installed by uninstalling the app (and importing the pairing file again).
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=$(sed -n 's/^sdk\.dir=//p' local.properties)
tools=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
keys=${POCKET_RELEASE_KEYS:-$HOME/.config/pocket-ade}
store=$keys/release.p12 lineage=$keys/release.lineage
debug=(--ks "$HOME/.android/debug.keystore" --ks-pass pass:android --ks-key-alias androiddebugkey)
input=${1:-app/build/outputs/apk/release/app-release-unsigned.apk}

version=$(sed -n 's/^VERSION = "\(.*\)"/\1/p' server/common.py)
built=$("$tools/aapt2" dump badging "$input" | sed -n "s/^package: name='dev.pocketade' .*versionName='\([^']*\)'.*/\1/p")
[ "$built" = "$version" ] || { echo "APK의 버전($built)이 server/common.py VERSION($version)과 다릅니다." >&2; exit 1; }
mkdir -p artifacts
output=artifacts/pocket-ade-$version.apk
[ ! -e "$output" ] || { echo "$output 이(가) 이미 있습니다." >&2; exit 1; }

if [ ! -e "$store" ]; then
    mkdir -p -m 700 "$keys"
    echo "새 릴리스 키를 만듭니다. 비밀번호는 어디에도 저장되지 않으니 따로 기억해 두세요."
    keytool -genkeypair -keystore "$store" -storetype PKCS12 -alias release -keyalg RSA -keysize 4096 \
        -validity 36500 -dname "CN=Pocket ADE release"
    chmod 600 "$store"
fi
if [ ! -e "$lineage" ]; then
    # rollback=false: once a phone has this key, an APK signed only with the debug key cannot update it.
    "$tools/apksigner" rotate --out "$lineage" --old-signer "${debug[@]}" --set-rollback false \
        --new-signer --ks "$store" --ks-key-alias release
fi
"$tools/apksigner" sign "${debug[@]}" --next-signer --ks "$store" --ks-key-alias release \
    --lineage "$lineage" --rotation-min-sdk-version 28 --v4-signing-enabled false --out "$output.part" "$input"
"$tools/apksigner" verify --min-sdk-version 28 --print-certs "$output.part" | grep -E '^Signer #1 certificate (DN|SHA-256)'
mv "$output.part" "$output"
(cd artifacts && sha256sum "${output#artifacts/}" > "${output#artifacts/}.sha256")
echo "배포 준비 완료: $output"
