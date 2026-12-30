#!/usr/bin/env bash
set -euo pipefail
tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/${BUILD_TOOLS_VERSION:-35.0.0}"
dir=android/app/build/outputs/apk/release
version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["elements"][0]["versionName"])' "$dir/output-metadata.json")
mkdir -p installers
apk="installers/Listening-Room-$version.apk"
"$tools/apksigner" sign --ks "${1:?Keystore required}" --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android --out "$apk" "$dir/app-release-unsigned.apk"
expected=073f51a99c014028237c3ff7c21e0b56680beb50cef4bfddb0be263683798787
"$tools/apksigner" verify --print-certs "$apk" | grep -Fx "Signer #1 certificate SHA-256 digest: $expected"
rm -f "$apk.idsig"
