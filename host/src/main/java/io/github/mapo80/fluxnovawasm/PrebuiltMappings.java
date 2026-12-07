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

import org.apache.ibatis.builder.xml.XMLConfigBuilder;
import org.apache.ibatis.session.Configuration;
import org.finos.fluxnova.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * The engine's MyBatis configuration (about 40 mapper files with dynamic SQL), parsed exactly as
 * {@code ProcessEngineConfigurationImpl.initSqlSessionFactory} parses it for H2 with no table prefix, but once.
 *
 * <p>Parsing these mappings is about 85% of the engine start-up time in WebAssembly. In the WebAssembly image this
 * class is initialized at image build time ({@code --initialize-at-build-time}): the parsed configuration is part of
 * the image heap, so a fresh engine (and every {@code reset()}) only attaches its own data source to it. On the JVM
 * the same code runs once, at first use. The configuration is shared by one engine at a time (one per JavaScript realm).
 */
final class PrebuiltMappings {
    static final Configuration CONFIGURATION = parse();

    private PrebuiltMappings() {
    }

    private static Configuration parse() {
        Properties properties = new Properties();
        properties.put("prefix", "");
        ProcessEngineConfigurationImpl.initSqlSessionFactoryProperties(properties, "", "h2");
        try (InputStream in = PrebuiltMappings.class.getClassLoader().getResourceAsStream(ProcessEngineConfigurationImpl.DEFAULT_MYBATIS_MAPPING_FILE)) {
            if (in == null) {
                throw new IllegalStateException("missing " + ProcessEngineConfigurationImpl.DEFAULT_MYBATIS_MAPPING_FILE);
            }
            XMLConfigBuilder parser = new XMLConfigBuilder(new InputStreamReader(in, StandardCharsets.UTF_8), "", properties);
            return parser.parse();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
