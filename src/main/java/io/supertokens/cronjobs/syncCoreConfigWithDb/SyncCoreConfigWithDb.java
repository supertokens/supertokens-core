/*
 *    Copyright (c) 2023, VRAI Labs and/or its affiliates. All rights reserved.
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

package io.supertokens.cronjobs.syncCoreConfigWithDb;

import io.supertokens.Main;
import io.supertokens.cronjobs.CronTask;
import io.supertokens.cronjobs.CronTaskTest;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.opentelemetry.WithinOtelSpan;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.session.refreshToken.RefreshTokenKey;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.storageLayer.StorageLayer;

public class SyncCoreConfigWithDb extends CronTask {

    public static final String RESOURCE_KEY = "io.supertokens.cronjobs.syncCoreConfigWithDb.SyncCoreConfigWithDb";

    // How often a core in read-only mode runs (see ReadOnlyMode.TENANT_RELOAD_INTERVAL_SECONDS): that is how it
    // learns of an app, tenant or connection URI domain created, changed or removed while it runs.
    public static final int READ_ONLY_MODE_INTERVAL_SECONDS = ReadOnlyMode.TENANT_RELOAD_INTERVAL_SECONDS;

    Main main;

    private SyncCoreConfigWithDb(Main main) {
        super("SyncCoreConfigWithDb", main, TenantIdentifier.BASE_TENANT);
        this.main = main;
    }

    public static SyncCoreConfigWithDb init(Main main) {
        return (SyncCoreConfigWithDb) main.getResourceDistributor()
                .setResource(TenantIdentifier.BASE_TENANT, RESOURCE_KEY,
                        new SyncCoreConfigWithDb(main));
    }

    @Override
    public int getIntervalTimeSeconds() {
        if (Main.isTesting) {
            Integer interval = CronTaskTest.getInstance(main).getIntervalInSeconds(RESOURCE_KEY);
            if (interval != null) {
                return interval;
            }
        }
        return ReadOnlyMode.isEnabled(main) ? READ_ONLY_MODE_INTERVAL_SECONDS : 60;
    }

    @Override
    public int getInitialWaitTimeSeconds() {
        if (Main.isTesting) {
            return 0;
        }
        return ReadOnlyMode.isEnabled(main) ? READ_ONLY_MODE_INTERVAL_SECONDS : 60;
    }

    @WithinOtelSpan
    @Override
    protected void doTaskForTargetTenant(TenantIdentifier targetTenant) throws Exception {
        MultitenancyHelper.getInstance(main).refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        // A storage fenced off by a startup schema mismatch (schema_check_strict_mode) recovers here within a
        // minute of the migration being applied; the refresh above short-circuits when no tenant changed, so
        // it alone would never re-verify. Free in the steady state - verified storages are a cached no-op.
        StorageLayer.retrySchemaVerification(main);

        // The key of read-only mode is the one signing key that can change in the database without any core
        // rotating it (withdrawn or replaced by hand), so a running core reads it again here, as it reads the rest
        // of what other cores or an operator may have changed.
        ReadOnlyModeSigningKey.readAgainWhereDue(main);
        if (ReadOnlyMode.isEnabled(main)) {
            // A request of a core in read-only mode never goes to the database for its signing keys, so this job
            // is what fills the caches that are not there yet and what notices a rotation of the dynamic keys.
            SigningKeys.readAgainWhereDue(main);
            RefreshTokenKey.readAgainWhereDue(main);
        }
    }
}
