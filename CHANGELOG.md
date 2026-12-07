# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses [Semantic Versioning](https://semver.org/).

## [0.1.0] - 2026-12-07

### Added

- The Fluxnova 3.1.1 process engine compiled to WebAssembly (WasmGC) with GraalVM Web Image, built from the open-source
  GraalVM sources (tag `vm-25.6.5.1`), with an in-memory H2 database.
- JavaScript API with TypeScript types: `createEngine` (current thread) and `createWorkerEngine` (Web Worker / Node
  worker thread); deploy with structured parser errors, validate, start, tasks, external tasks, messages, engine clock
  with due-job execution, history, deletion, reset, batch, and simulation helpers (`makeExecutable`, `explore`).
- Reproducible build (`scripts/build.sh`) with every input pinned by version and SHA-256.
- Unit tests (Java host, JavaScript API), integration scenarios on Node, Chromium, WebKit and Firefox with JVM parity,
  the Fluxnova engine test suite (BPMN packages) running inside WebAssembly, benchmarks with CI budgets.
- GitHub Actions: CI on push and pull request, release on `v*` tags with the built package.
