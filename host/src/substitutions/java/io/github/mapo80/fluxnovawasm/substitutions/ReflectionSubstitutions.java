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
package io.github.mapo80.fluxnovawasm.substitutions;

import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;

/**
 * Native Image substitution needed by the WebAssembly backend (Web Image).
 *
 * <p>In the browser there is no stack walking, so Web Image makes {@code Reflection.getCallerClass()} return
 * {@code null} and disables the access checks that depend on it. The Native Image substitutions of the
 * {@code AtomicXFieldUpdater} constructors, however, still call
 * {@code Reflection.ensureMemberAccess(caller, ...)}, which fails with a {@code NullPointerException} for a
 * {@code null} caller. {@code java.sql.SQLException} creates such an updater in its static initializer, so every JDBC
 * driver (H2 included) fails to load. This substitution makes the check a no-op, consistently with the other access
 * checks Web Image already removes. It is only placed on the class path of the WebAssembly build.
 */
@TargetClass(className = "jdk.internal.reflect.Reflection")
final class Target_jdk_internal_reflect_Reflection {
    @Substitute
    public static void ensureMemberAccess(Class<?> currentClass, Class<?> memberClass, Class<?> targetClass, int modifiers) {
    }
}
