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

import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.finos.fluxnova.bpm.engine.ProcessEngine;
import org.finos.fluxnova.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.finos.fluxnova.bpm.engine.impl.el.JuelExpressionManager;
import org.finos.fluxnova.bpm.engine.impl.interceptor.SessionFactory;
import org.finos.fluxnova.bpm.engine.impl.persistence.GenericManagerFactory;
import org.finos.fluxnova.bpm.engine.variable.type.PrimitiveValueType;
import org.finos.fluxnova.bpm.engine.variable.type.ValueType;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Maintainer tool: every place where the engine reaches a class by reflection, grouped in families, each one derived
 * from the engine's own code (class hierarchy, configuration, MyBatis mappings, expression functions, jar contents)
 * rather than from a hand-written list or from what a recorded run happened to execute.
 *
 * <p>A closed-world WebAssembly image only keeps the reflective access that the reachability metadata declares. The
 * tracing agent records what the recorded runs executed; a path it never saw (an error that is rare, an expression
 * calling a method nobody called before) then fails with a different error than on the JVM. The families below close
 * those paths by construction:
 *
 * <ul>
 *   <li>{@code exceptions}: every exception class of the engine jars, with its constructors (EnsureUtil and
 *   ReflectUtil create the engine's exceptions from their class and a message);</li>
 *   <li>{@code loggers}: every logger class (BaseLogger.createLogger instantiates them by class);</li>
 *   <li>{@code managers}: the session classes of the configured GenericManagerFactory instances and every manager
 *   class (GenericManagerFactory instantiates them by class, on first use);</li>
 *   <li>{@code delegates}: classes a BPMN document can name in {@code class} or {@code formHandlerClass} attributes
 *   (ClassDelegateUtil, BpmnParse, DelegateFormFieldValidator instantiate them by name);</li>
 *   <li>{@code mybatis}: every type the MyBatis mappings read or write (properties through getters and setters);</li>
 *   <li>{@code queries}: the parameter objects of the dynamic SQL (queries and their nested values), read through OGNL
 *   and the MyBatis reflector;</li>
 *   <li>{@code expressions}: what an expression can call through the bean resolver: the expression functions, the
 *   variable value types, the variable scopes (execution, task, ...) and the types their public methods return;</li>
 *   <li>{@code serialization}: the classes the Java serializer of object variables writes and reads;</li>
 *   <li>{@code services}: the providers of the engine jars' META-INF/services (ServiceLoader);</li>
 *   <li>{@code resources}: every resource and resource bundle of the engine jars (schemas, H2 scripts, messages), the
 *   time zone data and messages of joda-time (cycle timers and {@code dateTime()} read them by name), and the Scala
 *   runtime's {@code library.properties}.</li>
 * </ul>
 *
 * <p>{@link #metadata()} prints them as reachability metadata (merged into native/engine/); {@link #inventory()}
 * lists them for the probe ({@code Bridge} operation {@code probeReflection}) and the metadata check
 * ({@link #check(String)}).
 */
final class ReflectionFamilies {
    /** Jars whose classes and resources are the engine's (the rest of the class path is libraries and this host). */
    private static final Pattern ENGINE_JAR = Pattern.compile("(fluxnova-(?!wasm-).*|feel-engine-.*)\\.jar");
    /** Database scripts: only the H2 ones are read (the engine creates its schema with them); liquibase is not used. */
    private static final Pattern DATABASE_SCRIPT = Pattern.compile("org/finos/fluxnova/bpm/engine/db/[^/]+/.*");

    /** One family: its name and its types, each with the metadata flags it needs. */
    record Family(String name, Map<String, Set<String>> types) {
        Family(String name) {
            this(name, new TreeMap<>());
        }

        void add(Class<?> type, String... flags) {
            Set<String> f = types.computeIfAbsent(type.getName(), k -> new TreeSet<>());
            f.addAll(List.of(flags));
        }
    }

    static final String[] CONSTRUCTORS = {"allDeclaredConstructors", "allPublicConstructors"};
    static final String[] ALL_MEMBERS = {"allDeclaredConstructors", "allPublicConstructors", "allDeclaredMethods",
        "allPublicMethods", "allDeclaredFields", "allPublicFields"};
    static final String[] PUBLIC_METHODS = {"allPublicMethods"};

    private final List<String> engineClasses = new ArrayList<>();
    private final List<String> resources = new ArrayList<>();
    private final List<String> libraryClasses = new ArrayList<>();
    private boolean expandAll;
    private final Map<String, List<String>> serviceProviders = new TreeMap<>();
    private final Map<String, Class<?>> loaded = new LinkedHashMap<>();

    private ReflectionFamilies() throws IOException {
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            File jar = new File(entry);
            boolean joda = jar.getName().startsWith("joda-time-");
            if (!jar.isFile() || !(joda || ENGINE_JAR.matcher(jar.getName()).matches())) {
                continue;
            }
            try (ZipFile zip = new ZipFile(jar)) {
                for (ZipEntry e : java.util.Collections.list(zip.entries())) {
                    String name = e.getName();
                    if (e.isDirectory()) {
                        continue;
                    }
                    if (joda) {
                        // the time zone data that joda-time reads by name (dateTime() in expressions); its classes are
                        // candidates for the serialization family (a DateTime stored as an object variable)
                        if (name.startsWith("org/joda/time/tz/data/") || name.matches("org/joda/time/format/messages.*\\.properties")) {
                            resources.add(name);
                        } else if (name.endsWith(".class") && !name.contains("-")) {
                            libraryClasses.add(name.substring(0, name.length() - 6).replace('/', '.'));
                        }
                    } else if (name.endsWith(".class")) {
                        if (!name.contains("-") && !name.startsWith("META-INF/")) {
                            engineClasses.add(name.substring(0, name.length() - 6).replace('/', '.'));
                        }
                    } else if (name.startsWith("META-INF/services/")) {
                        String service = name.substring("META-INF/services/".length());
                        try (InputStream in = zip.getInputStream(e)) {
                            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                                String provider = line.replaceAll("#.*", "").trim();
                                if (!provider.isEmpty()) {
                                    serviceProviders.computeIfAbsent(service, k -> new ArrayList<>()).add(provider);
                                }
                            }
                        }
                    } else if (name.equals("library.properties")) {
                        // read by name by the Scala runtime shaded into the FEEL engine
                        resources.add(name);
                    } else if ((name.startsWith("org/finos/fluxnova/") || name.startsWith("fluxnovajar/"))
                            && !(DATABASE_SCRIPT.matcher(name).matches() && (!name.contains(".h2.") || name.contains("/liquibase/")))) {
                        resources.add(name);
                    }
                }
            }
        }
        java.util.Collections.sort(engineClasses);
        java.util.Collections.sort(resources);
    }

    /** Loads a class without initializing it; null when it does not link on this class path. */
    private Class<?> load(String name) {
        if (loaded.containsKey(name)) {
            return loaded.get(name);
        }
        Class<?> c = null;
        try {
            c = Class.forName(name, false, ReflectionFamilies.class.getClassLoader());
            // classes whose members name types missing from the class path cannot be registered
            c.getDeclaredMethods();
            c.getDeclaredFields();
            c.getDeclaredConstructors();
        } catch (Throwable t) {
            c = null;
        }
        loaded.put(name, c);
        return c;
    }

    private List<Class<?>> engineClasses(Predicate<Class<?>> filter) {
        List<Class<?>> out = new ArrayList<>();
        for (String name : engineClasses) {
            Class<?> c = load(name);
            if (c != null && filter.test(c)) {
                out.add(c);
            }
        }
        return out;
    }

    private static boolean concrete(Class<?> c) {
        return !c.isInterface() && !Modifier.isAbstract(c.getModifiers());
    }

    private static boolean hasNoArgConstructor(Class<?> c) {
        try {
            c.getDeclaredConstructor();
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /** All families, computed from the class path and from an engine built with the default options. */
    static List<Family> compute() throws Exception {
        ReflectionFamilies r = new ReflectionFamilies();
        ProcessEngine engine = EngineFactory.create(new EngineFactory.Options());
        try {
            return r.families((ProcessEngineConfigurationImpl) engine.getProcessEngineConfiguration());
        } finally {
            EngineFactory.destroy(engine);
        }
    }

    private List<Family> families(ProcessEngineConfigurationImpl configuration) throws Exception {
        List<Family> out = new ArrayList<>();

        Family exceptions = new Family("exceptions");
        for (Class<?> c : engineClasses(c -> Throwable.class.isAssignableFrom(c) && concrete(c))) {
            exceptions.add(c, CONSTRUCTORS);
        }
        out.add(exceptions);

        Family loggers = new Family("loggers");
        Class<?> baseLogger = Class.forName("org.finos.fluxnova.commons.logging.BaseLogger");
        for (Class<?> c : engineClasses(c -> baseLogger.isAssignableFrom(c) && concrete(c))) {
            loggers.add(c, CONSTRUCTORS);
        }
        out.add(loggers);

        Family managers = new Family("managers");
        for (SessionFactory f : configuration.getSessionFactories().values()) {
            if (f instanceof GenericManagerFactory g) {
                managers.add(g.getSessionType(), CONSTRUCTORS);
            }
        }
        Class<?> session = org.finos.fluxnova.bpm.engine.impl.interceptor.Session.class;
        for (Class<?> c : engineClasses(c -> session.isAssignableFrom(c) && concrete(c) && hasNoArgConstructor(c))) {
            managers.add(c, CONSTRUCTORS);
        }
        out.add(managers);

        Family delegates = new Family("delegates");
        List<Class<?>> named = new ArrayList<>();
        for (String n : List.of("org.finos.fluxnova.bpm.engine.delegate.JavaDelegate",
                "org.finos.fluxnova.bpm.engine.delegate.ExecutionListener",
                "org.finos.fluxnova.bpm.engine.delegate.TaskListener",
                "org.finos.fluxnova.bpm.engine.delegate.CaseExecutionListener",
                "org.finos.fluxnova.bpm.engine.delegate.CaseVariableListener",
                "org.finos.fluxnova.bpm.engine.impl.pvm.delegate.ActivityBehavior",
                "org.finos.fluxnova.bpm.engine.impl.form.handler.StartFormHandler",
                "org.finos.fluxnova.bpm.engine.impl.form.handler.TaskFormHandler",
                "org.finos.fluxnova.bpm.engine.impl.form.validator.FormFieldValidator")) {
            named.add(Class.forName(n));
        }
        for (Class<?> c : engineClasses(c -> concrete(c) && Modifier.isPublic(c.getModifiers()) && hasNoArgConstructor(c)
                && named.stream().anyMatch(i -> i.isAssignableFrom(c)))) {
            delegates.add(c, "allDeclaredConstructors", "allPublicConstructors", "allDeclaredFields", "allPublicMethods");
        }
        out.add(delegates);

        Family mybatis = new Family("mybatis");
        org.apache.ibatis.session.Configuration mappings = PrebuiltMappings.CONFIGURATION;
        for (Object o : new ArrayList<>(mappings.getMappedStatements())) {
            if (o instanceof MappedStatement ms) {
                addWithSuperclasses(mybatis, ms.getParameterMap().getType());
                for (ParameterMapping p : ms.getParameterMap().getParameterMappings()) {
                    addWithSuperclasses(mybatis, p.getJavaType());
                }
                for (ResultMap rm : ms.getResultMaps()) {
                    addResultMap(mybatis, rm);
                }
            }
        }
        for (Object o : new ArrayList<>(mappings.getResultMaps())) {
            if (o instanceof ResultMap rm) {
                addResultMap(mybatis, rm);
            }
        }
        out.add(mybatis);

        // the parameter objects of the dynamic SQL and everything reachable from their properties
        Family queries = new Family("queries");
        List<Class<?>> roots = new ArrayList<>();
        Class<?> abstractQuery = Class.forName("org.finos.fluxnova.bpm.engine.impl.AbstractQuery");
        Class<?> listQuery = Class.forName("org.finos.fluxnova.bpm.engine.impl.db.ListQueryParameterObject");
        roots.addAll(engineClasses(c -> abstractQuery.isAssignableFrom(c) || listQuery.isAssignableFrom(c)));
        // entities are not followed: the mybatis family already covers what the mappings read of them
        Set<Class<?>> entities = new java.util.HashSet<>();
        for (String t : mybatis.types().keySet()) {
            entities.add(Class.forName(t, false, ReflectionFamilies.class.getClassLoader()));
        }
        for (Class<?> c : closure(roots, t -> t.getName().startsWith("org.finos.fluxnova.bpm.engine."), true, entities)) {
            addWithSuperclasses(queries, c);
        }
        out.add(queries);

        // what an expression can reach through the bean resolver
        Family expressions = new Family("expressions");
        List<Class<?>> el = new ArrayList<>();
        el.add(Object.class);
        JuelExpressionManager expressionManager = (JuelExpressionManager) configuration.getExpressionManager();
        Field functionsField = JuelExpressionManager.class.getDeclaredField("functions");
        functionsField.setAccessible(true);
        for (Object m : ((Map<?, ?>) functionsField.get(expressionManager)).values()) {
            el.add(((Method) m).getDeclaringClass());
            el.add(((Method) m).getReturnType());
        }
        for (Field f : ValueType.class.getFields()) {
            if (f.get(null) instanceof PrimitiveValueType p && p.getJavaType() != null && !p.getJavaType().isArray()) {
                el.add(p.getJavaType());
            }
        }
        Class<?> variableScope = org.finos.fluxnova.bpm.engine.delegate.VariableScope.class;
        el.addAll(engineClasses(c -> variableScope.isAssignableFrom(c) && concrete(c)));
        el.add(Class.forName("org.finos.fluxnova.bpm.engine.variable.impl.VariableMapImpl"));
        el.addAll(JDK_CONTAINERS);
        // every engine interface an expression can reach brings its implementations, behaviour interfaces included:
        // the object behind a value is an implementation (the engine services reached from an execution, the query
        // they create). Limiting this to property interfaces saves 1.2 MB and breaks such expressions (measured, see
        // docs/performance.md).
        expandAll = true;
        Set<Class<?>> elTypes = closure(el, ReflectionFamilies::expressionVisible, false, Set.of());
        expandAll = false;
        for (Class<?> c : elTypes) {
            // the bean resolver lists the public methods of the class, inherited ones included
            for (Class<?> s : supertypes(c)) {
                expressions.add(s, PUBLIC_METHODS);
            }
        }
        out.add(expressions);

        // Java serialization of object variables (an expression result such as a map of variables, a list)
        Family serialization = new Family("serialization");
        List<Class<?>> serial = new ArrayList<>();
        for (Class<?> c : elTypes) {
            if (Serializable.class.isAssignableFrom(c) && concrete(c) && !c.isEnum() && !Throwable.class.isAssignableFrom(c)) {
                serial.add(c);
            }
        }
        serial.addAll(engineClasses(c -> c.getName().startsWith("org.finos.fluxnova.bpm.engine.variable.")
                && Serializable.class.isAssignableFrom(c) && concrete(c)));
        for (Class<?> c : serializableClosure(serial)) {
            serialization.add(c, "serializable");
        }
        out.add(serialization);

        Family services = new Family("services");
        for (Map.Entry<String, List<String>> e : serviceProviders.entrySet()) {
            if (load(e.getKey()) == null) {
                continue; // a service of a library that is not part of the engine (JUnit, Servlet)
            }
            for (String provider : e.getValue()) {
                Class<?> c = load(provider);
                if (c != null) {
                    services.add(c, CONSTRUCTORS);
                }
            }
        }
        out.add(services);
        return out;
    }

    private static final List<Class<?>> JDK_CONTAINERS = List.of(java.util.ArrayList.class, java.util.LinkedList.class,
            java.util.HashMap.class, java.util.LinkedHashMap.class, java.util.TreeMap.class, java.util.HashSet.class,
            java.util.LinkedHashSet.class, java.util.TreeSet.class, java.util.List.class, java.util.Map.class,
            java.util.Set.class, java.util.Collection.class, java.util.Map.Entry.class, java.util.Iterator.class);

    /** Types an expression can hold and call methods on: engine types, values, dates, collections. */
    private static boolean expressionVisible(Class<?> c) {
        String n = c.getName();
        if (c.isPrimitive() || c.isArray() || c.isAnonymousClass() || c.isSynthetic()) {
            return false;
        }
        if (n.startsWith("org.finos.fluxnova.bpm.engine.") || n.startsWith("org.joda.time.")) {
            return true;
        }
        return c == Object.class || c == String.class || c == Boolean.class || c == Character.class
                || Number.class.isAssignableFrom(c) && n.startsWith("java.") || c == java.util.Date.class
                || JDK_CONTAINERS.contains(c);
    }

    /**
     * The types reachable from the roots through public method return types (and their type arguments); with
     * {@code properties}, through getters and non-transient fields only. Interfaces of the engine that only describe
     * properties (getters, such as a typed value) bring their implementations in the engine jars; behaviour
     * interfaces (a command, a service) only for the expression family ({@code expandAll}), because following
     * them from query properties reaches every command of the engine. The types in {@code stop} are kept but not
     * followed.
     */
    private Set<Class<?>> closure(List<Class<?>> roots, Predicate<Class<?>> keep, boolean properties, Set<Class<?>> stop) {
        Set<Class<?>> seen = new java.util.LinkedHashSet<>();
        Deque<Class<?>> todo = new ArrayDeque<>();
        for (Class<?> c : roots) {
            if (c != null && seen.add(c)) {
                todo.add(c);
            }
        }
        Map<Class<?>, List<Class<?>>> implementations = new LinkedHashMap<>();
        while (!todo.isEmpty()) {
            Class<?> c = todo.poll();
            List<Type> next = new ArrayList<>();
            try {
                for (Method m : c.getMethods()) {
                    // properties (OGNL, MyBatis) are read through getters; expressions call any public method
                    if (!properties || m.getParameterCount() == 0 && (m.getName().startsWith("get") || m.getName().startsWith("is"))) {
                        next.add(m.getGenericReturnType());
                    }
                }
                if (properties) {
                    // the MyBatis reflector also reads fields that have no getter (not the transient command context)
                    for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                        for (Field f : k.getDeclaredFields()) {
                            if (!Modifier.isStatic(f.getModifiers()) && !Modifier.isTransient(f.getModifiers())) {
                                next.add(f.getGenericType());
                            }
                        }
                    }
                }
            } catch (Throwable linkage) {
                continue;
            }
            List<Class<?>> found = new ArrayList<>();
            for (Type t : next) {
                collect(t, found);
            }
            if (c.isInterface() && c.getName().startsWith("org.finos.fluxnova.") && (propertyInterface(c) || expandAll)) {
                found.addAll(implementations.computeIfAbsent(c, i -> engineClasses(k -> i.isAssignableFrom(k) && !k.isInterface())));
            }
            if (stop.contains(c)) {
                continue;
            }
            for (Class<?> f : found) {
                if (keep.test(f) && load(f.getName()) != null && seen.add(f)) {
                    todo.add(f);
                }
            }
        }
        return seen;
    }

    private static Set<Class<?>> supertypes(Class<?> c) {
        Set<Class<?>> out = new java.util.LinkedHashSet<>();
        Deque<Class<?>> todo = new ArrayDeque<>(List.of(c));
        while (!todo.isEmpty()) {
            Class<?> k = todo.poll();
            if (out.add(k)) {
                if (k.getSuperclass() != null) {
                    todo.add(k.getSuperclass());
                }
                todo.addAll(List.of(k.getInterfaces()));
            }
        }
        return out;
    }

    /** An interface whose methods are all getters. */
    private static boolean propertyInterface(Class<?> c) {
        for (Method m : c.getMethods()) {
            if (m.getDeclaringClass() != Object.class && !m.isDefault() && !Modifier.isStatic(m.getModifiers())
                    && (m.getParameterCount() != 0 || !(m.getName().startsWith("get") || m.getName().startsWith("is")))) {
                return false;
            }
        }
        return true;
    }

    private static void collect(Type t, List<Class<?>> out) {
        if (t instanceof Class<?> c) {
            while (c.isArray()) {
                c = c.getComponentType();
            }
            out.add(c);
        } else if (t instanceof ParameterizedType p) {
            collect(p.getRawType(), out);
            for (Type a : p.getActualTypeArguments()) {
                collect(a, out);
            }
        } else if (t instanceof java.lang.reflect.GenericArrayType g) {
            collect(g.getGenericComponentType(), out);
        }
    }

    private final Map<Class<?>, List<Class<?>>> serializableImplementations = new LinkedHashMap<>();

    /** The concrete serializable classes a field of an abstract type can hold: JDK containers, engine, joda-time. */
    private List<Class<?>> serializableImplementations(Class<?> type) {
        return serializableImplementations.computeIfAbsent(type, t -> {
            List<Class<?>> out = new ArrayList<>();
            for (Class<?> impl : JDK_CONTAINERS) {
                if (t.isAssignableFrom(impl) && concrete(impl)) {
                    out.add(impl);
                }
            }
            if (t.getName().startsWith("org.finos.fluxnova.") || t.getName().startsWith("org.joda.time.")) {
                List<String> names = new ArrayList<>(engineClasses);
                names.addAll(libraryClasses);
                for (String n : names) {
                    Class<?> k = load(n);
                    if (k != null && t.isAssignableFrom(k) && concrete(k) && Serializable.class.isAssignableFrom(k)) {
                        out.add(k);
                    }
                }
            }
            return out;
        });
    }

    /** Serializable classes reachable through the non-transient instance fields of the roots. */
    private Set<Class<?>> serializableClosure(List<Class<?>> roots) {
        Set<Class<?>> seen = new java.util.LinkedHashSet<>();
        Deque<Class<?>> todo = new ArrayDeque<>(roots);
        while (!todo.isEmpty()) {
            Class<?> c = todo.poll();
            if (c.isPrimitive() || !Serializable.class.isAssignableFrom(c) || !seen.add(c)) {
                continue;
            }
            // what writeReplace writes instead (joda-time's Stub classes, for example) is a nested class
            for (Class<?> nested : c.getDeclaredClasses()) {
                todo.add(nested);
            }
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                if (k != c) {
                    todo.add(k);
                }
                for (Field f : k.getDeclaredFields()) {
                    int m = f.getModifiers();
                    if (Modifier.isStatic(m) || Modifier.isTransient(m)) {
                        continue;
                    }
                    List<Class<?>> types = new ArrayList<>();
                    collect(f.getGenericType(), types);
                    for (Class<?> t : types) {
                        if (t.isInterface() || Modifier.isAbstract(t.getModifiers())) {
                            todo.addAll(serializableImplementations(t));
                        } else {
                            todo.add(t);
                        }
                    }
                }
            }
        }
        return seen;
    }

    private static void addResultMap(Family f, ResultMap rm) {
        addWithSuperclasses(f, rm.getType());
        for (ResultMapping m : rm.getResultMappings()) {
            addWithSuperclasses(f, m.getJavaType());
        }
    }

    private static void addWithSuperclasses(Family f, Class<?> type) {
        for (Class<?> k = type; k != null && k != Object.class; k = k.getSuperclass()) {
            if (k.isPrimitive() || k.isArray() || k.getName().startsWith("java.")) {
                return;
            }
            f.add(k, ALL_MEMBERS);
        }
    }

    /** Resource names of the engine jars, and the resource bundles among them. */
    static List<String> resources() throws IOException {
        return new ReflectionFamilies().resources;
    }

    static List<String> bundles(List<String> resources) {
        TreeSet<String> out = new TreeSet<>();
        for (String r : resources) {
            if (r.endsWith(".properties") && r.startsWith("org/")) {
                // a bundle's base name, without the locale of its translations (messages_de -> messages)
                out.add(r.substring(0, r.length() - ".properties".length()).replace('/', '.').replaceAll("_[a-z]{2}(_[A-Z]{2})?$", ""));
            }
        }
        return new ArrayList<>(out);
    }

    /** The families as reachability metadata. */
    static String metadata() throws Exception {
        return metadata(null);
    }

    /** The given families only (null: all), as reachability metadata; "resources" selects resources and bundles. */
    static String metadata(Set<String> only) throws Exception {
        Map<String, Map<String, Object>> byType = new TreeMap<>();
        for (Family f : compute()) {
            if (only != null && !only.contains(f.name())) {
                continue;
            }
            for (Map.Entry<String, Set<String>> e : f.types().entrySet()) {
                Map<String, Object> entry = byType.computeIfAbsent(e.getKey(), k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", k);
                    return m;
                });
                for (String flag : e.getValue()) {
                    entry.put(flag, true);
                }
            }
        }
        List<String> resources = only == null || only.contains("resources") ? resources() : List.of();
        List<Object> res = new ArrayList<>();
        for (String r : resources) {
            res.add(Map.of("glob", r));
        }
        for (String b : bundles(resources)) {
            res.add(Map.of("bundle", b));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reflection", new ArrayList<>(byType.values()));
        out.put("resources", res);
        return Json.write(out);
    }

    /** The families as a list for the probe: {family: [type, ...], resources: [...], bundles: [...]}. */
    static Map<String, Object> inventory() throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Family f : compute()) {
            out.put(f.name(), new ArrayList<>(f.types().keySet()));
        }
        List<String> resources = resources();
        out.put("resources", resources);
        out.put("bundles", bundles(resources));
        return out;
    }

    /**
     * Checks that the reachability metadata at {@code path} declares every type of every family with the flags it
     * needs, and every resource and bundle. Returns the missing entries (empty when complete).
     */
    @SuppressWarnings("unchecked")
    static List<String> check(String path) throws Exception {
        Map<String, Object> metadata = Json.parseObject(java.nio.file.Files.readString(java.nio.file.Path.of(path)));
        Map<String, Map<String, Object>> byType = new LinkedHashMap<>();
        for (Object o : (List<Object>) metadata.get("reflection")) {
            Map<String, Object> e = (Map<String, Object>) o;
            if (e.get("type") instanceof String t) {
                byType.put(t, e);
            }
        }
        Set<String> globs = new java.util.HashSet<>();
        Set<String> bundles = new java.util.HashSet<>();
        for (Object o : (List<Object>) metadata.get("resources")) {
            Map<String, Object> e = (Map<String, Object>) o;
            if (e.get("glob") instanceof String g) {
                globs.add(g);
            }
            if (e.get("bundle") instanceof String b) {
                bundles.add(b);
            }
        }
        List<String> missing = new ArrayList<>();
        for (Family f : compute()) {
            for (Map.Entry<String, Set<String>> e : f.types().entrySet()) {
                Map<String, Object> entry = byType.get(e.getKey());
                for (String flag : e.getValue()) {
                    if (entry == null || !Boolean.TRUE.equals(entry.get(flag))) {
                        missing.add(f.name() + ": " + e.getKey() + " " + flag);
                    }
                }
            }
        }
        List<String> resources = resources();
        for (String r : resources) {
            if (!globs.contains(r) && globs.stream().noneMatch(g -> globMatches(g, r))) {
                missing.add("resources: " + r);
            }
        }
        for (String b : bundles(resources)) {
            if (!bundles.contains(b)) {
                missing.add("bundles: " + b);
            }
        }
        return missing;
    }

    private static boolean globMatches(String glob, String name) {
        String regex = glob.replace(".", "\\.").replace("**", "\u0000").replace("*", "[^/]*").replace("\u0000", ".*");
        return name.matches(regex);
    }

    static Collection<String> familyNames() throws Exception {
        List<String> names = new ArrayList<>();
        for (Family f : compute()) {
            names.add(f.name() + " " + f.types().size());
        }
        return names;
    }
}
