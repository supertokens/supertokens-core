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

package io.supertokens.test.signingkeys;

import com.google.gson.JsonObject;
import io.supertokens.ProcessState;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.httpRequest.HttpRequest;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.signingkeys.AccessTokenSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import io.supertokens.test.httpRequest.HttpRequestForTesting;
import org.junit.*;
import org.junit.rules.TestRule;

import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * The throttled reload of the signing keys while their storage fails. The JWKS of an app whose keys are cached must
 * not depend on storage: backend SDKs fetch it to verify tokens without calling the core.
 */
public class JWKSStorageFailureTest {

    // the throttle interval of these tests: long enough for a handful of local requests, short enough to wait for
    private static final long INTERVAL_MS = 2000;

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

    @After
    public void afterEach() {
        SigningKeys.setThrottledReloadIntervalMS(null);
    }

    private static TestingProcess start() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        return process;
    }

    private static void stop(TestingProcess process) throws Exception {
        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    // the table names below are those of the in-memory database
    private static boolean isInMemory(TestingProcess process) {
        return StorageLayer.getStorage(process.getProcess()).getClass().getName().contains("inmemorydb");
    }

    private static void sql(TestingProcess process, String statement) throws Exception {
        SQLStorage storage = (SQLStorage) StorageLayer.getStorage(process.getProcess());
        storage.startTransaction(con -> {
            try (Statement st = ((Connection) con.getConnection()).createStatement()) {
                st.execute(statement);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            storage.commitTransaction(con);
            return null;
        });
    }

    // every query on the two key tables fails from here on
    private static void breakKeyStorage(TestingProcess process) throws Exception {
        sql(process, "ALTER TABLE session_access_token_signing_keys RENAME TO broken_dynamic_keys");
        sql(process, "ALTER TABLE jwt_signing_keys RENAME TO broken_static_keys");
    }

    private static void repairKeyStorage(TestingProcess process) throws Exception {
        sql(process, "ALTER TABLE broken_dynamic_keys RENAME TO session_access_token_signing_keys");
        sql(process, "ALTER TABLE broken_static_keys RENAME TO jwt_signing_keys");
    }

    private static JsonObject jwks(TestingProcess process) throws Exception {
        return jwks(process, new HashMap<>());
    }

    private static JsonObject jwks(TestingProcess process, Map<String, String> responseHeaders) throws Exception {
        return HttpRequest.sendGETRequestWithResponseHeaders(process.getProcess(), "",
                "http://localhost:" + HttpRequestForTesting.corePort + "/.well-known/jwks.json", null, 5000, 5000,
                null, responseHeaders);
    }

    private static JsonObject recipeJwks(TestingProcess process) throws Exception {
        return HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                "http://localhost:" + HttpRequestForTesting.corePort + "/recipe/jwt/jwks", null, 5000, 5000, null,
                Utils.getCdiVersionStringLatestForTests(), "jwt");
    }

    // No dynamic key can sign after this, so the next key is due: every read of the dynamic keys that may refresh
    // them tries to create it. The keys in memory stay valid for verification.
    private static void makeDynamicKeyRotationDue(TestingProcess process) {
        AccessTokenSigningKey.getInstance(process.getProcess()).setDynamicSigningKeyOverlapMS(Integer.MAX_VALUE);
    }

    private static String cacheControlOf(Map<String, String> responseHeaders) {
        for (Map.Entry<String, String> header : responseHeaders.entrySet()) {
            if ("Cache-Control".equalsIgnoreCase(header.getKey())) {
                return header.getValue();
            }
        }
        return null;
    }

    private static int loadStates(TestingProcess process) {
        return ProcessState.getInstance(process.getProcess())
                .getEventsByName(PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS).size();
    }

    @Test
    public void testJwksIsServedFromTheCacheWhileKeyStorageFails() throws Exception {
        TestingProcess process = start();
        if (!isInMemory(process)) {
            return;
        }
        SigningKeys.setThrottledReloadIntervalMS(INTERVAL_MS);

        // warm: both caches are loaded, and no key is due for rotation
        JsonObject warm = jwks(process);
        assertEquals(2, warm.get("keys").getAsJsonArray().size());

        Thread.sleep(INTERVAL_MS + 100);
        breakKeyStorage(process);
        boolean broken = true;
        try {
            // the throttled reload is due and fails: the cached keys are served
            int statesBefore = loadStates(process);
            assertEquals(warm.get("keys"), jwks(process).get("keys"));
            int statesAfterFailedReload = loadStates(process);
            assertTrue(statesAfterFailedReload > statesBefore);

            // a failed reload is not tried again on the next requests
            for (int i = 0; i < 5; i++) {
                assertEquals(warm.get("keys"), jwks(process).get("keys"));
            }
            assertEquals(statesAfterFailedReload, loadStates(process));

            // it is tried again once the interval has passed, and the cache is served again
            Thread.sleep(INTERVAL_MS + 100);
            assertEquals(warm.get("keys"), jwks(process).get("keys"));
            assertTrue(loadStates(process) > statesAfterFailedReload);

            repairKeyStorage(process);
            broken = false;

            // with storage back, the next reload that is due runs: both caches, so two states
            Thread.sleep(INTERVAL_MS + 100);
            int statesBeforeRecovery = loadStates(process);
            assertEquals(warm.get("keys"), jwks(process).get("keys"));
            assertEquals(statesBeforeRecovery + 2, loadStates(process));
        } finally {
            if (broken) {
                repairKeyStorage(process);
            }
        }

        stop(process);
    }

    @Test
    public void testJwksIsServedFromTheCacheWhenAKeyRotationIsDueWhileKeyStorageFails() throws Exception {
        TestingProcess process = start();
        if (!isInMemory(process)) {
            return;
        }
        SigningKeys.setThrottledReloadIntervalMS(INTERVAL_MS);

        // warm: both caches were loaded just now, so the throttled reload is not due for the requests below
        JsonObject warm = jwks(process);
        assertEquals(2, warm.get("keys").getAsJsonArray().size());

        breakKeyStorage(process);
        boolean broken = true;
        try {
            makeDynamicKeyRotationDue(process);

            // the rotation refresh reads storage and fails: the cached keys are served, by both JWKS APIs, with the
            // shortest max-age, so that clients ask again soon
            int statesBefore = loadStates(process);
            Map<String, String> headers = new HashMap<>();
            assertEquals(warm.get("keys"), jwks(process, headers).get("keys"));
            assertEquals("max-age=1, must-revalidate", cacheControlOf(headers));
            int statesAfterFailedRefresh = loadStates(process);
            assertTrue(statesAfterFailedRefresh > statesBefore);

            // a failed refresh is not tried again on the next requests
            for (int i = 0; i < 5; i++) {
                assertEquals(warm.get("keys"), jwks(process).get("keys"));
                assertEquals(warm.get("keys"), recipeJwks(process).get("keys"));
            }
            assertEquals(statesAfterFailedRefresh, loadStates(process));

            // once the interval has passed, the throttled reload fails first: still the cached keys, and still one
            // read of storage per interval
            Thread.sleep(INTERVAL_MS + 100);
            headers = new HashMap<>();
            assertEquals(warm.get("keys"), jwks(process, headers).get("keys"));
            assertEquals("max-age=1, must-revalidate", cacheControlOf(headers));
            int statesAfterFailedReload = loadStates(process);
            assertEquals(statesAfterFailedRefresh + 1, statesAfterFailedReload);
            for (int i = 0; i < 5; i++) {
                assertEquals(warm.get("keys"), recipeJwks(process).get("keys"));
                assertEquals(warm.get("keys"), jwks(process).get("keys"));
            }
            assertEquals(statesAfterFailedReload, loadStates(process));

            repairKeyStorage(process);
            broken = false;

            // with storage back, the rotation happens at the next load that is due
            Thread.sleep(INTERVAL_MS + 100);
            JsonObject recovered = jwks(process);
            assertTrue(recovered.get("keys").getAsJsonArray().size() > 2);
            assertTrue(loadStates(process) > statesAfterFailedReload);
        } finally {
            if (broken) {
                repairKeyStorage(process);
            }
        }

        stop(process);
    }

    @Test
    public void testAFailedThrottledReloadIsReportedToItsCallerAndBacksOff() throws Exception {
        TestingProcess process = start();
        if (!isInMemory(process)) {
            return;
        }
        SigningKeys.setThrottledReloadIntervalMS(INTERVAL_MS);
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());
        keys.getAllKeys();

        Thread.sleep(INTERVAL_MS + 100);
        breakKeyStorage(process);
        boolean broken = true;
        try {
            // the OAuth kid-miss path calls this directly: the call that ran the reload sees the failure
            try {
                keys.reloadIfStale();
                fail("the reload read storage, which fails");
            } catch (StorageQueryException | StorageTransactionLogicException expected) {
            }
            // the calls after it don't read storage until the interval has passed
            int states = loadStates(process);
            assertFalse(keys.reloadIfStale());
            assertFalse(keys.reloadIfStale());
            assertEquals(states, loadStates(process));

            // the keys in memory are untouched
            assertEquals(2, keys.getAllKeysWithoutRefresh().size());

            repairKeyStorage(process);
            broken = false;

            Thread.sleep(INTERVAL_MS + 100);
            assertTrue(keys.reloadIfStale());
            assertEquals(states + 2, loadStates(process));
        } finally {
            if (broken) {
                repairKeyStorage(process);
            }
        }

        stop(process);
    }

    @Test
    public void testJwksFailsWhileKeyStorageFailsAndNothingIsCached() throws Exception {
        TestingProcess process = start();
        if (!isInMemory(process)) {
            return;
        }
        // a rebuild of the app's key resources, as after a change to its settings, leaves an empty SigningKeys
        MultitenancyHelper.getInstance(process.getProcess()).loadSigningKeys(List.of(TenantIdentifier.BASE_TENANT));
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());

        breakKeyStorage(process);
        boolean broken = true;
        try {
            for (int i = 0; i < 2; i++) {
                try {
                    keys.getJWKS();
                    fail("there is no key to serve");
                } catch (StorageQueryException | StorageTransactionLogicException expected) {
                }
            }

            repairKeyStorage(process);
            broken = false;

            // no need to wait for the throttle interval: an empty cache always loads
            assertEquals(2, keys.getJWKS().size());
        } finally {
            if (broken) {
                repairKeyStorage(process);
            }
        }

        stop(process);
    }
}
