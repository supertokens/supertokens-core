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

package io.supertokens.test.multitenant;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.config.Config;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.multitenancy.*;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.Utils;
import io.supertokens.webserver.ConcurrencyLimiter;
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

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class StrictConnectionUriDomainHeaderTest {
    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @Rule
    public TestRule retryFlaky = Utils.retryFlakyTest();

    private static final String BASE_API_KEY = "baseApiKeyForStrictCudTest-0123456789abcdef";
    private static final String CUD_API_KEY = "cudApiKeyForStrictCudTest-0123456789abcdef";

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    private static class RawHttpResponse {
        final int statusCode;
        final String body;

        RawHttpResponse(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }

    private static class HeaderEntry {
        final String name;
        final String value;

        HeaderEntry(String name, String value) {
            this.name = name;
            this.value = value;
        }
    }

    private static HeaderEntry h(String name, String value) {
        return new HeaderEntry(name, value);
    }

    /**
     * Sends an HTTP/1.1 request directly to 127.0.0.1:port with an explicit Host header and arbitrary
     * (including duplicate) request headers, without relying on DNS or JVM restricted-header overrides.
     */
    private static RawHttpResponse sendRawRequest(int port, String method, String path, String host,
                                                  String body, HeaderEntry... headers) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            StringBuilder req = new StringBuilder();
            req.append(method).append(" ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append("\r\n");
            req.append("Connection: close\r\n");
            byte[] bodyBytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : null;
            if (bodyBytes != null) {
                req.append("Content-Type: application/json; charset=UTF-8\r\n");
                req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            }
            for (HeaderEntry header : headers) {
                req.append(header.name).append(": ").append(header.value).append("\r\n");
            }
            req.append("\r\n");
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            if (bodyBytes != null) {
                out.write(bodyBytes);
            }
            out.flush();

            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                raw.write(buf, 0, n);
            }

            String fullResponse = raw.toString(StandardCharsets.UTF_8);
            int headerEnd = fullResponse.indexOf("\r\n\r\n");
            assertTrue("Malformed HTTP response: " + fullResponse, headerEnd != -1);

            String headerPart = fullResponse.substring(0, headerEnd);
            String bodyPart = fullResponse.substring(headerEnd + 4);

            String[] headerLines = headerPart.split("\r\n");
            String[] statusTokens = headerLines[0].split(" ", 3);
            int statusCode = Integer.parseInt(statusTokens[1]);

            boolean chunked = false;
            for (int i = 1; i < headerLines.length; i++) {
                String line = headerLines[i].toLowerCase(Locale.ROOT);
                if (line.startsWith("transfer-encoding:") && line.contains("chunked")) {
                    chunked = true;
                }
            }

            String decodedBody = chunked ? decodeChunked(bodyPart) : bodyPart;
            return new RawHttpResponse(statusCode, decodedBody.trim());
        }
    }

    private static String decodeChunked(String input) {
        StringBuilder out = new StringBuilder();
        int idx = 0;
        while (idx < input.length()) {
            int lineEnd = input.indexOf("\r\n", idx);
            if (lineEnd == -1) {
                break;
            }
            String sizeHex = input.substring(idx, lineEnd).split(";")[0].trim();
            int size = Integer.parseInt(sizeHex, 16);
            idx = lineEnd + 2;
            if (size == 0) {
                break;
            }
            out.append(input, idx, Math.min(idx + size, input.length()));
            idx += size + 2; // skip trailing \r\n
        }
        return out.toString();
    }

    private static int getPort(TestingProcessManager.TestingProcess process) {
        return Config.getBaseConfig(process.getProcess()).getPort(process.getProcess());
    }

    private static void assertHelloResponse(String context, RawHttpResponse resp) {
        assertEquals(context, 200, resp.statusCode);
        assertTrue(context + ": unexpected /hello body: " + resp.body,
                "Hello".equals(resp.body) || "RateLimitedHello".equals(resp.body));
    }

    private static void addEchoCudEndpoint(Main main, AtomicInteger invocationCounter) {
        Webserver.getInstance(main).addAPI(new WebserverAPI(main, "") {
            @Override
            public String getPath() {
                return "/test-cud";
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
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException,
                    ServletException {
                if (invocationCounter != null) {
                    invocationCounter.incrementAndGet();
                }
                try {
                    super.sendTextResponse(200, getTenantIdentifier(req).getConnectionUriDomain(), resp);
                } catch (TenantOrAppNotFoundException e) {
                    throw new ServletException(e);
                }
            }
        });
    }

    private static void createCud(Main main, String cud, int userPoolIndex, String apiKey) throws Exception {
        JsonObject coreConfig = new JsonObject();
        if (apiKey != null) {
            coreConfig.add("api_keys", new JsonPrimitive(apiKey));
        }
        StorageLayer.getStorage(new TenantIdentifier(null, null, null), main)
                .modifyConfigToAddANewUserPoolForTesting(coreConfig, userPoolIndex);
        Multitenancy.addNewOrUpdateAppOrTenant(main,
                new TenantConfig(new TenantIdentifier(cud, null, null),
                        new EmailPasswordConfig(true),
                        new ThirdPartyConfig(true, null),
                        new PasswordlessConfig(true),
                        null, null, coreConfig), false);
    }

    @Test
    public void testUnknownCudWithoutHeaderFallsBackToBaseCud() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("api_keys", BASE_API_KEY);
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        try {
            addEchoCudEndpoint(process.getProcess(), null);
            int port = getPort(process);

            for (String host : new String[]{"unknown.example.com", "localhost"}) {
                RawHttpResponse hello = sendRawRequest(port, "GET", "/hello", host, null);
                assertHelloResponse("GET /hello host=" + host, hello);

                RawHttpResponse jwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", host, null);
                assertEquals(200, jwks.statusCode);
                JsonObject jwksJson = JsonParser.parseString(jwks.body).getAsJsonObject();
                assertTrue(jwksJson.has("keys"));
                assertTrue(jwksJson.get("keys").isJsonArray());

                RawHttpResponse root = sendRawRequest(port, "GET", "/", host, null,
                        h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
                assertHelloResponse("GET / host=" + host, root);

                RawHttpResponse testCud = sendRawRequest(port, "GET", "/test-cud", host, null);
                assertEquals(200, testCud.statusCode);
                assertEquals("", testCud.body);

                RawHttpResponse usersCount = sendRawRequest(port, "GET", "/users/count", host, null,
                        h("api-key", BASE_API_KEY),
                        h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
                assertEquals(200, usersCount.statusCode);
                assertEquals("OK", JsonParser.parseString(usersCount.body).getAsJsonObject().get("status").getAsString());
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testUnknownCudWithNonTrueHeaderValuesFallsBackToBaseCud() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        try {
            addEchoCudEndpoint(process.getProcess(), null);
            int port = getPort(process);
            String host = "unknown-fallback.example.com";

            String[] nonTrueValues = new String[]{"false", "FALSE", " False ", "", "   ", "1", "yes", "true1", "on"};
            for (String headerVal : nonTrueValues) {
                RawHttpResponse hello = sendRawRequest(port, "GET", "/hello", host, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, headerVal));
                assertHelloResponse("Expected fallback for header value '" + headerVal + "'", hello);

                RawHttpResponse jwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", host, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, headerVal));
                assertEquals("Expected fallback for header value '" + headerVal + "'", 200, jwks.statusCode);
                assertTrue(JsonParser.parseString(jwks.body).getAsJsonObject().has("keys"));

                RawHttpResponse testCud = sendRawRequest(port, "GET", "/test-cud", host, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, headerVal));
                assertEquals("Expected fallback for header value '" + headerVal + "'", 200, testCud.statusCode);
                assertEquals("", testCud.body);
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testUnknownCudWithStrictHeaderFailsClosedOnAllEndpoints() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("api_keys", BASE_API_KEY);
        // Set a base-config ip_deny_regex to prove strict CUD resolution runs BEFORE checkIPAccess
        // and does not fall back to base config IP rules.
        Utils.setValueInConfig("ip_deny_regex", "\".*\"");
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        AtomicInteger observerStarts = new AtomicInteger();
        AtomicInteger observerEnds = new AtomicInteger();
        WebserverAPI.RequestObserver previousObserver = WebserverAPI.setRequestObserverForTesting(
                new WebserverAPI.RequestObserver() {
                    @Override
                    public void onRequestStart(HttpServletRequest req) {
                        observerStarts.incrementAndGet();
                    }

                    @Override
                    public void onRequestEnd(HttpServletRequest req) {
                        observerEnds.incrementAndGet();
                    }
                });

        try {
            AtomicInteger handlerInvocations = new AtomicInteger();
            addEchoCudEndpoint(process.getProcess(), handlerInvocations);
            int port = getPort(process);
            String host = "unknown-strict.example.com";

            // Control: without strict header, unknown host falls back to base CUD and hits base ip_deny_regex (403).
            RawHttpResponse control = sendRawRequest(port, "GET", "/hello", host, null);
            assertEquals(403, control.statusCode);

            // Strict header value variants (lowercase, uppercase, padded whitespace, mixed header name case)
            HeaderEntry[][] strictHeaderVariants = new HeaderEntry[][]{
                    {h(WebserverAPI.STRICT_CUD_HEADER, "true")},
                    {h(WebserverAPI.STRICT_CUD_HEADER, "TRUE")},
                    {h(WebserverAPI.STRICT_CUD_HEADER, "  True  ")},
                    {h("X-SuperTokens-Strict-CUD", "true")},
                    // Duplicate headers (e.g. client sends false, proxy appends true): must fail closed.
                    {h(WebserverAPI.STRICT_CUD_HEADER, "false"), h(WebserverAPI.STRICT_CUD_HEADER, "true")}
            };

            for (HeaderEntry[] variant : strictHeaderVariants) {
                // Unauthenticated endpoints
                RawHttpResponse hello = sendRawRequest(port, "GET", "/hello", host, null, variant);
                assertEquals(400, hello.statusCode);
                assertTrue(hello.body.contains("AppId or tenantId not found"));
                assertTrue(hello.body.contains(host));

                RawHttpResponse jwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", host, null, variant);
                assertEquals(400, jwks.statusCode);
                assertTrue(jwks.body.contains("AppId or tenantId not found"));
                assertFalse(jwks.body.contains("\"keys\""));

                HeaderEntry[] withCdi = append(variant, h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
                RawHttpResponse root = sendRawRequest(port, "GET", "/", host, null, withCdi);
                assertEquals(400, root.statusCode);
                assertTrue(root.body.contains("AppId or tenantId not found"));

                RawHttpResponse unknownPath = sendRawRequest(port, "GET", "/does-not-exist", host, null, withCdi);
                assertEquals(400, unknownPath.statusCode);
                assertTrue(unknownPath.body.contains("AppId or tenantId not found"));

                RawHttpResponse livez = sendRawRequest(port, "GET", "/livez", host, null, variant);
                assertEquals(400, livez.statusCode);
                assertTrue(livez.body.contains("AppId or tenantId not found"));

                RawHttpResponse custom = sendRawRequest(port, "GET", "/test-cud", host, null, variant);
                assertEquals(400, custom.statusCode);
                assertTrue(custom.body.contains("AppId or tenantId not found"));

                // Authenticated endpoints (both without API key and with base API key):
                // must fail closed with 400 BEFORE API key check and IP check.
                RawHttpResponse usersCountNoKey = sendRawRequest(port, "GET", "/users/count", host, null, withCdi);
                assertEquals(400, usersCountNoKey.statusCode);
                assertTrue(usersCountNoKey.body.contains("AppId or tenantId not found"));

                HeaderEntry[] withKeyAndCdi = append(withCdi, h("api-key", BASE_API_KEY));
                RawHttpResponse usersCountWithKey = sendRawRequest(port, "GET", "/users/count", host, null,
                        withKeyAndCdi);
                assertEquals(400, usersCountWithKey.statusCode);
                assertTrue(usersCountWithKey.body.contains("AppId or tenantId not found"));

                RawHttpResponse signInPost = sendRawRequest(port, "POST", "/recipe/signin", host,
                        "{\"email\":\"a@b.com\",\"password\":\"pass\"}", withKeyAndCdi);
                assertEquals(400, signInPost.statusCode);
                assertTrue(signInPost.body.contains("AppId or tenantId not found"));
            }

            // Endpoint handler must never have been reached on any strict-rejected request.
            assertEquals(0, handlerInvocations.get());
            // RequestObserver must have cleanly observed balanced start/end calls with zero leaks/NPEs.
            assertTrue(observerStarts.get() > 0);
            assertEquals(observerStarts.get(), observerEnds.get());
            // ConcurrencyLimiter global counter must remain 0 (not leaked or decremented below 0).
            assertEquals(0, ConcurrencyLimiter.getGlobalInFlightForTesting(process.getProcess()));
        } finally {
            WebserverAPI.setRequestObserverForTesting(previousObserver);
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testRegisteredCudWithStrictHeaderSucceeds() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("api_keys", BASE_API_KEY);
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        try {
            if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL) {
                return;
            }
            if (StorageLayer.isInMemDb(process.getProcess())) {
                return;
            }

            String registeredCud = "cust-active.example.com";
            createCud(process.getProcess(), registeredCud, 1, CUD_API_KEY);
            addEchoCudEndpoint(process.getProcess(), null);
            int port = getPort(process);

            // Registered CUD succeeds with strict header (including case-insensitive Host with port).
            for (String hostHeader : new String[]{registeredCud, "CUST-ACTIVE.EXAMPLE.COM:" + port}) {
                RawHttpResponse testCud = sendRawRequest(port, "GET", "/test-cud", hostHeader, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, "true"));
                assertEquals(200, testCud.statusCode);
                assertEquals(registeredCud, testCud.body);

                RawHttpResponse hello = sendRawRequest(port, "GET", "/hello", hostHeader, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, "true"));
                assertHelloResponse("GET /hello host=" + hostHeader, hello);

                RawHttpResponse jwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", hostHeader, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, "true"));
                assertEquals(200, jwks.statusCode);
                assertTrue(JsonParser.parseString(jwks.body).getAsJsonObject().has("keys"));

                RawHttpResponse root = sendRawRequest(port, "GET", "/", hostHeader, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                        h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
                assertHelloResponse("GET / host=" + hostHeader, root);

                RawHttpResponse usersCount = sendRawRequest(port, "GET", "/users/count", hostHeader, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                        h("api-key", CUD_API_KEY),
                        h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
                assertEquals(200, usersCount.statusCode);
                assertEquals("OK", JsonParser.parseString(usersCount.body).getAsJsonObject().get("status").getAsString());

                // Wrong API key (even base API key) is rejected with 401 against the registered CUD.
                RawHttpResponse wrongKey = sendRawRequest(port, "GET", "/users/count", hostHeader, null,
                        h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                        h("api-key", BASE_API_KEY),
                        h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
                assertEquals(401, wrongKey.statusCode);
            }

            // An unregistered sibling CUD still fails closed with strict header.
            RawHttpResponse unknown = sendRawRequest(port, "GET", "/hello", "other-unknown.example.com", null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, unknown.statusCode);
            assertTrue(unknown.body.contains("AppId or tenantId not found"));
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testDeletedCudLifecycleWithStrictHeaderFailsClosedImmediately() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("api_keys", BASE_API_KEY);
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        try {
            if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL) {
                return;
            }
            if (StorageLayer.isInMemDb(process.getProcess())) {
                return;
            }

            addEchoCudEndpoint(process.getProcess(), null);
            int port = getPort(process);

            // Capture base CUD JWKS first.
            RawHttpResponse baseJwksResp = sendRawRequest(port, "GET", "/.well-known/jwks.json", "localhost", null);
            assertEquals(200, baseJwksResp.statusCode);
            JsonElement baseJwks = JsonParser.parseString(baseJwksResp.body);

            // 1. Create customer CUD.
            String cud = "ephemeral-cust.example.com";
            createCud(process.getProcess(), cud, 1, CUD_API_KEY);

            // 2. Requests with strict header succeed and resolve the customer CUD.
            RawHttpResponse beforeCud = sendRawRequest(port, "GET", "/test-cud", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(200, beforeCud.statusCode);
            assertEquals(cud, beforeCud.body);

            RawHttpResponse beforeHello = sendRawRequest(port, "GET", "/hello", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(200, beforeHello.statusCode);
            assertEquals("Hello", beforeHello.body);

            RawHttpResponse beforeJwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(200, beforeJwks.statusCode);
            assertNotEquals(baseJwks, JsonParser.parseString(beforeJwks.body));

            RawHttpResponse beforeUsers = sendRawRequest(port, "GET", "/users/count", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("api-key", CUD_API_KEY),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(200, beforeUsers.statusCode);

            // 3. Delete the customer CUD.
            assertTrue(Multitenancy.deleteConnectionUriDomain(cud, process.getProcess()));

            // 4. Immediately verify requests with strict header fail closed instead of falling back to base CUD.
            RawHttpResponse afterJwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, afterJwks.statusCode);
            assertTrue(afterJwks.body.contains("AppId or tenantId not found"));
            assertFalse(afterJwks.body.contains("\"keys\""));

            RawHttpResponse afterHello = sendRawRequest(port, "GET", "/hello", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, afterHello.statusCode);
            assertTrue(afterHello.body.contains("AppId or tenantId not found"));

            RawHttpResponse afterRoot = sendRawRequest(port, "GET", "/", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(400, afterRoot.statusCode);
            assertTrue(afterRoot.body.contains("AppId or tenantId not found"));

            RawHttpResponse afterCud = sendRawRequest(port, "GET", "/test-cud", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, afterCud.statusCode);

            RawHttpResponse afterUsersWithCudKey = sendRawRequest(port, "GET", "/users/count", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("api-key", CUD_API_KEY),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(400, afterUsersWithCudKey.statusCode);

            RawHttpResponse afterUsersWithBaseKey = sendRawRequest(port, "GET", "/users/count", cud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("api-key", BASE_API_KEY),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(400, afterUsersWithBaseKey.statusCode);

            // Contrast: without the strict header, legacy fallback to base CUD still returns base JWKS and 200.
            RawHttpResponse legacyJwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", cud, null);
            assertEquals(200, legacyJwks.statusCode);
            assertEquals(baseJwks, JsonParser.parseString(legacyJwks.body));
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testDedicatedCoreLoadOnlyCudWithStrictHeaderFailsClosed() throws Exception {
        String[] args = {"../"};
        Utils.setValueInConfig("api_keys", BASE_API_KEY);
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        if (StorageLayer.getStorage(process.getProcess()).getType() != STORAGE_TYPE.SQL
                || StorageLayer.isInMemDb(process.getProcess())) {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
            return;
        }

        String loadOnlyCud = "dedicated-cust.example.com";
        String otherDbCud = "other-db-cust.example.com";
        createCud(process.getProcess(), loadOnlyCud, 1, CUD_API_KEY);
        createCud(process.getProcess(), otherDbCud, 2, CUD_API_KEY);

        process.kill(false);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));

        // Restart Core as a dedicated instance configured with supertokens_saas_load_only_cud.
        Utils.setValueInConfig("supertokens_saas_load_only_cud", loadOnlyCud);
        process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        try {
            int port = getPort(process);

            // 1. The allowed loadOnlyCUD succeeds with strict header.
            RawHttpResponse allowedHello = sendRawRequest(port, "GET", "/hello", loadOnlyCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(200, allowedHello.statusCode);
            assertEquals("Hello", allowedHello.body);

            RawHttpResponse allowedJwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", loadOnlyCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(200, allowedJwks.statusCode);
            assertTrue(JsonParser.parseString(allowedJwks.body).getAsJsonObject().has("keys"));

            RawHttpResponse allowedUsers = sendRawRequest(port, "GET", "/users/count", loadOnlyCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("api-key", CUD_API_KEY),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(200, allowedUsers.statusCode);

            // 2. Another CUD present in DB fails with 400 (Connection URI domain is disallowed).
            RawHttpResponse disallowed = sendRawRequest(port, "GET", "/hello", otherDbCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, disallowed.statusCode);
            assertTrue(disallowed.body.contains("Connection URI domain is disallowed"));

            // 3. An unknown CUD (not in DB) with strict header fails closed instead of bypassing
            // supertokens_saas_load_only_cud and falling back to base CUD.
            String unknownCud = "unknown-dedicated.example.com";
            RawHttpResponse unknownJwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", unknownCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, unknownJwks.statusCode);
            assertTrue(unknownJwks.body.contains("AppId or tenantId not found"));
            assertFalse(unknownJwks.body.contains("\"keys\""));

            RawHttpResponse unknownHello = sendRawRequest(port, "GET", "/hello", unknownCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, unknownHello.statusCode);

            RawHttpResponse unknownUsers = sendRawRequest(port, "GET", "/users/count", unknownCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("api-key", BASE_API_KEY),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(400, unknownUsers.statusCode);

            // 4. Core-root / health-check traffic (no strict header, or cleared strict header) still works.
            RawHttpResponse rootHealth = sendRawRequest(port, "GET", "/hello", "localhost", null);
            assertHelloResponse("GET /hello rootHealth", rootHealth);

            RawHttpResponse rootClearedHeader = sendRawRequest(port, "GET", "/hello", "localhost", null,
                    h(WebserverAPI.STRICT_CUD_HEADER, ""));
            assertHelloResponse("GET /hello rootClearedHeader", rootClearedHeader);

            // 5. Delete the dedicated loadOnlyCUD itself: requests for it with strict header must immediately
            // fail closed instead of bypassing supertokens_saas_load_only_cud and falling back to base CUD.
            assertTrue(Multitenancy.deleteConnectionUriDomain(loadOnlyCud, process.getProcess()));

            RawHttpResponse deletedJwks = sendRawRequest(port, "GET", "/.well-known/jwks.json", loadOnlyCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, deletedJwks.statusCode);
            assertTrue(deletedJwks.body.contains("AppId or tenantId not found"));
            assertFalse(deletedJwks.body.contains("\"keys\""));

            RawHttpResponse deletedHello = sendRawRequest(port, "GET", "/hello", loadOnlyCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"));
            assertEquals(400, deletedHello.statusCode);
            assertTrue(deletedHello.body.contains("AppId or tenantId not found"));

            RawHttpResponse deletedRoot = sendRawRequest(port, "GET", "/", loadOnlyCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(400, deletedRoot.statusCode);

            RawHttpResponse deletedUsers = sendRawRequest(port, "GET", "/users/count", loadOnlyCud, null,
                    h(WebserverAPI.STRICT_CUD_HEADER, "true"),
                    h("api-key", BASE_API_KEY),
                    h("cdi-version", Utils.getCdiVersionStringLatestForTests()));
            assertEquals(400, deletedUsers.statusCode);
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    @Test
    public void testNullEmptyAndMalformedServerNameHandledCleanly() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        FeatureFlagTestContent.getInstance(process.getProcess())
                .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        try {
            class DirectTestAPI extends WebserverAPI {
                DirectTestAPI(Main main) {
                    super(main, "");
                }

                @Override
                public String getPath() {
                    return "/direct-test";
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
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    sendTextResponse(200, "OK", resp);
                }

                void invoke(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    super.service(req, resp);
                }
            }

            DirectTestAPI api = new DirectTestAPI(process.getProcess());

            // 1. null serverName -> 400 BadRequestException (zero NPE)
            {
                HttpServletRequest req = mockRequest(null, "true");
                StringWriter body = new StringWriter();
                HttpServletResponse resp = mockResponse(body);
                api.invoke(req, resp);
                verify(resp).setStatus(400);
                assertTrue(body.toString().contains("connectionUriDomain should not be an empty String"));
            }

            // 2. blank serverName -> 400 BadRequestException (zero NPE)
            {
                HttpServletRequest req = mockRequest("   ", "true");
                StringWriter body = new StringWriter();
                HttpServletResponse resp = mockResponse(body);
                api.invoke(req, resp);
                verify(resp).setStatus(400);
                assertTrue(body.toString().contains("connectionUriDomain should not be an empty String"));
            }

            // 3. serverName that normalizes to "" via URL.getHost() (e.g. ":3567") with strict header ->
            // must NOT match "" (BASE_TENANT) in dangerous_allCUDsFromDb; must fail closed with 400.
            {
                HttpServletRequest req = mockRequest(":3567", "true");
                StringWriter body = new StringWriter();
                HttpServletResponse resp = mockResponse(body);
                api.invoke(req, resp);
                verify(resp).setStatus(400);
                assertTrue(body.toString().contains("AppId or tenantId not found"));
            }
        } finally {
            process.kill();
            assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
        }
    }

    private static HttpServletRequest mockRequest(String serverName, String strictHeaderValue) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getServerName()).thenReturn(serverName);
        when(req.getServletPath()).thenReturn("/direct-test");
        when(req.getRequestURI()).thenReturn("/direct-test");
        when(req.getMethod()).thenReturn("GET");
        when(req.getHeader(WebserverAPI.STRICT_CUD_HEADER)).thenReturn(strictHeaderValue);
        if (strictHeaderValue != null) {
            when(req.getHeaders(WebserverAPI.STRICT_CUD_HEADER))
                    .thenReturn(Collections.enumeration(Collections.singletonList(strictHeaderValue)));
        } else {
            when(req.getHeaders(WebserverAPI.STRICT_CUD_HEADER)).thenReturn(Collections.emptyEnumeration());
        }
        return req;
    }

    private static HttpServletResponse mockResponse(StringWriter body) throws IOException {
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(resp.getWriter()).thenReturn(new PrintWriter(body));
        return resp;
    }

    private static HeaderEntry[] append(HeaderEntry[] existing, HeaderEntry extra) {
        HeaderEntry[] result = Arrays.copyOf(existing, existing.length + 1);
        result[existing.length] = extra;
        return result;
    }
}
