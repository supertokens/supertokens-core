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

package io.supertokens.test.jwt;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.httpRequest.HttpRequest;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTAsymmetricSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.exceptions.DuplicateKeyIdException;
import io.supertokens.pluginInterface.jwt.sqlstorage.JWTRecipeSQLStorage;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.Utils;
import io.supertokens.test.httpRequest.HttpRequestForTesting;
import io.supertokens.utils.SemVer;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * What the signing key endpoints give out must not change for an app that does not use the signing algorithm
 * settings, and the fields that older session APIs carry must keep listing RSA keys only for an app that does.
 */
public class JWKSGoldenTest {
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

    // Two fixed RSA-2048 key pairs, used nowhere else: the X.509 public half and the PKCS#8 private half in base64,
    // as a key row stores them, and the modulus as a JWK carries it (computed outside of the core).

    private static final String DYNAMIC_KEY_PUBLIC =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA/CPx/GLw3nKKlapa91a9EAB0urG4AetX+UziuGiAO3KTUc8YYeS0VgpA" +
            "A6j2pAPGQv5c89wph+FJroSW4b38PRzyJZnXZi8RXU2PQ7Ss4illGRxcOTsxdBlBQOd8u6FciojAPJKpBgA+a+Lfq3JwIy0DGZjX" +
            "5l4OcvpAa6mN8mAtBOplpzrfEwGhmHUwOJiBrlVu2LqAX/CF3ge+7hCtk/IMgqoCn7b0xNiomM+NLwxqz2NsaZNwyYPCsnId7cZ5" +
            "PRWSPyg9y83M3kXNy2ZF//eV9LxYPxUDyX/D9TMdKS/SAtF2NlVN9vrBHjlU5O0Dtv9y7u8j8gOclVq+hRn8QwIDAQAB";

    private static final String DYNAMIC_KEY_PRIVATE =
            "MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQD8I/H8YvDecoqVqlr3Vr0QAHS6sbgB61f5TOK4aIA7cpNRzxhh" +
            "5LRWCkADqPakA8ZC/lzz3CmH4UmuhJbhvfw9HPIlmddmLxFdTY9DtKziKWUZHFw5OzF0GUFA53y7oVyKiMA8kqkGAD5r4t+rcnAj" +
            "LQMZmNfmXg5y+kBrqY3yYC0E6mWnOt8TAaGYdTA4mIGuVW7YuoBf8IXeB77uEK2T8gyCqgKftvTE2KiYz40vDGrPY2xpk3DJg8Ky" +
            "ch3txnk9FZI/KD3LzczeRc3LZkX/95X0vFg/FQPJf8P1Mx0pL9IC0XY2VU32+sEeOVTk7QO2/3Lu7yPyA5yVWr6FGfxDAgMBAAEC" +
            "ggEAFYeMNhzMrHHjW3w8YDpL0n33eamLKL7LuEHUaiKiMHFMGwQv9Mvuiho99RIMXVzlJPtLPJdkBHI8NGal64ipbR53nrZQKi2C" +
            "shDZVtKqoHUgaNB/H3PqeRte8wfRIsRYfovGvmVXgWer7NJmfuE6qgZB6YGfjdAiM7cioQ7NTBC248wRMWjqCG+IsKPK5hCwIIzA" +
            "ZENllxyq/RJ71mai6azo02HIUB37+yB0j8dHV9+jwQw/+TvZPJ+13i8mKMLqsBW9wCYAyEoREcyd0sx19/zbeyizyCrL+mtfaH+N" +
            "GMUemdz3TQ7Fati63P+BFIXpVDF0aRn0Oqy4CZlHvTySgQKBgQD/1g202uZw8QzuzLfUkxHkzADcekDTXtSlwh4Gx3azFXyrqPSz" +
            "5YCD3lKds/QO38E5GSlInbLAbdqCWgSTosQO6b/N5JrkL/n3R8dxyt++zuKuq1poxHkXgKjwlR74209wkF9bFUDWOss7uZ9hDqV1" +
            "jACtAlc/F4N4UNv9lsy4MwKBgQD8TUkoOL7FigEXELQ6zoi1WQydTUi7tinekMZcbvOVGrz+wW88tSq5rccEeox7moxa2kaJSWpd" +
            "oDz91YuI1UyM9LXvRPiJ0AgbT/dU5GyCOwRGn2Di0CEhqU2vJk1YEzgPg9lw26H8sXletBfAyDxO8NxYA7mAuvu3plVWURnbsQKB" +
            "gQDfhno7RfaJP1L5YcxL4qODr+oguH/jLbvFh7EMY0IGfgOLR/dlJmP+00SDnTLjvAPqi11SoNYI4vJDabsN8uwxy3FVxyK9tF1F" +
            "/GT5uzN6VvAfhH9dgiv6qOLyMJf6/kKOKtXlktAvXPcsm6Xw+wb9iPEeOClaaoTnnl5XVmZPmQKBgCbl43mIBiF+fVyI/sByRzFu" +
            "YTt/Rs9p7lqaB3sIwBUk4i6EtBmv9L5bxGs0WaRU137KWEWiQ/vbUIvx+GlIOV0h/Uq+X3Mf16AeXAuCjBgn8SjSOaW+YN1HtOpk" +
            "BVim3eXGdieoNPk4g3XOXjsio+mnyNDpAhiOu3A8/LsqFcqBAoGBAP3vPLSI+SUpV4YqrDHsfqovnF1KmLWh9/C4hNAu+ELburue" +
            "pBTsabWc7n6SrNX0MxVXYREWq1Dn4wKZ4+5Nt/ZpK6CgcjH9dDYOdcqJExq/mRLVfeW5JQdxefwq5vJulNGz7QuJK4cYE3RYOWX3" +
            "JPUi9pJ3zp09n9H8TtoCRC12";

    private static final String DYNAMIC_KEY_MODULUS =
            "_CPx_GLw3nKKlapa91a9EAB0urG4AetX-UziuGiAO3KTUc8YYeS0VgpAA6j2pAPGQv5c89wph-FJroSW4b38PRzyJZnXZi8RXU2P" +
            "Q7Ss4illGRxcOTsxdBlBQOd8u6FciojAPJKpBgA-a-Lfq3JwIy0DGZjX5l4OcvpAa6mN8mAtBOplpzrfEwGhmHUwOJiBrlVu2LqA" +
            "X_CF3ge-7hCtk_IMgqoCn7b0xNiomM-NLwxqz2NsaZNwyYPCsnId7cZ5PRWSPyg9y83M3kXNy2ZF__eV9LxYPxUDyX_D9TMdKS_S" +
            "AtF2NlVN9vrBHjlU5O0Dtv9y7u8j8gOclVq-hRn8Qw";

    private static final String STATIC_KEY_PUBLIC =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA1xvcjs/TpwDkN4leyR3scjOQzS1AsDT5qacQFBS/TxZPjrToiV4nnpJ2" +
            "s2KS0C/EMVw6Rlxh1v4RtO/b9X/cJWFEHnfArwrrJ2nQuTqKDCM+omPbftEUsWjThpc533nT2WE9KMeIuizlHXaOCZly1P8dQ3UO" +
            "xrEUaUJrgZpXIC1Z/Y08jlmSqUAhgStOEmUjJl+w9VzSPMa/MY7dHY9jKJHEUsTuNbqhyHp3CE2vA528sb6684z/si+1chbNE4i/" +
            "2dRtRca/nYa2GuGIKUX1XCFdOpFOKa0UxJ38xk2MZawvcDq8QABr+rw1FZMRLD5wtzR1lfSBa2cJ4fiU0wucNQIDAQAB";

    private static final String STATIC_KEY_PRIVATE =
            "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDXG9yOz9OnAOQ3iV7JHexyM5DNLUCwNPmppxAUFL9PFk+OtOiJ" +
            "XieeknazYpLQL8QxXDpGXGHW/hG079v1f9wlYUQed8CvCusnadC5OooMIz6iY9t+0RSxaNOGlznfedPZYT0ox4i6LOUddo4JmXLU" +
            "/x1DdQ7GsRRpQmuBmlcgLVn9jTyOWZKpQCGBK04SZSMmX7D1XNI8xr8xjt0dj2MokcRSxO41uqHIencITa8DnbyxvrrzjP+yL7Vy" +
            "Fs0TiL/Z1G1Fxr+dhrYa4YgpRfVcIV06kU4prRTEnfzGTYxlrC9wOrxAAGv6vDUVkxEsPnC3NHWV9IFrZwnh+JTTC5w1AgMBAAEC" +
            "ggEASQ+uCJWfMkxzt0dBufafbiSEjKPPomnD2LMlG2T2m5Kc4AAjMTEZLNtbVM9oxSxMK2XDZ02Ob7ro4bdMUuSkLdANFnofKHUB" +
            "bOgcXCV9aOT5q6dWEItMR3uuyLqJjhVvdph38Odg0bdY9HplgO4tGhoyYsyaAbN4ls3X/POinwsY0JsyeBCgcrrY/pinPDD57D9A" +
            "LfW3VZ523zBbkKryHa4pXURRjy4xUyJ2dfto/hwtHgOh3pSGHY/H7DCi93rhpeMZPoqJ3hjUNfAuLUxWdqxUlPQLZKCYOoFhHmnR" +
            "KEChwZJpQWRmrjn8OGzAPVy8auCLAgA3lZIZU9JeF7IvOwKBgQDzJLE2DuUiQO7Net/Tx2REXm4oE8481xGNb1wWvuTyZ3t1WMBO" +
            "2W71Hh6eEx7zpT6bOpANB127sa0noJQMvzrR9HoCxwwYrjUL3RxxSn8wOSsYH6AvQB6J/PqtTRV6qaCL4px5PfQezVEobREQT3ko" +
            "xUGxFNWYipWQwiWuSAqyCwKBgQDie648BOb2hk7hubc2Z/WyLEeINiy0E8vbS2S1QaY9Svo5J6UfZGUbtO+l0gsqkCCiHbQ3JwAf" +
            "Oj0tF4+Vkve/TDZyLoCvDvvjoetW4K39IKz8CEB0U3v1aFGeltnw4FC8Kwm4eQVk+39X0nfuv1ojIUqbBs1osCC+MVZQeyQSvwKB" +
            "gDB6kWbQ43jH75VCuZwVNnW3SkltYYKZ8yL7ICZc23NFlMUZ9AYErm3rGnm0IEi+GtSCgbRHUrYYwAiVqM891bGFCErDezL0kRkT" +
            "dhdUnjV0QJZnv92L8ErdCPJC21SAu8UIYuB9rM3zbAoebPeOkP7DDc0L9WabwySAwViVfqRvAoGBAJ0w1lcV1++WfD0ylrSOJvsI" +
            "vIUPhKtfagfEJhufeu/jkBQHLhXBqmM2i3X9eH6MFfouv5vf17fUxgz7404e+RCupsNM/0eBENaG1T4xJtEe0rECUSnrn4dOZge6" +
            "D32dUqum+1IrvNC/tTyQ+WidKsRjINLEP+C/DZqzx4KIVRslAoGAcQUA4TNrz3SF18YNGelQzCADHanhODjDNx+7DY3+5eeW5F3I" +
            "j4Oae7CqXbqTJdT/xCUIAtcxFXJI6/H4nTn6lslx3jH5l+ZjTOC/p6F84dfkuabsGgCHr8VuZM1noATR4G3qUplQgnvFWLtH+BbR" +
            "MkbwNCIB0dgyV9lAw8y/qsI=";

    private static final String STATIC_KEY_MODULUS =
            "1xvcjs_TpwDkN4leyR3scjOQzS1AsDT5qacQFBS_TxZPjrToiV4nnpJ2s2KS0C_EMVw6Rlxh1v4RtO_b9X_cJWFEHnfArwrrJ2nQ" +
            "uTqKDCM-omPbftEUsWjThpc533nT2WE9KMeIuizlHXaOCZly1P8dQ3UOxrEUaUJrgZpXIC1Z_Y08jlmSqUAhgStOEmUjJl-w9VzS" +
            "PMa_MY7dHY9jKJHEUsTuNbqhyHp3CE2vA528sb6684z_si-1chbNE4i_2dRtRca_nYa2GuGIKUX1XCFdOpFOKa0UxJ38xk2MZawv" +
            "cDq8QABr-rw1FZMRLD5wtzR1lfSBa2cJ4fiU0wucNQ";

    private static final String STATIC_KEY_ID = "s-6d3f0f5c-52f1-4b8e-9a43-6f2f7c1f2a10";

    // The JWK of each fixed key, as the core gave it out before it knew any algorithm other than RS256. The kid of a
    // dynamic key is made of its creation time.
    private static final String GOLDEN_DYNAMIC_JWK = "{\"kty\":\"RSA\",\"kid\":\"d-%d\",\"n\":\"" + DYNAMIC_KEY_MODULUS
            + "\",\"e\":\"AQAB\",\"alg\":\"RS256\",\"use\":\"sig\"}";
    private static final String GOLDEN_STATIC_JWK = "{\"kty\":\"RSA\",\"kid\":\"" + STATIC_KEY_ID + "\",\"n\":\""
            + STATIC_KEY_MODULUS + "\",\"e\":\"AQAB\",\"alg\":\"RS256\",\"use\":\"sig\"}";

    private static final List<String> JWK_MEMBERS = Arrays.asList("kty", "kid", "n", "e", "alg", "use");

    // the default of access_token_dynamic_signing_key_update_interval, and the time before the end of it at which
    // the next dynamic key is created
    private static final long DEFAULT_UPDATE_INTERVAL_SECONDS = 168 * 3600;
    private static final long OVERLAP_SECONDS = 60;

    @Test
    public void jwksAndCacheControlOfAnAppWithoutTheSettingsAreUnchanged() throws Exception {
        String[] args = {"../"};

        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();
        Storage storage = StorageLayer.getStorage(main);
        SessionSQLStorage sessionStorage = (SessionSQLStorage) storage;
        JWTRecipeSQLStorage jwtStorage = (JWTRecipeSQLStorage) storage;

        // The fixed dynamic key takes the place of the one created at startup, so that it is the latest one. The
        // fixed static key is added to the one created at startup, as the newest static key.
        long now = System.currentTimeMillis();
        long dynamicKeyAgeSeconds = 1000;
        long dynamicKeyCreatedAt = now - dynamicKeyAgeSeconds * 1000;
        sessionStorage.removeAccessTokenSigningKeysBefore(app, now + 60000);
        sessionStorage.startTransaction(con -> {
            sessionStorage.addAccessTokenSigningKey_Transaction(app, con,
                    new KeyValueInfo(DYNAMIC_KEY_PUBLIC + "|" + DYNAMIC_KEY_PRIVATE, dynamicKeyCreatedAt));
            sessionStorage.commitTransaction(con);
            return null;
        });
        jwtStorage.startTransaction(con -> {
            try {
                jwtStorage.setJWTSigningKey_Transaction(app, con, new JWTAsymmetricSigningKeyInfo(STATIC_KEY_ID,
                        now, "RS256", STATIC_KEY_PUBLIC, STATIC_KEY_PRIVATE));
            } catch (DuplicateKeyIdException e) {
                throw new StorageTransactionLogicException(e);
            }
            jwtStorage.commitTransaction(con);
            return null;
        });
        // the keys are read from storage again, as after a change of the app
        MultitenancyHelper.getInstance(main).loadSigningKeys(List.of(app.getAsPublicTenantIdentifier()));

        String goldenDynamicJwk = String.format(GOLDEN_DYNAMIC_JWK, dynamicKeyCreatedAt);
        // the fixed values agree with what the public halves say
        assertEquals(goldenDynamicJwk, rsaJwkOf("d-" + dynamicKeyCreatedAt, DYNAMIC_KEY_PUBLIC));
        assertEquals(GOLDEN_STATIC_JWK, rsaJwkOf(STATIC_KEY_ID, STATIC_KEY_PUBLIC));

        // dynamic keys first, then static keys, newest first: the fixed keys, then the static key of startup
        List<JWTSigningKeyInfo> staticRows = jwtStorage.startTransaction(
                con -> jwtStorage.getJWTSigningKeys_Transaction(app, con));
        assertEquals(2, staticRows.size());
        assertEquals(STATIC_KEY_ID, staticRows.get(0).keyId);
        assertEquals("RS256", staticRows.get(1).algorithm);
        String startupStaticJwk = rsaJwkOf(staticRows.get(1).keyId,
                ((JWTAsymmetricSigningKeyInfo) staticRows.get(1)).publicKey);
        String goldenKeys = "[" + goldenDynamicJwk + "," + GOLDEN_STATIC_JWK + "," + startupStaticJwk + "]";

        {
            Map<String, String> responseHeaders = new HashMap<>();
            long beforeRequest = System.currentTimeMillis();
            JsonObject response = HttpRequest.sendGETRequestWithResponseHeaders(main, "",
                    "http://localhost:" + HttpRequestForTesting.corePort + "/.well-known/jwks.json", null,
                    1000, 1000, null, responseHeaders);
            long afterRequest = System.currentTimeMillis();

            // the whole body, member order included
            assertEquals("{\"keys\":" + goldenKeys + "}", response.toString());
            assertEveryKeyIsAnRS256Jwk(response.get("keys").getAsJsonArray());

            // the time left until the next dynamic key is created, in whole seconds
            String cacheControl = responseHeaders.get("Cache-Control");
            assertNotNull(cacheControl);
            Matcher matcher = Pattern.compile("^max-age=(\\d+), must-revalidate$").matcher(cacheControl);
            assertTrue(cacheControl, matcher.matches());
            long maxAge = Long.parseLong(matcher.group(1));
            long maxAgeAtCreation = DEFAULT_UPDATE_INTERVAL_SECONDS - OVERLAP_SECONDS;
            long highest = maxAgeAtCreation - (beforeRequest - dynamicKeyCreatedAt) / 1000;
            long lowest = maxAgeAtCreation - (afterRequest - dynamicKeyCreatedAt) / 1000 - 1;
            assertTrue(cacheControl + " is not within " + lowest + " and " + highest,
                    maxAge >= lowest && maxAge <= highest);
            // a week less the overlap and the age of the key, give or take the duration of this test
            assertTrue(cacheControl, maxAge <= 603740 && maxAge > 603740 - 60);
        }

        {
            JsonObject response = HttpRequestForTesting.sendGETRequest(main, "",
                    "http://localhost:3567/recipe/jwt/jwks", null, 1000, 1000, null, SemVer.v2_9.get(), "jwt");
            assertEquals("{\"keys\":" + goldenKeys + ",\"status\":\"OK\"}", response.toString());
            assertEveryKeyIsAnRS256Jwk(response.get("keys").getAsJsonArray());
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    @Test
    public void olderSessionAPIsListOnlyRSAKeysForAnAppWithTheSettings() throws Exception {
        String[] args = {"../"};

        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        Utils.setValueInConfig("oauth_token_signing_algorithm", "Falcon-R3");
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        Main main = process.getProcess();

        // the app has dynamic keys of the algorithms its settings name, next to its RSA ones
        List<SigningKeys.KeyInfo> dynamicKeys = SigningKeys.getInstance(main).getDynamicKeys();
        assertTrue(dynamicKeys.stream().anyMatch(key -> key.getSigningAlgorithm() == SigningAlgorithm.ES256));
        assertTrue(dynamicKeys.stream().anyMatch(key -> key.getSigningAlgorithm() == SigningAlgorithm.FALCON_R3));
        Set<String> rsaPublicKeys = dynamicKeys.stream()
                .filter(key -> key.getSigningAlgorithm() == SigningAlgorithm.RS256)
                .map(key -> key.value.split("\\|")[0]).collect(Collectors.toSet());
        assertFalse(rsaPublicKeys.isEmpty());
        assertTrue(rsaPublicKeys.size() < dynamicKeys.size());

        // 2.8 has the single key only, the later ones the list of keys as well
        for (SemVer version : new SemVer[]{SemVer.v2_8, SemVer.v2_9, SemVer.v2_20}) {
            boolean hasKeyList = !version.equals(SemVer.v2_8);

            JsonObject handshake = HttpRequestForTesting.sendJsonPOSTRequest(main, "",
                    "http://localhost:3567/recipe/handshake", handshakeRequest(), 1000, 1000, null, version.get(),
                    "session");
            assertEquals("OK", handshake.get("status").getAsString());
            assertLegacyKeyFieldsAreRSAOnly(handshake, rsaPublicKeys, hasKeyList);

            JsonObject sessionRequest = new JsonObject();
            sessionRequest.addProperty("userId", "userId");
            sessionRequest.add("userDataInJWT", new JsonObject());
            sessionRequest.add("userDataInDatabase", new JsonObject());
            sessionRequest.addProperty("enableAntiCsrf", false);
            JsonObject created = HttpRequestForTesting.sendJsonPOSTRequest(main, "",
                    "http://localhost:3567/recipe/session", sessionRequest, 1000, 1000, null, version.get(),
                    "session");
            assertEquals("OK", created.get("status").getAsString());
            assertLegacyKeyFieldsAreRSAOnly(created, rsaPublicKeys, hasKeyList);

            JsonObject verifyRequest = new JsonObject();
            verifyRequest.addProperty("accessToken",
                    created.get("accessToken").getAsJsonObject().get("token").getAsString());
            verifyRequest.addProperty("doAntiCsrfCheck", false);
            verifyRequest.addProperty("enableAntiCsrf", false);
            JsonObject verified = HttpRequestForTesting.sendJsonPOSTRequest(main, "",
                    "http://localhost:3567/recipe/session/verify", verifyRequest, 1000, 1000, null, version.get(),
                    "session");
            assertEquals("OK", verified.get("status").getAsString());
            assertLegacyKeyFieldsAreRSAOnly(verified, rsaPublicKeys, hasKeyList);

            // a refresh carries no signing key, and the verification after it mints a new access token
            JsonObject refreshRequest = new JsonObject();
            refreshRequest.addProperty("refreshToken",
                    created.get("refreshToken").getAsJsonObject().get("token").getAsString());
            refreshRequest.addProperty("enableAntiCsrf", false);
            JsonObject refreshed = HttpRequestForTesting.sendJsonPOSTRequest(main, "",
                    "http://localhost:3567/recipe/session/refresh", refreshRequest, 1000, 1000, null, version.get(),
                    "session");
            assertEquals("OK", refreshed.get("status").getAsString());
            assertFalse(refreshed.has("jwtSigningPublicKey"));
            assertFalse(refreshed.has("jwtSigningPublicKeyList"));

            verifyRequest.addProperty("accessToken",
                    refreshed.get("accessToken").getAsJsonObject().get("token").getAsString());
            verified = HttpRequestForTesting.sendJsonPOSTRequest(main, "",
                    "http://localhost:3567/recipe/session/verify", verifyRequest, 1000, 1000, null, version.get(),
                    "session");
            assertEquals("OK", verified.get("status").getAsString());
            assertTrue(verified.has("accessToken"));
            assertLegacyKeyFieldsAreRSAOnly(verified, rsaPublicKeys, hasKeyList);
        }

        // none of this created or dropped a key
        assertEquals(dynamicKeys.size(), SigningKeys.getInstance(main).getDynamicKeys().size());

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    private static JsonObject handshakeRequest() {
        JsonObject frontendSDKEntry = new JsonObject();
        frontendSDKEntry.addProperty("name", "testName");
        frontendSDKEntry.addProperty("version", "testVersion");

        JsonArray frontendSDK = new JsonArray();
        frontendSDK.add(frontendSDKEntry);

        JsonObject driver = new JsonObject();
        driver.addProperty("name", "testName");
        driver.addProperty("version", "testVersion");

        JsonObject deviceDriverInfo = new JsonObject();
        deviceDriverInfo.add("frontendSDK", frontendSDK);
        deviceDriverInfo.add("driver", driver);
        return deviceDriverInfo;
    }

    // jwtSigningPublicKey is one of the app's RSA dynamic keys, and jwtSigningPublicKeyList is all of them and
    // nothing else
    private static void assertLegacyKeyFieldsAreRSAOnly(JsonObject response, Set<String> rsaPublicKeys,
                                                        boolean hasKeyList) throws Exception {
        String publicKey = response.get("jwtSigningPublicKey").getAsString();
        assertNotNull(parseRSAPublicKey(publicKey));
        assertTrue(rsaPublicKeys.contains(publicKey));

        assertEquals(hasKeyList, response.has("jwtSigningPublicKeyList"));
        if (!hasKeyList) {
            return;
        }
        JsonArray keyList = response.get("jwtSigningPublicKeyList").getAsJsonArray();
        assertEquals(rsaPublicKeys.size(), keyList.size());
        Set<String> listed = new HashSet<>();
        for (JsonElement entry : keyList) {
            String listedKey = entry.getAsJsonObject().get("publicKey").getAsString();
            assertNotNull(parseRSAPublicKey(listedKey));
            listed.add(listedKey);
        }
        assertEquals(rsaPublicKeys, listed);
    }

    private static void assertEveryKeyIsAnRS256Jwk(JsonArray keys) {
        for (JsonElement element : keys) {
            JsonObject jwk = element.getAsJsonObject();
            assertEquals(JWK_MEMBERS, new ArrayList<>(jwk.keySet()));
            assertEquals("RSA", jwk.get("kty").getAsString());
            assertEquals("RS256", jwk.get("alg").getAsString());
            assertEquals("sig", jwk.get("use").getAsString());
        }
    }

    // The JWK of an RSA public key, built without the code under test: n and e are the unsigned big-endian bytes of
    // the modulus and of the public exponent, in base64url without padding.
    private static String rsaJwkOf(String kid, String publicKey) throws Exception {
        RSAPublicKey key = parseRSAPublicKey(publicKey);
        return "{\"kty\":\"RSA\",\"kid\":\"" + kid + "\",\"n\":\"" + base64UrlOfUnsigned(key.getModulus())
                + "\",\"e\":\"" + base64UrlOfUnsigned(key.getPublicExponent())
                + "\",\"alg\":\"RS256\",\"use\":\"sig\"}";
    }

    // fails for a key of any other kind
    private static RSAPublicKey parseRSAPublicKey(String publicKey) throws Exception {
        return (RSAPublicKey) KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)));
    }

    private static String base64UrlOfUnsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
