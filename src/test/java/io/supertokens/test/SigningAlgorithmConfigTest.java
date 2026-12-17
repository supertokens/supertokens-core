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
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.multitenancy.*;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.httpRequest.HttpRequestForTesting;
import io.supertokens.test.multitenant.api.TestMultitenancyAPIHelper;
import io.supertokens.utils.SemVer;
import org.junit.*;
import org.junit.rules.TestRule;

import static org.junit.Assert.*;

/**
 * Tests for access_token_signing_algorithm and oauth_token_signing_algorithm: parsing, validation,
 * normalisation and setting them per app.
 */
public class SigningAlgorithmConfigTest {

    private static final String[] SETTINGS = {"access_token_signing_algorithm", "oauth_token_signing_algorithm"};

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

    private static TenantConfig tenant(TenantIdentifier id, JsonObject coreConfig) {
        return new TenantConfig(id, new EmailPasswordConfig(true),
                new ThirdPartyConfig(true, new ThirdPartyConfig.Provider[0]),
                new PasswordlessConfig(true), null, null, coreConfig);
    }

    @Test
    public void testDefaultValues() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        CoreConfig config = Config.getConfig(process.getProcess());
        assertEquals(SigningAlgorithm.RS256, config.getAccessTokenSigningAlgorithm());
        assertEquals(SigningAlgorithm.RS256, config.getOAuthTokenSigningAlgorithm());

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testValuesAreAcceptedInAnyCaseAndReadBackCanonical() throws Exception {
        String[] args = {"../"};

        String[][] inputAndExpected = {
                {"es256", "ES256"}, {"ED25519", "Ed25519"}, {"falcon-r3", "Falcon-R3"}, {"rs256", "RS256"},
                {"Ed25519", "Ed25519"}, {"FALCON-R3", "Falcon-R3"}};

        for (String setting : SETTINGS) {
            for (String[] pair : inputAndExpected) {
                Utils.reset();
                Utils.setValueInConfig(setting, pair[0]);

                TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
                assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

                CoreConfig config = Config.getConfig(process.getProcess());
                SigningAlgorithm algorithm = setting.equals(SETTINGS[0]) ? config.getAccessTokenSigningAlgorithm()
                        : config.getOAuthTokenSigningAlgorithm();
                SigningAlgorithm other = setting.equals(SETTINGS[0]) ? config.getOAuthTokenSigningAlgorithm()
                        : config.getAccessTokenSigningAlgorithm();
                assertEquals(setting + "=" + pair[0], pair[1], algorithm.getName());
                assertEquals(SigningAlgorithm.RS256, other);
                // the stored value itself is the canonical spelling, not just what the getter parses
                assertEquals(pair[1], new com.google.gson.Gson().toJsonTree(config).getAsJsonObject().get(setting)
                        .getAsString());

                process.kill();
                assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            }
        }
    }

    @Test
    public void testInvalidValuesFailWithTheGenericMessage() throws Exception {
        String[] args = {"../"};

        String[] invalid = {"\" ES256\"", "EdDSA", "Falcon512",
                "\"https://supertokens.com/jose/alg/falcon-512-round3\"", "XS256"};

        for (String setting : SETTINGS) {
            for (String value : invalid) {
                Utils.reset();
                Utils.setValueInConfig(setting, value);

                TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
                ProcessState.EventAndException e = process.checkOrWaitForEvent(PROCESS_STATE.INIT_FAILURE);
                assertNotNull(setting + "=" + value, e);
                assertEquals(setting + " property is not set correctly. It must be one of "
                        + "[RS256, ES256, Ed25519, Falcon-R3]", e.exception.getCause().getMessage());

                process.kill();
                assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            }
        }
    }

    @Test
    public void testSettingsCanBeSetPerAppThroughTheMultitenancyAPI() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL) {
            return;
        }

        String appApiKey = "a1-api-key-0123456789abcdef";
        {
            // created from the base app
            JsonObject coreConfig = new JsonObject();
            coreConfig.addProperty("api_keys", appApiKey);
            coreConfig.addProperty("access_token_signing_algorithm", "es256");
            TestMultitenancyAPIHelper.createApp(process.getProcess(), TenantIdentifier.BASE_TENANT, "a1", true,
                    true, true, coreConfig);

            CoreConfig config = Config.getConfig(new TenantIdentifier(null, "a1", null), process.getProcess());
            assertEquals(SigningAlgorithm.ES256, config.getAccessTokenSigningAlgorithm());
            assertEquals(SigningAlgorithm.RS256, config.getOAuthTokenSigningAlgorithm());
        }

        {
            // changed by the app itself, with its own API key
            JsonObject coreConfig = new JsonObject();
            coreConfig.addProperty("access_token_signing_algorithm", "Ed25519");
            coreConfig.addProperty("oauth_token_signing_algorithm", "falcon-r3");
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("appId", "a1");
            requestBody.add("coreConfig", coreConfig);

            JsonObject response = HttpRequestForTesting.sendJsonRequest(process.getProcess(), "",
                    HttpRequestForTesting.getMultitenantUrl(new TenantIdentifier(null, "a1", null),
                            "/recipe/multitenancy/app"),
                    requestBody, 10000, 25000, null, SemVer.v3_0.get(), "PUT", appApiKey, "multitenancy");
            assertEquals("OK", response.get("status").getAsString());

            CoreConfig config = Config.getConfig(new TenantIdentifier(null, "a1", null), process.getProcess());
            assertEquals(SigningAlgorithm.ED25519, config.getAccessTokenSigningAlgorithm());
            assertEquals(SigningAlgorithm.FALCON_R3, config.getOAuthTokenSigningAlgorithm());

            // and the base app is untouched
            CoreConfig baseConfig = Config.getConfig(TenantIdentifier.BASE_TENANT, process.getProcess());
            assertEquals(SigningAlgorithm.RS256, baseConfig.getAccessTokenSigningAlgorithm());
            assertEquals(SigningAlgorithm.RS256, baseConfig.getOAuthTokenSigningAlgorithm());
        }

        {
            // an invalid value is refused with the generic message
            JsonObject coreConfig = new JsonObject();
            coreConfig.addProperty("access_token_signing_algorithm", "EdDSA");
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("appId", "a1");
            requestBody.add("coreConfig", coreConfig);

            try {
                HttpRequestForTesting.sendJsonRequest(process.getProcess(), "",
                        HttpRequestForTesting.getMultitenantUrl(new TenantIdentifier(null, "a1", null),
                                "/recipe/multitenancy/app"),
                        requestBody, 10000, 25000, null, SemVer.v3_0.get(), "PUT", appApiKey, "multitenancy");
                fail();
            } catch (io.supertokens.test.httpRequest.HttpResponseException e) {
                assertEquals(400, e.statusCode);
                assertTrue(e.getMessage(), e.getMessage().contains(
                        "access_token_signing_algorithm property is not set correctly. It must be one of "
                                + "[RS256, ES256, Ed25519, Falcon-R3]"));
            }
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testConflictingValuesBetweenTenantsOfOneAppAreRejected() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL) {
            return;
        }

        Multitenancy.addNewOrUpdateAppOrTenant(process.getProcess(), TenantIdentifier.BASE_TENANT,
                tenant(new TenantIdentifier(null, "a1", null), new JsonObject()));

        for (String setting : SETTINGS) {
            JsonObject conflicting = new JsonObject();
            conflicting.addProperty(setting, "ES256"); // the app's public tenant has RS256

            try {
                Multitenancy.addNewOrUpdateAppOrTenant(process.getProcess(), new TenantIdentifier(null, "a1", null),
                        tenant(new TenantIdentifier(null, "a1", "t1"), conflicting));
                fail();
            } catch (InvalidConfigException e) {
                assertEquals("You cannot set different values for " + setting + " for the same appId",
                        e.getMessage());
            }
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }
}
