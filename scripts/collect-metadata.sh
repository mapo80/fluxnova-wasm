#!/usr/bin/env bash
# Maintainer tool: re-records the reachability metadata (reflection, resources, proxies) in native/engine/.
#
# It runs the host on a JVM under the Native Image tracing agent of GraalVM Community (open source, pinned in
# versions.env) while the self test, the benchmark and the integration scenarios exercise the bridge, then merges it with
# native/engine-additions.json and the reflection families. Run it after changing the host code or bumping Fluxnova; commit the result.
source "$(dirname "$0")/lib.sh"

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

LIB="$BUILD/metadata-lib"
rm -rf "$LIB" && mkdir -p "$LIB"
fetch_section engine "$LIB"
python3 "$ROOT/scripts/prepare_h2.py" "$LIB/h2-2.3.232.jar" "$LIB/h2-2.3.232-wasm.jar" && rm "$LIB/h2-2.3.232.jar"
CP=$(classpath_of "$LIB")
CLASSES="$BUILD/metadata-classes"
rm -rf "$CLASSES" && mkdir -p "$CLASSES"
"$CE_HOME/bin/javac" -encoding UTF-8 --release 21 -cp "$CP" -d "$CLASSES" $(find "$ROOT/host/src/main/java" -name '*.java')

RECORD="$BUILD/metadata-recorded"
rm -rf "$RECORD" && mkdir -p "$RECORD"
for args in "selftest" "bench 3" "profile" "profile bpmn-only"; do
  log "tracing: $args"
  # shellcheck disable=SC2086
  "$CE_HOME/bin/java" -agentlib:native-image-agent=config-merge-dir="$RECORD" -cp "$CLASSES:$CP" io.github.mapo80.fluxnovawasm.Cli $args >/dev/null
done
# the integration scenarios, on the JVM, under the agent (needs dist/ from a previous build for the JS API)
if [[ -f "$ROOT/dist/index.js" ]] && command -v node >/dev/null 2>&1; then
  log "tracing: integration scenarios"
  FLUXNOVA_WASM_JVM_CLASSPATH="$CLASSES:$CP" FLUXNOVA_WASM_JVM_ARGS="-agentlib:native-image-agent=config-merge-dir=$RECORD" \
    JAVA="$CE_HOME/bin/java" node "$ROOT/tests/integration/record-jvm.mjs"
else
  log "warning: dist/ or node missing, the integration scenarios are not traced"
fi
# every class, member, resource and bundle the engine reaches by reflection, by family (see ReflectionFamilies):
# derived from the engine's code, so paths the recorded runs did not execute are covered too
"$CE_HOME/bin/java" -cp "$CLASSES:$CP" io.github.mapo80.fluxnovawasm.Cli reflection-metadata 2>/dev/null \
  >"$ROOT/native/engine-reflection-families.json"
mkdir -p "$ROOT/native/engine"
python3 "$ROOT/scripts/merge_metadata.py" "$RECORD/reachability-metadata.json" "$ROOT/native/engine-additions.json" \
  "$ROOT/native/engine-reflection-families.json" "$ROOT/native/engine/reachability-metadata.json"
"$CE_HOME/bin/java" -cp "$CLASSES:$CP" io.github.mapo80.fluxnovawasm.Cli reflection-check "$ROOT/native/engine/reachability-metadata.json"
log "metadata written to native/engine/reachability-metadata.json"
