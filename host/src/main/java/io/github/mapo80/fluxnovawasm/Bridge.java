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

import org.finos.fluxnova.bpm.engine.ParseException;
import org.finos.fluxnova.bpm.engine.Problem;
import org.finos.fluxnova.bpm.engine.ProcessEngine;
import org.finos.fluxnova.bpm.engine.ResourceReport;
import org.finos.fluxnova.bpm.engine.history.HistoricActivityInstance;
import org.finos.fluxnova.bpm.engine.history.HistoricVariableInstance;
import org.finos.fluxnova.bpm.engine.impl.util.ClockUtil;
import org.finos.fluxnova.bpm.engine.repository.ProcessDefinition;
import org.finos.fluxnova.bpm.engine.runtime.Job;
import org.finos.fluxnova.bpm.engine.runtime.ProcessInstance;
import org.finos.fluxnova.bpm.engine.task.Task;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The JSON bridge between JavaScript and the engine.
 *
 * <p>One entry point, {@link #call(String)}: a JSON request {@code {"op": "...", ...}} in, a JSON envelope out,
 * either {@code {"ok": true, "result": {...}, "durationMs": n}} or
 * {@code {"ok": false, "error": {"type": "...", "message": "...", "problems": [...]}, "durationMs": n}}.
 * The engine stays alive between calls. {@link #call(String)} never throws.
 *
 * <p>Operations: {@code configure, reset, deploy, validate, startProcess, getState, getTasks, completeTask, getExternalTasks,
 * completeExternalTask, correlateMessage, getClock, setClock, advanceClock, executeDueJobs, getHistory,
 * deleteInstance, batch, makeExecutable, explore}. Variables may be strings, numbers, booleans or null.
 */
public final class Bridge {
    private ProcessEngine engine;
    private EngineFactory.Options options;

    public Bridge() {
        this(new EngineFactory.Options());
    }

    public Bridge(EngineFactory.Options options) {
        this.options = options;
    }

    /** The engine, built on first use. */
    public ProcessEngine engine() {
        if (engine == null) {
            engine = EngineFactory.create(options);
        }
        return engine;
    }

    /** Handles one JSON request and returns the JSON envelope. */
    public String call(String request) {
        return Json.write(handle(request));
    }

    Map<String, Object> handle(String request) {
        long start = System.nanoTime();
        Map<String, Object> envelope = new LinkedHashMap<>();
        try {
            Map<String, Object> req = Json.parseObject(request);
            Object result = dispatch(req);
            envelope.put("ok", true);
            envelope.put("result", result);
        } catch (Throwable failure) {
            envelope.put("ok", false);
            envelope.put("error", describe(failure));
        }
        envelope.put("durationMs", Math.round((System.nanoTime() - start) / 1e4) / 100.0);
        return envelope;
    }

    static Map<String, Object> describe(Throwable failure) {
        Map<String, Object> error = new LinkedHashMap<>();
        if (failure instanceof ParseException parse) {
            error.put("type", "ParseError");
            error.put("message", "The BPMN document cannot be deployed");
            List<Map<String, Object>> problems = new ArrayList<>();
            List<Map<String, Object>> warnings = new ArrayList<>();
            for (ResourceReport report : parse.getResorceReports()) {
                for (Problem p : report.getErrors()) {
                    problems.add(problem(report.getResourceName(), p));
                }
                for (Problem p : report.getWarnings()) {
                    warnings.add(problem(report.getResourceName(), p));
                }
            }
            error.put("problems", problems);
            error.put("warnings", warnings);
            return error;
        }
        error.put("type", failure instanceof BridgeException ? "RequestError" : failure.getClass().getSimpleName());
        error.put("message", String.valueOf(failure.getMessage()));
        return error;
    }

    static Map<String, Object> problem(String resource, Problem p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", p.getMessage());
        m.put("line", p.getLine());
        m.put("column", p.getColumn());
        m.put("elementId", p.getMainElementId());
        m.put("elementIds", p.getElementIds());
        m.put("resource", resource);
        return m;
    }

    /** A malformed request (missing field, wrong type, unknown operation). */
    public static final class BridgeException extends RuntimeException {
        public BridgeException(String message) {
            super(message);
        }
    }

    @SuppressWarnings("unchecked")
    Object dispatch(Map<String, Object> r) throws Exception {
        String op = string(r, "op");
        switch (op) {
            case "reset":
                if (engine != null) {
                    EngineFactory.destroy(engine);
                }
                engine = null;
                ClockUtil.reset();
                engine();
                return Map.of();
            case "configure": {
                // engine options; rebuilds the engine (everything deployed so far is dropped, like reset)
                EngineFactory.Options next = new EngineFactory.Options();
                if (r.get("history") != null) {
                    String h = string(r, "history");
                    if (!List.of("none", "activity", "audit", "full").contains(h)) {
                        throw new BridgeException("history must be one of none, activity, audit, full");
                    }
                    next.history = h;
                }
                if (r.get("enforceHistoryTimeToLive") != null) {
                    next.enforceHistoryTimeToLive = Boolean.TRUE.equals(r.get("enforceHistoryTimeToLive"));
                }
                if (r.get("bpmnOnly") != null) {
                    next.bpmnOnly = Boolean.TRUE.equals(r.get("bpmnOnly"));
                }
                if (engine != null) {
                    EngineFactory.destroy(engine);
                }
                engine = null;
                options = next;
                ClockUtil.reset();
                engine();
                return Map.of("history", options.history, "enforceHistoryTimeToLive", options.enforceHistoryTimeToLive, "bpmnOnly", options.bpmnOnly);
            }
            case "deploy":
                return deploy(r);
            case "validate": {
                Map<String, Object> out = new LinkedHashMap<>();
                try {
                    Map<String, Object> d = deploy(r);
                    out.put("valid", true);
                    out.put("processDefinitions", d.get("processDefinitions"));
                    out.put("problems", List.of());
                    engine().getRepositoryService().deleteDeployment((String) d.get("deploymentId"), true);
                } catch (ParseException e) {
                    out.put("valid", false);
                    out.put("problems", describe(e).get("problems"));
                }
                return out;
            }
            case "startProcess": {
                var runtime = engine().getRuntimeService();
                Map<String, Object> vars = variables(r);
                String businessKey = optionalString(r, "businessKey");
                ProcessInstance pi;
                if (r.get("definitionId") != null) {
                    pi = runtime.startProcessInstanceById(string(r, "definitionId"), businessKey, vars);
                } else {
                    pi = runtime.startProcessInstanceByKey(string(r, "key"), businessKey, vars);
                }
                return state(pi.getId());
            }
            case "getState":
                return state(string(r, "instanceId"));
            case "getTasks": {
                var query = engine().getTaskService().createTaskQuery();
                if (r.get("instanceId") != null) {
                    query = query.processInstanceId(string(r, "instanceId"));
                }
                List<Map<String, Object>> tasks = new ArrayList<>();
                for (Task t : query.orderByTaskCreateTime().asc().list()) {
                    tasks.add(task(t));
                }
                return Map.of("tasks", tasks);
            }
            case "completeTask": {
                String id = string(r, "taskId");
                Task task = engine().getTaskService().createTaskQuery().taskId(id).singleResult();
                if (task == null) {
                    throw new BridgeException("No active task with id " + id);
                }
                engine().getTaskService().complete(id, variables(r));
                return state(task.getProcessInstanceId());
            }
            case "getExternalTasks": {
                var query = engine().getExternalTaskService().createExternalTaskQuery();
                if (r.get("instanceId") != null) {
                    query = query.processInstanceId(string(r, "instanceId"));
                }
                if (r.get("topic") != null) {
                    query = query.topicName(string(r, "topic"));
                }
                List<Map<String, Object>> list = new ArrayList<>();
                for (var x : query.list()) {
                    list.add(externalTask(x));
                }
                return Map.of("externalTasks", list);
            }
            case "completeExternalTask": {
                var service = engine().getExternalTaskService();
                String id = string(r, "externalTaskId");
                var task = service.createExternalTaskQuery().externalTaskId(id).singleResult();
                if (task == null) {
                    throw new BridgeException("No active external task with id " + id);
                }
                String worker = r.get("workerId") == null ? "fluxnova-wasm" : string(r, "workerId");
                service.lock(id, worker, 60_000L);
                service.complete(id, worker, variables(r));
                return state(task.getProcessInstanceId());
            }
            case "correlateMessage": {
                var correlation = engine().getRuntimeService().createMessageCorrelation(string(r, "name")).setVariables(variables(r));
                if (r.get("instanceId") != null) {
                    correlation = correlation.processInstanceId(string(r, "instanceId"));
                }
                if (r.get("businessKey") != null) {
                    correlation = correlation.processInstanceBusinessKey(string(r, "businessKey"));
                }
                var result = correlation.correlateWithResult();
                String instanceId = result.getExecution() != null ? result.getExecution().getProcessInstanceId()
                        : result.getProcessInstance() != null ? result.getProcessInstance().getId() : null;
                return instanceId == null ? Map.of() : state(instanceId);
            }
            case "getClock":
                return clock(0);
            case "setClock": {
                Object t = r.get("time");
                Date date;
                if (t instanceof Number n) {
                    date = new Date(n.longValue());
                } else if (t instanceof String s) {
                    date = Date.from(Instant.parse(s));
                } else if (t == null) {
                    ClockUtil.reset();
                    return clock(0);
                } else {
                    throw new BridgeException("time must be an ISO-8601 string, epoch milliseconds or null");
                }
                ClockUtil.setCurrentTime(date);
                return clock(r.get("executeDueJobs") == Boolean.FALSE ? 0 : executeDueJobs(optionalString(r, "instanceId")));
            }
            case "advanceClock": {
                long ms = number(r, "ms").longValue();
                ClockUtil.setCurrentTime(new Date(ClockUtil.getCurrentTime().getTime() + ms));
                return clock(r.get("executeDueJobs") == Boolean.FALSE ? 0 : executeDueJobs(optionalString(r, "instanceId")));
            }
            case "executeDueJobs":
                return clock(executeDueJobs(optionalString(r, "instanceId")));
            case "getHistory":
                return history(string(r, "instanceId"));
            case "deleteInstance": {
                String id = string(r, "instanceId");
                engine().getRuntimeService().deleteProcessInstance(id, r.get("reason") == null ? "deleted" : string(r, "reason"));
                return state(id);
            }
            case "batch": {
                Object commands = r.get("commands");
                if (!(commands instanceof List)) {
                    throw new BridgeException("batch needs a 'commands' array");
                }
                List<Object> results = new ArrayList<>();
                boolean stopOnError = r.get("stopOnError") != Boolean.FALSE;
                for (Object c : (List<Object>) commands) {
                    if (!(c instanceof Map)) {
                        throw new BridgeException("every batch command must be an object");
                    }
                    Map<String, Object> envelope = handle(Json.write(c));
                    results.add(envelope);
                    if (stopOnError && envelope.get("ok") != Boolean.TRUE) {
                        break;
                    }
                }
                return Map.of("results", results);
            }
            case "makeExecutable":
                return Simulation.makeExecutable(string(r, "xml"));
            case "explore": {
                ProcessDefinition definition = engine().getRepositoryService().getProcessDefinition(string(r, "definitionId"));
                int cases = r.get("cases") == null ? 10 : number(r, "cases").intValue();
                int maxSteps = r.get("maxSteps") == null ? 400 : number(r, "maxSteps").intValue();
                return Simulation.explore(engine(), definition, variables(r), cases, maxSteps);
            }
            default:
                throw new BridgeException("Unknown operation '" + op + "'");
        }
    }

    Map<String, Object> deploy(Map<String, Object> r) {
        String name = r.get("name") == null ? "process.bpmn" : string(r, "name");
        String resource = name.endsWith(".bpmn") || name.endsWith(".bpmn20.xml") ? name : name + ".bpmn";
        byte[] xml = string(r, "xml").getBytes(StandardCharsets.UTF_8);
        String id = engine().getRepositoryService().createDeployment().name(name)
                .addInputStream(resource, new ByteArrayInputStream(xml)).deploy().getId();
        List<Map<String, Object>> definitions = new ArrayList<>();
        for (ProcessDefinition d : engine().getRepositoryService().createProcessDefinitionQuery().deploymentId(id)
                .orderByProcessDefinitionKey().asc().list()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.getId());
            m.put("key", d.getKey());
            m.put("version", d.getVersion());
            m.put("name", d.getName());
            definitions.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deploymentId", id);
        out.put("processDefinitions", definitions);
        return out;
    }

    int executeDueJobs(String instanceId) {
        var management = engine().getManagementService();
        int executed = 0;
        // The job executor is off: due jobs run here, one at a time, earliest due date first.
        for (int round = 0; round < 10_000; round++) {
            var query = management.createJobQuery().executable();
            if (instanceId != null) {
                query = query.processInstanceId(instanceId);
            }
            List<Job> due = new ArrayList<>(query.list());
            if (due.isEmpty()) {
                break;
            }
            due.sort(Comparator.comparing(Job::getDuedate, Comparator.nullsFirst(Comparator.naturalOrder())));
            management.executeJob(due.get(0).getId());
            executed++;
        }
        return executed;
    }

    static Map<String, Object> clock(int executed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("time", ClockUtil.getCurrentTime().toInstant().toString());
        m.put("executedJobs", executed);
        return m;
    }

    Map<String, Object> state(String instanceId) {
        ProcessEngine e = engine();
        Map<String, Object> s = new LinkedHashMap<>();
        ProcessInstance pi = e.getRuntimeService().createProcessInstanceQuery().processInstanceId(instanceId).singleResult();
        s.put("instanceId", instanceId);
        s.put("ended", pi == null);
        s.put("activeActivityIds", pi == null ? List.of() : e.getRuntimeService().getActiveActivityIds(instanceId).stream().sorted().toList());
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (Task t : e.getTaskService().createTaskQuery().processInstanceId(instanceId).orderByTaskCreateTime().asc().list()) {
            tasks.add(task(t));
        }
        s.put("tasks", tasks);
        List<Map<String, Object>> external = new ArrayList<>();
        for (var x : e.getExternalTaskService().createExternalTaskQuery().processInstanceId(instanceId).list()) {
            external.add(externalTask(x));
        }
        s.put("externalTasks", external);
        List<Map<String, Object>> messages = new ArrayList<>();
        for (var m : e.getRuntimeService().createEventSubscriptionQuery().processInstanceId(instanceId).eventType("message").list()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("name", m.getEventName());
            x.put("activityId", m.getActivityId());
            messages.add(x);
        }
        s.put("messageSubscriptions", messages);
        List<Map<String, Object>> timers = new ArrayList<>();
        for (Job j : e.getManagementService().createJobQuery().processInstanceId(instanceId).timers().list()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", j.getId());
            x.put("dueDate", j.getDuedate());
            timers.add(x);
        }
        s.put("timers", timers);
        return s;
    }

    static Map<String, Object> task(Task t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("key", t.getTaskDefinitionKey());
        m.put("name", t.getName());
        m.put("instanceId", t.getProcessInstanceId());
        m.put("assignee", t.getAssignee());
        return m;
    }

    static Map<String, Object> externalTask(org.finos.fluxnova.bpm.engine.externaltask.ExternalTask x) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", x.getId());
        m.put("activityId", x.getActivityId());
        m.put("topic", x.getTopicName());
        m.put("instanceId", x.getProcessInstanceId());
        return m;
    }

    Map<String, Object> history(String instanceId) {
        var h = engine().getHistoryService();
        List<Map<String, Object>> activities = new ArrayList<>();
        for (HistoricActivityInstance a : h.createHistoricActivityInstanceQuery().processInstanceId(instanceId)
                .orderPartiallyByOccurrence().asc().list()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("activityId", a.getActivityId());
            m.put("type", a.getActivityType());
            m.put("name", a.getActivityName());
            m.put("startTime", a.getStartTime());
            m.put("endTime", a.getEndTime());
            m.put("canceled", a.isCanceled());
            activities.add(m);
        }
        Map<String, Object> variables = new LinkedHashMap<>();
        for (HistoricVariableInstance v : h.createHistoricVariableInstanceQuery().processInstanceId(instanceId)
                .orderByVariableName().asc().list()) {
            variables.put(v.getName(), plain(v.getValue()));
        }
        var hp = h.createHistoricProcessInstanceQuery().processInstanceId(instanceId).singleResult();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("state", hp == null ? null : hp.getState());
        out.put("activities", activities);
        out.put("variables", variables);
        return out;
    }

    static Object plain(Object v) {
        if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean || v instanceof Date) {
            return v;
        }
        return String.valueOf(v);
    }

    static String string(Map<String, Object> r, String key) {
        Object v = r.get(key);
        if (!(v instanceof String s)) {
            throw new BridgeException("Field '" + key + "' must be a string");
        }
        return s;
    }

    static String optionalString(Map<String, Object> r, String key) {
        return r.get(key) == null ? null : string(r, key);
    }

    static Number number(Map<String, Object> r, String key) {
        Object v = r.get(key);
        if (!(v instanceof Number n)) {
            throw new BridgeException("Field '" + key + "' must be a number");
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> variables(Map<String, Object> r) {
        Object v = r.get("variables");
        if (v == null) {
            return new LinkedHashMap<>();
        }
        if (!(v instanceof Map)) {
            throw new BridgeException("Field 'variables' must be an object");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet()) {
            Object x = e.getValue();
            if (x instanceof Map || x instanceof List) {
                throw new BridgeException("Variable '" + e.getKey() + "': only strings, numbers, booleans and null are supported");
            }
            out.put(e.getKey(), x);
        }
        return out;
    }
}
