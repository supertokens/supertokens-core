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

package io.supertokens.readOnlyMode;

import io.supertokens.Main;
import io.supertokens.config.Config;
import io.supertokens.pluginInterface.StorageInitMode;

/**
 * Read-only mode ({@code read_only_mode}): a core that never writes to its database, so that it can be pointed at a
 * read replica. It keeps serving session refresh while the primary database cannot take writes.
 *
 * <p>The mode is a property of the process and does not change while it runs. A core in this mode:
 * <ul>
 *     <li>opens its storages without creating schema or registering tenants, on connections that refuse writes,</li>
 *     <li>runs one cron job only, the one that reads the apps and tenants from the database every few seconds, and
 *     creates no signing key, certificate or tenant,</li>
 *     <li>serves only the APIs that say so with {@code WebserverAPI.isAvailableInReadOnlyMode()}, and answers every
 *     other API with 503.</li>
 * </ul>
 */
public final class ReadOnlyMode {
    private ReadOnlyMode() {
    }

    /**
     * How often a core in read-only mode reads the apps and tenants from the database, to learn of what a
     * read-write core changed while it runs: it gets none of the notifications the cores send each other, because
     * its database can be a replica.
     */
    public static final int TENANT_RELOAD_INTERVAL_SECONDS = 5;

    // What a read-only core sends as Retry-After with the 503 it answers, in seconds, by what can end the reason:
    // an API it does not serve in this mode (only traffic that goes to a read-write core again), something it has
    // not read of yet (its next read of the apps and tenants), or the session as a replica has it (the replica's
    // lag, which is usually short).
    public static final String RETRY_AFTER_NOT_SERVED_SECONDS = "30";
    public static final String RETRY_AFTER_NOT_READ_YET_SECONDS = String.valueOf(TENANT_RELOAD_INTERVAL_SECONDS);
    public static final String RETRY_AFTER_LAG_SECONDS = "1";

    /**
     * Whether this core process runs in read-only mode.
     */
    public static boolean isEnabled(Main main) {
        return Config.getBaseConfig(main).isReadOnlyMode();
    }

    /**
     * How the storages of this core have to be initialised: {@link StorageInitMode#READ_ONLY} in read-only mode,
     * {@link StorageInitMode#READ_WRITE} otherwise.
     */
    public static StorageInitMode storageInitMode(Main main) {
        return Config.getBaseConfig(main).isReadOnlyMode() ? StorageInitMode.READ_ONLY
                : StorageInitMode.READ_WRITE;
    }
}
