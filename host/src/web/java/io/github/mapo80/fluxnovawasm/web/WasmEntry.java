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
package io.github.mapo80.fluxnovawasm.web;

import io.github.mapo80.fluxnovawasm.Bridge;
import io.github.mapo80.fluxnovawasm.Cli;
import org.graalvm.webimage.api.JS;
import org.graalvm.webimage.api.JSString;

import java.util.function.Function;

/**
 * Entry point of the WebAssembly image.
 *
 * <p>Without arguments it builds the engine, installs {@code globalThis.__fluxnovaWasmCall(json) -> json} and calls
 * {@code globalThis.__fluxnovaWasmReady()} when the host defined it. The Java heap, and therefore the engine, stays
 * alive after {@code main} returns, so every later call reuses it. With arguments it behaves like {@link Cli}.
 */
public final class WasmEntry {
    private WasmEntry() {
    }

    @JS(args = {"call"}, value = "globalThis.__fluxnovaWasmCall = (json) => String(call(json));"
            + " if (typeof globalThis.__fluxnovaWasmReady === 'function') { globalThis.__fluxnovaWasmReady(); }")
    private static native void install(Function<JSString, JSString> call);

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            Cli.main(args);
            return;
        }
        Bridge bridge = new Bridge();
        bridge.engine();
        install(json -> JSString.of(bridge.call(json.asString())));
    }
}
