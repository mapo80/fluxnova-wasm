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

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;

/**
 * Substitution used only by the WebAssembly image of the Fluxnova test suite.
 *
 * <p>WebAssembly in a browser or in Node has one thread. Some tests start the engine's job executor and then wait for
 * its threads to process jobs; on a single thread that wait never ends. Two substitutions handle this:
 * <ul>
 *   <li>the suite's helper {@code ProcessEngineTestRule.waitForJobExecutorToProcessAllJobs} runs the due jobs on the
 *   calling thread, one after another, as the bridge's {@code executeDueJobs} does (failures decrement the retries
 *   exactly as with the job executor, because {@code ManagementService.executeJob} uses the same failure handling);</li>
 *   <li>starting the real job executor fails fast with an explicit message, so a test that relies on its threads in
 *   another way is reported as failed with that reason instead of hanging the run.</li>
 * </ul>
 * Nothing of the engine itself is substituted.
 */
@TargetClass(className = "org.finos.fluxnova.bpm.engine.impl.jobexecutor.JobExecutor")
final class Target_JobExecutor {
    @Substitute
    public void start() {
        throw new UnsupportedOperationException("the job executor needs threads, which WebAssembly does not provide");
    }
}

@TargetClass(className = "org.finos.fluxnova.bpm.engine.test.util.ProcessEngineTestRule")
final class Target_ProcessEngineTestRule {
    @Alias protected org.finos.fluxnova.bpm.engine.ProcessEngine processEngine;

    @Substitute
    public void waitForJobExecutorToProcessAllJobs(long maxMillisToWait) {
        var management = processEngine.getManagementService();
        for (int round = 0; round < 10_000; round++) {
            var due = management.createJobQuery().executable().list();
            if (due.isEmpty()) {
                return;
            }
            for (var job : due) {
                try {
                    management.executeJob(job.getId());
                } catch (Throwable failure) {
                    // like the job executor: the failure is recorded on the job (retries, exception) and the loop goes on
                }
            }
        }
        throw new AssertionError("time limit of " + maxMillisToWait + " was exceeded");
    }
}
