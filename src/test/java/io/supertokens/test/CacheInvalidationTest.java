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
import io.supertokens.ResourceDistributor;
import io.supertokens.cacheInvalidation.CacheInvalidation;
import io.supertokens.config.Config;
import io.supertokens.cronjobs.CronTaskTest;
import io.supertokens.emailpassword.EmailPassword;
import io.supertokens.cronjobs.syncCoreConfigWithDb.SyncCoreConfigWithDb;
import io.supertokens.featureflag.EEFeatureFlagInterface;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.multitenancy.*;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.session.Session;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.useridmapping.UserIdMapping;
import io.supertokens.useridmapping.UserIdMappingOptOut;
import io.supertokens.useridmapping.UserIdType;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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

    // a core reloads once when it starts listening; a test that counts on a later reload waits for this one first
    private static void awaitFirstReload(TestingProcessManager.TestingProcess process) throws InterruptedException {
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, 5000));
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

    private static TenantConfig tenantConfigWithTokenLifetime(TenantIdentifier tenantIdentifier, long lifetimeMs) {
        JsonObject coreConfig = new JsonObject();
        coreConfig.addProperty("email_verification_token_lifetime", lifetimeMs);
        return new TenantConfig(tenantIdentifier, new EmailPasswordConfig(false), new ThirdPartyConfig(false, null),
                new PasswordlessConfig(false), null, null, coreConfig);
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
    public void aChangeNoMessageToldOfIsPickedUpWhenTheListenerReconnects() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);

            // an app written without the message, which is what a change committed while the other core was not
            // listening looks like to it
            TenantIdentifier app = new TenantIdentifier(null, "ci-reconnect", null);
            StorageLayer.getMultitenancyStorage(a.getProcess()).createTenant(tenantConfig(app, true));
            ((MultitenancyStorage) StorageLayer.getBaseStorage(a.getProcess())).addTenantIdInTargetStorage(app);
            Thread.sleep(1500);
            assertNull(tenantIn(coreB, app));

            // only reconnecting can tell the other core now
            ProcessState.getInstance(coreB).clear();
            assertTrue(terminateListenerConnections(a.getProcess()) >= 2);
            awaitListening(b);
            waitUntil("the other core has the app after reconnecting", () -> tenantIn(coreB, app) != null);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void aFloodOfMessagesDoesNotMakeTheOtherCoreReloadBackToBack() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            Thread.sleep(1500);
            ProcessState.getInstance(coreB).clear();

            // what any role that can connect to the database can do: messages that look like another core's
            long floodMs = 3000;
            long end = System.currentTimeMillis() + floodMs;
            while (System.currentTimeMillis() < end) {
                publish(a.getProcess(), "1|not-a-core|tc||public|public");
                Thread.sleep(20);
            }
            int reloads = ProcessState.getInstance(coreB)
                    .getEventsByName(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED).size();
            assertTrue(reloads >= 1);
            // one per 200 ms debounce would be about 15
            assertTrue("reloaded " + reloads + " times in " + floodMs + " ms", reloads <= 4);

            // a real change right after the flood still arrives
            TenantIdentifier app = new TenantIdentifier(null, "ci-flood", null);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(app, true), false);
            waitUntil("the other core has the new app", () -> tenantIn(coreB, app) != null);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void aTenantMessageReloadsOnlyTheTenantItNames() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            TenantIdentifier named = new TenantIdentifier(null, "ci-named", null);
            TenantIdentifier other = new TenantIdentifier(null, "ci-other", null);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(named, false), false);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(other, false), false);
            waitUntil("the other core has both apps",
                    () -> tenantIn(coreB, named) != null && tenantIn(coreB, other) != null);
            Thread.sleep(1500);

            // a change no message tells of, then a message about the other app
            StorageLayer.getMultitenancyStorage(a.getProcess()).overwriteTenantConfig(tenantConfig(other, true));
            ProcessState.getInstance(coreB).clear();
            publish(a.getProcess(), "1|not-a-core|tc||ci-named|public");
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, 5000));
            // only the app the message names was compared with the database
            assertFalse(tenantIn(coreB, other).emailPasswordConfig.enabled);

            publish(a.getProcess(), "1|not-a-core|tc||ci-other|public");
            waitUntil("the other core has the named app's change",
                    () -> tenantIn(coreB, other).emailPasswordConfig.enabled);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void aMessageThatArrivesWhileTheStoragesAreReloadedIsNotLost() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            TenantIdentifier app = new TenantIdentifier(null, "ci-during-reload", null);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(app, false), false);
            waitUntil("the other core has the app", () -> tenantIn(coreB, app) != null);
            Thread.sleep(1500);

            // a change no message tells of yet
            StorageLayer.getMultitenancyStorage(a.getProcess()).overwriteTenantConfig(tenantConfig(app, true));

            // the message naming the app arrives while the other core's storages are being reloaded (the same
            // storage objects are put back, so the listener keeps its connection)
            whileTheStoragesAreBeingReloaded(coreB, () -> {
                publish(a.getProcess(), "1|not-a-core|tc||ci-during-reload|public");
                Thread.sleep(1000);
            });

            waitUntil("the other core has the change the message named",
                    () -> tenantIn(coreB, app).emailPasswordConfig.enabled);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    // The reload after a reconnect is what covers the messages lost while not listening, so it must happen also
    // when the listener reconnects while the storages are being reloaded.
    @Test
    public void aReconnectWhileTheStoragesAreBeingReloadedStillReloads() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);

            // an app written without the message: only reconnecting can tell the other core
            TenantIdentifier app = new TenantIdentifier(null, "ci-reconnect-during-reload", null);
            StorageLayer.getMultitenancyStorage(a.getProcess()).createTenant(tenantConfig(app, true));
            ((MultitenancyStorage) StorageLayer.getBaseStorage(a.getProcess())).addTenantIdInTargetStorage(app);

            ProcessState.getInstance(coreB).clear();
            whileTheStoragesAreBeingReloaded(coreB, () -> {
                assertTrue(terminateListenerConnections(a.getProcess()) >= 2);
                awaitListening(b);
            });
            waitUntil("the other core has the app after reconnecting", () -> tenantIn(coreB, app) != null);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    // Applying an enabled features message looks the app's storage up. If that happens while the storages are
    // being reloaded, the app must not be taken for a deleted one: its features would stay cached for hours.
    @Test
    public void anEnabledFeaturesMessageAppliedWhileTheStoragesAreBeingReloadedIsNotLost() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(false);
        TestingProcessManager.TestingProcess b = startCore(false);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            // a stored value, read once, so the other core caches "no features"
            writeEnabledFeatures(a.getProcess(), "[]", false);
            assertEquals(0, FeatureFlag.getInstance(coreB).getEnabledFeatures().length);
            ProcessState.getInstance(coreB).clear();

            whileTheStoragesAreBeingReloaded(coreB, () -> {
                writeEnabledFeatures(a.getProcess(), "[\"MULTI_TENANCY\"]", true);
                // the message is applied on a thread of its own, after a short delay: wait until that has got
                // to the storage lookup (where it waits for the lock) or, if it does not wait, has finished
                b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, 3000);
            });
            waitUntil("the other core has the feature", () -> hasMultitenancy(coreB));
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    // Runs the action in the state StorageLayer.loadAllTenantStorage is in halfway through: the resource lock is
    // held and the storages are out of the resource distributor; they are put back before the lock is released.
    private static void whileTheStoragesAreBeingReloaded(Main main, Action action) throws Exception {
        ResourceDistributor resources = main.getResourceDistributor();
        resources.withResourceDistributorLock(() -> {
            Map<ResourceDistributor.KeyClass, ResourceDistributor.SingletonResource> storages =
                    resources.getAllResourcesWithResourceKey(StorageLayer.RESOURCE_KEY);
            resources.clearAllResourcesWithResourceKey(StorageLayer.RESOURCE_KEY);
            try {
                action.run();
            } catch (Exception e) {
                throw new ResourceDistributor.FuncException(e);
            } finally {
                storages.forEach((key, storage) -> resources.setResource(key.getTenantIdentifier(),
                        StorageLayer.RESOURCE_KEY, storage));
            }
            return null;
        });
    }

    @Test
    public void enabledFeaturesMessagesNamingAppsThisCoreDoesNotHaveDoNotWaitForTheResourceLock() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(false);
        TestingProcessManager.TestingProcess b = startCore(false);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            Thread.sleep(1500);
            ProcessState.getInstance(coreB).clear();

            // what any role that can connect to the database can send: apps that don't exist, on an unknown
            // connection URI domain and on the default one. Looking each up would walk every resource under the
            // lock the tenant writes and the config sync of that core need.
            CountDownLatch release = new CountDownLatch(1);
            holdResourceLockUntil(coreB, release);
            try {
                String[] messages = new String[200];
                for (int i = 0; i < messages.length; i++) {
                    messages[i] = i % 2 == 0 ? "1|not-a-core|ff|no-such-domain-" + i + ".example|public"
                            : "1|not-a-core|ff||no-such-app-" + i;
                }
                publish(a.getProcess(), messages);
                assertNotNull("the messages were applied without waiting for the resource lock",
                        b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, 5000));
            } finally {
                release.countDown();
            }
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void tenantsNamedInOneBatchAreReloadedTogether() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            TenantIdentifier[] apps = new TenantIdentifier[3];
            for (int i = 0; i < apps.length; i++) {
                apps[i] = new TenantIdentifier(null, "ci-batch-" + i, null);
                Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(apps[i], false), false);
            }
            TenantIdentifier unnamed = new TenantIdentifier(null, "ci-batch-unnamed", null);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(unnamed, false), false);
            waitUntil("the other core has the apps", () -> tenantIn(coreB, apps[2]) != null
                    && tenantIn(coreB, unnamed) != null);
            Thread.sleep(1500);

            // core config changes no message tells of (a tenant's config is reloaded only when its core config
            // changes), then one batch of messages naming three of the four apps
            for (TenantIdentifier app : apps) {
                StorageLayer.getMultitenancyStorage(a.getProcess()).overwriteTenantConfig(
                        tenantConfigWithTokenLifetime(app, 2000));
            }
            StorageLayer.getMultitenancyStorage(a.getProcess()).overwriteTenantConfig(
                    tenantConfigWithTokenLifetime(unnamed, 2000));
            ProcessState.getInstance(coreB).clear();
            publish(a.getProcess(), "1|not-a-core|tc||ci-batch-0|public", "1|not-a-core|tc||ci-batch-1|public",
                    "1|not-a-core|tc||ci-batch-2|public");
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, 5000));

            for (TenantIdentifier app : apps) {
                assertEquals(app.getAppId(), 2000,
                        Config.getConfig(app, coreB).getEmailVerificationTokenLifetime());
            }
            assertNotEquals(2000, Config.getConfig(unnamed, coreB).getEmailVerificationTokenLifetime());
            // one comparison with the database and one reload for the whole batch, not one per named app
            assertEquals(1, ProcessState.getInstance(coreB)
                    .getEventsByName(ProcessState.PROCESS_STATE.TENANTS_CHANGED_DURING_REFRESH_FROM_DB).size());
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void moreTenantMessagesThanAreRememberedRefreshEveryTenant() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            TenantIdentifier app = new TenantIdentifier(null, "ci-unnamed", null);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), tenantConfig(app, false), false);
            waitUntil("the other core has the app", () -> tenantIn(coreB, app) != null);
            Thread.sleep(1500);

            // a change no message names the app of
            StorageLayer.getMultitenancyStorage(a.getProcess()).overwriteTenantConfig(tenantConfig(app, true));

            // more tenants than are remembered one by one (20), none of which exists
            String[] messages = new String[30];
            for (int i = 0; i < messages.length; i++) {
                messages[i] = "1|not-a-core|tc||no-such-app-" + i + "|public";
            }
            publish(a.getProcess(), messages);
            waitUntil("the other core refreshed every tenant", () -> tenantIn(coreB, app).emailPasswordConfig.enabled);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void aLicenseSyncThatChangesNothingSendsNoMessage() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(false);
        TestingProcessManager.TestingProcess b = startCore(false);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            EEFeatureFlagInterface eeFeatureFlag = FeatureFlag.getInstance(a.getProcess()).getEeFeatureFlagInstance();
            if (eeFeatureFlag == null) {
                return;
            }
            // without a license the sync stores no features; a different stored value makes the first one a change
            writeEnabledFeatures(a.getProcess(), "[\"MULTI_TENANCY\"]", false);
            Thread.sleep(1500);
            ProcessState.getInstance(coreB).clear();
            eeFeatureFlag.syncFeatureFlagWithLicenseKey();
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, 5000));

            Thread.sleep(1500);
            ProcessState.getInstance(coreB).clear();
            eeFeatureFlag.syncFeatureFlagWithLicenseKey();
            Thread.sleep(1500);
            assertNull(ProcessState.getInstance(coreB)
                    .getLastEventByName(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED));
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void moreEnabledFeaturesMessagesThanAreRememberedReloadEveryAppOfTheDatabase() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(false);
        TestingProcessManager.TestingProcess b = startCore(false);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            writeEnabledFeatures(a.getProcess(), "[]", false);
            assertEquals(0, FeatureFlag.getInstance(coreB).getEnabledFeatures().length);

            // a change no message names the app of
            writeEnabledFeatures(a.getProcess(), "[\"MULTI_TENANCY\"]", false);
            assertFalse(hasMultitenancy(coreB));

            // more apps than are remembered one by one (1000), none of which exists
            String[] messages = new String[1500];
            for (int i = 0; i < messages.length; i++) {
                messages[i] = "1|not-a-core|ff||no-such-app-" + i;
            }
            publish(a.getProcess(), messages);
            waitUntil("the other core reloaded the apps of the database", () -> hasMultitenancy(coreB));
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void shutdownWaitsForAReloadThatIsAlreadyRunning() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        CountDownLatch releaseLock = new CountDownLatch(1);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);

            // the other core's reload cannot get past the lock it loads tenants under
            holdResourceLockUntil(coreB, releaseLock);
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(),
                    tenantConfig(new TenantIdentifier(null, "ci-shutdown", null), true), false);
            waitUntil("the other core's reload is waiting for the lock", () -> Thread.getAllStackTraces().keySet()
                    .stream().anyMatch(t -> t.getName().equals("supertokens-cache-invalidation")
                            && t.getState() == Thread.State.BLOCKED));

            Thread shutdown = new Thread(() -> CacheInvalidation.shutdown(coreB));
            shutdown.start();
            shutdown.join(1000);
            assertTrue("shutdown returned while the reload was still running", shutdown.isAlive());

            releaseLock.countDown();
            shutdown.join(10000);
            assertFalse(shutdown.isAlive());
        } finally {
            releaseLock.countDown();
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    // An app is created in two steps: its config in the base storage, then its row in its own storage, which its
    // signing keys refer to. The other cores must hear of it after the second step, or they load an app they
    // cannot create keys for.
    @Test
    public void theOtherCoreHearsOfANewAppOnlyOnceItIsInItsOwnStorage() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        CountDownLatch releaseLock = new CountDownLatch(1);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreA = a.getProcess();
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            TenantIdentifier app = new TenantIdentifier(null, "ci-two-steps", null);

            // holds the creating core between the two steps: its second one, an insert, waits for this lock
            holdLockAgainstWritesToTheAppsTableUntil((SQLStorage) StorageLayer.getBaseStorage(coreA), releaseLock);
            AtomicReference<Exception> failure = new AtomicReference<>();
            Thread creator = new Thread(() -> {
                try {
                    Multitenancy.addNewOrUpdateAppOrTenant(coreA, tenantConfig(app, true), false);
                } catch (Exception e) {
                    failure.set(e);
                }
            });
            creator.start();
            waitUntil("the app's config is in the base storage", () -> isInBaseStorage(coreA, app));
            Thread.sleep(1500);
            assertTrue(creator.isAlive());
            assertNull("the other core was told of the app before it was in its own storage",
                    tenantIn(coreB, app));

            releaseLock.countDown();
            creator.join(10000);
            assertFalse(creator.isAlive());
            assertNull(failure.get());
            waitUntil("the other core can create a session for the new app", () -> canCreateSession(coreB, app));
        } finally {
            releaseLock.countDown();
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    // Tenant configs live in the base database only, so a "tenant configs changed" message that arrives from
    // another database (a tenant's own) is not from a core and must not cause a reload.
    @Test
    public void aTenantConfigMessageFromADatabaseThatIsNotTheBaseOneIsIgnored() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = startCore(true);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            SQLStorage tenantDatabase = createTenantWithItsOwnDatabase(a.getProcess(), coreB);

            // an app written without the message, so only a reload of the tenant list shows it to the other core
            TenantIdentifier app = new TenantIdentifier(null, "ci-scope", null);
            StorageLayer.getMultitenancyStorage(a.getProcess()).createTenant(tenantConfig(app, true));
            ((MultitenancyStorage) StorageLayer.getBaseStorage(a.getProcess())).addTenantIdInTargetStorage(app);

            publish(tenantDatabase, "1|not-a-core|tc||public|public");
            Thread.sleep(2500);
            assertNull("a message from a tenant's database made the other core reload the tenant list",
                    tenantIn(coreB, app));

            // control: the same message on the base database does
            publish((SQLStorage) StorageLayer.getBaseStorage(a.getProcess()), "1|not-a-core|tc||public|public");
            waitUntil("the other core has the app", () -> tenantIn(coreB, app) != null);
        } finally {
            a.kill();
            b.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    // An app's enabled features live in the app's own database, so a message that names an app of another
    // database is not from a core and must not make the other core read that app's features.
    @Test
    public void anEnabledFeaturesMessageFromADatabaseThatDoesNotHoldTheAppIsIgnored() throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        // without the features set for testing: this core reads them from the database, and caches them
        TestingProcessManager.TestingProcess b = startCore(false);
        try {
            if (!usesPostgres(a)) {
                return;
            }
            awaitListening(a);
            awaitListening(b);
            Main coreB = b.getProcess();
            awaitFirstReload(b);
            SQLStorage tenantDatabase = createTenantWithItsOwnDatabase(a.getProcess(), coreB);

            writeEnabledFeatures(a.getProcess(), "[]", false);
            waitUntil("the other core caches that no features are enabled", () -> !hasMultitenancy(coreB));
            // a change of the base app's features that no message tells of
            writeEnabledFeatures(a.getProcess(), "[\"MULTI_TENANCY\"]", false);
            assertFalse(hasMultitenancy(coreB));

            // the base app, named on the tenant's database
            publish(tenantDatabase, "1|not-a-core|ff||public");
            Thread.sleep(2500);
            assertFalse("a message from another database made the other core reload the app's enabled features",
                    hasMultitenancy(coreB));

            // control: the same message on the app's own database does
            publish((SQLStorage) StorageLayer.getBaseStorage(a.getProcess()), "1|not-a-core|ff||public");
            waitUntil("the other core reloaded the enabled features", () -> hasMultitenancy(coreB));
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

    @Test
    public void withoutTheMessageTheOtherCoreKeepsSkippingMappingReadsAfterTheFlagIsTurnedOff() throws Exception {
        Utils.setValueInConfig("cache_invalidation_notifications_enabled", "false");
        assertMappingSeenByTheOtherCore(false);
    }

    @Test
    public void withTheMessageTheOtherCoreReadsMappingsRightAfterTheFlagIsTurnedOff() throws Exception {
        assertMappingSeenByTheOtherCore(true);
    }

    // disable_user_id_mapping lives in the app's core config, so it is as stale on another core as the tenant
    // configs are. A turns the flag off and creates a mapping; B still skips mapping reads until it reloads the
    // configs: before this change at its next poll (pushed out of reach here), now on the message.
    private static void assertMappingSeenByTheOtherCore(boolean notificationsOn) throws Exception {
        TestingProcessManager.TestingProcess a = startCore(true);
        TestingProcessManager.TestingProcess b = null;
        try {
            if (!usesPostgres(a)) {
                return;
            }
            TenantIdentifier tenant = new TenantIdentifier(null, "ci-mapping", null);
            AppIdentifier app = tenant.toAppIdentifier();
            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), appConfigWithMappingDisabled(tenant, true), false);

            // B starts with the flag on and finds no mappings, so it skips mapping reads for the app
            b = startCore(true);
            Main coreB = b.getProcess();
            if (notificationsOn) {
                awaitListening(a);
                awaitListening(b);
            }
            waitUntil("the other core skips mapping reads", () -> UserIdMappingOptOut.isReadSkipped(coreB, app));

            Multitenancy.addNewOrUpdateAppOrTenant(a.getProcess(), appConfigWithMappingDisabled(tenant, false),
                    false);
            Storage storageA = StorageLayer.getStorage(tenant, a.getProcess());
            AuthRecipeUserInfo user = EmailPassword.signUp(tenant, storageA, a.getProcess(), "ci@example.com",
                    "password123");
            UserIdMapping.createUserIdMapping(a.getProcess(), app, new Storage[]{storageA},
                    user.getSupertokensUserId(), "ci-external-id", null, false);

            Storage storageB = StorageLayer.getStorage(tenant, coreB);
            if (notificationsOn) {
                waitUntil("the other core reads the new mapping", () -> mappingOf(coreB, app, storageB,
                        user.getSupertokensUserId()) != null);
                assertEquals("ci-external-id",
                        mappingOf(coreB, app, storageB, user.getSupertokensUserId()).externalUserId);
            } else {
                // the mapping exists, but B still answers as if the app had none
                Thread.sleep(1500);
                assertTrue(UserIdMappingOptOut.isReadSkipped(coreB, app));
                assertNull(mappingOf(coreB, app, storageB, user.getSupertokensUserId()));
                assertNotNull(mappingOf(a.getProcess(), app, storageA, user.getSupertokensUserId()));
            }
        } finally {
            a.kill();
            assertNotNull(a.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            if (b != null) {
                b.kill();
                assertNotNull(b.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            }
        }
    }

    private static io.supertokens.pluginInterface.useridmapping.UserIdMapping mappingOf(Main main, AppIdentifier app,
                                                                                       Storage storage,
                                                                                       String userId) {
        try {
            return UserIdMapping.getUserIdMapping(main, app, storage, userId, UserIdType.SUPERTOKENS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static TenantConfig appConfigWithMappingDisabled(TenantIdentifier tenant, boolean disabled) {
        JsonObject coreConfig = new JsonObject();
        coreConfig.addProperty("disable_user_id_mapping", disabled);
        return new TenantConfig(tenant, new EmailPasswordConfig(true), new ThirdPartyConfig(false, null),
                new PasswordlessConfig(false), null, null, coreConfig);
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

    private static void publish(Main main, String... payloads) throws Exception {
        publish((SQLStorage) StorageLayer.getBaseStorage(main), payloads);
    }

    private static void publish(SQLStorage storage, String... payloads) throws Exception {
        storage.startTransaction(con -> {
            for (String payload : payloads) {
                storage.publishCacheInvalidation_Transaction(con, payload);
            }
            storage.commitTransaction(con);
            return null;
        });
    }

    // Holds the lock a core loads tenants under until the latch is released; returns once it is held.
    private static void holdResourceLockUntil(Main main, CountDownLatch release) throws InterruptedException {
        CountDownLatch lockHeld = new CountDownLatch(1);
        Thread lockHolder = new Thread(() -> {
            try {
                main.getResourceDistributor().withResourceDistributorLock(() -> {
                    lockHeld.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                });
            } catch (ResourceDistributor.FuncException e) {
                throw new IllegalStateException(e);
            }
        });
        lockHolder.start();
        lockHeld.await();
    }

    // Holds a lock that keeps new rows out of the apps table (reads go on) until the latch is released; returns
    // once it is held.
    private static void holdLockAgainstWritesToTheAppsTableUntil(SQLStorage storage, CountDownLatch release)
            throws InterruptedException {
        CountDownLatch lockHeld = new CountDownLatch(1);
        Thread lockHolder = new Thread(() -> {
            try {
                storage.startTransaction(con -> {
                    Connection sqlCon = (Connection) con.getConnection();
                    try (PreparedStatement pst = sqlCon.prepareStatement(
                            "LOCK TABLE apps IN SHARE ROW EXCLUSIVE MODE")) {
                        pst.execute();
                        lockHeld.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        storage.commitTransaction(con);
                        return null;
                    }
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        lockHolder.start();
        assertTrue(lockHeld.await(10, TimeUnit.SECONDS));
    }

    private static boolean isInBaseStorage(Main main, TenantIdentifier tenantIdentifier) {
        try {
            for (TenantConfig tenant : StorageLayer.getMultitenancyStorage(main).getAllTenants()) {
                if (tenant.tenantIdentifier.equals(tenantIdentifier)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean canCreateSession(Main main, TenantIdentifier tenantIdentifier) {
        try {
            return Session.createNewSession(tenantIdentifier, StorageLayer.getStorage(tenantIdentifier, main), main,
                    "user-id", new JsonObject(), new JsonObject()) != null;
        } catch (Exception e) {
            return false;
        }
    }

    // A tenant on a database of its own, created through one core; returns that database once both cores listen
    // on it too.
    private static SQLStorage createTenantWithItsOwnDatabase(Main main, Main otherCore) throws Exception {
        TenantIdentifier tenant = new TenantIdentifier(null, null, "ci-own-db");
        JsonObject coreConfig = new JsonObject();
        StorageLayer.getBaseStorage(main).modifyConfigToAddANewUserPoolForTesting(coreConfig, 1);
        Multitenancy.addNewOrUpdateAppOrTenant(main, new TenantConfig(tenant, new EmailPasswordConfig(true),
                new ThirdPartyConfig(false, null), new PasswordlessConfig(false), null, null, coreConfig), false);
        waitUntil("the other core has the tenant", () -> tenantIn(otherCore, tenant) != null);
        SQLStorage tenantDatabase = (SQLStorage) StorageLayer.getStorage(tenant, main);
        assertNotEquals(StorageLayer.getBaseStorage(main).getUserPoolId(), tenantDatabase.getUserPoolId());
        waitUntil("both cores listen on the tenant's database",
                () -> countListenerConnections(tenantDatabase) == 2);
        // each core reloads once when it starts listening on a database: let that pass
        Thread.sleep(2500);
        return tenantDatabase;
    }

    private static int terminateListenerConnections(Main main) throws Exception {
        return queryInt((SQLStorage) StorageLayer.getBaseStorage(main),
                "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity"
                        + " WHERE application_name = ? AND datname = current_database()");
    }

    private static int countListenerConnections(Main main) throws Exception {
        return countListenerConnections((SQLStorage) StorageLayer.getBaseStorage(main));
    }

    private static int countListenerConnections(SQLStorage storage) {
        try {
            return queryInt(storage, "SELECT count(*) FROM pg_stat_activity"
                    + " WHERE application_name = ? AND datname = current_database()");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static int queryInt(SQLStorage storage, String sql) throws Exception {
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
