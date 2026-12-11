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
import io.supertokens.ProcessState;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.multitenant.api.TestMultitenancyAPIHelper;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * The tenant groups of {@link StorageLayer#getTenantsWithUniqueUserPoolId} are in a predictable order, so the
 * representative tenant per-storage cronjobs run with (each group's first tenant) doesn't depend on hash order:
 * the public app before other apps, each app's public tenant before its other tenants, and names in order after
 * that.
 */
public class TenantGroupOrderTest {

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

    @Test
    public void theGroupStartsWithThePublicTenantAndIsOrderedByName() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        process.getProcess().setForceInMemoryDB();
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        TenantIdentifier base = new TenantIdentifier(null, null, null);
        // Created out of order, with names that sort before "public", all on the same in-memory storage.
        TestMultitenancyAPIHelper.createTenant(process.getProcess(), base, "zz", true, true, true, new JsonObject());
        TestMultitenancyAPIHelper.createTenant(process.getProcess(), base, "aa", true, true, true, new JsonObject());
        TestMultitenancyAPIHelper.createApp(process.getProcess(), base, "aaa", true, true, true, new JsonObject());
        TestMultitenancyAPIHelper.createTenant(process.getProcess(), new TenantIdentifier(null, "aaa", null), "a1",
                true, true, true, new JsonObject());

        List<TenantIdentifier> expected = List.of(
                new TenantIdentifier(null, "public", "public"),
                new TenantIdentifier(null, "public", "aa"),
                new TenantIdentifier(null, "public", "zz"),
                new TenantIdentifier(null, "aaa", "public"),
                new TenantIdentifier(null, "aaa", "a1"));

        List<TenantIdentifier> group = null;
        for (List<TenantIdentifier> g : StorageLayer.getTenantsWithUniqueUserPoolId(process.getProcess())) {
            if (g.contains(new TenantIdentifier(null, null, null))) {
                group = g;
            }
        }
        assertNotNull(group);
        assertEquals(expected, new ArrayList<>(group));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }
}
