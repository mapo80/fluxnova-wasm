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
package io.github.mapo80.fluxnovawasm.suite;

import org.finos.fluxnova.bpm.engine.ProcessEngine;
import org.finos.fluxnova.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.finos.fluxnova.bpm.engine.impl.cfg.StandaloneInMemProcessEngineConfiguration;
import org.finos.fluxnova.bpm.engine.impl.util.ClockUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs test classes of the Fluxnova engine test suite (the published {@code fluxnova-engine-<version>-tests.jar})
 * without the JUnit Platform launcher, so that the same runner works on a JVM and inside the WebAssembly image.
 *
 * <p>For every {@code @Test} method: new instance, {@code @RegisterExtension} before-each callbacks,
 * {@code @BeforeEach} methods (superclass first), the test, {@code @AfterEach} methods, after-each callbacks in reverse
 * order. {@code @Disabled} tests are skipped; tests aborted by an assumption are reported as skipped.
 *
 * <p>The shared engine is the one the suite's {@code camunda.cfg.xml} describes, built programmatically (parsing
 * that file needs Spring) and installed as the suite's cached engine.
 *
 * <p>Every exception that leaves an engine command (what a test that expects an exception receives from the engine) is
 * recorded by a command interceptor at the top of the shared engine's chain, so that the JVM and WebAssembly runs can be
 * compared on the type of the exceptions raised, not only on the test outcome.
 *
 * <p>Output: one JSON line per test ({@code {"class","method","status","millis","message","thrown"}}, {@code thrown}
 * being the exception types that left engine commands, in order, separated by {@code ;}) and a summary line.
 * Usage: {@code SuiteRunner [class-list resource or file]} (default: the {@code suite-classes.txt} resource).
 */
public final class SuiteRunner {
    private SuiteRunner() {
    }

    public static void main(String[] args) throws Exception {
        List<String> classes = readClassList(args.length > 0 ? args[0] : "suite-classes.txt");
        String filter = args.length > 1 ? args[1] : null;
        installSharedEngine();
        Map<String, Integer> totals = new LinkedHashMap<>();
        for (String status : List.of("passed", "failed", "skipped", "error")) {
            totals.put(status, 0);
        }
        long start = System.nanoTime();
        for (String name : classes) {
            if (filter != null && !name.contains(filter)) {
                continue;
            }
            Class<?> testClass;
            try {
                testClass = Class.forName(name);
            } catch (Throwable e) {
                print(name, "<class>", "error", 0, "cannot load class: " + e, "");
                totals.merge("error", 1, Integer::sum);
                continue;
            }
            if (Modifier.isAbstract(testClass.getModifiers())) {
                continue;
            }
            for (Method m : testMethods(testClass)) {
                String status = runOne(testClass, m);
                totals.merge(status, 1, Integer::sum);
            }
        }
        System.out.println("{\"summary\":" + json(totals) + ",\"elapsedMs\":" + Math.round((System.nanoTime() - start) / 1e6) + "}");
    }

    static List<String> readClassList(String location) throws Exception {
        InputStream in = SuiteRunner.class.getClassLoader().getResourceAsStream(location);
        if (in == null) {
            in = new java.io.FileInputStream(location);
        }
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                line = line.strip();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    out.add(line.split("\\s+")[0]);
                }
            }
        }
        return out;
    }

    /** The engine of the suite's camunda.cfg.xml, installed where ProvidedProcessEngineRule looks for it. */
    static void installSharedEngine() throws Exception {
        StandaloneInMemProcessEngineConfiguration c = new StandaloneInMemProcessEngineConfiguration();
        c.setJdbcUrl("jdbc:h2:mem:fluxnova-suite;DB_CLOSE_DELAY=1000;LOCK_TIMEOUT=10000");
        c.setJdbcDriver("org.h2.Driver");
        c.setJdbcUsername("sa");
        c.setJdbcPassword("");
        c.setDatabaseSchemaUpdate("true");
        c.setBeans(new java.util.HashMap<>());
        c.setJobExecutorActivate(false);
        c.setBpmnStacktraceVerbose(false);
        ((ProcessEngineConfigurationImpl) c).setDbMetricsReporterActivate(false);
        ((ProcessEngineConfigurationImpl) c).setTaskMetricsEnabled(false);
        c.setHistory("full");
        c.setAuthorizationCheckRevokes("auto");
        c.setJdbcBatchProcessing(true);
        c.setEnforceHistoryTimeToLive(false);
        ((ProcessEngineConfigurationImpl) c).setCustomPreCommandInterceptorsTxRequired(new ArrayList<>(List.of(new Recorder())));
        ((ProcessEngineConfigurationImpl) c).setCustomPreCommandInterceptorsTxRequiresNew(new ArrayList<>(List.of(new Recorder())));
        ProcessEngine engine = c.buildProcessEngine();
        Class<?> rule = Class.forName("org.finos.fluxnova.bpm.engine.test.util.ProvidedProcessEngineRule");
        Field cached = rule.getDeclaredField("cachedProcessEngine");
        cached.setAccessible(true);
        cached.set(null, engine);
    }

    /** The exception types that left engine commands during the current test. */
    static final List<String> THROWN = new ArrayList<>();

    /** Records every exception leaving a command (the outermost one, and nested commands too, in order). */
    static final class Recorder extends org.finos.fluxnova.bpm.engine.impl.interceptor.CommandInterceptor {
        @Override
        public <T> T execute(org.finos.fluxnova.bpm.engine.impl.interceptor.Command<T> command) {
            try {
                return next.execute(command);
            } catch (RuntimeException | Error e) {
                THROWN.add(e.getClass().getName());
                throw e;
            }
        }
    }

    static List<Method> testMethods(Class<?> c) {
        List<Method> out = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.isAnnotationPresent(Test.class) && out.stream().noneMatch(x -> x.getName().equals(m.getName()))) {
                    out.add(m);
                }
            }
        }
        out.sort(Comparator.comparing(Method::getName));
        return out;
    }

    static List<Method> lifecycle(Class<?> c, Class<? extends java.lang.annotation.Annotation> annotation, boolean superFirst) {
        List<Class<?>> chain = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            chain.add(k);
        }
        if (superFirst) {
            Collections.reverse(chain);
        }
        List<Method> out = new ArrayList<>();
        for (Class<?> k : chain) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.isAnnotationPresent(annotation) && !Modifier.isStatic(m.getModifiers())) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    static List<Object> extensions(Object instance) throws IllegalAccessException {
        List<Class<?>> chain = new ArrayList<>();
        for (Class<?> k = instance.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            chain.add(k);
        }
        Collections.reverse(chain);
        List<Object> out = new ArrayList<>();
        for (Class<?> k : chain) {
            for (Field f : k.getDeclaredFields()) {
                if (f.isAnnotationPresent(RegisterExtension.class)) {
                    f.setAccessible(true);
                    Object value = f.get(Modifier.isStatic(f.getModifiers()) ? null : instance);
                    if (value != null) {
                        out.add(value);
                    }
                }
            }
        }
        return out;
    }

    static String runOne(Class<?> testClass, Method method) {
        long t = System.nanoTime();
        if (method.isAnnotationPresent(Disabled.class) || testClass.isAnnotationPresent(Disabled.class)) {
            print(testClass.getName(), method.getName(), "skipped", 0, "@Disabled", "");
            return "skipped";
        }
        String status = "passed";
        String message = null;
        THROWN.clear();
        Object instance = null;
        MinimalExtensionContext context = null;
        List<Object> extensions = List.of();
        try {
            instance = testClass.getDeclaredConstructor().newInstance();
            context = new MinimalExtensionContext(testClass, method, instance);
            extensions = extensions(instance);
            for (Object e : extensions) {
                if (e instanceof BeforeEachCallback b) {
                    b.beforeEach(context);
                }
            }
            for (Method m : lifecycle(testClass, BeforeEach.class, true)) {
                invoke(m, instance);
            }
            method.setAccessible(true);
            invoke(method, instance);
        } catch (Throwable failure) {
            status = classify(failure);
            message = describe(failure);
            if (context != null) {
                context.executionException = failure;
            }
        }
        if (instance != null) {
            try {
                for (Method m : lifecycle(testClass, AfterEach.class, false)) {
                    invoke(m, instance);
                }
            } catch (Throwable failure) {
                if ("passed".equals(status)) {
                    status = classify(failure);
                    message = "@AfterEach: " + describe(failure);
                }
            }
            for (int i = extensions.size() - 1; i >= 0; i--) {
                if (extensions.get(i) instanceof AfterEachCallback a) {
                    try {
                        a.afterEach(context);
                    } catch (Throwable failure) {
                        if ("passed".equals(status)) {
                            status = classify(failure);
                            message = "afterEach: " + describe(failure);
                        }
                    }
                }
            }
        }
        ClockUtil.reset();
        print(testClass.getName(), method.getName(), status, Math.round((System.nanoTime() - t) / 1e6), message, String.join(";", THROWN));
        return status;
    }

    static void invoke(Method m, Object instance) throws Throwable {
        m.setAccessible(true);
        try {
            m.invoke(instance);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    static String classify(Throwable failure) {
        String type = failure.getClass().getName();
        if (type.equals("org.opentest4j.TestAbortedException") || type.endsWith("AssumptionViolatedException")) {
            return "skipped";
        }
        return "failed";
    }

    static String describe(Throwable failure) {
        StringBuilder b = new StringBuilder();
        for (Throwable t = failure; t != null && b.length() < 600; t = t.getCause()) {
            if (b.length() > 0) {
                b.append(" <- ");
            }
            b.append(t.getClass().getName()).append(": ").append(t.getMessage());
            if (t.getCause() == t) {
                break;
            }
        }
        return b.length() > 600 ? b.substring(0, 600) : b.toString();
    }

    static void print(String className, String method, String status, long millis, String message, String thrown) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("class", className);
        m.put("method", method);
        m.put("status", status);
        m.put("millis", millis);
        m.put("message", message);
        m.put("thrown", thrown);
        System.out.println(json(m));
    }

    static String json(Map<String, ?> map) {
        StringBuilder b = new StringBuilder("{");
        for (var e : map.entrySet()) {
            if (b.length() > 1) {
                b.append(',');
            }
            b.append(quote(e.getKey())).append(':');
            Object v = e.getValue();
            b.append(v == null ? "null" : v instanceof Number ? v.toString() : quote(String.valueOf(v)));
        }
        return b.append('}').toString();
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        b.append(String.format("\\u%04x", (int) ch));
                    } else {
                        b.append(ch);
                    }
                }
            }
        }
        return b.append('"').toString();
    }
}
