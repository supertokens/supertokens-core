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
import io.supertokens.ProcessState;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.multitenancy.EmailPasswordConfig;
import io.supertokens.pluginInterface.multitenancy.PasswordlessConfig;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ReadOnlyModeStartupTest extends ReadOnlyModeTestBase {

    @Test
    public void aReadOnlyCoreCannotWriteAndServesOnlyItsOwnApis() throws Exception {
        TestingProcess readWrite = startProcess();
        List<String> keysOfAReadWriteCore = kidsInJwks(readWrite.getProcess());
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        var readOnlyMain = readOnly.getProcess();

        // What a deployment needs to run this instance at all: also the answer a backend needs from a core
        // before its first request to it, so that one that starts during the outage can talk to this core.
        assertEquals("Hello", assertOk(get(readOnlyMain, "/hello", null)).body);
        assertEquals("OK", assertOk(get(readOnlyMain, "/livez", null)).body);
        Response apiVersion = assertOk(get(readOnlyMain,
                "/apiversion?websiteDomain=https://example.com&apiDomain=https://api.example.com", null));
        assertTrue(apiVersion.body, apiVersion.json().getAsJsonArray("versions").size() > 0);
        assertTrue(kidsInJwks(readOnlyMain).containsAll(keysOfAReadWriteCore));

        // It cannot write, although only its own connections keep it from it: the database takes writes, and this
        // core is connected like a read-write one. Neither a write of the core nor plain SQL goes through.
        assertWriteIsRefused(readOnlyMain);
        Exception sql = assertThrows(Exception.class,
                () -> executeSql(readOnlyMain, "CREATE TABLE read_only_mode_probe (id INT)"));
        assertTrue(String.valueOf(sql), messagesOf(sql).contains("read-only transaction"));

        // The JWKS is asked to be looked up again soon: on a host that is no connection URI domain this core knows,
        // the answer can change any moment (see JWKSPublicAPI). Here that is the base domain's own host.
        assertEquals("max-age=60, must-revalidate",
                assertOk(get(readOnlyMain, "/.well-known/jwks.json", null)).cacheControl);

        // What tells an operator what this core answers: the request counts it keeps in memory. It reads nothing
        // from the database, and keeps its own credential check.
        assertTrue(assertOk(get(readOnlyMain, "/global-request-stats", null)).json().has("total"));

        // Everything else is refused before it runs: a write, a read, and an API that needs no version. The answer
        // tells a caller to come back later, not every second: only traffic that reaches a read-write core again
        // changes anything for these.
        assertNotAvailable(post(readOnlyMain, "/recipe/session", createSessionBody("someUser", false), CDI));
        assertNotAvailable(post(readOnlyMain, "/recipe/session/remove", new JsonObject(), CDI));
        assertNotAvailable(get(readOnlyMain, "/recipe/session?accessToken=any&enableAntiCsrf=false" +
                "&doAntiCsrfCheck=false", CDI));
        assertNotAvailable(get(readOnlyMain, "/config?pid=1", null));

        // In the background only the job that reloads apps and tenants from the database runs, nothing that writes.
        assertOnlyTheTenantReloadJobRuns(readOnlyMain);

        stop(readOnly);
    }

    @Test
    public void aReadOnlyCoreRefusesToStartWhenTheDatabaseHasNoRefreshTokenSigningKey() throws Exception {
        assertRefusesToStartWithout("DELETE FROM key_value WHERE name = 'refresh_token_key'",
                "no refresh token signing key");
    }

    @Test
    public void aReadOnlyCoreRefusesToStartWhenTheDatabaseHasNoAccessTokenSigningKey() throws Exception {
        assertRefusesToStartWithout("DELETE FROM session_access_token_signing_keys",
                "there is no access token signing key");
    }

    @Test
    public void aReadOnlyCoreStartsWhenTheDatabaseHasNoJwtSigningKeys() throws Exception {
        // A session refresh does not sign with them: they are the static keys, for the JWT recipe. A read-write
        // core creates them when they are first needed, so this is not where they come from.
        TestingProcess readWrite = startProcess();
        var readWriteMain = readWrite.getProcess();
        JsonObject session = createSession(readWriteMain, "user-with-dynamic-key", false);
        executeSql(readWriteMain, "DELETE FROM jwt_signing_keys");
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        var readOnlyMain = readOnly.getProcess();

        // The JWKS lists the dynamic key and the key of read-only mode, and no static key.
        assertEquals(2, kidsInJwks(readOnlyMain).size());
        assertEquals("OK", assertOk(refresh(readOnlyMain, refreshTokenOf(session), null, false)).json()
                .get("status").getAsString());
        stop(readOnly);
    }

    @Test
    public void aReadOnlyCoreStartsWhenOnlyAnotherAppsDatabaseHasNoSigningKey() throws Exception {
        // Every session depends on the database the core is configured with, so for that one a missing key means
        // the core is pointed at the wrong database (see the tests above). An app can be on a database of its own,
        // and that one can be the database that is in no state to refresh a session while all the others are: the
        // core starts, and answers that app with a retry.
        TestingProcess readWrite = startProcess();
        Main readWriteMain = readWrite.getProcess();
        FeatureFlagTestContent.getInstance(readWriteMain).setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES,
                new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        TenantIdentifier app = new TenantIdentifier(null, "without-keys", null);
        Multitenancy.addNewOrUpdateAppOrTenant(readWriteMain, TenantIdentifier.BASE_TENANT,
                new TenantConfig(app, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true), null, null, userPoolForTesting(readWriteMain, 7)));
        JsonObject sessionOfTheApp = assertOk(post(readWriteMain, app, "/recipe/session",
                createSessionBody("user-of-the-app", false), CDI)).json();
        JsonObject sessionOfTheCore = createSession(readWriteMain, "user-of-the-core", false);
        executeSql(readWriteMain, app, "DELETE FROM key_value WHERE name = 'refresh_token_key'");
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        var readOnlyMain = readOnly.getProcess();

        Response ofTheApp = post(readOnlyMain, app, "/recipe/session/refresh",
                refreshBody(refreshTokenOf(sessionOfTheApp), null, false, true), CDI);
        assertEquals(ofTheApp.body, 503, ofTheApp.status);
        assertEquals("5", ofTheApp.retryAfter);
        // The sessions of every other app are refreshed.
        JsonObject refreshed = assertOk(
                refresh(readOnlyMain, refreshTokenOf(sessionOfTheCore), null, false)).json();
        assertEquals("user-of-the-core", refreshed.getAsJsonObject("session").get("userId").getAsString());
        stop(readOnly);
    }

    @Test
    public void aReadOnlyCoreRefusesToStartOnTheInMemoryDatabase() throws Exception {
        // Without a storage plugin the core falls back to an in-memory database, which is empty at every start:
        // there would be no session to refresh.
        runNextProcessInReadOnlyMode();
        TestingProcess process = startUnstartedProcess();
        process.getProcess().setForceInMemoryDB();
        process.startProcess();
        ProcessState.EventAndException failure = process.checkOrWaitForEvent(PROCESS_STATE.INIT_FAILURE);

        assertNotNull(failure);
        assertTrue(String.valueOf(failure.exception),
                messagesOf(failure.exception).contains("no storage plugin is configured"));
        stop(process);
    }

    // A core in read-only mode creates nothing, so a missing key is a clear refusal to start and not a retry answer
    // on every refresh.
    private void assertRefusesToStartWithout(String removeFromDatabase, String whatIsMissing) throws Exception {
        TestingProcess readWrite = startProcess();
        executeSql(readWrite.getProcess(), removeFromDatabase);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess process = startUnstartedProcess();
        process.startProcess();
        ProcessState.EventAndException failure = process.checkOrWaitForEvent(PROCESS_STATE.INIT_FAILURE);

        assertNotNull(failure);
        assertTrue(String.valueOf(failure.exception), messagesOf(failure.exception).startsWith(
                "Read-only mode: this database is missing signing material that a core in this mode may not " +
                        "create, for app "));
        assertTrue(String.valueOf(failure.exception), messagesOf(failure.exception).contains(whatIsMissing));
        stop(process);
    }

    private static void assertNotAvailable(Response response) {
        assertEquals(response.body, 503, response.status);
        assertEquals("30", response.retryAfter);
        assertEquals(GATE_MESSAGE, response.body);
    }
}
