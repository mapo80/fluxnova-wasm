#!/usr/bin/env bash
# Creates a clean virtual environment, installs the wheel and runs the tests and the conformance scenarios, with no
# java and no node on the PATH (the check fails if either is found).
#
#   sdk/python/scripts/test.sh [PYTHON] [WHEEL]
#
# PYTHON defaults to python3; WHEEL defaults to the newest <build>/sdk-python/dist/*.whl written by build.sh.
# FLUXNOVA_TEST_DIR chooses where the environment is created (default: a temporary directory). Nothing is written
# under sdk/ (no bytecode caches, no pytest cache).
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
PYTHON="$(command -v "${1:-python3}")"
WHEEL="${2:-$(ls -t "${FLUXNOVA_WASM_BUILD:-$ROOT/build}"/sdk-python/dist/*.whl 2>/dev/null | head -1)}"
[[ -f "$WHEEL" ]] || { echo "test.sh: no wheel; run sdk/python/scripts/build.sh first" >&2; exit 1; }
export PYTHONDONTWRITEBYTECODE=1
WORK="${FLUXNOVA_TEST_DIR:-$(mktemp -d)}"
mkdir -p "$WORK"
VENV="$WORK/venv-$("$PYTHON" -c 'import sys; print("%d.%d" % sys.version_info[:2])')"

rm -rf "$VENV"
"$PYTHON" -m venv "$VENV"
# A PATH with only the virtual environment and a few system tools: no JVM, no Node.js. (A whole system directory
# is not enough: on macOS /usr/bin/java is a launcher that finds any installed JDK.)
SYSBIN="$WORK/sysbin"
rm -rf "$SYSBIN" && mkdir -p "$SYSBIN"
for tool in sh bash env ps uname cat ls rm mkdir mktemp; do
  src="$(command -v "$tool" 2>/dev/null || true)"
  [[ -n "$src" ]] && ln -s "$src" "$SYSBIN/$tool"
done
export PATH="$VENV/bin:$SYSBIN"
for tool in java node; do
  if command -v "$tool" >/dev/null 2>&1; then echo "test.sh: '$tool' is on the PATH ($(command -v "$tool")); remove it" >&2; exit 1; fi
done
echo "PATH without java and node: ok"

python -m pip install --quiet --upgrade pip
python -m pip install --quiet "$WHEEL" "pytest>=8,<10"
python -c 'import sys, fluxnova_wasm; print("python", sys.version.split()[0], "fluxnova-wasm", fluxnova_wasm.__version__)'
fluxnova version
(cd "$WORK" && python -m pytest -q -p no:cacheprovider "$HERE/tests")
fluxnova conformance
