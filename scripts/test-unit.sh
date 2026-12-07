#!/usr/bin/env bash
# Unit tests: the Java host on the JVM (JUnit 5) and the JavaScript API (node:test, no WebAssembly needed).
source "$(dirname "$0")/lib.sh"

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JAVAC_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
LIB="$BUILD/unit-lib"
rm -rf "$LIB" && mkdir -p "$LIB"
fetch_section engine "$LIB"
fetch_section test "$LIB"
CP=$(classpath_of "$LIB")
OUT="$BUILD/unit-classes"
rm -rf "$OUT" && mkdir -p "$OUT"
"$JAVAC_BIN" -encoding UTF-8 --release 21 -cp "$CP" -d "$OUT" $(find "$ROOT/host/src/main/java" "$ROOT/host/src/test/java" -name '*.java')
log "Java unit tests"
"$JAVA_BIN" -Dfluxnova.metadata="$ROOT/native/engine/reachability-metadata.json" \
  -jar "$LIB/junit-platform-console-standalone-6.0.3.jar" execute --class-path "$OUT:$CP" \
  --select-package io.github.mapo80.fluxnovawasm --disable-banner --details=summary 2>/dev/null
log "JavaScript unit tests"
node --test "$ROOT"/js/test/*.test.mjs
