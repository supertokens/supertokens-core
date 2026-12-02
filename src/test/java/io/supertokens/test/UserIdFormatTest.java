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
import io.supertokens.bulkimport.BulkImportUserUtils;
import io.supertokens.emailpassword.EmailPassword;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.passwordless.Passwordless;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.bulkimport.BulkImportUser;
import io.supertokens.pluginInterface.multitenancy.EmailPasswordConfig;
import io.supertokens.pluginInterface.multitenancy.PasswordlessConfig;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.session.Session;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.bulkimport.BulkImportTestUtils;
import io.supertokens.thirdparty.ThirdParty;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class UserIdFormatTest {
    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    @Test
    public void userIdsAndSessionHandlesAreV4ByDefault() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        for (String id : newIds(process.getProcess(), TenantIdentifier.BASE_TENANT)) {
            assertEquals(4, UUID.fromString(id).version());
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    @Test
    public void userIdsAndSessionHandlesAreV7AndInCreationOrderWhenEnabled() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("user_id_format", "V7");
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        List<String> ids = newIds(process.getProcess(), TenantIdentifier.BASE_TENANT);
        for (int i = 0; i < ids.size(); i++) {
            assertEquals(7, UUID.fromString(ids.get(i)).version());
            if (i > 0) {
                assertTrue(ids.get(i - 1).compareTo(ids.get(i)) < 0);
            }
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    @Test
    public void theFormatIsSetPerApp() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL) {
            return;
        }

        TenantIdentifier v7App = new TenantIdentifier(null, "v7app", null);
        JsonObject config = new JsonObject();
        config.addProperty("user_id_format", "V7");
        Multitenancy.addNewOrUpdateAppOrTenant(process.getProcess(), TenantIdentifier.BASE_TENANT,
                new TenantConfig(v7App, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, config));
        // a tenant uses the format of its app
        TenantIdentifier v7Tenant = new TenantIdentifier(null, "v7app", "t1");
        Multitenancy.addNewOrUpdateAppOrTenant(process.getProcess(), v7App,
                new TenantConfig(v7Tenant, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, new JsonObject()));

        for (String id : newIds(process.getProcess(), v7App)) {
            assertEquals(7, UUID.fromString(id).version());
        }
        for (String id : newIds(process.getProcess(), v7Tenant)) {
            assertEquals(7, UUID.fromString(id).version());
        }
        for (String id : newIds(process.getProcess(), TenantIdentifier.BASE_TENANT)) {
            assertEquals(4, UUID.fromString(id).version());
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    @Test
    public void bulkImportedUsersGetTheirIdInTheAppFormatWhenSubmitted() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("user_id_format", "V7");
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        FeatureFlagTestContent.getInstance(process.getProcess()).setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES,
                new EE_FEATURES[]{EE_FEATURES.ACCOUNT_LINKING, EE_FEATURES.MFA});

        JsonObject submitted = BulkImportTestUtils.generateBulkImportUserWithRoles(1, List.of("public"), 0,
                List.of()).get(0).toJsonObject();
        BulkImportUser user = new BulkImportUserUtils(new String[0]).createBulkImportUserFromJSON(
                process.getProcess(), TenantIdentifier.BASE_TENANT.toAppIdentifier(), submitted,
                BulkImportUserUtils.IDMode.GENERATE);
        assertTrue(user.loginMethods.size() > 1);
        String previous = "";
        for (BulkImportUser.LoginMethod loginMethod : user.loginMethods) {
            assertEquals(7, UUID.fromString(loginMethod.superTokensUserId).version());
            assertTrue(previous.compareTo(loginMethod.superTokensUserId) < 0);
            previous = loginMethod.superTokensUserId;
        }

        // processing reads the stored ID back instead of making a new one
        BulkImportUser processed = new BulkImportUserUtils(new String[0]).createBulkImportUserFromJSON(
                process.getProcess(), TenantIdentifier.BASE_TENANT.toAppIdentifier(), user.toJsonObject(),
                BulkImportUserUtils.IDMode.READ_STORED);
        for (int i = 0; i < user.loginMethods.size(); i++) {
            assertEquals(user.loginMethods.get(i).superTokensUserId,
                    processed.loginMethods.get(i).superTokensUserId);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    @Test
    public void invalidFormatFailsToStart() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("user_id_format", "V1");
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        ProcessState.EventAndException e = process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.INIT_FAILURE);
        assertNotNull(e);
        assertEquals("'user_id_format' must be one of 'V4' or 'V7'", e.exception.getCause().getMessage());

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // One user ID from each sign-up path that needs no browser, then a session handle, in creation order.
    private List<String> newIds(Main main, TenantIdentifier tenant) throws Exception {
        Storage storage = StorageLayer.getStorage(tenant, main);
        List<String> ids = new ArrayList<>();
        ids.add(EmailPassword.signUp(tenant, storage, main, "ep@example.com", "validPass123")
                .getSupertokensUserId());
        ids.add(ThirdParty.signInUp(tenant, storage, main, "google", "google-user", "tp@example.com").user
                .getSupertokensUserId());
        ids.add(Passwordless.createPasswordlessUser(tenant, storage, main, "pless@example.com", null,
                System.currentTimeMillis()).getSupertokensUserId());

        String sessionHandle = Session.createNewSession(tenant, storage, main, ids.get(0), new JsonObject(),
                new JsonObject()).session.handle;
        String suffix = "_" + tenant.getTenantId();
        ids.add(sessionHandle.endsWith(suffix)
                ? sessionHandle.substring(0, sessionHandle.length() - suffix.length()) : sessionHandle);
        return ids;
    }
}
