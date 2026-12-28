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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.supertokens.ResourceDistributor;
import io.supertokens.authRecipe.AuthRecipe;
import io.supertokens.emailpassword.EmailPassword;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.session.SessionInfo;
import io.supertokens.session.Session;
import io.supertokens.session.accessToken.AccessToken.AccessTokenInfo;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.readOnlyMode.ReadOnlyModeTestBase.Response;
import io.supertokens.utils.Utils;
import io.supertokens.useridmapping.UserIdMapping;
import io.supertokens.utils.SemVer;
import org.junit.Test;

import java.util.Objects;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Session refresh on a core in read-only mode. Every test runs a read-write core first: it sets the database up and
 * creates the sessions. The read-only core then connects to that database like any other, and only its own
 * connections keep it from writing (see ReadOnlyModeStartupTest).
 */
public class ReadOnlyModeRefreshTest extends ReadOnlyModeTestBase {

    private static final long CAP_MILLIS = 2000L;
    // Before 2.21: the access token is not the JWT of today, and has no key id.
    private static final SemVer CDI_OF_THE_OLDEST_ACCESS_TOKENS = SemVer.v2_14;
    // Before 5.6: a refresh hands out a child of the current refresh token (the Go SDK speaks 3.1).
    private static final SemVer CDI_OF_AN_OLDER_VERSION = SemVer.v3_1;

    @Test
    public void refreshMintsAMarkedShortLivedAccessTokenAndWritesNothing() throws Exception {
        io.supertokens.test.Utils.setValueInConfig("access_token_validity", "10");
        io.supertokens.test.Utils.setValueInConfig("read_only_mode_access_token_validity_seconds", "2");
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-a", false);
        String refreshToken = refreshTokenOf(session);
        String handle = handleOf(session);
        SessionInfo rowBefore = sessionRow(readWrite.getProcess(), handle);
        long activityRowsBefore = queryNumber(readWrite.getProcess(), "SELECT COUNT(*) FROM activity_log");
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        var readOnlyMain = readOnly.getProcess();

        JsonObject refreshed = assertOk(refresh(readOnlyMain, refreshToken, null, false)).json();

        assertEquals("OK", refreshed.get("status").getAsString());
        // The refresh token is returned unchanged...
        assertEquals(refreshToken, refreshTokenOf(refreshed));
        assertEquals(rowBefore.expiry, refreshed.getAsJsonObject("refreshToken").get("expiry").getAsLong());
        // ...and only an access token is minted: short-lived, with the session's claims, and marked as minted by a
        // core in read-only mode.
        JsonObject accessToken = refreshed.getAsJsonObject("accessToken");
        long validity = accessToken.get("expiry").getAsLong() - accessToken.get("createdTime").getAsLong();
        assertTrue("validity " + validity, validity > 0 && validity <= CAP_MILLIS);
        String accessTokenString = accessToken.get("token").getAsString();
        JsonObject payload = jwtPayload(accessTokenString);
        assertEquals("customValue", payload.get("customClaim").getAsString());
        assertEquals("user-a", payload.get("sub").getAsString());
        assertEquals("{\"v\":1}", payload.get(AccessTokenInfo.DEGRADED_CLAIM).toString());
        // The key of read-only mode, under the prefix an SDK looks for in the key id of an access token that was
        // signed with a dynamic key: with any other prefix it asks for a refresh instead of verifying the token.
        String kid = jwtHeader(accessTokenString).get("kid").getAsString();
        assertTrue(kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        assertTrue(kid.startsWith("d-"));
        assertEquals(handle, handleOf(refreshed));
        assertEquals("user-a", refreshed.getAsJsonObject("session").get("userId").getAsString());

        // The same refresh token again: accepted again, because nothing was rotated.
        assertEquals("OK",
                assertOk(refresh(readOnlyMain, refreshToken, null, false)).json().get("status").getAsString());

        // Nothing was written: the token chain is as it was, and no activity was recorded.
        assertSameChainState(rowBefore, sessionRow(readOnlyMain, handle));
        assertEquals(activityRowsBefore, queryNumber(readOnlyMain, "SELECT COUNT(*) FROM activity_log"));
        stop(readOnly);

        // Back on a read-write core, the token minted in read-only mode verifies, and the refresh rotates.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        var readWriteAgain = backToReadWrite.getProcess();
        JsonObject verified = assertOk(verify(readWriteAgain, accessTokenString, null, false, true)).json();
        assertEquals("OK", verified.get("status").getAsString());
        // The mark is the core's own claim and not part of the session payload: the read-write core does not take
        // the payload for changed, so it asks for no refresh on that account.
        assertFalse(verified.get("payloadUpdateAvailable").getAsBoolean());
        JsonObject rotated = assertOk(refresh(readWriteAgain, refreshToken, null, false)).json();
        assertEquals("OK", rotated.get("status").getAsString());
        assertNotEquals(refreshToken, refreshTokenOf(rotated));
        assertFalse(jwtPayload(accessTokenOf(rotated)).has(AccessTokenInfo.DEGRADED_CLAIM));
        stop(backToReadWrite);
    }

    @Test
    public void theValidityACallerAsksForIsKeptWhenItIsShorterThanTheCap() throws Exception {
        io.supertokens.test.Utils.setValueInConfig("read_only_mode_access_token_validity_seconds", "30");
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-validity", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();

        JsonObject request = refreshBody(refreshTokenOf(session), null, false, true);
        request.addProperty("accessTokenValidity", 5000);
        JsonObject accessToken = assertOk(
                post(readOnly.getProcess(), "/recipe/session/refresh", request, CDI)).json()
                .getAsJsonObject("accessToken");

        // Exactly that, with no jitter: the token lives as long as the cap lets it.
        assertEquals(5000L, accessToken.get("expiry").getAsLong() - accessToken.get("createdTime").getAsLong());
        stop(readOnly);
    }

    @Test
    public void aRefreshTokenThatIsNotTheCurrentOneIsAskedToRetryAndNothingIsRevoked() throws Exception {
        TestingProcess readWrite = startProcess();
        var readWriteMain = readWrite.getProcess();

        // A refresh on the read-write core rotates the token, so the first one is now the previous one.
        JsonObject session = createSession(readWriteMain, "user-b", false);
        String superseded = refreshTokenOf(session);
        String handle = handleOf(session);
        String current = refreshTokenOf(assertOk(refresh(readWriteMain, superseded, null, false)).json());

        JsonObject revoked = createSession(readWriteMain, "user-c", false);
        JsonObject remove = new JsonObject();
        JsonArray handles = new JsonArray();
        handles.add(handleOf(revoked));
        remove.add("sessionHandles", handles);
        assertOk(post(readWriteMain, "/recipe/session/remove", remove, CDI));

        JsonObject expired = createSession(readWriteMain, "user-d", false);
        executeSql(readWriteMain,
                "UPDATE session_info SET expires_at = 1 WHERE session_handle = '" + handleOf(expired) + "'");

        SessionInfo rowBefore = sessionRow(readWriteMain, handle);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnlyCore = startProcess();
        var readOnly = readOnlyCore.getProcess();

        // Each of these depends on the session row, which can be a replica that lags behind: retry, not rejected.
        assertRetryLater(refresh(readOnly, superseded, null, false));
        assertRetryLater(refresh(readOnly, refreshTokenOf(revoked), null, false));
        assertRetryLater(refresh(readOnly, refreshTokenOf(expired), null, false));

        // The previous token was not taken as theft: the session is untouched, and its current token works.
        assertSameChainState(rowBefore, sessionRow(readOnly, handle));
        assertEquals("OK", assertOk(refresh(readOnly, current, null, false)).json().get("status").getAsString());
        stop(readOnlyCore);
    }

    @Test
    public void aRefreshTokenThatCannotBeReadIsAskedToRetryWhileTheHostMayBeADomainTheCoreDoesNotKnow()
            throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-e", false);
        SessionInfo rowBefore = sessionRow(readWrite.getProcess(), handleOf(session));
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();

        // This core is sent requests for "localhost", which is not stored as a connection URI domain: the base
        // domain is every host but those. So the host can be a domain a read-write core created a moment ago and
        // this core has not read of yet, and a token that does not open with the base domain's key can be a good one
        // that was read with the wrong key. The caller is asked to retry then, and to come back once the core has
        // read its apps and tenants again: rejecting the token could sign a user out. (That a token is rejected
        // under a domain the core knows is ReadOnlyModeTenantsTest's to show.)
        Response response = refresh(readOnly.getProcess(), tampered(refreshTokenOf(session)), null, false);
        assertEquals(DOMAIN_UNKNOWN_MESSAGE, response.body);
        assertEquals(response.body, 503, response.status);
        assertEquals("5", response.retryAfter);

        // The session was not touched by it.
        assertSameChainState(rowBefore, sessionRow(readOnly.getProcess(), handleOf(session)));
        stop(readOnly);
    }

    @Test
    public void aRefreshTokenThatCannotBeReadBecauseTheDatabaseCannotBeReadIsAskedToRetry() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-unreadable", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();

        // The core cannot read what it needs: as when the database is a replica that is briefly away. (Here the
        // table it reads the session from is taken away from under it.) The caller gets a retry, with none of the
        // database's words about it, where another core answers such a failure with a 500.
        runSqlOnTheTestDatabase("ALTER TABLE session_info RENAME TO session_info_taken_away");
        Response refresh;
        try {
            refresh = refresh(readOnly.getProcess(), refreshTokenOf(session), null, false);
        } finally {
            runSqlOnTheTestDatabase("ALTER TABLE session_info_taken_away RENAME TO session_info");
        }

        assertEquals(refresh.body, 503, refresh.status);
        assertEquals("1", refresh.retryAfter);
        assertEquals(DATABASE_UNREADABLE_MESSAGE, refresh.body);
        stop(readOnly);
    }

    @Test
    public void theAntiCsrfCheckIsNotRelaxed() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-f", true);
        String refreshToken = refreshTokenOf(session);
        String antiCsrfToken = antiCsrfTokenOf(session);
        assertNotNull(antiCsrfToken);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnlyCore = startProcess();
        var readOnly = readOnlyCore.getProcess();

        assertEquals("UNAUTHORISED",
                assertOk(refresh(readOnly, refreshToken, "notTheToken", true)).json().get("status").getAsString());
        JsonObject refreshed = assertOk(refresh(readOnly, refreshToken, antiCsrfToken, true)).json();
        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals(antiCsrfToken, antiCsrfTokenOf(refreshed));
        String accessToken = accessTokenOf(refreshed);
        stop(readOnlyCore);

        // The access token carries that same anti-CSRF token: on a read-write core, which serves the verify API,
        // a verify passes with it and fails without it.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        assertEquals("OK", assertOk(verify(backToReadWrite.getProcess(), accessToken, antiCsrfToken, true)).json()
                .get("status").getAsString());
        assertNotEquals("OK", assertOk(verify(backToReadWrite.getProcess(), accessToken, null, true)).json()
                .get("status").getAsString());
        stop(backToReadWrite);
    }

    @Test
    public void aRefreshTokenWithoutAnAntiCsrfTokenGetsOneForTheAccessToken() throws Exception {
        // The session was created with anti-CSRF off, so its refresh token carries no anti-CSRF token; the client
        // now asks with it on.
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-g", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnlyCore = startProcess();

        JsonObject refreshed = assertOk(refresh(readOnlyCore.getProcess(), refreshTokenOf(session), null, true)).json();
        assertEquals("OK", refreshed.get("status").getAsString());
        String antiCsrfToken = antiCsrfTokenOf(refreshed);
        assertNotNull(antiCsrfToken);
        String accessToken = accessTokenOf(refreshed);
        stop(readOnlyCore);

        // The access token carries it, and the refresh token stays the one it was (nothing is written to embed one
        // in a new token): a read-write core verifies the access token with that anti-CSRF token and not without.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        assertEquals("OK", assertOk(verify(backToReadWrite.getProcess(), accessToken, antiCsrfToken, true)).json()
                .get("status").getAsString());
        assertNotEquals("OK", assertOk(verify(backToReadWrite.getProcess(), accessToken, null, true)).json()
                .get("status").getAsString());
        stop(backToReadWrite);
    }

    @Test
    public void aSessionWithAStaticSigningKeyIsRefreshedAsWell() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSessionWithStaticKey(readWrite.getProcess(), "user-h");
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnlyCore = startProcess();

        JsonObject refreshed = assertOk(refreshWithStaticKey(readOnlyCore.getProcess(), refreshTokenOf(session)))
                .json();
        String accessToken = accessTokenOf(refreshed);
        assertEquals("OK", refreshed.get("status").getAsString());
        // Signed with the static key, as an SDK requires of such a session: only the claim marks the token.
        assertTrue(jwtHeader(accessToken).get("kid").getAsString().startsWith("s-"));
        assertTrue(jwtPayload(accessToken).has(AccessTokenInfo.DEGRADED_CLAIM));
        stop(readOnlyCore);
    }

    @Test
    public void aRefreshTokenHandedOutByAnOlderVersionIsServedAsWell() throws Exception {
        // With CDI 5.5 and earlier (the Go SDK speaks 3.1) a refresh hands out a child of the session's current
        // refresh token and promotes it in the database only when it is used the next time. So the token a client
        // holds is a child, also on a replica that is fully up to date.
        TestingProcess readWrite = startProcess();
        var readWriteMain = readWrite.getProcess();
        JsonObject session = assertOk(post(readWriteMain, "/recipe/session", createSessionBody("user-old", false),
                CDI_OF_AN_OLDER_VERSION)).json();
        String current = refreshTokenOf(session);
        String child = refreshTokenOf(assertOk(post(readWriteMain, "/recipe/session/refresh",
                refreshBody(current, null, false, true), CDI_OF_AN_OLDER_VERSION)).json());
        String handle = handleOf(session);
        assertNotEquals(current, child);
        assertEquals(Utils.hashSHA256(Utils.hashSHA256(current)), sessionRow(readWriteMain, handle).refreshTokenHash2);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject refreshed = assertOk(post(readOnly.getProcess(), "/recipe/session/refresh",
                refreshBody(child, null, false, true), CDI_OF_AN_OLDER_VERSION)).json();

        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals(child, refreshTokenOf(refreshed));
        String accessToken = accessTokenOf(refreshed);
        assertTrue(jwtPayload(accessToken).has(AccessTokenInfo.DEGRADED_CLAIM));
        assertTrue(jwtHeader(accessToken).get("kid").getAsString().startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        // The access token says of the child what makes it verifiable where the database still has its parent as
        // the current token: itself, and the parent that the token names.
        assertEquals(Utils.hashSHA256(child), jwtPayload(accessToken).get("refreshTokenHash1").getAsString());
        assertEquals(Utils.hashSHA256(current),
                jwtPayload(accessToken).get("parentRefreshTokenHash1").getAsString());
        assertVerifiesWithTheJwksAlone(readOnly.getProcess(), ResourceDistributor.getAppForTesting(), "localhost",
                accessToken);
        stop(readOnly);

        // Back on a read-write core: the token verifies, and the refresh with that child is a refresh like any
        // other, not theft.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        var readWriteAgain = backToReadWrite.getProcess();
        // Keep the modern verifier covered too: it checks lineage without promoting the child.
        assertEquals("OK", assertOk(verify(readWriteAgain, accessToken, null, false, true)).json()
                .get("status").getAsString());
        JsonObject verified = assertOk(verify(readWriteAgain, accessToken, null, false, true,
                CDI_OF_AN_OLDER_VERSION)).json();
        assertEquals("OK", verified.get("status").getAsString());
        JsonObject promoted = jwtPayload(accessTokenOf(verified));
        assertTrue(promoted.get("parentRefreshTokenHash1").isJsonNull());
        assertEquals(jwtPayload(accessToken).get("exp"), promoted.get("exp"));
        assertEquals(jwtPayload(accessToken).get(AccessTokenInfo.DEGRADED_CLAIM),
                promoted.get(AccessTokenInfo.DEGRADED_CLAIM));
        JsonObject rotated = assertOk(post(readWriteAgain, "/recipe/session/refresh",
                refreshBody(child, null, false, true), CDI_OF_AN_OLDER_VERSION)).json();
        assertEquals("OK", rotated.get("status").getAsString());
        assertFalse(jwtPayload(accessTokenOf(rotated)).has(AccessTokenInfo.DEGRADED_CLAIM));
        stop(backToReadWrite);
    }

    @Test
    public void anAccessTokenMintedInReadOnlyModeVerifiesTheWayAnSdkVerifies() throws Exception {
        // As supertokens-golang does (getSessionHelper): a token that was signed with a dynamic key has to carry a
        // key id that starts with "d-", and one of a session that uses the static key has to carry any other; the
        // signature is checked against the JWKS; else the SDK asks for a refresh instead of accepting the token.
        TestingProcess readWrite = startProcess();
        JsonObject withDynamicKey = createSession(readWrite.getProcess(), "user-sdk-dynamic", false);
        JsonObject withStaticKey = createSessionWithStaticKey(readWrite.getProcess(), "user-sdk-static");
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        var readOnlyMain = readOnly.getProcess();

        String dynamicToken = accessTokenOf(
                assertOk(refresh(readOnlyMain, refreshTokenOf(withDynamicKey), null, false)).json());
        String dynamicKid = jwtHeader(dynamicToken).get("kid").getAsString();
        assertTrue(dynamicKid, dynamicKid.startsWith("d-"));
        assertTrue(dynamicKid, dynamicKid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        assertVerifiesWithTheJwksAlone(readOnlyMain, ResourceDistributor.getAppForTesting(), "localhost",
                dynamicToken);

        String staticToken = accessTokenOf(
                assertOk(refreshWithStaticKey(readOnlyMain, refreshTokenOf(withStaticKey))).json());
        String staticKid = jwtHeader(staticToken).get("kid").getAsString();
        assertFalse(staticKid, staticKid.startsWith("d-"));
        assertVerifiesWithTheJwksAlone(readOnlyMain, ResourceDistributor.getAppForTesting(), "localhost",
                staticToken);
        stop(readOnly);
    }

    @Test
    public void anAccessTokenNeverOutlivesItsSession() throws Exception {
        // The session is not extended in read-only mode, as a refresh on a read-write core extends it. So its
        // access tokens end with it, and do not stay valid after the session has ended.
        // The session lasts a minute, which is shorter than the cap.
        io.supertokens.test.Utils.setValueInConfig("refresh_token_validity", "1");
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-short-session", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject accessToken = assertOk(refresh(readOnly.getProcess(), refreshTokenOf(session), null, false))
                .json().getAsJsonObject("accessToken");

        // The response gives whole seconds (as the token's own exp does): the token ends no later than the session.
        long validity = accessToken.get("expiry").getAsLong() - accessToken.get("createdTime").getAsLong();
        long sessionEndsAt = sessionRow(readOnly.getProcess(), handleOf(session)).expiry;
        assertTrue("validity " + validity, validity > 0 && validity <= 60_000);
        assertTrue("token ends at " + accessToken.get("expiry").getAsLong() + ", session at " + sessionEndsAt,
                accessToken.get("expiry").getAsLong() <= sessionEndsAt);
        stop(readOnly);
    }

    @Test
    public void theOldestAccessTokenFormatIsServedAsWell() throws Exception {
        TestingProcess readWrite = startProcess();
        var readWriteMain = readWrite.getProcess();
        JsonObject session = assertOk(post(readWriteMain, "/recipe/session", createSessionBody("user-i", false),
                CDI_OF_THE_OLDEST_ACCESS_TOKENS)).json();
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject request = new JsonObject();
        request.addProperty("refreshToken", refreshTokenOf(session));
        request.addProperty("enableAntiCsrf", false);

        JsonObject refreshed = assertOk(post(readOnly.getProcess(), "/recipe/session/refresh", request,
                CDI_OF_THE_OLDEST_ACCESS_TOKENS)).json();

        // Marked like the others. It has no key id, so it keeps the key it always had.
        assertEquals("OK", refreshed.get("status").getAsString());
        String accessToken = accessTokenOf(refreshed);
        assertEquals("{\"v\":1}", legacyPayload(accessToken).get(AccessTokenInfo.DEGRADED_CLAIM).toString());
        assertEquals("customValue",
                legacyPayload(accessToken).getAsJsonObject("userData").get("customClaim").getAsString());
        stop(readOnly);

        // On a read-write core it verifies as it is: the refresh token is still the session's current one, so the
        // access token says of it what one of a current refresh token says, and nothing is promoted or re-minted.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        JsonObject verifyRequest = new JsonObject();
        verifyRequest.addProperty("accessToken", accessToken);
        verifyRequest.addProperty("doAntiCsrfCheck", false);
        verifyRequest.addProperty("enableAntiCsrf", false);
        JsonObject verified = assertOk(post(backToReadWrite.getProcess(), "/recipe/session/verify", verifyRequest,
                CDI_OF_THE_OLDEST_ACCESS_TOKENS)).json();
        assertEquals("OK", verified.get("status").getAsString());
        assertFalse(verified.has("accessToken"));
        stop(backToReadWrite);
    }

    @Test
    public void aSessionOfALinkedLoginMethodCarriesThePrimaryUsersId() throws Exception {
        TestingProcess readWrite = startProcess();
        var readWriteMain = readWrite.getProcess();
        FeatureFlagTestContent.getInstance(readWriteMain).setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES,
                new EE_FEATURES[]{EE_FEATURES.ACCOUNT_LINKING, EE_FEATURES.MULTI_TENANCY});
        AuthRecipeUserInfo primary = EmailPassword.signUp(readWriteMain, "primary@example.com", "password");
        AuthRecipeUserInfo linked = EmailPassword.signUp(readWriteMain, "linked@example.com", "password");
        UserIdMapping.createUserIdMapping(readWriteMain, primary.getSupertokensUserId(), "ext-primary", null, false);
        UserIdMapping.createUserIdMapping(readWriteMain, linked.getSupertokensUserId(), "ext-linked", null, false);
        AuthRecipe.createPrimaryUser(readWriteMain, primary.getSupertokensUserId());
        AuthRecipe.linkAccounts(readWriteMain, linked.getSupertokensUserId(), primary.getSupertokensUserId());

        // The session belongs to the linked login method, whose user id is an external one.
        JsonObject session = createSession(readWriteMain, "ext-linked", false);
        assertEquals("ext-primary", session.getAsJsonObject("session").get("userId").getAsString());
        String handle = handleOf(session);

        // What a read-write core answers: the primary user's id, in its external form.
        JsonObject onReadWrite = assertOk(refresh(readWriteMain, refreshTokenOf(session), null, false)).json();
        assertEquals("ext-primary", jwtPayload(accessTokenOf(onReadWrite)).get("sub").getAsString());
        String currentRefreshToken = refreshTokenOf(onReadWrite);
        stop(readWrite);

        // The same from a core in read-only mode, which reads the session without a lock.
        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject refreshed = assertOk(refresh(readOnly.getProcess(), currentRefreshToken, null, false)).json();

        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals("ext-primary", jwtPayload(accessTokenOf(refreshed)).get("sub").getAsString());
        assertEquals("ext-primary", refreshed.getAsJsonObject("session").get("userId").getAsString());
        assertEquals("ext-linked", refreshed.getAsJsonObject("session").get("recipeUserId").getAsString());
        assertEquals(handle, handleOf(refreshed));
        stop(readOnly);
    }

    @Test
    public void theMarkOfReadOnlyModeIsNeverPartOfTheSessionPayload() throws Exception {
        // It is the core's own claim. One an application gives with its session payload is dropped, not refused:
        // after read-only mode an SDK that merges the payload of a token it holds into a new one sends every
        // claim of that token back, this one included, because it does not know it.
        TestingProcess readWrite = startProcess();
        JsonObject body = createSessionBody("user-j", false);
        body.getAsJsonObject("userDataInJWT").add(AccessTokenInfo.DEGRADED_CLAIM, new JsonObject());
        JsonObject session = assertOk(post(readWrite.getProcess(), "/recipe/session", body, CDI)).json();
        assertFalse(jwtPayload(accessTokenOf(session)).has(AccessTokenInfo.DEGRADED_CLAIM));
        String handle = handleOf(session);
        String refreshToken = refreshTokenOf(session);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject refreshed = assertOk(refresh(readOnly.getProcess(), refreshToken, null, false)).json();
        String degradedAccessToken = accessTokenOf(refreshed);
        JsonObject degradedPayload = jwtPayload(degradedAccessToken);
        stop(readOnly);

        // Back on a read-write core, as such an SDK goes about it: the token's claims, those it knows to be
        // protected taken out, merged with a new claim.
        JsonObject merged = new JsonObject();
        for (var claim : degradedPayload.entrySet()) {
            merged.add(claim.getKey(), claim.getValue());
        }
        for (String claim : new String[]{"sub", "iat", "exp", "sessionHandle", "parentRefreshTokenHash1",
                "refreshTokenHash1", "antiCsrfToken", "rsub", "tId", "stt"}) {
            merged.remove(claim);
        }
        merged.addProperty("mergedAfterwards", true);
        assertTrue(merged.has(AccessTokenInfo.DEGRADED_CLAIM));

        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        var readWriteAgain = backToReadWrite.getProcess();
        JsonObject update = new JsonObject();
        update.addProperty("sessionHandle", handle);
        update.add("userDataInJWT", merged);
        assertOk(call(readWriteAgain, "PUT", "/recipe/jwt/data", update, CDI));
        JsonObject regenerate = new JsonObject();
        regenerate.addProperty("accessToken", degradedAccessToken);
        regenerate.add("userDataInJWT", merged);
        JsonObject regenerated = assertOk(post(readWriteAgain, "/recipe/session/regenerate", regenerate, CDI)).json();

        assertEquals("OK", regenerated.get("status").getAsString());
        JsonObject payloadOfTheNewToken = jwtPayload(accessTokenOf(regenerated));
        assertEquals("true", payloadOfTheNewToken.get("mergedAfterwards").getAsString());
        // Regeneration updates the payload but, unlike a read-write refresh, does not rotate the refresh token.
        assertEquals(degradedPayload.get("exp"), payloadOfTheNewToken.get("exp"));
        assertEquals(degradedPayload.get(AccessTokenInfo.DEGRADED_CLAIM),
                payloadOfTheNewToken.get(AccessTokenInfo.DEGRADED_CLAIM));
        JsonObject stored = Session.getSession(ResourceDistributor.getAppForTesting(),
                StorageLayer.getStorage(ResourceDistributor.getAppForTesting(), readWriteAgain), handle).userDataInJWT;
        assertTrue(String.valueOf(stored), stored.has("mergedAfterwards"));
        assertFalse(stored.has(AccessTokenInfo.DEGRADED_CLAIM));

        // The same through the APIs of the versions before 2.21.
        JsonObject beforeCDI2_21 = new JsonObject();
        beforeCDI2_21.addProperty("sessionHandle", handle);
        beforeCDI2_21.add("userDataInJWT", merged);
        assertOk(call(readWriteAgain, "PUT", "/recipe/jwt/data", beforeCDI2_21, CDI_OF_THE_OLDEST_ACCESS_TOKENS));
        JsonObject storedBeforeCDI2_21 = Session.getSession(ResourceDistributor.getAppForTesting(),
                StorageLayer.getStorage(ResourceDistributor.getAppForTesting(), readWriteAgain), handle).userDataInJWT;
        assertTrue(String.valueOf(storedBeforeCDI2_21), storedBeforeCDI2_21.has("mergedAfterwards"));
        assertFalse(storedBeforeCDI2_21.has(AccessTokenInfo.DEGRADED_CLAIM));
        stop(backToReadWrite);
    }

    @Test
    public void aPayloadAnApplicationGaveBeforeTheUpgradeIsRefreshedAllTheSame() throws Exception {
        // Since this version a claim of the mark's name is not stored in a session payload (see the test above).
        // One stored before, by an application that used that name for a claim of its own, is still in the
        // database. It must not make the mark's name a reason to refuse the refresh, which would sign the session
        // out for as long as the outage lasts: the mark takes the claim's place in the token, and the stored
        // payload is not touched.
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-o", false);
        String handle = handleOf(session);
        executeSql(readWrite.getProcess(), "UPDATE session_info SET jwt_user_payload = jwt_user_payload::jsonb || "
                + "'{\"stDegraded\":{\"note\":\"from the application\"}}'::jsonb WHERE session_handle = '"
                + handle + "'");
        assertTrue(sessionRow(readWrite.getProcess(), handle).userDataInJWT
                .get(AccessTokenInfo.DEGRADED_CLAIM).getAsJsonObject().has("note"));
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject refreshed = assertOk(
                refresh(readOnly.getProcess(), refreshTokenOf(session), null, false)).json();
        JsonObject payload = jwtPayload(accessTokenOf(refreshed));
        assertEquals("{\"v\":1}", payload.get(AccessTokenInfo.DEGRADED_CLAIM).toString());
        assertEquals("customValue", payload.get("customClaim").getAsString());
        // Nothing was written: the stored payload is as it was, the application's claim included.
        assertTrue(sessionRow(readOnly.getProcess(), handle).userDataInJWT
                .get(AccessTokenInfo.DEGRADED_CLAIM).getAsJsonObject().has("note"));
        stop(readOnly);

        // The refresh token is still the current one on a read-write core, which rotates it as after any outage.
        runNextProcessInReadWriteMode();
        TestingProcess afterwards = startProcess();
        JsonObject rotated = assertOk(
                refresh(afterwards.getProcess(), refreshTokenOf(session), null, false)).json();
        assertNotEquals(refreshTokenOf(session), refreshTokenOf(rotated));
        assertFalse(jwtPayload(accessTokenOf(rotated)).has(AccessTokenInfo.DEGRADED_CLAIM));
        assertFalse(rotated.getAsJsonObject("session").getAsJsonObject("userDataInJWT")
                .has(AccessTokenInfo.DEGRADED_CLAIM));
        JsonObject verified = assertOk(verify(afterwards.getProcess(), accessTokenOf(rotated), null, false, true))
                .json();
        assertFalse(verified.get("payloadUpdateAvailable").getAsBoolean());
        stop(afterwards);
    }

    @Test
    public void aSessionThatEndsWithinTheCurrentSecondIsAskedToRetry() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-ending-this-second", false);
        String handle = handleOf(session);
        String refreshToken = refreshTokenOf(session);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();

        // The JWT keeps its expiry in whole seconds, so a session that ends within the current second would get a
        // token whose exp is not later than its iat: expired the moment it is issued. Set the session to end just
        // before the next whole second, at the start of a second so that the refresh is served in the same second.
        long startOfSecond;
        while (true) {
            long now = System.currentTimeMillis();
            long second = now - (now % 1000);
            if (now - second < 100) {
                startOfSecond = second;
                break;
            }
            Thread.sleep(10);
        }
        long sessionExpiry = startOfSecond + 950;
        runSqlOnTheTestDatabase("UPDATE session_info SET expires_at = " + sessionExpiry
                + " WHERE session_handle = '" + handle + "'");

        assertRetryLater(refresh(readOnly.getProcess(), refreshToken, null, false));
        stop(readOnly);
    }

    @Test
    public void anAccessTokenIsNeverMintedExpiredOrPastItsSession() throws Exception {
        io.supertokens.test.Utils.setValueInConfig("read_only_mode_access_token_validity_seconds", "30");
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-expiry-floor", false);
        String handle = handleOf(session);
        String refreshToken = refreshTokenOf(session);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        // A session that ends part-way through a second: the token must not be rounded up past it. Its end is set
        // here, with the core already running, so that a slow start cannot let the session end before the refresh.
        long sessionExpiry = System.currentTimeMillis() + 5_700;
        runSqlOnTheTestDatabase("UPDATE session_info SET expires_at = " + sessionExpiry
                + " WHERE session_handle = '" + handle + "'");
        JsonObject refreshed = assertOk(refresh(readOnly.getProcess(), refreshToken, null, false)).json();

        JsonObject payload = jwtPayload(accessTokenOf(refreshed));
        long exp = payload.get("exp").getAsLong();
        long iat = payload.get("iat").getAsLong();
        assertTrue("exp " + exp + " is not later than iat " + iat, exp > iat);
        long accessTokenExpiry = refreshed.getAsJsonObject("accessToken").get("expiry").getAsLong();
        assertEquals((sessionExpiry / 1000) * 1000, accessTokenExpiry);
        assertTrue("token ends at " + accessTokenExpiry + ", session at " + sessionExpiry,
                accessTokenExpiry <= sessionExpiry);
        stop(readOnly);
    }

    @Test
    public void withTheRefreshTokenLeftOutTheClientKeepsTheTokenAReadWriteCoreRotatedTo() throws Exception {
        io.supertokens.test.Utils.setValueInConfig("read_only_mode_returns_refresh_token", "false");
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-keeps-credentials", true);
        String handle = handleOf(session);
        String original = refreshTokenOf(session);
        String antiCsrfToken = antiCsrfTokenOf(session);
        assertNotNull(antiCsrfToken);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject degraded = assertOk(refresh(readOnly.getProcess(), original, antiCsrfToken, true)).json();

        // Only what the client already has and the new access token: the refresh token it sent and the anti-CSRF
        // token embedded in it are left out.
        assertEquals("OK", degraded.get("status").getAsString());
        assertTrue(degraded.has("accessToken"));
        assertTrue(degraded.has("session"));
        assertFalse(degraded.has("refreshToken"));
        assertFalse(degraded.has("antiCsrfToken"));
        String degradedAccessToken = accessTokenOf(degraded);
        assertTrue(jwtPayload(degradedAccessToken).has(AccessTokenInfo.DEGRADED_CLAIM));
        assertVerifiesWithTheJwksAlone(readOnly.getProcess(), ResourceDistributor.getAppForTesting(), "localhost",
                degradedAccessToken);
        stop(readOnly);

        // Back on a read-write core: a refresh rotates the token to a new one, and the late degraded response,
        // carrying no refresh token, leaves a client whose SDK keeps it holding the rotated-to token. Its next
        // refresh is a normal rotation and not token theft.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        var readWriteAgain = backToReadWrite.getProcess();
        assertEquals("OK", assertOk(verify(readWriteAgain, degradedAccessToken, antiCsrfToken, true, true)).json()
                .get("status").getAsString());
        JsonObject rotated = assertOk(refresh(readWriteAgain, original, antiCsrfToken, true)).json();
        String rotatedRefreshToken = refreshTokenOf(rotated);
        String rotatedAntiCsrfToken = antiCsrfTokenOf(rotated);
        assertNotEquals(original, rotatedRefreshToken);
        JsonObject again = assertOk(refresh(readWriteAgain, rotatedRefreshToken, rotatedAntiCsrfToken, true)).json();
        assertEquals("OK", again.get("status").getAsString());
        assertNotEquals(rotatedRefreshToken, refreshTokenOf(again));
        assertNotNull(sessionRow(readWriteAgain, handle));
        stop(backToReadWrite);
    }

    @Test
    public void aFreshAntiCsrfTokenIsStillReturnedWhenTheRefreshTokenIsLeftOut() throws Exception {
        io.supertokens.test.Utils.setValueInConfig("read_only_mode_returns_refresh_token", "false");
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-fresh-anti-csrf", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject refreshed = assertOk(refresh(readOnly.getProcess(), refreshTokenOf(session), null, true)).json();

        // The refresh token carries no anti-CSRF token, so the one the access token is minted with is fresh and the
        // client has no other way to learn it.
        assertEquals("OK", refreshed.get("status").getAsString());
        assertFalse(refreshed.has("refreshToken"));
        assertNotNull(antiCsrfTokenOf(refreshed));
        assertTrue(jwtPayload(accessTokenOf(refreshed)).has(AccessTokenInfo.DEGRADED_CLAIM));
        stop(readOnly);
    }

    @Test
    public void theRefreshTokenIsReturnedByDefault() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-default-fields", true);
        String refreshToken = refreshTokenOf(session);
        String antiCsrfToken = antiCsrfTokenOf(session);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject refreshed = assertOk(refresh(readOnly.getProcess(), refreshToken, antiCsrfToken, true)).json();

        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals(refreshToken, refreshTokenOf(refreshed));
        assertEquals(antiCsrfToken, antiCsrfTokenOf(refreshed));
        stop(readOnly);
    }

    private static void assertRetryLater(Response response) {
        assertEquals(response.body, 503, response.status);
        assertEquals("1", response.retryAfter);
        assertEquals(SESSION_UNKNOWN_MESSAGE, response.body);
    }

    private static void assertSameChainState(SessionInfo before, SessionInfo after) {
        assertNotNull(after);
        assertEquals(before.refreshTokenHash2, after.refreshTokenHash2);
        assertEquals(before.prevRefreshTokenHash2, after.prevRefreshTokenHash2);
        assertTrue(Objects.equals(before.refreshTokenRotatedAt, after.refreshTokenRotatedAt));
    }
}
