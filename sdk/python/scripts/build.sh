#!/usr/bin/env bash
# Builds the wheel of the Python SDK with the engine module inside.
#
#   sdk/python/scripts/build.sh [MODULE_DIR]
#
# MODULE_DIR is a dist/ folder of the build (default: <repository>/dist) or an unpacked release archive; it must contain
# fluxnova-engine.wasm, fluxnova-engine.js, SHA256SUMS and package.json. The checksums are verified before anything is
# copied.
#
# Nothing is written under sdk/: the package is assembled in <build>/sdk-python/ (<build> is $FLUXNOVA_WASM_BUILD, or
# <repository>/build like the rest of the project), which git ignores and the repository hygiene check skips.
# Output: <build>/sdk-python/dist/fluxnova_wasm-<version>-py3-none-any.whl
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
MODULE_DIR="$(cd "${1:-$ROOT/dist}" && pwd)"
PYTHON="${PYTHON:-python3}"
OUT="${FLUXNOVA_WASM_BUILD:-$ROOT/build}/sdk-python"

for f in fluxnova-engine.wasm fluxnova-engine.js SHA256SUMS; do
  [[ -f "$MODULE_DIR/$f" ]] || { echo "build.sh: $MODULE_DIR/$f is missing (run scripts/build.sh first or pass a release directory)" >&2; exit 1; }
done
(cd "$MODULE_DIR" && grep -E ' (fluxnova-engine\.wasm|fluxnova-engine\.js)$' SHA256SUMS | "$PYTHON" -c '
import hashlib, sys
for line in sys.stdin:
    digest, name = line.split()
    actual = hashlib.sha256(open(name, "rb").read()).hexdigest()
    if actual != digest:
        sys.exit(f"build.sh: checksum mismatch for {name}")
')

# A clean copy of the package sources (no caches, no previous build output).
rm -rf "$OUT"
mkdir -p "$OUT"
cp "$HERE/pyproject.toml" "$HERE/README.md" "$OUT/"
(cd "$HERE" && find src -type d -name '__pycache__' -prune -o -type f -print) | while read -r f; do
  mkdir -p "$OUT/$(dirname "$f")" && cp "$HERE/$f" "$OUT/$f"
done
ASSETS="$OUT/src/fluxnova_wasm/_assets"
DATA="$OUT/src/fluxnova_wasm/_conformance_data"
mkdir -p "$ASSETS" "$DATA"

# The module is stored gzip-compressed (about 14 MB instead of 45 MB once installed); SHA256SUMS keeps the checksum of
# the uncompressed module, which the SDK verifies while decompressing it.
"$PYTHON" -c 'import gzip, sys; open(sys.argv[2], "wb").write(gzip.compress(open(sys.argv[1], "rb").read(), compresslevel=9, mtime=0))' \
  "$MODULE_DIR/fluxnova-engine.wasm" "$ASSETS/fluxnova-engine.wasm.gz"
cp "$MODULE_DIR/fluxnova-engine.js" "$ASSETS/"
grep -E ' (fluxnova-engine\.wasm|fluxnova-engine\.js)$' "$MODULE_DIR/SHA256SUMS" > "$ASSETS/SHA256SUMS"
VERSION="$("$PYTHON" -c 'import json,sys; print(json.load(open(sys.argv[1])).get("version",""))' "$MODULE_DIR/package.json" 2>/dev/null || true)"
printf '{"version": "%s"}\n' "${VERSION:-unknown}" > "$ASSETS/module.json"
cp -R "$ROOT/sdk/spec/conformance/." "$DATA/"
cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$ROOT/THIRD-PARTY-NOTICES.md" "$OUT/"
cp -R "$ROOT/licenses" "$OUT/licenses"

"$PYTHON" -m pip wheel --no-deps --no-build-isolation --wheel-dir "$OUT/dist" "$OUT" >/dev/null 2>&1 \
  || "$PYTHON" -m pip wheel --no-deps --wheel-dir "$OUT/dist" "$OUT"
ls -l "$OUT"/dist/*.whl
echo "module ${VERSION:-unknown}: $(cut -d' ' -f1 "$ASSETS/SHA256SUMS" | head -1)"
