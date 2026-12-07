// Run with: node examples/node/example.mjs   (after scripts/build.sh, which creates dist/)
import { createEngine, ParseError } from "../../dist/index.js";

const xml = `<?xml version="1.0" encoding="UTF-8"?>
<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:fluxnova="http://fluxnova.finos.org/schema/1.0/bpmn"
             xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" id="definitions" targetNamespace="urn:example">
  <process id="leaveRequest" isExecutable="true" fluxnova:historyTimeToLive="P1D">
    <startEvent id="start"/>
    <sequenceFlow id="f1" sourceRef="start" targetRef="review"/>
    <userTask id="review" name="Review request"/>
    <sequenceFlow id="f2" sourceRef="review" targetRef="decision"/>
    <exclusiveGateway id="decision" default="rejected"/>
    <sequenceFlow id="approved" sourceRef="decision" targetRef="approvedEnd">
      <conditionExpression xsi:type="tFormalExpression">\${days &lt;= 10}</conditionExpression>
    </sequenceFlow>
    <sequenceFlow id="rejected" sourceRef="decision" targetRef="rejectedEnd"/>
    <endEvent id="approvedEnd"/>
    <endEvent id="rejectedEnd"/>
  </process>
</definitions>`;

const t0 = performance.now();
const engine = await createEngine();
console.log(`engine ready in ${Math.round(performance.now() - t0)} ms`);

const { processDefinitions } = await engine.deploy(xml, { name: "leave.bpmn" });
console.log("deployed", processDefinitions.map((d) => `${d.key}:${d.version}`));

let state = await engine.startProcess("leaveRequest", { employee: "Ada" });
console.log("waiting in", state.activeActivityIds);
state = await engine.completeTask(state.tasks[0].id, { days: 5 });
console.log("ended:", state.ended);
const history = await engine.getHistory(state.instanceId);
console.log("path:", history.activities.map((a) => a.activityId).join(" -> "), history.variables);

try {
  await engine.deploy("<definitions xmlns='http://www.omg.org/spec/BPMN/20100524/MODEL' targetNamespace='x'><process id='p' isExecutable='true'><serviceTask id='t'/></process></definitions>");
} catch (e) {
  if (e instanceof ParseError) {
    for (const p of e.problems) console.log(`parser: line ${p.line}:${p.column} [${p.elementId}] ${p.message.slice(0, 90)}`);
  } else throw e;
}
