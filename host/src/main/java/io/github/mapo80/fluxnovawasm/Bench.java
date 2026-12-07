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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-process micro benchmark of the bridge, identical on the JVM and in WebAssembly: engine build, first deploy, warm
 * deploy, start, one user-task step, and a "many cases" run. Medians over {@code repetitions}.
 */
public final class Bench {
    private Bench() {
    }

    static double ms(long since) {
        return (System.nanoTime() - since) / 1e6;
    }

    static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    @SuppressWarnings("unchecked")
    public static String run(int repetitions) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t = System.nanoTime();
        Bridge bridge = new Bridge();
        bridge.engine();
        out.put("engineBuildMs", ms(t));
        t = System.nanoTime();
        bridge.call("{\"op\":\"deploy\",\"name\":\"order.bpmn\",\"xml\":" + Json.write(SelfTest.ORDER) + "}");
        out.put("firstDeployMs", ms(t));
        List<Double> deploy = new ArrayList<>(), start = new ArrayList<>(), step = new ArrayList<>();
        for (int i = 0; i < repetitions; i++) {
            t = System.nanoTime();
            bridge.call("{\"op\":\"deploy\",\"name\":\"order.bpmn\",\"xml\":" + Json.write(SelfTest.ORDER) + "}");
            deploy.add(ms(t));
            t = System.nanoTime();
            Map<String, Object> s = SelfTest.result(bridge.call("{\"op\":\"startProcess\",\"key\":\"order\"}"));
            start.add(ms(t));
            String task = SelfTest.firstId(s, "tasks");
            t = System.nanoTime();
            bridge.call("{\"op\":\"completeTask\",\"taskId\":" + Json.write(task) + ",\"variables\":{\"amount\":1500}}");
            step.add(ms(t));
        }
        out.put("deployMs", median(deploy));
        out.put("startMs", median(start));
        out.put("stepMs", median(step));
        // makeExecutable + explore: the simulation helpers (also exercised here so that their metadata is recorded)
        Map<String, Object> prepared = SelfTest.result(bridge.call("{\"op\":\"makeExecutable\",\"xml\":" + Json.write(SelfTest.ORDER) + "}"));
        Map<String, Object> d = SelfTest.result(bridge.call("{\"op\":\"deploy\",\"name\":\"order.bpmn\",\"xml\":" + Json.write(prepared.get("xml")) + "}"));
        String def = (String) ((Map<String, Object>) ((List<Object>) d.get("processDefinitions")).get(0)).get("id");
        t = System.nanoTime();
        Map<String, Object> e = SelfTest.result(bridge.call("{\"op\":\"explore\",\"definitionId\":" + Json.write(def) + ",\"cases\":200,\"variables\":{\"amount\":1500,\"approved\":true}}"));
        out.put("manyCases", Map.of("cases", 200, "actions", e.get("actions"), "elapsedMs", ms(t)));
        return Json.write(out);
    }
}
