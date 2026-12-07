#!/usr/bin/env bash
# Repository hygiene check (runs in CI). Fails when a tracked file:
#   - contains something that looks like a credential (API keys, tokens, private keys);
#   - contains an absolute path of a personal home or mounted volume;
#   - is larger than 1 MB.
# Files ignored by git (build output, caches, node_modules) are not checked.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if git rev-parse --is-inside-work-tree >/dev/null 2>&1 && [[ "$(git rev-parse --show-toplevel)" == "$ROOT" ]]; then
  list_files() { git ls-files --cached --others --exclude-standard; }
else
  list_files() {
    find . -type f -not -path './.git/*' -not -path '*/node_modules/*' -not -path './dist/*' \
      -not -path './build/*' -not -path './.cache/*' -not -path '*/__pycache__/*' | sed 's|^\./||' | sort
  }
fi
FILES=()
while IFS= read -r line; do FILES+=("$line"); done < <(list_files)

fail=0
report() { echo "check-repo: $1"; fail=1; }

SELF="scripts/check-repo.sh"
KEYS='(sk-[A-Za-z0-9_-]{20,}|ghp_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{20,}|gho_[A-Za-z0-9]{30,}|AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{35}|xox[abprs]-[A-Za-z0-9-]{10,}|-----BEGIN [A-Z ]*PRIVATE KEY-----)'
HOMES='(/Users/[A-Za-z0-9._-]+|/home/[a-z][a-z0-9._-]*/|/Volumes/[A-Za-z0-9]|[A-Z]:\\Users\\)'

for f in "${FILES[@]}"; do
  [[ -f "$f" ]] || continue
  size=$(wc -c <"$f")
  if (( size > 1048576 )); then report "$f is larger than 1 MB ($size bytes)"; fi
  case "$f" in *.png|*.jpg|*.ico|*.woff*|*.gz|*.br|*.wasm|*.jar) continue ;; esac
  [[ "$f" == "$SELF" ]] && continue
  if grep -nE "$KEYS" "$f" >/dev/null 2>&1; then report "$f contains something that looks like a credential: $(grep -noE "$KEYS" "$f" | head -1)"; fi
  if grep -nE "$HOMES" "$f" >/dev/null 2>&1; then report "$f contains an absolute personal path: $(grep -noE "$HOMES" "$f" | head -1)"; fi
done

if (( fail )); then
  echo "check-repo: FAILED"
  exit 1
fi
echo "check-repo: ${#FILES[@]} files checked, OK"
