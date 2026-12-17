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

package io.supertokens.test.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.inmemorydb.ConnectionPool;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.session.Session;
import io.supertokens.session.accessToken.AccessToken;
import io.supertokens.session.info.SessionInformationHolder;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.Utils;
import io.supertokens.utils.SemVer;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static junit.framework.TestCase.assertNotNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

/*
 * Session refresh must never hold more than one DB connection at a time. It used to hold two:
 * the legacy Case-B promote recursed into refreshSessionHelper from inside the transaction lambda
 * (second connection while the first was still checked out), and token minting inside the lambda
 * could open a nested transaction for signing-key lookups (always, for static-key sessions). With
 * pool-size concurrent refreshes doing this, no thread could acquire its second connection and the
 * whole pool deadlocked until the connection timeout. These tests run only against a real SQL
 * plugin: the pool-size config keys are plugin-scoped, and the in-memory (SQLite shared-cache)
 * storage has no connection pool to pin down - its cache contention under this concurrency fails
 * for unrelated reasons.
 */
public class SessionRefreshPoolDeadlockTest {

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

    // Legacy (CDI <= 5.4) rotation: a refresh mints a child token but the DB keeps the parent as
    // current, so the FIRST use of every freshly rotated refresh token takes the Case-B promote
    // path. Returns such a token for a fresh session.
    private String makeCaseBToken(TestingProcessManager.TestingProcess process, String userId, boolean useStaticKey)
            throws Exception {
        SessionInformationHolder session = Session.createNewSession(process.getProcess(), userId,
                new JsonObject(), new JsonObject(), false, AccessToken.getLatestVersion(), useStaticKey);
        SessionInformationHolder refreshed = Session.refreshSession(process.getProcess(),
                session.refreshToken.token, session.antiCsrfToken, false, AccessToken.getLatestVersion());
        return refreshed.refreshToken.token;
    }

    // Production shape: pool of 3, three concurrent Case-B refreshes. Pre-fix each held one
    // connection while acquiring a second, so all three deadlocked and failed at the pool's
    // connection timeout.
    @Test
    public void concurrentCaseBRefreshesAtPoolSizeDoNotDeadlock() throws Exception {
        final int poolSize = 3;
        Utils.setValueInConfig("postgresql_connection_pool_size", String.valueOf(poolSize));

        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.start(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        if (StorageLayer.isInMemDb(process.getProcess())) {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            return;
        }

        String[] caseBTokens = new String[poolSize];
        for (int i = 0; i < poolSize; i++) {
            caseBTokens[i] = makeCaseBToken(process, "user" + i, false);
        }

        ExecutorService executor = Executors.newFixedThreadPool(poolSize);
        try {
            CountDownLatch startSignal = new CountDownLatch(1);
            List<Future<SessionInformationHolder>> results = new ArrayList<>();
            for (String token : caseBTokens) {
                results.add(executor.submit(() -> {
                    startSignal.await();
                    return Session.refreshSession(process.getProcess(), token, null, false,
                            AccessToken.getLatestVersion());
                }));
            }
            startSignal.countDown();
            for (Future<SessionInformationHolder> result : results) {
                assertNotNull(result.get(30, TimeUnit.SECONDS).accessToken);
            }
        } finally {
            executor.shutdown();
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // The invariant itself: a refresh holds at most one connection, so every path must succeed with
    // a pool of exactly one. Pre-fix, a single Case-B refresh deadlocked here deterministically, and
    // so did any static-key refresh (static key lookups opened a nested transaction on every mint).
    @Test
    public void refreshSucceedsWithPoolSizeOne() throws Exception {
        Utils.setValueInConfig("postgresql_connection_pool_size", "1");

        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.start(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        if (StorageLayer.isInMemDb(process.getProcess())) {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            return;
        }

        // dynamic-key session and static-key session, each through the Case-B promote path
        for (boolean useStaticKey : new boolean[]{false, true}) {
            String caseBToken = makeCaseBToken(process, "user-" + useStaticKey, useStaticKey);
            SessionInformationHolder refreshed = Session.refreshSession(process.getProcess(), caseBToken, null,
                    false, AccessToken.getLatestVersion());
            assertNotNull(refreshed.accessToken);
            assertNotNull(refreshed.refreshToken);
        }

        // a small concurrent burst still gets through the single connection by serializing
        final int concurrency = 4;
        String[] caseBTokens = new String[concurrency];
        for (int i = 0; i < concurrency; i++) {
            caseBTokens[i] = makeCaseBToken(process, "burst-user" + i, i % 2 == 0);
        }
        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try {
            CountDownLatch startSignal = new CountDownLatch(1);
            List<Future<SessionInformationHolder>> results = new ArrayList<>();
            for (String token : caseBTokens) {
                results.add(executor.submit(() -> {
                    startSignal.await();
                    return Session.refreshSession(process.getProcess(), token, null, false,
                            AccessToken.getLatestVersion());
                }));
            }
            startSignal.countDown();
            for (Future<SessionInformationHolder> result : results) {
                assertNotNull(result.get(30, TimeUnit.SECONDS).accessToken);
            }
        } finally {
            executor.shutdown();
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // A config change of the app replaces its SigningKeys with a new, empty instance. When that lands between a
    // refresh's key warm-up and its mint, the mint must still sign with what the warm-up loaded: looking the
    // instance up again would load the keys from storage on a second connection while the refresh transaction
    // holds the first. Every refresh shape, for a dynamic-key and a static-key session.
    //
    // These are single requests, so unlike the tests above they also run on the in-memory storage: there the
    // pool's borrow gauge stands in for the pool of one.
    @Test
    public void refreshSignsWithTheWarmedKeysWhenTheSigningKeysAreReplacedBeforeTheMint() throws Exception {
        Utils.setValueInConfig("postgresql_connection_pool_size", "1");

        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        Main main = process.getProcess();

        for (boolean useStaticKey : new boolean[]{false, true}) {
            // legacy (CDI <= 5.4) refresh with the session's current refresh token
            SessionInformationHolder session = Session.createNewSession(main, "legacy-user-" + useStaticKey,
                    new JsonObject(), new JsonObject(), false, AccessToken.getLatestVersion(), useStaticKey);
            SessionInformationHolder refreshed = withSigningKeysReplacedAfterWarmUp(process, useStaticKey,
                    () -> Session.refreshSession(main, session.refreshToken.token, null, false,
                            AccessToken.getLatestVersion()));
            assertNotNull(refreshed.refreshToken);

            // legacy Case-B promote: warms, promotes, then warms and mints in a second transaction
            String caseBToken = makeCaseBToken(process, "case-b-user-" + useStaticKey, useStaticKey);
            refreshed = withSigningKeysReplacedAfterWarmUp(process, useStaticKey,
                    () -> Session.refreshSession(main, caseBToken, null, false, AccessToken.getLatestVersion()));
            assertNotNull(refreshed.refreshToken);

            // refresh-time rotation (CDI >= 5.6)
            SessionInformationHolder rotatingSession = Session.createNewSession(main,
                    "rotating-user-" + useStaticKey, new JsonObject(), new JsonObject(), false,
                    AccessToken.getLatestVersion(), useStaticKey);
            refreshed = withSigningKeysReplacedAfterWarmUp(process, useStaticKey,
                    () -> Session.refreshSession(main, rotatingSession.refreshToken.token, null, false,
                            AccessToken.getLatestVersion(), SemVer.v5_6));
            assertNotNull(refreshed.refreshToken);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // The same for session verification on CDI <= 5.4, which mints a new access token inside its transaction when
    // it promotes the access token of a freshly rotated refresh token.
    @Test
    public void verifyThatMintsSignsWithTheWarmedKeysWhenTheSigningKeysAreReplacedBeforeTheMint() throws Exception {
        Utils.setValueInConfig("postgresql_connection_pool_size", "1");

        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        Main main = process.getProcess();

        for (boolean useStaticKey : new boolean[]{false, true}) {
            SessionInformationHolder session = Session.createNewSession(main, "user-" + useStaticKey,
                    new JsonObject(), new JsonObject(), false, AccessToken.getLatestVersion(), useStaticKey);
            // the access token of a legacy refresh names its parent, so its first verification promotes and mints
            SessionInformationHolder refreshed = Session.refreshSession(main, session.refreshToken.token, null,
                    false, AccessToken.getLatestVersion());

            SessionInformationHolder verified = withSigningKeysReplacedAfterWarmUp(process, useStaticKey,
                    () -> Session.getSession(main, refreshed.accessToken.token, null, false, false, false));
            assertEquals(session.session.handle, verified.session.handle);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // Session creation mints after its transaction has ended, so it has no warm-up to protect. Right after a
    // config change it loads the keys of the app's new, empty SigningKeys itself - still one connection at a time.
    @Test
    public void sessionCreationRightAfterTheSigningKeysAreReplacedHoldsOneConnection() throws Exception {
        Utils.setValueInConfig("postgresql_connection_pool_size", "1");

        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        boolean borrowGauge = StorageLayer.isInMemDb(main);

        for (boolean useStaticKey : new boolean[]{false, true}) {
            Set<String> kidsInStorage = signingKeyIds(main);
            replaceSigningKeysAsAConfigChangeDoes(process);

            SessionInformationHolder session;
            if (borrowGauge) {
                ConnectionPool.startBorrowTracking(false /* peak gauge only */);
            }
            try {
                session = Session.createNewSession(main, "user-" + useStaticKey, new JsonObject(),
                        new JsonObject(), false, AccessToken.getLatestVersion(), useStaticKey);
            } finally {
                if (borrowGauge) {
                    ConnectionPool.stopBorrowTracking();
                }
            }

            if (borrowGauge) {
                assertEquals("session creation held a second connection on top of its first", 1,
                        ConnectionPool.getPeakConcurrentConnectionsPerThread());
            }
            assertAccessTokenIsSignedWithOneOf(session, kidsInStorage, useStaticKey);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // Runs a session request that mints inside its transaction, replacing the app's SigningKeys right after the
    // request warmed its signing material. The request must succeed while holding one connection at a time (the
    // pool of one on a SQL plugin, the borrow gauge on the in-memory storage), and its access token must be signed
    // with a key the app had before the request.
    private SessionInformationHolder withSigningKeysReplacedAfterWarmUp(
            TestingProcessManager.TestingProcess process, boolean useStaticKey,
            Callable<SessionInformationHolder> request) throws Exception {
        Main main = process.getProcess();
        boolean borrowGauge = StorageLayer.isInMemDb(main);

        SigningKeys signingKeysBeforeRequest = SigningKeys.getInstance(main);
        Set<String> kidsBeforeRequest = signingKeyIds(main);

        AtomicInteger replacements = new AtomicInteger();
        SessionInformationHolder result;
        Session.setAfterWarmSigningMaterialHook(() -> {
            replaceSigningKeysAsAConfigChangeDoes(process);
            replacements.incrementAndGet();
        });
        if (borrowGauge) {
            ConnectionPool.startBorrowTracking(false /* peak gauge only */);
        }
        try {
            result = request.call();
        } finally {
            Session.setAfterWarmSigningMaterialHook(null);
            if (borrowGauge) {
                ConnectionPool.stopBorrowTracking();
            }
        }

        assertTrue("the request did not warm its signing material", replacements.get() >= 1);
        assertNotSame("the app's SigningKeys were not replaced", signingKeysBeforeRequest,
                SigningKeys.getInstance(main));
        if (borrowGauge) {
            assertEquals("the request held a second connection on top of its transaction's: the mint loaded the"
                    + " signing keys instead of using the warmed ones", 1,
                    ConnectionPool.getPeakConcurrentConnectionsPerThread());
        }
        assertAccessTokenIsSignedWithOneOf(result, kidsBeforeRequest, useStaticKey);
        return result;
    }

    private static void assertAccessTokenIsSignedWithOneOf(SessionInformationHolder session, Set<String> kids,
                                                            boolean useStaticKey) {
        assertNotNull(session.accessToken);
        String header = new String(Base64.getUrlDecoder().decode(session.accessToken.token.split("\\.")[0]),
                StandardCharsets.UTF_8);
        String kid = new JsonParser().parse(header).getAsJsonObject().get("kid").getAsString();
        assertTrue("the access token is signed with " + kid + ", which is none of the app's keys from before the"
                + " request: " + kids, kids.contains(kid));
        assertTrue("expected a " + (useStaticKey ? "static" : "dynamic") + " key, got " + kid,
                kid.startsWith(useStaticKey ? "s-" : "d-"));
    }

    // The kids of the app's dynamic and static keys, loading them if the app's SigningKeys is still empty
    private static Set<String> signingKeyIds(Main main) throws Exception {
        SigningKeys signingKeys = SigningKeys.getInstance(main);
        Set<String> kids = new HashSet<>();
        for (SigningKeys.KeyInfo key : signingKeys.getDynamicKeys()) {
            kids.add(key.id);
        }
        for (JWTSigningKeyInfo key : signingKeys.getStaticKeys()) {
            kids.add(key.keyId);
        }
        return kids;
    }

    // What a config change of the app under test does to the signing keys (MultitenancyHelper.loadSigningKeys):
    // every other app keeps its SigningKeys, this one gets a new instance that has loaded nothing yet
    private static void replaceSigningKeysAsAConfigChangeDoes(TestingProcessManager.TestingProcess process) {
        Main main = process.getProcess();
        List<AppIdentifier> apps = new ArrayList<>();
        for (TenantConfig tenant : MultitenancyHelper.getInstance(main).getAllTenants()) {
            AppIdentifier app = tenant.tenantIdentifier.toAppIdentifier();
            if (!apps.contains(app)) {
                apps.add(app);
            }
        }
        SigningKeys.loadForAllTenants(main, apps,
                List.of(process.getAppForTesting().toAppIdentifier().getAsPublicTenantIdentifier()));
    }
}
