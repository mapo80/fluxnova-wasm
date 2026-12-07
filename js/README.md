# fluxnova-wasm

The [Fluxnova](https://github.com/finos/fluxnova-bpm-platform) BPMN process engine compiled to WebAssembly with the
open-source GraalVM Web Image backend: deploy, run and test BPMN processes in the browser and in Node.js, no JVM.

```js
import { createEngine } from "fluxnova-wasm";
const engine = await createEngine();
await engine.deploy(xml);
const state = await engine.startProcess("order", { amount: 1500 });
await engine.completeTask(state.tasks[0].id, { approved: true });
```

Independent project, not affiliated with FINOS, Fluxnova, Camunda or Oracle. Full documentation, supported features,
limits, performance and licensing: https://github.com/mapo80/fluxnova-wasm
