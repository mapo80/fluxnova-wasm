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

import org.finos.fluxnova.bpm.engine.ProcessEngine;
import org.finos.fluxnova.bpm.engine.repository.ProcessDefinition;
import org.finos.fluxnova.bpm.model.bpmn.BpmnModelInstance;
import org.finos.fluxnova.bpm.model.bpmn.instance.ExclusiveGateway;
import org.finos.fluxnova.bpm.model.bpmn.instance.FlowNode;
import org.finos.fluxnova.bpm.model.bpmn.instance.InclusiveGateway;
import org.finos.fluxnova.bpm.model.bpmn.instance.SequenceFlow;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Simulation helpers: turn a draft model into an executable one with placeholder values, and drive many cases through
 * it automatically. They exist for "try the process" tools and for benchmarks; they are not part of the engine.
 */
public final class Simulation {
    static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";
    static final String CAMUNDA = "http://camunda.org/schema/1.0/bpmn";
    static final Pattern COMPARISON = Pattern.compile("([A-Za-z_][\\w]*)\\s*(==|!=)\\s*('([^']*)'|true|false|-?\\d+(?:\\.\\d+)?)");
    static final Pattern VARIABLE_ONLY = Pattern.compile("\\$\\{\\s*([A-Za-z_][\\w]*)\\s*}");

    private Simulation() {
    }

    /**
     * Makes a draft executable for a trial run: every process becomes executable, gets a history time-to-live, tasks
     * without an implementation become external tasks (topic = element id), timer expressions that are a bare variable
     * get a one-minute default. Also proposes a value for every variable compared in a condition.
     */
    public static Map<String, Object> makeExecutable(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setExpandEntityReferences(false);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        Map<String, Integer> applied = new TreeMap<>();
        Map<String, Object> variables = new LinkedHashMap<>();
        var processes = doc.getElementsByTagNameNS(BPMN, "process");
        for (int i = 0; i < processes.getLength(); i++) {
            Element p = (Element) processes.item(i);
            if (!"true".equals(p.getAttribute("isExecutable"))) {
                p.setAttribute("isExecutable", "true");
                applied.merge("isExecutable=true", 1, Integer::sum);
            }
            if (!p.hasAttributeNS(CAMUNDA, "historyTimeToLive") && !p.hasAttributeNS("http://fluxnova.finos.org/schema/1.0/bpmn", "historyTimeToLive")) {
                p.setAttributeNS(CAMUNDA, "camunda:historyTimeToLive", "P1D");
                applied.merge("historyTimeToLive=P1D", 1, Integer::sum);
            }
        }
        for (String tag : List.of("serviceTask", "sendTask", "businessRuleTask")) {
            var nodes = doc.getElementsByTagNameNS(BPMN, tag);
            for (int i = 0; i < nodes.getLength(); i++) {
                Element e = (Element) nodes.item(i);
                boolean bound = false;
                for (String a : List.of("type", "class", "expression", "delegateExpression", "decisionRef")) {
                    bound |= e.hasAttributeNS(CAMUNDA, a) || e.hasAttributeNS("http://fluxnova.finos.org/schema/1.0/bpmn", a);
                }
                if (!bound) {
                    e.setAttributeNS(CAMUNDA, "camunda:type", "external");
                    e.setAttributeNS(CAMUNDA, "camunda:topic", e.getAttribute("id"));
                    applied.merge(tag + " -> external task", 1, Integer::sum);
                }
            }
        }
        var conditions = doc.getElementsByTagNameNS(BPMN, "conditionExpression");
        for (int i = 0; i < conditions.getLength(); i++) {
            Matcher m = COMPARISON.matcher(conditions.item(i).getTextContent());
            while (m.find()) {
                variables.putIfAbsent(m.group(1), literal(m.group(3), m.group(4)));
            }
        }
        for (String tag : List.of("timeDuration", "timeDate", "timeCycle")) {
            var nodes = doc.getElementsByTagNameNS(BPMN, tag);
            for (int i = 0; i < nodes.getLength(); i++) {
                Matcher m = VARIABLE_ONLY.matcher(nodes.item(i).getTextContent());
                if (m.find() && !variables.containsKey(m.group(1))) {
                    variables.put(m.group(1), "PT1M");
                    applied.merge("timer variable -> PT1M", 1, Integer::sum);
                }
            }
        }
        var transformer = TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        StringWriter out = new StringWriter();
        transformer.transform(new DOMSource(doc), new StreamResult(out));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("xml", out.toString());
        result.put("variables", variables);
        result.put("applied", applied);
        return result;
    }

    static Object literal(String token, String quoted) {
        if (token.startsWith("'")) {
            return quoted;
        }
        if ("true".equals(token) || "false".equals(token)) {
            return Boolean.valueOf(token);
        }
        return token.contains(".") ? (Object) Double.valueOf(token) : (Object) Long.valueOf(token);
    }

    /**
     * Runs {@code cases} instances one after another. At every step it completes whatever is waiting (user task,
     * external task, message, due job); when the next element is an exclusive or inclusive gateway it sets the variables
     * of the least travelled conditional branch, so successive cases spread over the model.
     */
    public static Map<String, Object> explore(ProcessEngine engine, ProcessDefinition definition, Map<String, Object> initial,
                                              int cases, int maxSteps) {
        BpmnModelInstance model = engine.getRepositoryService().getBpmnModelInstance(definition.getId());
        Map<String, Integer> seen = new HashMap<>();
        Map<String, Integer> stops = new TreeMap<>();
        Map<String, Integer> errors = new TreeMap<>();
        Set<String> reached = new LinkedHashSet<>();
        int actions = 0;
        long start = System.nanoTime();
        var runtime = engine.getRuntimeService();
        var tasks = engine.getTaskService();
        var external = engine.getExternalTaskService();
        var management = engine.getManagementService();
        for (int c = 0; c < cases; c++) {
            String stop = "step limit";
            String pi;
            try {
                pi = runtime.startProcessInstanceById(definition.getId(), new LinkedHashMap<>(initial)).getId();
            } catch (RuntimeException e) {
                errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                stops.merge("start failed", 1, Integer::sum);
                continue;
            }
            Map<String, Integer> visits = new HashMap<>();
            for (int step = 0; step < maxSteps; step++) {
                if (runtime.createProcessInstanceQuery().processInstanceId(pi).count() == 0) {
                    stop = "ended";
                    break;
                }
                String done = null;
                try {
                    var user = tasks.createTaskQuery().processInstanceId(pi).list();
                    if (!user.isEmpty()) {
                        done = user.get(0).getTaskDefinitionKey();
                        tasks.complete(user.get(0).getId(), choose(model, done, seen));
                    } else {
                        var ext = external.createExternalTaskQuery().processInstanceId(pi).notLocked().list();
                        if (!ext.isEmpty()) {
                            done = ext.get(0).getActivityId();
                            external.lock(ext.get(0).getId(), "explorer", 60_000L);
                            external.complete(ext.get(0).getId(), "explorer", choose(model, done, seen));
                        } else {
                            var subs = runtime.createEventSubscriptionQuery().processInstanceId(pi).eventType("message").list();
                            if (!subs.isEmpty()) {
                                done = subs.get(0).getActivityId();
                                runtime.messageEventReceived(subs.get(0).getEventName(), subs.get(0).getExecutionId(), choose(model, done, seen));
                            } else {
                                var jobs = management.createJobQuery().processInstanceId(pi).list();
                                if (!jobs.isEmpty()) {
                                    done = "job";
                                    management.executeJob(jobs.get(0).getId());
                                }
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                    stop = "engine error";
                    break;
                }
                if (done == null) {
                    stop = "nothing to do";
                    break;
                }
                actions++;
                if (visits.merge(done, 1, Integer::sum) > 5) {
                    stop = "loop";
                    break;
                }
            }
            stops.merge(stop, 1, Integer::sum);
        }
        for (var h : engine.getHistoryService().createHistoricActivityInstanceQuery().processDefinitionId(definition.getId()).list()) {
            reached.add(h.getActivityId());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cases", cases);
        out.put("actions", actions);
        out.put("elapsedMs", Math.round((System.nanoTime() - start) / 1e4) / 100.0);
        out.put("flowNodes", model.getModelElementsByType(FlowNode.class).size());
        out.put("reachedFlowNodes", reached.size());
        out.put("stops", stops);
        out.put("errors", errors);
        return out;
    }

    static Map<String, Object> choose(BpmnModelInstance model, String activityId, Map<String, Integer> seen) {
        Map<String, Object> vars = new HashMap<>();
        FlowNode node = model.getModelElementById(activityId);
        if (node == null) {
            return vars;
        }
        List<FlowNode> frontier = new ArrayList<>();
        for (SequenceFlow f : node.getOutgoing()) {
            frontier.add(f.getTarget());
        }
        for (int depth = 0; depth < 4 && !frontier.isEmpty(); depth++) {
            List<FlowNode> next = new ArrayList<>();
            for (FlowNode target : frontier) {
                if (!(target instanceof ExclusiveGateway || target instanceof InclusiveGateway)) {
                    continue;
                }
                SequenceFlow best = null;
                int bestSeen = Integer.MAX_VALUE;
                for (SequenceFlow f : target.getOutgoing()) {
                    if (f.getConditionExpression() == null) {
                        continue;
                    }
                    int n = seen.getOrDefault(f.getId(), 0);
                    if (n < bestSeen) {
                        best = f;
                        bestSeen = n;
                    }
                }
                if (best == null) {
                    continue;
                }
                seen.merge(best.getId(), 1, Integer::sum);
                Matcher m = COMPARISON.matcher(best.getConditionExpression().getTextContent());
                while (m.find()) {
                    Object v = literal(m.group(3), m.group(4));
                    if ("!=".equals(m.group(2))) {
                        v = v instanceof Boolean b ? !b : "__other__";
                    }
                    vars.putIfAbsent(m.group(1), v);
                }
                next.add(best.getTarget());
            }
            frontier = next;
        }
        return vars;
    }
}
