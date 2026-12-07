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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;

/**
 * The {@code probeReflection} operation: performs, for every type of the reflection families (computed on the JVM by
 * {@code Cli reflection-inventory}), the reflective operation the engine performs on it, and reports what it saw. The
 * integration tests run it on the JVM and in WebAssembly and require identical reports: a class, constructor, method,
 * field, serializable class, resource or bundle missing from the image's metadata shows up as a difference.
 *
 * <p>Each type is reported as {@code "count:hash"} of the signatures seen (with {@code details}, the signatures).
 */
final class ReflectionProbe {
    private ReflectionProbe() {
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> run(Map<String, Object> inventory, boolean details) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> family : inventory.entrySet()) {
            if (!(family.getValue() instanceof List)) {
                continue;
            }
            Map<String, Object> seen = new LinkedHashMap<>();
            for (Object o : (List<Object>) family.getValue()) {
                String name = String.valueOf(o);
                List<String> lines = new ArrayList<>();
                try {
                    probe(family.getKey(), name, lines);
                } catch (Throwable t) {
                    lines.add("failed: " + t.getClass().getName() + ": " + t.getMessage());
                }
                seen.put(name, details ? lines : lines.size() + ":" + Integer.toHexString(String.join("\n", lines).hashCode()));
            }
            out.put(family.getKey(), seen);
        }
        return out;
    }

    private static void probe(String family, String name, List<String> lines) throws Exception {
        switch (family) {
            case "resources" -> lines.add(name + " " + (ReflectionProbe.class.getClassLoader().getResource(name) != null));
            case "bundles" -> lines.add(name + " " + ResourceBundle.getBundle(name, java.util.Locale.ROOT).keySet().size());
            default -> {
                Class<?> c = Class.forName(name, false, ReflectionProbe.class.getClassLoader());
                switch (family) {
                    case "exceptions" -> {
                        constructors(c, lines);
                        // what EnsureUtil does: the constructor with a message, then the message
                        try {
                            Constructor<?> k = c.getConstructor(String.class);
                            Throwable t = (Throwable) k.newInstance("probe");
                            lines.add("new " + t.getClass().getName() + ": " + t.getMessage());
                        } catch (NoSuchMethodException e) {
                            lines.add("no message constructor");
                        }
                    }
                    case "loggers", "managers", "services" -> constructors(c, lines);
                    case "delegates" -> {
                        constructors(c, lines);
                        fields(c, lines);
                    }
                    case "mybatis", "queries" -> {
                        constructors(c, lines);
                        for (Method m : sorted(c.getDeclaredMethods())) {
                            lines.add(m + " " + invocable(m));
                        }
                        fields(c, lines);
                    }
                    case "expressions" -> {
                        for (Method m : sorted(c.getMethods())) {
                            lines.add(m + " " + invocable(m));
                        }
                    }
                    case "serialization" -> {
                        ObjectStreamClass d = ObjectStreamClass.lookup(c);
                        lines.add(d == null ? "not serializable" : "serialVersionUID " + d.getSerialVersionUID());
                    }
                    default -> lines.add("unknown family");
                }
            }
        }
    }

    private static void constructors(Class<?> c, List<String> lines) {
        for (Constructor<?> k : sorted(c.getDeclaredConstructors())) {
            lines.add(k + " " + invocable(k));
        }
    }

    /**
     * Whether a method can be invoked reflectively, without running it: the call gets a receiver of the wrong class
     * (or one argument too many), which the JVM and a registered method reject with IllegalArgumentException before
     * running any code, and which a method registered for listing only rejects with MissingReflectionRegistrationError.
     */
    private static String invocable(java.lang.reflect.Executable e) {
        if (e.getDeclaringClass() == Object.class) {
            return "";
        }
        try {
            e.setAccessible(true);
        } catch (RuntimeException inaccessible) {
            return "inaccessible";
        }
        Object[] tooMany = new Object[e.getParameterCount() + 1];
        try {
            if (e instanceof Method m) {
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                    m.invoke(null, tooMany);
                } else {
                    m.invoke(new Object(), new Object[m.getParameterCount()]);
                }
            } else {
                ((Constructor<?>) e).newInstance(tooMany);
            }
            return "invoked";
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    private static void fields(Class<?> c, List<String> lines) {
        for (Field f : sorted(c.getDeclaredFields())) {
            lines.add(f.toString());
        }
    }

    private static <T> List<T> sorted(T[] members) {
        List<T> list = new ArrayList<>(Arrays.asList(members));
        list.sort((a, b) -> a.toString().compareTo(b.toString()));
        return list;
    }

    /** Sample values of object variables, by name. */
    static Object sample(String name) {
        return switch (name) {
            case "text" -> "a";
            case "integer" -> 1;
            case "long" -> 3000000000L;
            case "double" -> 0.5;
            case "boolean" -> true;
            case "date" -> new java.util.Date(0);
            case "list" -> new ArrayList<>(List.of("x", 2L));
            case "map" -> new LinkedHashMap<>(Map.of("k", "v"));
            case "variables" -> org.finos.fluxnova.bpm.engine.variable.Variables.createVariables()
                    .putValue("text", "a").putValue("long", 3000000000L).putValue("none", null);
            default -> throw new IllegalArgumentException("no sample " + name);
        };
    }

    /** Writes and reads back a sample value, as the Java serializer of object variables does. */
    static String roundTrip(String name) {
        try {
            Object variables = sample(name);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
                out.writeObject(variables);
            }
            // like the engine's own stream (ClassRemappingObjectInputStream), classes are resolved by name, not through
            // the caller's class loader that ObjectInputStream finds by walking the stack (not available in WebAssembly)
            try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray())) {
                @Override
                protected Class<?> resolveClass(ObjectStreamClass desc) throws java.io.IOException, ClassNotFoundException {
                    return Class.forName(desc.getName(), false, ReflectionProbe.class.getClassLoader());
                }
            }) {
                Object back = in.readObject();
                // a date as milliseconds: its toString depends on the time zone of the host
                return back.getClass().getName() + " " + (back instanceof java.util.Date d ? d.getTime() : back);
            }
        } catch (Throwable t) {
            return "failed: " + t.getClass().getName() + ": " + t.getMessage();
        }
    }
}
