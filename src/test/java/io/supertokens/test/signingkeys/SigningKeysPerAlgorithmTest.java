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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.httpRequest.HttpRequest;
import io.supertokens.jwt.JWTSigningFunctions;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.jwt.JWTAsymmetricSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.sqlstorage.JWTRecipeSQLStorage;
import io.supertokens.pluginInterface.multitenancy.*;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.signingkeys.AccessTokenSigningKey;
import io.supertokens.signingkeys.FalconPairChecks;
import io.supertokens.signingkeys.JWTSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.signingkeys.TokenVerifier;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningOperationCounters;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import io.supertokens.test.httpRequest.HttpRequestForTesting;
import org.junit.*;
import org.junit.rules.TestRule;

import java.sql.Connection;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Keys, JWKS and lifecycle of an app whose signing-algorithm settings name an algorithm other than RS256.
 */
public class SigningKeysPerAlgorithmTest {

    private static final String[] SETTINGS = {"access_token_signing_algorithm", "oauth_token_signing_algorithm"};

    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @Rule
    public TestRule retryFlaky = Utils.retryFlakyTest();

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    // the app the helpers below work on; null for the app the process was started with
    private static String appId;

    @Before
    public void beforeEach() {
        Utils.reset();
        appId = null;
    }

    @After
    public void afterEach() {
        SigningKeys.setThrottledReloadIntervalMS(null);
    }

    private static TestingProcess start() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        return process;
    }

    private static void stop(TestingProcess process) throws Exception {
        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    private static boolean isSQL(TestingProcess process) {
        return StorageLayer.getStorage(process.getProcess()).getType() == STORAGE_TYPE.SQL;
    }

    private static AppIdentifier app(TestingProcess process) {
        if (appId != null) {
            return new AppIdentifier(null, appId);
        }
        return process.getAppForTesting().toAppIdentifier();
    }

    private static SigningKeys keys(TestingProcess process) throws Exception {
        return SigningKeys.getInstance(app(process), process.getProcess());
    }

    private static FalconPairChecks pairChecks(TestingProcess process) throws Exception {
        return FalconPairChecks.getInstance(app(process), process.getProcess());
    }

    private static KeyValueInfo[] dynamicRows(TestingProcess process) throws Exception {
        SessionSQLStorage storage = (SessionSQLStorage) StorageLayer.getStorage(process.getProcess());
        return storage.startTransaction(con -> storage.getAccessTokenSigningKeys_Transaction(app(process), con));
    }

    private static List<JWTSigningKeyInfo> staticRows(TestingProcess process) throws Exception {
        JWTRecipeSQLStorage storage = (JWTRecipeSQLStorage) StorageLayer.getStorage(process.getProcess());
        return storage.startTransaction(con -> storage.getJWTSigningKeys_Transaction(app(process), con));
    }

    // adds a dynamic row as another core instance would; returns its kid
    private static String addDynamicRow(TestingProcess process, String stored, long createdAtTime) throws Exception {
        SessionSQLStorage storage = (SessionSQLStorage) StorageLayer.getStorage(process.getProcess());
        storage.startTransaction(con -> {
            try {
                storage.addAccessTokenSigningKey_Transaction(app(process), con,
                        new KeyValueInfo(stored, createdAtTime));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            storage.commitTransaction(con);
            return null;
        });
        return "d-" + createdAtTime;
    }

    private static void addStaticRow(TestingProcess process, String kid, String algorithm, String publicKey,
                                     String privateKey) throws Exception {
        JWTRecipeSQLStorage storage = (JWTRecipeSQLStorage) StorageLayer.getStorage(process.getProcess());
        storage.startTransaction(con -> {
            try {
                storage.setJWTSigningKey_Transaction(app(process), con,
                        new JWTAsymmetricSigningKeyInfo(kid, System.currentTimeMillis(), algorithm, publicKey,
                                privateKey));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            storage.commitTransaction(con);
            return null;
        });
    }

    private static void removeAllDynamicRows(TestingProcess process) throws Exception {
        ((SessionSQLStorage) StorageLayer.getStorage(process.getProcess()))
                .removeAccessTokenSigningKeysBefore(app(process), Long.MAX_VALUE);
    }

    private static long newestDynamicRowTime(TestingProcess process) throws Exception {
        return Arrays.stream(dynamicRows(process)).mapToLong(row -> row.createdAtTime).max().orElse(0);
    }

    private static String stored(SigningKeyPair keyPair) {
        if (keyPair.getAlgorithm() == SigningAlgorithm.RS256) {
            return keyPair.toStoredString();
        }
        return keyPair.getAlgorithm().getName() + ":" + keyPair.toStoredString();
    }

    private static int loadStates(TestingProcess process) {
        return ProcessState.getInstance(process.getProcess())
                .getEventsByName(PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS).size();
    }

    // rebuilds the app's key resources, as a change to any of the app's settings does
    private static void rebuildKeyResources(TestingProcess process) throws Exception {
        MultitenancyHelper.getInstance(process.getProcess())
                .loadSigningKeys(List.of(app(process).getAsPublicTenantIdentifier()));
    }

    // creates the app "a1" with these settings, or changes its settings; the helpers then work on that app
    private static void setAlgorithmsOfApp(TestingProcess process, String accessTokenAlgorithm,
                                           String oauthTokenAlgorithm) throws Exception {
        appId = "a1";
        JsonObject coreConfig = new JsonObject();
        coreConfig.addProperty(SETTINGS[0], accessTokenAlgorithm);
        coreConfig.addProperty(SETTINGS[1], oauthTokenAlgorithm);
        TenantIdentifier tenant = new TenantIdentifier(null, appId, null);
        Multitenancy.addNewOrUpdateAppOrTenant(process.getProcess(), TenantIdentifier.BASE_TENANT,
                new TenantConfig(tenant, new EmailPasswordConfig(true),
                        new ThirdPartyConfig(true, new ThirdPartyConfig.Provider[0]),
                        new PasswordlessConfig(true), null, null, coreConfig));
    }

    private static List<SigningKeys.KeyInfo> dynamicKeysOf(SigningKeys keys, SigningAlgorithm algorithm)
            throws Exception {
        return keys.getDynamicKeys().stream().filter(k -> k.getSigningAlgorithm() == algorithm)
                .collect(Collectors.toList());
    }

    private static List<String> staticKidsOf(SigningKeys keys, SigningAlgorithm algorithm) throws Exception {
        return keys.getStaticKeys().stream().filter(k -> k.algorithm.equals(algorithm.getName()))
                .map(k -> k.keyId).collect(Collectors.toList());
    }

    private static Set<String> members(JsonObject jwk) {
        return jwk.keySet();
    }

    private static void assertJwkShape(JsonObject jwk, SigningAlgorithm algorithm) {
        assertEquals("sig", jwk.get("use").getAsString());
        assertEquals(algorithm.getJwsAlg(), jwk.get("alg").getAsString());
        Base64.Decoder decoder = Base64.getUrlDecoder();
        switch (algorithm) {
            case RS256:
                assertEquals(Set.of("kty", "kid", "n", "e", "alg", "use"), members(jwk));
                assertEquals("RSA", jwk.get("kty").getAsString());
                break;
            case ES256:
                assertEquals(Set.of("kty", "kid", "crv", "x", "y", "alg", "use"), members(jwk));
                assertEquals("EC", jwk.get("kty").getAsString());
                assertEquals("P-256", jwk.get("crv").getAsString());
                assertEquals(32, decoder.decode(jwk.get("x").getAsString()).length);
                assertEquals(32, decoder.decode(jwk.get("y").getAsString()).length);
                break;
            case ED25519:
                assertEquals(Set.of("kty", "kid", "crv", "x", "alg", "use"), members(jwk));
                assertEquals("OKP", jwk.get("kty").getAsString());
                assertEquals("Ed25519", jwk.get("crv").getAsString());
                assertEquals(32, decoder.decode(jwk.get("x").getAsString()).length);
                break;
            case FALCON_R3:
                assertEquals(Set.of("kty", "kid", "pub", "alg", "use"), members(jwk));
                assertEquals("AKP", jwk.get("kty").getAsString());
                assertEquals("https://supertokens.com/jose/alg/falcon-512-round3", jwk.get("alg").getAsString());
                assertEquals(897, decoder.decode(jwk.get("pub").getAsString()).length);
                break;
            default:
                fail();
        }
        for (String member : members(jwk)) {
            // base64url without padding, and no private material
            assertFalse(member, jwk.get(member).getAsString().contains("="));
        }
        assertFalse(jwk.has("d"));
        assertFalse(jwk.has("priv"));
    }

    @Test
    public void testJwksShowsBothKeyTypesForAnES256App() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        if (!isSQL(process)) {
            return;
        }

        List<JsonObject> jwks = SigningKeys.getInstance(process.getProcess()).getJWKS();
        long rsa = jwks.stream().filter(k -> k.get("kty").getAsString().equals("RSA")).count();
        long ec = jwks.stream().filter(k -> k.get("kty").getAsString().equals("EC")).count();
        // one dynamic and one static key per required algorithm
        assertEquals(2, rsa);
        assertEquals(2, ec);

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testAnAppWithoutTheSettingsNeverGetsANonRsaRow() throws Exception {
        Utils.setValueInConfig("access_token_dynamic_signing_key_update_interval", "0.00027"); // 1 second
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        Main main = process.getProcess();
        SigningKeys keys = SigningKeys.getInstance(main);

        // load, JWKS and RS256 JWTs with both kinds of key
        keys.getAllKeys();
        keys.getJWKS();
        JWTSigningFunctions.createJWTToken(main, "RS256", new JsonObject(), "http://localhost:3567", 100, true);
        JWTSigningFunctions.createJWTToken(main, "RS256", new JsonObject(), "http://localhost:3567", 100, false);

        // rotation, and a cache refresh
        Thread.sleep(1500);
        keys.getAllKeys();
        keys.getLatestIssuedDynamicKey();
        keys.updateKeyCacheIfNotChanged(keys.getAllKeys());
        SigningKeys.setThrottledReloadIntervalMS(-1L);
        assertTrue(keys.reloadIfStale());
        keys.getJWKS();
        JWTSigningFunctions.createJWTToken(main, "RS256", new JsonObject(), "http://localhost:3567", 100, true);

        KeyValueInfo[] dynamicRows = dynamicRows(process);
        assertTrue(dynamicRows.length >= 2);
        for (KeyValueInfo row : dynamicRows) {
            assertFalse(row.value.contains(":"));
            // parses as what it always was
            SigningAlgorithm.RS256.parseKeyPair(row.value);
        }
        List<JWTSigningKeyInfo> staticRows = staticRows(process);
        assertEquals(1, staticRows.size());
        assertEquals("RS256", staticRows.get(0).algorithm);

        for (SigningKeys.KeyInfo key : keys.getDynamicKeys()) {
            assertEquals("RS256", key.algorithm);
        }
        for (JsonObject jwk : keys.getJWKS()) {
            assertJwkShape(jwk, SigningAlgorithm.RS256);
        }

        stop(process);
    }

    @Test
    public void testKeysAndJwksOfEachAlgorithmInEitherSetting() throws Exception {
        SigningAlgorithm[] algorithms = {SigningAlgorithm.ES256, SigningAlgorithm.ED25519,
                SigningAlgorithm.FALCON_R3};

        for (String setting : SETTINGS) {
            for (SigningAlgorithm algorithm : algorithms) {
                Utils.reset();
                Utils.setValueInConfig(setting, algorithm.getName());
                TestingProcess process = start();
                if (!isSQL(process)) {
                    return;
                }
                String label = setting + "=" + algorithm.getName();
                SigningKeys keys = SigningKeys.getInstance(process.getProcess());

                // static and dynamic keys of the algorithm exist after load, next to the RS256 ones
                keys.getAllKeys();
                assertEquals(label, 2, keys.getDynamicKeys().size());
                assertEquals(label, 1, dynamicKeysOf(keys, SigningAlgorithm.RS256).size());
                assertEquals(label, 1, dynamicKeysOf(keys, algorithm).size());
                assertEquals(label, 2, keys.getStaticKeys().size());
                assertEquals(label, 1, staticKidsOf(keys, SigningAlgorithm.RS256).size());
                assertEquals(label, 1, staticKidsOf(keys, algorithm).size());

                SigningKeys.KeyInfo dynamicKey = dynamicKeysOf(keys, algorithm).get(0);
                assertEquals("d-" + dynamicKey.createdAtTime, dynamicKey.id);
                assertEquals(algorithm.getName(), dynamicKey.algorithm);
                String staticKid = staticKidsOf(keys, algorithm).get(0);
                assertTrue(staticKid.startsWith("s-"));
                assertEquals(algorithm, keys.getCachedStaticKeyPair(staticKid).getAlgorithm());

                // the key to sign with, of each kind
                assertEquals(dynamicKey.id, keys.getLatestIssuedDynamicKey(algorithm).id);
                assertEquals(dynamicKey.id, keys.getLatestIssuedDynamicKeyWithoutRefresh(algorithm).id);
                assertEquals(staticKid, keys.getStaticKeyForAlgorithm(algorithm).keyId);
                assertEquals("RS256", keys.getLatestIssuedDynamicKey().algorithm);

                // the JWKS: dynamic keys newest first, then the static ones, each in its key type's shape
                List<JsonObject> jwks = keys.getJWKS();
                assertEquals(label, 4, jwks.size());
                Map<String, JsonObject> byKid = new HashMap<>();
                for (JsonObject jwk : jwks) {
                    byKid.put(jwk.get("kid").getAsString(), jwk);
                }
                assertEquals(4, byKid.size());
                assertTrue(jwks.get(0).get("kid").getAsString().startsWith("d-"));
                assertTrue(jwks.get(1).get("kid").getAsString().startsWith("d-"));
                assertTrue(jwks.get(2).get("kid").getAsString().startsWith("s-"));
                assertTrue(jwks.get(3).get("kid").getAsString().startsWith("s-"));
                assertJwkShape(byKid.get(dynamicKey.id), algorithm);
                assertJwkShape(byKid.get(staticKid), algorithm);
                assertJwkShape(byKid.get(dynamicKeysOf(keys, SigningAlgorithm.RS256).get(0).id),
                        SigningAlgorithm.RS256);
                assertJwkShape(byKid.get(staticKidsOf(keys, SigningAlgorithm.RS256).get(0)), SigningAlgorithm.RS256);
                assertEquals(algorithm.toJwk(dynamicKey.id, dynamicKey.getKeyPair().getPublicKey()),
                        byKid.get(dynamicKey.id));

                // and the same over HTTP
                JsonObject response = HttpRequest.sendGETRequestWithResponseHeaders(process.getProcess(), "",
                        "http://localhost:" + HttpRequestForTesting.corePort + "/.well-known/jwks.json", null, 1000,
                        1000, null, new HashMap<>());
                JsonArray httpKeys = response.get("keys").getAsJsonArray();
                assertEquals(4, httpKeys.size());
                for (int i = 0; i < 4; i++) {
                    assertEquals(jwks.get(i), httpKeys.get(i).getAsJsonObject());
                }

                // all of it from one load of each cache at most
                assertTrue(label, loadStates(process) <= 2);

                stop(process);
            }
        }
    }

    @Test
    public void testMaxAgeIsTheTimeUntilTheSoonestNextKeyOverAllAlgorithms() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        Utils.setValueInConfig("access_token_dynamic_signing_key_update_interval", "1"); // 1 hour
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        long overlapSeconds = AccessTokenSigningKey.getInstance(process.getProcess()).getDynamicSigningKeyOverlapMS()
                / 1000;

        {
            // both keys were just created
            long maxAge = SigningKeys.getInstance(process.getProcess()).getCacheDurationInSeconds();
            assertTrue("" + maxAge, maxAge >= 3600 - overlapSeconds - 5 && maxAge <= 3600 - overlapSeconds);
        }

        // the RS256 key is 10 minutes old, the ES256 one 30 minutes: the next ES256 key comes first
        removeAllDynamicRows(process);
        long now = System.currentTimeMillis();
        addDynamicRow(process, stored(SigningAlgorithm.RS256.generateKeyPair()), now - 10 * 60 * 1000);
        addDynamicRow(process, stored(SigningAlgorithm.ES256.generateKeyPair()), now - 30 * 60 * 1000);
        rebuildKeyResources(process);
        {
            SigningKeys keys = SigningKeys.getInstance(process.getProcess());
            long maxAge = keys.getCacheDurationInSeconds();
            assertTrue("" + maxAge, maxAge >= 1800 - overlapSeconds - 5 && maxAge <= 1800 - overlapSeconds);
            assertEquals(2, keys.getDynamicKeys().size());

            Map<String, String> responseHeaders = new HashMap<>();
            HttpRequest.sendGETRequestWithResponseHeaders(process.getProcess(), "",
                    "http://localhost:" + HttpRequestForTesting.corePort + "/.well-known/jwks.json", null, 1000, 1000,
                    null, responseHeaders);
            String cacheControl = responseHeaders.get("Cache-Control");
            assertTrue(cacheControl, cacheControl.matches("max-age=\\d+, must-revalidate"));
            long headerMaxAge = Long.parseLong(cacheControl.substring("max-age=".length(), cacheControl.indexOf(',')));
            assertTrue(cacheControl, headerMaxAge >= 1800 - overlapSeconds - 5
                    && headerMaxAge <= 1800 - overlapSeconds);
        }

        // and the other way around
        removeAllDynamicRows(process);
        now = System.currentTimeMillis();
        addDynamicRow(process, stored(SigningAlgorithm.RS256.generateKeyPair()), now - 40 * 60 * 1000);
        addDynamicRow(process, stored(SigningAlgorithm.ES256.generateKeyPair()), now - 5 * 60 * 1000);
        rebuildKeyResources(process);
        {
            long maxAge = SigningKeys.getInstance(process.getProcess()).getCacheDurationInSeconds();
            assertTrue("" + maxAge, maxAge >= 1200 - overlapSeconds - 5 && maxAge <= 1200 - overlapSeconds);
        }

        stop(process);
    }

    @Test
    public void testTwoSeriesRotateIndependently() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        Utils.setValueInConfig("access_token_dynamic_signing_key_update_interval", "0.005"); // 18 seconds
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        final long interval = 18000;
        final int overlap = 6000;

        // the RS256 series has just got a key. The ES256 key is 10 seconds old: its next one is due in 2 seconds.
        removeAllDynamicRows(process);
        long start = System.currentTimeMillis();
        String rsaKid = addDynamicRow(process, stored(SigningAlgorithm.RS256.generateKeyPair()), start);
        String firstEcKid = addDynamicRow(process, stored(SigningAlgorithm.ES256.generateKeyPair()), start - 10000);
        rebuildKeyResources(process);
        AccessTokenSigningKey.getInstance(process.getProcess()).setDynamicSigningKeyOverlapMS(overlap);
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());

        assertEquals(2, keys.getDynamicKeys().size());
        assertEquals(rsaKid, keys.getLatestIssuedDynamicKey().id);
        assertEquals(firstEcKid, keys.getLatestIssuedDynamicKey(SigningAlgorithm.ES256).id);
        assertEquals(2, dynamicRows(process).length);

        // the next ES256 key is published ahead of use, by the overlap. The RS256 series is not touched.
        Thread.sleep(start + 3500 - System.currentTimeMillis());
        assertEquals(3, keys.getDynamicKeys().size());
        assertEquals(1, dynamicKeysOf(keys, SigningAlgorithm.RS256).size());
        List<SigningKeys.KeyInfo> ecKeys = dynamicKeysOf(keys, SigningAlgorithm.ES256);
        assertEquals(2, ecKeys.size());
        SigningKeys.KeyInfo secondEcKey = ecKeys.get(0);
        assertEquals(firstEcKid, ecKeys.get(1).id);
        assertTrue(secondEcKey.createdAtTime >= start - 10000 + interval - overlap);
        assertTrue(secondEcKey.createdAtTime < start - 10000 + interval);
        // the old key still signs
        assertEquals(firstEcKid, keys.getLatestIssuedDynamicKey(SigningAlgorithm.ES256).id);
        assertEquals(firstEcKid, keys.getLatestIssuedDynamicKeyWithoutRefresh(SigningAlgorithm.ES256).id);
        assertEquals(rsaKid, keys.getLatestIssuedDynamicKey().id);
        assertEquals(3, keys.getJWKS().size() - keys.getStaticKeys().size());

        // once the old ES256 key is past its interval, the new one signs. RS256 still has its first key.
        Thread.sleep(start + 8500 - System.currentTimeMillis());
        assertEquals(secondEcKey.id, keys.getLatestIssuedDynamicKey(SigningAlgorithm.ES256).id);
        assertEquals(rsaKid, keys.getLatestIssuedDynamicKey().id);
        assertEquals(1, dynamicKeysOf(keys, SigningAlgorithm.RS256).size());
        assertEquals(3, dynamicRows(process).length);

        // then the RS256 series gets its next key, due 12 seconds after the start, and ES256 is not touched
        Thread.sleep(start + 13000 - System.currentTimeMillis());
        assertEquals(2, dynamicKeysOf(keys, SigningAlgorithm.RS256).size());
        assertEquals(2, dynamicKeysOf(keys, SigningAlgorithm.ES256).size());
        assertEquals(rsaKid, keys.getLatestIssuedDynamicKey().id);
        assertEquals(4, dynamicRows(process).length);

        stop(process);
    }

    @Test
    public void testKeysCreatedInTheSameMillisecondGetDistinctTimesAndKids() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        Utils.setValueInConfig("oauth_token_signing_algorithm", "Ed25519");
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());

        // seed one row far in the future of the clock: every key created now has to go after it
        removeAllDynamicRows(process);
        long future = System.currentTimeMillis() + 60000;
        addDynamicRow(process, "XS256:not|used", future);
        rebuildKeyResources(process);
        keys = SigningKeys.getInstance(process.getProcess());

        List<SigningKeys.KeyInfo> dynamicKeys = keys.getDynamicKeys();
        assertEquals(3, dynamicKeys.size());
        Set<Long> times = dynamicKeys.stream().map(k -> k.createdAtTime).collect(Collectors.toSet());
        // the three keys were created in one transaction, at the same clock reading
        assertEquals(Set.of(future + 1, future + 2, future + 3), times);
        assertEquals(Set.of("d-" + (future + 1), "d-" + (future + 2), "d-" + (future + 3)),
                dynamicKeys.stream().map(k -> k.id).collect(Collectors.toSet()));
        assertEquals(Set.of("RS256", "ES256", "Ed25519"),
                dynamicKeys.stream().map(k -> k.algorithm).collect(Collectors.toSet()));
        assertEquals(4, dynamicRows(process).length);

        stop(process);
    }

    @Test
    public void testStoredFormat() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        Utils.setValueInConfig("oauth_token_signing_algorithm", "Falcon-R3");
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());
        // an Ed25519 key too, created on demand
        keys.getLatestIssuedDynamicKey(SigningAlgorithm.ED25519);
        keys.getStaticKeyForAlgorithm(SigningAlgorithm.ED25519);

        KeyValueInfo[] rows = dynamicRows(process);
        assertEquals(4, rows.length);
        Map<String, SigningKeys.KeyInfo> cached = new HashMap<>();
        for (SigningKeys.KeyInfo key : keys.getDynamicKeys()) {
            cached.put(key.id, key);
        }
        Set<String> seen = new HashSet<>();
        for (KeyValueInfo row : rows) {
            SigningKeys.KeyInfo key = cached.get("d-" + row.createdAtTime);
            assertNotNull(key);
            seen.add(key.algorithm);
            if (key.getSigningAlgorithm() == SigningAlgorithm.RS256) {
                // unchanged: no prefix
                assertEquals(key.value, row.value);
                assertFalse(row.value.contains(":"));
            } else {
                assertEquals(key.algorithm + ":" + key.value, row.value);
            }
            // never a prefix in the cached value
            assertFalse(key.value.contains(":"));
            assertEquals(key.getKeyPair().toStoredString(), key.value);
            String[] halves = key.value.split("\\|");
            assertEquals(2, halves.length);
            if (key.getSigningAlgorithm() == SigningAlgorithm.FALCON_R3) {
                // the round-3 encodings of Falcon-512
                byte[] publicKey = Base64.getDecoder().decode(halves[0]);
                byte[] privateKey = Base64.getDecoder().decode(halves[1]);
                assertEquals(897, publicKey.length);
                assertEquals(0x09, publicKey[0]);
                assertEquals(1281, privateKey.length);
                assertEquals(0x59, privateKey[0]);
            }
        }
        assertEquals(Set.of("RS256", "ES256", "Falcon-R3", "Ed25519"), seen);

        // static rows carry the canonical name in the algorithm column, and no prefix
        List<JWTSigningKeyInfo> staticRows = staticRows(process);
        assertEquals(Set.of("RS256", "ES256", "Falcon-R3", "Ed25519"),
                staticRows.stream().map(row -> row.algorithm).collect(Collectors.toSet()));
        assertEquals(4, staticRows.size());
        for (JWTSigningKeyInfo row : staticRows) {
            assertTrue(row.keyId.startsWith("s-"));
            assertFalse(row.keyString.contains(":"));
            assertEquals(keys.getCachedStaticKeyPair(row.keyId).toStoredString(), row.keyString);
        }

        stop(process);
    }

    @Test
    public void testRowsOfUnknownAlgorithmsAreSkipped() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());
        Set<String> kidsBefore = keys.getAllKeys().stream().map(k -> k.keyId).collect(Collectors.toSet());
        assertEquals(4, kidsBefore.size());

        SigningKeyPair ecKeyPair = SigningAlgorithm.ES256.generateKeyPair();
        long newest = newestDynamicRowTime(process);
        // an unknown prefix, also one that only differs in case from a known one
        addDynamicRow(process, "ES512:" + ecKeyPair.toStoredString(), newest + 1);
        addDynamicRow(process, "es256:" + ecKeyPair.toStoredString(), newest + 2);
        addStaticRow(process, "s-unknown-algorithm", "XS256", ecKeyPair.getPublicKey().getEncoded(),
                ecKeyPair.getPrivateKey().getEncoded());

        SigningKeys.setThrottledReloadIntervalMS(-1L);
        assertTrue(keys.reloadIfStale());
        assertEquals(kidsBefore, keys.getAllKeys().stream().map(k -> k.keyId).collect(Collectors.toSet()));
        assertEquals(4, keys.getJWKS().size());
        assertNull(keys.getVerificationKey("d-" + (newest + 1)));
        assertNull(keys.getVerificationKey("d-" + (newest + 2)));
        assertNull(keys.getVerificationKey("s-unknown-algorithm"));

        // a rebuilt instance skips them just the same, and the JWKS endpoint answers
        rebuildKeyResources(process);
        JsonObject response = HttpRequest.sendGETRequestWithResponseHeaders(process.getProcess(), "",
                "http://localhost:" + HttpRequestForTesting.corePort + "/.well-known/jwks.json", null, 1000, 1000,
                null, new HashMap<>());
        JsonArray httpKeys = response.get("keys").getAsJsonArray();
        assertEquals(4, httpKeys.size());
        for (int i = 0; i < httpKeys.size(); i++) {
            assertTrue(kidsBefore.contains(httpKeys.get(i).getAsJsonObject().get("kid").getAsString()));
        }

        // nothing was created in their place: the usable keys still cover the app's algorithms
        assertEquals(4, dynamicRows(process).length);
        assertEquals(3, staticRows(process).size());

        stop(process);
    }

    @Test
    public void testAnUnusableDynamicRowOfARequiredAlgorithmIsReplacedOnce() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }

        // the app's only ES256 dynamic row doesn't parse
        removeAllDynamicRows(process);
        long now = System.currentTimeMillis();
        String rsaKid = addDynamicRow(process, stored(SigningAlgorithm.RS256.generateKeyPair()), now - 2);
        String brokenKid = addDynamicRow(process, "ES256:AAAA|AAAA", now - 1);
        rebuildKeyResources(process);
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());
        int statesBefore = loadStates(process);

        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                final int n = i;
                calls.add(executor.submit(() -> {
                    switch (n % 5) {
                        case 0:
                            keys.getJWKS();
                            break;
                        case 1:
                            keys.getAllKeys();
                            break;
                        case 2:
                            assertNull(keys.getVerificationKey(brokenKid));
                            break;
                        case 3:
                            assertEquals("ES256", keys.getLatestIssuedDynamicKey(SigningAlgorithm.ES256).algorithm);
                            break;
                        default:
                            assertNotNull(keys.getVerificationKey(rsaKid));
                            break;
                    }
                    return null;
                }));
            }
            for (Future<?> call : calls) {
                call.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        // exactly one replacement, from one load of both caches
        KeyValueInfo[] rows = dynamicRows(process);
        assertEquals(3, rows.length);
        assertEquals(2, Arrays.stream(rows).filter(row -> row.value.startsWith("ES256:")).count());
        assertEquals(1, dynamicKeysOf(keys, SigningAlgorithm.ES256).size());
        assertNotEquals(brokenKid, dynamicKeysOf(keys, SigningAlgorithm.ES256).get(0).id);
        assertEquals(2, keys.getDynamicKeys().size());
        assertTrue("" + (loadStates(process) - statesBefore), loadStates(process) - statesBefore <= 2);
        // the two usable dynamic keys and the two static ones
        assertEquals(4, keys.getJWKS().size());

        stop(process);
    }

    @Test
    public void testUnusableStaticRowsOfRequiredAlgorithmsAreReplacedAtLoad() throws Exception {
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        setAlgorithmsOfApp(process, "RS256", "RS256");
        keys(process).getAllKeys();
        assertEquals(1, staticRows(process).size());

        // an ES256 static row that doesn't parse, and a Falcon one whose halves belong to two different keys
        addStaticRow(process, "s-broken-es256", "ES256", "AAAA", "AAAA");
        SigningKeyPair falconA = SigningAlgorithm.FALCON_R3.generateKeyPair();
        SigningKeyPair falconB = SigningAlgorithm.FALCON_R3.generateKeyPair();
        addStaticRow(process, "s-mismatched-falcon", "Falcon-R3", falconA.getPublicKey().getEncoded(),
                falconB.getPrivateKey().getEncoded());

        // now the app's settings name both algorithms
        setAlgorithmsOfApp(process, "ES256", "Falcon-R3");
        SigningKeys keys = keys(process);

        List<String> ecKids = staticKidsOf(keys, SigningAlgorithm.ES256);
        List<String> falconKids = staticKidsOf(keys, SigningAlgorithm.FALCON_R3);
        assertEquals(1, ecKids.size());
        assertEquals(1, falconKids.size());
        assertNotEquals("s-broken-es256", ecKids.get(0));
        assertNotEquals("s-mismatched-falcon", falconKids.get(0));
        assertEquals(3, keys.getStaticKeys().size());
        assertEquals(5, staticRows(process).size());
        assertNull(keys.getVerificationKey("s-broken-es256"));
        assertNull(keys.getVerificationKey("s-mismatched-falcon"));
        assertEquals(ecKids.get(0), keys.getStaticKeyForAlgorithm(SigningAlgorithm.ES256).keyId);
        assertEquals(falconKids.get(0), keys.getStaticKeyForAlgorithm(SigningAlgorithm.FALCON_R3).keyId);

        // the mismatched row was checked, and is remembered as failed; the generated key needed no check
        Map<String, Boolean> staticEntries = pairChecks(process).getStaticEntries();
        assertEquals(Map.of("s-mismatched-falcon", false, falconKids.get(0), true), staticEntries);

        // later loads neither check it again nor replace anything
        long falconSignatures = SigningOperationCounters.getFalconSignatureCount();
        SigningKeys.setThrottledReloadIntervalMS(-1L);
        assertTrue(keys.reloadIfStale());
        rebuildKeyResources(process);
        keys(process).getAllKeys();
        assertEquals(falconSignatures, SigningOperationCounters.getFalconSignatureCount());
        assertEquals(5, staticRows(process).size());
        assertEquals(staticEntries, pairChecks(process).getStaticEntries());

        stop(process);
    }

    @Test
    public void testFalconPairChecksRunOncePerRow() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "Falcon-R3");
        long signaturesAtStart = SigningOperationCounters.getFalconSignatureCount();
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        Main main = process.getProcess();
        SigningKeys keys = SigningKeys.getInstance(main);
        keys.getAllKeys();

        // this instance generated its Falcon keys: no pair check for them
        String ownDynamicKid = dynamicKeysOf(keys, SigningAlgorithm.FALCON_R3).get(0).id;
        String ownStaticKid = staticKidsOf(keys, SigningAlgorithm.FALCON_R3).get(0);
        assertEquals(signaturesAtStart, SigningOperationCounters.getFalconSignatureCount());
        assertEquals(Map.of(ownDynamicKid, true), FalconPairChecks.getInstance(main).getDynamicEntries());
        assertEquals(Map.of(ownStaticKid, true), FalconPairChecks.getInstance(main).getStaticEntries());

        // rows from outside the instance are checked once each, at the first load that reads them
        SigningKeyPair outsideDynamic = SigningAlgorithm.FALCON_R3.generateKeyPair();
        SigningKeyPair outsideStatic = SigningAlgorithm.FALCON_R3.generateKeyPair();
        String outsideDynamicKid = addDynamicRow(process, stored(outsideDynamic), newestDynamicRowTime(process) + 1);
        addStaticRow(process, "s-from-outside", "Falcon-R3", outsideStatic.getPublicKey().getEncoded(),
                outsideStatic.getPrivateKey().getEncoded());
        assertEquals(signaturesAtStart, SigningOperationCounters.getFalconSignatureCount());

        SigningKeys.setThrottledReloadIntervalMS(-1L);
        assertTrue(keys.reloadIfStale());
        assertEquals(signaturesAtStart + 2, SigningOperationCounters.getFalconSignatureCount());
        assertNotNull(keys.getVerificationKey(outsideDynamicKid));
        assertNotNull(keys.getVerificationKey("s-from-outside"));
        assertEquals(Map.of(ownDynamicKid, true, outsideDynamicKid, true),
                FalconPairChecks.getInstance(main).getDynamicEntries());
        assertEquals(Map.of(ownStaticKid, true, "s-from-outside", true),
                FalconPairChecks.getInstance(main).getStaticEntries());

        // further loads of the same rows run none: throttled reloads, the JWKS, accessors, and the refresh a
        // session verify makes on an unknown kid
        assertTrue(keys.reloadIfStale());
        keys.getJWKS();
        keys.getAllKeys();
        keys.getLatestIssuedDynamicKey(SigningAlgorithm.FALCON_R3);
        keys.updateKeyCacheIfNotChanged(keys.getAllKeys());
        keys.updateKeyCacheIfNotChanged(keys.getDynamicKeys().stream()
                .map(io.supertokens.utils.Utils::getJWTSigningKeyInfoFromKeyInfo).collect(Collectors.toList()));
        assertEquals(signaturesAtStart + 2, SigningOperationCounters.getFalconSignatureCount());

        // a row whose halves don't match is checked once, and stays skipped
        SigningKeyPair other = SigningAlgorithm.FALCON_R3.generateKeyPair();
        String mismatchedKid = addDynamicRow(process, "Falcon-R3:" + outsideDynamic.getPublicKey().getEncoded() + "|"
                + other.getPrivateKey().getEncoded(), newestDynamicRowTime(process) + 1);
        assertTrue(keys.reloadIfStale());
        assertEquals(signaturesAtStart + 3, SigningOperationCounters.getFalconSignatureCount());
        assertNull(keys.getVerificationKey(mismatchedKid));
        assertEquals(Map.of(ownDynamicKid, true, outsideDynamicKid, true, mismatchedKid, false),
                FalconPairChecks.getInstance(main).getDynamicEntries());
        assertTrue(keys.reloadIfStale());
        keys.getJWKS();
        assertNull(keys.getVerificationKey(mismatchedKid));
        assertEquals(signaturesAtStart + 3, SigningOperationCounters.getFalconSignatureCount());
        // no key was created in its place: the series has keys able to sign
        assertEquals(2, dynamicKeysOf(keys, SigningAlgorithm.FALCON_R3).size());

        // a change to another of the app's settings rebuilds the key resources: their loads run none either,
        // whichever cache loads first
        rebuildKeyResources(process);
        SigningKeys rebuilt = SigningKeys.getInstance(main);
        assertNotSame(keys, rebuilt);
        rebuilt.getStaticKeys(); // a static-only load
        assertTrue(rebuilt.reloadIfStale()); // then a load of both
        rebuildKeyResources(process);
        rebuilt = SigningKeys.getInstance(main);
        rebuilt.getDynamicKeys();
        rebuilt.getAllKeys();
        assertEquals(signaturesAtStart + 3, SigningOperationCounters.getFalconSignatureCount());
        assertEquals(Map.of(ownDynamicKid, true, outsideDynamicKid, true, mismatchedKid, false),
                FalconPairChecks.getInstance(main).getDynamicEntries());
        assertEquals(Map.of(ownStaticKid, true, "s-from-outside", true),
                FalconPairChecks.getInstance(main).getStaticEntries());

        // once the dynamic rows are gone from storage, the next dynamic load drops their entries. The static
        // entries stay as they are.
        removeAllDynamicRows(process);
        assertTrue(rebuilt.reloadIfStale());
        String newDynamicKid = dynamicKeysOf(rebuilt, SigningAlgorithm.FALCON_R3).get(0).id;
        assertEquals(Map.of(newDynamicKid, true), FalconPairChecks.getInstance(main).getDynamicEntries());
        assertEquals(Map.of(ownStaticKid, true, "s-from-outside", true),
                FalconPairChecks.getInstance(main).getStaticEntries());
        assertEquals(signaturesAtStart + 3, SigningOperationCounters.getFalconSignatureCount());

        stop(process);
    }

    @Test
    public void testAnExpiredFalconRowLeavesThePairCheckRecord() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "Falcon-R3");
        Utils.setValueInConfig("access_token_dynamic_signing_key_update_interval", "0.00027"); // 1 second
        Utils.setValueInConfig("access_token_validity", "1"); // 1 second
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        Main main = process.getProcess();
        SigningKeys keys = SigningKeys.getInstance(main);
        keys.getAllKeys();
        String firstKid = dynamicKeysOf(keys, SigningAlgorithm.FALCON_R3).get(0).id;
        String staticKid = staticKidsOf(keys, SigningAlgorithm.FALCON_R3).get(0);
        assertTrue(FalconPairChecks.getInstance(main).getDynamicEntries().containsKey(firstKid));

        // a key can verify for its interval plus twice the access token validity: 3 seconds here
        Thread.sleep(4000);
        keys.getAllKeys();
        Map<String, Boolean> dynamicEntries = FalconPairChecks.getInstance(main).getDynamicEntries();
        assertFalse(dynamicEntries.containsKey(firstKid));
        assertFalse(dynamicEntries.isEmpty());
        assertEquals(dynamicKeysOf(keys, SigningAlgorithm.FALCON_R3).stream().map(k -> k.id)
                .collect(Collectors.toSet()), dynamicEntries.keySet());
        assertEquals(Map.of(staticKid, true), FalconPairChecks.getInstance(main).getStaticEntries());

        stop(process);
    }

    @Test
    public void testSwitchingBackToRS256KeepsTheOtherAlgorithmsKeys() throws Exception {
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        setAlgorithmsOfApp(process, "ES256", "RS256");
        SigningKeys keys = keys(process);
        keys.getAllKeys();
        String ecDynamicKid = dynamicKeysOf(keys, SigningAlgorithm.ES256).get(0).id;
        String ecStaticKid = staticKidsOf(keys, SigningAlgorithm.ES256).get(0);

        setAlgorithmsOfApp(process, "RS256", "RS256");
        SigningKeys rebuilt = keys(process);
        assertNotSame(keys, rebuilt);

        // both ES256 keys are still published and still verify
        List<String> jwksKids = rebuilt.getJWKS().stream().map(jwk -> jwk.get("kid").getAsString())
                .collect(Collectors.toList());
        assertEquals(4, jwksKids.size());
        assertTrue(jwksKids.contains(ecDynamicKid));
        assertTrue(jwksKids.contains(ecStaticKid));
        assertNotNull(rebuilt.getVerificationKey(ecDynamicKid));
        assertNotNull(rebuilt.getVerificationKey(ecStaticKid));
        assertEquals("RS256", rebuilt.getLatestIssuedDynamicKey().algorithm);

        // and no further ES256 key is created
        SigningKeys.setThrottledReloadIntervalMS(-1L);
        assertTrue(rebuilt.reloadIfStale());
        assertEquals(2, dynamicRows(process).length);
        assertEquals(2, staticRows(process).size());

        stop(process);
    }

    @Test
    public void testAnExpiredKeyOfAnAlgorithmNoLongerRequiredIsNotReplaced() throws Exception {
        Utils.setValueInConfig("access_token_dynamic_signing_key_update_interval", "0.00027"); // 1 second
        Utils.setValueInConfig("access_token_validity", "1"); // 1 second
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        setAlgorithmsOfApp(process, "ES256", "RS256");
        keys(process).getAllKeys();
        setAlgorithmsOfApp(process, "RS256", "RS256");
        SigningKeys keys = keys(process);
        assertFalse(dynamicKeysOf(keys, SigningAlgorithm.ES256).isEmpty());
        String ecStaticKid = staticKidsOf(keys, SigningAlgorithm.ES256).get(0);
        long ecRows = Arrays.stream(dynamicRows(process)).filter(row -> row.value.startsWith("ES256:")).count();

        // past the key's interval plus twice the access token validity
        Thread.sleep(4000);
        assertTrue(dynamicKeysOf(keys, SigningAlgorithm.ES256).isEmpty());
        assertFalse(dynamicKeysOf(keys, SigningAlgorithm.RS256).isEmpty());
        List<String> jwksKids = keys.getJWKS().stream().map(jwk -> jwk.get("kid").getAsString())
                .collect(Collectors.toList());
        // the static key stays
        assertTrue(jwksKids.contains(ecStaticKid));
        assertEquals(1, keys.getJWKS().stream().filter(jwk -> jwk.get("kty").getAsString().equals("EC")).count());
        assertEquals(ecRows,
                Arrays.stream(dynamicRows(process)).filter(row -> row.value.startsWith("ES256:")).count());

        stop(process);
    }

    @Test
    public void testConcurrentFirstCreationOfAStaticKeyLeavesOneRow() throws Exception {
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }

        // each instance has its own refresh lock, as the instances of several core processes would
        int threads = 8;
        List<SigningKeys> instances = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            rebuildKeyResources(process);
            instances.add(SigningKeys.getInstance(process.getProcess()));
        }
        assertEquals(threads, new HashSet<>(instances.stream().map(System::identityHashCode)
                .collect(Collectors.toList())).size());

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> calls = new ArrayList<>();
            for (SigningKeys instance : instances) {
                calls.add(executor.submit(() -> {
                    go.await();
                    return instance.getStaticKeyForAlgorithm(SigningAlgorithm.ES256).keyId;
                }));
            }
            go.countDown();
            Set<String> kids = new HashSet<>();
            for (Future<String> call : calls) {
                kids.add(call.get(30, TimeUnit.SECONDS));
            }
            assertEquals(1, kids.size());

            List<JWTSigningKeyInfo> ecRows = staticRows(process).stream()
                    .filter(row -> row.algorithm.equals("ES256")).collect(Collectors.toList());
            assertEquals(1, ecRows.size());
            assertEquals(kids.iterator().next(), ecRows.get(0).keyId);
        } finally {
            executor.shutdownNow();
        }

        stop(process);
    }

    @Test
    public void testConcurrentFirstOnDemandDynamicKeyCostsOneLoad() throws Exception {
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        SigningKeys keys = SigningKeys.getInstance(process.getProcess());
        keys.getAllKeys();
        assertEquals(1, dynamicRows(process).length);
        int statesBefore = loadStates(process);

        int threads = 12;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> calls = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                calls.add(executor.submit(() -> {
                    go.await();
                    return keys.getLatestIssuedDynamicKey(SigningAlgorithm.ED25519).id;
                }));
            }
            go.countDown();
            Set<String> kids = new HashSet<>();
            for (Future<String> call : calls) {
                kids.add(call.get(30, TimeUnit.SECONDS));
            }
            assertEquals(1, kids.size());
        } finally {
            executor.shutdownNow();
        }

        // one load of both caches, one row
        assertEquals(2, loadStates(process) - statesBefore);
        KeyValueInfo[] rows = dynamicRows(process);
        assertEquals(2, rows.length);
        assertEquals(1, Arrays.stream(rows).filter(row -> row.value.startsWith("Ed25519:")).count());

        // further calls are served from memory, and the key is published
        for (int i = 0; i < 20; i++) {
            keys.getLatestIssuedDynamicKey(SigningAlgorithm.ED25519);
            keys.getLatestIssuedDynamicKeyWithoutRefresh(SigningAlgorithm.ED25519);
        }
        assertEquals(2, loadStates(process) - statesBefore);
        assertEquals(1, keys.getJWKS().stream().filter(jwk -> jwk.get("kty").getAsString().equals("OKP")).count());
        // the app's settings don't name the algorithm: no static key was made for it
        assertTrue(staticKidsOf(keys, SigningAlgorithm.ED25519).isEmpty());

        stop(process);
    }

    @Test
    public void testAnUnusableRS256StaticRowIsReplacedAtLoad() throws Exception {
        TestingProcess process = start();
        if (!StorageLayer.getStorage(process.getProcess()).getClass().getName().contains("inmemorydb")) {
            return; // the statement below uses the in-memory database's table name
        }
        setAlgorithmsOfApp(process, "RS256", "RS256");
        keys(process).getAllKeys();
        List<JWTSigningKeyInfo> rows = staticRows(process);
        assertEquals(1, rows.size());
        String brokenKid = rows.get(0).keyId;

        // the app's only RS256 static row no longer parses
        SQLStorage storage = (SQLStorage) StorageLayer.getStorage(process.getProcess());
        storage.startTransaction(con -> {
            try (Statement st = ((Connection) con.getConnection()).createStatement()) {
                assertEquals(1, st.executeUpdate(
                        "UPDATE jwt_signing_keys SET key_string = 'AAAA|AAAA' WHERE app_id = '" + appId + "'"));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            storage.commitTransaction(con);
            return null;
        });

        // the next load of the static keys counts it as missing, and creates its replacement
        SigningKeys keys = keys(process);
        SigningKeys.setThrottledReloadIntervalMS(-1L);
        assertTrue(keys.reloadIfStale());

        List<String> rsaKids = staticKidsOf(keys, SigningAlgorithm.RS256);
        assertEquals(1, rsaKids.size());
        assertNotEquals(brokenKid, rsaKids.get(0));
        assertEquals(2, staticRows(process).size());
        assertNull(keys.getVerificationKey(brokenKid));
        assertEquals(rsaKids.get(0),
                keys.getStaticKeyForAlgorithm(JWTSigningKey.SupportedAlgorithms.RS256).keyId);
        assertEquals(rsaKids.get(0), keys.getStaticKeyForAlgorithm(SigningAlgorithm.RS256).keyId);

        // a mint with the static key uses the replacement
        String jwt = JWTSigningFunctions.createJWTToken(app(process), process.getProcess(), "RS256",
                new JsonObject(), "http://localhost", 3600, false);
        String header = new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[0]));
        assertTrue(header, header.contains("\"" + rsaKids.get(0) + "\""));

        // later loads replace nothing more
        assertTrue(keys.reloadIfStale());
        rebuildKeyResources(process);
        assertEquals(rsaKids, staticKidsOf(keys(process), SigningAlgorithm.RS256));
        assertEquals(2, staticRows(process).size());

        stop(process);
    }

    @Test
    public void testADeletedAppLeavesNoPerAppRecordBehind() throws Exception {
        TestingProcess process = start();
        if (!isSQL(process)) {
            return;
        }
        Main main = process.getProcess();
        // creating the first ES256 static key takes the app's first-key lock
        setAlgorithmsOfApp(process, "ES256", "RS256");
        AppIdentifier app = app(process);
        assertEquals(1, staticKidsOf(keys(process), SigningAlgorithm.ES256).size());
        // and reading the app's rejection counts creates them, as its first rejected token does
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));
        assertTrue(JWTSigningKey.getAppsWithFirstKeyLock(main).contains(app));
        assertTrue(TokenVerifier.getAppsWithCounts(main).contains(app));

        // a change to the app's settings keeps both
        setAlgorithmsOfApp(process, "ES256", "Ed25519");
        assertTrue(JWTSigningKey.getAppsWithFirstKeyLock(main).contains(app));
        assertTrue(TokenVerifier.getAppsWithCounts(main).contains(app));

        Multitenancy.deleteApp(app, main);
        assertFalse(JWTSigningKey.getAppsWithFirstKeyLock(main).contains(app));
        assertFalse(TokenVerifier.getAppsWithCounts(main).contains(app));

        stop(process);
    }
}
