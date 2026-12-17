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

package io.supertokens.test.oauth;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.exceptions.SigningKeyNotLoadedException;
import io.supertokens.oauth.OAuth;
import io.supertokens.oauth.OAuthToken;
import io.supertokens.oauth.exceptions.OAuthAPIException;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.session.jwt.JWT;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.signingkeys.TokenVerifier;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import io.supertokens.test.oauth.api.OAuthAPIHelper;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * OAuth tokens whose kid names a key this core instance has not loaded: revocation, logout and introspection take
 * such tokens without any prior check, so they must cost at most one load of the keys per interval.
 */
public class OAuthKidMissTest {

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

    @Test
    public void testBurstOfUnknownKidsLoadsTheKeysAtMostOncePerInterval() throws Exception {
        final long interval = 2000L;
        SigningKeys.setThrottledReloadIntervalMS(interval);

        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();
        Storage storage = StorageLayer.getStorage(main);

        SigningKeys.getInstance(app, main).getAllKeys();

        // random kids of both kinds; one token in three says ES256 in its header
        SigningKeyPair rsaKey = SigningAlgorithm.RS256.generateKeyPair();
        SigningKeyPair es256Key = SigningAlgorithm.ES256.generateKeyPair();
        long now = System.currentTimeMillis();
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            String kid = i % 2 == 0 ? "d-" + (now + i) : "s-" + UUID.randomUUID();
            tokens.add(sign(i % 3 == 0 ? es256Key : rsaKey, kid, accessTokenPayload()));
        }

        // the last load is older than the interval now: the burst finds a reload due
        Thread.sleep(interval + 200);

        Queue<String> unexpected = new ConcurrentLinkedQueue<>();
        AtomicLong slowestCallMS = new AtomicLong();
        List<Runnable> calls = new ArrayList<>();
        for (String token : tokens) {
            boolean rs256Header = SigningAlgorithm.RS256.getJwsAlg().equals(JWT.preParseJWTInfo(token).alg);
            calls.add(() -> {
                try {
                    OAuth.revokeAccessToken(main, app, storage, token);
                } catch (OAuthAPIException e) {
                    // only a token of an algorithm whose keys are created on demand may be told to retry
                    if (rs256Header || !"temporarily_unavailable".equals(e.error) || e.statusCode != 503) {
                        unexpected.add("revocation: " + e.error + " " + e.statusCode);
                    }
                } catch (Throwable e) {
                    unexpected.add("revocation: " + e);
                }
            });
            calls.add(() -> {
                try {
                    OAuth.verifyIdTokenAndGetPayload(main, app, storage, token);
                    unexpected.add("logout: accepted");
                } catch (OAuthAPIException e) {
                    if (!"invalid_request".equals(e.error) || e.statusCode != 400) {
                        unexpected.add("logout: " + e.error + " " + e.statusCode);
                    }
                } catch (Throwable e) {
                    unexpected.add("logout: " + e);
                }
            });
            calls.add(() -> {
                try {
                    JsonObject response = OAuth.introspectAccessToken(main, app, storage, token);
                    if (response.get("active").getAsBoolean()) {
                        unexpected.add("introspection: active");
                    }
                } catch (Throwable e) {
                    unexpected.add("introspection: " + e);
                }
            });
        }

        int keyLoadsBefore = keyLoads(main);
        ExecutorService executor = Executors.newFixedThreadPool(20);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(calls.size());
        try {
            for (Runnable call : calls) {
                executor.execute(() -> {
                    try {
                        start.await();
                        long callStart = System.currentTimeMillis();
                        call.run();
                        long took = System.currentTimeMillis() - callStart;
                        slowestCallMS.accumulateAndGet(took, Math::max);
                    } catch (InterruptedException e) {
                        unexpected.add("interrupted");
                    } finally {
                        done.countDown();
                    }
                });
            }
            long burstStart = System.currentTimeMillis();
            start.countDown();
            assertTrue("the burst did not finish", done.await(30, TimeUnit.SECONDS));
            long elapsed = System.currentTimeMillis() - burstStart;
            int keyLoads = keyLoads(main) - keyLoadsBefore;

            assertTrue(unexpected.toString(), unexpected.isEmpty());
            // no call waits for the load that another call runs
            assertTrue("slowest call took " + slowestCallMS.get() + " ms", slowestCallMS.get() < 5000);
            // one reload loads both caches, and there is at most one reload per interval
            assertTrue("no reload ran", keyLoads >= 1);
            assertTrue(keyLoads + " loads in " + elapsed + " ms", keyLoads <= 2 * (elapsed / interval + 1));
        } finally {
            executor.shutdownNow();
        }

        // an unknown kid is not a failed verification
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testRevocationOfUnknownKidWhileKeysWereJustLoaded() throws Exception {
        SigningKeys.setThrottledReloadIntervalMS(60000L);

        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();
        Storage storage = StorageLayer.getStorage(main);

        // the keys were loaded a moment ago, so no reload is due for the rest of the test
        SigningKeys signingKeys = SigningKeys.getInstance(app, main);
        signingKeys.getAllKeys();
        assertFalse(signingKeys.reloadIfStale());
        int keyLoadsBefore = keyLoads(main);

        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            if (algorithm == SigningAlgorithm.RS256) {
                continue;
            }
            // the key may have been created on another core instance a moment ago: the caller has to retry
            SigningKeyPair keyPair = algorithm.generateKeyPair();
            for (String kid : new String[]{"d-" + (System.currentTimeMillis() + 60 * 1000),
                    "s-" + UUID.randomUUID()}) {
                String token = sign(keyPair, kid, accessTokenPayload());
                assertEquals(algorithm.getJwsAlg(), JWT.preParseJWTInfo(token).alg);
                try {
                    OAuth.revokeAccessToken(main, app, storage, token);
                    fail(algorithm.getName() + " " + kid);
                } catch (OAuthAPIException e) {
                    assertEquals("temporarily_unavailable", e.error);
                    assertEquals(OAuth.REVOCATION_KEY_NOT_LOADED_DESCRIPTION, e.errorDescription);
                    assertEquals(503, e.statusCode);
                }
            }
        }

        // an RSA key is never created on demand: such a token is invalid, and revoking it is a no-op
        SigningKeyPair rsaKey = SigningAlgorithm.RS256.generateKeyPair();
        OAuth.revokeAccessToken(main, app, storage,
                sign(rsaKey, "d-" + (System.currentTimeMillis() + 60 * 1000), accessTokenPayload()));
        OAuth.revokeAccessToken(main, app, storage, sign(rsaKey, "s-" + UUID.randomUUID(), accessTokenPayload()));

        assertEquals(keyLoadsBefore, keyLoads(main));
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testRevokeAPIForUnknownKidWhileKeysWereJustLoaded() throws Exception {
        SigningKeys.setThrottledReloadIntervalMS(60000L);

        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        SigningKeys signingKeys = SigningKeys.getInstance(app, main);
        signingKeys.getAllKeys();
        assertFalse(signingKeys.reloadIfStale());
        int keyLoadsBefore = keyLoads(main);

        JsonObject retryLater = new JsonObject();
        retryLater.addProperty("status", "OAUTH_ERROR");
        retryLater.addProperty("error", "temporarily_unavailable");
        retryLater.addProperty("errorDescription",
                "The token can't be checked on this core instance yet. Retry in a few seconds.");
        retryLater.addProperty("statusCode", 503);

        // an access token is revoked by the core alone, the OAuth provider is not asked
        for (SigningAlgorithm algorithm : new SigningAlgorithm[]{SigningAlgorithm.ES256,
                SigningAlgorithm.FALCON_R3}) {
            JsonObject body = new JsonObject();
            body.addProperty("token", sign(algorithm.generateKeyPair(),
                    "d-" + (System.currentTimeMillis() + 60 * 1000), accessTokenPayload()));
            assertEquals(retryLater, OAuthAPIHelper.revoke(main, body));
        }

        JsonObject ok = new JsonObject();
        ok.addProperty("status", "OK");
        JsonObject body = new JsonObject();
        body.addProperty("token", sign(SigningAlgorithm.RS256.generateKeyPair(),
                "d-" + (System.currentTimeMillis() + 60 * 1000), accessTokenPayload()));
        assertEquals(ok, OAuthAPIHelper.revoke(main, body));

        assertEquals(keyLoadsBefore, keyLoads(main));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testKeyAddedAfterTheLastLoadVerifiesOnceTheIntervalHasPassed() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();
        Storage storage = StorageLayer.getStorage(main);

        SigningKeys signingKeys = SigningKeys.getInstance(app, main);
        signingKeys.getAllKeys();

        // load the keys now, so that the interval below starts here
        final long interval = 3000L;
        SigningKeys.setThrottledReloadIntervalMS(1L);
        Thread.sleep(20);
        assertTrue(signingKeys.reloadIfStale());
        SigningKeys.setThrottledReloadIntervalMS(interval);

        // what another core instance does when it creates an ES256 key on demand
        SigningKeyPair keyPair = SigningAlgorithm.ES256.generateKeyPair();
        long createdAtTime = System.currentTimeMillis();
        String kid = "d-" + createdAtTime;
        SessionSQLStorage sqlStorage = (SessionSQLStorage) storage;
        sqlStorage.startTransaction(con -> {
            try {
                sqlStorage.addAccessTokenSigningKey_Transaction(app, con, new KeyValueInfo(
                        keyPair.getAlgorithm().getName() + ":" + keyPair.toStoredString(), createdAtTime));
            } catch (TenantOrAppNotFoundException e) {
                throw new IllegalStateException(e);
            }
            sqlStorage.commitTransaction(con);
            return null;
        });

        JsonObject payload = accessTokenPayload();
        String token = sign(keyPair, kid, payload);
        int keyLoadsBefore = keyLoads(main);

        // not verifiable yet: this instance loaded its keys before the key existed, and too recently to look again
        try {
            OAuthToken.getPayloadFromJWTToken(app, main, token);
            fail();
        } catch (SigningKeyNotLoadedException e) {
            assertEquals("ES256", e.headerAlg);
        }
        assertFalse(OAuth.introspectAccessToken(main, app, storage, token).get("active").getAsBoolean());
        try {
            OAuth.revokeAccessToken(main, app, storage, token);
            fail();
        } catch (OAuthAPIException e) {
            assertEquals("temporarily_unavailable", e.error);
            assertEquals(503, e.statusCode);
        }
        assertEquals(keyLoadsBefore, keyLoads(main));

        Thread.sleep(interval + 500);

        // the kid miss reloads the keys now, and the token verifies in the same call
        JsonObject verifiedPayload = OAuthToken.getPayloadFromJWTToken(app, main, token);
        assertEquals(payload.get("jti").getAsString(), verifiedPayload.get("jti").getAsString());
        assertEquals(payload.get("gid").getAsString(), verifiedPayload.get("gid").getAsString());
        assertTrue(keyLoads(main) > keyLoadsBefore);
        assertTrue(signingKeys.getDynamicKeys().stream().anyMatch(key -> key.id.equals(kid)));

        // from here on the key is served from the cache
        int keyLoadsAfter = keyLoads(main);
        assertNotNull(OAuthToken.getPayloadFromJWTToken(app, main, token));
        assertEquals(keyLoadsAfter, keyLoads(main));
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    private static JsonObject accessTokenPayload() {
        long nowInSeconds = System.currentTimeMillis() / 1000;
        JsonObject payload = new JsonObject();
        payload.addProperty("sub", "userId");
        payload.addProperty("stt", OAuthToken.TokenType.ACCESS_TOKEN.getValue());
        payload.addProperty("jti", UUID.randomUUID().toString());
        payload.addProperty("gid", UUID.randomUUID().toString());
        payload.addProperty("iat", nowInSeconds);
        payload.addProperty("exp", nowInSeconds + 3600);
        return payload;
    }

    // A token with the header the core writes: the header's alg is that of the signer's key
    private static String sign(SigningKeyPair signer, String kid, JsonObject payload) {
        Map<String, Object> header = new HashMap<>();
        header.put("typ", "JWT");
        header.put("version", "5");
        return com.auth0.jwt.JWT.create().withHeader(header).withKeyId(kid).withPayload(payload.toString())
                .sign(signer.getAlgorithm().getJwtAlgorithm(signer.getPrivateKey()));
    }

    // One per cache loaded from storage
    private static int keyLoads(Main main) {
        return ProcessState.getInstance(main).getEventsByName(PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS)
                .size();
    }
}
