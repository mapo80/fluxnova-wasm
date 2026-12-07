#!/usr/bin/env bash
# Packs dist/ into release/fluxnova-wasm-<version>.tar.gz and .zip, with SHA-256 checksums and release notes.
source "$(dirname "$0")/lib.sh"
[[ -f "$ROOT/dist/fluxnova-engine.wasm" ]] || die "dist/ is missing: run scripts/build.sh"
OUT="$ROOT/release"
NAME="fluxnova-wasm-$PROJECT_VERSION"
rm -rf "$OUT" && mkdir -p "$OUT/$NAME"
cp -R "$ROOT"/dist/. "$OUT/$NAME/"
(cd "$OUT" && tar -czf "$NAME.tar.gz" "$NAME" && python3 - "$NAME" <<'PY'
import os, sys, zipfile
name = sys.argv[1]
with zipfile.ZipFile(f"{name}.zip", "w", zipfile.ZIP_DEFLATED) as z:
    for base, _, files in os.walk(name):
        for f in sorted(files):
            z.write(os.path.join(base, f))
PY
)
rm -rf "${OUT:?}/$NAME"
(cd "$OUT" && for f in "$NAME.tar.gz" "$NAME.zip"; do printf '%s  %s\n' "$(sha256_of "$f")" "$f"; done >SHA256SUMS)
{
  echo "fluxnova-wasm $PROJECT_VERSION"
  echo
  sed -n "/^## \[$PROJECT_VERSION\]/,/^## \[/p" "$ROOT/CHANGELOG.md" | sed '$d'
  echo
  echo "Checksums (SHA-256):"
  echo
  echo '```'
  cat "$OUT/SHA256SUMS"
  echo '```'
} >"$OUT/RELEASE-NOTES.md"
ls -l "$OUT" >&2
