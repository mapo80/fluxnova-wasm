/*
 * Copyright 2026 The fluxnova-wasm authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.mapo80.fluxnovawasm;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BridgeTest {
    static Bridge bridge;

    @BeforeAll
    static void start() {
        bridge = new Bridge();
    }

    @AfterAll
    static void stop() {
        bridge.call("{\"op\":\"reset\"}");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> envelope(String request) {
        return Json.parseObject(bridge.call(request));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> result(String request) {
        Map<String, Object> e = envelope(request);
        assertEquals(Boolean.TRUE, e.get("ok"), () -> "request failed: " + e);
        return (Map<String, Object>) e.get("result");
    }

    @Test
    void selfTestPasses() {
        assertTrue(SelfTest.run(bridge::call, line -> { }));
    }

    @Test
    void envelopeCarriesDuration() {
        Map<String, Object> e = envelope("{\"op\":\"getClock\"}");
        assertTrue(e.get("durationMs") instanceof Number);
    }

    @Test
    @SuppressWarnings("unchecked")
    void unknownOperationIsARequestError() {
        Map<String, Object> e = envelope("{\"op\":\"fly\"}");
        assertEquals(Boolean.FALSE, e.get("ok"));
        assertEquals("RequestError", ((Map<String, Object>) e.get("error")).get("type"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void malformedJsonIsReportedNotThrown() {
        Map<String, Object> e = envelope("{not json");
        assertEquals(Boolean.FALSE, e.get("ok"));
        assertTrue(String.valueOf(((Map<String, Object>) e.get("error")).get("message")).startsWith("JSON:"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void objectVariablesAreRejected() {
        result("{\"op\":\"deploy\",\"xml\":" + Json.write(SelfTest.ORDER) + "}");
        Map<String, Object> e = envelope("{\"op\":\"startProcess\",\"key\":\"order\",\"variables\":{\"x\":{\"y\":1}}}");
        assertEquals(Boolean.FALSE, e.get("ok"));
        assertTrue(String.valueOf(((Map<String, Object>) e.get("error")).get("message")).contains("only strings"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void parseErrorsAreStructured() {
        Map<String, Object> e = envelope("{\"op\":\"deploy\",\"xml\":" + Json.write(SelfTest.BROKEN) + "}");
        Map<String, Object> error = (Map<String, Object>) e.get("error");
        assertEquals("ParseError", error.get("type"));
        List<Map<String, Object>> problems = (List<Map<String, Object>>) error.get("problems");
        assertEquals(4, problems.size());
        for (Map<String, Object> p : problems) {
            assertTrue(p.get("line") instanceof Long && p.get("column") instanceof Long && p.get("message") instanceof String);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void validateDoesNotKeepTheDeployment() {
        Map<String, Object> before = result("{\"op\":\"getTasks\"}");
        Map<String, Object> v = result("{\"op\":\"validate\",\"xml\":" + Json.write(SelfTest.ORDER) + "}");
        assertEquals(Boolean.TRUE, v.get("valid"));
        Map<String, Object> bad = result("{\"op\":\"validate\",\"xml\":" + Json.write(SelfTest.BROKEN) + "}");
        assertFalse((Boolean) bad.get("valid"));
        assertEquals(4, ((List<Object>) bad.get("problems")).size());
        assertEquals(before, result("{\"op\":\"getTasks\"}"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchStopsAtTheFirstError() {
        Map<String, Object> r = result("{\"op\":\"batch\",\"commands\":[{\"op\":\"getClock\"},{\"op\":\"fly\"},{\"op\":\"getClock\"}]}");
        List<Map<String, Object>> results = (List<Map<String, Object>>) r.get("results");
        assertEquals(2, results.size());
        assertEquals(Boolean.FALSE, results.get(1).get("ok"));
    }

    @Test
    void makeExecutableTurnsADraftIntoADeployableModel() {
        String draft = SelfTest.ORDER.replace("isExecutable=\"true\" fluxnova:historyTimeToLive=\"P1D\"", "isExecutable=\"false\"")
                .replace("fluxnova:type=\"external\" fluxnova:topic=\"register\"", "");
        Map<String, Object> prepared = result("{\"op\":\"makeExecutable\",\"xml\":" + Json.write(draft) + "}");
        Map<String, Object> deployed = result("{\"op\":\"deploy\",\"xml\":" + Json.write(prepared.get("xml")) + "}");
        assertEquals(1, ((List<?>) deployed.get("processDefinitions")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void errorsCarryTheChainOfCauses() {
        Exception failure = new IllegalArgumentException("outer", new RuntimeException("middle", new IllegalStateException("inner")));
        Map<String, Object> error = Bridge.describe(failure);
        assertEquals("IllegalArgumentException", error.get("type"));
        assertEquals("java.lang.IllegalStateException", ((Map<String, Object>) error.get("cause")).get("type"));
        assertEquals("inner", ((Map<String, Object>) error.get("cause")).get("message"));
        assertEquals(2, ((List<Object>) error.get("causes")).size());
        assertFalse(Bridge.describe(new IllegalStateException("alone")).containsKey("cause"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void variablesKeepTheirTypesAcrossUpdates() {
        result("{\"op\":\"deploy\",\"xml\":" + Json.write(SelfTest.ORDER) + "}");
        Map<String, Object> s = result("{\"op\":\"startProcess\",\"key\":\"order\",\"variables\":{\"amount\":1500,\"big\":3000000000,\"ratio\":0.25}}");
        String instance = (String) s.get("instanceId");
        s = result("{\"op\":\"completeTask\",\"taskId\":" + Json.write(SelfTest.firstId(s, "tasks")) + ",\"variables\":{\"amount\":1500}}");
        s = result("{\"op\":\"completeTask\",\"taskId\":" + Json.write(SelfTest.firstId(s, "tasks")) + ",\"variables\":{\"amount\":1500,\"approved\":true}}");
        assertEquals(List.of("register"), s.get("activeActivityIds"));
        Map<String, Object> vars = (Map<String, Object>) result("{\"op\":\"getHistory\",\"instanceId\":" + Json.write(instance) + "}").get("variables");
        assertEquals(1500L, vars.get("amount"));
        assertEquals(3000000000L, vars.get("big"));
        assertEquals(0.25, vars.get("ratio"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void engineExceptionsKeepTheirTypeAndMessage() {
        Map<String, Object> e = envelope("{\"op\":\"startProcess\",\"key\":\"noSuchProcess\"}");
        Map<String, Object> error = (Map<String, Object>) e.get("error");
        assertEquals("NullValueException", error.get("type"));
        assertTrue(String.valueOf(error.get("message")).contains("noSuchProcess"), String.valueOf(error.get("message")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void probeReflectionReportsWhatTheEngineDoes() {
        Map<String, Object> inventory = Map.of(
                "exceptions", List.of("org.finos.fluxnova.bpm.engine.exception.NullValueException"),
                "bundles", List.of("org.finos.fluxnova.bpm.impl.juel.misc.LocalStrings"));
        Map<String, Object> r = result("{\"op\":\"probeReflection\",\"details\":true,\"roundTrip\":[\"variables\"],\"inventory\":"
                + Json.write(inventory) + "}");
        List<Object> lines = (List<Object>) ((Map<String, Object>) r.get("exceptions")).get("org.finos.fluxnova.bpm.engine.exception.NullValueException");
        assertTrue(lines.contains("new org.finos.fluxnova.bpm.engine.exception.NullValueException: probe"), lines::toString);
        assertTrue(String.valueOf(((Map<String, Object>) r.get("roundTrip")).get("variables")).startsWith("org.finos.fluxnova.bpm.engine.variable.impl.VariableMapImpl"));
    }

    @Test
    void theReflectionFamiliesAreInTheCommittedMetadata() throws Exception {
        // the same check as `Cli reflection-check`: a family member missing from native/engine is a failure
        String path = System.getProperty("fluxnova.metadata", "native/engine/reachability-metadata.json");
        List<String> missing = ReflectionFamilies.check(path);
        assertTrue(missing.isEmpty(), () -> missing.size() + " missing, first: " + missing.subList(0, Math.min(10, missing.size())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theCheckReportsARegistrationThatIsMissing() throws Exception {
        // the kind of gap behind the 0.1.1 fixes: an entity whose accessors MyBatis reads (a task's description)
        String path = System.getProperty("fluxnova.metadata", "native/engine/reachability-metadata.json");
        Map<String, Object> metadata = Json.parseObject(java.nio.file.Files.readString(java.nio.file.Path.of(path)));
        String task = "org.finos.fluxnova.bpm.engine.impl.persistence.entity.TaskEntity";
        ((List<Object>) metadata.get("reflection")).removeIf(e -> task.equals(((Map<String, Object>) e).get("type")));
        java.nio.file.Path copy = java.nio.file.Files.createTempFile("metadata", ".json");
        try {
            java.nio.file.Files.writeString(copy, Json.write(metadata));
            List<String> missing = ReflectionFamilies.check(copy.toString());
            assertTrue(missing.contains("mybatis: " + task + " allDeclaredMethods"), () -> "not reported: " + missing);
        } finally {
            java.nio.file.Files.delete(copy);
        }
    }

    static final String ASYNC_LOOP = """
            <?xml version="1.0" encoding="UTF-8"?>
            <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:camunda="http://camunda.org/schema/1.0/bpmn"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" targetNamespace="urn:test">
              <process id="loop" isExecutable="true" camunda:historyTimeToLive="P1D">
                <startEvent id="start"/>
                <sequenceFlow id="f1" sourceRef="start" targetRef="step"/>
                <serviceTask id="step" camunda:asyncBefore="true" camunda:expression="${true}"/>
                <sequenceFlow id="f2" sourceRef="step" targetRef="step"/>
              </process>
            </definitions>
            """;

    @Test
    @SuppressWarnings("unchecked")
    void aJobThatKeepsSchedulingItselfStopsTheCall() {
        int limit = Bridge.runawayLimit;
        Bridge.runawayLimit = 5;
        try {
            result("{\"op\":\"deploy\",\"xml\":" + Json.write(ASYNC_LOOP) + "}");
            result("{\"op\":\"startProcess\",\"key\":\"loop\"}");
            Map<String, Object> e = envelope("{\"op\":\"advanceClock\",\"ms\":1000}");
            assertEquals(Boolean.FALSE, e.get("ok"));
            Map<String, Object> error = (Map<String, Object>) e.get("error");
            assertEquals("RunawayJobException", error.get("type"));
            assertTrue(String.valueOf(error.get("message")).contains("activity 'step'"), String.valueOf(error.get("message")));
            assertTrue(String.valueOf(error.get("message")).contains("ran 5 times"), String.valueOf(error.get("message")));
            // the engine is still usable and the job is still there
            List<Object> jobs = (List<Object>) result("{\"op\":\"getJobs\"}").get("jobs");
            assertEquals(1, jobs.size());
        } finally {
            Bridge.runawayLimit = limit;
            result("{\"op\":\"reset\"}");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void exploreReachesEveryBranchOfTheOrderExample() {
        Map<String, Object> d = result("{\"op\":\"deploy\",\"xml\":" + Json.write(SelfTest.ORDER) + "}");
        String id = (String) ((Map<String, Object>) ((List<Object>) d.get("processDefinitions")).get(0)).get("id");
        Map<String, Object> r = result("{\"op\":\"explore\",\"definitionId\":" + Json.write(id) + ",\"cases\":4}");
        assertEquals(Map.of(), r.get("errors"), r::toString);
        assertEquals(r.get("flowNodes"), r.get("reachedFlowNodes"), r::toString);
    }

    @Test
    void conditionValuesSatisfyOrFalsifyComparisons() {
        Map<String, Object> v = new java.util.LinkedHashMap<>();
        Simulation.values("${amount > 1000}", true, v);
        Simulation.values("${status == 'open'}", false, v);
        Simulation.values("${!approved}", true, v);
        Simulation.values("${ratio le 0.5}", false, v);
        assertEquals(Map.of("amount", 1001L, "status", "__other__", "approved", false, "ratio", 1.5), v);
    }
}
