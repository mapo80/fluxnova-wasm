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
}
