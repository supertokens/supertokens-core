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
 *
 */

package io.supertokens.test.readOnlyMode;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.config.Config;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.multitenancy.EmailPasswordConfig;
import io.supertokens.pluginInterface.multitenancy.PasswordlessConfig;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.session.refreshToken.RefreshTokenKey;
import io.supertokens.signingkeys.AccessTokenSigningKey;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.test.DatabaseTestHelper;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import io.supertokens.test.readOnlyMode.ReadOnlyModeTestBase.Response;
import io.supertokens.utils.Utils.PubPriKey;
import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The signing material of a core in read-only mode: requests answer from memory only, the caches are loaded before
 * the core serves and kept current by the job, a malformed dedicated key is harmless, and a key that cannot be
 * confirmed for too long is no longer used to sign.
 */
public class ReadOnlyModeSigningMaterialTest extends ReadOnlyModeTestBase {

    private static final String KEY_VALUE_NAME = ReadOnlyModeSigningKey.KEY_VALUE_NAME;
    private static final String KEY_TABLES_FOR_LOCK =
            "session_access_token_signing_keys, jwt_signing_keys, key_value";

    private static final String[] MALFORMED_VARIANTS = {
            "no separator", "empty public half", "empty private half", "not a key", "mismatched pair"
    };

    // ---- 1. memory-only request path -----------------------------------------------------------------------------

    @Test
    public void aRequestInReadOnlyModeNeverWaitsForTheSigningKeyTables() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject dynamicSession = createSession(readWrite.getProcess(), "user-dynamic", false);
        JsonObject staticSession = createSessionWithStaticKey(readWrite.getProcess(), "user-static");
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess(1);
        Main main = readOnly.getProcess();

        // Warm the HTTP path and the caches before the lock is held.
        assertOk(refresh(main, refreshTokenOf(dynamicSession), null, false));
        assertOk(refreshWithStaticKey(main, refreshTokenOf(staticSession)));
        assertOk(get(main, "/.well-known/jwks.json", null));

        Connection lock = lockSigningKeyTables();
        try {
            assertFast(200, "dynamic-key refresh", () -> refresh(main, refreshTokenOf(dynamicSession), null, false));
            assertFast(200, "static-key refresh", () -> refreshWithStaticKey(main,
                    refreshTokenOf(staticSession)));
            assertFast(200, "JWKS", () -> get(main, "/.well-known/jwks.json", null));

            // With the caches emptied through the test hook nothing waits for the locked tables either: the JWKS
            // and a refresh of a static-key session need these keys and get the retry answer. A dynamic JWT refresh
            // needs only the key of read-only mode, which is not among them, and is served all the same.
            SigningKeys.getInstance(main).clearCachesForTesting();
            assertFast(200, "dynamic-key refresh with empty caches",
                    () -> refresh(main, refreshTokenOf(dynamicSession), null, false));
            assertFast(503, "static-key refresh with empty caches",
                    () -> refreshWithStaticKey(main, refreshTokenOf(staticSession)));
            assertFast(503, "JWKS with empty caches", () -> get(main, "/.well-known/jwks.json", null));

            Response dynamicAfterClear = refresh(main, refreshTokenOf(dynamicSession), null, false);
            assertEquals(dynamicAfterClear.body, 200, dynamicAfterClear.status);
            assertEquals(ReadOnlyModeSigningKey.KEY_ID_PREFIX, jwtHeader(accessTokenOf(dynamicAfterClear.json()))
                    .get("kid").getAsString().substring(0, ReadOnlyModeSigningKey.KEY_ID_PREFIX.length()));
            Response staticAfterClear = refreshWithStaticKey(main, refreshTokenOf(staticSession));
            assertEquals(503, staticAfterClear.status);
            assertEquals("5", staticAfterClear.retryAfter);
            Response jwksAfterClear = get(main, "/.well-known/jwks.json", null);
            assertEquals(503, jwksAfterClear.status);
            assertEquals("5", jwksAfterClear.retryAfter);
        } finally {
            unlock(lock);
        }

        // The job reads the caches again once the tables are free, and the requests are served again.
        assertTrue("the job did not reload the caches", await(() ->
                refresh(main, refreshTokenOf(dynamicSession), null, false).status == 200
                        && refreshWithStaticKey(main, refreshTokenOf(staticSession)).status == 200
                        && get(main, "/.well-known/jwks.json", null).status == 200));
        stop(readOnly);
    }

    // ---- 2. start-up loads the caches ----------------------------------------------------------------------------

    @Test
    public void aReadOnlyCoreAnswersFromMemoryRightAfterItsStart() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-startup", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess(60);
        Main main = readOnly.getProcess();

        // Nothing was requested from this core yet. With the key tables locked, an answer can only come from the
        // caches that start-up loaded.
        Connection lock = lockSigningKeyTables();
        try {
            long start = System.nanoTime();
            Response refreshed = assertOk(refresh(main, refreshTokenOf(session), null, false));
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            assertTrue("refresh answered in " + elapsed + " ms", elapsed < 1000);
            assertEquals("OK", refreshed.json().get("status").getAsString());
            start = System.nanoTime();
            Response jwks = assertOk(get(main, "/.well-known/jwks.json", null));
            elapsed = (System.nanoTime() - start) / 1_000_000;
            assertTrue("JWKS answered in " + elapsed + " ms", elapsed < 1000);
            assertTrue(jwks.body, jwks.body.contains("\"keys\""));
        } finally {
            unlock(lock);
        }
        stop(readOnly);
    }

    @Test
    public void aStaticKeyCreatedWhileTheCoreRunsIsReadByTheJob() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject staticSession = createSessionWithStaticKey(readWrite.getProcess(), "user-static-appearing");
        // The static key as the read-write core stored it, to put it back while the read-only core runs: no second
        // core can run next to it here to create one.
        String staticKeys = staticKeysAsValues(baseDatabase());
        executeSql(readWrite.getProcess(), "DELETE FROM jwt_signing_keys");
        stop(readWrite);

        // A poll every second, so that the test does not wait for the twenty seconds of a real one.
        SigningKeys.setReadOnlyModeKeyRefreshMillisForTesting(1000);
        try {
            runNextProcessInReadOnlyMode();
            TestingProcess readOnly = startProcess(1);
            Main main = readOnly.getProcess();
            try {
                // No static key: a static-key session cannot be refreshed, and the JWKS has none.
                Response before = refreshWithStaticKey(main, refreshTokenOf(staticSession));
                assertEquals(before.body, 503, before.status);
                assertEquals("5", before.retryAfter);
                assertFalse(kidsInJwks(main).stream().anyMatch(kid -> kid.startsWith("s-")));

                // A read-write core creates the key while this core runs. Nothing else is due: the dynamic rotation
                // is days away, so only a poll for the missing static key finds it.
                runSqlOnTheTestDatabase("INSERT INTO jwt_signing_keys (app_id, key_id, key_string, algorithm, "
                        + "created_at) VALUES " + staticKeys);
                assertTrue("the job did not read the static key", await(() ->
                        refreshWithStaticKey(main, refreshTokenOf(staticSession)).status == 200
                                && kidsInJwks(main).stream().anyMatch(kid -> kid.startsWith("s-"))));
            } finally {
                stop(readOnly);
            }
        } finally {
            SigningKeys.resetReadOnlyModeKeyRefreshMillisForTesting();
        }
    }

    // ---- 3. rotation visibility ----------------------------------------------------------------------------------

    @Test
    public void aVerifierHoldingAStandbyJwksAnswerGetsAReplacementKeyBeforeThePrimarySignsWithIt()
            throws Exception {
        // A short update interval, so that the whole rotation fits in well under a minute. It leaves the read-only
        // core below about twenty seconds to start before the primary could create the replacement, also on a
        // loaded machine. The overlap is set on the standby below; the default overlap on a read-write core is 60 s.
        Utils.setValueInConfig("access_token_dynamic_signing_key_update_interval", "0.008"); // 28.8 s
        TestingProcess primary = startProcess();
        JsonObject session = createSession(primary.getProcess(), "user-rotation", false);
        String originalKid = jwtHeader(accessTokenOf(session)).get("kid").getAsString();
        long createdAt = Long.parseLong(originalKid.substring(2));
        List<String> originalKeys = kidsInJwks(primary.getProcess());
        stop(primary);

        runNextProcessInReadOnlyMode();
        SigningKeys.setReadOnlyModeKeyRefreshMillisForTesting(2000);
        try {
            TestingProcess standby = startProcess(1);
            Main standbyMain = standby.getProcess();
            long overlap = 5000;
            AccessTokenSigningKey.getInstance(standbyMain).setDynamicSigningKeyOverlapMS((int) overlap);
            long interval = Config.getConfig(ResourceDistributor.getAppForTesting(), standbyMain)
                    .getAccessTokenDynamicSigningKeyUpdateIntervalInMillis();
            assertTrue("the update interval is too short for the test: " + interval,
                    interval > overlap + 5000);
            long timeThePrimaryCreatesTheReplacement = createdAt + interval - overlap;
            long timeThePrimarySignsWithTheReplacement = timeThePrimaryCreatesTheReplacement + overlap;

            // A read-write core creates the replacement when the rotation becomes due (T1). Simulate that
            // insertion, at the exact time, into the same table.
            long insertAt = timeThePrimaryCreatesTheReplacement - 500;
            while (System.currentTimeMillis() < insertAt) {
                Thread.sleep(20);
            }
            PubPriKey replacementKey = io.supertokens.utils.Utils.generateNewPubPriKey();
            runSqlOnTheTestDatabase("INSERT INTO session_access_token_signing_keys (app_id, created_at_time, value) "
                    + "SELECT app_id, " + timeThePrimaryCreatesTheReplacement + ", '" + replacementKey.toString()
                    + "' FROM session_access_token_signing_keys WHERE created_at_time = " + createdAt + " LIMIT 1");
            String replacementKid = "d-" + timeThePrimaryCreatesTheReplacement;

            // The verifier keeps every standby JWKS answer for the lifetime that answer states. When the primary
            // first signs with the replacement key, no answer it may still hold can miss that key.
            List<JwksSample> samples = new ArrayList<>();
            while (System.currentTimeMillis() <= timeThePrimarySignsWithTheReplacement) {
                long fetchAt = System.currentTimeMillis();
                Response response = assertOk(get(standbyMain, "/.well-known/jwks.json", null));
                long maxAge = maxAgeSeconds(response.cacheControl);
                List<String> kids = kidsOf(response);
                samples.add(new JwksSample(fetchAt, maxAge, kids));
                Thread.sleep(50);
            }
            boolean checkedAtLeastOne = false;
            for (JwksSample sample : samples) {
                if (sample.receivedAt <= timeThePrimarySignsWithTheReplacement
                        && sample.receivedAt + sample.maxAge * 1000
                        >= timeThePrimarySignsWithTheReplacement) {
                    checkedAtLeastOne = true;
                    assertTrue("an answer held at the time the primary signs with the replacement lacked "
                                    + replacementKid + ": " + sample.kids,
                            sample.kids.contains(replacementKid));
                }
            }
            assertTrue("the verifier held no answer when the primary signed with the replacement",
                    checkedAtLeastOne);
            List<String> finalKids = kidsInJwks(standbyMain);
            assertTrue(finalKids.contains(replacementKid));
            assertTrue(finalKids.containsAll(originalKeys));

            // A session refresh still works, and the standby publishes both dynamic keys.
            assertOk(refresh(standbyMain, refreshTokenOf(session), null, false));
            stop(standby);
        } finally {
            SigningKeys.resetReadOnlyModeKeyRefreshMillisForTesting();
        }
    }

    @Test
    public void thePollIntervalPlusTheCacheLifetimeStaysBelowTheDynamicKeyOverlap() throws Exception {
        TestingProcess process = startProcess();
        int overlap = AccessTokenSigningKey.getInstance(process.getProcess()).getDynamicSigningKeyOverlapMS();
        stop(process);
        // Re-reading at the poll interval, then holding the answer for one more poll interval, has to happen
        // before the primary starts signing with the replacement at T1 + overlap.
        assertEquals(20_000, SigningKeys.DEFAULT_READ_ONLY_MODE_KEY_REFRESH_MILLIS);
        assertEquals(60_000, overlap);
        assertTrue(SigningKeys.DEFAULT_READ_ONLY_MODE_KEY_REFRESH_MILLIS
                + SigningKeys.DEFAULT_READ_ONLY_MODE_KEY_REFRESH_MILLIS < overlap);
    }

    // ---- 4. malformed dedicated key ------------------------------------------------------------------------------

    @Test
    public void aMalformedDedicatedKeyInItsOwnAppDoesNotStopACoreThatIsNotInReadOnlyMode() throws Exception {
        String[] variants = malformedValues();
        TestingProcess setup = startProcess();
        String goodValue = queryString(baseDatabase(),
                "SELECT value FROM key_value WHERE name = '" + KEY_VALUE_NAME + "'");
        assertNotNull(goodValue);
        stop(setup);

        for (int i = 0; i < MALFORMED_VARIANTS.length; i++) {
            runSqlOnTheTestDatabase("UPDATE key_value SET value = '" + variants[i] + "' WHERE name = '"
                    + KEY_VALUE_NAME + "'");
            TestingProcess process = startProcess(1);
            Main main = process.getProcess();
            try {
                // Sessions are served, and the JWKS has the dynamic and static keys but no dedicated key.
                JsonObject session = createSession(main, "user-own-" + i, false);
                assertOk(refresh(main, refreshTokenOf(session), null, false));
                List<String> kids = kidsInJwks(main);
                assertFalse(MALFORMED_VARIANTS[i] + ": " + kids,
                        kids.stream().anyMatch(kid -> kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX)));
                // The row is not overwritten: replacing a key is the operator's decision.
                assertEquals(variants[i], queryString(baseDatabase(),
                        "SELECT value FROM key_value WHERE name = '" + KEY_VALUE_NAME + "'"));
                // The job keeps running and publishes the key once the row is corrected.
                runSqlOnTheTestDatabase("UPDATE key_value SET value = '" + goodValue + "' WHERE name = '"
                        + KEY_VALUE_NAME + "'");
                assertTrue(MALFORMED_VARIANTS[i] + ": the job did not publish the corrected key",
                        await(() -> kidsInJwks(main).stream()
                                .anyMatch(kid -> kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX))));
            } finally {
                stop(process);
            }
        }
    }

    @Test
    public void aMalformedDedicatedKeyInAnotherAppDoesNotStopACoreThatIsNotInReadOnlyMode() throws Exception {
        String[] variants = malformedValues();
        TenantIdentifier app = new TenantIdentifier(null, "malformed-key-app", null);
        String appDatabase = poolDatabase(7);

        TestingProcess setup = startProcess();
        Main setupMain = setup.getProcess();
        enableMultitenancy(setupMain);
        Multitenancy.addNewOrUpdateAppOrTenant(setupMain, TenantIdentifier.BASE_TENANT,
                new TenantConfig(app, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, userPoolForTesting(setupMain, 7)));
        assertOk(post(setupMain, app, "/recipe/session", createSessionBody("user-app", false), CDI));
        String goodValue = queryString(appDatabase,
                "SELECT value FROM key_value WHERE name = '" + KEY_VALUE_NAME + "'");
        assertNotNull(goodValue);
        stop(setup);

        for (int i = 0; i < MALFORMED_VARIANTS.length; i++) {
            runSqlOnDatabase(appDatabase, "UPDATE key_value SET value = '" + variants[i] + "' WHERE name = '"
                    + KEY_VALUE_NAME + "'");
            TestingProcess process = startProcess(1);
            Main main = process.getProcess();
            try {
                enableMultitenancy(main);
                JsonObject session = createSession(main, "user-base-" + i, false);
                assertOk(refresh(main, refreshTokenOf(session), null, false));
                List<String> kidsOfApp = kidsInJwks(main, app);
                assertFalse(MALFORMED_VARIANTS[i] + ": " + kidsOfApp,
                        kidsOfApp.stream().anyMatch(kid -> kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX)));
                assertEquals(variants[i], queryString(appDatabase,
                        "SELECT value FROM key_value WHERE name = '" + KEY_VALUE_NAME + "'"));
                runSqlOnDatabase(appDatabase, "UPDATE key_value SET value = '" + goodValue + "' WHERE name = '"
                        + KEY_VALUE_NAME + "'");
                assertTrue(MALFORMED_VARIANTS[i] + ": the job did not publish the corrected key",
                        await(() -> kidsInJwks(main, app).stream()
                                .anyMatch(kid -> kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX))));
            } finally {
                stop(process);
            }
        }
    }

    @Test
    public void aMalformedDedicatedKeyInReadOnlyModeIsTreatedAsMissing() throws Exception {
        String[] variants = malformedValues();
        TestingProcess setup = startProcess();
        JsonObject dynamicSession = createSession(setup.getProcess(), "user-ro-dynamic", false);
        JsonObject staticSession = createSessionWithStaticKey(setup.getProcess(), "user-ro-static");
        stop(setup);
        String goodValue = queryString(baseDatabase(),
                "SELECT value FROM key_value WHERE name = '" + KEY_VALUE_NAME + "'");
        assertNotNull(goodValue);

        runNextProcessInReadOnlyMode();
        try {
            for (int i = 0; i < MALFORMED_VARIANTS.length; i++) {
                runSqlOnTheTestDatabase("UPDATE key_value SET value = '" + variants[i] + "' WHERE name = '"
                        + KEY_VALUE_NAME + "'");
                TestingProcess readOnly = startProcess(60);
                Main main = readOnly.getProcess();
                try {
                    Response dynamic = refresh(main, refreshTokenOf(dynamicSession), null, false);
                    assertEquals(MALFORMED_VARIANTS[i] + ": " + dynamic.body, 503, dynamic.status);
                    assertEquals("5", dynamic.retryAfter);
                    assertOk(refreshWithStaticKey(main, refreshTokenOf(staticSession)));
                    Response jwks = assertOk(get(main, "/.well-known/jwks.json", null));
                    List<String> kids = kidsOf(jwks);
                    assertFalse(MALFORMED_VARIANTS[i] + ": " + kids,
                            kids.stream().anyMatch(kid -> kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX)));
                } finally {
                    stop(readOnly);
                }
            }
        } finally {
            runSqlOnTheTestDatabase("UPDATE key_value SET value = '" + goodValue + "' WHERE name = '"
                    + KEY_VALUE_NAME + "'");
        }
    }

    // ---- 5. unconfirmed key --------------------------------------------------------------------------------------

    @Test
    public void aReadOnlyCoreStopsSigningWithAKeyItCouldNotConfirmForTooLong() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-unconfirmed", false);
        List<String> dedicatedKids = kidsOfTheKey(readWrite.getProcess());
        assertEquals(1, dedicatedKids.size());
        stop(readWrite);

        try {
            ReadOnlyModeSigningKey.setMaxUnconfirmedKeyAgeMillisForTesting(1000);
            ReadOnlyModeSigningKey.setReadAgainAfterMillisForTesting(200);
            runNextProcessInReadOnlyMode();
            TestingProcess readOnly = startProcess(1);
            Main main = readOnly.getProcess();
            Connection lock = lockSigningKeyTables();
            try {
                // Long enough for the last successful read to be older than the maximum age.
                Thread.sleep(2000);
                long start = System.nanoTime();
                Response response = refresh(main, refreshTokenOf(session), null, false);
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                assertTrue("the answer took " + elapsed + " ms", elapsed < 1000);
                assertEquals("expected 503 while the key is unconfirmed: " + response.body, 503, response.status);
                assertEquals("5", response.retryAfter);
                assertTrue(response.body, response.body.contains("could not be confirmed"));
                // Publishing in JWKS does not stop with age.
                Response jwks = assertOk(get(main, "/.well-known/jwks.json", null));
                assertTrue(kidsOf(jwks).containsAll(dedicatedKids));
            } finally {
                unlock(lock);
            }
            // After one successful read the core signs again.
            assertTrue("the core did not sign again after a successful read", await(() ->
                    refresh(main, refreshTokenOf(session), null, false).status == 200));
            stop(readOnly);
        } finally {
            ReadOnlyModeSigningKey.resetMaxUnconfirmedKeyAgeMillisForTesting();
            ReadOnlyModeSigningKey.resetReadAgainAfterMillisForTesting();
        }
    }

    // ---- 6. refresh token key ------------------------------------------------------------------------------------

    @Test
    public void anUncachedRefreshTokenKeyInReadOnlyModeIsReadByTheJob() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-refresh-key", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess(1);
        Main main = readOnly.getProcess();
        assertOk(refresh(main, refreshTokenOf(session), null, false));

        Connection lock = lockSigningKeyTables();
        try {
            RefreshTokenKey.getInstance(ResourceDistributor.getAppForTesting().toAppIdentifier(), main)
                    .clearCachedKeyForTesting();
            long start = System.nanoTime();
            Response response = refresh(main, refreshTokenOf(session), null, false);
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            assertTrue("the answer took " + elapsed + " ms", elapsed < 1000);
            assertEquals(response.body, 503, response.status);
            assertEquals("5", response.retryAfter);
        } finally {
            unlock(lock);
        }
        assertTrue("the job did not read the refresh token key", await(() ->
                refresh(main, refreshTokenOf(session), null, false).status == 200));
        stop(readOnly);
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private static final class JwksSample {
        final long receivedAt;
        final long maxAge;
        final List<String> kids;

        JwksSample(long receivedAt, long maxAge, List<String> kids) {
            this.receivedAt = receivedAt;
            this.maxAge = maxAge;
            this.kids = kids;
        }
    }

    private interface Answer {
        Response get() throws Exception;
    }

    private static void assertFast(int expectedStatus, String what, Answer answer) throws Exception {
        long start = System.nanoTime();
        Response response = answer.get();
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        assertEquals(what + ": " + response.body, expectedStatus, response.status);
        assertTrue(what + " took " + elapsed + " ms", elapsed < 1000);
    }

    private static String[] malformedValues() throws Exception {
        PubPriKey good = io.supertokens.utils.Utils.generateNewPubPriKey();
        String goodValue = good.toString();
        String[] parts = goodValue.split("\\|", 2);
        PubPriKey other = io.supertokens.utils.Utils.generateNewPubPriKey();
        return new String[]{
                parts[0],
                "|" + parts[1],
                parts[0] + "|",
                "not-a-key|also-not-a-key",
                parts[0] + "|" + other.privateKey
        };
    }

    private static List<String> kidsOf(Response response) {
        List<String> kids = new ArrayList<>();
        for (var key : response.json().getAsJsonArray("keys")) {
            kids.add(key.getAsJsonObject().get("kid").getAsString());
        }
        return kids;
    }

    private static List<String> kidsOfTheKey(Main main) throws Exception {
        List<String> kids = new ArrayList<>();
        for (String kid : kidsInJwks(main)) {
            if (kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX)) {
                kids.add(kid);
            }
        }
        return kids;
    }

    private static long maxAgeSeconds(String cacheControl) {
        Matcher matcher = Pattern.compile("max-age=(\\d+)").matcher(cacheControl);
        assertTrue("no max-age in " + cacheControl, matcher.find());
        return Long.parseLong(matcher.group(1));
    }

    private static void enableMultitenancy(Main main) {
        FeatureFlagTestContent.getInstance(main)
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
    }

    private static String baseDatabase() {
        return DatabaseTestHelper.getCurrentTestDatabase();
    }

    private static String poolDatabase(int poolNumber) {
        String workerId = System.getProperty("org.gradle.test.worker", "");
        return workerId.isEmpty() ? "st" + poolNumber : "st" + poolNumber + "_w" + workerId;
    }

    private static Connection lockSigningKeyTables() throws Exception {
        String url = "jdbc:postgresql://" + DatabaseTestHelper.getHost() + ":" + DatabaseTestHelper.getPort() + "/"
                + baseDatabase();
        Connection connection = DriverManager.getConnection(url, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword());
        try {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("LOCK TABLE " + KEY_TABLES_FOR_LOCK + " IN ACCESS EXCLUSIVE MODE");
            }
            return connection;
        } catch (Exception e) {
            // The lock is held by a connection of its own: it must not stay held because the lock statement failed.
            connection.close();
            throw e;
        }
    }

    private static void unlock(Connection connection) throws Exception {
        try {
            connection.rollback();
        } finally {
            connection.close();
        }
    }

    // The static JWT signing keys as values for an INSERT, in the order of the columns the statement names.
    private static String staticKeysAsValues(String database) throws Exception {
        String url = "jdbc:postgresql://" + DatabaseTestHelper.getHost() + ":" + DatabaseTestHelper.getPort() + "/"
                + database;
        StringBuilder values = new StringBuilder();
        try (Connection connection = DriverManager.getConnection(url, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword()); Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "SELECT app_id, key_id, key_string, algorithm, created_at FROM jwt_signing_keys")) {
            while (resultSet.next()) {
                values.append(values.length() == 0 ? "" : ", ").append('(')
                        .append(sqlString(resultSet.getString(1))).append(", ")
                        .append(sqlString(resultSet.getString(2))).append(", ")
                        .append(sqlString(resultSet.getString(3))).append(", ")
                        .append(sqlString(resultSet.getString(4))).append(", ")
                        .append(resultSet.getLong(5)).append(')');
            }
        }
        return values.toString();
    }

    private static String sqlString(String value) {
        return value == null ? "NULL" : "'" + value.replace("'", "''") + "'";
    }

    private static String queryString(String database, String sql) throws Exception {
        String url = "jdbc:postgresql://" + DatabaseTestHelper.getHost() + ":" + DatabaseTestHelper.getPort() + "/"
                + database;
        try (Connection connection = DriverManager.getConnection(url, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword()); Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            assertTrue(resultSet.next());
            return resultSet.getString(1);
        }
    }

    private interface Check {
        boolean holds() throws Exception;
    }

    private static boolean await(Check condition) throws Exception {
        for (int attempt = 0; attempt < 200; attempt++) {
            if (condition.holds()) {
                return true;
            }
            Thread.sleep(50);
        }
        return condition.holds();
    }
}
