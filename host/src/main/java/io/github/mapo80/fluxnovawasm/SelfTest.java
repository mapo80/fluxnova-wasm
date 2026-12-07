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

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The milestone check, driven only through JSON (exactly as a web page does): deploy, start with variables, user task,
 * exclusive gateway (conditional and default branch), external task, message, timer with the engine clock, history,
 * deletion, an expression error, and the parser errors of a broken model. Runs on the JVM and inside WebAssembly.
 */
public final class SelfTest {
    private SelfTest() {
    }

    /** A small order process covering the milestone features. */
    public static final String ORDER = """
        <?xml version="1.0" encoding="UTF-8"?>
        <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:fluxnova="http://fluxnova.finos.org/schema/1.0/bpmn"
                     xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" id="definitions" targetNamespace="urn:example">
          <message id="confirmationMessage" name="confirmation"/>
          <process id="order" name="Order" isExecutable="true" fluxnova:historyTimeToLive="P1D">
            <startEvent id="start"/>
            <sequenceFlow id="f1" sourceRef="start" targetRef="enterOrder"/>
            <userTask id="enterOrder" name="Enter order"/>
            <sequenceFlow id="f2" sourceRef="enterOrder" targetRef="amountCheck"/>
            <exclusiveGateway id="amountCheck" default="lowAmount"/>
            <sequenceFlow id="highAmount" sourceRef="amountCheck" targetRef="approve"><conditionExpression xsi:type="tFormalExpression">${amount &gt; 1000}</conditionExpression></sequenceFlow>
            <sequenceFlow id="lowAmount" sourceRef="amountCheck" targetRef="register"/>
            <userTask id="approve" name="Approve order"/>
            <sequenceFlow id="f3" sourceRef="approve" targetRef="register"/>
            <serviceTask id="register" name="Register order" fluxnova:type="external" fluxnova:topic="register"/>
            <sequenceFlow id="f4" sourceRef="register" targetRef="waitConfirmation"/>
            <intermediateCatchEvent id="waitConfirmation"><messageEventDefinition messageRef="confirmationMessage"/></intermediateCatchEvent>
            <sequenceFlow id="f5" sourceRef="waitConfirmation" targetRef="coolingOff"/>
            <intermediateCatchEvent id="coolingOff"><timerEventDefinition><timeDuration>P2D</timeDuration></timerEventDefinition></intermediateCatchEvent>
            <sequenceFlow id="f6" sourceRef="coolingOff" targetRef="end"/>
            <endEvent id="end"/>
          </process>
        </definitions>
        """.strip();

    /** A model with four deployment errors: unknown reference, missing history TTL, unbound service task, empty timer. */
    public static final String BROKEN = """
        <?xml version="1.0" encoding="UTF-8"?>
        <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" id="brokenDefinitions" targetNamespace="urn:example">
          <process id="broken" isExecutable="true">
            <startEvent id="start"/>
            <sequenceFlow id="f1" sourceRef="start" targetRef="calculate"/>
            <serviceTask id="calculate" name="Calculate"/>
            <sequenceFlow id="f2" sourceRef="calculate" targetRef="missing"/>
            <intermediateCatchEvent id="wait"><timerEventDefinition/></intermediateCatchEvent>
            <endEvent id="end"/>
          </process>
        </definitions>
        """.strip();

    @SuppressWarnings("unchecked")
    static Map<String, Object> result(String envelope) {
        Map<String, Object> m = Json.parseObject(envelope);
        return m.get("ok") == Boolean.TRUE ? (Map<String, Object>) m.get("result") : m;
    }

    static String q(String s) {
        return Json.write(s);
    }

    @SuppressWarnings("unchecked")
    static String firstId(Map<String, Object> state, String list) {
        return (String) ((Map<String, Object>) ((List<Object>) state.get(list)).get(0)).get("id");
    }

    /** Runs the check; returns true when every step passes. */
    @SuppressWarnings("unchecked")
    public static boolean run(Function<String, String> bridge, Consumer<String> log) {
        int[] failed = {0};
        java.util.function.BiConsumer<Boolean, String> check = (ok, what) -> {
            log.accept((ok ? "PASS " : "FAIL ") + what);
            if (!ok) {
                failed[0]++;
            }
        };
        Function<String, Map<String, Object>> call = json -> result(bridge.apply(json));
        call.apply("{\"op\":\"reset\"}");
        var deployed = call.apply("{\"op\":\"deploy\",\"name\":\"order.bpmn\",\"xml\":" + q(ORDER) + "}");
        check.accept(deployed.get("processDefinitions") instanceof List<?> l && l.size() == 1, "deploy");
        var s = call.apply("{\"op\":\"startProcess\",\"key\":\"order\",\"businessKey\":\"order-1\",\"variables\":{\"customer\":\"ACME\"}}");
        String instance = (String) s.get("instanceId");
        check.accept(List.of("enterOrder").equals(s.get("activeActivityIds")), "start: waiting at enterOrder");
        s = call.apply("{\"op\":\"completeTask\",\"taskId\":" + q(firstId(s, "tasks")) + ",\"variables\":{\"amount\":1500}}");
        check.accept(List.of("approve").equals(s.get("activeActivityIds")), "user task with amount=1500 -> conditional branch (approve)");
        s = call.apply("{\"op\":\"completeTask\",\"taskId\":" + q(firstId(s, "tasks")) + ",\"variables\":{\"approved\":true}}");
        check.accept(List.of("register").equals(s.get("activeActivityIds")), "approved -> external task register");
        s = call.apply("{\"op\":\"completeExternalTask\",\"externalTaskId\":" + q(firstId(s, "externalTasks")) + ",\"variables\":{\"reference\":\"R-1\"}}");
        check.accept(List.of("waitConfirmation").equals(s.get("activeActivityIds")), "external task done -> waiting for a message");
        s = call.apply("{\"op\":\"correlateMessage\",\"name\":\"confirmation\",\"instanceId\":" + q(instance) + "}");
        check.accept(List.of("coolingOff").equals(s.get("activeActivityIds")) && ((List<?>) s.get("timers")).size() == 1, "message -> two-day timer");
        var clock = call.apply("{\"op\":\"advanceClock\",\"ms\":3600000}");
        check.accept(Long.valueOf(0).equals(clock.get("executedJobs")), "clock +1h: timer not due");
        clock = call.apply("{\"op\":\"advanceClock\",\"ms\":" + (2L * 24 * 3600 * 1000) + "}");
        check.accept(Long.valueOf(1).equals(clock.get("executedJobs")), "clock +2d: timer fired");
        s = call.apply("{\"op\":\"getState\",\"instanceId\":" + q(instance) + "}");
        check.accept(Boolean.TRUE.equals(s.get("ended")), "instance ended");
        var h = call.apply("{\"op\":\"getHistory\",\"instanceId\":" + q(instance) + "}");
        var ids = ((List<Map<String, Object>>) h.get("activities")).stream().map(a -> a.get("activityId")).toList();
        check.accept(List.of("start", "enterOrder", "amountCheck", "approve", "register", "waitConfirmation", "coolingOff", "end").equals(ids)
                && "ACME".equals(((Map<?, ?>) h.get("variables")).get("customer")), "history " + ids);
        s = call.apply("{\"op\":\"startProcess\",\"key\":\"order\"}");
        s = call.apply("{\"op\":\"completeTask\",\"taskId\":" + q(firstId(s, "tasks")) + ",\"variables\":{\"amount\":50}}");
        check.accept(List.of("register").equals(s.get("activeActivityIds")), "amount=50 -> default branch (register)");
        s = call.apply("{\"op\":\"deleteInstance\",\"instanceId\":" + q((String) s.get("instanceId")) + "}");
        check.accept(Boolean.TRUE.equals(s.get("ended")), "instance deleted");
        s = call.apply("{\"op\":\"startProcess\",\"key\":\"order\"}");
        var failure = call.apply("{\"op\":\"completeTask\",\"taskId\":" + q(firstId(s, "tasks")) + "}");
        check.accept(Boolean.FALSE.equals(failure.get("ok")) && String.valueOf(failure.get("error")).contains("amount"), "missing variable at the gateway -> engine error");
        var broken = call.apply("{\"op\":\"deploy\",\"name\":\"broken.bpmn\",\"xml\":" + q(BROKEN) + "}");
        var error = (Map<String, Object>) broken.get("error");
        var problems = error == null ? List.<Map<String, Object>>of() : (List<Map<String, Object>>) error.get("problems");
        check.accept("ParseError".equals(error == null ? null : error.get("type")) && problems.size() == 4
                && problems.stream().anyMatch(p -> "calculate".equals(p.get("elementId")) && p.get("line") instanceof Long),
                "broken model -> " + problems.size() + " parser problems " + problems.stream().map(p -> p.get("elementId") + "@" + p.get("line")).toList());
        var again = call.apply("{\"op\":\"reset\"}");
        check.accept(again.get("ok") == null, "reset releases the engine and its database");
        var empty = call.apply("{\"op\":\"getTasks\"}");
        check.accept(((List<?>) empty.get("tasks")).isEmpty(), "after reset there is no task");
        var configured = call.apply("{\"op\":\"configure\",\"history\":\"audit\",\"bpmnOnly\":true}");
        check.accept("audit".equals(configured.get("history")), "configure: history level audit, BPMN only");
        call.apply("{\"op\":\"configure\"}");
        log.accept("failed: " + failed[0]);
        return failed[0] == 0;
    }
}
