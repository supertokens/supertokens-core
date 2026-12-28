/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License. You may
 *    obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */

package io.supertokens.output;

import io.supertokens.Main;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;

/**
 * Logs a problem that a periodic job keeps running into, and its end: the first occurrence, at most once a minute
 * while it lasts, and once when it is gone. A database that cannot be read fails every run of such a job, and one
 * line per run would bury what an operator needs to see.
 */
public class ProblemLogger {
    private static final long MIN_INTERVAL_MILLIS = 60 * 1000;
    private final Main main;
    private final TenantIdentifier tenantIdentifier;
    private boolean problemActive;
    private long lastWarnAt;

    public ProblemLogger(Main main, TenantIdentifier tenantIdentifier) {
        this.main = main;
        this.tenantIdentifier = tenantIdentifier;
    }

    // A failed or malformed read by the job.
    public synchronized void warn(String message) {
        long now = System.currentTimeMillis();
        if (!this.problemActive || now - this.lastWarnAt >= MIN_INTERVAL_MILLIS) {
            Logging.warn(this.main, this.tenantIdentifier, message);
            this.problemActive = true;
            this.lastWarnAt = now;
        }
    }

    // The read that was failing or malformed works again. Nothing is logged when there was no problem.
    public synchronized void ok(String message) {
        if (this.problemActive) {
            Logging.info(this.main, this.tenantIdentifier, message, false);
            this.problemActive = false;
            this.lastWarnAt = 0;
        }
    }

    // How long ago the last successful read was, for the message of a failed or malformed one.
    public static String lastSuccessfulRead(long lastSuccessfulReadAt, long now) {
        if (lastSuccessfulReadAt == 0) {
            return "it has never been read successfully";
        }
        return "the last successful read was " + (now - lastSuccessfulReadAt) + " ms ago";
    }
}
