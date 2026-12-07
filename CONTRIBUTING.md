# Contributing

Thank you for your interest. Issues and pull requests are welcome.

## Before you start

- Open an issue to discuss larger changes (new API operations, toolchain upgrades).
- Keep the project dependency-free at run time: the WebAssembly module and the JavaScript loader must not pull in
  anything beyond what is listed in `THIRD-PARTY-NOTICES.md`.
- Every change must keep the JVM/WebAssembly parity tests green.

## Development loop

```sh
scripts/build.sh                       # GraalVM from source on first run (about 2-10 minutes), then about 1-2 minutes
scripts/test-unit.sh                   # Java and JavaScript unit tests
npm ci --prefix tests && (cd tests && npx playwright install chromium webkit firefox)
node --test tests/integration/wasm.test.mjs tests/integration/parity.test.mjs tests/integration/reflection.test.mjs
node tests/integration/write-jvm-trace.mjs build/jvm-trace.json
node tests/browser/run.mjs --jvm-trace build/jvm-trace.json
scripts/build-suite.sh                 # the Fluxnova engine test suite on the JVM and in WebAssembly
node bench/node.mjs && node bench/browser.mjs && node bench/check-budgets.mjs build/bench-node.json build/bench-browser.json
scripts/check-repo.sh
```

When you change the Java host (`host/`), re-record the reflection metadata with `scripts/collect-metadata.sh` and
commit `native/engine/reachability-metadata.json`.

## Style

- Java: 4-space indentation, 120 columns, no new dependencies.
- JavaScript: ES modules, no build step, no dependencies in the published package.
- Shell: `bash`, `set -euo pipefail` (via `scripts/lib.sh`), no hard-coded paths.
- Every source file carries the Apache-2.0 header.

## License of contributions

By contributing you agree that your contribution is licensed under the Apache License, Version 2.0 (see `LICENSE`).
