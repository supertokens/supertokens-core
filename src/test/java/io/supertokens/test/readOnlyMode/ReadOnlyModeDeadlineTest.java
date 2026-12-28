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
import io.supertokens.Main;
import io.supertokens.session.accessToken.AccessToken.AccessTokenInfo;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.test.DatabaseTestHelper;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.readOnlyMode.ReadOnlyModeTestBase.Response;
import io.supertokens.utils.SemVer;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The two limits a read-only core relies on: every refresh reads the database once, within its deadline, and every
 * signing key it needs is in memory from start-up onwards. Also proves that a refresh only needs the key of the token
 * format it mints, while the JWKS needs the ordinary dynamic keys as well.
 */
public class ReadOnlyModeDeadlineTest extends ReadOnlyModeTestBase {

    // The read-only session deadline is 800 ms. Two seconds leave room for a loaded machine while still failing a
    // path that waits for a lock or for the driver's connect timeout.
    private static final long STALLED_REFRESH_LIMIT_MILLIS = 2000;
    // Requests answered from memory only: two seconds is well above their few milliseconds and still catches one that
    // goes to the database for a lock or a key.
    private static final long MEMORY_REQUEST_LIMIT_MILLIS = 2000;

    // Before 2.21: the access token is not the JWT of today, and has no key id. It is the V2 format.
    private static final SemVer CDI_OF_THE_OLDEST_ACCESS_TOKENS = SemVer.v2_14;

    private static final String KEY_TABLES_FOR_LOCK =
            "session_access_token_signing_keys, jwt_signing_keys, key_value";

    // ---- 1. a stalled database -----------------------------------------------------------------------------------

    @Test
    public void aStalledDatabaseAnswers503WithinTheDeadlineAndTheJwksAnswersFromMemory() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-stalled", false);
        stop(readWrite);

        try (TcpProxy proxy = new TcpProxy(DatabaseTestHelper.getHost(),
                Integer.parseInt(DatabaseTestHelper.getPort()))) {
            runNextProcessInReadOnlyModeOn("127.0.0.1", String.valueOf(proxy.port()));
            TestingProcess readOnly = startProcess(60);
            Main main = readOnly.getProcess();
            try {
                // Once through the proxy while it runs, so that the pool and the HTTP path are warm.
                assertEquals("OK",
                        assertOk(refresh(main, refreshTokenOf(session), null, false)).json()
                                .get("status").getAsString());
                proxy.pause();

                long start = System.nanoTime();
                Response refresh = refresh(main, refreshTokenOf(session), null, false);
                long refreshMillis = (System.nanoTime() - start) / 1_000_000;
                System.out.println("stalled database refresh: " + refreshMillis + " ms");
                assertEquals(refresh.body, 503, refresh.status);
                assertEquals("1", refresh.retryAfter);
                assertEquals(DATABASE_UNREADABLE_MESSAGE, refresh.body);
                assertTrue("refresh answered in " + refreshMillis + " ms",
                        refreshMillis < STALLED_REFRESH_LIMIT_MILLIS);

                // The signing keys were read before the core served, so the JWKS answer does not wait for the
                // database either.
                start = System.nanoTime();
                Response jwks = get(main, "/.well-known/jwks.json", null);
                long jwksMillis = (System.nanoTime() - start) / 1_000_000;
                System.out.println("stalled database JWKS: " + jwksMillis + " ms");
                assertOk(jwks);
                assertTrue(jwks.body, jwks.body.contains(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
                assertTrue("JWKS answered in " + jwksMillis + " ms",
                        jwksMillis < MEMORY_REQUEST_LIMIT_MILLIS);

                proxy.resume();
                assertEquals("OK", assertOk(refresh(main, refreshTokenOf(session), null, false)).json()
                        .get("status").getAsString());
            } finally {
                stop(readOnly);
            }
        }
    }

    @Test
    public void aDatabaseThatIsGoneAnswers503QuicklyAndWorksAgainWhenTheProxyIsBack() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-gone", false);
        stop(readWrite);

        try (TcpProxy proxy = new TcpProxy(DatabaseTestHelper.getHost(),
                Integer.parseInt(DatabaseTestHelper.getPort()))) {
            runNextProcessInReadOnlyModeOn("127.0.0.1", String.valueOf(proxy.port()));
            TestingProcess readOnly = startProcess(60);
            Main main = readOnly.getProcess();
            try {
                assertEquals("OK",
                        assertOk(refresh(main, refreshTokenOf(session), null, false)).json()
                                .get("status").getAsString());
                // The listening socket and the open connections go away together: a database that is gone cannot
                // answer on a connection that was opened before.
                proxy.closeListenerAndDropConnections();

                long start = System.nanoTime();
                Response refresh = refresh(main, refreshTokenOf(session), null, false);
                long refreshMillis = (System.nanoTime() - start) / 1_000_000;
                System.out.println("gone database refresh: " + refreshMillis + " ms");
                assertEquals(refresh.body, 503, refresh.status);
                assertEquals("1", refresh.retryAfter);
                assertEquals(DATABASE_UNREADABLE_MESSAGE, refresh.body);
                assertTrue("refresh answered in " + refreshMillis + " ms",
                        refreshMillis < STALLED_REFRESH_LIMIT_MILLIS);

                // Let the connections the pool still holds be idle for longer than Hikari's 500 ms window in
                // which it hands a connection out without validating it. Dead ones are then noticed and replaced
                // on the next borrow.
                Thread.sleep(600);
                proxy.reopen();
                // The first request after the proxy is back can still meet a connection the pool has not replaced
                // yet, so the refresh is asked for until the pool is whole again.
                assertTrue("no refresh answered 200 after the database was back", await(() ->
                        refresh(main, refreshTokenOf(session), null, false).status == 200));
                assertEquals("OK", assertOk(refresh(main, refreshTokenOf(session), null, false)).json()
                        .get("status").getAsString());
            } finally {
                stop(readOnly);
            }
        }
    }

    // ---- 2. only the key of the token format ---------------------------------------------------------------------

    @Test
    public void aRefreshNeedsOnlyTheKeyOfTheTokenFormatItMintsWhileTheJwksNeedsTheDynamicKeys() throws Exception {
        TestingProcess readWrite = startProcess();
        Main readWriteMain = readWrite.getProcess();
        JsonObject dynamicSession = createSession(readWriteMain, "user-dynamic", false);
        JsonObject staticSession = createSessionWithStaticKey(readWriteMain, "user-static");
        JsonObject oldestSession = assertOk(post(readWriteMain, "/recipe/session",
                createSessionBody("user-oldest", false), CDI_OF_THE_OLDEST_ACCESS_TOKENS)).json();
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess(1);
        Main main = readOnly.getProcess();
        String staticToken;
        String dynamicToken;
        try {
            // The ordinary dynamic keys are gone from the database while the core runs. The caches are emptied so
            // that the job reads both caches from the database again, which makes the core see that they are gone.
            runSqlOnTheTestDatabase("DELETE FROM session_access_token_signing_keys");
            SigningKeys.getInstance(main).clearCachesForTesting();
            assertTrue("the core did not read its keys from the database again", await(() ->
                    refreshWithStaticKey(main, refreshTokenOf(staticSession)).status == 200
                            && get(main, "/.well-known/jwks.json", null).status == 503));

            // A static-key session is signed with the static JWT key, which is in another table.
            JsonObject refreshedStatic = assertOk(refreshWithStaticKey(main,
                    refreshTokenOf(staticSession))).json();
            staticToken = accessTokenOf(refreshedStatic);
            assertEquals("OK", refreshedStatic.get("status").getAsString());
            assertTrue(jwtHeader(staticToken).get("kid").getAsString().startsWith("s-"));
            assertEquals("{\"v\":1}", jwtPayload(staticToken).get(AccessTokenInfo.DEGRADED_CLAIM).toString());

            // A dynamic JWT session is signed with the key of read-only mode, which is in key_value.
            JsonObject refreshedDynamic = assertOk(refresh(main, refreshTokenOf(dynamicSession), null, false))
                    .json();
            dynamicToken = accessTokenOf(refreshedDynamic);
            assertEquals("OK", refreshedDynamic.get("status").getAsString());
            String dynamicKid = jwtHeader(dynamicToken).get("kid").getAsString();
            assertTrue(dynamicKid, dynamicKid.startsWith(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
            assertEquals("{\"v\":1}", jwtPayload(dynamicToken).get(AccessTokenInfo.DEGRADED_CLAIM).toString());

            // The JWKS publishes the ordinary dynamic keys as well, so without them it is a retry and not an
            // answer with fewer keys (tokens that read-write cores sign have to stay verifiable).
            Response jwks = get(main, "/.well-known/jwks.json", null);
            assertEquals(jwks.body, 503, jwks.status);
            assertEquals("5", jwks.retryAfter);

            // The two oldest token formats (V1 and V2) with the dynamic key are signed with the ordinary dynamic
            // key, which is the one that is gone. The oldest format reachable through the APIs is V2.
            JsonObject oldestRequest = new JsonObject();
            oldestRequest.addProperty("refreshToken", refreshTokenOf(oldestSession));
            oldestRequest.addProperty("enableAntiCsrf", false);
            Response oldest = post(main, "/recipe/session/refresh", oldestRequest,
                    CDI_OF_THE_OLDEST_ACCESS_TOKENS);
            assertEquals(oldest.body, 503, oldest.status);
            assertEquals("5", oldest.retryAfter);
            assertTrue(oldest.body, oldest.body.contains("no access token signing key"));
        } finally {
            stop(readOnly);
        }

        // Both tokens verify on a read-write core, whose database now has a newly created dynamic key.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        Main readWriteAgain = backToReadWrite.getProcess();
        try {
            assertEquals("OK", assertOk(verify(readWriteAgain, staticToken, null, false, true)).json()
                    .get("status").getAsString());
            assertEquals("OK", assertOk(verify(readWriteAgain, dynamicToken, null, false, true)).json()
                    .get("status").getAsString());
        } finally {
            stop(backToReadWrite);
        }
    }

    // ---- 3. right after the start -------------------------------------------------------------------------------

    @Test
    public void theFirstRequestsAfterTheStartAnswerEvenWhileTheSigningKeyTablesAreLocked() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject dynamicSession = createSession(readWrite.getProcess(), "user-first-dynamic", false);
        JsonObject staticSession = createSessionWithStaticKey(readWrite.getProcess(), "user-first-static");
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess(60);
        Main main = readOnly.getProcess();
        try {
            // No request was made to this core yet: the keys can only come from the caches start-up loaded.
            Connection lock = lockSigningKeyTables();
            try {
                assertMemoryAnswer(200, "first dynamic-key refresh",
                        () -> refresh(main, refreshTokenOf(dynamicSession), null, false));
                assertMemoryAnswer(200, "first static-key refresh",
                        () -> refreshWithStaticKey(main, refreshTokenOf(staticSession)));
                Response jwks = assertMemoryAnswer(200, "first JWKS",
                        () -> get(main, "/.well-known/jwks.json", null));
                assertTrue(jwks.body, jwks.body.contains(ReadOnlyModeSigningKey.KEY_ID_PREFIX));
            } finally {
                unlock(lock);
            }
        } finally {
            stop(readOnly);
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private interface Answer {
        Response get() throws Exception;
    }

    private static Response assertMemoryAnswer(int expectedStatus, String what, Answer answer) throws Exception {
        long start = System.nanoTime();
        Response response = answer.get();
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        assertEquals(what + ": " + response.body, expectedStatus, response.status);
        assertTrue(what + " took " + elapsed + " ms", elapsed < MEMORY_REQUEST_LIMIT_MILLIS);
        return response;
    }

    private static Connection lockSigningKeyTables() throws Exception {
        String url = "jdbc:postgresql://" + DatabaseTestHelper.getHost() + ":" + DatabaseTestHelper.getPort() + "/"
                + DatabaseTestHelper.getCurrentTestDatabase();
        Connection connection = DriverManager.getConnection(url, DatabaseTestHelper.getUser(),
                DatabaseTestHelper.getPassword());
        try {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("LOCK TABLE " + KEY_TABLES_FOR_LOCK + " IN ACCESS EXCLUSIVE MODE");
            }
            return connection;
        } catch (Exception e) {
            // The lock is held by a connection of its own: it must not stay held because the lock statement failed.
            connection.close();
            throw e;
        }
    }

    private static void unlock(Connection connection) throws Exception {
        try {
            connection.rollback();
        } finally {
            connection.close();
        }
    }

    private interface Check {
        boolean holds() throws Exception;
    }

    private static boolean await(Check condition) throws Exception {
        for (int attempt = 0; attempt < 200; attempt++) {
            if (condition.holds()) {
                return true;
            }
            Thread.sleep(100);
        }
        return condition.holds();
    }

    // A TCP proxy in front of the test database. While paused it forwards no bytes in either direction, so the
    // connections the core already holds stall like those to a database that does not answer. Closing the listener
    // and dropping the open connections makes the database gone at the address the core was configured with.
    private static final class TcpProxy implements AutoCloseable {
        private final String targetHost;
        private final int targetPort;
        private final InetAddress listenAddress;
        private final Object gate = new Object();
        private final Object socketsLock = new Object();
        private final List<Socket> sockets = new ArrayList<>();
        private volatile boolean paused;
        private volatile boolean closed;
        private volatile ServerSocket serverSocket;
        private int listenPort;

        TcpProxy(String targetHost, int targetPort) throws IOException {
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.listenAddress = InetAddress.getByName("127.0.0.1");
            bind(0);
        }

        private void bind(int port) throws IOException {
            ServerSocket listener = new ServerSocket();
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(listenAddress, port));
            serverSocket = listener;
            listenPort = listener.getLocalPort();
            Thread acceptor = new Thread(() -> acceptLoop(listener), "tcp-proxy-accept-" + listenPort);
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return listenPort;
        }

        void pause() {
            synchronized (gate) {
                paused = true;
            }
        }

        void resume() {
            synchronized (gate) {
                paused = false;
                gate.notifyAll();
            }
        }

        void closeListenerAndDropConnections() {
            ServerSocket listener = serverSocket;
            serverSocket = null;
            closeQuietly(listener);
            List<Socket> toClose;
            synchronized (socketsLock) {
                toClose = new ArrayList<>(sockets);
                sockets.clear();
            }
            for (Socket socket : toClose) {
                closeQuietly(socket);
            }
        }

        void reopen() throws IOException {
            if (serverSocket != null) {
                throw new IllegalStateException("the proxy is still listening");
            }
            bind(listenPort);
        }

        @Override
        public void close() {
            synchronized (gate) {
                paused = false;
                closed = true;
                gate.notifyAll();
            }
            closeListenerAndDropConnections();
        }

        private void acceptLoop(ServerSocket listener) {
            while (true) {
                Socket client;
                try {
                    client = listener.accept();
                } catch (IOException e) {
                    return;
                }
                Socket server;
                try {
                    server = new Socket();
                    server.connect(new InetSocketAddress(targetHost, targetPort), 5000);
                } catch (IOException e) {
                    closeQuietly(client);
                    continue;
                }
                InputStream clientIn;
                OutputStream serverOut;
                InputStream serverIn;
                OutputStream clientOut;
                try {
                    clientIn = client.getInputStream();
                    serverOut = server.getOutputStream();
                    serverIn = server.getInputStream();
                    clientOut = client.getOutputStream();
                } catch (IOException e) {
                    closeQuietly(client);
                    closeQuietly(server);
                    continue;
                }
                synchronized (socketsLock) {
                    if (listener.isClosed()) {
                        closeQuietly(client);
                        closeQuietly(server);
                        return;
                    }
                    sockets.add(client);
                    sockets.add(server);
                }
                startPump(client, server, clientIn, serverOut, "c2s");
                startPump(server, client, serverIn, clientOut, "s2c");
            }
        }

        private void startPump(Socket from, Socket to, InputStream in, OutputStream out, String direction) {
            Thread pump = new Thread(() -> pump(from, to, in, out), "tcp-proxy-" + direction + "-" + listenPort);
            pump.setDaemon(true);
            pump.start();
        }

        private void pump(Socket from, Socket to, InputStream in, OutputStream out) {
            byte[] buffer = new byte[8192];
            try {
                while (true) {
                    int read = in.read(buffer);
                    if (read == -1) {
                        return;
                    }
                    synchronized (gate) {
                        while (paused && !closed) {
                            try {
                                gate.wait();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                        if (closed) {
                            return;
                        }
                    }
                    // Written outside the gate: a write can block on a peer that stopped reading, and pause(),
                    // resume() and close() must not wait behind it.
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (IOException ignored) {
                // the tests close sockets from under the proxy; both sides are closed below either way
            } finally {
                closeQuietly(from);
                closeQuietly(to);
                synchronized (socketsLock) {
                    sockets.remove(from);
                    sockets.remove(to);
                }
            }
        }

        private static void closeQuietly(AutoCloseable closeable) {
            if (closeable == null) {
                return;
            }
            try {
                closeable.close();
            } catch (Exception ignored) {
                // nothing more can be done for a socket or listener that is being taken away
            }
        }
    }
}
