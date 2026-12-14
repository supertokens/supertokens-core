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

package io.supertokens.test;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.cacheInvalidation.CacheInvalidation;
import io.supertokens.cronjobs.CronTaskTest;
import io.supertokens.cronjobs.syncCoreConfigWithDb.SyncCoreConfigWithDb;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.multitenancy.*;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.storageLayer.StorageLayer;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * Two core instances on one PostgreSQL database: a change made through one reaches the other right away, not at its
 * next periodic refresh (which these tests push out of reach).
 */
public class CacheInvalidationTest {

    private static final String LISTENER_APPLICATION_NAME = "supertokens-core cache invalidation";

    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @Rule
    public TestRule retryFlaky = Utils.retryFlakyTest();

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    private static TestingProcessManager.TestingProcess startCore(boolean multitenancy) throws Exception {
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"},
                false);
        if (multitenancy) {
            FeatureFlagTestContent.getInstance(process.getProcess())
                    .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        }
        // the periodic tenant refresh must not be what makes the change visible
        CronTaskTest.getInstance(process.getProcess()).setIntervalInSeconds(SyncCoreConfigWithDb.RESOURCE_KEY, 3600);
        CronTaskTest.getInstance(process.getProcess()).setInitialWaitTimeInSeconds(SyncCoreConfigWithDb.RESOURCE_KEY,
                3600);
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        return process;
    }

    private static boolean usesPostgres(TestingProcessManager.TestingProcess process) {
        return !StorageLayer.isInMemDb(process.getProcess());
    }

    private static void awaitListening(TestingProcessManager.TestingProcess process) throws InterruptedException {
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_LISTENING, 10000));
    }

    private static void waitUntil(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("timed out waiting until " + what);
            }
            Thread.sleep(50);
        }
    }

    private static TenantConfig tenantIn(Main main, TenantIdentifier tenantIdentifier) {
        for (TenantConfig tenant : MultitenancyHelper.getInstance(main).getAllTenants()) {
            if (tenant.tenantIdentifier.equals(tenantIdentifier)) {
                return tenant;
            }
        }
        return null;
    }

    private static TenantConfig tenantConfig(TenantIdentifier tenantIdentifier, boolean emailPasswordEnabled) {
        return new TenantConfig(tenantIdentifier, new EmailPasswordConfig(emailPasswordEnabled),
                new ThirdPartyConfig(false, null), new PasswordlessConfig(false), null, null, new JsonObject());
    }

    @Test
    public void tenantCreateUpdateAndDeleteReachTheOtherCore() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            TenantIdentifier app = new TenantIdentifier(null, "ci-app", null);

            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(app, false), false);
            waitUntil("the other core has the new app", () -> tenantIn(coreB, app) != null);
            assertFalse(tenantIn(coreB, app).emailPasswordConfig.enabled);

            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(app, true), false);
            waitUntil("the other core has the updated config",
                    () -> tenantIn(coreB, app) != null && tenantIn(coreB, app).emailPasswordConfig.enabled);

            Multitenancy.deleteApp(app.toAppIdentifier(), a.getProcess());
            waitUntil("the other core dropped the app", () -> tenantIn(coreB, app) == null);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void enabledFeaturesChangeReachesTheOtherCore() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(false);
        TestingProcessManager.TestingProcess b = startCore(false);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            // a stored value, read once, so the other core caches "no features" (for 4 hours); a missing row is
            // not cached, every read of it goes to the database
            writeEnabledFeatures(a.getProcess(), "[]", false);
            assertEquals(0, FeatureFlag.getInstance(coreB).getEnabledFeatures().length);
            ProcessState.getInstance(coreB).clear();

            // what EEFeatureFlag does when the license changes, without the license server round trip
            writeEnabledFeatures(a.getProcess(), "[\"MULTI_TENANCY\"]", true);
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, 5000));
            assertTrue(hasMultitenancy(coreB));

            // control: the same write without the message stays invisible to the other core's cache
            writeEnabledFeatures(a.getProcess(), "[]", false);
            Thread.sleep(1500);
            assertTrue(hasMultitenancy(coreB));
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void aChangeMadeWhileTheListenerWasDisconnectedIsPickedUpOnReconnect() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            ProcessState.getInstance(coreB).clear();

            // drop every listener connection; the change below is published while (at least) the other core's
            // listener is reconnecting, so it may never see the message itself
            assertTrue(terminateListenerConnections(a.getProcess()) >= 2);
            TenantIdentifier app = new TenantIdentifier(null, "ci-reconnect", null);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(app, true), false);

            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_LISTENING, 10000));
            waitUntil("the other core has the app after reconnecting", () -> tenantIn(coreB, app) != null);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void turnedOffMeansNoListenerConnection() throws Exception {
        Utils.setValueInConfig("cache_invalidation_notifications_enabled", "false");
        TestingProcessManager.TestingProcess a = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            // give a subscription time to show up, if one was (wrongly) made
            Thread.sleep(1500);
            assertEquals(0, countListenerConnections(a.getProcess()));
            assertNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_LISTENING, 100));

            // writes still work without the message
            TenantIdentifier app = new TenantIdentifier(null, "ci-off", null);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(app, true), false);
            assertNotNull(tenantIn(a.getProcess(), app));
        } finally {
            a.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    private static boolean hasMultitenancy(Main main) {
        try {
            return Arrays.asList(FeatureFlag.getInstance(main).getEnabledFeatures())
                    .contains(EE_FEATURES.MULTI_TENANCY);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void writeEnabledFeatures(Main main, String featuresJson, boolean publish) throws Exception {
        SQLStorage storage = (SQLStorage) StorageLayer.getBaseStorage(main);
        storage.startTransaction(con -> {
            storage.setKeyValue_Transaction(TenantIdentifier.BASE_TENANT, con, "FEATURE_FLAG",
                    new KeyValueInfo(featuresJson));
            if (publish) {
                CacheInvalidation.publishFeatureFlagChange_Transaction(main, storage, con,
                        TenantIdentifier.BASE_TENANT.toAppIdentifier());
            }
            storage.commitTransaction(con);
            return null;
        });
    }

    private static int terminateListenerConnections(Main main) throws Exception {
        return queryInt(main, "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity"
                + " WHERE application_name = ? AND datname = current_database()");
    }

    private static int countListenerConnections(Main main) throws Exception {
        return queryInt(main, "SELECT count(*) FROM pg_stat_activity"
                + " WHERE application_name = ? AND datname = current_database()");
    }

    private static int queryInt(Main main, String sql) throws Exception {
        SQLStorage storage = (SQLStorage) StorageLayer.getBaseStorage(main);
        return storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            try (PreparedStatement pst = sqlCon.prepareStatement(sql)) {
                pst.setString(1, LISTENER_APPLICATION_NAME);
                try (ResultSet rs = pst.executeQuery()) {
                    rs.next();
                    int result = rs.getInt(1);
                    storage.commitTransaction(con);
                    return result;
                }
            }
        });
    }
}
