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
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.oauth.HttpRequestForOAuthProvider;
import io.supertokens.oauth.OAuth;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.oauth.OAuthStorage;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.Utils;
import io.supertokens.test.oauth.api.OAuthAPIHelper;
import io.supertokens.webserver.api.oauth.OAuthTokenAPI;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * A non-rotating refresh waits for its token's lock for at most {@link OAuthTokenAPI#refreshLockWaitMillis} and then
 * answers {@code temporarily_unavailable} (503) instead of queuing without bound. The OAuth provider is stubbed
 * ({@link OAuth#doOAuthProxyFormPOSTTestHook}); the token exchange of the first request is held open on a latch so
 * the lock stays taken for as long as the test needs.
 */
public class OAuthRefreshLockWaitTimeoutTest {

    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    @After
    public void restore() {
        OAuth.doOAuthProxyFormPOSTTestHook = null;
        OAuthTokenAPI.refreshLockWaitMillis = 5000;
    }

    private static final String CLIENT_ID = "test-client-id";
    private static final String CLIENT_SECRET = "test-client-secret";
    private static final String GID = "test-gid-lockwait";
    private static final String JTI = "test-jti-lockwait";
    private static final String EXTERNAL_RT = "st_rt_external_lockwait";
    private static final String INTERNAL_RT = "ory_rt_internal_lockwait";

    private static String fakeProviderAccessToken() {
        long now = System.currentTimeMillis() / 1000L;
        JsonObject header = new JsonObject();
        header.addProperty("typ", "JWT");
        header.addProperty("alg", "RS256");
        header.addProperty("kid", "test-kid");
        JsonObject payload = new JsonObject();
        payload.addProperty("gid", GID);
        payload.addProperty("jti", JTI);
        payload.addProperty("client_id", CLIENT_ID);
        payload.addProperty("sub", "someuserid");
        payload.addProperty("iat", now);
        payload.addProperty("exp", now + 3600);
        payload.addProperty("scp", "openid offline_access");
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString("not-verified".getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Provider stub. The first token exchange signals {@code firstExchangeEntered} and then blocks until
     * {@code releaseFirstExchange} opens, holding the refresh lock of the token meanwhile; later exchanges return at
     * once. Counts the exchanges it served.
     */
    private static OAuth.DoOAuthProxyFormPOSTTestHook providerStub(CountDownLatch firstExchangeEntered,
                                                                   CountDownLatch releaseFirstExchange,
                                                                   AtomicInteger exchanges) {
        long exp = System.currentTimeMillis() / 1000L + 3600;
        return (path, proxyToAdmin, formFields) -> {
            JsonObject json = new JsonObject();
            if (path.equals("/oauth2/token")) {
                if (exchanges.incrementAndGet() == 1) {
                    firstExchangeEntered.countDown();
                    try {
                        if (!releaseFirstExchange.await(30, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("the test never released the first exchange");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
                json.addProperty("access_token", fakeProviderAccessToken());
                json.addProperty("refresh_token", "ory_rt_rotated_lockwait");
                json.addProperty("expires_in", 3600);
                json.addProperty("token_type", "bearer");
                json.addProperty("scope", "openid offline_access");
            } else {
                json.addProperty("active", true);
                json.addProperty("gid", GID);
                json.addProperty("exp", exp);
                json.addProperty("client_id", CLIENT_ID);
                json.addProperty("scope", "openid offline_access");
            }
            return new HttpRequestForOAuthProvider.Response(200, json.toString(), json, new HashMap<>());
        };
    }

    private static JsonObject refreshRequestBody() {
        JsonObject inputBody = new JsonObject();
        inputBody.addProperty("grant_type", "refresh_token");
        inputBody.addProperty("refresh_token", EXTERNAL_RT);
        inputBody.addProperty("client_id", CLIENT_ID);
        inputBody.addProperty("client_secret", CLIENT_SECRET);
        JsonObject body = new JsonObject();
        body.add("inputBody", inputBody);
        body.add("access_token", new JsonObject());
        body.add("id_token", new JsonObject());
        body.addProperty("iss", "http://localhost:3001/auth");
        return body;
    }

    private static TestingProcessManager.TestingProcess startWithNonRotatingSession() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.start(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.OAUTH});

        Main main = process.getProcess();
        AppIdentifier appIdentifier = process.getAppForTesting().toAppIdentifier();
        OAuthStorage storage = (OAuthStorage) StorageLayer.getStorage(main);
        OAuth.addOrUpdateClient(main, appIdentifier, storage, CLIENT_ID, CLIENT_SECRET,
                false /* isClientCredentialsOnly */, false /* enableRefreshTokenRotation */);
        storage.createOrUpdateOAuthSession(appIdentifier, GID, CLIENT_ID, EXTERNAL_RT, INTERNAL_RT,
                null /* sessionHandle */, JTI, System.currentTimeMillis() / 1000L + 3600);
        return process;
    }

    private static CompletableFuture<JsonObject> refreshAsync(Main main) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return OAuthAPIHelper.token(main, refreshRequestBody());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /**
     * While one refresh of a token holds its lock past the wait limit, another refresh of the same token gives up
     * after the limit with temporarily_unavailable (503) and never reaches the provider. Once the holder finishes,
     * the token refreshes normally again.
     */
    @Test
    public void refreshThatCannotGetTheLockInTimeFailsFastWith503() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();

        CountDownLatch firstExchangeEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstExchange = new CountDownLatch(1);
        AtomicInteger exchanges = new AtomicInteger();
        OAuth.doOAuthProxyFormPOSTTestHook = providerStub(firstExchangeEntered, releaseFirstExchange, exchanges);
        OAuthTokenAPI.refreshLockWaitMillis = 500;

        try {
            CompletableFuture<JsonObject> holder = refreshAsync(main);
            assertTrue("the first refresh never reached the provider exchange",
                    firstExchangeEntered.await(20, TimeUnit.SECONDS));

            long start = System.nanoTime();
            JsonObject waiter = OAuthAPIHelper.token(main, refreshRequestBody());
            long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertEquals("OAUTH_ERROR", waiter.get("status").getAsString());
            assertEquals("temporarily_unavailable", waiter.get("error").getAsString());
            assertEquals(503, waiter.get("statusCode").getAsInt());
            assertTrue("the waiter answered after " + waitedMillis + " ms, before the 500 ms limit",
                    waitedMillis >= 500);
            assertTrue("the waiter answered after " + waitedMillis + " ms; it must not wait for the holder",
                    waitedMillis < 4000);
            assertEquals("a refresh that timed out on the lock must not reach the provider", 1, exchanges.get());

            releaseFirstExchange.countDown();
            JsonObject held = holder.get(20, TimeUnit.SECONDS);
            assertEquals("OK", held.get("status").getAsString());

            JsonObject after = OAuthAPIHelper.token(main, refreshRequestBody());
            assertEquals("the lock must be free again once the holder is done", "OK",
                    after.get("status").getAsString());
            assertEquals(2, exchanges.get());
        } finally {
            releaseFirstExchange.countDown();
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    /** A refresh that gets the lock within the limit still waits for it and succeeds, as before. */
    @Test
    public void refreshThatGetsTheLockWithinTheLimitSucceeds() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();

        CountDownLatch firstExchangeEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstExchange = new CountDownLatch(1);
        AtomicInteger exchanges = new AtomicInteger();
        OAuth.doOAuthProxyFormPOSTTestHook = providerStub(firstExchangeEntered, releaseFirstExchange, exchanges);
        OAuthTokenAPI.refreshLockWaitMillis = 10000;

        try {
            CompletableFuture<JsonObject> holder = refreshAsync(main);
            assertTrue("the first refresh never reached the provider exchange",
                    firstExchangeEntered.await(20, TimeUnit.SECONDS));

            CompletableFuture<JsonObject> waiter = refreshAsync(main);
            Thread.sleep(300); // let the waiter queue on the lock
            assertFalse("the waiter must queue while the holder has the lock", waiter.isDone());
            releaseFirstExchange.countDown();

            assertEquals("OK", holder.get(20, TimeUnit.SECONDS).get("status").getAsString());
            assertEquals("OK", waiter.get(20, TimeUnit.SECONDS).get("status").getAsString());
            assertEquals(2, exchanges.get());
        } finally {
            releaseFirstExchange.countDown();
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }
}
