#!/usr/bin/env bash
# Fails unless an APK holds everything the app needs to answer, byte for byte as
# in this repository. An APK without the model still installs and still answers,
# only worse, so nothing else would notice.
set -euo pipefail
apk=$1
root=$(cd "$(dirname "$0")/.." && pwd)
main=$root/android-app/app/src/main
check() { # path inside the APK, file it must equal
  local got want
  got=$(unzip -p "$apk" "$1" 2>/dev/null | sha256sum | cut -d' ' -f1) || got=missing
  [ -s "$2" ] || { echo "::error::$2 is not in this checkout, so there is nothing to compare with"; exit 1; }
  want=$(sha256sum "$2" | cut -d' ' -f1)
  [ "$got" = "$want" ] || { echo "::error::$1 is missing or differs"; exit 1; }
  echo "ok  $1  $got"
}
for f in brain.db packs/jalvetra.db minilm/model.onnx minilm/vocab.txt; do
  check "assets/$f" "$main/assets/$f"
done
for f in packs/index.json packs/college/pack.json packs/jalvetra/pack.json; do
  check "$f" "$main/resources/$f"
done
unzip -l "$apk" lib/arm64-v8a/libonnxruntime.so > /dev/null || { echo "::error::no arm64 ONNX Runtime"; exit 1; }
echo "ok  size $(stat -c %s "$apk") bytes"
