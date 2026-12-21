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

package io.supertokens.webserver;

import com.google.gson.JsonElement;
import io.supertokens.Main;
import io.supertokens.StorageAndUserIdMapping;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.exceptions.QuitProgramException;
import io.supertokens.exceptions.ReadOnlyModeException;
import io.supertokens.featureflag.exceptions.FeatureNotEnabledException;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.multitenancy.exception.BadPermissionException;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.authRecipe.exceptions.UnknownUserIdException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.opentelemetry.WithinOtelSpan;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.useridmapping.UserIdType;
import io.supertokens.utils.SemVer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.filters.RemoteAddrFilter;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nullable;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public abstract class WebserverAPI extends HttpServlet {

    private static final long serialVersionUID = 1L;
    protected final Main main;
    public static final Set<SemVer> supportedVersions = new HashSet<>();
    // Test-only hook around every request, called on the servlet thread that handles it; null outside tests.
    private static volatile RequestObserver requestObserver = null;
    private String rid;

    /**
     * Determines which webserver connector(s) a route is served on when the admin connector is enabled
     * (see {@code admin_port} in {@link CoreConfig}). When the admin connector is disabled every route is
     * served on the single main connector regardless of scope, i.e. exactly as before this classification
     * existed. {@code ADMIN_PREFERRED} is a permanent, first-class state (a route may stay dual forever) and
     * is NOT a temporary step toward {@code ADMIN_ONLY}.
     *
     * <p>This is a port-routing classification, not an authentication mechanism. In particular, with the admin
     * connector disabled an {@code ADMIN_ONLY} route is served on the main port, guarded only by the usual
     * api-key / IP-allow rules — so {@code ADMIN_ONLY} on its own is not a hard access guarantee.
     */
    public enum RouteScope {
        // Served only on the main (data-plane) port; rejected with 404 on the admin port.
        DATA_PLANE,
        // Served only on the admin port; rejected with 404 on the main port.
        ADMIN_ONLY,
        // Served on both the main and the admin port.
        ADMIN_PREFERRED
    }

    static {
        supportedVersions.add(SemVer.v2_7);
        supportedVersions.add(SemVer.v2_8);
        supportedVersions.add(SemVer.v2_9);
        supportedVersions.add(SemVer.v2_10);
        supportedVersions.add(SemVer.v2_11);
        supportedVersions.add(SemVer.v2_12);
        supportedVersions.add(SemVer.v2_13);
        supportedVersions.add(SemVer.v2_14);
        supportedVersions.add(SemVer.v2_15);
        supportedVersions.add(SemVer.v2_16);
        supportedVersions.add(SemVer.v2_17);
        supportedVersions.add(SemVer.v2_18);
        supportedVersions.add(SemVer.v2_19);
        supportedVersions.add(SemVer.v2_20);
        supportedVersions.add(SemVer.v2_21);
        supportedVersions.add(SemVer.v3_0);
        supportedVersions.add(SemVer.v3_1);
        supportedVersions.add(SemVer.v4_0);
        supportedVersions.add(SemVer.v5_0);
        supportedVersions.add(SemVer.v5_1);
        supportedVersions.add(SemVer.v5_2);
        supportedVersions.add(SemVer.v5_3);
        supportedVersions.add(SemVer.v5_4);
        supportedVersions.add(SemVer.v5_5);
        supportedVersions.add(SemVer.v5_6);
        supportedVersions.add(SemVer.v5_7);
        supportedVersions.add(SemVer.v5_8);
    }

    public static SemVer getLatestCDIVersion() {
        return SemVer.v5_8;
    }

    public SemVer getLatestCDIVersionForRequest(HttpServletRequest req)
            throws ServletException {
        SemVer maxCDIVersion = getLatestCDIVersion();
        String maxCDIVersionStr = null;
        try {
            maxCDIVersionStr = Config.getConfig(
                    getAppIdentifierWithoutVerifying(req).getAsPublicTenantIdentifier(), main).getMaxCDIVersion();
        } catch (TenantOrAppNotFoundException e) {
            // ignore missing app
        }
        if (maxCDIVersionStr != null) {
            maxCDIVersion = new SemVer(maxCDIVersionStr);
        }
        return maxCDIVersion;
    }

    public WebserverAPI(Main main, String rid) {
        super();
        this.main = main;
        this.rid = rid;
        // Read here and not per request: the mode does not change while the process runs.
        this.coreRunsInReadOnlyMode = main != null && ReadOnlyMode.isEnabled(main);
    }

    private final boolean coreRunsInReadOnlyMode;

    public String getRID() {
        return this.rid;
    }

    public abstract String getPath();

    protected void sendTextResponse(int statusCode, String message, HttpServletResponse resp) throws IOException {
        resp.setStatus(statusCode);
        resp.setHeader("Content-Type", "text/html; charset=UTF-8");
        resp.getWriter().println(message);
    }

    protected void sendXMLResponse(int statusCode, String message, HttpServletResponse resp) throws IOException {
        resp.setStatus(statusCode);
        resp.setHeader("Content-Type", "text/xml; charset=UTF-8");
        resp.getWriter().println(message);
    }

    protected void sendJsonResponse(int statusCode, JsonElement json, HttpServletResponse resp) throws IOException {
        resp.setStatus(statusCode);
        resp.setHeader("Content-Type", "application/json; charset=UTF-8");
        resp.getWriter().println(json.toString());
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        this.sendTextResponse(405, "Method not supported", resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        this.sendTextResponse(405, "Method not supported", resp);
    }

    @Override
    protected void doHead(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        this.sendTextResponse(405, "Method not supported", resp);
    }

    @Override
    protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        this.sendTextResponse(405, "Method not supported", resp);
    }

    @Override
    protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        this.sendTextResponse(405, "Method not supported", resp);
    }

    @Override
    protected void doOptions(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        this.sendTextResponse(405, "Method not supported", resp);
    }

    @Override
    protected void doTrace(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        this.sendTextResponse(405, "Method not supported", resp);
    }

    private void assertThatVersionIsCompatible(SemVer version) throws ServletException {
        if (version == null) {
            throw new ServletException(new BadRequestException("cdi-version not provided"));
        }
        if (!supportedVersions.contains(version)) {
            throw new ServletException(new BadRequestException("cdi-version " + version + " not supported"));
        }
    }

    protected boolean versionNeeded(HttpServletRequest req) {
        return true;
    }

    /**
     * The connector scope for this route. Defaults to {@link RouteScope#DATA_PLANE}; the few admin/control-plane
     * routes override this. Consulted by {@link PathRouter} only when the admin connector is enabled.
     */
    public RouteScope getRouteScope() {
        return RouteScope.DATA_PLANE;
    }

    /**
     * Whether this API serves requests while the core runs in read-only mode ({@code read_only_mode}). Such a core
     * never writes to its database, so this is false by default and an API has to opt in. An API that does must work
     * with reads only, and also when the database is a replica that may not have received the latest writes yet: what
     * it cannot decide from what it reads, it reports with a {@link ReadOnlyModeException}, never as an error that
     * the caller could take for a rejected credential. Every other API is answered with 503 and a
     * {@code Retry-After} header before it runs. {@code ReadOnlyModeApiGateTest} holds the complete list.
     */
    protected boolean isAvailableInReadOnlyMode() {
        return false;
    }

    // retryAfterSeconds: what can end the reason for the 503 (see the RETRY_AFTER constants of ReadOnlyMode).
    private void sendReadOnlyModeUnavailable(HttpServletResponse resp, String message, String retryAfterSeconds)
            throws IOException {
        resp.setHeader("Retry-After", retryAfterSeconds);
        sendTextResponse(503, message, resp);
    }

    // The exception of the given type in e, also when an API had to wrap it in a ServletException to declare it.
    // null when e is any other failure.
    @Nullable
    private static <T extends Throwable> T exceptionIn(Exception e, Class<T> type) {
        Throwable cause = e instanceof ServletException ? ((ServletException) e).getRootCause() : e;
        return type.isInstance(cause) ? type.cast(cause) : null;
    }

    // What a read-only core answers for an app or a tenant it has not loaded.
    private static final String READ_ONLY_MODE_APP_OR_TENANT_UNKNOWN =
            "The core is running in read-only mode and does not know this app or tenant. Retry later.";
    // ...and when it could not read its database at all.
    private static final String READ_ONLY_MODE_DATABASE_UNREADABLE =
            "The core is running in read-only mode and could not read from its database. Retry later.";

    // How often a core in read-only mode logs that it could not read its database: at most once in this long,
    // however many requests that fails.
    private static final long DATABASE_UNREADABLE_LOG_INTERVAL_MILLIS = 10 * 1000;
    private static final AtomicLong databaseUnreadableLoggedAt = new AtomicLong();
    private static final AtomicLong databaseUnreadableRequests = new AtomicLong();

    // For a request that a core in read-only mode could not serve because its database could not be read: how
    // many requests failed that way since the last one that was logged, including this one. null when this is not
    // one to log, as another was in the last DATABASE_UNREADABLE_LOG_INTERVAL_MILLIS.
    @Nullable
    private static Long databaseUnreadableSinceLastLog() {
        long now = System.currentTimeMillis();
        long loggedAt = databaseUnreadableLoggedAt.get();
        databaseUnreadableRequests.incrementAndGet();
        if (now - loggedAt < DATABASE_UNREADABLE_LOG_INTERVAL_MILLIS
                || !databaseUnreadableLoggedAt.compareAndSet(loggedAt, now)) {
            return null;
        }
        return databaseUnreadableRequests.getAndSet(0);
    }

    // Read-only mode: the host of this request when this core does not know it as a connection URI domain, else
    // null. Such a request is handled as one for the base domain (see getConnectionUriDomain), but the host can be
    // a domain that a read-write core created while this core runs: its database can be a replica, which gets none
    // of the notifications the cores send each other and can lag behind. A credential that is read with the key of
    // the app the request names is then read for the wrong app, so the API is told (session refresh does).
    @Nullable
    protected String getHostTheCoreDoesNotKnow(HttpServletRequest req) throws ServletException {
        if (!coreRunsInReadOnlyMode) {
            return null;
        }
        String host = Utils.normalizeAndValidateConnectionUriDomain(req.getServerName(), false);
        return MultitenancyHelper.getInstance(main).isConnectionUriDomainPresentInDb(host) ? null : host;
    }

    protected String getApiKeyFromRequest(HttpServletRequest req) {
        String apiKey = req.getHeader("api-key");

        if (apiKey == null) {
            // API Key may also be passed via authoriation header
            final String AUTH_HEADER = "Authorization";
            final String BEARER_PREFIX = "bearer ";
            String authHeader = req.getHeader(AUTH_HEADER);

            if (authHeader != null && authHeader.toLowerCase().startsWith(BEARER_PREFIX)) {
                apiKey = authHeader.substring(BEARER_PREFIX.length()).trim();
            } else if (authHeader != null) {
                apiKey = authHeader.trim();
            }
        }
        return apiKey;
    }

    /**
     * Returns the config that request-level access checks (API keys, IP rules) are enforced against. It is the
     * config of the most specific of (connectionUriDomain, appId, tenantId), (connectionUriDomain, appId, public)
     * and (connectionUriDomain, public, public) that is loaded, and the base config if none of them is. Falling
     * back to an ancestor instead of skipping the check means that a request naming an app or tenant that does
     * not resolve is held to the same rules as its connection URI domain (or the base config), rather than to
     * none at all.
     */
    private CoreConfig getConfigForAccessCheck(String connectionUriDomain, String appId, String tenantId) {
        TenantIdentifier[] candidates = new TenantIdentifier[]{
                new TenantIdentifier(connectionUriDomain, appId, tenantId),
                new TenantIdentifier(connectionUriDomain, appId, null),
                new TenantIdentifier(connectionUriDomain, null, null)
        };
        for (TenantIdentifier candidate : candidates) {
            try {
                return Config.getConfig(candidate, this.main);
            } catch (TenantOrAppNotFoundException ignored) {
                // try the next, less specific, candidate
            }
        }
        return Config.getBaseConfig(this.main);
    }

    private boolean isAppLoaded(String connectionUriDomain, String appId) {
        try {
            Config.getConfig(new TenantIdentifier(connectionUriDomain, appId, null), this.main);
            return true;
        } catch (TenantOrAppNotFoundException e) {
            return false;
        }
    }

    /**
     * Enforces the API key against {@link #getConfigForAccessCheck}: the app's own keys, or those of the nearest
     * loaded ancestor (the connection URI domain's public app, then the base config) when the app does not resolve,
     * so a request naming an unknown app still needs a valid key.
     *
     * @return true if the request is authenticated for an existing app (its key passed, or the app has no API key
     * configured), false if the app or CUD does not exist on this core. In the latter case any key that passed was
     * an ancestor's, and the request is not charged to a CUD's concurrency quota.
     */
    private boolean assertThatAPIKeyCheckPasses(HttpServletRequest req) throws ServletException {
        boolean appExists = isAppLoaded(getConnectionUriDomain(req), getAppId(req));
        try {
            String apiKey = getApiKeyFromRequest(req);

            // Resolve the API keys from the app's public tenant rather than the raw request
            // tenant. api_keys is @NotConflictingInApp (identical across an app's tenants), so
            // for a real tenant this is equivalent, but it also resolves for an unknown tenant
            // segment (e.g. /ghosttenant/...) under a real app. If the app itself does not
            // resolve, the keys of the nearest loaded ancestor (the connection URI domain's
            // public app, then the base config) are enforced instead of skipping the check, so
            // such a request still needs a valid key and gets the same 401 as a wrong key.
            String[] keys = getConfigForAccessCheck(getConnectionUriDomain(req), getAppId(req), null)
                    .getAPIKeys();
            if (keys != null) {
                if (apiKey == null) {
                    throw new ServletException(new APIKeyUnauthorisedException());
                }
                apiKey = apiKey.trim();
                boolean isAuthorised = false;
                for (String key : keys) {
                    isAuthorised = isAuthorised || key.equals(apiKey);
                }
                if (isAuthorised) {
                    return appExists;
                }
            }

            // if the normal API key did not exist, or did not match the api key from the header, we try the
            // supertokens_saas_secret
            String superTokensSaaSSecret = Config.getConfig(new TenantIdentifier(null, null, null), this.main)
                    .getSuperTokensSaaSSecret();
            if (superTokensSaaSSecret != null) {
                if (apiKey == null) {
                    throw new ServletException(new APIKeyUnauthorisedException());
                }
                if (apiKey.equals(superTokensSaaSSecret)) {
                    return appExists;
                }
            }

            // if either were defined, and both failed, we throw an exception
            if (superTokensSaaSSecret != null || keys != null) {
                throw new ServletException(new APIKeyUnauthorisedException());
            }
            return appExists;
        } catch (TenantOrAppNotFoundException e) {
            // only the base config is looked up here, and it always exists; never skip the check
            throw new ServletException(new APIKeyUnauthorisedException());
        }
    }

    protected boolean shouldProtectProtectedConfig(HttpServletRequest req) throws TenantOrAppNotFoundException {
        String apiKey = getApiKeyFromRequest(req);
        String superTokensSaaSSecret = Config.getConfig(
                        new TenantIdentifier(null, null, null), this.main)
                .getSuperTokensSaaSSecret();

        if (superTokensSaaSSecret == null) {
            return false;
        }

        if (apiKey != null && apiKey.equals(superTokensSaaSSecret)) {
            return false;
        }

        return true;
    }

    protected boolean checkAPIKey(HttpServletRequest req) {
        return true;
    }

    private String getTenantId(HttpServletRequest req) {
        String path = req.getServletPath().toLowerCase();
        String apiPath = getPath().toLowerCase();
        if (!apiPath.startsWith("/")) {
            apiPath = "/" + apiPath;
        }
        if (apiPath.endsWith("/")) {
            apiPath = apiPath.substring(0, apiPath.length() - 1);
        }

        if (apiPath.isBlank() && (path.equals("") || path.equals("/"))) {
            return null;
        } else {
            if (path.matches("^/appid-[a-z0-9-]*/[a-z0-9-]+" + apiPath + "/?$")) {
                String tenantId = path.split("/")[2].toLowerCase();
                if (tenantId.equals(TenantIdentifier.DEFAULT_TENANT_ID)) {
                    return null;
                }

                if (Utils.INVALID_WORDS_FOR_TENANTID.contains(tenantId)) {
                    return null;
                }

                return tenantId;
            } else if (path.matches("^/appid-[a-z0-9-]*" + apiPath + "/?$")) {
                return null;
            } else if (path.matches("^/[a-z0-9-]+" + apiPath + "/?$")) {
                String tenantId = path.split("/")[1].toLowerCase();
                if (tenantId.equals(TenantIdentifier.DEFAULT_TENANT_ID)) {
                    return null;
                }

                if (Utils.INVALID_WORDS_FOR_TENANTID.contains(tenantId)) {
                    return null;
                }

                return tenantId;
            } else {
                return null;
            }
        }
    }

    private String getAppId(HttpServletRequest req) {
        String path = req.getServletPath().toLowerCase();
        String apiPath = getPath().toLowerCase();
        if (!apiPath.startsWith("/")) {
            apiPath = "/" + apiPath;
        }
        if (apiPath.endsWith("/")) {
            apiPath = apiPath.substring(0, apiPath.length() - 1);
        }

        if (apiPath.isBlank() && (path.equals("") || path.equals("/"))) {
            return null;
        } else {
            if (path.matches("^/appid-[a-z0-9-]*(/[a-z0-9-]+)?" + apiPath + "/?$")) {
                String appId = path.split("/")[1].toLowerCase();
                if (appId.equals("appid-public")) {
                    return null;
                }
                return appId.substring(6);
            } else {
                return null;
            }
        }
    }

    private String getConnectionUriDomain(HttpServletRequest req) throws ServletException {
        String connectionUriDomain = req.getServerName();
        connectionUriDomain = Utils.normalizeAndValidateConnectionUriDomain(connectionUriDomain, false);

        if (MultitenancyHelper.getInstance(main).isConnectionUriDomainPresentInDb(connectionUriDomain)) {
            CoreConfig baseConfig = Config.getBaseConfig(main);
            if (baseConfig.getSuperTokensLoadOnlyCUD() != null) {
                if (!connectionUriDomain.equals(baseConfig.getSuperTokensLoadOnlyCUD())) {
                    throw new ServletException(new BadRequestException("Connection URI domain is disallowed"));
                }
            }

            return connectionUriDomain;
        }

        return null;
    }

    private TenantIdentifier getTenantIdentifierWithoutVerifying(HttpServletRequest req) throws ServletException {
        return new TenantIdentifier(this.getConnectionUriDomain(req), this.getAppId(req), this.getTenantId(req));
    }

    protected TenantIdentifier getTenantIdentifier(HttpServletRequest req)
            throws ServletException, TenantOrAppNotFoundException {
        getTenantStorage(req); // ensure the tenant exists
        return new TenantIdentifier(this.getConnectionUriDomain(req), this.getAppId(req), this.getTenantId(req));
    }

    private AppIdentifier getAppIdentifierWithoutVerifying(HttpServletRequest req) throws ServletException {
        return new AppIdentifier(this.getConnectionUriDomain(req), this.getAppId(req));
    }

    @WithinOtelSpan
    protected AppIdentifier getAppIdentifier(HttpServletRequest req)
            throws ServletException, TenantOrAppNotFoundException {
        AppIdentifier appIdentifier = getAppIdentifierWithoutVerifying(req);
        StorageLayer.getStorage(appIdentifier.getAsPublicTenantIdentifier(), main); // ensure the app exists
        return appIdentifier;
    }

    /**
     * Returns true if the given AppIdentifier refers to the root CUD — empty
     * connectionUriDomain and the default app. APIs that aggregate state across
     * all CUDs use this to distinguish "give me the cluster-wide view" from
     * "give me just my CUD" requests.
     */
    protected static boolean isRootCUD(AppIdentifier appIdentifier) {
        return appIdentifier.getConnectionUriDomain().isEmpty()
                && appIdentifier.getAppId().equals(AppIdentifier.DEFAULT_APP_ID);
    }

    protected Storage getTenantStorage(HttpServletRequest req)
            throws TenantOrAppNotFoundException, ServletException {
        TenantIdentifier tenantIdentifier = new TenantIdentifier(this.getConnectionUriDomain(req), this.getAppId(req),
                this.getTenantId(req));
        return StorageLayer.getStorage(tenantIdentifier, main);
    }

    protected Storage[] enforcePublicTenantAndGetAllStoragesForApp(HttpServletRequest req)
            throws ServletException, BadPermissionException, TenantOrAppNotFoundException {

        if (getVersionFromRequest(req).greaterThanOrEqualTo(SemVer.v5_0)) {
            if (getTenantId(req) != null) {
                throw new BadPermissionException("Only public tenantId can call this app specific API");
            }
        }

        AppIdentifier appIdentifier = getAppIdentifierWithoutVerifying(req);
        return StorageLayer.getStoragesForApp(main, appIdentifier);
    }

    protected Storage enforcePublicTenantAndGetPublicTenantStorage(
            HttpServletRequest req)
            throws TenantOrAppNotFoundException, BadPermissionException, ServletException {
        if (getVersionFromRequest(req).greaterThanOrEqualTo(SemVer.v5_0)) {
            if (getTenantId(req) != null) {
                throw new BadPermissionException("Only public tenantId can call this app specific API");
            }
        }

        AppIdentifier appIdentifier = getAppIdentifier(req);
        return StorageLayer.getStorage(appIdentifier.getAsPublicTenantIdentifier(), main);
    }

    // Rejects a call made on a non-public tenant, but only from `sinceVersion` onwards. Used by app-specific
    // APIs that historically accepted a tenant in the path and are being restricted to the public tenant from a
    // specific CDI version, so older clients keep their existing (looser) behaviour.
    protected void enforcePublicTenantFromVersion(HttpServletRequest req, SemVer sinceVersion)
            throws BadPermissionException, ServletException {
        if (getVersionFromRequest(req).greaterThanOrEqualTo(sinceVersion) && getTenantId(req) != null) {
            throw new BadPermissionException("Only public tenantId can call this app specific API");
        }
    }

    protected StorageAndUserIdMapping getStorageAndUserIdMappingForTenantSpecificApi(
            HttpServletRequest req, String userId, UserIdType userIdType)
            throws StorageQueryException, TenantOrAppNotFoundException, UnknownUserIdException, ServletException {
        return getStorageAndUserIdMappingForTenantSpecificApi(req, userId, userIdType, false);
    }

    // ignoreUserIdMappingOptOut: see StorageLayer.findStorageAndUserIdMappingForUser. Only for the API that removes
    // a user from a tenant.
    protected StorageAndUserIdMapping getStorageAndUserIdMappingForTenantSpecificApi(
            HttpServletRequest req, String userId, UserIdType userIdType, boolean ignoreUserIdMappingOptOut)
            throws StorageQueryException, TenantOrAppNotFoundException, UnknownUserIdException, ServletException {
        TenantIdentifier tenantIdentifier = new TenantIdentifier(this.getConnectionUriDomain(req), this.getAppId(req),
                this.getTenantId(req));
        return StorageLayer.findStorageAndUserIdMappingForUser(main, tenantIdentifier, userId,
                userIdType, ignoreUserIdMappingOptOut);
    }

    protected StorageAndUserIdMapping enforcePublicTenantAndGetStorageAndUserIdMappingForAppSpecificApi(
            HttpServletRequest req, String userId, UserIdType userIdType, boolean isCallFromAuthRecipeAPI)
            throws StorageQueryException, TenantOrAppNotFoundException, UnknownUserIdException, ServletException,
            BadPermissionException {
        return enforcePublicTenantAndGetStorageAndUserIdMappingForAppSpecificApi(req, userId, userIdType,
                isCallFromAuthRecipeAPI, false);
    }

    // ignoreUserIdMappingOptOut: see StorageLayer.findStorageAndUserIdMappingForUser. Only for the remove-mapping
    // and delete-user APIs, and for the session list and remove APIs of an app under disable_user_id_mapping_force.
    protected StorageAndUserIdMapping enforcePublicTenantAndGetStorageAndUserIdMappingForAppSpecificApi(
            HttpServletRequest req, String userId, UserIdType userIdType, boolean isCallFromAuthRecipeAPI,
            boolean ignoreUserIdMappingOptOut)
            throws StorageQueryException, TenantOrAppNotFoundException, UnknownUserIdException, ServletException,
            BadPermissionException {
        AppIdentifier appIdentifier = getAppIdentifierWithoutVerifying(req);
        Storage[] storages = enforcePublicTenantAndGetAllStoragesForApp(req);
        try {
            return StorageLayer.findStorageAndUserIdMappingForUser(
                    main, appIdentifier, storages, userId, userIdType, ignoreUserIdMappingOptOut);
        } catch (UnknownUserIdException e) {
            if (isCallFromAuthRecipeAPI) {
                throw e;
            }

            return new StorageAndUserIdMapping(enforcePublicTenantAndGetPublicTenantStorage(req), null);
        }
    }

    protected boolean checkIPAccess(HttpServletRequest req, HttpServletResponse resp)
            throws ServletException, IOException {
        // An unknown tenant falls back to the app's public-tenant IP rules, and an unknown app to the connection
        // URI domain's (or the base config's) rules, rather than skipping IP access control.
        CoreConfig config = getConfigForAccessCheck(getConnectionUriDomain(req), getAppId(req), getTenantId(req));
        String allow = config.getIpAllowRegex();
        String deny = config.getIpDenyRegex();
        if (allow == null && deny == null) {
            return true;
        }
        RemoteAddrFilter filter = new RemoteAddrFilter();
        if (allow != null) {
            try {
                filter.setAllow(allow);
            } catch (PatternSyntaxException e) {
                throw new RuntimeException("should never happen");
            }
        }
        if (deny != null) {
            try {
                filter.setDeny(deny);
            } catch (PatternSyntaxException e) {
                throw new RuntimeException("should never happen");
            }
        }
        filter.setDenyStatus(403);

        final boolean[] isAllowed = {false};
        FilterChain dummyFilterChain = new FilterChain() {
            @Override
            public void doFilter(ServletRequest request, ServletResponse response)
                    throws IOException, ServletException {
                isAllowed[0] = true;
            }
        };

        filter.doFilter(req, resp, dummyFilterChain);
        return isAllowed[0];
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RequestObserver observer = requestObserver;
        if (observer == null) {
            serviceRequest(req, resp);
            return;
        }
        observer.onRequestStart(req);
        try {
            serviceRequest(req, resp);
        } finally {
            observer.onRequestEnd(req);
        }
    }

    private boolean isOnAdminConnector(HttpServletRequest req) {
        CoreConfig baseConfig = Config.getBaseConfig(main);
        return baseConfig.isAdminConnectorEnabled() && req.getLocalPort() == baseConfig.getAdminPort();
    }

    private void serviceRequest(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        TenantIdentifier tenantIdentifier = null;
        ConcurrencyLimiter limiter = null;
        boolean acquired = false;
        boolean acquiredGlobalOnly = false;
        try {
            tenantIdentifier = getTenantIdentifierWithoutVerifying(req);

            if (!this.checkIPAccess(req, resp)) {
                // IP access denied and the filter has already sent the response
                return;
            }

            boolean authenticatedForAnExistingApp = false;
            if (this.checkAPIKey(req)) {
                authenticatedForAnExistingApp = assertThatAPIKeyCheckPasses(req);
            }

            // In read-only mode only the APIs that opted in are served (see isAvailableInReadOnlyMode). The others
            // are answered here: after the API-key check, so that a caller without a key learns nothing, and before
            // the concurrency cap and any database work, so that a rejected request costs neither.
            if (!isAvailableInReadOnlyMode() && coreRunsInReadOnlyMode) {
                Logging.info(main, tenantIdentifier,
                        "API called: " + req.getRequestURI() + ". Method: " + req.getMethod()
                                + ". Not served: the core runs in read-only mode.", false);
                sendReadOnlyModeUnavailable(resp,
                        "This API is not available while the core runs in read-only mode.",
                        ReadOnlyMode.RETRY_AFTER_NOT_SERVED_SECONDS);
                return;
            }

            // Per-CUD in-flight concurrency cap, enforced only while the request pool is saturated. The CUD comes
            // from the Host header, which any client sets, so a request is charged to a CUD's quota only once it
            // has passed the API-key check for an app that exists under that CUD. Everything else on the main
            // connector (routes without an API-key check such as /hello, /livez, /.well-known/jwks.json and the
            // not-found handler; paths naming an app that does not exist; unknown CUDs) is only counted toward
            // the process-wide saturation and is never capped: otherwise unauthenticated traffic, e.g. slow
            // request bodies, could fill a chosen CUD's quota and get its real traffic 429'd. IP-denied requests
            // were answered, and requests failing the key check have thrown, before this point. Both checks only
            // read the in-memory config, so a capped request is still rejected before any DB work. The cap is a CUD-level setting,
            // so it is read from the CUD's base tenant: an unknown tenant segment under a real app is still
            // capped. Requests on the admin connector skip the limiter entirely: they run on their own thread
            // pool, so they neither count toward the main pool's saturation nor get capped.
            if (!isOnAdminConnector(req)) {
                if (!authenticatedForAnExistingApp) {
                    ConcurrencyLimiter.acquireGlobalOnly(main);
                    acquiredGlobalOnly = true;
                } else {
                    try {
                        TenantIdentifier cudBaseTenant =
                                new TenantIdentifier(tenantIdentifier.getConnectionUriDomain(), null, null);
                        int limit = Config.getConfig(cudBaseTenant, main).getMaxConcurrentRequestsPerCud();
                        int saturationThreshold = Config.getBaseConfig(main).getConcurrencyCapSaturationThreshold();
                        limiter = ConcurrencyLimiter.getInstance(main, tenantIdentifier);
                        if (!limiter.tryAcquire(limit, saturationThreshold)) {
                            // counters were already rolled back by tryAcquire; nothing to release. onRejected
                            // records the rejection for observability (RequestStats counter, ProcessState, one
                            // rate-limited WARN).
                            limiter.onRejected(main, tenantIdentifier, limit);
                            resp.setHeader("Retry-After", "1");
                            sendTextResponse(429, "Too many concurrent requests for this tenant", resp);
                            return;
                        }
                        acquired = true;
                    } catch (TenantOrAppNotFoundException e) {
                        // the CUD was removed since the key check (no base tenant): count it toward saturation only
                        ConcurrencyLimiter.acquireGlobalOnly(main);
                        acquiredGlobalOnly = true;
                    }
                }
            }

            SemVer version = getVersionFromRequest(req);

            // Check for CDI version for multitenancy
            if (version.lesserThan(SemVer.v3_0) &&
                    !tenantIdentifier.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID)) {
                sendTextResponse(404, "Not found", resp);
                return;
            }

            if (this.versionNeeded(req)) {
                assertThatVersionIsCompatible(version);
                Logging.info(main, tenantIdentifier,
                        "API called: " + req.getRequestURI() + ". Method: " + req.getMethod() + ". Version: " + version,
                        false);
            } else {
                Logging.info(main, tenantIdentifier,
                        "API called: " + req.getRequestURI() + ". Method: " + req.getMethod(), false);
            }
            super.service(req, resp);

        } catch (Exception e) {
            ReadOnlyModeException readOnlyModeException = exceptionIn(e, ReadOnlyModeException.class);
            if (readOnlyModeException != null) {
                // The core runs in read-only mode and could not answer from what it reads (for example because the
                // database is a replica that lags behind). The caller should keep its credentials and try again, so
                // this is an expected answer and not an error.
                Logging.debug(main, tenantIdentifier, "Read-only mode: " + readOnlyModeException.getMessage());
                sendReadOnlyModeUnavailable(resp, readOnlyModeException.getMessage(),
                        readOnlyModeException.retryAfterSeconds);
                return;
            }
            if (coreRunsInReadOnlyMode) {
                TenantOrAppNotFoundException appOrTenantNotFound = exceptionIn(e, TenantOrAppNotFoundException.class);
                if (appOrTenantNotFound != null) {
                    // The app or tenant can be one that a read-write core created while this core runs and that
                    // this core has not read from the database again yet (it does so every few seconds, and its
                    // database can be a replica that lags behind). That is not a final answer: the caller is told to
                    // try again instead of being told that the app or tenant does not exist.
                    Logging.debug(main, tenantIdentifier,
                            "Read-only mode: app or tenant not loaded => " + appOrTenantNotFound.getMessage());
                    sendReadOnlyModeUnavailable(resp, READ_ONLY_MODE_APP_OR_TENANT_UNKNOWN,
                            ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
                    return;
                }
                StorageQueryException notRead = exceptionIn(e, StorageQueryException.class);
                if (notRead != null) {
                    // The database of a read-only core can be a replica that is briefly away, and every API it
                    // serves reads it. What went wrong is logged, for the operator; the caller gets a retry and
                    // none of the database's own words about it. It is logged once in a while and not per request:
                    // a database that is away fails every request, and all of them saying so would leave no room
                    // for anything else in the log.
                    Long failedRequests = databaseUnreadableSinceLastLog();
                    if (failedRequests != null) {
                        Logging.error(main, tenantIdentifier, "Read-only mode: could not read from the database for "
                                + req.getMethod() + " " + req.getRequestURI() + " (" + failedRequests
                                + " request(s) that way since the last such line)", Main.isTesting, notRead);
                    }
                    sendReadOnlyModeUnavailable(resp, READ_ONLY_MODE_DATABASE_UNREADABLE,
                            ReadOnlyMode.RETRY_AFTER_LAG_SECONDS);
                    return;
                }
            }
            Logging.error(main, tenantIdentifier,
                    "API threw an exception: " + req.getMethod() + " " + req.getRequestURI(),
                    Main.isTesting, e);

            if (e instanceof QuitProgramException) {
                main.wakeUpMainThreadToShutdown();
            } else if (e instanceof TenantOrAppNotFoundException) {
                sendTextResponse(400,
                        "AppId or tenantId not found => " + ((TenantOrAppNotFoundException) e).getMessage(),
                        resp);
            } else if (e instanceof FeatureNotEnabledException) {
                sendTextResponse(402, e.getMessage(), resp);
            } else if (e instanceof BadPermissionException) {
                sendTextResponse(403, e.getMessage(), resp);
            } else if (e instanceof ServletException) {
                ServletException se = (ServletException) e;
                Throwable rootCause = se.getRootCause();
                if (rootCause instanceof BadRequestException) {
                    sendTextResponse(400, rootCause.getMessage(), resp);
                } else if (rootCause instanceof FeatureNotEnabledException) {
                    sendTextResponse(402, rootCause.getMessage(), resp);
                } else if (rootCause instanceof APIKeyUnauthorisedException) {
                    sendTextResponse(401, "Invalid API key", resp);
                } else if (rootCause instanceof TenantOrAppNotFoundException) {
                    sendTextResponse(400,
                            "AppId or tenantId not found => " + ((TenantOrAppNotFoundException) rootCause).getMessage(),
                            resp);
                } else if (rootCause instanceof BadPermissionException) {
                    sendTextResponse(403, rootCause.getMessage(), resp);
                } else {
                    String msg = rootCause.toString();
                    msg = maskDBPassword(msg);
                    sendTextResponse(500, msg, resp);
                }
            } else {
                String msg = e.toString();
                msg = maskDBPassword(msg);
                sendTextResponse(500, msg, resp);
            }
        } finally {
            // release on every exit path (incl. QuitProgramException and the 500 fallback) if we acquired
            if (acquired) {
                limiter.release();
            }
            if (acquiredGlobalOnly) {
                ConcurrencyLimiter.releaseGlobalOnly(main);
            }
            if (tenantIdentifier != null) {
                // Process-global, per-status-class counts (across all apps). Counted here, in the finally, so the
                // early returns above (429 cap rejection, IP-filter denial, the pre-3.0 CDI tenant 404) are
                // counted too. Keyed at the base tenant so it never throws for an unknown app. Requests that fail
                // tenant resolution (tenantIdentifier == null) are intentionally not counted here.
                GlobalRequestStats.getInstance(main).incrementForStatus(resp.getStatus());
            }
        }
        Logging.info(main, tenantIdentifier, "API ended: " + req.getRequestURI() + ". Method: " + req.getMethod(),
                false);

        if (tenantIdentifier != null) {
            try {
                RequestStats.getInstance(main, tenantIdentifier.toAppIdentifier()).updateRequestStats();
            } catch (TenantOrAppNotFoundException e) {
                // Ignore the error as we would have already sent the response for tenantNotFound
            }
        }
    }

    public static String maskDBPassword(String log) {
        String regex = "(\\|db_pass\\|)(.*?)(\\|db_pass\\|)";

        Matcher matcher = Pattern.compile(regex).matcher(log);
        StringBuffer maskedLog = new StringBuffer();

        while (matcher.find()) {
            String maskedPassword = "*".repeat(8);
            matcher.appendReplacement(maskedLog, "|" + maskedPassword + "|");
        }

        matcher.appendTail(maskedLog);
        return maskedLog.toString();
    }

    protected String getRIDFromRequest(HttpServletRequest req) {
        return req.getHeader("rId");
    }

    public SemVer getMinCDIVersionForRequest(HttpServletRequest req) throws ServletException {
        String minCDIVersionStr = null;
        try {
            minCDIVersionStr = Config.getConfig(
                    getAppIdentifierWithoutVerifying(req).getAsPublicTenantIdentifier(), main).getMinCDIVersion();
        } catch (TenantOrAppNotFoundException e) {
            // ignore missing app; there is no configured minimum to enforce
        }
        if (minCDIVersionStr != null) {
            return new SemVer(minCDIVersionStr);
        }
        return null;
    }

    protected SemVer getVersionFromRequest(HttpServletRequest req) throws ServletException {
        SemVer maxCDIVersion = getLatestCDIVersionForRequest(req);
        String version = req.getHeader("cdi-version");

        if (version != null) {
            SemVer versionFromRequest;
            try {
                versionFromRequest = new SemVer(version);
            } catch (RuntimeException e) {
                throw new ServletException(new BadRequestException("cdi-version header is invalid"));
            }

            if (versionFromRequest.greaterThan(maxCDIVersion)) {
                throw new ServletException(
                        new BadRequestException("cdi-version " + versionFromRequest + " not supported"));
            }

            SemVer minCDIVersion = getMinCDIVersionForRequest(req);
            if (minCDIVersion != null && versionFromRequest.lesserThan(minCDIVersion)) {
                throw new ServletException(new BadRequestException(
                        "cdi-version " + versionFromRequest + " is lower than the minimum allowed version "
                                + minCDIVersion));
            }

            return versionFromRequest;
        }

        return maxCDIVersion;
    }

    public static class BadRequestException extends Exception {
        private static final long serialVersionUID = -5014892660208978125L;

        public BadRequestException(String msg) {
            super(msg);
        }
    }

    // Observes the start and end of each request on the servlet thread that handles it, e.g. so a test can measure
    // per-thread state for exactly one API call.
    public interface RequestObserver {
        void onRequestStart(HttpServletRequest req);

        void onRequestEnd(HttpServletRequest req);
    }

    // Installs the observer for requests that start from now on (null removes it) and returns the previous one.
    @TestOnly
    public static RequestObserver setRequestObserverForTesting(RequestObserver observer) {
        RequestObserver previous = requestObserver;
        requestObserver = observer;
        return previous;
    }

    protected static class APIKeyUnauthorisedException extends Exception {

        private static final long serialVersionUID = 6058119187747009809L;

        public APIKeyUnauthorisedException() {
            super();
        }
    }
}
