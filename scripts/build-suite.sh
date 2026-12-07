#!/usr/bin/env bash
# Runs the Fluxnova engine test suite on the JVM and inside WebAssembly, and writes the comparison.
#
#   scripts/build-suite.sh            JVM run, metadata tracing, WebAssembly image, WebAssembly run, report
#   scripts/build-suite.sh --list     regenerate suite/src/main/resources/suite-classes.txt from the test jar
#
# The test classes come unmodified from the published fluxnova-engine-<version>-tests.jar (deps.lock, section
# "suite"). They are compiled ahead of time into a WebAssembly image together with the engine and the small runner in
# suite/ (no JUnit Platform launcher). Reflection metadata for the image is recorded with the tracing agent of
# GraalVM Community while the same classes run on the JVM. Results: build/suite/{jvm,wasm}.jsonl, docs/suite-results.md.
source "$(dirname "$0")/lib.sh"

SUITE="$BUILD/suite"
LIB="$SUITE/lib"
mkdir -p "$SUITE"
rm -rf "$LIB" && mkdir -p "$LIB"
fetch_section engine "$LIB"
fetch_section suite "$LIB"
python3 "$ROOT/scripts/prepare_h2.py" "$LIB/h2-2.3.232.jar" "$LIB/h2-2.3.232-wasm.jar" && rm "$LIB/h2-2.3.232.jar"
CP=$(classpath_of "$LIB")

if [[ "${1:-}" == "--list" ]]; then
  {
    sed -n '1,3p' "$ROOT/suite/src/main/resources/suite-classes.txt"
    unzip -Z1 "$LIB/fluxnova-engine-3.1.1-tests.jar" | grep -E '^org/finos/fluxnova/bpm/engine/test/bpmn/.*Test\.class$' \
      | grep -v '\$' | sed 's|\.class$||; s|/|.|g' | sort
  } >"$SUITE/classes.txt" && mv "$SUITE/classes.txt" "$ROOT/suite/src/main/resources/suite-classes.txt"
  log "suite-classes.txt regenerated"
  exit 0
fi

GRAALVM_HOME=$("$ROOT/scripts/build-graalvm.sh")
BINARYEN_DIR=$(ls -d "$CACHE"/binaryen-"$BINARYEN_VERSION"-"$PLATFORM")
export PATH="$BINARYEN_DIR/bin:$GRAALVM_HOME/bin:$PATH"
export JAVA_HOME="$GRAALVM_HOME"

# 1. runner classes (+ the class list as a resource)
CLASSES="$SUITE/classes"
rm -rf "$CLASSES" && mkdir -p "$CLASSES"
javac -encoding UTF-8 --release 21 -nowarn -cp "$CP" -d "$CLASSES" $(find "$ROOT/suite/src/main/java" -name '*.java')
cp "$ROOT/suite/src/main/resources/suite-classes.txt" "$CLASSES/"
rm -rf "$SUITE/substitutions" && mkdir -p "$SUITE/substitutions"
javac -encoding UTF-8 --add-modules org.graalvm.nativeimage -cp "$CP" -d "$SUITE/substitutions" \
  $(find "$ROOT/host/src/substitutions/java" "$ROOT/suite/src/substitutions/java" -name '*.java')

# 2. JVM reference run
if [[ ! -s "$SUITE/jvm.jsonl" || "${RERUN_JVM:-0}" == 1 ]]; then
  log "Fluxnova suite on the JVM"
  java -cp "$CLASSES:$CP" io.github.mapo80.fluxnovawasm.suite.SuiteRunner >"$SUITE/jvm.jsonl" 2>"$SUITE/jvm.stderr" || true
fi
tail -1 "$SUITE/jvm.jsonl" >&2

# 3. metadata: the same run under the tracing agent of GraalVM Community
case "$PLATFORM" in
  linux-x64) asset="graalvm-community-jdk-25i6-${GRAALVM_CE_VERSION}_linux-x64_bin.tar.gz"; sha=$GRAALVM_CE_LINUX_X64_SHA256 ;;
  macos-arm64) asset="graalvm-community-jdk-25i6-${GRAALVM_CE_VERSION}_macos-aarch64_bin.tar.gz"; sha=$GRAALVM_CE_MACOS_ARM64_SHA256 ;;
esac
CE="$CACHE/graalvm-ce-$GRAALVM_CE_VERSION"
if [[ ! -d "$CE" ]]; then
  file=$(fetch "https://github.com/graalvm/graalvm-ce-builds/releases/download/$GRAALVM_CE_TAG/$asset" "$asset" "$sha")
  mkdir -p "$CE.tmp" && tar -xzf "$file" -C "$CE.tmp" --strip-components 1 && mv "$CE.tmp" "$CE"
fi
CE_HOME="$CE"; [[ -d "$CE/Contents/Home" ]] && CE_HOME="$CE/Contents/Home"
META="$SUITE/metadata"
if [[ ! -f "$META/reachability-metadata.json" || "${RETRACE:-0}" == 1 ]]; then
  log "recording suite metadata (tracing agent)"
  rm -rf "$META.rec" && mkdir -p "$META.rec"
  "$CE_HOME/bin/java" -agentlib:native-image-agent=config-output-dir="$META.rec" -cp "$CLASSES:$CP" \
    io.github.mapo80.fluxnovawasm.suite.SuiteRunner >/dev/null 2>&1 || true
  mkdir -p "$META"
  # the suite image carries the engine's own metadata too (additions and reflection families), as the shipped module does
  python3 "$ROOT/scripts/merge_metadata.py" "$META.rec/reachability-metadata.json" "$ROOT/native/suite-additions.json" \
    "$ROOT/native/engine-additions.json" "$ROOT/native/engine-reflection-families.json" "$META/reachability-metadata.json"
fi

# 4. WebAssembly image of runner + test classes + engine
OUT="$SUITE/wasm"
rm -rf "$OUT" && mkdir -p "$OUT"
log "native-image --tool:svm-wasm (test suite image, several minutes)"
(cd "$OUT" && native-image --tool:svm-wasm -H:+UnlockExperimentalVMOptions -H:-LocalizationSubstituteLoadLookup -H:+DebugNames \
  -H:ConfigurationFileDirectories="$META" -H:IncludeResources='suite-classes\.txt' \
  -cp "$SUITE/substitutions:$CLASSES:$CP" io.github.mapo80.fluxnovawasm.suite.SuiteRunner -o fluxnova-suite \
  >"$OUT/native-image.log" 2>&1) || { tail -30 "$OUT/native-image.log" >&2; die "suite image failed"; }
rm -f "$OUT"/*.wat

# 5. WebAssembly run in Node
log "Fluxnova suite inside WebAssembly (Node)"
node --stack-trace-limit=50 "$OUT/fluxnova-suite.js" >"$SUITE/wasm.jsonl" 2>"$SUITE/wasm.stderr" || true
tail -1 "$SUITE/wasm.jsonl" >&2

# 6. report
python3 "$ROOT/scripts/suite_report.py" "$SUITE/jvm.jsonl" "$SUITE/wasm.jsonl" "$ROOT/docs/suite-results.md" "$ROOT/docs/img/suite-results.svg"
