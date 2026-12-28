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
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.session.refreshToken.RefreshTokenKey;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The routing readiness check of a core in read-only mode: a core that is not in read-only mode answers OK, and one
 * in read-only mode answers READY only when everything a session refresh needs is in memory for the app, and 503
 * with what is missing otherwise. /hello stays a database-reachability check and answers 200 in those states.
 */
public class ReadyzAPITest extends ReadOnlyModeTestBase {

    private static final String READ_ONLY_MODE_SIGNING_KEY =
            "DELETE FROM key_value WHERE name = '" + ReadOnlyModeSigningKey.KEY_VALUE_NAME + "'";

    @Test
    public void aCoreThatIsNotInReadOnlyModeAnswersOk() throws Exception {
        TestingProcess process = startProcess();
        Main main = process.getProcess();

        // Nothing is checked on such a core: even with its caches emptied, /readyz answers OK and touches nothing.
        SigningKeys.getInstance(main).clearCachesForTesting();
        RefreshTokenKey.getInstance(main).clearCachedKeyForTesting();
        Response response = assertOk(get(main, "/readyz", null));
        assertEquals("OK", response.body);

        stop(process);
    }

    @Test
    public void aReadOnlyCoreStartedAfterAReadWriteOneAnswersReadyAndRefreshes() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-ready", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        Main main = readOnly.getProcess();

        Response readyz = assertOk(get(main, "/readyz", null));
        assertEquals("READY", readyz.json().get("status").getAsString());
        assertEquals("OK", assertOk(refresh(main, refreshTokenOf(session), null, false)).json()
                .get("status").getAsString());

        stop(readOnly);
    }

    @Test
    public void aReadOnlyCoreIsNotReadyDuringThePublicationDelayOfItsSigningKey() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-publication-delay", false);
        stop(readWrite);

        ReadOnlyModeSigningKey.skipPublicationDelayForTesting(false);
        try {
            runNextProcessInReadOnlyMode();
            TestingProcess readOnly = startProcess();
            Main main = readOnly.getProcess();

            // The database is reachable, so /hello answers as it always does...
            assertEquals("Hello", assertOk(get(main, "/hello", null)).body);

            // ...but the dedicated key is still inside its publication delay: a dynamic JWT refresh is answered
            // with a retry, and so is the readiness check, naming what is missing.
            Response readyz = get(main, "/readyz", null);
            assertEquals(readyz.body, 503, readyz.status);
            assertEquals("5", readyz.retryAfter);
            assertTrue(readyz.body, readyz.body.contains("read-only mode signing key"));
            Response refresh = refresh(main, refreshTokenOf(session), null, false);
            assertEquals(refresh.body, 503, refresh.status);
            assertEquals("5", refresh.retryAfter);

            // Both read the condition on each request, so skipping the delay makes the same core ready at once.
            ReadOnlyModeSigningKey.skipPublicationDelayForTesting(true);
            assertEquals("READY", assertOk(get(main, "/readyz", null)).json().get("status").getAsString());
            assertEquals("OK", assertOk(refresh(main, refreshTokenOf(session), null, false)).json()
                    .get("status").getAsString());

            stop(readOnly);
        } finally {
            ReadOnlyModeSigningKey.skipPublicationDelayForTesting(true);
        }
    }

    @Test
    public void aReadOnlyCoreWithoutTheReadOnlyModeSigningKeyIsNotReady() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-withdrawn-key", false);
        executeSql(readWrite.getProcess(), READ_ONLY_MODE_SIGNING_KEY);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        Main main = readOnly.getProcess();

        Response readyz = get(main, "/readyz", null);
        assertEquals(readyz.body, 503, readyz.status);
        assertEquals("5", readyz.retryAfter);
        assertTrue(readyz.body, readyz.body.contains("read-only mode signing key"));
        // A refresh with the dynamic signing key fails the same way, which is what the readiness check reports.
        Response refresh = refresh(main, refreshTokenOf(session), null, false);
        assertEquals(refresh.body, 503, refresh.status);
        assertEquals("5", refresh.retryAfter);

        stop(readOnly);
    }

    @Test
    public void aTenantOrAppThatIsNotLoadedYetIsNotReady() throws Exception {
        TestingProcess readWrite = startProcess();
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        Main main = readOnly.getProcess();
        assertEquals("READY", assertOk(get(main, "/readyz", null)).json().get("status").getAsString());

        TenantIdentifier unknownTenant = new TenantIdentifier(null, "public", "no-such-tenant");
        Response tenantResponse = call(main, unknownTenant, "GET", "/readyz", null, null);
        assertEquals(tenantResponse.body, 503, tenantResponse.status);
        assertEquals("5", tenantResponse.retryAfter);
        assertEquals(APP_OR_TENANT_UNKNOWN_MESSAGE, tenantResponse.body);

        TenantIdentifier unknownApp = new TenantIdentifier(null, "no-such-app", null);
        Response appResponse = call(main, unknownApp, "GET", "/readyz", null, null);
        assertEquals(appResponse.body, 503, appResponse.status);
        assertEquals("5", appResponse.retryAfter);
        assertEquals(APP_OR_TENANT_UNKNOWN_MESSAGE, appResponse.body);

        stop(readOnly);
    }

    @Test
    public void aReadOnlyCoreWhoseCachesAreNotLoadedIsNotReady() throws Exception {
        TestingProcess readWrite = startProcess();
        createSession(readWrite.getProcess(), "user-cold-cache", false);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        // A long job interval, so that the reload job does not refill what the test empties.
        TestingProcess readOnly = startProcess(60);
        Main main = readOnly.getProcess();
        assertEquals("READY", assertOk(get(main, "/readyz", null)).json().get("status").getAsString());

        RefreshTokenKey.getInstance(main).clearCachedKeyForTesting();
        Response withoutRefreshKey = get(main, "/readyz", null);
        assertEquals(withoutRefreshKey.body, 503, withoutRefreshKey.status);
        assertEquals("5", withoutRefreshKey.retryAfter);
        assertTrue(withoutRefreshKey.body, withoutRefreshKey.body.contains("refresh token signing key"));
        RefreshTokenKey.getInstance(main).refreshKey();
        assertEquals("READY", assertOk(get(main, "/readyz", null)).json().get("status").getAsString());

        SigningKeys.getInstance(main).clearCachesForTesting();
        Response withoutSigningKeys = get(main, "/readyz", null);
        assertEquals(withoutSigningKeys.body, 503, withoutSigningKeys.status);
        assertEquals("5", withoutSigningKeys.retryAfter);
        assertTrue(withoutSigningKeys.body, withoutSigningKeys.body.contains("signing keys have not been loaded"));
        SigningKeys.getInstance(main).refreshFromStorage();
        assertEquals("READY", assertOk(get(main, "/readyz", null)).json().get("status").getAsString());

        stop(readOnly);
    }
}
