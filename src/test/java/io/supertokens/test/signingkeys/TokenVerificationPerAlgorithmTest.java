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
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.exceptions.TryRefreshTokenException;
import io.supertokens.oauth.OAuth;
import io.supertokens.oauth.OAuthToken;
import io.supertokens.oauth.exceptions.OAuthAPIException;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.session.Session;
import io.supertokens.session.accessToken.AccessToken;
import io.supertokens.session.accessToken.AccessToken.AccessTokenInfo;
import io.supertokens.session.info.SessionInformationHolder;
import io.supertokens.session.info.TokenInfo;
import io.supertokens.session.jwt.JWT;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.signingkeys.TokenVerifier;
import io.supertokens.signingkeys.TokenVerifier.EntryPoint;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningOperationCounters;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;

/**
 * Verification of tokens signed with keys of each signing algorithm, through the session entry point and the OAuth
 * entry points, and what the verifier counts when it turns a token down.
 */
public class TokenVerificationPerAlgorithmTest {

    // none of these is an identifier the core signs with
    private static final String[] UNSUPPORTED_HEADER_ALGS = {"none", "HS256", "EdDSA", "EDDSA", "ED25519",
            "FALCON512", "FN-DSA-512", "Falcon-R3"};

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

    @Test
    public void testTokensOfEachAlgorithmVerifyThroughBothEntryPoints() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        SigningKeys signingKeys = SigningKeys.getInstance(main);
        JsonObject payload = sessionPayload(newSessionAccessToken(main));

        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            // the app's settings name RS256 only: the keys of the other algorithms are created here, on demand
            SigningKeys.KeyInfo dynamicKey = signingKeys.getLatestIssuedDynamicKey(algorithm);
            assertEquals(algorithm, dynamicKey.getSigningAlgorithm());
            assertVerifies(app, main, sign(dynamicKey.getKeyPair(), dynamicKey.id, payload), algorithm, payload);

            JWTSigningKeyInfo staticKey = signingKeys.getStaticKeyForAlgorithm(algorithm);
            SigningKeyPair staticKeyPair = signingKeys.getCachedStaticKeyPair(staticKey.keyId);
            assertNotNull(staticKeyPair);
            assertEquals(algorithm, staticKeyPair.getAlgorithm());
            assertVerifies(app, main, sign(staticKeyPair, staticKey.keyId, payload), algorithm, payload);
        }

        assertEquals(0, TokenVerifier.getRejectionCount(main, app));
        assertEquals(0, TokenVerifier.getDisagreementCount(main, app));
        assertEquals(0, verificationRetries(main));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testAlgMismatchIsRejectedAndCounted() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        SigningKeys signingKeys = SigningKeys.getInstance(main);
        JsonObject payload = sessionPayload(newSessionAccessToken(main));
        SigningKeys.KeyInfo rsaKey = signingKeys.getLatestIssuedDynamicKey();
        SigningKeys.KeyInfo es256Key = signingKeys.getLatestIssuedDynamicKey(SigningAlgorithm.ES256);
        SigningKeys.KeyInfo ed25519Key = signingKeys.getLatestIssuedDynamicKey(SigningAlgorithm.ED25519);
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        // a valid ES256 signature by a key of the app, under the kid of the app's Ed25519 key
        String es256UnderEd25519Kid = sign(es256Key.getKeyPair(), ed25519Key.id, payload);
        assertEquals("ES256", JWT.preParseJWTInfo(es256UnderEd25519Kid).alg);
        assertSessionEntryPointRejects(app, main, es256UnderEd25519Kid);
        assertEquals(1, TokenVerifier.getRejectionCount(main, app));
        assertEquals(EnumSet.of(EntryPoint.SESSION_VERIFY), TokenVerifier.getRejectionEntryPoints(main, app));

        // an RS256 header under the kid of a key that is not an RSA key
        String rs256UnderEs256Kid = sign(SigningAlgorithm.RS256.generateKeyPair(), es256Key.id, payload);
        assertEquals("RS256", JWT.preParseJWTInfo(rs256UnderEs256Kid).alg);
        assertOAuthEntryPointRejects(app, main, rs256UnderEs256Kid);
        assertEquals(2, TokenVerifier.getRejectionCount(main, app));
        assertEquals(EnumSet.of(EntryPoint.SESSION_VERIFY, EntryPoint.OTHER),
                TokenVerifier.getRejectionEntryPoints(main, app));

        // a valid Ed25519 signature by a key of the app, under the kid of the app's RSA key
        String ed25519UnderRsaKid = sign(ed25519Key.getKeyPair(), rsaKey.id, payload);
        assertSessionEntryPointRejects(app, main, ed25519UnderRsaKid);
        assertOAuthEntryPointRejects(app, main, ed25519UnderRsaKid);
        assertEquals(4, TokenVerifier.getRejectionCount(main, app));

        // the same keys under their own kids verify, and are not counted
        assertVerifies(app, main, sign(es256Key.getKeyPair(), es256Key.id, payload), SigningAlgorithm.ES256, payload);
        assertVerifies(app, main, sign(ed25519Key.getKeyPair(), ed25519Key.id, payload), SigningAlgorithm.ED25519,
                payload);
        assertEquals(4, TokenVerifier.getRejectionCount(main, app));

        // none of these is a validly signed RS256 token, and a rejection by the verifier is not retried
        assertEquals(0, TokenVerifier.getDisagreementCount(main, app));
        assertEquals(0, verificationRetries(main));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testForgedRS256TokensAreCountedWithTheirEntryPointsAndAreNoDisagreement() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();
        Storage storage = StorageLayer.getStorage(main);

        SigningKeys signingKeys = SigningKeys.getInstance(main);
        SigningKeys.KeyInfo rsaKey = signingKeys.getLatestIssuedDynamicKey();
        SigningKeys.KeyInfo es256Key = signingKeys.getLatestIssuedDynamicKey(SigningAlgorithm.ES256);
        SigningKeyPair forgersKey = SigningAlgorithm.RS256.generateKeyPair();

        String[] forgedTokens = {
                // the kid of the app's RSA key, signed with another RSA key
                sign(forgersKey, rsaKey.id, oauthAccessTokenPayload()),
                // the kid of a key that is not an RSA key
                sign(forgersKey, es256Key.id, oauthAccessTokenPayload())
        };

        long rejections = 0;
        for (String forged : forgedTokens) {
            assertEquals("RS256", JWT.preParseJWTInfo(forged).alg);

            // revocation ignores an invalid token
            OAuth.revokeAccessToken(main, app, storage, forged);
            assertEquals(++rejections, TokenVerifier.getRejectionCount(main, app));

            try {
                OAuth.verifyIdTokenAndGetPayload(main, app, storage, forged);
                fail();
            } catch (OAuthAPIException e) {
                assertEquals("invalid_request", e.error);
                assertEquals(400, e.statusCode);
            }
            assertEquals(++rejections, TokenVerifier.getRejectionCount(main, app));

            JsonObject introspection = OAuth.introspectAccessToken(main, app, storage, forged);
            assertFalse(introspection.get("active").getAsBoolean());
            assertEquals(++rejections, TokenVerifier.getRejectionCount(main, app));
        }

        assertEquals(6, TokenVerifier.getRejectionCount(main, app));
        assertEquals(EnumSet.of(EntryPoint.REVOCATION, EntryPoint.LOGOUT, EntryPoint.INTROSPECTION),
                TokenVerifier.getRejectionEntryPoints(main, app));
        // the check used before turns these tokens down too
        assertEquals(0, TokenVerifier.getDisagreementCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testForcedRejectionOfAValidRS256TokenIsADisagreement() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        String accessToken = newSessionAccessToken(main).token;
        assertEquals("RS256", JWT.preParseJWTInfo(accessToken).alg);
        assertNotNull(AccessToken.getInfoFromAccessToken(app, main, accessToken, false));
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));
        assertEquals(0, TokenVerifier.getDisagreementCount(main, app));

        TokenVerifier.setForcedRejection(jwt -> true);
        try {
            assertSessionEntryPointRejects(app, main, accessToken);
        } finally {
            TokenVerifier.setForcedRejection(null);
        }

        // the token is validly signed, so the check used before accepts it
        assertEquals(1, TokenVerifier.getDisagreementCount(main, app));
        assertEquals(1, TokenVerifier.getRejectionCount(main, app));
        assertEquals(EnumSet.of(EntryPoint.SESSION_VERIFY), TokenVerifier.getRejectionEntryPoints(main, app));

        // without the hook the token verifies again
        assertNotNull(AccessToken.getInfoFromAccessToken(app, main, accessToken, false));
        assertEquals(1, TokenVerifier.getDisagreementCount(main, app));
        assertEquals(1, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testUnknownKidOnTheSessionEntryPointRefreshesTheKeysOnce() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        JsonObject payload = sessionPayload(newSessionAccessToken(main));
        String unknownKid = "d-" + (System.currentTimeMillis() + 60 * 1000);
        String token = sign(SigningAlgorithm.RS256.generateKeyPair(), unknownKid, payload);
        assertEquals(AccessToken.VERSION.V5, JWT.preParseJWTInfo(token).version);

        assertEquals(0, verificationRetries(main));
        int keyLoadsBefore = keyLoads(main);

        assertSessionEntryPointRejects(app, main, token);

        // one blocking refresh, one more look for the kid, and then the token is turned down
        assertEquals(1, verificationRetries(main));
        // the refresh reloaded each of the two caches once
        assertEquals(keyLoadsBefore + 2, keyLoads(main));
        // no key was found, so the verifier never saw the token
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testUnsupportedHeaderAlgsAreRejected() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        JsonObject payload = sessionPayload(newSessionAccessToken(main));
        // the kid of a key the app has, so that only the header's alg stands in the way
        String kid = SigningKeys.getInstance(main).getLatestIssuedDynamicKey().id;
        byte[] signature = new byte[256];
        new SecureRandom().nextBytes(signature);

        for (String alg : UNSUPPORTED_HEADER_ALGS) {
            JsonObject header = new JsonObject();
            header.addProperty("alg", alg);
            header.addProperty("typ", "JWT");
            header.addProperty("kid", kid);
            header.addProperty("version", "5");
            String token = base64Url(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
                    + base64Url(payload.toString().getBytes(StandardCharsets.UTF_8)) + "." + base64Url(signature);

            try {
                JWT.preParseJWTInfo(token);
                fail(alg);
            } catch (JWT.JWTException e) {
                assertEquals(alg, "JWT header mismatch - alg", e.getMessage());
            }

            try {
                AccessToken.getInfoFromAccessToken(app, main, token, false);
                fail(alg);
            } catch (TryRefreshTokenException e) {
                // expected
            }

            try {
                OAuthToken.getPayloadFromJWTToken(app, main, token);
                fail(alg);
            } catch (TryRefreshTokenException e) {
                // expected
            }
        }

        // these tokens are refused before any key is looked up
        assertEquals(0, verificationRetries(main));
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testLegacyV1AndV2TokensStillVerifyOnAnAppWithES256Keys() throws Exception {
        Utils.setValueInConfig("access_token_signing_algorithm", "ES256");
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        // legacy tokens name no key, so every key of the app is a candidate: there are ES256 keys among them
        SigningKeys signingKeys = SigningKeys.getInstance(main);
        assertTrue(signingKeys.getDynamicKeys().stream()
                .anyMatch(key -> key.getSigningAlgorithm() == SigningAlgorithm.ES256));
        assertTrue(signingKeys.getStaticKeys().stream()
                .anyMatch(key -> SigningAlgorithm.ES256.getName().equals(key.algorithm)));

        JsonObject userData = new JsonObject();
        userData.addProperty("key", "value");

        TokenInfo v1Token = AccessToken.createNewAccessTokenV1(main, "sessionHandleV1", "userId",
                "refreshTokenHash1", "parentRefreshTokenHash1", userData, "antiCsrfToken");
        AccessTokenInfo v1Info = AccessToken.getInfoFromAccessToken(app, main, v1Token.token, true);
        assertEquals(AccessToken.VERSION.V1, v1Info.version);
        assertEquals("sessionHandleV1", v1Info.sessionHandle);
        assertEquals("userId", v1Info.recipeUserId);
        assertEquals("value", v1Info.userData.get("key").getAsString());

        long expiryTime = System.currentTimeMillis() + 60 * 1000;
        TokenInfo v2Token = AccessToken.createNewAccessToken(main, "sessionHandleV2", "userId", "refreshTokenHash1",
                "parentRefreshTokenHash1", userData, "antiCsrfToken", expiryTime, AccessToken.VERSION.V2, false);
        AccessTokenInfo v2Info = AccessToken.getInfoFromAccessToken(app, main, v2Token.token, true);
        assertEquals(AccessToken.VERSION.V2, v2Info.version);
        assertEquals("sessionHandleV2", v2Info.sessionHandle);
        assertEquals("userId", v2Info.recipeUserId);
        assertEquals(expiryTime, v2Info.expiryTime);

        // a V2 token signed with the static RSA key: the dynamic RSA key fails first, and that is not an error
        TokenInfo v2StaticToken = AccessToken.createNewAccessToken(main, "sessionHandleV2Static", "userId",
                "refreshTokenHash1", "parentRefreshTokenHash1", userData, "antiCsrfToken", expiryTime,
                AccessToken.VERSION.V2, true);
        AccessTokenInfo v2StaticInfo = AccessToken.getInfoFromAccessToken(app, main, v2StaticToken.token, true);
        assertEquals(AccessToken.VERSION.V2, v2StaticInfo.version);
        assertEquals("sessionHandleV2Static", v2StaticInfo.sessionHandle);

        assertEquals(0, verificationRetries(main));
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testCacheOnlyVerificationNeverLoadsKeys() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        // with this interval any kid miss that may reload does reload
        SigningKeys.setThrottledReloadIntervalMS(1L);
        try {
            // warm the instance, as a caller does before it opens its transaction
            SigningKeys signingKeys = SigningKeys.getInstance(app, main);
            signingKeys.getAllKeys();
            Map<SigningAlgorithm, SigningKeys.KeyInfo> dynamicKeys = new HashMap<>();
            Map<SigningAlgorithm, JWTSigningKeyInfo> staticKeys = new HashMap<>();
            for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
                dynamicKeys.put(algorithm, signingKeys.getLatestIssuedDynamicKey(algorithm));
                staticKeys.put(algorithm, signingKeys.getStaticKeyForAlgorithm(algorithm));
            }

            Thread.sleep(50);
            int keyLoadsBefore = keyLoads(main);

            JsonObject payload = oauthAccessTokenPayload();
            String unknownKid = "d-" + (System.currentTimeMillis() + 60 * 1000);
            try {
                OAuthToken.getPayloadFromJWTToken(app, main,
                        sign(SigningAlgorithm.ES256.generateKeyPair(), unknownKid, payload), signingKeys);
                fail();
            } catch (TryRefreshTokenException e) {
                // expected
            }
            assertEquals(keyLoadsBefore, keyLoads(main));

            for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
                SigningKeys.KeyInfo dynamicKey = dynamicKeys.get(algorithm);
                String token = sign(dynamicKey.getKeyPair(), dynamicKey.id, payload);
                assertEquals(algorithm.getJwsAlg(), JWT.preParseJWTInfo(token).alg);
                assertEquals(payload.get("jti").getAsString(),
                        OAuthToken.getPayloadFromJWTToken(app, main, token, signingKeys).get("jti").getAsString());

                JWTSigningKeyInfo staticKey = staticKeys.get(algorithm);
                token = sign(signingKeys.getCachedStaticKeyPair(staticKey.keyId), staticKey.keyId, payload);
                assertEquals(algorithm.getJwsAlg(), JWT.preParseJWTInfo(token).alg);
                assertEquals(payload.get("jti").getAsString(),
                        OAuthToken.getPayloadFromJWTToken(app, main, token, signingKeys).get("jti").getAsString());
            }
            assertEquals(keyLoadsBefore, keyLoads(main));
            assertEquals(0, TokenVerifier.getRejectionCount(main, app));
        } finally {
            SigningKeys.setThrottledReloadIntervalMS(null);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testVerifyingAFalconTokenRunsNoFalconSignature() throws Exception {
        Utils.setValueInConfig("oauth_token_signing_algorithm", "Falcon-R3");
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        AppIdentifier app = process.getAppForTesting().toAppIdentifier();

        SigningKeys signingKeys = SigningKeys.getInstance(app, main);
        JsonObject payload = sessionPayload(newSessionAccessToken(main));

        // the setting makes Falcon-R3 a required algorithm: the app has these keys already
        assertTrue(signingKeys.getDynamicKeys().stream()
                .anyMatch(key -> key.getSigningAlgorithm() == SigningAlgorithm.FALCON_R3));
        SigningKeys.KeyInfo dynamicKey = signingKeys.getLatestIssuedDynamicKey(SigningAlgorithm.FALCON_R3);
        JWTSigningKeyInfo staticKey = signingKeys.getStaticKeyForAlgorithm(SigningAlgorithm.FALCON_R3);

        // signing is what costs a Falcon signature
        long signaturesBeforeSigning = SigningOperationCounters.getFalconSignatureCount();
        String dynamicKeyToken = sign(dynamicKey.getKeyPair(), dynamicKey.id, payload);
        String staticKeyToken = sign(signingKeys.getCachedStaticKeyPair(staticKey.keyId), staticKey.keyId, payload);
        assertEquals(signaturesBeforeSigning + 2, SigningOperationCounters.getFalconSignatureCount());

        long signaturesBefore = SigningOperationCounters.getFalconSignatureCount();
        for (String token : new String[]{dynamicKeyToken, staticKeyToken}) {
            assertVerifies(app, main, token, SigningAlgorithm.FALCON_R3, payload);
            assertEquals(payload.get("sub").getAsString(),
                    OAuthToken.getPayloadFromJWTToken(app, main, token, signingKeys).get("sub").getAsString());
        }
        assertEquals(signaturesBefore, SigningOperationCounters.getFalconSignatureCount());
        assertEquals(0, TokenVerifier.getRejectionCount(main, app));

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    private static TokenInfo newSessionAccessToken(Main main) throws Exception {
        SessionInformationHolder session = Session.createNewSession(main, "userId", new JsonObject(),
                new JsonObject());
        assertNotNull(session.accessToken);
        return session.accessToken;
    }

    // The payload of a real session access token: what the session entry point needs after the signature check
    private static JsonObject sessionPayload(TokenInfo accessToken) throws Exception {
        JWT.JWTInfo jwtInfo = JWT.getPayloadWithoutVerifying(accessToken.token);
        assertEquals(AccessToken.VERSION.V5, jwtInfo.version);
        return jwtInfo.payload;
    }

    private static JsonObject oauthAccessTokenPayload() {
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

    // A token with the header the core writes: the header's alg is that of the signer's key, whatever key the kid
    // names
    private static String sign(SigningKeyPair signer, String kid, JsonObject payload) {
        Map<String, Object> header = new HashMap<>();
        header.put("typ", "JWT");
        header.put("version", "5");
        return com.auth0.jwt.JWT.create().withHeader(header).withKeyId(kid).withPayload(payload.toString())
                .sign(signer.getAlgorithm().getJwtAlgorithm(signer.getPrivateKey()));
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static void assertVerifies(AppIdentifier app, Main main, String token, SigningAlgorithm algorithm,
                                       JsonObject payload) throws Exception {
        assertEquals(algorithm.getJwsAlg(), JWT.preParseJWTInfo(token).alg);

        AccessTokenInfo info = AccessToken.getInfoFromAccessToken(app, main, token, false);
        assertEquals(payload.get("sessionHandle").getAsString(), info.sessionHandle);
        assertEquals(payload.get("sub").getAsString(), info.primaryUserId);

        JsonObject verifiedPayload = OAuthToken.getPayloadFromJWTToken(app, main, token);
        assertEquals(payload.get("sessionHandle").getAsString(), verifiedPayload.get("sessionHandle").getAsString());
        assertEquals(payload.get("sub").getAsString(), verifiedPayload.get("sub").getAsString());
    }

    private static void assertSessionEntryPointRejects(AppIdentifier app, Main main, String token) throws Exception {
        try {
            AccessToken.getInfoFromAccessToken(app, main, token, false);
            fail();
        } catch (TryRefreshTokenException e) {
            // expected
        }
    }

    private static void assertOAuthEntryPointRejects(AppIdentifier app, Main main, String token) throws Exception {
        try {
            OAuthToken.getPayloadFromJWTToken(app, main, token);
            fail();
        } catch (TryRefreshTokenException e) {
            // expected
        }
    }

    // One per cache loaded from storage
    private static int keyLoads(Main main) {
        return ProcessState.getInstance(main).getEventsByName(PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS)
                .size();
    }

    private static int verificationRetries(Main main) {
        return ProcessState.getInstance(main)
                .getEventsByName(PROCESS_STATE.RETRYING_ACCESS_TOKEN_JWT_VERIFICATION).size();
    }
}
