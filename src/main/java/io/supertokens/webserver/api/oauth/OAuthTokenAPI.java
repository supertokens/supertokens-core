/*
 *    Copyright (c) 2024, VRAI Labs and/or its affiliates. All rights reserved.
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

package io.supertokens.webserver.api.oauth;

import com.auth0.jwt.exceptions.JWTCreationException;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.supertokens.pluginInterface.auditlog.ActivityEventType;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.Main;
import io.supertokens.exceptions.TryRefreshTokenException;
import io.supertokens.featureflag.exceptions.FeatureNotEnabledException;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.multitenancy.exception.BadPermissionException;
import io.supertokens.oauth.HttpRequestForOAuthProvider;
import io.supertokens.oauth.OAuth;
import io.supertokens.oauth.OAuthSessionActivity;
import io.supertokens.oauth.OAuthToken;
import io.supertokens.oauth.exceptions.OAuthAPIException;
import io.supertokens.pluginInterface.RECIPE_ID;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.oauth.OAuthClient;
import io.supertokens.pluginInterface.oauth.exception.OAuthClientNotFoundException;
import io.supertokens.pluginInterface.oauth.sqlStorage.OAuthSQLStorage;
import io.supertokens.session.jwt.JWT.JWTException;
import io.supertokens.signingkeys.JWTSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.output.Logging;
import io.supertokens.utils.Utils;
import io.supertokens.webserver.InputParser;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.net.URLDecoder;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

public class OAuthTokenAPI extends WebserverAPI {

    /**
     * Per-external-refresh-token JVM lock (outer layer of a two-layer mutex).
     *
     * <p>Ensures at most one thread per token <em>per JVM instance</em> enters the
     * critical section at a time.  Because threads wait here without holding a DB
     * connection, this prevents connection-pool exhaustion even when the inner DB
     * transaction ({@code SELECT … FOR UPDATE}) spans several Hydra HTTP calls.
     *
     * <p>An entry lives only while requests for its token hold or wait for the lock: the last one to leave removes
     * it. The key holds the refresh token exactly as the request sent it, before the token is checked, so entries kept
     * after their requests end would let the map grow with every distinct value sent.
     */
    private static final ConcurrentHashMap<String, RefreshLock> REFRESH_LOCKS =
            new ConcurrentHashMap<>();

    /** A token's lock and the number of requests that hold or wait for it. */
    private static final class RefreshLock extends ReentrantLock {
        // Read and written only inside REFRESH_LOCKS.compute for this lock's key, which makes the count and the
        // removal of the entry atomic.
        private int users = 0;
    }

    /** For tests: the number of refresh tokens that have a lock entry right now. */
    public static int refreshLocksForTesting() {
        return REFRESH_LOCKS.size();
    }

    /**
     * How long a non-rotating refresh waits, on this core, for its token's lock or for an identical refresh in flight
     * before failing with {@code temporarily_unavailable} (503). Each request holds the lock for a few OAuth provider
     * round-trips, so without a bound a client that refreshes one token faster than that builds a queue that outlives
     * the callers' own timeouts: requests run after their client has gone, each holding a webserver thread. Kept below
     * common 10 s proxy timeouts. Not final so tests can change it.
     *
     * <p>This limits the wait inside one core only. A request that got the lock can still wait on the session's
     * {@code FOR UPDATE} row lock while another core instance refreshes the same token; that wait is not covered by
     * this limit. It is bounded by the number of instances instead, since each instance lets only its lock holder
     * into the transaction.</p>
     */
    public static volatile long refreshLockWaitMillis = 5000;

    /**
     * Non-rotating refreshes currently waiting on this core, for a token's lock or for an identical refresh's result.
     * Read by tests (see {@link #waitingRefreshesForTesting}) to know a request has really started waiting.
     */
    private static final AtomicInteger WAITING_REFRESHES = new AtomicInteger();

    /** For tests: the number of non-rotating refreshes waiting for a lock or for a shared result right now. */
    public static int waitingRefreshesForTesting() {
        return WAITING_REFRESHES.get();
    }

    /**
     * Non-rotating refreshes in flight, keyed by a hash of everything the request sends (see
     * {@link #sharedRefreshKey}). A request identical to one in flight waits for that one's result instead of doing
     * its own exchange. Entries live only while their request runs; nothing is cached after it ends.
     */
    private static final ConcurrentHashMap<String, CompletableFuture<CapturedResponse>> IN_FLIGHT_REFRESHES =
            new ConcurrentHashMap<>();

    public OAuthTokenAPI(Main main) {
        super(main, RECIPE_ID.OAUTH.toString());
    }

    @Override
    public String getPath() {
        return "/recipe/oauth/token";
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        JsonObject input = InputParser.parseJsonObjectOrThrowError(req);
        String iss = InputParser.parseStringOrThrowError(input, "iss", false); // input validation
        JsonObject bodyFromSDK = InputParser.parseJsonObjectOrThrowError(input, "inputBody", false);

        String grantType = InputParser.parseStringOrThrowError(bodyFromSDK, "grant_type", false);
        JsonObject accessTokenUpdate = InputParser.parseJsonObjectOrThrowError(input, "access_token", "authorization_code".equals(grantType));
        JsonObject idTokenUpdate = InputParser.parseJsonObjectOrThrowError(input, "id_token", "authorization_code".equals(grantType));

        // useStaticKeyInput defaults to true, so we check if it has been explicitly set to false
        Boolean useStaticKeyInput = InputParser.parseBooleanOrThrowError(input, "useStaticSigningKey", true);
        boolean useDynamicKey = Boolean.FALSE.equals(useStaticKeyInput);

        String authorizationHeader = InputParser.parseStringOrThrowError(input, "authorizationHeader", true);

        handle(req, resp, authorizationHeader, bodyFromSDK, grantType, iss, accessTokenUpdate, idTokenUpdate,
                useDynamicKey);
    }

    private void handle(HttpServletRequest req, HttpServletResponse resp, String authorizationHeader,
                        JsonObject bodyFromSDK, String grantType, String iss, JsonObject accessTokenUpdate,
                        JsonObject idTokenUpdate, boolean useDynamicKey) throws ServletException, IOException {
        Map<String, String> headers = new HashMap<>();
        if (authorizationHeader != null) {
            headers.put("Authorization", authorizationHeader);
        }

        Map<String, String> formFields = new HashMap<>();
        String clientId;
        try {
            for (Map.Entry<String, JsonElement> entry : bodyFromSDK.entrySet()) {
                formFields.put(entry.getKey(), entry.getValue().getAsString());
            }

            if (authorizationHeader != null) {
                String[] parsedHeader = Utils.convertFromBase64(authorizationHeader.replaceFirst("^Basic ", "").trim()).split(":");
                // the OAuth provider URL-decodes the client id from the Basic auth header (RFC 6749, section
                // 2.3.1), so we do the same before checking that the client belongs to this app
                clientId = URLDecoder.decode(parsedHeader[0], StandardCharsets.UTF_8);
            } else {
                clientId = formFields.get("client_id");
            }
        } catch (RuntimeException e) {
            // non-primitive body values / malformed Basic auth header
            throw new ServletException(new BadRequestException("malformed request body or authorization header"));
        }

        if (authorizationHeader != null && formFields.containsKey("client_id")
                && !clientId.equals(formFields.get("client_id"))) {
            // the client checked below must be the one the OAuth provider authenticates
            OAuthProxyHelper.handleOAuthAPIException(resp, new OAuthAPIException("invalid_request",
                    "The client_id in the request body does not match the client in the Authorization header.",
                    400));
            return;
        }

        try {
            AppIdentifier appIdentifier = getAppIdentifier(req);
            Storage storage = enforcePublicTenantAndGetPublicTenantStorage(req);
            OAuthClient oauthClient = OAuth.getOAuthClientById(main, appIdentifier, storage, clientId);

            String inputRefreshToken = null;

            // check if the refresh token is valid
            if (grantType.equals("refresh_token")) {
                String refreshToken = InputParser.parseStringOrThrowError(bodyFromSDK, "refresh_token", false);
                inputRefreshToken = refreshToken;

                // Non-rotating refresh: serialize at the DB level so concurrent requests from
                // multiple core instances all succeed by taking turns on the same row lock.
                if (!oauthClient.enableRefreshTokenRotation) {
                    handleNonRotatingRefreshShared(req, resp, appIdentifier, storage, oauthClient,
                            inputRefreshToken, formFields, headers, iss, accessTokenUpdate, idTokenUpdate,
                            useDynamicKey);
                    return;
                }

                String internalRefreshToken = OAuth.getInternalRefreshToken(main, appIdentifier, storage, refreshToken);

                Map<String, String> formFieldsForTokenIntrospect = new HashMap<>();
                formFieldsForTokenIntrospect.put("token", internalRefreshToken);

                HttpRequestForOAuthProvider.Response response = OAuthProxyHelper.proxyFormPOST(
                        main, req, resp,
                        appIdentifier,
                        storage,
                        null, // clientIdToCheck
                        "/admin/oauth2/introspect", // pathProxy
                        true, // proxyToAdmin
                        false, // camelToSnakeCaseConversion
                        formFieldsForTokenIntrospect,
                        new HashMap<>() // headers
                );

                if (response == null) {
                    return;
                }

                JsonObject refreshTokenPayload = response.jsonResponse.getAsJsonObject();

                try {
                    OAuth.verifyAndUpdateIntrospectRefreshTokenPayload(main, appIdentifier, storage, refreshTokenPayload, refreshToken, oauthClient.clientId);
                } catch (StorageQueryException | TenantOrAppNotFoundException |
                         FeatureNotEnabledException | InvalidConfigException e) {
                    throw new ServletException(e);
                }

                if (!refreshTokenPayload.get("active").getAsBoolean()) {
                    // this is what ory would return for an invalid token
                    OAuthProxyHelper.handleOAuthAPIException(resp, new OAuthAPIException(
                            "token_inactive", "Token is inactive because it is malformed, expired or otherwise invalid. Token validation failed.", 401
                    ));
                    return;
                }

                formFields.put("refresh_token", internalRefreshToken);
            }

            HttpRequestForOAuthProvider.Response response = OAuthProxyHelper.proxyFormPOST(
                    main, req, resp,
                    getAppIdentifier(req),
                    enforcePublicTenantAndGetPublicTenantStorage(req),
                    clientId, // clientIdToCheck
                    "/oauth2/token", // proxyPath
                    false, // proxyToAdmin
                    false, // camelToSnakeCaseConversion
                    formFields,
                    headers // headers
            );

            if (response != null) {
                try {
                    response.jsonResponse = OAuth.transformTokens(super.main, appIdentifier, storage, response.jsonResponse.getAsJsonObject(),
                            iss, accessTokenUpdate, idTokenUpdate, useDynamicKey);

                    JsonObject m2mAccessTokenPayload = null;
                    if (grantType.equals("client_credentials")) {
                        try {
                            // decoded before the write's transaction, so no signing-key read runs while it holds
                            // a connection
                            m2mAccessTokenPayload = OAuthToken.getPayloadFromJWTToken(appIdentifier, main,
                                    response.jsonResponse.getAsJsonObject().get("access_token").getAsString());
                        } catch (TryRefreshTokenException e) {
                            throw new IllegalStateException("should never happen");
                        }
                    }

                    String gid = null;
                    String jti = null;
                    String sessionHandle = null;
                    Long accessTokenExp = null;

                    if(response.jsonResponse.getAsJsonObject().has("access_token")){
                        try {
                            JsonObject accessTokenPayload = OAuthToken.getPayloadFromJWTToken(appIdentifier, main, response.jsonResponse.getAsJsonObject().get("access_token").getAsString());
                            gid = accessTokenPayload.get("gid").getAsString();
                            jti = accessTokenPayload.get("jti").getAsString();
                            accessTokenExp = accessTokenPayload.get("exp").getAsLong();
                            if (accessTokenPayload.has("sessionHandle")) {
                                // the session's activity event is written with the OAuth session row, below
                                sessionHandle = accessTokenPayload.get("sessionHandle").getAsString();
                            }
                        } catch (TryRefreshTokenException e) {
                            //ignore, shouldn't happen
                        }
                    }

                    if (response.jsonResponse.getAsJsonObject().has("refresh_token")) {
                        String newRefreshToken = response.jsonResponse.getAsJsonObject().get("refresh_token").getAsString();
                        long refreshTokenExp = 0;
                        {
                            // Introspect the new refresh token to get the expiry
                            Map<String, String> formFieldsForTokenIntrospect = new HashMap<>();
                            formFieldsForTokenIntrospect.put("token", newRefreshToken);

                            HttpRequestForOAuthProvider.Response introspectResponse = OAuthProxyHelper.proxyFormPOST(
                                    main, req, resp,
                                    getAppIdentifier(req),
                                    enforcePublicTenantAndGetPublicTenantStorage(req),
                                    null, // clientIdToCheck
                                    "/admin/oauth2/introspect", // pathProxy
                                    true, // proxyToAdmin
                                    false, // camelToSnakeCaseConversion
                                    formFieldsForTokenIntrospect,
                                    new HashMap<>() // headers
                            );

                            if (introspectResponse != null) {
                                JsonObject refreshTokenPayload = introspectResponse.jsonResponse.getAsJsonObject();
                                refreshTokenExp = refreshTokenPayload.get("exp").getAsLong();
                            } else {
                                throw new IllegalStateException("Should never come here");
                            }
                        }

                        if (inputRefreshToken == null) {
                            // Issuing a new refresh token, always creating a mapping.
                            OAuth.createOrUpdateOauthSession(main, appIdentifier, storage, clientId, gid, newRefreshToken, null, sessionHandle, jti, refreshTokenExp,
                                    m2mAccessTokenPayload, ActivityEventType.OAUTH_TOKEN_EXCHANGE);
                        } else {
                            // Refreshing a token
                            if (!oauthClient.enableRefreshTokenRotation) {
                                OAuth.createOrUpdateOauthSession(main, appIdentifier, storage, clientId, gid, inputRefreshToken, newRefreshToken, sessionHandle, jti, refreshTokenExp,
                                        m2mAccessTokenPayload, ActivityEventType.OAUTH_TOKEN_EXCHANGE);
                                response.jsonResponse.getAsJsonObject().remove("refresh_token");
                            } else {
                                OAuth.createOrUpdateOauthSession(main, appIdentifier, storage, clientId, gid, newRefreshToken, null, sessionHandle, jti, refreshTokenExp,
                                        m2mAccessTokenPayload, ActivityEventType.OAUTH_TOKEN_EXCHANGE);
                            }
                        }
                    } else {
                        OAuth.createOrUpdateOauthSession(main, appIdentifier, storage, clientId, gid, null, null, sessionHandle, jti, accessTokenExp,
                                m2mAccessTokenPayload, ActivityEventType.OAUTH_TOKEN_EXCHANGE);
                    }

                } catch (IOException | InvalidConfigException | TenantOrAppNotFoundException | StorageQueryException
                         | InvalidKeyException | NoSuchAlgorithmException | InvalidKeySpecException
                         | JWTCreationException | JWTException | StorageTransactionLogicException
                         | UnsupportedJWTSigningAlgorithmException | OAuthClientNotFoundException e) {
                    throw new ServletException(e);
                }

                response.jsonResponse.getAsJsonObject().addProperty("status", "OK");
                super.sendJsonResponse(200, response.jsonResponse, resp);
            }
        } catch (IOException | StorageQueryException | TenantOrAppNotFoundException | BadPermissionException |
                 InvalidKeyException | NoSuchAlgorithmException | InvalidKeySpecException | NoSuchPaddingException |
                 InvalidAlgorithmParameterException | IllegalBlockSizeException | BadPaddingException |
                 InvalidConfigException e) {
            throw new ServletException(e);
        } catch (OAuthClientNotFoundException e) {
            OAuthProxyHelper.handleOAuthClientNotFoundException(resp);
        }
    }

    /**
     * Shares one non-rotating refresh between identical requests in flight at the same time.
     *
     * <p>The first request (the leader) runs {@link #handleNonRotatingRefreshWithLock} into a recorder and then
     * writes the recorded response to its own client. A request with the same {@link #sharedRefreshKey} that arrives
     * while the leader runs waits for the leader's response (or exception) and gets a copy of it, instead of taking
     * the lock and doing its own provider exchange. So identical concurrent requests cost one exchange and get the same
     * tokens. Every request, leader or follower, waits at most {@link #refreshLockWaitMillis} from its own arrival
     * and then answers {@code temporarily_unavailable} (503), like a request that cannot get the lock. A leader whose
     * limit runs out before it gets the lock does not run, and its followers are not given its 503: they try again
     * (as leader or follower) with what is left of their own limit.</p>
     *
     * <p>The key covers every input of the request, credentials included: the provider authenticates the client, so a
     * request may only receive a result it would have got itself. A request that differs in anything (another client
     * secret, scope or token payload update) is not shared and queues on the token's lock as before. The leader's
     * entry is removed before its result is published, so no result is reused once its request has ended.</p>
     */
    private void handleNonRotatingRefreshShared(
            HttpServletRequest req, HttpServletResponse resp,
            AppIdentifier appIdentifier, Storage storage, OAuthClient oauthClient,
            String externalRefreshToken, Map<String, String> formFields, Map<String, String> headers,
            String iss, JsonObject accessTokenUpdate, JsonObject idTokenUpdate, boolean useDynamicKey)
            throws IOException, ServletException {

        String key = sharedRefreshKey(appIdentifier, formFields, headers, iss, accessTokenUpdate, idTokenUpdate,
                useDynamicKey);
        // Each request waits at most refreshLockWaitMillis from its own arrival, whichever request it waits behind.
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(refreshLockWaitMillis);
        while (true) {
            CompletableFuture<CapturedResponse> mine = new CompletableFuture<>();
            CompletableFuture<CapturedResponse> inFlight = IN_FLIGHT_REFRESHES.putIfAbsent(key, mine);

            if (inFlight != null) {
                Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(),
                        "OAuth non-rotating refresh: identical refresh of token ...'"
                                + tokenSuffix(externalRefreshToken) + "' in flight — sharing its result");
                CapturedResponse shared;
                WAITING_REFRESHES.incrementAndGet();
                try {
                    shared = inFlight.get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    respondRefreshBusy(resp, appIdentifier, externalRefreshToken);
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ServletException(e);
                } catch (ExecutionException e) {
                    // The leader failed: fail the same way it did.
                    Throwable cause = e.getCause();
                    if (cause instanceof ServletException) {
                        throw (ServletException) cause;
                    }
                    if (cause instanceof IOException) {
                        throw (IOException) cause;
                    }
                    if (cause instanceof RuntimeException) {
                        throw (RuntimeException) cause;
                    }
                    if (cause instanceof Error) {
                        throw (Error) cause;
                    }
                    throw new ServletException(cause);
                } finally {
                    WAITING_REFRESHES.decrementAndGet();
                }
                if (shared == null) {
                    // The leader's own limit ran out before it got the lock, so it did not run. Its 503 is not ours:
                    // try again (as leader or follower) with what is left of this request's limit.
                    continue;
                }
                shared.writeTo(resp);
                return;
            }

            CapturedResponse result;
            try {
                CapturedResponse.Recorder recorder = new CapturedResponse.Recorder(resp);
                boolean ran = handleNonRotatingRefreshWithLock(req, recorder, appIdentifier, storage, oauthClient,
                        externalRefreshToken, formFields, headers, iss, accessTokenUpdate, idTokenUpdate,
                        useDynamicKey, deadlineNanos);
                result = ran ? recorder.capture() : null;
            } catch (IOException | ServletException | RuntimeException | Error e) {
                IN_FLIGHT_REFRESHES.remove(key, mine);
                mine.completeExceptionally(e);
                throw e;
            }
            IN_FLIGHT_REFRESHES.remove(key, mine);
            mine.complete(result); // null tells the followers that this request did not get the lock
            if (result == null) {
                respondRefreshBusy(resp, appIdentifier, externalRefreshToken);
                return;
            }
            result.writeTo(resp);
            return;
        }
    }

    /**
     * Identifies a refresh request by everything it sends to the core: app, refresh token, client credentials (body
     * fields and Authorization header), scope and other form fields, issuer, token payload updates and signing key
     * choice. Two requests with equal keys would make the same provider exchange as the same client, so they may share
     * its result. Hashed so the map holds no tokens or secrets. Unequal serialisations of equal inputs only stop a
     * request from being shared, never make two different requests share.
     */
    private static String sharedRefreshKey(AppIdentifier appIdentifier, Map<String, String> formFields,
                                           Map<String, String> headers, String iss, JsonObject accessTokenUpdate,
                                           JsonObject idTokenUpdate, boolean useDynamicKey) throws ServletException {
        JsonObject key = new JsonObject();
        key.addProperty("connectionUriDomain", appIdentifier.getConnectionUriDomain());
        key.addProperty("appId", appIdentifier.getAppId());
        JsonObject form = new JsonObject();
        new TreeMap<>(formFields).forEach(form::addProperty);
        key.add("formFields", form);
        JsonObject headerJson = new JsonObject();
        new TreeMap<>(headers).forEach(headerJson::addProperty);
        key.add("headers", headerJson);
        key.addProperty("iss", iss);
        key.add("accessTokenUpdate", accessTokenUpdate);
        key.add("idTokenUpdate", idTokenUpdate);
        key.addProperty("useDynamicKey", useDynamicKey);
        try {
            return Utils.hashSHA256(key.toString());
        } catch (NoSuchAlgorithmException e) {
            throw new ServletException(e);
        }
    }

    private void respondRefreshBusy(HttpServletResponse resp, AppIdentifier appIdentifier,
                                    String externalRefreshToken) throws IOException {
        Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                "OAuth non-rotating refresh: gave up waiting " + refreshLockWaitMillis
                        + " ms for another refresh of token ...'" + tokenSuffix(externalRefreshToken)
                        + "' — the client is refreshing this token faster than it can be served");
        OAuthProxyHelper.handleOAuthAPIException(resp, new OAuthAPIException("temporarily_unavailable",
                "Another refresh of this token is in progress. Retry later.", 503));
    }

    /**
     * Handles a non-rotating OAuth refresh token exchange with a two-layer mutex:
     *
     * <ol>
     *   <li><b>JVM {@link ReentrantLock}</b> (outer) — serialises concurrent requests within
     *       this JVM instance without holding a DB connection while waiting.</li>
     *   <li><b>DB {@code SELECT … FOR UPDATE}</b> (inner, SQL storage only) — row-level exclusive
     *       lock held for the full Hydra round-trip, serialising requests across multiple
     *       SuperTokens instances that share the same database.</li>
     * </ol>
     *
     * <p>Because the JVM lock ensures at most one thread per instance is inside the DB
     * transaction at a time, holding the connection during Hydra HTTP calls cannot exhaust
     * the connection pool.</p>
     *
     * <p>The JVM lock is waited on until {@code deadlineNanos} (a {@link System#nanoTime} value,
     * {@link #refreshLockWaitMillis} after the request arrived); a request that cannot get it in time returns
     * {@code false} without writing a response or touching the database, and the caller answers
     * {@code temporarily_unavailable} (503). The limit is per core: the request
     * holding the lock can still wait on the row lock while another core instance refreshes the same token. That wait
     * is not limited by time, but at most one request per instance can be queued on the row.</p>
     *
     * <p>For non-SQL storage backends the JVM lock alone is used (no DB-level locking).</p>
     *
     * @return {@code true} if the refresh ran and wrote its response; {@code false} if the lock was not acquired in
     *         time
     */
    private boolean handleNonRotatingRefreshWithLock(
            HttpServletRequest req, HttpServletResponse resp,
            AppIdentifier appIdentifier, Storage storage, OAuthClient oauthClient,
            String externalRefreshToken, Map<String, String> formFields, Map<String, String> headers,
            String iss, JsonObject accessTokenUpdate, JsonObject idTokenUpdate, boolean useDynamicKey,
            long deadlineNanos)
            throws IOException, ServletException {

        String lockKey = appIdentifier.getAppId() + ":" + externalRefreshToken;
        RefreshLock lock = REFRESH_LOCKS.compute(lockKey, (k, existing) -> {
            RefreshLock l = existing == null ? new RefreshLock() : existing;
            l.users++;
            return l;
        });
        try {
            boolean contended = lock.isLocked();
            if (contended) {
                Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(),
                        "OAuth non-rotating refresh: lock contended for token ...'"
                                + tokenSuffix(externalRefreshToken) + "' — queuing");
            }
            boolean acquired;
            WAITING_REFRESHES.incrementAndGet();
            try {
                acquired = lock.tryLock(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ServletException(e);
            } finally {
                WAITING_REFRESHES.decrementAndGet();
            }
            if (!acquired) {
                // Fail fast instead of queuing without bound. This request never enters the DB transaction, so each
                // core queues at most its lock holder on the FOR UPDATE row lock below (that wait is not covered by
                // the limit).
                return false;
            }
            try {
                if (storage instanceof OAuthSQLStorage) {
                    handleNonRotatingRefresh(req, resp, appIdentifier, (OAuthSQLStorage) storage, oauthClient,
                            externalRefreshToken, formFields, headers, iss, accessTokenUpdate, idTokenUpdate,
                            useDynamicKey);
                } else {
                    throw new IllegalStateException("invalid storage for OAuth");
                }
            } finally {
                lock.unlock();
            }
            return true;
        } finally {
            // Also for a request that gave up waiting: the last request to leave removes the entry.
            REFRESH_LOCKS.compute(lockKey, (k, l) -> --l.users == 0 ? null : l);
        }
    }

    /**
     * SQL path: DB transaction with {@code SELECT … FOR UPDATE} covering the full Hydra
     * round-trip. The session's activity event is written with the mapping update after the
     * exchange (see {@link OAuthSessionActivity}). The caller must already hold the JVM lock for this token.
     */
    private void handleNonRotatingRefresh(
            HttpServletRequest req, HttpServletResponse resp,
            AppIdentifier appIdentifier, OAuthSQLStorage sqlStorage, OAuthClient oauthClient,
            String externalRefreshToken, Map<String, String> formFields, Map<String, String> headers,
            String iss, JsonObject accessTokenUpdate, JsonObject idTokenUpdate, boolean useDynamicKey)
            throws IOException, ServletException {

        final JsonObject[] finalResponse = {null};
        // The activity of the session the re-signed access token carries, for the bookkeeping (or, for a session
        // tenant with its own database, the event write) after the commit.
        final OAuthSessionActivity[] activity = {null};
        // Set when the logic returns after a successful provider exchange: a failure after that is the activity
        // event write or the commit (CORE-3 diagnostics), with the gid for the log line.
        final boolean[] committingAfterExchange = {false};
        final String[] gidForCommitLog = {null};

        // Pre-warm the signing-key caches OUTSIDE the transaction so that token re-signing and JWT payload
        // verification inside the transaction below are served from cache and never borrow a second pool
        // connection while the outer connection is held. Any cold-start key creation or dynamic-key rotation
        // happens here, where this thread holds no connection. Mirrors Session#warmSigningMaterial and the
        // deadlock note on SigningKeys#getStaticKeyForAlgorithm (PLAN-017).
        try {
            SigningKeys signingKeys = SigningKeys.getInstance(appIdentifier, main);
            signingKeys.getAllKeys(); // used by getPayloadFromJWTToken to verify the exchanged access token
            if (useDynamicKey) {
                signingKeys.getLatestIssuedDynamicKey();
            } else {
                signingKeys.getStaticKeyForAlgorithm(JWTSigningKey.SupportedAlgorithms.RS256);
            }
        } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException
                 | UnsupportedJWTSigningAlgorithmException e) {
            throw new ServletException(e);
        }

        try {
            ((ActivityLogSQLStorage) sqlStorage).startAuditedTransaction(appIdentifier, con -> {
                finalResponse[0] = null;
                committingAfterExchange[0] = false;
                // Tracked purely for CORE-3 diagnostics (PLAN-017): once the provider exchange has succeeded,
                // any later failure that rolls back this transaction is a stranded-mapping risk we debug-log.
                boolean exchangeSucceeded = false;
                String gid = null;
                try {
                    // ── 1. SELECT … FOR UPDATE ─────────────────────────────────────
                    String internalToken = sqlStorage.getRefreshTokenMappingForUpdate_Transaction(
                            appIdentifier, con, externalRefreshToken);
                    // Null means no mapping yet (auth-code path stores null); fall back
                    // to using the external token directly — same as getInternalRefreshToken.
                    if (internalToken == null) {
                        internalToken = externalRefreshToken;
                    }

                    // ── 2. Introspect internal token with Hydra ────────────────────
                    Map<String, String> introspectFields = new HashMap<>();
                    introspectFields.put("token", internalToken);
                    HttpRequestForOAuthProvider.Response introspectResp = OAuthProxyHelper.proxyFormPOST(
                            main, req, resp, appIdentifier, sqlStorage,
                            null, "/admin/oauth2/introspect", true, false,
                            introspectFields, new HashMap<>());
                    if (introspectResp == null) {
                        return AuditedResult.withoutAudit(null, NOTHING_WRITTEN); // already responded
                    }

                    JsonObject refreshTokenPayload = introspectResp.jsonResponse.getAsJsonObject();
                    // Run the revocation read on the outer connection `con` (not a nested borrow) and reuse
                    // the already-loaded oauthClient for the revoke round-trip — see PLAN-017.
                    OAuth.verifyAndUpdateIntrospectRefreshTokenPayload(main, appIdentifier, sqlStorage,
                            con, refreshTokenPayload, externalRefreshToken, oauthClient);

                    if (!refreshTokenPayload.get("active").getAsBoolean()) {
                        String gidForLog = refreshTokenPayload.has("gid")
                                ? refreshTokenPayload.get("gid").getAsString() : "?";
                        Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                                "OAuth non-rotating refresh: token_inactive — ext=...'"
                                        + tokenSuffix(externalRefreshToken) + "' gid=" + gidForLog);
                        OAuthProxyHelper.handleOAuthAPIException(resp, new OAuthAPIException(
                                "token_inactive",
                                "Token is inactive because it is malformed, expired or otherwise invalid. Token validation failed.",
                                401));
                        return AuditedResult.withoutAudit(null, NOTHING_WRITTEN); // already responded
                    }

                    // ── 3. Exchange with Hydra ─────────────────────────────────────
                    // Pass clientIdToCheck = null: the client existence check is redundant here because
                    // oauthClient was already loaded and validated via OAuth.getOAuthClientById at the API
                    // entry (OAuthTokenAPI#handle), so the client provably exists for this request. A
                    // non-null clientIdToCheck would
                    // make doOAuthProxyFormPOST re-run getOAuthClientById — a non-transactional read that
                    // borrows a second pool connection while the outer `con` is held, the exact hold-and-wait
                    // nested borrow this fix removes (PLAN-017 §5.3).
                    formFields.put("refresh_token", internalToken);
                    HttpRequestForOAuthProvider.Response exchangeResp = OAuthProxyHelper.proxyFormPOST(
                            main, req, resp, appIdentifier, sqlStorage,
                            null, "/oauth2/token", false, false,
                            formFields, headers);
                    if (exchangeResp == null) {
                        Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                                "OAuth non-rotating refresh: Hydra exchange failed (null response) — ext=...'"
                                        + tokenSuffix(externalRefreshToken) + "'");
                        return AuditedResult.withoutAudit(null, NOTHING_WRITTEN); // already responded
                    }
                    // Provider has now (re)issued tokens. From here on, a rollback strands the local mapping
                    // while the provider has already rotated — the atomicity gap we log at warn below (PLAN-017 CORE-3).
                    exchangeSucceeded = true;

                    // ── 4. Transform tokens ────────────────────────────────────────
                    // useCacheOnlySigningKey = true: re-sign from the pre-warmed key caches only, so signing
                    // never borrows a second connection while `con` is held (PLAN-017).
                    exchangeResp.jsonResponse = OAuth.transformTokens(main, appIdentifier, sqlStorage,
                            exchangeResp.jsonResponse.getAsJsonObject(),
                            iss, accessTokenUpdate, idTokenUpdate, useDynamicKey, true);

                    // ── 5. Extract gid / jti / sessionHandle ───────────────────────
                    String jti = null, sessionHandle = null;
                    if (exchangeResp.jsonResponse.getAsJsonObject().has("access_token")) {
                        try {
                            // Cache-only key read: a rotation window that opened during the provider calls
                            // must not refresh the key cache (a nested transaction) while `con` is held.
                            JsonObject atPayload = OAuthToken.getPayloadFromJWTToken(appIdentifier, main,
                                    exchangeResp.jsonResponse.getAsJsonObject()
                                            .get("access_token").getAsString(), true);
                            gid = atPayload.get("gid").getAsString();
                            jti = atPayload.get("jti").getAsString();
                            if (atPayload.has("sessionHandle")) {
                                sessionHandle = atPayload.get("sessionHandle").getAsString();
                            }
                        } catch (TryRefreshTokenException e) {
                            Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(),
                                    "OAuth non-rotating refresh: gid/jti extraction from the re-signed access token"
                                            + " was skipped — ext=...'" + tokenSuffix(externalRefreshToken)
                                            + "' — " + e);
                            // ignore — shouldn't happen
                        }
                    }

                    // The session's tenant may use another storage than the one holding `con`: then its event is
                    // written after the commit, below, and nothing of it runs on `con` (PLAN-017 §5.4).
                    activity[0] = OAuthSessionActivity.of(main, appIdentifier, sqlStorage, sessionHandle,
                            ActivityEventType.OAUTH_TOKEN_EXCHANGE);

                    // ── 6. UPDATE, activity event + commit ─────────────────────────
                    if (exchangeResp.jsonResponse.getAsJsonObject().has("refresh_token")) {
                        String newInternalToken = exchangeResp.jsonResponse.getAsJsonObject()
                                .get("refresh_token").getAsString();

                        // Introspect the new Hydra token to get its expiry.
                        // Use doOAuthProxyFormPOST directly (not proxyFormPOST) so we can
                        // retry on transient OAuthAPIException without proxyFormPOST having
                        // already written an error HTTP response before returning null.
                        Map<String, String> newIntrospectFields = new HashMap<>();
                        newIntrospectFields.put("token", newInternalToken);
                        long refreshTokenExp = refreshTokenPayload.get("exp").getAsLong(); // fallback
                        boolean introspectSucceeded = false;
                        for (int attempt = 0; attempt < 3; attempt++) {
                            try {
                                if (attempt > 0) {
                                    Thread.sleep(50L << attempt); // 100 ms, 200 ms
                                }
                                HttpRequestForOAuthProvider.Response newIntrospectResp =
                                        OAuth.doOAuthProxyFormPOST(
                                                main, appIdentifier, sqlStorage, null,
                                                "/admin/oauth2/introspect", true, false,
                                                newIntrospectFields, new HashMap<>());
                                refreshTokenExp = newIntrospectResp.jsonResponse
                                        .getAsJsonObject().get("exp").getAsLong();
                                introspectSucceeded = true;
                                break;
                            } catch (OAuthAPIException e) {
                                Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                                        "OAuth non-rotating refresh: post-exchange introspect attempt "
                                                + (attempt + 1) + "/3 failed — " + e.error
                                                + " — ext=...'" + tokenSuffix(externalRefreshToken) + "'");
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        if (!introspectSucceeded) {
                            Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                                    "OAuth non-rotating refresh: post-exchange introspect exhausted all retries,"
                                            + " falling back to pre-exchange expiry="
                                            + refreshTokenExp
                                            + " — ext=...'" + tokenSuffix(externalRefreshToken) + "'");
                        }

                        try {
                            sqlStorage.updateOAuthSessionInternal_Transaction(appIdentifier, con, gid,
                                    newInternalToken, sessionHandle, jti, refreshTokenExp);
                        } catch (StorageQueryException e) {
                            // Diagnostic only (PLAN-017 CORE-3): the provider exchange already succeeded, so this
                            // rollback leaves the local mapping behind the provider (stranded-mapping risk). Logged at
                            // warn — a data-integrity divergence, per reviewer. Rethrow unchanged — no control-flow,
                            // response, retry or rollback change.
                            Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                                    "OAuth non-rotating refresh: local mapping update failed after a successful"
                                            + " provider exchange — transaction will roll back (stranded-mapping"
                                            + " risk), ext=...'" + tokenSuffix(externalRefreshToken) + "' gid="
                                            + (gid == null ? "?" : gid) + " — " + e);
                            throw e;
                        }
                    }

                    AuditedResult<Void> audited;
                    try {
                        // the session and user id mapping lookups for the event run on `con`
                        audited = activity[0].inTransaction(con, null);
                    } catch (StorageQueryException e) {
                        // Diagnostic only (PLAN-017 CORE-3), as for the update above.
                        Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                                "OAuth non-rotating refresh: activity event lookup failed after a successful"
                                        + " provider exchange — transaction will roll back (stranded-mapping"
                                        + " risk), ext=...'" + tokenSuffix(externalRefreshToken) + "' gid="
                                        + (gid == null ? "?" : gid) + " — " + e);
                        throw e;
                    }

                    exchangeResp.jsonResponse.getAsJsonObject().remove("refresh_token");
                    exchangeResp.jsonResponse.getAsJsonObject().addProperty("status", "OK");
                    finalResponse[0] = exchangeResp.jsonResponse.getAsJsonObject();
                    committingAfterExchange[0] = true;
                    gidForCommitLog[0] = gid;
                    // startAuditedTransaction writes the event on `con` and commits
                    return audited;

                } catch (IOException | TenantOrAppNotFoundException | FeatureNotEnabledException
                         | InvalidConfigException | InvalidKeyException | NoSuchAlgorithmException
                         | InvalidKeySpecException | JWTCreationException | JWTException
                         | UnsupportedJWTSigningAlgorithmException | OAuthClientNotFoundException
                         | ServletException e) {
                    if (exchangeSucceeded) {
                        // Diagnostic only (PLAN-017 CORE-3): a post-exchange step (e.g. re-signing) failed after
                        // the provider exchange succeeded, so the transaction rolls back while the provider has
                        // already rotated (stranded-mapping risk). Logged at warn — a data-integrity divergence, per
                        // reviewer. Behaviour unchanged — the same exception is still wrapped and rethrown below.
                        Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                                "OAuth non-rotating refresh: post-exchange step failed after a successful provider"
                                        + " exchange — transaction will roll back (stranded-mapping risk), ext=...'"
                                        + tokenSuffix(externalRefreshToken) + "' gid=" + (gid == null ? "?" : gid)
                                        + " — " + e);
                    }
                    throw new StorageTransactionLogicException(e);
                }
            });

        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof IOException) throw (IOException) e.actualException;
            if (e.actualException instanceof ServletException) throw (ServletException) e.actualException;
            throw new ServletException(e.actualException);
        } catch (StorageQueryException e) {
            if (committingAfterExchange[0]) {
                // Diagnostic only (PLAN-017 CORE-3): the activity event write or the commit failed even though the
                // provider exchange succeeded, so the local mapping rolls back while the provider already rotated.
                // Logged at warn — a data-integrity divergence, per reviewer. Same rollback and error response as
                // any other failure.
                Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                        "OAuth non-rotating refresh: activity event write or commit failed after a successful"
                                + " provider exchange — local mapping rolled back (stranded-mapping risk), ext=...'"
                                + tokenSuffix(externalRefreshToken) + "' gid="
                                + (gidForCommitLog[0] == null ? "?" : gidForCommitLog[0]) + " — " + e);
            }
            throw new ServletException(e);
        }

        // Send response only if the transaction committed (null = error already sent by proxyFormPOST)
        if (finalResponse[0] != null) {
            try {
                activity[0].afterCommit();
            } catch (StorageQueryException | TenantOrAppNotFoundException e) {
                throw new ServletException(e);
            }
            super.sendJsonResponse(200, finalResponse[0], resp);
        }
    }

    private static final String NOTHING_WRITTEN = "Nothing was written: the request failed and its error response "
            + "has been sent.";

    private static String tokenSuffix(String token) {
        if (token == null || token.length() <= 8) return token;
        return token.substring(token.length() - 8);
    }
}
