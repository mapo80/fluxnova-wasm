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
import org.finos.fluxnova.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.finos.fluxnova.bpm.engine.impl.cfg.StandaloneInMemProcessEngineConfiguration;

/**
 * Builds the embedded Fluxnova process engine used by the bridge.
 *
 * <p>The configuration is the same on the JVM and in WebAssembly: an in-memory H2 database (one per engine, released by {@link #destroy}), schema created on start,
 * no job executor (the host drives jobs and timers explicitly), no metrics reporter. Everything runs on the caller's
 * thread, which is what a browser tab or a Web Worker offers.
 */
public final class EngineFactory {
    private static int counter;

    private EngineFactory() {
    }

    /** Engine options. */
    public static final class Options {
        /** History level: none, activity, audit or full. */
        public String history = "full";
        /** When true, deployments without a history time-to-live are rejected (the engine default). */
        public boolean enforceHistoryTimeToLive = true;
        /** Disables the DMN and CMMN engines, which the BPMN API does not need. */
        public boolean bpmnOnly = false;
        /** Reuses the MyBatis mappings parsed once ({@link PrebuiltMappings}) instead of parsing them per engine. */
        public boolean prebuiltMappings = true;
    }

    /** The in-memory configuration, with the shared pre-parsed MyBatis mappings. */
    static final class Configuration extends StandaloneInMemProcessEngineConfiguration {
        boolean prebuilt;

        @Override
        protected void initSqlSessionFactory() {
            if (!prebuilt || !"h2".equals(databaseType) || (databaseTablePrefix != null && !databaseTablePrefix.isEmpty())) {
                super.initSqlSessionFactory();
                return;
            }
            org.apache.ibatis.session.Configuration mappings = PrebuiltMappings.CONFIGURATION;
            mappings.setEnvironment(new org.apache.ibatis.mapping.Environment("default", transactionFactory, dataSource));
            mappings.setDefaultStatementTimeout(jdbcStatementTimeout);
            if (isJdbcBatchProcessing()) {
                mappings.setDefaultExecutorType(org.apache.ibatis.session.ExecutorType.BATCH);
            }
            sqlSessionFactory = new org.apache.ibatis.session.defaults.DefaultSqlSessionFactory(mappings);
        }
    }

    public static ProcessEngine create(Options options) {
        String name = "fluxnova-wasm-" + (++counter);
        Configuration configuration = new Configuration();
        configuration.prebuilt = options.prebuiltMappings;
        configuration.setProcessEngineName(name);
        configuration.setJdbcUrl("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        configuration.setDatabaseSchemaUpdate("true");
        configuration.setHistory(options.history);
        configuration.setJobExecutorActivate(false);
        configuration.setMetricsEnabled(false);
        ((ProcessEngineConfigurationImpl) configuration).setDbMetricsReporterActivate(false);
        configuration.setEnforceHistoryTimeToLive(options.enforceHistoryTimeToLive);
        if (options.bpmnOnly) {
            configuration.setDmnEnabled(false);
            configuration.setCmmnEnabled(false);
        }
        return configuration.buildProcessEngine();
    }

    /**
     * Closes an engine and releases its in-memory database (the URL uses DB_CLOSE_DELAY=-1, so H2 would otherwise
     * keep the database for the lifetime of the process).
     */
    public static void destroy(ProcessEngine engine) {
        String url = ((ProcessEngineConfigurationImpl) engine.getProcessEngineConfiguration()).getJdbcUrl();
        engine.close();
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(url, "sa", "");
             java.sql.Statement s = c.createStatement()) {
            s.execute("SHUTDOWN");
        } catch (java.sql.SQLException ignored) {
            // the database is already gone
        }
    }
}
