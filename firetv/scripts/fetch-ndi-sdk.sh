#!/usr/bin/env bash
# Downloads the NDI SDK for Android and puts what the app needs in place:
#   firetv/app/ndi-sdk/include/*.h                     (headers, for compiling)
#   firetv/app/src/main/jniLibs/<abi>/libndi.so        (runtime, packaged in the APK)
#
# Running this means accepting the NDI SDK License Agreement (https://ndi.video).
# The SDK is not stored in this repository.
#
# Usage: firetv/scripts/fetch-ndi-sdk.sh [url-or-local-archive]
set -euo pipefail

HERE="$(cd "$(dirname "$0")/.." && pwd)"   # firetv/
APP="$HERE/app"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

CANDIDATES=(
  "${1:-}"
  "${NDI_SDK_URL:-}"
  "https://downloads.ndi.tv/SDK/NDI_SDK_Android/Install_NDI_SDK_v6_Android.tar.gz"
  "https://downloads.ndi.tv/SDK/NDI_SDK_Android/Install_NDI_SDK_v5_Android.tar.gz"
)

ARCHIVE="$WORK/sdk-download"
got=""
for src in "${CANDIDATES[@]}"; do
  [ -z "$src" ] && continue
  if [ -f "$src" ]; then cp "$src" "$ARCHIVE"; got="$src"; break; fi
  echo "Trying $src"
  if curl -fsSL --retry 3 -o "$ARCHIVE" "$src"; then got="$src"; break; fi
done
[ -n "$got" ] || { echo "ERROR: could not download the NDI SDK for Android. Pass a URL or a local file." >&2; exit 1; }
echo "Got NDI SDK from $got"

mkdir -p "$WORK/x"
cd "$WORK/x"
case "$(file -b "$ARCHIVE")" in
  *gzip*|*tar*) tar -xf "$ARCHIVE" ;;
  *Zip*|*zip*) unzip -q "$ARCHIVE" ;;
  *) cp "$ARCHIVE" ./installer.sh ;;
esac

# The SDK usually comes as a self-extracting installer script; accept its licence prompt.
for sh in $(find . -maxdepth 2 -name '*.sh' -type f); do
  echo "Running installer $sh (accepting the NDI SDK license)"
  chmod +x "$sh"
  (PAGER=cat yes y | bash "$sh" >/dev/null) || true
done

HEADER="$(find . -name 'Processing.NDI.Lib.h' | head -n1)"
[ -n "$HEADER" ] || { echo "ERROR: Processing.NDI.Lib.h not found in the SDK" >&2; find . | head -50 >&2; exit 1; }
rm -rf "$APP/ndi-sdk"
mkdir -p "$APP/ndi-sdk/include"
cp "$(dirname "$HEADER")"/*.h "$APP/ndi-sdk/include/"
find . -iname '*licen*' -type f -exec cp {} "$APP/ndi-sdk/" \; 2>/dev/null || true

found=0
for abi in arm64-v8a armeabi-v7a; do
  lib="$(find . -path "*${abi}*" -name 'libndi*.so*' | sort | head -n1)"
  if [ -n "$lib" ]; then
    mkdir -p "$APP/src/main/jniLibs/$abi"
    cp -L "$lib" "$APP/src/main/jniLibs/$abi/libndi.so"
    echo "  $abi: $lib"
    found=$((found+1))
  else
    echo "  $abi: not in this SDK"
  fi
done
[ "$found" -gt 0 ] || { echo "ERROR: no Android libndi.so found" >&2; find . -name '*.so*' >&2; exit 1; }
echo "NDI SDK ready."
