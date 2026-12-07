<!-- Paragraph for the project README (suggested place: after "Quick start"). -->

### Python, and SDKs for other languages

The engine also runs from **Python**, without Java and without Node.js: the `fluxnova-wasm` wheel bundles the module,
verifies it with SHA-256 and runs it in V8 embedded in the process.

```python
from fluxnova_wasm import create_engine

with create_engine() as engine:
    engine.deploy(xml, name="order.bpmn")
    state = engine.start_process("order", {"customer": "ACME"})
    state = engine.complete_task(state["tasks"][0]["id"], {"amount": 1500})
```

It offers the whole API (deploy with structured parser errors, instances, tasks, external tasks, messages, the engine
clock, jobs and incidents, history, batch, simulation helpers) synchronously and with `asyncio`, a `fluxnova` command
line (`version`, `validate`, `run`, `explore`, `conformance`, `bench`, `repl`), and passes the 27 shared conformance
scenarios with the same traces as the engine on a JVM. Python is the first of a family of SDKs (.NET, Java and
TypeScript are planned) that share one API contract, one command line and one set of conformance scenarios: start from
[`sdk/README.md`](sdk/README.md); the Python guide is [`sdk/python/README.md`](sdk/python/README.md).
