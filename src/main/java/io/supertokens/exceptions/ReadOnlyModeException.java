/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 *
 */

package io.supertokens.exceptions;

import io.supertokens.readOnlyMode.ReadOnlyMode;

/**
 * A request reached a core that runs in read-only mode, and answering it the usual way needs something this core
 * cannot do: a write, or state that a read-only database may not have received yet.
 *
 * <p>The core answers it with 503 and a {@code Retry-After} header, so that the caller keeps its credentials and
 * tries again later. It is never used to sign a user out: an outcome that a read-only core cannot decide is reported
 * as "retry", not as unauthorised.
 *
 * <p>It is unchecked because it can only occur in read-only mode, and only the web layer can answer it. Each
 * place that throws it says how long the caller should wait, by what can end its reason (see
 * {@link ReadOnlyMode}).
 */
public class ReadOnlyModeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    // What the caller is told to wait before it tries again, in seconds (the Retry-After header).
    public final String retryAfterSeconds;

    // For what depends on the state of the database and can be behind on a replica.
    public ReadOnlyModeException(String message) {
        this(message, ReadOnlyMode.RETRY_AFTER_LAG_SECONDS);
    }

    public ReadOnlyModeException(String message, Throwable cause) {
        this(message, ReadOnlyMode.RETRY_AFTER_LAG_SECONDS, cause);
    }

    // For what this core has not read of yet (ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS) and for what it
    // cannot do at all while it runs in read-only mode (ReadOnlyMode.RETRY_AFTER_NOT_SERVED_SECONDS).
    public ReadOnlyModeException(String message, String retryAfterSeconds) {
        this(message, retryAfterSeconds, null);
    }

    private ReadOnlyModeException(String message, String retryAfterSeconds, Throwable cause) {
        super(message, cause);
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
