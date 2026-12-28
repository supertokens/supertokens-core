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
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.multitenancy.EmailPasswordConfig;
import io.supertokens.pluginInterface.multitenancy.PasswordlessConfig;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.test.DatabaseTestHelper;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.readOnlyMode.ReadOnlyModeTestBase.Response;
import org.junit.BeforeClass;
import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/**
 * Read-only mode against a real streaming replica, which is what such a core reads in a deployment: the database
 * itself refuses every write, and it can be behind on what the read-write cores wrote. Runs only when the tests are
 * told where a replica is (see ReadOnlyModeTestBase).
 */
public class ReadOnlyModeReplicaTest extends ReadOnlyModeTestBase {

    // A connection URI domain the tests can send: the loopback address.
    private static final TenantIdentifier DOMAIN = new TenantIdentifier("127.0.0.1", null, null);

    @BeforeClass
    public static void onlyWithAReplica() {
        assumeTrue("needs TEST_PG_STANDBY_HOST and TEST_PG_STANDBY_PORT, a streaming replica of the test database",
                hasStandby());
    }

    @Test
    public void aReadOnlyCoreReadsTheReplicaAndCannotWriteThere() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-on-the-primary", false);
        stop(readWrite);
        awaitReplicaToReplayThePrimary();

        runNextProcessInReadOnlyModeOn(STANDBY_HOST, STANDBY_PORT);
        TestingProcess readOnly = startProcess();

        assertEquals("OK", assertOk(refresh(readOnly.getProcess(), refreshTokenOf(session), null, false)).json()
                .get("status").getAsString());
        assertOk(get(readOnly.getProcess(), "/.well-known/jwks.json", null));
        // The replica refuses the write itself here, whoever connects.
        assertWriteIsRefused(readOnly.getProcess());
        Exception sql = assertThrows(Exception.class,
                () -> executeSql(readOnly.getProcess(), "CREATE TABLE read_only_mode_probe (id INT)"));
        assertTrue(String.valueOf(sql), messagesOf(sql).contains("read-only transaction"));
        stop(readOnly);
    }

    @Test
    public void aSessionTheReplicaHasNotReceivedYetIsAThingToRetryNotARejection() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session;
        awaitReplicaToReplayThePrimary();
        onTheReplica("SELECT pg_wal_replay_pause()");
        try {
            // Written on the primary, and held back from the replica.
            session = createSession(readWrite.getProcess(), "user-not-on-the-replica-yet", false);
            stop(readWrite);

            runNextProcessInReadOnlyModeOn(STANDBY_HOST, STANDBY_PORT);
            TestingProcess readOnly = startProcess();
            Response response = refresh(readOnly.getProcess(), refreshTokenOf(session), null, false);

            // The replica has no session to confirm the token against. That is no reason to reject it: the caller
            // keeps its credentials and tries again.
            assertEquals(response.body, 503, response.status);
            assertEquals(SESSION_UNKNOWN_MESSAGE, response.body);

            onTheReplica("SELECT pg_wal_replay_resume()");
            assertTrue(await(() -> refresh(readOnly.getProcess(), refreshTokenOf(session), null, false).status == 200));
            assertEquals("OK", assertOk(refresh(readOnly.getProcess(), refreshTokenOf(session), null, false)).json()
                    .get("status").getAsString());
            stop(readOnly);
        } finally {
            onTheReplica("SELECT pg_wal_replay_resume()");
        }
    }

    @Test
    public void aDomainTheReplicaHasNotReceivedYetIsAThingToRetryNotARejection() throws Exception {
        TestingProcess readWrite = startProcess();
        enableMultitenancy(readWrite.getProcess());
        JsonObject session;
        awaitReplicaToReplayThePrimary();
        onTheReplica("SELECT pg_wal_replay_pause()");
        try {
            Multitenancy.addNewOrUpdateAppOrTenant(readWrite.getProcess(),
                    new TenantConfig(DOMAIN, new EmailPasswordConfig(true), new ThirdPartyConfig(true, null),
                            new PasswordlessConfig(true), null, null, userPoolForTesting(readWrite.getProcess(), 6)),
                    false);
            session = assertOk(post(readWrite.getProcess(), DOMAIN, "/recipe/session",
                    createSessionBody("user-of-a-new-domain", false), CDI, DOMAIN.getConnectionUriDomain())).json();
            stop(readWrite);

            runNextProcessInReadOnlyModeOn(STANDBY_HOST, STANDBY_PORT);
            TestingProcess readOnly = startProcess();
            Response response = post(readOnly.getProcess(), DOMAIN, "/recipe/session/refresh",
                    refreshBody(refreshTokenOf(session), null, false, true), CDI, DOMAIN.getConnectionUriDomain());

            // The replica does not have the domain, so the core takes the request for one to the base domain and
            // cannot open the token with that domain's key. It does not know that the host is not a domain it has
            // not read of, so this is a retry and not a rejection.
            assertEquals(response.body, 503, response.status);
            assertEquals(DOMAIN_UNKNOWN_MESSAGE, response.body);

            onTheReplica("SELECT pg_wal_replay_resume()");
            assertTrue(await(() -> post(readOnly.getProcess(), DOMAIN, "/recipe/session/refresh",
                    refreshBody(refreshTokenOf(session), null, false, true), CDI,
                    DOMAIN.getConnectionUriDomain()).status == 200));
            stop(readOnly);
        } finally {
            onTheReplica("SELECT pg_wal_replay_resume()");
        }
    }

    private static void enableMultitenancy(Main main) throws Exception {
        FeatureFlagTestContent.getInstance(main)
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
    }

    // A statement on the replica itself, on a connection of its own.
    private static void onTheReplica(String sql) throws Exception {
        String url = "jdbc:postgresql://" + STANDBY_HOST + ":" + STANDBY_PORT + "/postgres";
        try (Connection con = DriverManager.getConnection(url, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword()); Statement statement = con.createStatement()) {
            statement.execute(sql);
        }
    }

    // A core's start-up writes the schema, the base tenant and the keys, and they reach the replica asynchronously.
    // Pausing the replica's replay before it has them would hold that setup back, and a read-only core started next
    // would find a replica without the schema or the keys it needs. So wait until the replica has replayed
    // everything the primary had flushed when the barrier was taken. How long that takes is a property of the
    // machine and not of the core: a replica on a busy disk can be minutes behind, so it is given five minutes.
    private static void awaitReplicaToReplayThePrimary() throws Exception {
        String lsn;
        String primaryUrl = "jdbc:postgresql://" + DatabaseTestHelper.getHost() + ":" + DatabaseTestHelper.getPort()
                + "/postgres";
        try (Connection con = DriverManager.getConnection(primaryUrl, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword()); Statement statement = con.createStatement();
             ResultSet result = statement.executeQuery("SELECT pg_current_wal_flush_lsn()")) {
            result.next();
            lsn = result.getString(1);
        }
        String standbyUrl = "jdbc:postgresql://" + STANDBY_HOST + ":" + STANDBY_PORT + "/postgres";
        String whereItStops = "";
        try (Connection con = DriverManager.getConnection(standbyUrl, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword());
             PreparedStatement statement = con.prepareStatement(
                     "SELECT pg_is_in_recovery() AND pg_last_wal_replay_lsn() >= ?::pg_lsn")) {
            statement.setString(1, lsn);
            for (int attempt = 0; attempt < 300; attempt++) {
                try (ResultSet result = statement.executeQuery()) {
                    if (result.next() && result.getBoolean(1)) {
                        return;
                    }
                }
                Thread.sleep(1000);
            }
            // For the failure: whether the replay is paused, and how far the replica got.
            try (Statement probe = con.createStatement(); ResultSet result = probe.executeQuery(
                    "SELECT pg_is_wal_replay_paused(), pg_last_wal_replay_lsn(), pg_last_wal_receive_lsn()")) {
                result.next();
                whereItStops = " (paused: " + result.getBoolean(1) + ", replayed up to " + result.getString(2)
                        + ", received up to " + result.getString(3) + ")";
            }
        }
        throw new AssertionError("the replica did not replay the primary's write-ahead log up to LSN " + lsn
                + whereItStops);
    }

    private interface Check {
        boolean holds() throws Exception;
    }

    // Polls every 100 ms for up to a minute: after the replay is resumed the replica has to replay what the test
    // wrote, and then the core has to read it, and both can be slow on a loaded machine.
    private static boolean await(Check condition) throws Exception {
        for (int attempt = 0; attempt < 600; attempt++) {
            if (condition.holds()) {
                return true;
            }
            Thread.sleep(100);
        }
        return condition.holds();
    }
}
