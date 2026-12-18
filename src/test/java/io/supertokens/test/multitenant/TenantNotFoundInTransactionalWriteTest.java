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

package io.supertokens.test.multitenant;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.featureflag.EEFeatureFlagInterface;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.multitenancy.*;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.Utils;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.junit.Assert.*;

/**
 * The tenant config and the enabled features are written in a transaction that also carries the cache invalidation
 * message. A tenant or app that is missing must still surface as {@link TenantOrAppNotFoundException}, on every
 * storage: callers depend on it (addNewOrUpdateAppOrTenant retries as a create when the tenant was deleted in
 * between).
 */
public class TenantNotFoundInTransactionalWriteTest {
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

    private static TenantConfig tenantConfig(TenantIdentifier tenantIdentifier) {
        return new TenantConfig(tenantIdentifier, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                new PasswordlessConfig(true), null, null, new JsonObject());
    }

    private TestingProcessManager.TestingProcess startProcess() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        return process;
    }

    private static Throwable failureOf(Method method, Object target, Object... args) throws Exception {
        method.setAccessible(true);
        try {
            method.invoke(target, args);
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
        return null;
    }

    @Test
    public void overwritingTheConfigOfAMissingTenantThrowsTenantOrAppNotFound() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL) {
            return;
        }
        Main main = process.getProcess();
        TenantConfig missing = tenantConfig(new TenantIdentifier(null, null, "gone"));

        // what the storage itself reports for a tenant that does not exist
        try {
            StorageLayer.getMultitenancyStorage(main).overwriteTenantConfig(missing);
            fail("the storage should report a missing tenant");
        } catch (TenantOrAppNotFoundException expected) {
        }

        Throwable failure = failureOf(Multitenancy.class.getDeclaredMethod("overwriteTenantConfigInBaseStorage",
                Main.class, TenantConfig.class), null, main, missing);
        assertNotNull("overwriting a missing tenant should fail", failure);
        assertTrue("expected TenantOrAppNotFoundException but got " + failure,
                failure instanceof TenantOrAppNotFoundException);

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    @Test
    public void savingTheEnabledFeaturesOfAnAppMissingFromItsStorageThrowsTenantOrAppNotFound() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL) {
            return;
        }
        Main main = process.getProcess();
        TenantIdentifier app = new TenantIdentifier(null, "a1", null);
        Multitenancy.addNewOrUpdateAppOrTenant(main, tenantConfig(app), false);

        EEFeatureFlagInterface eeFeatureFlag = FeatureFlag.getInstance(main, app.toAppIdentifier())
                .getEeFeatureFlagInstance();
        if (eeFeatureFlag == null) {
            return;
        }

        // the app is still loaded in this core, but its rows are gone from its storage (as when another core
        // instance is part-way through deleting it)
        ((MultitenancyStorage) StorageLayer.getStorage(app, main)).deleteTenantIdInTargetStorage(app);

        Throwable failure = failureOf(eeFeatureFlag.getClass().getDeclaredMethod("setEnabledEEFeaturesInDb",
                EE_FEATURES[].class), eeFeatureFlag, (Object) new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        assertNotNull("saving the enabled features of a missing app should fail", failure);
        assertTrue("expected TenantOrAppNotFoundException but got " + failure,
                failure instanceof TenantOrAppNotFoundException);

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }
}
