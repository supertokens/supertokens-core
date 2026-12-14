/*
 *    Copyright (c) 2020, VRAI Labs and/or its affiliates. All rights reserved.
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

package io.supertokens.test;

import com.google.gson.JsonObject;
import io.supertokens.ProcessState;
import io.supertokens.ProcessState.EventAndException;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.config.Config;
import io.supertokens.exceptions.QuitProgramException;
import io.supertokens.httpRequest.HttpRequest;
import io.supertokens.httpRequest.HttpResponseException;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.httpRequest.HttpRequestForTesting;
import io.supertokens.utils.SemVer;
import io.supertokens.webserver.InputParser;
import io.supertokens.webserver.RecipeRouter;
import io.supertokens.webserver.Webserver;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * TODO:
 * - Give unsupported version and make sure it fails
 * - Give all supported versions and make sure it passes
 * - Give no version and makes sure it treats it as 1.0
 * - Recipe Router tests
 * - Initialise two routes with the same path, different RID and query each and check that routing is happening
 * properly (for all HTTP methods).
 * - Use RecipeRouter in a way that the sub routes have different paths. This should throw an error
 */

public class WebserverTest extends Mockito {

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
    public void testHttp2AndHttp11OnSamePort() throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            int port = Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());
            URI uri = URI.create("http://localhost:" + port + "/apiversion");
            for (HttpClient.Version protocol : HttpClient.Version.values()) {
                try (HttpClient client = HttpClient.newBuilder().version(protocol).build()) {
                    var request = java.net.http.HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build();
                    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(protocol, response.version()); // Do not accept a silent fallback to HTTP/1.1.
                    assertEquals(200, response.statusCode());
                    assertTrue(response.body().contains("\"versions\""));
                }
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testHttp2MultiplexesConcurrentRequestsOnSharedConnection() throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            int port = Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());

            CountDownLatch bothInHandler = new CountDownLatch(2);
            Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
                private static final long serialVersionUID = 1L;

                @Override
                public String getPath() {
                    return "/test-h2-mux";
                }

                @Override
                protected boolean checkAPIKey(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected boolean versionNeeded(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                        throws IOException, ServletException {
                    bothInHandler.countDown();
                    try {
                        if (!bothInHandler.await(5, TimeUnit.SECONDS)) {
                            sendTextResponse(500, "requests did not overlap", resp);
                            return;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        sendTextResponse(500, "interrupted", resp);
                        return;
                    }
                    sendTextResponse(200, req.getParameter("id") + ":" + req.getRemotePort(), resp);
                }
            });

            try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build()) {
                // Warm up the h2c upgrade so subsequent async requests multiplex on the cached HTTP/2 connection.
                var warmupReq = java.net.http.HttpRequest
                        .newBuilder(URI.create("http://localhost:" + port + "/apiversion"))
                        .timeout(Duration.ofSeconds(5))
                        .build();
                var warmupResp = client.send(warmupReq, HttpResponse.BodyHandlers.ofString());
                assertEquals(HttpClient.Version.HTTP_2, warmupResp.version());
                assertEquals(200, warmupResp.statusCode());

                var reqA = java.net.http.HttpRequest
                        .newBuilder(URI.create("http://localhost:" + port + "/test-h2-mux?id=a"))
                        .timeout(Duration.ofSeconds(5))
                        .build();
                var reqB = java.net.http.HttpRequest
                        .newBuilder(URI.create("http://localhost:" + port + "/test-h2-mux?id=b"))
                        .timeout(Duration.ofSeconds(5))
                        .build();

                CompletableFuture<HttpResponse<String>> futA =
                        client.sendAsync(reqA, HttpResponse.BodyHandlers.ofString());
                CompletableFuture<HttpResponse<String>> futB =
                        client.sendAsync(reqB, HttpResponse.BodyHandlers.ofString());

                HttpResponse<String> respA = futA.get(10, TimeUnit.SECONDS);
                HttpResponse<String> respB = futB.get(10, TimeUnit.SECONDS);

                assertEquals(HttpClient.Version.HTTP_2, respA.version());
                assertEquals(HttpClient.Version.HTTP_2, respB.version());
                assertEquals(200, respA.statusCode());
                assertEquals(200, respB.statusCode());
                assertTrue("unexpected body A: " + respA.body(), respA.body().startsWith("a:"));
                assertTrue("unexpected body B: " + respB.body(), respB.body().startsWith("b:"));
                assertEquals("both overlapped requests must share one TCP connection",
                        respA.body().substring(2), respB.body().substring(2));
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    // A default java.net.http.HttpClient offers the h2c upgrade on the first request of every connection, POSTs
    // included. Tomcat would buffer the body of an upgraded request up to maxSavePostSize (4 KB) and answer 413
    // above it, so requests with a body must be served over HTTP/1.1 instead.
    @Test
    public void testLargePostWithH2cUpgradeOfferIsServed() throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            int port = Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());
            Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
                private static final long serialVersionUID = 1L;

                @Override
                public String getPath() {
                    return "/test-h2c-body";
                }

                @Override
                protected boolean checkAPIKey(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected boolean versionNeeded(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                        throws IOException, ServletException {
                    sendTextResponse(200, "read " + req.getInputStream().readAllBytes().length, resp);
                }
            });

            for (HttpClient.Version protocol : HttpClient.Version.values()) {
                // A fresh client per request, so each request is the first one on a new connection.
                try (HttpClient client = HttpClient.newBuilder().version(protocol).build()) {
                    String body = "x".repeat(8000);
                    var request = java.net.http.HttpRequest
                            .newBuilder(URI.create("http://localhost:" + port + "/test-h2c-body"))
                            .timeout(Duration.ofSeconds(10))
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals("8 KB POST over " + protocol, 200, response.statusCode());
                    assertEquals("read 8000", response.body().trim());
                }
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    // Tomcat's Http2Protocol executes only 20 streams per connection by default and queues the rest inside the
    // connection, however large the pool is. Every stream a connection may open must be able to get a pool thread.
    @Test
    public void testHttp2ConnectionUsesWholeServerPool() throws Exception {
        int poolSize = 30;
        int concurrentRequests = 25; // above Tomcat's default of 20 executing streams per connection
        Utils.setValueInConfig("max_server_pool_size", poolSize + "");
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            int port = Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());

            CountDownLatch allInHandler = new CountDownLatch(concurrentRequests);
            Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
                private static final long serialVersionUID = 1L;

                @Override
                public String getPath() {
                    return "/test-h2-pool";
                }

                @Override
                protected boolean checkAPIKey(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected boolean versionNeeded(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                        throws IOException, ServletException {
                    allInHandler.countDown();
                    try {
                        if (!allInHandler.await(5, TimeUnit.SECONDS)) {
                            sendTextResponse(500, "requests did not all run at once", resp);
                            return;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        sendTextResponse(500, "interrupted", resp);
                        return;
                    }
                    sendTextResponse(200, "" + req.getRemotePort(), resp);
                }
            });

            try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build()) {
                var warmupReq = java.net.http.HttpRequest
                        .newBuilder(URI.create("http://localhost:" + port + "/apiversion"))
                        .timeout(Duration.ofSeconds(5))
                        .build();
                assertEquals(HttpClient.Version.HTTP_2,
                        client.send(warmupReq, HttpResponse.BodyHandlers.ofString()).version());

                List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
                for (int i = 0; i < concurrentRequests; i++) {
                    var req = java.net.http.HttpRequest
                            .newBuilder(URI.create("http://localhost:" + port + "/test-h2-pool?i=" + i))
                            .timeout(Duration.ofSeconds(10))
                            .build();
                    futures.add(client.sendAsync(req, HttpResponse.BodyHandlers.ofString()));
                }
                String remotePort = null;
                for (CompletableFuture<HttpResponse<String>> future : futures) {
                    HttpResponse<String> response = future.get(15, TimeUnit.SECONDS);
                    assertEquals(HttpClient.Version.HTTP_2, response.version());
                    assertEquals(response.body(), 200, response.statusCode());
                    if (remotePort == null) {
                        remotePort = response.body();
                    }
                    assertEquals("all requests must share one TCP connection", remotePort, response.body());
                }
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testHttp2OnAdminPort() throws Exception {
        int adminPort = TestingProcessManager.getFreePort();
        Utils.setValueInConfig("admin_port", adminPort + "");
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            URI uri = URI.create("http://localhost:" + adminPort + "/hello");
            for (HttpClient.Version protocol : HttpClient.Version.values()) {
                try (HttpClient client = HttpClient.newBuilder().version(protocol).build()) {
                    var request = java.net.http.HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build();
                    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(protocol, response.version());
                    assertEquals(200, response.statusCode());
                }
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    // Over HTTP/2 a request starts running on a pool thread as soon as its headers arrive, and its body is read off
    // the connection by a separate task. As many requests as the pool has threads, all waiting for a body that
    // trails their headers (as a proxy streaming a client's body sends it), must still be served promptly.
    @Test
    public void testHttp2RequestsWaitingForBodiesDoNotStallServer() throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            int port = Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());
            int poolSize = Config.getBaseConfig(process.getProcess()).getMaxThreadPoolSize();
            Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
                private static final long serialVersionUID = 1L;

                @Override
                public String getPath() {
                    return "/test-h2-trailing-body";
                }

                @Override
                protected boolean checkAPIKey(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected boolean versionNeeded(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                        throws IOException, ServletException {
                    sendTextResponse(200, "read " + req.getInputStream().readAllBytes().length, resp);
                }
            });

            try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build()) {
                var warmupReq = java.net.http.HttpRequest
                        .newBuilder(URI.create("http://localhost:" + port + "/apiversion"))
                        .timeout(Duration.ofSeconds(5))
                        .build();
                assertEquals(HttpClient.Version.HTTP_2,
                        client.send(warmupReq, HttpResponse.BodyHandlers.ofString()).version());

                long start = System.currentTimeMillis();
                List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
                for (int i = 0; i < poolSize; i++) {
                    var req = java.net.http.HttpRequest
                            .newBuilder(URI.create("http://localhost:" + port + "/test-h2-trailing-body"))
                            .timeout(Duration.ofSeconds(40))
                            .POST(bodyAfterDelay("{\"i\":" + i + "}", 300))
                            .build();
                    futures.add(client.sendAsync(req, HttpResponse.BodyHandlers.ofString()));
                }
                for (CompletableFuture<HttpResponse<String>> future : futures) {
                    HttpResponse<String> response = future.get(45, TimeUnit.SECONDS);
                    assertEquals(HttpClient.Version.HTTP_2, response.version());
                    assertEquals(response.body(), 200, response.statusCode());
                    assertTrue(response.body(), response.body().startsWith("read "));
                }
                long elapsed = System.currentTimeMillis() - start;
                assertTrue(poolSize + " HTTP/2 POSTs whose bodies trail their headers took " + elapsed + " ms",
                        elapsed < 5000);
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    // A body that the client sends some time after the request headers.
    private static java.net.http.HttpRequest.BodyPublisher bodyAfterDelay(String body, long delayMs) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return new java.net.http.HttpRequest.BodyPublisher() {
            @Override
            public long contentLength() {
                return bytes.length;
            }

            @Override
            public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                subscriber.onSubscribe(new Flow.Subscription() {
                    private boolean sent = false;

                    @Override
                    public synchronized void request(long n) {
                        if (sent) {
                            return;
                        }
                        sent = true;
                        CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS).execute(() -> {
                            subscriber.onNext(ByteBuffer.wrap(bytes));
                            subscriber.onComplete();
                        });
                    }

                    @Override
                    public void cancel() {
                    }
                });
            }
        };
    }

    // A malformed request that offers the h2c upgrade must get the same 400 as without the offer, not a dropped
    // connection.
    @Test
    public void testDuplicateContentLengthWithH2cUpgradeOfferGets400() throws Exception {
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            int port = Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());
            String plain = rawStatusLine(port, "POST /hello HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Length: 2\r\nContent-Length: 2\r\n\r\nab");
            String withUpgradeOffer = rawStatusLine(port, "POST /hello HTTP/1.1\r\nHost: localhost\r\n"
                    + "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n"
                    + "HTTP2-Settings: AAMAAABkAARAAAAAAAIAAAAA\r\n"
                    + "Content-Length: 2\r\nContent-Length: 2\r\n\r\nab");
            assertTrue(plain, plain.startsWith("HTTP/1.1 400"));
            assertTrue("with the h2c upgrade offer: [" + withUpgradeOffer + "]",
                    withUpgradeOffer.startsWith("HTTP/1.1 400"));
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    // HTTP/2 streams run on a pool of their own, so the per-CUD cap must judge saturation per pool: a request is
    // capped only while the pool it runs on has fewer free threads than the reserve, whatever the other pool holds.
    @Test
    public void testConcurrencyCapMeasuresSaturationPerPool() throws Exception {
        Utils.setValueInConfig("max_server_pool_size", "10");
        Utils.setValueInConfig("concurrency_cap_reserved_pool_percent", "25"); // capped above 8 in flight
        Utils.setValueInConfig("max_concurrent_requests_per_cud", "2");
        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            int port = Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());
            AtomicInteger inHandler = new AtomicInteger();
            Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
                private static final long serialVersionUID = 1L;

                @Override
                public String getPath() {
                    return "/test-h2-cap";
                }

                @Override
                protected boolean checkAPIKey(HttpServletRequest req) {
                    return true;
                }

                @Override
                protected boolean versionNeeded(HttpServletRequest req) {
                    return false;
                }

                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                        throws IOException, ServletException {
                    if (!"fast".equals(req.getParameter("mode"))) {
                        inHandler.incrementAndGet();
                        try {
                            release.await(20, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    sendTextResponse(200, req.getProtocol(), resp);
                }
            });

            URI slow = URI.create("http://localhost:" + port + "/test-h2-cap?mode=slow");
            URI fast = URI.create("http://localhost:" + port + "/test-h2-cap?mode=fast");
            List<CompletableFuture<HttpResponse<String>>> held = new ArrayList<>();
            try (HttpClient h1 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
                 HttpClient h2 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build()) {
                assertEquals(HttpClient.Version.HTTP_2, h2.send(java.net.http.HttpRequest.newBuilder(
                                URI.create("http://localhost:" + port + "/apiversion")).build(),
                        HttpResponse.BodyHandlers.ofString()).version());

                // 5 of the 10 HTTP/1.1 threads and 3 of the 10 HTTP/2 stream threads are busy
                holdRequests(h1, slow, 5, held, inHandler, 5);
                holdRequests(h2, slow, 3, held, inHandler, 8);
                HttpResponse<String> response = h2.send(java.net.http.HttpRequest.newBuilder(fast)
                        .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(HttpClient.Version.HTTP_2, response.version());
                assertEquals("neither pool is saturated: " + response.body(), 200, response.statusCode());

                // 8 of the 10 HTTP/2 stream threads are busy: the next is capped over HTTP/2, not over HTTP/1.1
                holdRequests(h2, slow, 5, held, inHandler, 13);
                response = h2.send(java.net.http.HttpRequest.newBuilder(fast)
                        .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(HttpClient.Version.HTTP_2, response.version());
                assertEquals(response.body(), 429, response.statusCode());
                response = h1.send(java.net.http.HttpRequest.newBuilder(fast)
                        .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(HttpClient.Version.HTTP_1_1, response.version());
                assertEquals("the HTTP/1.1 pool is not saturated: " + response.body(), 200, response.statusCode());

                release.countDown();
                for (CompletableFuture<HttpResponse<String>> future : held) {
                    assertEquals(200, future.get(30, TimeUnit.SECONDS).statusCode());
                }
            }
        } finally {
            release.countDown();
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    // Sends count requests that block in the handler, and waits until inHandler reaches expectedInHandler.
    private static void holdRequests(HttpClient client, URI uri, int count,
                                     List<CompletableFuture<HttpResponse<String>>> held, AtomicInteger inHandler,
                                     int expectedInHandler) throws InterruptedException {
        for (int i = 0; i < count; i++) {
            held.add(client.sendAsync(java.net.http.HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .build(), HttpResponse.BodyHandlers.ofString()));
        }
        long deadline = System.currentTimeMillis() + 15000;
        while (inHandler.get() < expectedInHandler && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(expectedInHandler, inHandler.get());
    }

    // Sends a raw request and returns the first line of the response, or "" if the connection closes without one.
    private static String rawStatusLine(int port, String request) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            try {
                int n;
                while (!received.toString(StandardCharsets.ISO_8859_1).contains("\r\n")
                        && (n = socket.getInputStream().read(buffer)) > 0) {
                    received.write(buffer, 0, n);
                }
            } catch (SocketTimeoutException | SocketException e) {
                // the connection was closed or reset without a response
            }
            String response = received.toString(StandardCharsets.ISO_8859_1);
            int end = response.indexOf("\r\n");
            return end < 0 ? response : response.substring(0, end);
        }
    }

    // Initialise two routes with the same path, different RID and query each and check that routing is happening
    // * properly (for all HTTP methods).
    @Test
    public void testInitializeTwoRoutesAndCheckRouting() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        String recipe_1 = "Recipe1";
        String recipe_2 = "Recipe2";

        Webserver.getInstance(process.getProcess()).addAPI(getRecipeRouter(process, recipe_1, recipe_2));

        // Responses when no recipe is given
        {
            // get request
            String response = HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new HashMap<>(), 1000, 1000, null,
                    SemVer.v2_7.get(), "");
            assertEquals("get request from Recipe1", response);

            // post request
            response = HttpRequestForTesting.sendJsonPOSTRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), "");
            assertEquals("post request from Recipe1", response);

            // put request
            response = HttpRequestForTesting.sendJsonPUTRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), "");
            assertEquals("put request from Recipe1", response);

            // delete request
            response = HttpRequestForTesting.sendJsonDELETERequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), "");
            assertEquals("delete request from Recipe1", response);

        }

        // Responses from recipe 1
        {
            // get request
            String response = HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new HashMap<>(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_1);
            assertEquals("get request from Recipe1", response);

            // post request
            response = HttpRequestForTesting.sendJsonPOSTRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_1);
            assertEquals("post request from Recipe1", response);

            // put request
            response = HttpRequestForTesting.sendJsonPUTRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_1);
            assertEquals("put request from Recipe1", response);

            // delete request
            response = HttpRequestForTesting.sendJsonDELETERequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_1);
            assertEquals("delete request from Recipe1", response);

        }

        // recipe2 requests
        {
            String response = HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new HashMap<>(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_2);
            assertEquals("get request from Recipe2", response);

            response = HttpRequestForTesting.sendJsonPOSTRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_2);
            assertEquals("post request from Recipe2", response);

            response = HttpRequestForTesting.sendJsonPUTRequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_2);
            assertEquals("put request from Recipe2", response);

            response = HttpRequestForTesting.sendJsonDELETERequest(process.getProcess(), "",
                    "http://localhost:3567/testRecipe", new JsonObject(), 1000, 1000, null,
                    SemVer.v2_7.get(), recipe_2);
            assertEquals("delete request from Recipe2", response);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // Use RecipeRouter in a way that the sub routes have different paths. This should throw an error
    @Test
    public void testRecipeRouterWhereSubRoutesHaveDifferentPaths() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
        String recipe_1 = "Recipe1";
        String recipe_2 = "Recipe2";

        try {
            Webserver.getInstance(process.getProcess())
                    .addAPI(new RecipeRouter(process.getProcess(), new WebserverAPI(process.getProcess(), recipe_1) {
                        private static final long serialVersionUID = -4495971833448004599L;

                        @Override
                        public String getPath() {
                            return "/testRecipe/recipe1";
                        }
                    }, new WebserverAPI(process.getProcess(), recipe_2) {
                        private static final long serialVersionUID = -4495971833448004599L;

                        @Override
                        public String getPath() {
                            return "/testRecipe/recipe2";
                        }
                    }));
            throw new Exception("Should not come here");
        } catch (Exception e) {
            assertEquals("All APIs given to router do not have the same path", e.getMessage());
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // * - Give all supported versions and make sure it passes
// * - Give no version and makes sure it treats it as 1.0
    @Test
    public void testVersionSupport() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
            private static final long serialVersionUID = -1495165001457526749L;

            @Override
            public String getPath() {
                return "/testSupportedVersions";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                    throws IOException, ServletException {
                if (WebserverAPI.supportedVersions.contains(super.getVersionFromRequest(req))) {
                    sendTextResponse(200, "version supported", resp);
                } else {
                    sendTextResponse(500, "should not come here", resp);
                }
            }
        });

        SemVer[] supportedVersions = new SemVer[WebserverAPI.supportedVersions.size()];
        supportedVersions = WebserverAPI.supportedVersions.toArray(supportedVersions);
        for (int i = 0; i < supportedVersions.length; i++) {
            String response = HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                    "http://localhost:3567/testSupportedVersions", null, 1000, 1000, null,
                    supportedVersions[i].get(), "");
            assertEquals(response, "version supported");
        }

        String unsupportedCdiVersion = "234243";
        try {
            HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                    "http://localhost:3567/testSupportedVersions", null, 1000, 1000, null, unsupportedCdiVersion, "");
            fail();
        } catch (io.supertokens.test.httpRequest.HttpResponseException e) {
            assertEquals(e.getMessage(),
                    "Http error. Status Code: 400. Message: cdi-version " + unsupportedCdiVersion + " not supported");
        }

    }

    // * - Give a cdi-version that is not in a valid version format and make sure it results in a
    // 400 (it used to surface as a 500 from the SemVer constructor)
    @Test
    public void testInvalidVersionFormat() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        for (String invalidCdiVersion : new String[]{"abc", "2.x", "1..0", "2,7"}) {
            try {
                HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                        "http://localhost:3567/hello", null, 1000, 1000, null, invalidCdiVersion, "");
                fail();
            } catch (io.supertokens.test.httpRequest.HttpResponseException e) {
                assertEquals("Http error. Status Code: 400. Message: cdi-version header is invalid",
                        e.getMessage());
            }
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    // * - Give no version and makes sure it treats it as the latest
    @Test
    public void testNoVersionGiven() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
            private static final long serialVersionUID = 2132771458741821984L;

            @Override
            public String getPath() {
                return "/defaultVersion";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                    throws IOException, ServletException {
                sendTextResponse(200, super.getVersionFromRequest(req).get(), resp);
            }
        });

        String response = HttpRequestForTesting.sendGETRequest(process.getProcess(), "",
                "http://localhost:3567/defaultVersion", null, 1000, 1000, null, null, "");
        assertEquals(response, Utils.getCdiVersionStringLatestForTests());
    }

    @Test
    public void testInvalidJSONBadInput() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
            private static final long serialVersionUID = -2958203940142199528L;

            @Override
            public String getPath() {
                return "/testJsonInput";
            }

            @Override
            public void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {

                InputParser.parseJsonObjectOrThrowError(req);
                sendTextResponse(200, "validJsonBody", resp);
            }

        });

        try {
            HttpRequest.sendJsonPOSTRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/testJsonInput", null, 1000,
                    1000, null);
            fail();
        } catch (HttpResponseException e) {
            assertEquals("Http error. Status Code: 400. Message: Invalid Json Input", e.getMessage());
            assertEquals(e.statusCode, 400);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testValidJsonInput() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
            private static final long serialVersionUID = -8747880939332229452L;

            @Override
            public String getPath() {
                return "/validJsonInput";
            }

            @Override
            public void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {

                InputParser.parseJsonObjectOrThrowError(req);
                sendTextResponse(200, "validJsonBody", resp);
            }

        });

        String response = HttpRequest.sendJsonPOSTRequest(process.getProcess(), "",
                "http://localhost:" + HttpRequestForTesting.corePort + "/validJsonInput", new JsonObject(), 1000, 1000, null);
        assertEquals(response, "validJsonBody");

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));

    }

    @Test
    public void testInvalidGetInput() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
            private static final long serialVersionUID = -2308640253232482194L;

            @Override
            public String getPath() {
                return "/invalidGetInput";
            }

            @Override
            public void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {

                InputParser.getQueryParamOrThrowError(req, "key", false);
                sendTextResponse(200, "validGetInput", resp);
            }

        });

        // null in parameter field
        try {
            HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/invalidGetInput", null, 1000,
                    1000, null);
            fail();
        } catch (HttpResponseException e) {
            assertEquals(e.getMessage(),
                    "Http error. Status Code: 400. Message: Field name 'key' is missing in GET request");
            assertEquals(e.statusCode, 400);
        }

        // typo in params field/missing field
        HashMap<String, String> map = new HashMap<>();
        map.put("keyy", "value");

        try {
            HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/invalidGetInput", map, 1000,
                    1000, null);
            fail();
        } catch (HttpResponseException e) {
            assertEquals(e.statusCode, 400);
            assertEquals(e.getMessage(),
                    "Http error. Status Code: 400. Message: Field name 'key' is missing in GET request");
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void testValidGetInput() throws Exception {
        String[] args = {"../"};

        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {
            private static final long serialVersionUID = 2225187160606405264L;

            @Override
            public String getPath() {
                return "/validInput";
            }

            @Override
            public void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {

                InputParser.getQueryParamOrThrowError(req, "key", false);
                sendTextResponse(200, "validGetInput", resp);
            }
        });
        HashMap<String, String> map = new HashMap<>();
        map.put("key", "value");
        String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/validInput", map,
                1000, 1000, null);
        assertEquals(response, "validGetInput");

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void serverHello() throws InterruptedException, IOException, HttpResponseException {
        hello("localhost", "" + TestingProcessManager.getFreePort());
    }

    @Test
    public void serverHelloWithoutDB() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        String hostName = "localhost";
        String port = "" + HttpRequestForTesting.corePort;

        StorageLayer.getStorage(process.getProcess()).setStorageLayerEnabled(false);
        try {

            try {
                HttpRequest.sendGETRequest(process.getProcess(), "", "http://" + hostName + ":" + port + "/hello", null,
                        1000, 1000, null);
                throw new Exception("fail");
            } catch (HttpResponseException ex) {
                assert (ex.statusCode == 500);
            }

            try {
                HttpRequest.sendJsonPOSTRequest(process.getProcess(), "", "http://" + hostName + ":" + port + "/hello",
                        null, 1000, 1000, null);
            } catch (HttpResponseException ex) {
                assert (ex.statusCode == 500);
            }

            try {
                HttpRequest.sendJsonPUTRequest(process.getProcess(), "", "http://" + hostName + ":" + port + "/hello",
                        null, 1000, 1000, null);
            } catch (HttpResponseException ex) {
                assert (ex.statusCode == 500);
            }

            try {
                HttpRequest.sendJsonDELETERequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/hello", null, 1000, 1000, null);
            } catch (HttpResponseException ex) {
                assert (ex.statusCode == 500);
            }

        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }
    }

    private void hello(String hostName, String port) throws InterruptedException, IOException, HttpResponseException {
        {
            String[] args = {"../", "port="+port};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            HttpRequestForTesting.corePort = Integer.parseInt(port);

            try {

                String response = HttpRequest.sendGETRequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/hello", null, 1000, 1000, null);
                assertEquals("Hello", response);

                response = HttpRequest.sendGETRequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/hello", null, 1000, 1000, null);
                assertEquals("Hello", response);

                response = HttpRequest.sendJsonPOSTRequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/hello/", null, 1000, 1000, null);
                assertEquals("Hello", response);

                response = HttpRequest.sendJsonPUTRequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/hello", null, 1000, 1000, null);
                assertEquals("Hello", response);

                response = HttpRequest.sendJsonDELETERequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/hello", null, 1000, 1000, null);
                assertEquals("Hello", response);

            } finally {
                process.kill();
                assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            }
        }

        {
            String[] args = {"../", "port="+port};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));
            try {

                String response = HttpRequest.sendGETRequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/", null, 1000, 1000, null);
                assertEquals("Hello", response);

                response = HttpRequest.sendJsonPOSTRequest(process.getProcess(), "", "http://" + hostName + ":" + port,
                        null, 1000, 1000, null);
                assertEquals("Hello", response);

                response = HttpRequest.sendJsonPUTRequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port + "/", null, 1000, 1000, null);
                assertEquals("Hello", response);

                response = HttpRequest.sendJsonDELETERequest(process.getProcess(), "",
                        "http://" + hostName + ":" + port, null, 1000, 1000, null);
                assertEquals("Hello", response);

            } finally {
                process.kill();
                assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            }
        }

    }

    @Test
    public void serverQuitProgramException() throws InterruptedException, IOException {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {

            private static final long serialVersionUID = 1L;

            @Override
            public String getPath() {
                return "/testforexception";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
                throw new QuitProgramException("Ending from API test");
            }
        });
        try {
            HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/testforexception", null, 1000,
                    1000, null);
        } catch (HttpResponseException e) {
            assertTrue(e.statusCode == 500
                    && e.getMessage().equals("Http error. Status Code: 500. Message: Internal Error"));
        }
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));

        process.kill();
    }

    @Test
    public void samePortTwoServersError() throws InterruptedException {
        String[] args = {"../", "port="+"12432"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args, true);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        TestingProcess process2 = TestingProcessManager.startIsolatedProcess(args, true);
        EventAndException e = process2.checkOrWaitForEvent(PROCESS_STATE.INIT_FAILURE);
        assertTrue(e != null && e.exception instanceof QuitProgramException && e.exception.getMessage().equals(
                "Error while starting webserver. Possible reasons:\n- Another instance of SuperTokens is already "
                        + "running on the same port. If you want to run another instance, please pass a new config "
                        + "file to it with a different port or specify the port via CLI options. \n- If you are "
                        + "running this on port 80 or 443, make "
                        + "sure to give the right permission to SuperTokens.\n- The provided host is not available"
                        + " on this server"));

        assertNotNull(process2.checkOrWaitForEvent(PROCESS_STATE.STOPPED));

        process.kill();
        process2.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));

    }

    @Test
    public void differentHostNameTest() throws InterruptedException, IOException, HttpResponseException {

        InetAddress inetAddress = InetAddress.getLocalHost();
        if (!inetAddress.getHostAddress().equals("127.0.0.1")) {
            Utils.setValueInConfig("host", "\"" + inetAddress.getHostAddress() + "\"");
            hello(inetAddress.getHostAddress(), "" + TestingProcessManager.getFreePort());
            try {
                hello("localhost", "" + TestingProcessManager.getFreePort());
                fail();
            } catch (ConnectException ignored) {
            }
            try {
                hello("127.0.0.1", "" + TestingProcessManager.getFreePort());
                fail();
            } catch (ConnectException ignored) {
            }

            Utils.reset();
        }

        Utils.setValueInConfig("host", "\"localhost\"");
        hello("localhost", "" + TestingProcessManager.getFreePort());
        hello("127.0.0.1", "" + TestingProcessManager.getFreePort());
        try {
            hello(inetAddress.getHostAddress(), "" + TestingProcessManager.getFreePort());
            if (!inetAddress.getHostAddress().equals("127.0.0.1")) {
                fail();
            }
        } catch (ConnectException ignored) {
        }

        Utils.reset();

        Utils.setValueInConfig("host", "\"127.0.0.1\"");
        hello("localhost", "" + TestingProcessManager.getFreePort());
        hello("127.0.0.1", "" + TestingProcessManager.getFreePort());
        try {
            hello(inetAddress.getHostAddress(), "" + TestingProcessManager.getFreePort());
            if (!inetAddress.getHostAddress().equals("127.0.0.1")) {
                fail();
            }
        } catch (ConnectException ignored) {
        }

        Utils.reset();

        Utils.setValueInConfig("host", "\"0.0.0.0\"");
        hello("localhost", "" + TestingProcessManager.getFreePort());
        hello("127.0.0.1", "" + TestingProcessManager.getFreePort());
        hello(inetAddress.getHostAddress(), "" + TestingProcessManager.getFreePort());

        Utils.reset();

        Utils.setValueInConfig("host", "\"182.168.29.69\"");
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        EventAndException e = process.checkOrWaitForEvent(PROCESS_STATE.INIT_FAILURE);
        assertTrue(e != null && e.exception instanceof QuitProgramException && e.exception.getMessage().equals(
                "Error while starting webserver. Possible reasons:\n- Another instance of SuperTokens is already "
                        + "running on the same port. If you want to run another instance, please pass a new config "
                        + "file to it with a different port or specify the port via CLI options. \n- If you are "
                        + "running this on port 80 or 443, make "
                        + "sure to give the right permission to SuperTokens.\n- The provided host is not available"
                        + " on this server"));
        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void serverThreadPoolSizeOne() throws InterruptedException, IOException {
        Utils.setValueInConfig("max_server_pool_size", "1");

        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {

            private static final long serialVersionUID = 1L;

            @Override
            public String getPath() {
                return "/testforthreadpool";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ignored) {
                }
                super.sendTextResponse(200, "success", resp);
            }
        });

        // starting two threads.. one of them should take much longer to get the reply
        ThreadPoolTester p1 = new ThreadPoolTester(process);
        Thread t1 = new Thread(p1);
        t1.start();

        ThreadPoolTester p2 = new ThreadPoolTester(process);
        Thread t2 = new Thread(p2);
        t2.start();

        t1.join();
        t2.join();

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));

        assertTrue(p1.timedout || p2.timedout);
        assertTrue(!p1.timedout || !p2.timedout);

    }

    @Test
    public void serverThreadPoolSizeTwo() throws InterruptedException, IOException {
        Utils.setValueInConfig("max_server_pool_size", "2");

        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {

            private static final long serialVersionUID = 1L;

            @Override
            public String getPath() {
                return "/testforthreadpool";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ignored) {
                }
                super.sendTextResponse(200, "success", resp);
            }
        });

        // starting two threads.. one of them should take much longer to get the reply
        ThreadPoolTester p1 = new ThreadPoolTester(process);
        Thread t1 = new Thread(p1);
        t1.start();

        ThreadPoolTester p2 = new ThreadPoolTester(process);
        Thread t2 = new Thread(p2);
        t2.start();

        t1.join();
        t2.join();

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));

        assertTrue(!p1.timedout && !p2.timedout);

    }

    @Test
    public void testMatthewM4_tomcatErrorPageHasNoStackTraceOrServerInfo() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        int port = Config.getConfig(process.getProcess()).getPort(process.getProcess());

        // Requests that Tomcat rejects itself, before any API is called
        String[] requestLines = {
                "GET /hello?a={} HTTP/1.1",
                "GET /hello|x HTTP/1.1",
                "GET /recipe/saml/legacy/userinfo?x=<script> HTTP/1.1",
        };
        for (String requestLine : requestLines) {
            String response;
            try (java.net.Socket socket = new java.net.Socket("localhost", port)) {
                socket.setSoTimeout(5000);
                java.io.OutputStream out = socket.getOutputStream();
                out.write((requestLine + "\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                out.flush();
                response = new String(socket.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.ISO_8859_1);
            }
            assertTrue(response, response.startsWith("HTTP/1.1 400"));
            assertFalse(response, response.contains("Exception"));
            assertFalse(response, response.contains("org.apache"));
            assertFalse(response, response.contains("Tomcat"));
            assertFalse(response, response.contains("Invalid character"));
        }

        // Error responses written by the APIs are unchanged
        try {
            HttpRequest.sendGETRequest(process.getProcess(), "",
                    "http://localhost:" + port + "/randomPath", null, 1000, 1000, null);
            fail();
        } catch (HttpResponseException e) {
            assertEquals(404, e.statusCode);
            assertEquals("Http error. Status Code: 404. Message: Not found", e.getMessage());
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void notFoundTest() throws InterruptedException, IOException {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.getInstance(process.getProcess()).addAPI(new WebserverAPI(process.getProcess(), "") {

            private static final long serialVersionUID = 1L;

            @Override
            public String getPath() {
                return "/notfoundmethodtest";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                super.sendTextResponse(200, "should not be called", resp);
            }
        });
        try {
            HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/randomPath", null, 1000, 1000,
                    null);
        } catch (HttpResponseException e) {
            assertTrue(
                    e.statusCode == 404 && e.getMessage().equals("Http error. Status Code: 404. Message: Not found"));
        }

        try {
            HttpRequest.sendJsonPOSTRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/notfoundmethodtest", null,
                    1000, 1000, null);
        } catch (HttpResponseException e) {
            assertTrue(e.statusCode == 405
                    && e.getMessage().equals("Http error. Status Code: 405. Message: Method not supported"));
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void invalidBasePathTest() throws InterruptedException, IOException {
        String[] args = {"../"};
        HashMap<String, String> tests = new HashMap<>();
        tests.put("somepath/", "/somepath");
        tests.put("somepath//", "/somepath");
        tests.put("/somepath/", "/somepath");
        tests.put("//somepath//", "/somepath");
        tests.put("somepath", "/somepath");
        tests.put("/somepath", "/somepath");
        tests.put("some/path", "/some/path");
        tests.put("some/path/", "/some/path");
        tests.put("some/path//", "/some/path");
        tests.put("/some/path", "/some/path");
        tests.put("//some/path", "/some/path");
        tests.put("some//path", "/some/path");
        tests.put("some/////path", "/some/path");

        TestingProcess process;
        EventAndException e;
        for (String base_path : tests.keySet()) {
            String result = tests.get(base_path);
            Utils.setValueInConfig("base_path", base_path);
            process = TestingProcessManager.startIsolatedProcess(args);
            e = process.checkOrWaitForEvent(PROCESS_STATE.STARTED);
            assertEquals(result, Config.getConfig(process.getProcess()).getBasePath());
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }

        Utils.setValueInConfig("base_path", "/some path");
        process = TestingProcessManager.startIsolatedProcess(args);
        e = process.checkOrWaitForEvent(PROCESS_STATE.INIT_FAILURE);
        assertTrue(e != null && e.exception instanceof QuitProgramException
                && e.exception.getCause().getMessage().equals("Invalid characters in base_path config"));
        Utils.reset();
    }

    @Test
    public void validBasePath() throws InterruptedException, IOException, HttpResponseException {
        {
            Utils.setValueInConfig("base_path", "/");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/hello", null,
                    1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            Utils.reset();
        }

        {
            Utils.setValueInConfig("base_path", "\"\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/hello", null,
                    1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            Utils.reset();
        }

        {
            Utils.setValueInConfig("base_path", "\"/test\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/test/hello",
                    null, 1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            Utils.reset();
        }

        {
            Utils.setValueInConfig("base_path", "\"/test/path\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "",
                    "http://localhost:" + HttpRequestForTesting.corePort + "/test/path/hello", null, 1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }

        {
            Utils.setValueInConfig("base_path", "\"/te3st/Pa23th\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            {
                String response = HttpRequest.sendGETRequest(process.getProcess(), "",
                        "http://localhost:" + HttpRequestForTesting.corePort + "/te3st/Pa23th/hello", null, 1000, 1000, null);
                assertEquals("Hello", response);
            }

            try {
                HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/hello", null, 1000, 1000,
                        null);
                fail();
            } catch (Exception e) {
                assert (e.getMessage().startsWith("Http error. Status Code: 404"));
            }

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }

        {
            Utils.setValueInConfig("base_path", "");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/hello", null,
                    1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }

    }

    @Test
    public void tempDirLocationWebserverStarts() throws InterruptedException, HttpResponseException, IOException {
        String tempDirLocation = new File("../tempDir/").getCanonicalPath();
        String[] args = {"../", "tempDirLocation=" + tempDirLocation};
        TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        Webserver.TomcatReference reference = Webserver.getInstance(process.getProcess()).getTomcatReference();
        File catalinaBase = reference.getTomcatForTest().getServer().getCatalinaBase();
        assertEquals(tempDirLocation, catalinaBase.getAbsolutePath());

        String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:3567/", null,
                1000, 1000, null);
        assertEquals("Hello", response);

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    @Test
    public void validBasePathWithEmptyHelloPath() throws InterruptedException, IOException, HttpResponseException {
        {
            Utils.setValueInConfig("base_path", "/");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/", null,
                    1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            Utils.reset();
        }

        {
            Utils.setValueInConfig("base_path", "\"\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/", null,
                    1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            Utils.reset();
        }

        {
            Utils.setValueInConfig("base_path", "\"/test\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/test",
                    null, 1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
            Utils.reset();
        }

        {
            Utils.setValueInConfig("base_path", "\"/test/path\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "",
                    "http://localhost:" + HttpRequestForTesting.corePort + "/test/path/", null, 1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }

        {
            Utils.setValueInConfig("base_path", "\"/te3st/Pa23th\"");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            {
                String response = HttpRequest.sendGETRequest(process.getProcess(), "",
                        "http://localhost:" + HttpRequestForTesting.corePort + "/te3st/Pa23th/", null, 1000, 1000, null);
                assertEquals("Hello", response);
            }

            try {
                HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort + "/hello", null, 1000, 1000,
                        null);
                fail();
            } catch (Exception e) {
                assert (e.getMessage().startsWith("Http error. Status Code: 404"));
            }

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }

        {
            Utils.setValueInConfig("base_path", "");
            String[] args = {"../"};
            TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

            String response = HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + HttpRequestForTesting.corePort, null,
                    1000, 1000, null);
            assertEquals("Hello", response);

            process.kill();
            assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
        }

    }

    private static RecipeRouter getRecipeRouter(TestingProcess process, String recipe_1, String recipe_2)
            throws Exception {
        WebserverAPI recipe_1_api = new WebserverAPI(process.getProcess(), recipe_1) {

            private static final long serialVersionUID = -1495165001457526749L;

            @Override
            public String getPath() {
                return "/testRecipe";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                    throws IOException, ServletException {
                sendTextResponse(200, "get request from Recipe1", resp);
            }

            @Override
            protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                    throws IOException, ServletException {
                sendTextResponse(200, "post request from Recipe1", resp);
            }

            @Override
            protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                sendTextResponse(200, "put request from Recipe1", resp);
            }

            @Override
            protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                sendTextResponse(200, "delete request from Recipe1", resp);
            }

        };

        WebserverAPI recipe_2_api = new WebserverAPI(process.getProcess(), recipe_2) {

            private static final long serialVersionUID = -1495165001457526749L;

            @Override
            public String getPath() {
                return "/testRecipe";
            }

            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                    throws IOException, ServletException {
                sendTextResponse(200, "get request from Recipe2", resp);
            }

            @Override
            protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                    throws IOException, ServletException {
                sendTextResponse(200, "post request from Recipe2", resp);
            }

            @Override
            protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                sendTextResponse(200, "put request from Recipe2", resp);
            }

            @Override
            protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                sendTextResponse(200, "delete request from Recipe2", resp);
            }
        };

        return new RecipeRouter(process.getProcess(), recipe_1_api, recipe_2_api);
    }

    // The test-only request observer sees each request start and end on the servlet thread that handles it, and is
    // no longer called once cleared.
    @Test
    public void testRequestObserverBracketsEachRequestOnItsServletThread() throws Exception {
        String[] args = {"../"};
        TestingProcess process = TestingProcessManager.start(args);
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STARTED));

        List<String> events = Collections.synchronizedList(new ArrayList<>());
        WebserverAPI.RequestObserver observer = new WebserverAPI.RequestObserver() {
            @Override
            public void onRequestStart(HttpServletRequest req) {
                events.add("start " + req.getRequestURI() + " on " + Thread.currentThread().getId());
            }

            @Override
            public void onRequestEnd(HttpServletRequest req) {
                events.add("end " + req.getRequestURI() + " on " + Thread.currentThread().getId());
            }
        };
        assertNull(WebserverAPI.setRequestObserverForTesting(observer));
        try {
            HttpRequestForTesting.sendGETRequest(process.getProcess(), "", "http://localhost:3567/hello", null, 1000,
                    1000, null, Utils.getCdiVersionStringLatestForTests(), null);
            // the server can send the response before its service() returns
            long deadline = System.currentTimeMillis() + 10_000;
            while (events.size() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
        } finally {
            assertSame(observer, WebserverAPI.setRequestObserverForTesting(null));
        }
        assertEquals(events.toString(), 2, events.size());
        String thread = events.get(0).substring(events.get(0).indexOf(" on "));
        assertTrue(events.toString(), events.get(0).startsWith("start /") && events.get(0).contains("/hello"));
        assertTrue(events.toString(), events.get(1).startsWith("end /") && events.get(1).endsWith("/hello" + thread));

        HttpRequestForTesting.sendGETRequest(process.getProcess(), "", "http://localhost:3567/hello", null, 1000,
                1000, null, Utils.getCdiVersionStringLatestForTests(), null);
        Thread.sleep(200);
        assertEquals(events.toString(), 2, events.size());

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(PROCESS_STATE.STOPPED));
    }

    private static class ThreadPoolTester implements Runnable {

        private final TestingProcess process;
        boolean timedout = false;

        ThreadPoolTester(TestingProcess process) {
            this.process = process;
        }

        @Override
        public void run() {
            try {
                int port = HttpRequestForTesting.corePort;
                HttpRequest.sendGETRequest(process.getProcess(), "", "http://localhost:" + port + "/testforthreadpool", null,
                        1000, 1500, null);
            } catch (Exception e) {
                if (e instanceof SocketTimeoutException) {
                    this.timedout = true;
                }
            }

        }
    }
}
