# Security policy

## Supported versions

Only the latest release receives fixes.

## Reporting a vulnerability

Please report vulnerabilities privately through GitHub's
[private vulnerability reporting](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability)
("Report a vulnerability" in the Security tab of the repository). Do not open a public issue.

You can expect an acknowledgement within a week. Please include a minimal BPMN model or script that reproduces the
problem.

## Scope and threat model

- The engine runs entirely inside the WebAssembly sandbox of the browser or of Node.js. It has no network access, no
  file system access beyond an in-memory file system, and cannot start processes.
- BPMN models are untrusted input as far as the parser is concerned: they are parsed by the engine's own XML parser
  with schema validation. JUEL expressions in a model are evaluated by the engine; deploy only models you trust, as
  you would on a server-side engine.
- `makeExecutable` parses XML with DOCTYPE declarations disabled.
- Vulnerabilities in third-party components (Fluxnova, MyBatis, H2, GraalVM, the JDK class library) are fixed by
  upgrading the pinned version in `versions.env` / `deps.lock`; please also report them upstream.
