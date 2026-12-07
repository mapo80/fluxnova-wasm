#!/usr/bin/env bash
# Builds the Fluxnova engine as a WebAssembly module and assembles the npm package in dist/.
#
#   scripts/build.sh            full build (GraalVM from source on first run, then cached)
#   scripts/build.sh --debug    keep function names in the wasm (readable stack traces, larger file)
#
# Steps: GraalVM + Web Image from source -> Maven jars (verified) -> reduced H2 -> host classes -> native-image
# with the WebAssembly backend -> wrapper post-processing -> dist/ (JS API, wasm, types, licenses, checksums).
source "$(dirname "$0")/lib.sh"

DEBUG=0
WASM_OPT_LEVEL="${WASM_OPT_LEVEL:--O1}"   # measured: -O1 is smaller and faster; -O2 and above break the module (docs/performance.md)
for arg in "$@"; do
  case "$arg" in
    --debug) DEBUG=1 ;;
    *) die "unknown option $arg" ;;
  esac
done

start=$(date +%s)
GRAALVM_HOME=$("$ROOT/scripts/build-graalvm.sh")
export JAVA_HOME="$GRAALVM_HOME"
BINARYEN_DIR=$(ls -d "$CACHE"/binaryen-"$BINARYEN_VERSION"-"$PLATFORM")
export PATH="$BINARYEN_DIR/bin:$GRAALVM_HOME/bin:$PATH"
log "GraalVM: $("$GRAALVM_HOME/bin/java" -version 2>&1 | tail -1)"

# 1. jars
LIB="$BUILD/lib"
rm -rf "$LIB" && mkdir -p "$LIB"
fetch_section engine "$LIB"
python3 "$ROOT/scripts/prepare_h2.py" "$LIB/h2-2.3.232.jar" "$LIB/h2-2.3.232-wasm.jar"
rm "$LIB/h2-2.3.232.jar"

# 2. host classes
CLASSES="$BUILD/classes"
rm -rf "$CLASSES" && mkdir -p "$CLASSES/main" "$CLASSES/web" "$CLASSES/substitutions"
CP=$(classpath_of "$LIB")
javac -encoding UTF-8 --release 21 -cp "$CP" -d "$CLASSES/main" $(find "$ROOT/host/src/main/java" -name '*.java')
javac -encoding UTF-8 --add-modules org.graalvm.webimage.api -cp "$CP:$CLASSES/main" -d "$CLASSES/web" $(find "$ROOT/host/src/web/java" -name '*.java')
javac -encoding UTF-8 --add-modules org.graalvm.nativeimage -d "$CLASSES/substitutions" $(find "$ROOT/host/src/substitutions/java" -name '*.java')
(cd "$CLASSES/main" && jar cf "$BUILD/fluxnova-wasm-host.jar" .)
(cd "$CLASSES/web" && jar cf "$BUILD/fluxnova-wasm-web.jar" .)
(cd "$CLASSES/substitutions" && jar cf "$BUILD/fluxnova-wasm-substitutions.jar" .)

# the reachability metadata must declare every reflection family of these jars (stale metadata fails here)
log "checking the reflection families against native/engine"
if ! java -cp "$CLASSES/main:$CP" io.github.mapo80.fluxnovawasm.Cli reflection-check "$ROOT/native/engine/reachability-metadata.json" \
    >/dev/null 2>"$BUILD/reflection-check.log"; then
  grep -v '^SLF4J' "$BUILD/reflection-check.log" | tail -20 >&2
  die "native/engine/reachability-metadata.json misses reflection families: run scripts/collect-metadata.sh"
fi

# 3. native image, WebAssembly backend
OUT="$BUILD/wasm"
rm -rf "$OUT" && mkdir -p "$OUT"
NAMES=-H:-DebugNames
[[ $DEBUG == 1 ]] && NAMES=-H:+DebugNames
log "native-image --tool:svm-wasm (this takes about a minute)"
(cd "$OUT" && native-image --tool:svm-wasm \
  -H:+UnlockExperimentalVMOptions \
  -H:-LocalizationSubstituteLoadLookup \
  "$NAMES" \
  $(cat "$ROOT/native/build-time-init.args" | grep -v '^#' | tr '\n' ' ') \
  -H:ConfigurationFileDirectories="$ROOT/native/engine" \
  -cp "$BUILD/fluxnova-wasm-substitutions.jar:$BUILD/fluxnova-wasm-web.jar:$BUILD/fluxnova-wasm-host.jar:$CP" \
  io.github.mapo80.fluxnovawasm.web.WasmEntry -o fluxnova-engine >"$OUT/native-image.log" 2>&1) \
  || { tail -40 "$OUT/native-image.log" >&2; die "native-image failed (full log: $OUT/native-image.log)"; }
rm -f "$OUT"/*.wat

if [[ -n "$WASM_OPT_LEVEL" && "$WASM_OPT_LEVEL" != none ]]; then
  log "wasm-opt $WASM_OPT_LEVEL"
  wasm-opt "$WASM_OPT_LEVEL" --enable-exception-handling --enable-nontrapping-float-to-int --enable-bulk-memory \
    --enable-reference-types --enable-gc "$OUT/fluxnova-engine.js.wasm" -o "$OUT/fluxnova-engine.js.wasm.opt"
  mv "$OUT/fluxnova-engine.js.wasm.opt" "$OUT/fluxnova-engine.js.wasm"
fi

# 4. package
"$ROOT/scripts/package.sh" "$OUT"
log "done in $(( $(date +%s) - start )) s: $ROOT/dist"
