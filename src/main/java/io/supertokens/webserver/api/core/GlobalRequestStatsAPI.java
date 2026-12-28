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

package io.supertokens.webserver.api.core;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.webserver.GlobalRequestStats;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.Arrays;

/**
 * Admin-only endpoint exposing the process-global, per-status-class request counts held by
 * {@link GlobalRequestStats}. Classified {@link RouteScope#ADMIN_ONLY}. Additive to — and independent of — the
 * per-app {@link RequestStatsAPI}. See issue #1429 / PLAN-014.
 *
 * <p>The {@code ADMIN_ONLY} scope is only enforced when the admin connector is enabled ({@code admin_port} set):
 * then this endpoint is served on the admin port and returns 404 on the main port. In the default
 * single-connector topology ({@code admin_port} unset) the port gate is inert, so this endpoint is served on the
 * main data-plane port. {@code ADMIN_ONLY} is a port-routing classification, not a standalone authentication
 * guarantee, so the endpoint carries its own credential check (see {@link #checkAPIKey}).
 *
 * <p>Auth: the counts span every connection URI domain and app on the core, so an app's own api key must not
 * unlock them. When {@code supertokens_saas_secret} is set, only that secret is accepted. Otherwise the key must
 * be one of the base config's {@code api_keys}, whatever {@code /appid-<x>/} prefix the request carries. With
 * neither configured the endpoint is open, like every other API on a core without {@code api_keys}.
 *
 * <p>Note for consumers: the counts are process-global across <em>both</em> connectors and include admin-plane
 * traffic (e.g. liveness/stats polls), and {@code total} counts every request while the buckets cover only
 * {@code 2xx}/{@code 4xx}/{@code 5xx} — so {@code total} may exceed {@code 2xx + 4xx + 5xx} and that remainder is
 * not a meaningful "other" bucket. See {@link GlobalRequestStats} for the full counting semantics.
 */
public class GlobalRequestStatsAPI extends WebserverAPI {
    private static final long serialVersionUID = 6798101567879869154L;

    public GlobalRequestStatsAPI(Main main) {
        super(main, "");
    }

    @Override
    public String getPath() {
        return "/global-request-stats";
    }

    @Override
    public RouteScope getRouteScope() {
        // Global, process-wide operational stats: served only on the admin connector.
        return RouteScope.ADMIN_ONLY;
    }

    @Override
    protected boolean isAvailableInReadOnlyMode() {
        // Counts that this core keeps in memory, and what tells an operator what a core in read-only mode answers.
        // It reads nothing, and keeps its own credential check (see doGet).
        return true;
    }

    @Override
    protected boolean versionNeeded(HttpServletRequest req) {
        // Unversioned operational endpoint — it carries no CDI-version-dependent behaviour.
        return false;
    }

    @Override
    protected boolean checkAPIKey(HttpServletRequest req) {
        // Not the default per-app check: that accepts any app's own key, and is skipped entirely for an unknown
        // /appid-<x>/ prefix. doGet checks the core-wide credential instead.
        return false;
    }

    private void assertCoreWideCredential(HttpServletRequest req) throws ServletException {
        String apiKey = getApiKeyFromRequest(req);
        if (apiKey != null) {
            apiKey = apiKey.trim();
        }
        CoreConfig baseConfig = Config.getBaseConfig(main);
        String superTokensSaaSSecret = baseConfig.getSuperTokensSaaSSecret();
        if (superTokensSaaSSecret != null) {
            if (!superTokensSaaSSecret.equals(apiKey)) {
                throw new ServletException(new APIKeyUnauthorisedException());
            }
            return;
        }
        String[] keys = baseConfig.getAPIKeys();
        if (keys != null && (apiKey == null || !Arrays.asList(keys).contains(apiKey))) {
            throw new ServletException(new APIKeyUnauthorisedException());
        }
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        assertCoreWideCredential(req);
        JsonObject stats = GlobalRequestStats.getInstance(main).getStats();
        stats.addProperty("status", "OK");
        super.sendJsonResponse(200, stats, resp);
    }
}
