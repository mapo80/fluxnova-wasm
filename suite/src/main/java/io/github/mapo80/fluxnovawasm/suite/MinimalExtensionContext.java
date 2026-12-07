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

import org.junit.jupiter.api.MediaType;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExecutableInvoker;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestInstances;
import org.junit.jupiter.api.function.ThrowingConsumer;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The part of JUnit's {@link ExtensionContext} that the Fluxnova test extensions use: the test class, the test method,
 * the test instance and a simple store. The JUnit Platform launcher (class-path scanning, service loading) is not
 * needed, which keeps the runner small enough to be compiled into a closed-world WebAssembly image.
 */
final class MinimalExtensionContext implements ExtensionContext {
    private final Class<?> testClass;
    private final Method testMethod;
    private final Object testInstance;
    private final Map<Namespace, MapStore> stores = new HashMap<>();
    Throwable executionException;

    MinimalExtensionContext(Class<?> testClass, Method testMethod, Object testInstance) {
        this.testClass = testClass;
        this.testMethod = testMethod;
        this.testInstance = testInstance;
    }

    @Override public Optional<ExtensionContext> getParent() { return Optional.empty(); }
    @Override public ExtensionContext getRoot() { return this; }
    @Override public String getUniqueId() { return testClass.getName() + "#" + testMethod.getName(); }
    @Override public String getDisplayName() { return testMethod.getName() + "()"; }
    @Override public Set<String> getTags() { return Set.of(); }
    @Override public Optional<AnnotatedElement> getElement() { return Optional.of(testMethod); }
    @Override public Optional<Class<?>> getTestClass() { return Optional.of(testClass); }
    @Override public List<Class<?>> getEnclosingTestClasses() { return List.of(); }
    @Override public Optional<TestInstance.Lifecycle> getTestInstanceLifecycle() { return Optional.of(TestInstance.Lifecycle.PER_METHOD); }
    @Override public Optional<Object> getTestInstance() { return Optional.ofNullable(testInstance); }
    @Override public Optional<TestInstances> getTestInstances() { return Optional.empty(); }
    @Override public Optional<Method> getTestMethod() { return Optional.of(testMethod); }
    @Override public Optional<Throwable> getExecutionException() { return Optional.ofNullable(executionException); }
    @Override public Optional<String> getConfigurationParameter(String key) { return Optional.empty(); }
    @Override public <T> Optional<T> getConfigurationParameter(String key, Function<? super String, ? extends T> transformer) { return Optional.empty(); }
    @Override public void publishReportEntry(Map<String, String> map) { }
    @Override public void publishFile(String name, MediaType mediaType, ThrowingConsumer<Path> action) { }
    @Override public void publishDirectory(String name, ThrowingConsumer<Path> action) { }
    @Override public Store getStore(Namespace namespace) { return stores.computeIfAbsent(namespace, n -> new MapStore()); }
    @Override public Store getStore(StoreScope scope, Namespace namespace) { return getStore(namespace); }
    @Override public ExecutionMode getExecutionMode() { return ExecutionMode.SAME_THREAD; }
    @Override public ExecutableInvoker getExecutableInvoker() { throw new UnsupportedOperationException("ExecutableInvoker"); }

    /** A plain map-backed store. */
    static final class MapStore implements Store {
        private final Map<Object, Object> values = new HashMap<>();

        @Override public Object get(Object key) { return values.get(key); }
        @Override public <V> V get(Object key, Class<V> requiredType) { return requiredType.cast(values.get(key)); }
        @SuppressWarnings("unchecked")
        @Override public <K, V> Object getOrComputeIfAbsent(K key, Function<? super K, ? extends V> defaultCreator) {
            return values.computeIfAbsent(key, k -> defaultCreator.apply((K) k));
        }
        @SuppressWarnings("unchecked")
        @Override public <K, V> V getOrComputeIfAbsent(K key, Function<? super K, ? extends V> defaultCreator, Class<V> requiredType) {
            return requiredType.cast(values.computeIfAbsent(key, k -> defaultCreator.apply((K) k)));
        }
        @SuppressWarnings("unchecked")
        @Override public <K, V> Object computeIfAbsent(K key, Function<? super K, ? extends V> defaultCreator) {
            return values.computeIfAbsent(key, k -> defaultCreator.apply((K) k));
        }
        @SuppressWarnings("unchecked")
        @Override public <K, V> V computeIfAbsent(K key, Function<? super K, ? extends V> defaultCreator, Class<V> requiredType) {
            return requiredType.cast(values.computeIfAbsent(key, k -> defaultCreator.apply((K) k)));
        }
        @Override public void put(Object key, Object value) { values.put(key, value); }
        @Override public Object remove(Object key) { return values.remove(key); }
        @Override public <V> V remove(Object key, Class<V> requiredType) { return requiredType.cast(values.remove(key)); }
    }
}
