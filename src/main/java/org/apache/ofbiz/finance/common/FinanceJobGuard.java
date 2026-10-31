/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.ofbiz.finance.common;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * REL-03: prevents the same scheduled finance job from running twice in one
 * JVM. The guard is released in a finally block by the batch service. Multi-node
 * deployments still need a durable scheduler lock; the job scheduler log is the
 * production authority for that case.
 */
public final class FinanceJobGuard {
    private static final ConcurrentMap<String, String> RUNNING = new ConcurrentHashMap<>();

    private FinanceJobGuard() {
    }

    public static String tryStart(String jobName) {
        String runId = UUID.randomUUID().toString();
        return RUNNING.putIfAbsent(jobName, runId) == null ? runId : null;
    }

    public static void finish(String jobName, String runId) {
        if (runId != null) {
            RUNNING.remove(jobName, runId);
        }
    }

    public static boolean isRunning(String jobName) {
        return RUNNING.containsKey(jobName);
    }
}
