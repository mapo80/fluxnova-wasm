#!/usr/bin/env bash
# Shared helpers for the build scripts. Source it; do not run it.
#
# Environment:
#   FLUXNOVA_WASM_CACHE  download and toolchain cache (default: <repo>/.cache). Safe to share between checkouts.
#   FLUXNOVA_WASM_BUILD  build output (default: <repo>/build).
#   JOBS                 parallelism hint for the GraalVM build (default: number of CPUs).

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CACHE="${FLUXNOVA_WASM_CACHE:-$ROOT/.cache}"
BUILD="${FLUXNOVA_WASM_BUILD:-$ROOT/build}"
DOWNLOADS="$CACHE/downloads"
mkdir -p "$CACHE" "$BUILD" "$DOWNLOADS"

# shellcheck source=../versions.env
source "$ROOT/versions.env"

log() { printf '\033[1;34m[fluxnova-wasm]\033[0m %s\n' "$*" >&2; }
die() { printf '\033[1;31m[fluxnova-wasm] error:\033[0m %s\n' "$*" >&2; exit 1; }

case "$(uname -s)-$(uname -m)" in
  Linux-x86_64) PLATFORM=linux-x64 ;;
  Darwin-arm64) PLATFORM=macos-arm64 ;;
  *) die "unsupported platform $(uname -s)-$(uname -m) (supported: Linux x86_64, macOS arm64)" ;;
esac

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# fetch <url> <file name in the download cache> <expected sha256>
fetch() {
  local url=$1 name=$2 sha=$3 file="$DOWNLOADS/$2"
  if [[ -f "$file" && "$(sha256_of "$file")" == "$sha" ]]; then
    echo "$file"; return
  fi
  log "downloading $name"
  curl -fsSL --retry 3 --retry-delay 2 -o "$file.part" "$url" || die "download failed: $url"
  local got; got=$(sha256_of "$file.part")
  [[ "$got" == "$sha" ]] || { rm -f "$file.part"; die "checksum mismatch for $name: expected $sha, got $got"; }
  mv "$file.part" "$file"
  echo "$file"
}

# maven_url <group:artifact:version[:classifier]>
maven_url() {
  local g a v c path
  IFS=: read -r g a v c <<<"$1"
  path="${g//.//}/$a/$v/$a-$v${c:+-$c}.jar"
  echo "https://repo1.maven.org/maven2/$path"
}

maven_file() {
  local g a v c
  IFS=: read -r g a v c <<<"$1"
  echo "$a-$v${c:+-$c}.jar"
}

# fetch_section <section of deps.lock> <destination directory>: downloads and verifies every jar of the section.
fetch_section() {
  local section=$1 dest=$2 current="" line coord sha
  mkdir -p "$dest"
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%%#*}"; [[ -z "${line// }" ]] && continue
    if [[ "$line" =~ ^\[(.*)\]$ ]]; then current="${BASH_REMATCH[1]}"; continue; fi
    [[ "$current" == "$section" ]] || continue
    read -r coord sha <<<"$line"
    local file; file=$(fetch "$(maven_url "$coord")" "$(maven_file "$coord")" "$sha")
    cp "$file" "$dest/"
  done <"$ROOT/deps.lock"
}

classpath_of() { find "$1" -name '*.jar' | sort | tr '\n' ':' | sed 's/:$//'; }
