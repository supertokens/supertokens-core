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
import io.supertokens.test.httpRequest.HttpResponseException;
import io.supertokens.test.oauth.api.OAuthAPIHelper;
import io.supertokens.webserver.api.oauth.OAuthTokenAPI;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * Concurrency of non-rotating OAuth refreshes of one token ({@code POST /recipe/oauth/token}):
 * <ul>
 *   <li>Identical requests in flight at the same time share one provider exchange and get the same response.</li>
 *   <li>Requests that differ in anything (another client secret, another value of a form field, an extra form
 *       field) are not shared; they queue on the token's lock and make their own provider exchange.</li>
 *   <li>Waiting, for the lock or for a shared result, is bounded by {@link OAuthTokenAPI#refreshLockWaitMillis}, after
 *       which the request answers {@code temporarily_unavailable} (503).</li>
 * </ul>
 * The OAuth provider is stubbed ({@link OAuth#doOAuthProxyFormPOSTTestHook}). Its first token exchange is held open
 * on a latch, so the first request stays in flight, holding the token's lock, for as long as a test needs.
 */
public class OAuthNonRotatingRefreshConcurrencyTest {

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

    /** The provider stub of the running test, and every refresh it started in the background. */
    private Provider provider;
    private final List<CompletableFuture<JsonObject>> started = new CopyOnWriteArrayList<>();
    /**
     * Runs the background refreshes. Each one blocks a thread on its HTTP call, so they need a thread each: the common
     * ForkJoin pool has only (CPUs - 1) workers and would start some of them only after others had finished.
     */
    private final ExecutorService requestThreads = Executors.newCachedThreadPool();

    /**
     * Releases the stub and waits for every background refresh to end before removing the stub, also when an
     * assertion failed midway, so no request outlives its test or reaches a real provider.
     */
    @After
    public void restore() {
        if (provider != null) {
            provider.releaseFirstExchange.countDown();
        }
        for (CompletableFuture<JsonObject> request : started) {
            try {
                request.get(30, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // its outcome was asserted (or the test already failed); only its end matters here
            }
        }
        requestThreads.shutdownNow();
        OAuth.doOAuthProxyFormPOSTTestHook = null;
        OAuthTokenAPI.refreshLockWaitMillis = 5000;
    }

    private static final String CLIENT_ID = "test-client-id";
    private static final String CLIENT_SECRET = "test-client-secret";
    private static final String GID = "test-gid-concurrency";
    private static final String EXTERNAL_RT = "st_rt_external_concurrency";
    private static final String INTERNAL_RT = "ory_rt_internal_concurrency";

    /** Provider stub; the first token exchange blocks until released and can be made to fail. */
    private static class Provider {
        final CountDownLatch firstExchangeEntered = new CountDownLatch(1);
        final CountDownLatch releaseFirstExchange = new CountDownLatch(1);
        final AtomicInteger exchanges = new AtomicInteger();
        final List<String> exchangedClientSecrets = new CopyOnWriteArrayList<>();
        /** The form fields each exchange reached the provider with, in exchange order. */
        final List<Map<String, String>> exchangedForms = new CopyOnWriteArrayList<>();
        volatile boolean failFirstExchange = false;

        OAuth.DoOAuthProxyFormPOSTTestHook hook() {
            long exp = System.currentTimeMillis() / 1000L + 3600;
            return (path, proxyToAdmin, formFields) -> {
                JsonObject json = new JsonObject();
                if (path.equals("/oauth2/token")) {
                    int exchange = exchanges.incrementAndGet();
                    exchangedClientSecrets.add(formFields.get("client_secret"));
                    exchangedForms.add(new HashMap<>(formFields));
                    if (exchange == 1) {
                        firstExchangeEntered.countDown();
                        awaitRelease();
                        if (failFirstExchange) {
                            throw new IllegalStateException("provider exchange failed (test)");
                        }
                    }
                    // A distinct jti per exchange, so responses of different exchanges differ.
                    json.addProperty("access_token", fakeProviderAccessToken("jti-" + exchange));
                    json.addProperty("refresh_token", "ory_rt_rotated_concurrency");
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

        private void awaitRelease() {
            try {
                if (!releaseFirstExchange.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the test never released the first exchange");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private static String fakeProviderAccessToken(String jti) {
        long now = System.currentTimeMillis() / 1000L;
        JsonObject header = new JsonObject();
        header.addProperty("typ", "JWT");
        header.addProperty("alg", "RS256");
        header.addProperty("kid", "test-kid");
        JsonObject payload = new JsonObject();
        payload.addProperty("gid", GID);
        payload.addProperty("jti", jti);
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

    private static JsonObject refreshRequestBody(String clientSecret, String scope) {
        JsonObject inputBody = new JsonObject();
        inputBody.addProperty("grant_type", "refresh_token");
        inputBody.addProperty("refresh_token", EXTERNAL_RT);
        inputBody.addProperty("client_id", CLIENT_ID);
        inputBody.addProperty("client_secret", clientSecret);
        if (scope != null) {
            inputBody.addProperty("scope", scope);
        }
        JsonObject body = new JsonObject();
        body.add("inputBody", inputBody);
        body.add("access_token", new JsonObject());
        body.add("id_token", new JsonObject());
        body.addProperty("iss", "http://localhost:3001/auth");
        return body;
    }

    private static JsonObject refreshRequestBody() {
        return refreshRequestBody(CLIENT_SECRET, null);
    }

    /** The default refresh with one more (or one replaced) form field in its {@code inputBody}. */
    private static JsonObject refreshRequestBodyWithFormField(String name, String value) {
        JsonObject body = refreshRequestBody();
        body.getAsJsonObject("inputBody").addProperty(name, value);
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
                null /* sessionHandle */, "jti-seed", System.currentTimeMillis() / 1000L + 3600);
        return process;
    }

    private Provider installProvider(boolean failFirstExchange, long refreshLockWaitMillis) {
        provider = new Provider();
        provider.failFirstExchange = failFirstExchange;
        OAuth.doOAuthProxyFormPOSTTestHook = provider.hook();
        OAuthTokenAPI.refreshLockWaitMillis = refreshLockWaitMillis;
        return provider;
    }

    private CompletableFuture<JsonObject> refreshAsync(Main main, JsonObject body) {
        CompletableFuture<JsonObject> request = CompletableFuture.supplyAsync(() -> {
            try {
                return OAuthAPIHelper.token(main, body);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, requestThreads);
        started.add(request);
        return request;
    }

    /** Starts the first refresh and waits until it is inside the provider exchange, holding the token's lock. */
    private CompletableFuture<JsonObject> startHolder(Main main) throws Exception {
        CompletableFuture<JsonObject> holder = refreshAsync(main, refreshRequestBody());
        assertTrue("the first refresh never reached the provider exchange",
                provider.firstExchangeEntered.await(20, TimeUnit.SECONDS));
        return holder;
    }

    /**
     * Waits until the core reports {@code count} refreshes waiting, for the lock or for a shared result, so a test
     * only releases the holder once the other requests are really queued behind it.
     */
    private static void awaitWaitingRefreshes(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20000;
        while (OAuthTokenAPI.waitingRefreshesForTesting() < count) {
            if (System.currentTimeMillis() > deadline) {
                fail("expected " + count + " waiting refreshes, saw " + OAuthTokenAPI.waitingRefreshesForTesting());
            }
            Thread.sleep(10);
        }
    }

    private static void stop(TestingProcessManager.TestingProcess process) throws Exception {
        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    /**
     * Identical refreshes that arrive while one is in flight wait for it and get its response: one provider exchange,
     * the same access token for every caller.
     */
    @Test
    public void identicalConcurrentRefreshesShareOneExchange() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 10000);

        CompletableFuture<JsonObject> holder = startHolder(main);
        List<CompletableFuture<JsonObject>> followers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            followers.add(refreshAsync(main, refreshRequestBody()));
        }
        awaitWaitingRefreshes(5); // every follower is attached to the in-flight refresh
        for (CompletableFuture<JsonObject> follower : followers) {
            assertFalse("a follower must wait for the in-flight refresh", follower.isDone());
        }
        provider.releaseFirstExchange.countDown();

        JsonObject held = holder.get(20, TimeUnit.SECONDS);
        assertEquals("OK", held.get("status").getAsString());
        String accessToken = held.get("access_token").getAsString();
        for (CompletableFuture<JsonObject> follower : followers) {
            JsonObject response = follower.get(20, TimeUnit.SECONDS);
            assertEquals("OK", response.get("status").getAsString());
            assertEquals("a follower must get the in-flight refresh's tokens", accessToken,
                    response.get("access_token").getAsString());
        }
        assertEquals("identical concurrent refreshes must make one provider exchange", 1,
                provider.exchanges.get());
        stop(process);
    }

    /**
     * A refresh with another client secret is not shared even though everything else matches: the provider must
     * authenticate it itself. It queues on the lock and makes its own exchange with its own secret.
     */
    @Test
    public void refreshWithAnotherClientSecretIsNotShared() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 10000);

        CompletableFuture<JsonObject> holder = startHolder(main);
        CompletableFuture<JsonObject> other = refreshAsync(main, refreshRequestBody("another-secret", null));
        awaitWaitingRefreshes(1); // queued on the token's lock
        assertFalse(other.isDone());
        provider.releaseFirstExchange.countDown();

        JsonObject held = holder.get(20, TimeUnit.SECONDS);
        JsonObject response = other.get(20, TimeUnit.SECONDS);
        assertEquals("OK", held.get("status").getAsString());
        assertEquals("OK", response.get("status").getAsString()); // the stub accepts any secret
        assertEquals(2, provider.exchanges.get());
        assertEquals("the second request must reach the provider with its own secret", "another-secret",
                provider.exchangedClientSecrets.get(1));
        assertNotEquals(held.get("access_token").getAsString(), response.get("access_token").getAsString());
        stop(process);
    }

    /**
     * A refresh whose form fields differ from the in-flight one is a separate request, whether a field has another
     * value or there is an extra field: it is not given the in-flight response but queues on the token's lock and makes
     * its own provider exchange, with its own form fields, and gets its own tokens.
     */
    @Test
    public void refreshWithAnotherFormFieldValueIsNotShared() throws Exception {
        assertRefreshWithFormFieldIsNotShared("scope", "openid");
    }

    @Test
    public void refreshWithAnExtraFormFieldIsNotShared() throws Exception {
        assertRefreshWithFormFieldIsNotShared("audience", "https://api.example.com");
    }

    private void assertRefreshWithFormFieldIsNotShared(String field, String value) throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 10000);

        CompletableFuture<JsonObject> holder = startHolder(main);
        CompletableFuture<JsonObject> other = refreshAsync(main, refreshRequestBodyWithFormField(field, value));
        awaitWaitingRefreshes(1); // queued on the token's lock, not attached to the in-flight refresh
        assertFalse(other.isDone());
        provider.releaseFirstExchange.countDown();

        JsonObject held = holder.get(20, TimeUnit.SECONDS);
        JsonObject response = other.get(20, TimeUnit.SECONDS);
        assertEquals("OK", held.get("status").getAsString());
        assertEquals("OK", response.get("status").getAsString());
        assertEquals("a refresh with different form fields must make its own provider exchange", 2,
                provider.exchanges.get());
        assertNull("the in-flight refresh must not carry the other request's " + field,
                provider.exchangedForms.get(0).get(field));
        assertEquals("the second exchange must reach the provider with its own " + field, value,
                provider.exchangedForms.get(1).get(field));
        assertNotEquals("a refresh with different form fields must not get the in-flight refresh's tokens",
                held.get("access_token").getAsString(), response.get("access_token").getAsString());
        stop(process);
    }

    /** A follower whose in-flight refresh takes longer than the limit gives up with 503 and reaches no provider. */
    @Test
    public void followerGivesUpAfterTheLimitWith503() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 500);

        CompletableFuture<JsonObject> holder = startHolder(main);

        long start = System.nanoTime();
        JsonObject follower = OAuthAPIHelper.token(main, refreshRequestBody());
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals("OAUTH_ERROR", follower.get("status").getAsString());
        assertEquals("temporarily_unavailable", follower.get("error").getAsString());
        assertEquals(503, follower.get("statusCode").getAsInt());
        assertTrue("answered after " + waitedMillis + " ms, before the 500 ms limit", waitedMillis >= 500);
        assertTrue("answered after " + waitedMillis + " ms; it must not wait for the holder", waitedMillis < 4000);
        assertEquals(1, provider.exchanges.get());

        provider.releaseFirstExchange.countDown();
        assertEquals("OK", holder.get(20, TimeUnit.SECONDS).get("status").getAsString());

        // Results are not kept once their request has ended: a later identical refresh makes its own exchange.
        JsonObject after = OAuthAPIHelper.token(main, refreshRequestBody());
        assertEquals("OK", after.get("status").getAsString());
        assertEquals(2, provider.exchanges.get());
        stop(process);
    }

    /**
     * A refresh that differs from the one in flight (another scope) is not shared and queues on the lock; if it
     * cannot get the lock within the limit it answers 503 without reaching the provider.
     */
    @Test
    public void differentRefreshThatCannotGetTheLockInTimeFailsWith503() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 500);

        CompletableFuture<JsonObject> holder = startHolder(main);

        long start = System.nanoTime();
        JsonObject other = OAuthAPIHelper.token(main, refreshRequestBody(CLIENT_SECRET, "openid"));
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals("OAUTH_ERROR", other.get("status").getAsString());
        assertEquals("temporarily_unavailable", other.get("error").getAsString());
        assertEquals(503, other.get("statusCode").getAsInt());
        assertTrue("answered after " + waitedMillis + " ms, before the 500 ms limit", waitedMillis >= 500);
        assertTrue("answered after " + waitedMillis + " ms; it must not wait for the holder", waitedMillis < 4000);
        assertEquals("a refresh that timed out on the lock must not reach the provider", 1,
                provider.exchanges.get());

        provider.releaseFirstExchange.countDown();
        assertEquals("OK", holder.get(20, TimeUnit.SECONDS).get("status").getAsString());
        stop(process);
    }

    /** A different refresh that gets the lock within the limit waits for it and makes its own exchange, as before. */
    @Test
    public void differentRefreshThatGetsTheLockWithinTheLimitSucceeds() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 10000);

        CompletableFuture<JsonObject> holder = startHolder(main);
        CompletableFuture<JsonObject> other = refreshAsync(main, refreshRequestBody(CLIENT_SECRET, "openid"));
        awaitWaitingRefreshes(1); // queued on the token's lock
        assertFalse("the other refresh must queue while the holder has the lock", other.isDone());
        provider.releaseFirstExchange.countDown();

        assertEquals("OK", holder.get(20, TimeUnit.SECONDS).get("status").getAsString());
        assertEquals("OK", other.get(20, TimeUnit.SECONDS).get("status").getAsString());
        assertEquals(2, provider.exchanges.get());
        stop(process);
    }

    /**
     * A follower whose leader is still waiting for the token's lock is not failed by the leader's lock timeout: the
     * leader's limit runs from its own arrival, not the follower's. The follower keeps its own limit and gets the lock
     * when it frees within that limit.
     */
    @Test
    public void followerIsNotFailedByItsLeadersLockTimeout() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 3000);

        // A different refresh of the token (another scope) holds the lock inside its exchange.
        CompletableFuture<JsonObject> holder = refreshAsync(main, refreshRequestBody(CLIENT_SECRET, "openid"));
        assertTrue("the first refresh never reached the provider exchange",
                provider.firstExchangeEntered.await(20, TimeUnit.SECONDS));

        // The leader queues on the lock; an identical follower attaches to it 2 s later.
        CompletableFuture<JsonObject> leader = refreshAsync(main, refreshRequestBody());
        awaitWaitingRefreshes(1);
        Thread.sleep(2000);
        long followerStart = System.nanoTime();
        CompletableFuture<JsonObject> follower = refreshAsync(main, refreshRequestBody());
        awaitWaitingRefreshes(2);

        JsonObject led = leader.get(20, TimeUnit.SECONDS);
        assertEquals("the leader times out on the lock", 503, led.get("statusCode").getAsInt());

        // The lock frees about 1 s into the follower's 3 s limit.
        provider.releaseFirstExchange.countDown();
        assertEquals("OK", holder.get(20, TimeUnit.SECONDS).get("status").getAsString());

        JsonObject response = follower.get(20, TimeUnit.SECONDS);
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - followerStart);
        assertEquals("the follower answered after " + waitedMillis + " ms with " + response, "OK",
                response.get("status").getAsString());
        assertEquals("the follower must make its own exchange once it has the lock", 2, provider.exchanges.get());
        stop(process);
    }

    /** When the in-flight refresh fails, its followers fail the same way instead of retrying the exchange. */
    @Test
    public void followersGetTheFailureOfTheInFlightRefresh() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(true, 10000);

        CompletableFuture<JsonObject> holder = startHolder(main);
        CompletableFuture<JsonObject> follower = refreshAsync(main, refreshRequestBody());
        awaitWaitingRefreshes(1); // attached to the in-flight refresh
        assertFalse(follower.isDone());
        provider.releaseFirstExchange.countDown();

        assertEquals(500, statusCodeOfFailure(holder));
        assertEquals(500, statusCodeOfFailure(follower));
        assertEquals("a follower must not retry the failed exchange", 1, provider.exchanges.get());
        stop(process);
    }

    /**
     * Refreshes with many distinct refresh tokens leave no lock entry behind: the entry is keyed by the token as sent,
     * before it is checked, so keeping it would let the map grow with every distinct value a caller sends. (The
     * provider stub accepts any token; what is checked here is only what the core keeps afterwards.)
     */
    @Test
    public void refreshesWithDistinctTokensLeaveNoLockBehind() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 5000).releaseFirstExchange.countDown();

        for (int i = 0; i < 20; i++) {
            JsonObject body = refreshRequestBody();
            body.getAsJsonObject("inputBody").addProperty("refresh_token", "st_rt_unknown_" + i);
            OAuthAPIHelper.token(main, body);
        }

        assertEquals(0, OAuthTokenAPI.refreshLocksForTesting());
        stop(process);
    }

    /**
     * A token's lock entry stays while a request holds or waits for it, including one that gives up waiting, and is
     * removed when the last of them ends.
     */
    @Test
    public void lockEntryIsRemovedWhenItsLastRequestEnds() throws Exception {
        TestingProcessManager.TestingProcess process = startWithNonRotatingSession();
        Main main = process.getProcess();
        installProvider(false, 500);

        CompletableFuture<JsonObject> holder = startHolder(main);
        assertEquals(1, OAuthTokenAPI.refreshLocksForTesting());

        // Another scope, so it is not shared: it waits for the lock and gives up after the limit.
        JsonObject other = OAuthAPIHelper.token(main, refreshRequestBody(CLIENT_SECRET, "openid"));
        assertEquals(503, other.get("statusCode").getAsInt());
        assertEquals("the holder still has the lock", 1, OAuthTokenAPI.refreshLocksForTesting());

        provider.releaseFirstExchange.countDown();
        assertEquals("OK", holder.get(20, TimeUnit.SECONDS).get("status").getAsString());
        assertEquals(0, OAuthTokenAPI.refreshLocksForTesting());
        stop(process);
    }

    private static int statusCodeOfFailure(CompletableFuture<JsonObject> request) throws Exception {
        try {
            JsonObject response = request.get(20, TimeUnit.SECONDS);
            fail("expected an HTTP error, got " + response);
            return -1;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause().getCause(); // RuntimeException from refreshAsync wraps the HTTP error
            assertTrue("unexpected failure " + cause, cause instanceof HttpResponseException);
            return ((HttpResponseException) cause).statusCode;
        }
    }
}
