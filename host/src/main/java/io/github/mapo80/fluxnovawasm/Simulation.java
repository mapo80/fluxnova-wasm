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
    /** {@code variable operator literal}, with the JUEL operators and their keyword forms. */
    static final Pattern COMPARISON = Pattern.compile(
            "([A-Za-z_][\\w]*)\\s*(==|!=|>=|<=|>|<|\\beq\\b|\\bne\\b|\\bge\\b|\\ble\\b|\\bgt\\b|\\blt\\b)\\s*('([^']*)'|\"([^\"]*)\"|true|false|-?\\d+(?:\\.\\d+)?)");
    /** A condition that is a boolean variable, possibly negated: {@code ${approved}}, {@code ${!approved}}. */
    static final Pattern BOOLEAN_VARIABLE = Pattern.compile("^\\s*\\$\\{\\s*(!|not\\s+)?\\s*([A-Za-z_][\\w]*)\\s*}\\s*$");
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
            values(conditions.item(i).getTextContent(), true, variables);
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
        if (token.startsWith("'") || token.startsWith("\"")) {
            return quoted;
        }
        if ("true".equals(token) || "false".equals(token)) {
            return Boolean.valueOf(token);
        }
        return token.contains(".") ? (Object) Double.valueOf(token) : (Object) Long.valueOf(token);
    }

    /**
     * Runs {@code cases} instances one after another. At every step it completes whatever is waiting (user task,
     * external task, message, due job); when the next element is an exclusive or inclusive gateway it picks the least
     * travelled branch (conditional or default) and sets the variables its conditions read: comparisons with a literal
     * ({@code ==, !=, <, <=, >, >=} and their keyword forms) and boolean variables, true for the chosen branch and false
     * for the others, so successive cases spread over the model.
     */
    public static Map<String, Object> explore(ProcessEngine engine, ProcessDefinition definition, Map<String, Object> initial,
                                              int cases, int maxSteps) {
        BpmnModelInstance model = engine.getRepositoryService().getBpmnModelInstance(definition.getId());
        Map<String, Integer> seen = new HashMap<>();
        Map<String, Integer> stops = new TreeMap<>();
        Map<String, Integer> errors = new TreeMap<>();
        Map<String, String> errorMessages = new TreeMap<>();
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
                Map<String, Object> startVariables = new LinkedHashMap<>(initial);
                chooseAtStart(model, definition.getKey(), seen).forEach(startVariables::putIfAbsent);
                pi = runtime.startProcessInstanceById(definition.getId(), startVariables).getId();
            } catch (RuntimeException e) {
                errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                errorMessages.putIfAbsent(e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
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
                    errorMessages.putIfAbsent(e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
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
        out.put("errorMessages", errorMessages);
        return out;
    }

    /**
     * Values that make a condition true ({@code satisfy}) or false, for the comparisons of a variable with a literal
     * ({@code amount > 1000}, {@code status == 'open'}, {@code approved != true}) and for boolean variables
     * ({@code ${approved}}); values already chosen are kept.
     */
    static void values(String condition, boolean satisfy, Map<String, Object> out) {
        Matcher b = BOOLEAN_VARIABLE.matcher(condition);
        if (b.find()) {
            out.putIfAbsent(b.group(2), b.group(1) == null == satisfy);
            return;
        }
        Matcher m = COMPARISON.matcher(condition);
        while (m.find()) {
            Object v = value(operator(m.group(2)), literal(m.group(3), m.group(4) != null ? m.group(4) : m.group(5)), satisfy);
            if (v != null) {
                out.putIfAbsent(m.group(1), v);
            }
        }
    }

    static String operator(String op) {
        return switch (op) {
            case "eq" -> "==";
            case "ne" -> "!=";
            case "gt" -> ">";
            case "ge" -> ">=";
            case "lt" -> "<";
            case "le" -> "<=";
            default -> op;
        };
    }

    /** A value of the literal's type for which {@code value op literal} is {@code satisfy}; null when there is none. */
    static Object value(String op, Object literal, boolean satisfy) {
        switch (op) {
            case "==":
            case "!=":
                // == true wants the literal, == false another value; != the other way round
                return ("==".equals(op) == satisfy) ? literal : other(literal);
            default:
                if (!(literal instanceof Number n)) {
                    return null;
                }
                boolean greater = op.startsWith(">");
                boolean inclusive = op.endsWith("=");
                // true: on the literal when inclusive, one step beyond it otherwise; false: the mirror image
                int step = satisfy ? (inclusive ? 0 : (greater ? 1 : -1)) : (inclusive ? (greater ? -1 : 1) : 0);
                return n instanceof Double d ? (Object) (d + step) : (Object) (n.longValue() + step);
        }
    }

    static Object other(Object literal) {
        if (literal instanceof Boolean b) {
            return !b;
        }
        if (literal instanceof Long l) {
            return l + 1;
        }
        if (literal instanceof Double d) {
            return d + 1;
        }
        return "__other__";
    }

    /**
     * The sequence flows leaving a node, found through their {@code sourceRef}. {@code FlowNode.getOutgoing()} reads
     * the optional {@code <outgoing>} child elements, which many models (the examples of this project included) leave
     * out.
     */
    static List<SequenceFlow> outgoing(BpmnModelInstance model, FlowNode node) {
        List<SequenceFlow> out = new ArrayList<>();
        for (SequenceFlow f : model.getModelElementsByType(SequenceFlow.class)) {
            if (f.getSource() != null && node.getId().equals(f.getSource().getId())) {
                out.add(f);
            }
        }
        return out;
    }

    /** Variables for the gateways right after the none start events of a process. */
    static Map<String, Object> chooseAtStart(BpmnModelInstance model, String processKey, Map<String, Integer> seen) {
        Map<String, Object> vars = new HashMap<>();
        for (var start : model.getModelElementsByType(org.finos.fluxnova.bpm.model.bpmn.instance.StartEvent.class)) {
            if (start.getParentElement() instanceof org.finos.fluxnova.bpm.model.bpmn.instance.Process p && processKey.equals(p.getId())
                    && start.getEventDefinitions().isEmpty()) {
                choose(model, start.getId(), seen).forEach(vars::putIfAbsent);
            }
        }
        return vars;
    }

    static Map<String, Object> choose(BpmnModelInstance model, String activityId, Map<String, Integer> seen) {
        Map<String, Object> vars = new HashMap<>();
        FlowNode node = model.getModelElementById(activityId);
        if (node == null) {
            return vars;
        }
        List<FlowNode> frontier = new ArrayList<>();
        for (SequenceFlow f : outgoing(model, node)) {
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
                SequenceFlow byDefault = target instanceof ExclusiveGateway x ? x.getDefault()
                        : ((InclusiveGateway) target).getDefault();
                List<SequenceFlow> flows = outgoing(model, target);
                for (SequenceFlow f : flows) {
                    // the conditional branches and the default branch take turns
                    if (f.getConditionExpression() == null && (byDefault == null || !f.getId().equals(byDefault.getId()))) {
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
                // the chosen branch's condition true, every other condition of the gateway false: an exclusive
                // gateway evaluates the conditions in order and needs every variable they read
                if (best.getConditionExpression() != null) {
                    values(best.getConditionExpression().getTextContent(), true, vars);
                }
                for (SequenceFlow f : flows) {
                    if (!f.getId().equals(best.getId()) && f.getConditionExpression() != null) {
                        values(f.getConditionExpression().getTextContent(), false, vars);
                    }
                }
                next.add(best.getTarget());
            }
            frontier = next;
        }
        return vars;
    }
}
