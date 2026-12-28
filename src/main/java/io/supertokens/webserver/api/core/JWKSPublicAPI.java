/*
 *    Copyright (c) 2023, VRAI Labs and/or its affiliates. All rights reserved.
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

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.supertokens.Main;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;

public class JWKSPublicAPI extends WebserverAPI {
    public JWKSPublicAPI(Main main) {
        super(main, "");
    }

    @Override
    protected boolean versionNeeded(HttpServletRequest req) {
        return false;
    }


    @Override
    protected boolean checkAPIKey(HttpServletRequest req) {
        return false;
    }


    @Override
    public String getPath() {
        return "/.well-known/jwks.json";
    }

    @Override
    protected boolean isAvailableInReadOnlyMode() {
        // The keys a core in read-only mode signs with have to be verifiable, so it publishes them like any other
        // core. It only reads them from the database: in read-only mode a key is never created or rotated here.
        return true;
    }

    private static final long CACHE_SECONDS_WHILE_THE_KEYS_CAN_CHANGE = 60;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        try {
            // Before the app is resolved, and each once for the whole answer: the two have to come from the same
            // state of the apps and tenants, which another thread can reload in between (see
            // getHostTheCoreDoesNotKnow). Otherwise an answer made for one app could be said to be cacheable for
            // as long as one for another is.
            String hostTheCoreDoesNotKnow = getHostTheCoreDoesNotKnow(req);
            AppIdentifier appIdentifier = this.getAppIdentifier(req);
            SigningKeys signingKeys = SigningKeys.getInstance(appIdentifier, main);
            SigningKeys.JWKSWithCacheDuration jwksWithCacheDuration =
                    signingKeys.getJWKSWithCacheDuration();
            JsonObject reply = new JsonObject();
            JsonArray jwksJsonArray = new JsonParser().parse(
                    new Gson().toJson(jwksWithCacheDuration.jwks)).getAsJsonArray();
            reply.add("keys", jwksJsonArray);
            long cacheSeconds = jwksWithCacheDuration.cacheDurationSeconds;
            if (ReadOnlyMode.isEnabled(main) && (hostTheCoreDoesNotKnow != null
                    || !jwksWithCacheDuration.hasReadOnlyModeKey)) {
                // Read-only mode, and the answer can change any moment without a key being rotated: the host is no
                // connection URI domain this core knows (the base domain is every other host, but it can also be a
                // domain a read-write core created and this core has not read of yet, whose keys are not these),
                // or the core has no key of read-only mode yet (another core creates it, and this core then starts
                // publishing and using it). A verifier that caches this answer has to come back for it soon, or it
                // would reject the first tokens signed with a key it does not have.
                cacheSeconds = Math.max(Math.min(cacheSeconds, CACHE_SECONDS_WHILE_THE_KEYS_CAN_CHANGE), 1);
            }
            resp.setHeader("Cache-Control", "max-age=" + cacheSeconds + ", must-revalidate");
            super.sendJsonResponse(200, reply, resp);
        } catch (StorageQueryException | StorageTransactionLogicException | NoSuchAlgorithmException
                 | InvalidKeySpecException | TenantOrAppNotFoundException | UnsupportedJWTSigningAlgorithmException e) {
            throw new ServletException(e);
        }
    }
}
