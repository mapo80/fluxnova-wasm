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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * Command line entry point, shared by the JVM and the WebAssembly image.
 *
 * <ul>
 *   <li>{@code selftest} runs {@link SelfTest} and exits with 1 on failure;</li>
 *   <li>{@code stdio} (JVM only) reads one JSON request per line and writes one JSON envelope per line: the parity
 *   tests drive the JVM engine through it with the same requests they send to WebAssembly;</li>
 *   <li>{@code bench} prints startup and step timings as JSON;</li>
 *   <li>{@code profile} times the engine configuration steps ({@code profile bpmn-only} without DMN and CMMN);</li>
 *   <li>{@code reflection-metadata [family,...]} (JVM, maintainer tool) prints the reachability metadata of the
 *   reflection families ({@link ReflectionFamilies}), all of them or the ones named;</li>
 *   <li>{@code reflection-inventory} (JVM) prints the families as lists, the input of the {@code probeReflection}
 *   operation;</li>
 *   <li>{@code reflection-check <reachability-metadata.json>} (JVM) fails when the metadata misses a type, flag,
 *   resource or bundle of a family.</li>
 * </ul>
 */
public final class Cli {
    private Cli() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "selftest" : args[0];
        switch (mode) {
            case "selftest" -> {
                Bridge bridge = new Bridge();
                boolean ok = SelfTest.run(bridge::call, System.out::println);
                System.out.println(ok ? "SELFTEST PASSED" : "SELFTEST FAILED");
                if (!ok) {
                    System.exit(1);
                }
            }
            case "stdio" -> {
                Bridge bridge = new Bridge();
                PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
                // Engine logging goes to stderr; stdout carries only envelopes.
                System.setOut(System.err);
                BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                bridge.engine();
                out.println("{\"ready\":true}");
                for (String line; (line = in.readLine()) != null; ) {
                    if (!line.isBlank()) {
                        out.println(bridge.call(line));
                    }
                }
            }
            case "bench" -> System.out.println(Bench.run(args.length > 1 ? Integer.parseInt(args[1]) : 5));
            case "profile" -> System.out.println(StartupProfile.run(args.length > 1 && "bpmn-only".equals(args[1])));
            case "reflection-metadata" -> System.out.println(args.length > 1
                    ? ReflectionFamilies.metadata(java.util.Set.of(args[1].split(","))) : ReflectionFamilies.metadata());
            case "reflection-inventory" -> System.out.println(Json.write(ReflectionFamilies.inventory()));
            case "reflection-check" -> {
                var missing = ReflectionFamilies.check(args[1]);
                for (String line : ReflectionFamilies.familyNames()) {
                    System.err.println("family " + line);
                }
                if (!missing.isEmpty()) {
                    missing.forEach(m -> System.err.println("missing: " + m));
                    System.err.println(missing.size() + " entries of the reflection families are missing from " + args[1]
                            + ": run scripts/collect-metadata.sh");
                    System.exit(1);
                }
                System.err.println("reflection-check: every family is in " + args[1]);
            }
            default -> {
                System.err.println("usage: selftest | stdio | bench [repetitions] | profile [bpmn-only] | reflection-metadata"
                        + " | reflection-inventory | reflection-check <reachability-metadata.json>");
                System.exit(2);
            }
        }
    }
}
