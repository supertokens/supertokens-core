/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License.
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
import com.google.gson.JsonParser;
import io.supertokens.Main;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.ResourceDistributor;
import io.supertokens.config.Config;
import io.supertokens.cronjobs.CronTask;
import io.supertokens.cronjobs.CronTaskTest;
import io.supertokens.cronjobs.Cronjobs;
import io.supertokens.cronjobs.syncCoreConfigWithDb.SyncCoreConfigWithDb;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.session.SessionStorage;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.DatabaseTestHelper;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import io.supertokens.utils.SemVer;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.rules.TestRule;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * What the read-only mode tests share: processes, raw HTTP (the shared helper throws on every 4xx and 5xx and does
 * not expose headers, and these tests need both), sessions, and SQL through the storage of a running process.
 */
abstract class ReadOnlyModeTestBase {

    static final SemVer CDI = SemVer.v5_6;
    // Longer than the 15 seconds the other tests wait for a core to start: these tests start many cores one after
    // the other, and on a busy machine that takes longer.
    private static final long START_TIMEOUT_MILLIS = 60_000;
    static final String SESSION_RECIPE_ID = "session";
    static final String GATE_MESSAGE = "This API is not available while the core runs in read-only mode.";
    static final String SESSION_UNKNOWN_MESSAGE = "The core is running in read-only mode and could not confirm " +
            "this session from its database. Retry later.";
    static final String DOMAIN_UNKNOWN_MESSAGE = "The core is running in read-only mode and does not know the " +
            "domain this request was sent to. Retry later.";
    static final String APP_OR_TENANT_UNKNOWN_MESSAGE = "The core is running in read-only mode and does not know " +
            "this app or tenant. Retry later.";
    static final String DATABASE_UNREADABLE_MESSAGE = "The core is running in read-only mode and could not read " +
            "from its database. Retry later.";

    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @Rule
    public TestRule retryFlaky = Utils.retryFlakyTest();

    // The tests talk to the database with PostgreSQL statements (to look at a session row, or to prove that a write
    // is refused), so a class is skipped as a whole when another storage plugin is the one under test.
    @BeforeClass
    public static void onlyWithThePostgresqlPlugin() throws Exception {
        Utils.reset();
        TestingProcess probe = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        assertNotNull(probe.checkOrWaitForEvent(PROCESS_STATE.STARTED, START_TIMEOUT_MILLIS));
        try {
            Assume.assumeTrue("runs with the PostgreSQL storage plugin only",
                    StorageLayer.getStorage(ResourceDistributor.getAppForTesting(), probe.getProcess()).getClass()
                            .getName().startsWith("io.supertokens.storage.postgresql."));
        } finally {
            stop(probe);
        }
    }

    @Before
    public void beforeEach() {
        Utils.reset();
        // Normally the read-write core has published its key long before a standby takes traffic.
        ReadOnlyModeSigningKey.skipPublicationDelayForTesting(true);
    }

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    // ---- processes -------------------------------------------------------------------------------------------

    // The processes started and not stopped yet. A test that fails midway must not leave one running into the next
    // test: all cores of a test JVM share one storage object, so a core that is still shutting down while the next
    // one starts up breaks that one's start-up.
    private static final List<TestingProcess> RUNNING = new ArrayList<>();

    @After
    public void afterEach() throws Exception {
        ReadOnlyModeSigningKey.skipPublicationDelayForTesting(false);
        for (TestingProcess process : RUNNING) {
            try {
                process.kill(false);
                process.checkOrWaitForEvent(PROCESS_STATE.STOPPED, 5000);
            } catch (Exception ignored) {
                // nothing more can be done for it here
            }
        }
        RUNNING.clear();
        // What the test left in its databases is dropped here, and not by stop(): a test goes on with another
        // core on the same database, which needs it. A read-write core's kill() drops the tables in the same way,
        // and the next core creates them again.
        String testDatabase = DatabaseTestHelper.getCurrentTestDatabase();
        if (testDatabase != null) {
            emptyDatabase(testDatabase);
        }
        for (String database : POOL_DATABASES_OF_THE_TEST) {
            emptyDatabase(database);
        }
        POOL_DATABASES_OF_THE_TEST.clear();
    }

    // The core config that puts an app or a connection URI domain on a database of its own, as
    // modifyConfigToAddANewUserPoolForTesting builds it. That database is emptied after the test as well (see
    // afterEach): the tests keep tables between their cores, and another test may use the same database.
    static JsonObject userPoolForTesting(Main main, int poolNumber) throws Exception {
        JsonObject coreConfig = new JsonObject();
        StorageLayer.getStorage(TenantIdentifier.BASE_TENANT, main)
                .modifyConfigToAddANewUserPoolForTesting(coreConfig, poolNumber);
        POOL_DATABASES_OF_THE_TEST.add(coreConfig.get("postgresql_database_name").getAsString());
        return coreConfig;
    }

    private static final List<String> POOL_DATABASES_OF_THE_TEST = new ArrayList<>();

    static void emptyDatabase(String database) throws Exception {
        runSqlOnDatabase(database, "DROP SCHEMA public CASCADE", "CREATE SCHEMA public");
    }

    static TestingProcess startProcess() throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        RUNNING.add(process);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED, START_TIMEOUT_MILLIS));
        return process;
    }

    // A process that is not started yet and that is stopped after the test like the others (see afterEach): for
    // a test that starts it and expects it not to come up.
    static TestingProcess startUnstartedProcess() throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"}, false);
        RUNNING.add(process);
        return process;
    }

    // The same, with the job that reloads apps and tenants from the database running only every given number of
    // seconds. With a long one, a test can tell that job apart from the reload a request asks for when the core
    // does not know what the request names.
    static TestingProcess startProcess(int tenantReloadIntervalSeconds) throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"}, false);
        CronTaskTest.getInstance(process.getProcess()).setIntervalInSeconds(SyncCoreConfigWithDb.RESOURCE_KEY,
                tenantReloadIntervalSeconds);
        RUNNING.add(process);
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED, START_TIMEOUT_MILLIS));
        return process;
    }

    // Stops the process and leaves the data in place: the read-only mode tests continue with another process on
    // the same database, and the schema has to survive for a read-only core as well (kill() without the argument
    // drops every table).
    static void stop(TestingProcess process) throws Exception {
        RUNNING.remove(process);
        process.kill(false);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    // A read-only core runs one job, the one that reloads apps, tenants and their settings from the database, and
    // none of the others (each of which writes).
    static void assertOnlyTheTenantReloadJobRuns(Main main) {
        List<CronTask> tasks = Cronjobs.getInstance(main).getTasks();
        assertEquals("cron jobs of a read-only core: " + tasks, 1, tasks.size());
        assertTrue(tasks.get(0) instanceof SyncCoreConfigWithDb);
    }

    // ---- HTTP ------------------------------------------------------------------------------------------------

    static final class Response {
        final int status;
        final String retryAfter;
        final String cacheControl;
        final String body;

        Response(int status, String retryAfter, String cacheControl, String body) {
            this.status = status;
            this.retryAfter = retryAfter;
            this.cacheControl = cacheControl;
            this.body = body;
        }

        JsonObject json() {
            return JsonParser.parseString(body).getAsJsonObject();
        }
    }

    // A call to the app used by the tests. cdiVersion null leaves out the cdi-version and rId headers, which the
    // APIs that need no version (/hello, /livez, the JWKS endpoint) expect.
    static Response call(Main main, String method, String path, JsonObject body, SemVer cdiVersion)
            throws IOException {
        return call(main, ResourceDistributor.getAppForTesting(), method, path, body, cdiVersion);
    }

    // The same, addressed to a tenant: of the app used by the tests, or of another app.
    static Response call(Main main, TenantIdentifier tenant, String method, String path, JsonObject body,
                         SemVer cdiVersion) throws IOException {
        return call(main, tenant, method, path, body, cdiVersion, "localhost");
    }

    // The same, sent with the given Host header. The core takes the connection URI domain of a request from it.
    static Response call(Main main, TenantIdentifier tenant, String method, String path, JsonObject body,
                         SemVer cdiVersion, String host) throws IOException {
        int port = Config.getBaseConfig(main).getPort(main);
        String prefix = "/appid-" + tenant.getAppId()
                + (TenantIdentifier.DEFAULT_TENANT_ID.equals(tenant.getTenantId()) ? "" : "/" + tenant.getTenantId());
        URL url = new URL("http://" + host + ":" + port + prefix + path);
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        try {
            con.setRequestMethod(method);
            con.setConnectTimeout(5000);
            con.setReadTimeout(30000);
            if (cdiVersion != null) {
                con.setRequestProperty("cdi-version", cdiVersion.get());
                con.setRequestProperty("rId", SESSION_RECIPE_ID);
            }
            if (body != null) {
                con.setDoOutput(true);
                con.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = con.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = con.getResponseCode();
            InputStream in = status < 400 ? con.getInputStream() : con.getErrorStream();
            StringBuilder response = new StringBuilder();
            if (in != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        response.append(line);
                    }
                }
            }
            return new Response(status, con.getHeaderField("Retry-After"), con.getHeaderField("Cache-Control"),
                    response.toString());
        } finally {
            con.disconnect();
        }
    }

    static Response get(Main main, String path, SemVer cdiVersion) throws IOException {
        return call(main, "GET", path, null, cdiVersion);
    }

    static Response post(Main main, String path, JsonObject body, SemVer cdiVersion) throws IOException {
        return call(main, "POST", path, body, cdiVersion);
    }

    static Response post(Main main, TenantIdentifier tenant, String path, JsonObject body, SemVer cdiVersion)
            throws IOException {
        return call(main, tenant, "POST", path, body, cdiVersion);
    }

    static Response post(Main main, TenantIdentifier tenant, String path, JsonObject body, SemVer cdiVersion,
                         String host) throws IOException {
        return call(main, tenant, "POST", path, body, cdiVersion, host);
    }

    static Response assertOk(Response response) {
        assertTrue("expected 200, got " + response.status + ": " + response.body, response.status == 200);
        return response;
    }

    // ---- sessions --------------------------------------------------------------------------------------------

    // The CDI version sessions are created with when they have to use a static signing key: newer versions do not
    // take useDynamicSigningKey any more, and sessions they create always use the dynamic key.
    static final SemVer CDI_FOR_A_STATIC_KEY = SemVer.v2_7;

    static JsonObject createSessionBody(String userId, boolean enableAntiCsrf) {
        JsonObject userDataInJWT = new JsonObject();
        userDataInJWT.addProperty("customClaim", "customValue");
        JsonObject userDataInDatabase = new JsonObject();
        userDataInDatabase.addProperty("key", "value");
        JsonObject request = new JsonObject();
        request.addProperty("userId", userId);
        request.add("userDataInJWT", userDataInJWT);
        request.add("userDataInDatabase", userDataInDatabase);
        request.addProperty("enableAntiCsrf", enableAntiCsrf);
        return request;
    }

    // Creates a session on a read-write core. Returns the response: accessToken, refreshToken, antiCsrfToken.
    static JsonObject createSession(Main main, String userId, boolean enableAntiCsrf) throws IOException {
        return assertOk(post(main, "/recipe/session", createSessionBody(userId, enableAntiCsrf), CDI)).json();
    }

    // The same, with a session that uses the app's static signing key instead of the dynamic one.
    static JsonObject createSessionWithStaticKey(Main main, String userId) throws IOException {
        JsonObject request = createSessionBody(userId, false);
        request.addProperty("useDynamicSigningKey", false);
        return assertOk(post(main, "/recipe/session", request, CDI_FOR_A_STATIC_KEY)).json();
    }

    static String accessTokenOf(JsonObject sessionOrRefreshResponse) {
        return sessionOrRefreshResponse.getAsJsonObject("accessToken").get("token").getAsString();
    }

    static String refreshTokenOf(JsonObject sessionOrRefreshResponse) {
        return sessionOrRefreshResponse.getAsJsonObject("refreshToken").get("token").getAsString();
    }

    static String antiCsrfTokenOf(JsonObject sessionOrRefreshResponse) {
        return sessionOrRefreshResponse.get("antiCsrfToken").isJsonNull() ? null
                : sessionOrRefreshResponse.get("antiCsrfToken").getAsString();
    }

    static JsonObject refreshBody(String refreshToken, String antiCsrfToken, boolean enableAntiCsrf,
                                  boolean useDynamicSigningKey) {
        JsonObject request = new JsonObject();
        request.addProperty("refreshToken", refreshToken);
        if (antiCsrfToken != null) {
            request.addProperty("antiCsrfToken", antiCsrfToken);
        }
        request.addProperty("enableAntiCsrf", enableAntiCsrf);
        // Required by the refresh API from CDI 5.0 on.
        request.addProperty("useDynamicSigningKey", useDynamicSigningKey);
        return request;
    }

    static Response refresh(Main main, String refreshToken, String antiCsrfToken, boolean enableAntiCsrf)
            throws IOException {
        return post(main, "/recipe/session/refresh",
                refreshBody(refreshToken, antiCsrfToken, enableAntiCsrf, true), CDI);
    }

    // The same, for a session that uses the static signing key.
    static Response refreshWithStaticKey(Main main, String refreshToken) throws IOException {
        return post(main, "/recipe/session/refresh", refreshBody(refreshToken, null, false, false), CDI);
    }

    static String handleOf(JsonObject sessionOrRefreshResponse) {
        return sessionOrRefreshResponse.getAsJsonObject("session").get("handle").getAsString();
    }

    // The verify API on a read-write core. With doAntiCsrfCheck the access token has to carry the antiCsrfToken
    // that is sent along.
    static Response verify(Main main, String accessToken, String antiCsrfToken, boolean doAntiCsrfCheck)
            throws IOException {
        return verify(main, accessToken, antiCsrfToken, doAntiCsrfCheck, false);
    }

    // The same, reading the session from the database as well: that is where the core compares the token's
    // payload with the session's.
    static Response verify(Main main, String accessToken, String antiCsrfToken, boolean doAntiCsrfCheck,
                           boolean checkDatabase) throws IOException {
        return verify(main, accessToken, antiCsrfToken, doAntiCsrfCheck, checkDatabase, CDI);
    }

    static Response verify(Main main, String accessToken, String antiCsrfToken, boolean doAntiCsrfCheck,
                           boolean checkDatabase, SemVer version) throws IOException {
        JsonObject request = new JsonObject();
        request.addProperty("accessToken", accessToken);
        if (antiCsrfToken != null) {
            request.addProperty("antiCsrfToken", antiCsrfToken);
        }
        request.addProperty("doAntiCsrfCheck", doAntiCsrfCheck);
        request.addProperty("enableAntiCsrf", doAntiCsrfCheck);
        request.addProperty("checkDatabase", checkDatabase);
        return post(main, "/recipe/session/verify", request, version);
    }

    // A copy of the token whose encrypted part no longer decrypts.
    static String tampered(String refreshToken) {
        return (refreshToken.charAt(0) == 'A' ? 'B' : 'A') + refreshToken.substring(1);
    }

    // The session row as the storage of this process reads it. Same fields as the refresh uses.
    static io.supertokens.pluginInterface.session.SessionInfo sessionRow(Main main, String sessionHandle)
            throws Exception {
        return sessionRow(main, ResourceDistributor.getAppForTesting(), sessionHandle);
    }

    static io.supertokens.pluginInterface.session.SessionInfo sessionRow(Main main, TenantIdentifier tenant,
                                                                         String sessionHandle) throws Exception {
        Storage storage = StorageLayer.getStorage(tenant, main);
        return StorageUtils.getSessionStorage(storage).getSession(tenant, sessionHandle);
    }

    // ---- JWT parts (decoded, not verified) -------------------------------------------------------------------

    static JsonObject jwtHeader(String jwt) {
        return JsonParser.parseString(new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[0]),
                StandardCharsets.UTF_8)).getAsJsonObject();
    }

    static JsonObject jwtPayload(String jwt) {
        return JsonParser.parseString(new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]),
                StandardCharsets.UTF_8)).getAsJsonObject();
    }

    // The payload of one of the two oldest access token formats, whose parts are not encoded for a URL.
    static JsonObject legacyPayload(String accessToken) {
        String payload = accessToken.split("\\.")[1];
        return JsonParser.parseString(new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8))
                .getAsJsonObject();
    }

    // What an SDK does to verify an access token with nothing but the core's JWKS (which it takes from
    // /.well-known/jwks.json): the key with the token's kid, and the signature over header and payload. It does
    // not use the core's own verification, so that a token that only the core can check fails here.
    static void assertVerifiesWithTheJwksAlone(Main main, TenantIdentifier tenant, String host, String jwt)
            throws Exception {
        String[] parts = jwt.split("\\.");
        String kid = jwtHeader(jwt).get("kid").getAsString();
        JsonObject jwk = null;
        for (var key : assertOk(call(main, tenant, "GET", "/.well-known/jwks.json", null, null, host)).json()
                .getAsJsonArray("keys")) {
            if (kid.equals(key.getAsJsonObject().get("kid").getAsString())) {
                jwk = key.getAsJsonObject();
            }
        }
        assertNotNull("no key with kid " + kid + " in the JWKS", jwk);
        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(
                new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("n").getAsString())),
                new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("e").getAsString()))));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(publicKey);
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue("the access token is not signed with the key " + kid + " that the JWKS publishes",
                signature.verify(Base64.getUrlDecoder().decode(parts[2])));
    }

    static List<String> kidsInJwks(Main main) throws IOException {
        return kidsInJwks(main, ResourceDistributor.getAppForTesting());
    }

    static List<String> kidsInJwks(Main main, TenantIdentifier tenant) throws IOException {
        return kidsInJwks(main, tenant, "localhost");
    }

    static List<String> kidsInJwks(Main main, TenantIdentifier tenant, String host) throws IOException {
        List<String> kids = new ArrayList<>();
        for (var key : assertOk(call(main, tenant, "GET", "/.well-known/jwks.json", null, null, host)).json()
                .getAsJsonArray("keys")) {
            kids.add(key.getAsJsonObject().get("kid").getAsString());
        }
        return kids;
    }

    // ---- a read replica for the tests ----------------------------------------------------------------------------
    //
    // The read-only core is normally tested on the same database as the read-write one: its connections refuse
    // writes by themselves (see the PostgreSQL plugin), which proves the same as a replica that refuses them. A
    // streaming replica can be given nevertheless, and ReadOnlyModeReplicaTest then runs against it:
    //   TEST_PG_STANDBY_HOST, TEST_PG_STANDBY_PORT: where a replica of the database of the tests listens
    // The read-only core is pointed there (see runNextProcessInReadOnlyModeOn); the read-write cores stay on the
    // primary.

    // null when the tests have no replica.
    static final String STANDBY_HOST = System.getenv("TEST_PG_STANDBY_HOST");
    static final String STANDBY_PORT = System.getenv("TEST_PG_STANDBY_PORT");

    static boolean hasStandby() {
        return STANDBY_HOST != null && !STANDBY_HOST.isEmpty() && STANDBY_PORT != null && !STANDBY_PORT.isEmpty();
    }

    // ---- SQL, through the storage of a running process --------------------------------------------------------

    static void executeSql(Main main, String... statements) throws Exception {
        executeSql(main, ResourceDistributor.getAppForTesting(), statements);
    }

    // Runs the statements on a connection to the database of the given tenant, which can be another app's.
    static void executeSql(Main main, TenantIdentifier tenant, String... statements) throws Exception {
        SQLStorage storage = (SQLStorage) StorageLayer.getStorage(tenant, main);
        storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            try (Statement statement = sqlCon.createStatement()) {
                for (String sql : statements) {
                    statement.execute(sql);
                }
            }
            storage.commitTransaction(con);
            return null;
        });
    }

    // Runs the statements on a connection of its own to the database of the tests, as a read-write core would see
    // it: for what no core does, such as taking a table away from under one.
    static void runSqlOnTheTestDatabase(String... statements) throws Exception {
        runSqlOnDatabase(DatabaseTestHelper.getCurrentTestDatabase(), statements);
    }

    static void runSqlOnDatabase(String database, String... statements) throws Exception {
        String url = "jdbc:postgresql://" + DatabaseTestHelper.getHost() + ":" + DatabaseTestHelper.getPort() + "/"
                + database;
        try (Connection con = DriverManager.getConnection(url, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword()); Statement statement = con.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    static long queryNumber(Main main, String sql) throws Exception {
        return queryNumber(main, ResourceDistributor.getAppForTesting(), sql);
    }

    static long queryNumber(Main main, TenantIdentifier tenant, String sql) throws Exception {
        SQLStorage storage = (SQLStorage) StorageLayer.getStorage(tenant, main);
        return storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            try (PreparedStatement statement = sqlCon.prepareStatement(sql)) {
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertTrue(resultSet.next());
                    return resultSet.getLong(1);
                }
            }
        });
    }

    // ---- read-only mode -----------------------------------------------------------------------------------------

    // Read-only mode, or back to read-write. The mode is read once at start, so it is set for the next process.
    static void runNextProcessInReadOnlyMode() throws Exception {
        Utils.setValueInConfig("read_only_mode", "true");
    }

    // The same, reading the given database instead of the one the read-write cores use: for a test with a replica
    // (see ReadOnlyModeReplicaTest). runNextProcessInReadWriteMode points at that one again.
    static void runNextProcessInReadOnlyModeOn(String host, String port) throws Exception {
        runNextProcessInReadOnlyMode();
        Utils.setValueInConfig("postgresql_host", "\"" + host + "\"");
        Utils.setValueInConfig("postgresql_port", port);
    }

    static void runNextProcessInReadWriteMode() throws Exception {
        Utils.setValueInConfig("read_only_mode", "false");
        Utils.setValueInConfig("postgresql_host", "\"" + DatabaseTestHelper.getHost() + "\"");
        Utils.setValueInConfig("postgresql_port", DatabaseTestHelper.getPort());
    }

    // On a replica the notifications do not arrive that cores send each other when an app or a tenant changes, so a
    // read-only core there only learns of such a change by reading its database. Off, the next core has to do the
    // same here.
    static void letTheNextCoreHearNoNotifications() throws Exception {
        Utils.setValueInConfig("cache_invalidation_notifications_enabled", "false");
    }

    // A core in read-only mode cannot write, not even where nothing else would stop it: the PostgreSQL plugin opens
    // the connections of such a core so that the database refuses their writes (see
    // ReadOnlyModeInitTest in the plugin). The read-only core of these tests connects like any other, so this is
    // that guarantee and not a role with fewer rights.
    static void assertWriteIsRefused(Main main, TenantIdentifier tenant) throws Exception {
        SQLStorage storage = (SQLStorage) StorageLayer.getStorage(tenant, main);
        StorageQueryException refused = assertThrows(StorageQueryException.class,
                () -> storage.setKeyValue(tenant, "read-only-mode-test", new KeyValueInfo("value")));
        assertTrue(String.valueOf(refused), messagesOf(refused).contains("read-only transaction"));
    }

    static void assertWriteIsRefused(Main main) throws Exception {
        assertWriteIsRefused(main, ResourceDistributor.getAppForTesting());
    }

    // Every message of the chain, outermost first: where the cause carries the text differs per path.
    static String messagesOf(Throwable throwable) {
        StringBuilder messages = new StringBuilder();
        for (Throwable t = throwable; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append(" | ");
        }
        return messages.toString();
    }
}
