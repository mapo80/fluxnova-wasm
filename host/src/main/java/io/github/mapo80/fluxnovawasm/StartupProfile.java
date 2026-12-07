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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where the engine start-up time goes: the configuration steps of the engine, timed one by one
 * ({@code Cli profile}). Used to choose start-up optimizations; not used by the bridge.
 */
public final class StartupProfile extends StandaloneInMemProcessEngineConfiguration {
    final Map<String, Double> steps = new LinkedHashMap<>();

    private interface Step {
        void run();
    }

    private void time(String name, Step step) {
        long t = System.nanoTime();
        step.run();
        steps.merge(name, (System.nanoTime() - t) / 1e6, Double::sum);
    }

    @Override protected void initDataSource() { time("dataSource (H2 connection)", super::initDataSource); }
    @Override protected void initSqlSessionFactory() { time("MyBatis mappings", super::initSqlSessionFactory); }
    @Override protected void initDmnEngine() { time("DMN + FEEL engine", super::initDmnEngine); }
    @Override protected void initDeployers() { time("deployers (BPMN parser)", super::initDeployers); }
    @Override protected void initScripting() { time("scripting", super::initScripting); }
    @Override protected void initExpressionManager() { time("JUEL expression manager", super::initExpressionManager); }
    @Override protected void initSerialization() { time("variable serializers", super::initSerialization); }
    @Override protected void initHistoryEventProducer() { time("history producers", super::initHistoryEventProducer); }
    @Override protected void initFormEngines() { time("form engines", super::initFormEngines); }
    @Override protected void initServices() { time("services", super::initServices); }

    public static String run(boolean bpmnOnly) {
        StartupProfile c = new StartupProfile();
        c.setProcessEngineName("profile");
        c.setJdbcUrl("jdbc:h2:mem:profile;DB_CLOSE_DELAY=-1");
        c.setDatabaseSchemaUpdate("true");
        c.setHistory("full");
        c.setJobExecutorActivate(false);
        c.setMetricsEnabled(false);
        ((ProcessEngineConfigurationImpl) c).setDbMetricsReporterActivate(false);
        if (bpmnOnly) {
            c.setDmnEnabled(false);
            c.setCmmnEnabled(false);
        }
        long t = System.nanoTime();
        ProcessEngine engine = c.buildProcessEngine();
        double total = (System.nanoTime() - t) / 1e6;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bpmnOnly", bpmnOnly);
        out.put("totalMs", total);
        double timed = c.steps.values().stream().mapToDouble(Double::doubleValue).sum();
        out.put("steps", c.steps);
        out.put("schema + other init (untimed)", total - timed);
        EngineFactory.destroy(engine);
        return Json.write(out);
    }
}
