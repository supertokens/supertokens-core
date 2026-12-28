/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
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
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.session.accessToken.AccessToken.AccessTokenInfo;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.readOnlyMode.ReadOnlyModeTestBase.Response;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * The key a core in read-only mode signs with is there before it is needed: a core that is not in read-only mode
 * creates it, and every core publishes it in JWKS, whether or not it is in read-only mode.
 */
public class ReadOnlyModeSigningKeyTest extends ReadOnlyModeTestBase {

    // Leave an expired key alongside the valid one, as on a replica whose cleanup is behind.
    private static final String ADD_EXPIRED_KEY = "INSERT INTO session_access_token_signing_keys "
            + "(app_id, created_at_time, value) SELECT app_id, created_at_time - 2592000000, value "
            + "FROM session_access_token_signing_keys";

    private static final String REMOVE_THE_KEY = "DELETE FROM key_value WHERE name = '"
            + ReadOnlyModeSigningKey.KEY_VALUE_NAME + "'";
    // The same key under another id: to a verifier, a replacement.
    private static final String REPLACE_THE_KEY = "UPDATE key_value SET created_at_time = created_at_time + 1 WHERE "
            + "name = '" + ReadOnlyModeSigningKey.KEY_VALUE_NAME + "'";

    private static final String COUNT_THE_KEY = "SELECT COUNT(*) FROM key_value WHERE name = '"
            + ReadOnlyModeSigningKey.KEY_VALUE_NAME + "'";

    @Test
    public void aCoreThatIsNotInReadOnlyModeCreatesTheKeyAndPublishesItWithItsOtherKeys() throws Exception {
        TestingProcess process = startProcess();

        // The session's dynamic key, its static key, and the key of read-only mode: one of each.
        assertEquals(3, kidsInJwks(process.getProcess()).size());
        assertEquals(1, kidsOfTheReadOnlyModeKey(process.getProcess()).size());
        // It is stored once per app, like the other signing material, and only the public key is published.
        assertEquals(1, queryNumber(process.getProcess(), COUNT_THE_KEY));
        stop(process);
    }

    @Test
    public void theKeyIsTheSameAfterARestart() throws Exception {
        TestingProcess first = startProcess();
        List<String> kidsOfTheKey = kidsOfTheReadOnlyModeKey(first.getProcess());
        assertEquals(1, kidsOfTheKey.size());
        stop(first);

        TestingProcess second = startProcess();
        assertEquals(kidsOfTheKey, kidsOfTheReadOnlyModeKey(second.getProcess()));
        assertEquals(1, queryNumber(second.getProcess(), COUNT_THE_KEY));
        stop(second);
    }

    @Test
    public void aReadOnlyCorePublishesTheKeyAndSignsWithIt() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-k", false);
        List<String> kidsOfAReadWriteCore = kidsInJwks(readWrite.getProcess());
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();

        // The same JWKS as a core that is not in read-only mode, so that verifiers can take it from either.
        assertEquals(kidsOfAReadWriteCore, kidsInJwks(readOnly.getProcess()));

        JsonObject refreshed = assertOk(
                refresh(readOnly.getProcess(), refreshTokenOf(session), null, false)).json();
        String accessToken = accessTokenOf(refreshed);
        assertEquals(kidsOfTheReadOnlyModeKey(readOnly.getProcess()).get(0),
                jwtHeader(accessToken).get("kid").getAsString());
        assertTrue(jwtPayload(accessToken).has(AccessTokenInfo.DEGRADED_CLAIM));
        stop(readOnly);
    }

    @Test
    public void aDynamicSessionWaitsForTheDedicatedKeyInsteadOfFallingBack() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-l", false);
        executeSql(readWrite.getProcess(), REMOVE_THE_KEY);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();

        List<String> kids = kidsOfTheReadOnlyModeKey(readOnly.getProcess());
        assertTrue(String.valueOf(kids), kids.isEmpty());
        assertSigningKeyNotReady(readOnly.getProcess(), session);
        stop(readOnly);
    }

    @Test
    public void theKeysReadInsideATransactionNeitherReadTheDatabaseForTheKeyNorCreateIt() throws Exception {
        // SigningKeys.getAllKeysWithoutRefresh is for verifying a token inside a storage transaction, where a
        // second connection of the same pool can exhaust it. So it takes none for the key of read-only mode, not
        // even for an app that has no key yet: its other callers read the database for the key, and on a core that
        // is not in read-only mode create it, the moment they first ask for it.
        TestingProcess process = startProcess();
        Main main = process.getProcess();
        AppIdentifier app = ResourceDistributor.getAppForTesting().toAppIdentifier();
        SigningKeys signingKeys = SigningKeys.getInstance(app, main);

        // What the caller of getAllKeysWithoutRefresh does before it opens its transaction: read the session's keys.
        signingKeys.getDynamicKeys();
        signingKeys.getStaticKeys();

        // The key of read-only mode is neither in the database nor in memory any more.
        executeSql(main, REMOVE_THE_KEY);
        main.getResourceDistributor().removeResource(app, ReadOnlyModeSigningKey.RESOURCE_KEY);

        SQLStorage storage = (SQLStorage) StorageLayer.getStorage(app.getAsPublicTenantIdentifier(), main);
        List<JWTSigningKeyInfo> keysInsideTheTransaction;
        try {
            // In a test, a second connection of the same pool on the same thread is refused (see
            // ConnectionPool.assertNoNestedPoolAcquisition), so a read for the key here would fail this call.
            keysInsideTheTransaction = storage.startTransaction(con -> {
                try {
                    return SigningKeys.getInstance(app, main).getAllKeysWithoutRefresh();
                } catch (UnsupportedJWTSigningAlgorithmException e) {
                    throw new StorageTransactionLogicException(e);
                }
            });
        } catch (StorageTransactionLogicException e) {
            throw (Exception) e.actualException;
        }

        // The session's dynamic key and its static key, as they are in memory, and nothing of the key of read-only
        // mode: the database still has none, and the resource that reads it was not created.
        assertEquals(2, keysInsideTheTransaction.size());
        for (JWTSigningKeyInfo key : keysInsideTheTransaction) {
            assertFalse(key.keyId.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        }
        assertTrue(main.getResourceDistributor()
                .getAllResourcesWithResourceKey(ReadOnlyModeSigningKey.RESOURCE_KEY).isEmpty());
        assertEquals(0, queryNumber(main, COUNT_THE_KEY));
        stop(process);
    }

    @Test
    public void aKeyWithdrawnOrReplacedInTheDatabaseIsNoticedByARunningCore() throws Exception {
        // The cores do not rotate this key themselves. When someone withdraws or replaces it in the database (after
        // a compromise, say), a core that is already running has to notice: it reads again after a while.
        ReadOnlyModeSigningKey.setReadAgainAfterMillisForTesting(200);
        try {
            TestingProcess readWrite = startProcess();
            JsonObject session = createSession(readWrite.getProcess(), "user-m", false);
            List<String> withdrawn = kidsOfTheReadOnlyModeKey(readWrite.getProcess());
            stop(readWrite);

            runNextProcessInReadOnlyMode();
            // With the job that reads the key again running every second (see SyncCoreConfigWithDb).
            TestingProcess readOnly = startProcess(1);
            assertEquals(withdrawn, kidsOfTheReadOnlyModeKey(readOnly.getProcess()));

            // Withdrawn: the core stops publishing it and refuses to sign dynamic JWTs.
            runSqlOnTheTestDatabase(REMOVE_THE_KEY);
            assertTrue(await(() -> kidsOfTheReadOnlyModeKey(readOnly.getProcess()).isEmpty()));
            assertSigningKeyNotReady(readOnly.getProcess(), session);

            // Replaced: a read-write core creates a new one, and the running core publishes and uses it.
            runNextProcessInReadWriteMode();
            TestingProcess replacing = startProcess();
            List<String> replacement = kidsOfTheReadOnlyModeKey(replacing.getProcess());
            stop(replacing);
            assertEquals(1, replacement.size());
            assertNotEquals(withdrawn, replacement);

            assertTrue(await(() -> replacement.equals(kidsOfTheReadOnlyModeKey(readOnly.getProcess()))));
            String accessTokenWithIt = accessTokenOf(
                    assertOk(refresh(readOnly.getProcess(), refreshTokenOf(session), null, false)).json());
            assertEquals(replacement.get(0), jwtHeader(accessTokenWithIt).get("kid").getAsString());
            stop(readOnly);
        } finally {
            ReadOnlyModeSigningKey.setReadAgainAfterMillisForTesting(60 * 1000);
        }
    }

    @Test
    public void aCoreThatIsRunningPublishesAKeyReplacedInTheDatabase() throws Exception {
        // A verifier can take its JWKS from any core. So when the key is replaced while cores run, the core in
        // read-only mode is not the only one that has to read it again: the others have to publish the replacement,
        // and stop publishing the key that is no longer in the database, without waiting for the rotation of the
        // session's keys, which is when they read those again.
        ReadOnlyModeSigningKey.setReadAgainAfterMillisForTesting(200);
        try {
            TestingProcess publisher = startProcess(1);
            JsonObject session = createSession(publisher.getProcess(), "user-m2", false);
            List<String> replaced = kidsOfTheReadOnlyModeKey(publisher.getProcess());
            assertEquals(1, replaced.size());

            runNextProcessInReadOnlyMode();
            TestingProcess readOnly = startProcess(1);
            assertEquals(replaced, kidsOfTheReadOnlyModeKey(readOnly.getProcess()));

            // Simulate a verifier which cached the old JWKS right before replacement. The new key must be
            // visible on both publishers before a standby is allowed to sign with it.
            assertEquals("max-age=600, must-revalidate",
                    assertOk(get(publisher.getProcess(), "/.well-known/jwks.json", null)).cacheControl);
            ReadOnlyModeSigningKey.skipPublicationDelayForTesting(false);
            runSqlOnTheTestDatabase(REPLACE_THE_KEY);
            assertTrue(await(() -> !replaced.equals(kidsOfTheReadOnlyModeKey(readOnly.getProcess()))));
            assertSigningKeyNotReady(readOnly.getProcess(), session);
            assertTrue(await(() -> !replaced.equals(kidsOfTheReadOnlyModeKey(publisher.getProcess()))));
            ReadOnlyModeSigningKey.skipPublicationDelayForTesting(true);
            String accessToken = accessTokenOf(
                    assertOk(refresh(readOnly.getProcess(), refreshTokenOf(session), null, false)).json());
            String signedWith = jwtHeader(accessToken).get("kid").getAsString();
            assertTrue(signedWith.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
            assertFalse(replaced.contains(signedWith));

            List<String> replacement = kidsOfTheReadOnlyModeKey(readOnly.getProcess());
            assertTrue(await(() -> replacement.equals(kidsOfTheReadOnlyModeKey(publisher.getProcess()))));
            // Nothing of the old key is published any more, and a verifier that takes its JWKS from the other core
            // verifies the token with it alone.
            assertFalse(kidsInJwks(publisher.getProcess()).contains(replaced.get(0)));
            assertVerifiesWithTheJwksAlone(publisher.getProcess(), ResourceDistributor.getAppForTesting(),
                    "localhost", accessToken);
            stop(readOnly);
            stop(publisher);
        } finally {
            ReadOnlyModeSigningKey.setReadAgainAfterMillisForTesting(60 * 1000);
        }
    }

    private static void assertSigningKeyNotReady(Main main, JsonObject session) throws Exception {
        Response response = refresh(main, refreshTokenOf(session), null, false);
        assertEquals(response.body, 503, response.status);
        assertEquals("5", response.retryAfter);
    }

    @Test
    public void theStandbyPublishesOnlyDynamicKeysInsideTheNormalRetentionWindow() throws Exception {
        TestingProcess primary = startProcess();
        List<String> expected = kidsInJwks(primary.getProcess());
        executeSql(primary.getProcess(), ADD_EXPIRED_KEY);
        stop(primary);

        runNextProcessInReadOnlyMode();
        TestingProcess standby = startProcess();
        assertEquals(expected, kidsInJwks(standby.getProcess()));
        stop(standby);
    }

    @Test
    public void theJwksIsNotCachedForLongWhileItsKeysCanChangeWithoutARotation() throws Exception {
        // In read-only mode the JWKS can change without any key being rotated: the host can be a connection URI
        // domain the core has not read of yet (the base domain is every other host), or the core can get the key of
        // read-only mode. A verifier that caches the answer of before has to come back for it soon.
        TestingProcess readWrite = startProcess();
        createSession(readWrite.getProcess(), "user-n", false);
        executeSql(readWrite.getProcess(), REMOVE_THE_KEY);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        assertEquals("max-age=60, must-revalidate",
                assertOk(get(readOnly.getProcess(), "/.well-known/jwks.json", null)).cacheControl);
        stop(readOnly);

        // A read-write core creates the key of read-only mode; the read-only core then has it. On the base
        // domain's host the answer is still one that can change, so it is still not cached for long.
        runNextProcessInReadWriteMode();
        stop(startProcess());
        runNextProcessInReadOnlyMode();
        TestingProcess readOnlyWithTheKey = startProcess();
        assertEquals(1, kidsOfTheReadOnlyModeKey(readOnlyWithTheKey.getProcess()).size());
        assertEquals("max-age=60, must-revalidate",
                assertOk(get(readOnlyWithTheKey.getProcess(), "/.well-known/jwks.json", null)).cacheControl);
        stop(readOnlyWithTheKey);
    }

    private interface Check {
        boolean holds() throws Exception;
    }

    // Polls every 50 ms for up to 10 s.
    private static boolean await(Check condition) throws Exception {
        for (int attempt = 0; attempt < 200; attempt++) {
            if (condition.holds()) {
                return true;
            }
            Thread.sleep(50);
        }
        return condition.holds();
    }

    private static List<String> kidsOfTheReadOnlyModeKey(Main main) throws Exception {
        List<String> kids = new ArrayList<>();
        for (String kid : kidsInJwks(main)) {
            if (kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX)) {
                kids.add(kid);
            }
        }
        return kids;
    }
}
