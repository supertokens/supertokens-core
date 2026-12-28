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
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.session.refreshToken.RefreshTokenKey;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

// Routing readiness endpoint for a core in read-only mode. Unlike /hello (which proves that one entry can be read
// from the database), /readyz answers whether this core has everything in memory that a session refresh of the
// request's app needs and that its JWKS is served from, so that a router sends refresh traffic only to a standby
// that can answer it. It reads no database and takes no lock. A core that is not in read-only mode answers "OK"
// and checks nothing, as /livez does.
public class ReadyzAPI extends WebserverAPI {

    private static final long serialVersionUID = 1L;

    public ReadyzAPI(Main main) {
        super(main, "");
    }

    @Override
    public String getPath() {
        return "/readyz";
    }

    @Override
    public RouteScope getRouteScope() {
        // Served on both ports, like /hello: a probe moves from /hello to /readyz without changing the port, and
        // it costs the data plane nothing, as it reads memory only.
        return RouteScope.ADMIN_PREFERRED;
    }

    @Override
    protected boolean versionNeeded(HttpServletRequest req) {
        // No cdi-version header required (or checked): readiness is independent of the CDI version.
        return false;
    }

    @Override
    protected boolean checkAPIKey(HttpServletRequest req) {
        // No api-key required: the probe must succeed without any credential.
        return false;
    }

    @Override
    protected boolean isAvailableInReadOnlyMode() {
        // Telling a router when a read-only core can serve session refresh is the point of this API.
        return true;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        if (!ReadOnlyMode.isEnabled(main)) {
            // A core that is not in read-only mode serves session refresh itself, and its readiness is its
            // database's, which /hello answers. Nothing is read here.
            super.sendTextResponse(200, "OK", resp);
            return;
        }

        TenantIdentifier tenantIdentifier;
        try {
            // An app or tenant the core has not loaded from its database yet can take no refresh either. In
            // read-only mode WebserverAPI answers TenantOrAppNotFoundException with 503 and Retry-After 5.
            tenantIdentifier = getTenantIdentifier(req);
        } catch (TenantOrAppNotFoundException e) {
            throw new ServletException(e);
        }
        AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();

        // Only memory is looked at: every accessor below reads cached state and never the database or a lock, so a
        // probe does not add to the load of a database that may be a replica.
        List<String> missing = new ArrayList<>();
        if (RefreshTokenKey.getCached(appIdentifier, main) == null) {
            missing.add("the refresh token signing key has not been loaded");
        }
        ReadOnlyModeSigningKey.SigningAvailability availability =
                ReadOnlyModeSigningKey.getSigningAvailability(appIdentifier, main);
        if (availability == ReadOnlyModeSigningKey.SigningAvailability.KEY_NOT_READY_YET) {
            missing.add("the read-only mode signing key is not ready yet");
        } else if (availability == ReadOnlyModeSigningKey.SigningAvailability.KEY_NOT_CONFIRMED) {
            missing.add("the read-only mode signing key has not been confirmed recently");
        }
        if (!SigningKeys.areCachesLoaded(appIdentifier, main)) {
            missing.add("the signing keys have not been loaded, or none can verify a token any more");
        }
        if (!missing.isEmpty()) {
            // Retry-After 5: the job of a read-only core reloads the apps, tenants and key caches every few seconds
            // (see ReadOnlyMode.TENANT_RELOAD_INTERVAL_SECONDS).
            resp.setHeader("Retry-After", ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
            super.sendTextResponse(503, "Read-only mode: this core is not ready to refresh sessions: "
                    + String.join("; ", missing) + ".", resp);
            return;
        }

        JsonObject reply = new JsonObject();
        reply.addProperty("status", "READY");
        super.sendJsonResponse(200, reply, resp);
    }
}
