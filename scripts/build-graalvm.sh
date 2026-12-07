#!/usr/bin/env bash
# Builds GraalVM with Web Image (the WebAssembly backend of Native Image) from the pinned open-source sources.
# Prints the GraalVM home on stdout. The finished GraalVM home is copied to $FLUXNOVA_WASM_CACHE/graalvm-webimage-<commit>-
# <platform> (about 1 GB): later runs, and CI with a cache, use it directly and skip mx entirely. Set
# KEEP_GRAAL_BUILD=1 to keep the intermediate mx output (about 5 GB) for incremental rebuilds of GraalVM.
#
# Inputs (versions.env): oracle/graal at GRAAL_TAG/GRAAL_COMMIT, mx MX_VERSION, labsjdk CE chosen by the tag,
# Binaryen BINARYEN_VERSION. No prebuilt GraalVM distribution is downloaded.
source "$(dirname "$0")/lib.sh"

GRAAL_DIR="$CACHE/graal-$GRAAL_COMMIT"
MX_DIR="$CACHE/mx-$MX_VERSION"
JDKS="$CACHE/jdks"
OUT="$CACHE/graal-out-$GRAAL_COMMIT"
MARKER="$OUT/.built"

binaryen_home() {
  local dir="$CACHE/binaryen-$BINARYEN_VERSION-$PLATFORM"
  if [[ ! -x "$dir/bin/wasm-as" ]]; then
    local name sha
    case "$PLATFORM" in
      linux-x64) name="binaryen-$BINARYEN_VERSION-x86_64-linux.tar.gz"; sha=$BINARYEN_LINUX_X64_SHA256 ;;
      macos-arm64) name="binaryen-$BINARYEN_VERSION-arm64-macos.tar.gz"; sha=$BINARYEN_MACOS_ARM64_SHA256 ;;
    esac
    local file; file=$(fetch "https://github.com/WebAssembly/binaryen/releases/download/$BINARYEN_VERSION/$name" "$name" "$sha")
    mkdir -p "$dir.tmp" && tar -xzf "$file" -C "$dir.tmp" --strip-components 1 && rm -rf "$dir" && mv "$dir.tmp" "$dir"
    # unsigned macOS binaries may carry the quarantine attribute when copied around
    command -v xattr >/dev/null 2>&1 && xattr -dr com.apple.quarantine "$dir" 2>/dev/null || true
  fi
  echo "$dir"
}

BINARYEN=$(binaryen_home)
export PATH="$BINARYEN/bin:$PATH"

FINAL="$CACHE/graalvm-webimage-$GRAAL_COMMIT-$PLATFORM"
if [[ -x "$FINAL/bin/native-image" ]]; then
  echo "$FINAL"
  exit 0
fi

if [[ ! -f "$MX_DIR/mx" ]]; then
  file=$(fetch "$MX_SOURCE_URL" "mx-$MX_VERSION.tar.gz" "$MX_SOURCE_SHA256")
  rm -rf "$MX_DIR.tmp" && mkdir -p "$MX_DIR.tmp" && tar -xzf "$file" -C "$MX_DIR.tmp" --strip-components 1 && mv "$MX_DIR.tmp" "$MX_DIR"
fi
if [[ ! -d "$GRAAL_DIR/web-image" ]]; then
  file=$(fetch "$GRAAL_SOURCE_URL" "graal-$GRAAL_TAG.tar.gz" "$GRAAL_SOURCE_SHA256")
  log "extracting oracle/graal $GRAAL_TAG"
  rm -rf "$GRAAL_DIR.tmp" && mkdir -p "$GRAAL_DIR.tmp" && tar -xzf "$file" -C "$GRAAL_DIR.tmp" --strip-components 1 && mv "$GRAAL_DIR.tmp" "$GRAAL_DIR"
fi

export PATH="$MX_DIR:$PATH"
export MX_CACHE_DIR="$CACHE/mx-cache"
export MX_ALT_OUTPUT_ROOT="$OUT"
export MX_PYTHON="${MX_PYTHON:-python3}"

if [[ ! -d "$JDKS/labsjdk" ]]; then
  log "fetching $LABSJDK_ID (labsjdk CE, selected by the GraalVM tag)"
  (cd "$GRAAL_DIR/web-image" && mx fetch-jdk "$LABSJDK_ID" --to "$JDKS" --alias labsjdk >&2)
fi
if [[ -d "$JDKS/labsjdk/Contents/Home" ]]; then export JAVA_HOME="$JDKS/labsjdk/Contents/Home"; else export JAVA_HOME="$JDKS/labsjdk"; fi

if [[ ! -f "$MARKER" ]]; then
  log "building GraalVM + Web Image from source (first time only)"
  (cd "$GRAAL_DIR/web-image" && mx build >&2)
  touch "$MARKER"
fi

GRAALVM_HOME=$(cd "$GRAAL_DIR/web-image" && mx graalvm-home 2>/dev/null | tail -1)
[[ -x "$GRAALVM_HOME/bin/native-image" ]] || die "native-image not found in $GRAALVM_HOME"
rm -rf "$FINAL.tmp" && cp -R "$GRAALVM_HOME" "$FINAL.tmp" && mv "$FINAL.tmp" "$FINAL"
if [[ "${KEEP_GRAAL_BUILD:-0}" != 1 ]]; then
  rm -rf "$OUT" "$GRAAL_DIR" "$MX_CACHE_DIR"
fi
echo "$FINAL"
