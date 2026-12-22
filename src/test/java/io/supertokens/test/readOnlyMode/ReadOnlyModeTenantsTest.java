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
import io.supertokens.config.Config;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.pluginInterface.multitenancy.EmailPasswordConfig;
import io.supertokens.pluginInterface.multitenancy.PasswordlessConfig;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.session.SessionInfo;
import io.supertokens.session.accessToken.AccessToken.AccessTokenInfo;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import io.supertokens.test.httpRequest.HttpRequestForTesting;
import io.supertokens.test.httpRequest.HttpResponseException;
import io.supertokens.test.readOnlyMode.ReadOnlyModeTestBase.Response;
import org.junit.Test;

import java.util.List;
import java.util.Objects;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Read-only mode with more than one tenant: a tenant of the app, an app with a database of its own, and what is
 * created while the read-only core runs (a tenant, a tenant under a domain it knows, and a connection URI domain).
 * The read-only core answers each of them from that tenant's storage, with that app's settings and keys, and writes
 * in none of them. Once the API-key check passes, what the core has not read yet is a reason to retry.
 */
public class ReadOnlyModeTenantsTest extends ReadOnlyModeTestBase {

    // The tenant and the app the tests add to the app the tests run on.
    private static final TenantIdentifier TENANT = new TenantIdentifier(null, "public", "t1");
    private static final TenantIdentifier APP = new TenantIdentifier(null, "ownpool", null);
    private static final TenantIdentifier TENANT_ADDED_LATER = new TenantIdentifier(null, "public", "added-later");
    // A connection URI domain. The core takes the domain of a request from its Host header, so this is one the
    // tests can send: the loopback address.
    private static final TenantIdentifier DOMAIN = new TenantIdentifier("127.0.0.1", null, null);
    private static final TenantIdentifier TENANT_OF_THE_DOMAIN = new TenantIdentifier("127.0.0.1", "public", "t1");

    // read_only_mode_access_token_validity_seconds at its default, for a session whose own validity is longer.
    private static final long READ_ONLY_MODE_CAP_MILLIS = 1800 * 1000L;

    @Test
    public void everyTenantOfTheAppIsServedFromItsOwnSessions() throws Exception {
        TestingProcess readWrite = startProcess();
        Main readWriteMain = readWrite.getProcess();
        enableMultitenancy(readWriteMain);
        Multitenancy.addNewOrUpdateAppOrTenant(readWriteMain, TenantIdentifier.BASE_TENANT,
                new TenantConfig(TENANT, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, new JsonObject()));

        JsonObject sessionOfThePublicTenant = createSession(readWriteMain, "user-in-public", false);
        JsonObject sessionOfTheTenant = assertOk(post(readWriteMain, TENANT, "/recipe/session",
                createSessionBody("user-in-tenant", false), CDI)).json();
        String publicHandle = handleOf(sessionOfThePublicTenant);
        String tenantHandle = handleOf(sessionOfTheTenant);
        SessionInfo publicRowBefore = sessionRow(readWriteMain, publicHandle);
        SessionInfo tenantRowBefore = sessionRow(readWriteMain, TENANT, tenantHandle);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        Main readOnlyMain = readOnly.getProcess();

        JsonObject refreshedTenant = assertOk(post(readOnlyMain, TENANT, "/recipe/session/refresh",
                refreshBody(refreshTokenOf(sessionOfTheTenant), null, false, true), CDI)).json();
        assertEquals("OK", refreshedTenant.get("status").getAsString());
        assertEquals("user-in-tenant", refreshedTenant.getAsJsonObject("session").get("userId").getAsString());
        assertEquals(tenantHandle, handleOf(refreshedTenant));
        assertEquals(refreshTokenOf(sessionOfTheTenant), refreshTokenOf(refreshedTenant));
        // Tenants of one app share its access token validity; here it is longer than the read-only cap, so the
        // cap applies, as it does for every other tenant.
        assertEquals(READ_ONLY_MODE_CAP_MILLIS, validityOf(refreshedTenant));
        String tenantAccessToken = accessTokenOf(refreshedTenant);
        assertEquals("customValue", jwtPayload(tenantAccessToken).get("customClaim").getAsString());
        assertTrue(jwtPayload(tenantAccessToken).has(AccessTokenInfo.DEGRADED_CLAIM));
        assertTrue(jwtHeader(tenantAccessToken).get("kid").getAsString()
                .startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));

        // The public tenant of the same app is served as well.
        JsonObject refreshedPublic = assertOk(
                refresh(readOnlyMain, refreshTokenOf(sessionOfThePublicTenant), null, false)).json();
        assertEquals("OK", refreshedPublic.get("status").getAsString());
        assertEquals("user-in-public", refreshedPublic.getAsJsonObject("session").get("userId").getAsString());
        assertEquals(READ_ONLY_MODE_CAP_MILLIS, validityOf(refreshedPublic));
        // Both tenants are signed with the key of their app.
        assertEquals(jwtHeader(tenantAccessToken).get("kid").getAsString(),
                jwtHeader(accessTokenOf(refreshedPublic)).get("kid").getAsString());

        // Nothing was written in either tenant, and the tenant's JWKS is its app's.
        assertSameSession(publicRowBefore, sessionRow(readOnlyMain, publicHandle));
        assertSameSession(tenantRowBefore, sessionRow(readOnlyMain, TENANT, tenantHandle));
        assertEquals(kidsInJwks(readOnlyMain), kidsInJwks(readOnlyMain, TENANT));
        stop(readOnly);
    }

    @Test
    public void anAppWithADatabaseOfItsOwnIsServedWithoutWritingToIt() throws Exception {
        TestingProcess readWrite = startProcess();
        Main readWriteMain = readWrite.getProcess();
        enableMultitenancy(readWriteMain);
        JsonObject databaseOfTheApp = userPoolForTesting(readWriteMain, 2);
        // The app's own access token validity, shorter than the read-only cap.
        databaseOfTheApp.addProperty("access_token_validity", 3);
        Multitenancy.addNewOrUpdateAppOrTenant(readWriteMain, TenantIdentifier.BASE_TENANT,
                new TenantConfig(APP, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, databaseOfTheApp));
        JsonObject session = assertOk(post(readWriteMain, APP, "/recipe/session",
                createSessionBody("user-in-app", false), CDI)).json();
        String handle = handleOf(session);
        SessionInfo rowBefore = sessionRow(readWriteMain, APP, handle);
        long activityRowsBefore = queryNumber(readWriteMain, APP, "SELECT COUNT(*) FROM activity_log");
        List<String> keysOfTheApp = kidsInJwks(readWriteMain, APP);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        Main readOnlyMain = readOnly.getProcess();

        // The core created nothing in the app's database, and it publishes the keys of that app.
        assertEquals(keysOfTheApp, kidsInJwks(readOnlyMain, APP));
        JsonObject refreshed = assertOk(post(readOnlyMain, APP, "/recipe/session/refresh",
                refreshBody(refreshTokenOf(session), null, false, true), CDI)).json();
        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals("user-in-app", refreshed.getAsJsonObject("session").get("userId").getAsString());
        assertEquals(handle, handleOf(refreshed));
        // With that app's own settings: its access token validity of 3 seconds applies.
        assertEquals(3000L, validityOf(refreshed));
        String accessToken = accessTokenOf(refreshed);
        assertTrue(jwtHeader(accessToken).get("kid").getAsString().startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        assertTrue(jwtPayload(accessToken).has(AccessTokenInfo.DEGRADED_CLAIM));

        // Nothing was written in the app's database, and nothing could be.
        assertSameSession(rowBefore, sessionRow(readOnlyMain, APP, handle));
        assertEquals(activityRowsBefore, queryNumber(readOnlyMain, APP, "SELECT COUNT(*) FROM activity_log"));
        assertWriteIsRefused(readOnlyMain, APP);
        stop(readOnly);
    }

    @Test
    public void aTenantTheCoreDoesNotKnowIsAThingToRetryNotARejection() throws Exception {
        stop(startProcess());
        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        Main readOnlyMain = readOnly.getProcess();

        // It can be a tenant that a read-write core has just created and this core has not read from the database
        // yet, so the caller is asked to try again, after the core's next read, and keeps its credentials.
        TenantIdentifier unknownTenant = new TenantIdentifier(null, "public", "no-such-tenant");
        Response refresh = post(readOnlyMain, unknownTenant, "/recipe/session/refresh",
                refreshBody("any", null, false, true), CDI);
        assertEquals(refresh.body, 503, refresh.status);
        assertEquals("5", refresh.retryAfter);
        assertEquals(APP_OR_TENANT_UNKNOWN_MESSAGE, refresh.body);

        Response jwks = call(readOnlyMain, new TenantIdentifier(null, "no-such-app", null), "GET",
                "/.well-known/jwks.json", null, null);
        assertEquals(jwks.body, 503, jwks.status);
        assertEquals(APP_OR_TENANT_UNKNOWN_MESSAGE, jwks.body);
        stop(readOnly);

        // A read-write core knows that the tenant does not exist, and says so.
        runNextProcessInReadWriteMode();
        TestingProcess readWrite = startProcess();
        assertEquals(400, post(readWrite.getProcess(), unknownTenant, "/recipe/session/refresh",
                refreshBody("any", null, false, true), CDI).status);
        stop(readWrite);
    }

    @Test
    public void aTenantCreatedWhileTheCoreRunsIsServedWithoutARestart() throws Exception {
        // The read-only core starts first. It gets none of the notifications the other cores send, as on a
        // replica, so its job that reads the apps and tenants from the database is what makes it learn of them.
        TestingProcess readWrite = startProcess();
        enableMultitenancy(readWrite.getProcess());
        stop(readWrite);
        runNextProcessInReadOnlyMode();
        letTheNextCoreHearNoNotifications();
        TestingProcess readOnly = startProcess();
        Main readOnlyMain = readOnly.getProcess();

        // ...and a read-write core on the same database adds a tenant and a session in it afterwards.
        runNextProcessInReadWriteMode();
        TestingProcess creating = startProcess();
        enableMultitenancy(creating.getProcess());
        Multitenancy.addNewOrUpdateAppOrTenant(creating.getProcess(), TenantIdentifier.BASE_TENANT,
                new TenantConfig(TENANT_ADDED_LATER, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, new JsonObject()));
        JsonObject session = assertOk(post(creating.getProcess(), TENANT_ADDED_LATER, "/recipe/session",
                createSessionBody("user-in-new-tenant", false), CDI)).json();
        SessionInfo rowBefore = sessionRow(creating.getProcess(), TENANT_ADDED_LATER, handleOf(session));
        stop(creating);

        // Asked at once, the read-only core does not know the tenant yet: a retry, not a rejection.
        Response first = post(readOnlyMain, TENANT_ADDED_LATER, "/recipe/session/refresh",
                refreshBody(refreshTokenOf(session), null, false, true), CDI);
        assertEquals(first.body, 503, first.status);
        assertEquals(APP_OR_TENANT_UNKNOWN_MESSAGE, first.body);

        JsonObject refreshed = assertOk(awaitRefresh(readOnlyMain, TENANT_ADDED_LATER, session)).json();
        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals("user-in-new-tenant", refreshed.getAsJsonObject("session").get("userId").getAsString());
        String accessToken = accessTokenOf(refreshed);
        assertTrue(jwtHeader(accessToken).get("kid").getAsString().startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        assertTrue(jwtPayload(accessToken).has(AccessTokenInfo.DEGRADED_CLAIM));
        assertEquals(kidsInJwks(readOnlyMain, TENANT_ADDED_LATER), kidsInJwks(readOnlyMain));
        assertSameSession(rowBefore, sessionRow(readOnlyMain, TENANT_ADDED_LATER, handleOf(session)));
        stop(readOnly);
    }

    @Test
    public void aNewAppsOwnApiKeyCannotBeVerifiedUntilTheAppIsLoaded() throws Exception {
        String baseApiKey = "base-api-key-for-read-only-testing";
        String appApiKey = "app-api-key-for-read-only-testing";
        String refreshPath = "/recipe/session/refresh";
        TenantIdentifier newApp = new TenantIdentifier(null, "new-keyed-app", null);
        TenantIdentifier unknownApp = new TenantIdentifier(null, "no-such-app", null);
        Utils.setValueInConfig("api_keys", baseApiKey);
        stop(startProcess());

        runNextProcessInReadOnlyMode();
        letTheNextCoreHearNoNotifications();
        // Keep the standby's view stale until the test explicitly runs the tenant reload.
        TestingProcess readOnly = startProcess(3600);
        Main readOnlyMain = readOnly.getProcess();

        runNextProcessInReadWriteMode();
        TestingProcess creating = startProcess();
        Main creatingMain = creating.getProcess();
        enableMultitenancy(creatingMain);
        JsonObject appConfig = new JsonObject();
        appConfig.addProperty("api_keys", appApiKey);
        Multitenancy.addNewOrUpdateAppOrTenant(creatingMain, TenantIdentifier.BASE_TENANT,
                new TenantConfig(newApp, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, appConfig));
        JsonObject session = postWithApiKey(creatingMain, newApp, "/recipe/session",
                createSessionBody("user-in-new-app", false), appApiKey);
        JsonObject body = refreshBody(refreshTokenOf(session), null, false, true);
        assertInvalidApiKey(creatingMain, newApp, refreshPath, body, baseApiKey);
        stop(creating);

        assertThrows(TenantOrAppNotFoundException.class, () -> Config.getConfig(newApp, readOnlyMain));
        // An unrecognised key cannot distinguish a new app from a nonexistent one or a protected base app.
        assertInvalidApiKey(readOnlyMain, newApp, refreshPath, body, appApiKey);
        assertInvalidApiKey(readOnlyMain, unknownApp, refreshPath, body, appApiKey);
        assertInvalidApiKey(readOnlyMain, TenantIdentifier.BASE_TENANT, refreshPath, body, appApiKey);
        assertInvalidApiKey(readOnlyMain, newApp, refreshPath, body, null);
        // A caller authenticated against the ancestor may be told to retry, but refresh still cannot run.
        HttpResponseException retry = assertThrows(HttpResponseException.class,
                () -> postWithApiKey(readOnlyMain, newApp, refreshPath, body, baseApiKey));
        assertEquals(503, retry.statusCode);
        assertTrue(retry.getMessage(), retry.getMessage().endsWith(APP_OR_TENANT_UNKNOWN_MESSAGE));

        MultitenancyHelper.getInstance(readOnlyMain)
                .refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        assertInvalidApiKey(readOnlyMain, newApp, refreshPath, body, baseApiKey);
        assertInvalidApiKey(readOnlyMain, newApp, refreshPath, body, null);
        JsonObject refreshed = postWithApiKey(readOnlyMain, newApp, refreshPath, body, appApiKey);
        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals(handleOf(session), handleOf(refreshed));
        assertEquals(refreshTokenOf(session), refreshTokenOf(refreshed));
        assertTrue(jwtPayload(accessTokenOf(refreshed)).has(AccessTokenInfo.DEGRADED_CLAIM));
        stop(readOnly);
    }

    @Test
    public void aConnectionUriDomainCreatedWhileTheCoreRunsIsServedForItself() throws Exception {
        // The read-only core starts before the domain exists...
        TestingProcess readWrite = startProcess();
        enableMultitenancy(readWrite.getProcess());
        stop(readWrite);
        runNextProcessInReadOnlyMode();
        letTheNextCoreHearNoNotifications();
        TestingProcess readOnly = startProcess();
        Main readOnlyMain = readOnly.getProcess();

        // ...and a read-write core on the same database then creates the domain, with a database of its own, and
        // a session in it.
        runNextProcessInReadWriteMode();
        TestingProcess creating = startProcess();
        Main creatingMain = creating.getProcess();
        enableMultitenancy(creatingMain);
        JsonObject databaseOfTheDomain = userPoolForTesting(creatingMain, 3);
        Multitenancy.addNewOrUpdateAppOrTenant(creatingMain,
                new TenantConfig(DOMAIN, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, databaseOfTheDomain), false);
        JsonObject session = assertOk(post(creatingMain, DOMAIN, "/recipe/session",
                createSessionBody("user-in-domain", false), CDI, DOMAIN.getConnectionUriDomain())).json();
        SessionInfo rowBefore = sessionRow(creatingMain, DOMAIN, handleOf(session));
        stop(creating);

        // Asked for the domain, the read-only core has not read of it yet, and takes the request for one to the
        // base domain: the token does not open with that domain's key. That it does not open means nothing here,
        // since the host can be a domain this core has not read of (which it is), so it is a retry and not a
        // rejection, which would sign the user out.
        assertFalse(MultitenancyHelper.getInstance(readOnlyMain)
                .isConnectionUriDomainPresentInDb(DOMAIN.getConnectionUriDomain()));
        // Its JWKS for that host is the base domain's, since that is what the host is to the core until then: not
        // cached for long, so that a verifier comes back for the domain's keys after the core's next read.
        Response jwksOfAnUnknownHost = assertOk(call(readOnlyMain, DOMAIN, "GET", "/.well-known/jwks.json", null,
                null, DOMAIN.getConnectionUriDomain()));
        assertEquals("max-age=60, must-revalidate", jwksOfAnUnknownHost.cacheControl);

        Response first = post(readOnlyMain, DOMAIN, "/recipe/session/refresh",
                refreshBody(refreshTokenOf(session), null, false, true), CDI, DOMAIN.getConnectionUriDomain());
        assertEquals(first.body, 503, first.status);
        assertEquals("5", first.retryAfter);
        assertEquals(DOMAIN_UNKNOWN_MESSAGE, first.body);

        // Without a restart it answers for that domain: from the domain's own database, with the domain's own
        // keys, and not with those of the base domain, which is what it would be treated as otherwise.
        JsonObject refreshed = assertOk(awaitRefresh(readOnlyMain, DOMAIN, session, DOMAIN.getConnectionUriDomain()))
                .json();
        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals("user-in-domain", refreshed.getAsJsonObject("session").get("userId").getAsString());
        String accessToken = accessTokenOf(refreshed);
        String kid = jwtHeader(accessToken).get("kid").getAsString();
        assertTrue(kid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        List<String> keysOfTheDomain = kidsInJwks(readOnlyMain, DOMAIN, DOMAIN.getConnectionUriDomain());
        assertEquals(3, keysOfTheDomain.size());
        assertTrue(keysOfTheDomain.contains(kid));
        assertFalse(kidsInJwks(readOnlyMain).contains(kid));
        // Even a known domain can replace its dedicated key independently of normal key rotation.
        Response jwksOfTheDomain = assertOk(call(readOnlyMain, DOMAIN, "GET", "/.well-known/jwks.json",
                null, null, DOMAIN.getConnectionUriDomain()));
        assertEquals("max-age=600, must-revalidate", jwksOfTheDomain.cacheControl);
        assertSameSession(rowBefore, sessionRow(readOnlyMain, DOMAIN, handleOf(session)));
        stop(readOnly);
    }

    @Test
    public void aTenantCreatedUnderADomainTheCoreKnowsIsServedWithoutARestart() throws Exception {
        // ...the read-only core knows the domain...
        TestingProcess readWrite = startProcess();
        Main readWriteMain = readWrite.getProcess();
        enableMultitenancy(readWriteMain);
        // A connection URI domain needs a database of its own.
        Multitenancy.addNewOrUpdateAppOrTenant(readWriteMain,
                new TenantConfig(DOMAIN, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, userPoolForTesting(readWriteMain, 4)), false);
        stop(readWrite);
        runNextProcessInReadOnlyMode();
        letTheNextCoreHearNoNotifications();
        TestingProcess readOnly = startProcess();
        Main readOnlyMain = readOnly.getProcess();

        // ...and a read-write core adds a tenant under it afterwards, with a session in it.
        runNextProcessInReadWriteMode();
        TestingProcess creating = startProcess();
        Main creatingMain = creating.getProcess();
        enableMultitenancy(creatingMain);
        Multitenancy.addNewOrUpdateAppOrTenant(creatingMain,
                new TenantConfig(TENANT_OF_THE_DOMAIN, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, new JsonObject()), false);
        JsonObject session = assertOk(post(creatingMain, TENANT_OF_THE_DOMAIN, "/recipe/session",
                createSessionBody("user-under-the-domain", false), CDI, DOMAIN.getConnectionUriDomain())).json();
        SessionInfo rowBefore = sessionRow(creatingMain, TENANT_OF_THE_DOMAIN, handleOf(session));
        stop(creating);

        Response first = post(readOnlyMain, TENANT_OF_THE_DOMAIN, "/recipe/session/refresh",
                refreshBody(refreshTokenOf(session), null, false, true), CDI, DOMAIN.getConnectionUriDomain());
        assertEquals(first.body, 503, first.status);
        assertEquals(APP_OR_TENANT_UNKNOWN_MESSAGE, first.body);

        JsonObject refreshed = assertOk(awaitRefresh(readOnlyMain, TENANT_OF_THE_DOMAIN, session,
                DOMAIN.getConnectionUriDomain())).json();
        assertEquals("OK", refreshed.get("status").getAsString());
        assertEquals("user-under-the-domain", refreshed.getAsJsonObject("session").get("userId").getAsString());
        assertTrue(jwtHeader(accessTokenOf(refreshed)).get("kid").getAsString()
                .startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
        assertSameSession(rowBefore, sessionRow(readOnlyMain, TENANT_OF_THE_DOMAIN, handleOf(session)));
        stop(readOnly);
    }

    @Test
    public void aRefreshTokenThatCannotBeReadUnderADomainTheCoreKnowsIsRejected() throws Exception {
        // Under a domain the core knows, the token is read with the right key. One that does not open then is
        // no good one read with a wrong key, so it is rejected as a read-write core rejects it (the base domain
        // is every other host, and there it is a retry instead: see ReadOnlyModeRefreshTest).
        TestingProcess readWrite = startProcess();
        Main readWriteMain = readWrite.getProcess();
        enableMultitenancy(readWriteMain);
        Multitenancy.addNewOrUpdateAppOrTenant(readWriteMain,
                new TenantConfig(DOMAIN, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, userPoolForTesting(readWriteMain, 5)), false);
        JsonObject session = assertOk(post(readWriteMain, DOMAIN, "/recipe/session",
                createSessionBody("user-of-the-domain", false), CDI, DOMAIN.getConnectionUriDomain())).json();
        SessionInfo rowBefore = sessionRow(readWriteMain, DOMAIN, handleOf(session));
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();

        Response response = post(readOnly.getProcess(), DOMAIN, "/recipe/session/refresh",
                refreshBody(tampered(refreshTokenOf(session)), null, false, true), CDI,
                DOMAIN.getConnectionUriDomain());
        assertEquals("UNAUTHORISED", assertOk(response).json().get("status").getAsString());
        assertSameSession(rowBefore, sessionRow(readOnly.getProcess(), DOMAIN, handleOf(session)));
        stop(readOnly);
    }

    private static JsonObject postWithApiKey(Main main, TenantIdentifier app, String path, JsonObject body,
                                             String apiKey) throws Exception {
        int port = Config.getBaseConfig(main).getPort(main);
        String url = "http://localhost:" + port + "/appid-" + app.getAppId() + path;
        return HttpRequestForTesting.sendJsonPOSTRequest(main, "", url, body, 5000, 30000, null, CDI.get(), apiKey,
                SESSION_RECIPE_ID);
    }

    private static void assertInvalidApiKey(Main main, TenantIdentifier app, String path, JsonObject body,
                                            String apiKey) {
        HttpResponseException response = assertThrows(HttpResponseException.class,
                () -> postWithApiKey(main, app, path, body, apiKey));
        assertEquals(401, response.statusCode);
        assertEquals("Http error. Status Code: 401. Message: Invalid API key", response.getMessage());
    }

    private static void enableMultitenancy(Main main) throws Exception {
        FeatureFlagTestContent.getInstance(main)
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
    }

    // Refreshes the session on the core until that answers 200. A request for something the core does not know is
    // answered with 503, and the core reads the apps and tenants from the database every few seconds.
    private static Response awaitRefresh(Main main, TenantIdentifier tenant, JsonObject session, String host)
            throws Exception {
        Response response = null;
        for (int attempt = 0; attempt < 80; attempt++) {
            response = post(main, tenant, "/recipe/session/refresh",
                    refreshBody(refreshTokenOf(session), null, false, true), CDI, host);
            if (response.status == 200) {
                return response;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("the core did not serve the refresh: " + response.status + " " + response.body);
    }

    private static Response awaitRefresh(Main main, TenantIdentifier tenant, JsonObject session) throws Exception {
        return awaitRefresh(main, tenant, session, "localhost");
    }

    // For how long the access token of a refresh response is valid, in milliseconds.
    private static long validityOf(JsonObject refreshResponse) {
        JsonObject accessToken = refreshResponse.getAsJsonObject("accessToken");
        return accessToken.get("expiry").getAsLong() - accessToken.get("createdTime").getAsLong();
    }

    private static void assertSameSession(SessionInfo before, SessionInfo after) {
        assertNotNull(after);
        assertEquals(before.refreshTokenHash2, after.refreshTokenHash2);
        assertEquals(before.prevRefreshTokenHash2, after.prevRefreshTokenHash2);
        assertTrue(Objects.equals(before.refreshTokenRotatedAt, after.refreshTokenRotatedAt));
        assertEquals(before.expiry, after.expiry);
    }
}
