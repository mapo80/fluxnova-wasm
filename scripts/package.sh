#!/usr/bin/env bash
# Assembles dist/ (the npm package) from the native-image output directory.
# Usage: scripts/package.sh <directory containing fluxnova-engine.js and fluxnova-engine.js.wasm>
source "$(dirname "$0")/lib.sh"

SRC=${1:?usage: package.sh <native-image output directory>}
DIST="$ROOT/dist"
rm -rf "$DIST" && mkdir -p "$DIST/licenses"

python3 "$ROOT/scripts/patch_wrapper.py" "$SRC/fluxnova-engine.js" "$DIST/fluxnova-engine.js"
cp "$SRC/fluxnova-engine.js.wasm" "$DIST/fluxnova-engine.wasm"
cp "$ROOT"/js/src/*.js "$DIST/"
cp "$ROOT/js/index.d.ts" "$DIST/index.d.ts"
sed "s/\"version\": \"[^\"]*\"/\"version\": \"$PROJECT_VERSION\"/" "$ROOT/js/package.json" >"$DIST/package.json"
cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$ROOT/THIRD-PARTY-NOTICES.md" "$DIST/"
cp "$ROOT"/licenses/* "$DIST/licenses/"
# third-party notices of the JDK modules compiled into the image (from the JDK that built it)
if [[ -n "${JAVA_HOME:-}" && -d "$JAVA_HOME/legal" ]]; then
  for module in java.base java.xml java.sql java.naming java.logging java.management java.scripting java.desktop java.compiler java.transaction.xa; do
    [[ -d "$JAVA_HOME/legal/$module" ]] || continue
    mkdir -p "$DIST/licenses/jdk/$module"
    for f in "$JAVA_HOME/legal/$module"/*; do cp -L "$f" "$DIST/licenses/jdk/$module/" 2>/dev/null || true; done
  done
fi
cp "$ROOT/js/README.md" "$DIST/README.md"
node "$ROOT/scripts/compress.mjs" "$DIST/fluxnova-engine.wasm" "$DIST/fluxnova-engine.js"
(cd "$DIST" && for f in fluxnova-engine.wasm fluxnova-engine.js; do printf '%s  %s\n' "$(sha256_of "$f")" "$f"; done >SHA256SUMS)
log "dist/: $(du -sh "$DIST" | cut -f1)"
ls -l "$DIST"/fluxnova-engine.* >&2
