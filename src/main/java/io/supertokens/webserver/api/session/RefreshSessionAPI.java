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

package io.supertokens.webserver.api.session;

import com.google.gson.JsonObject;
import io.supertokens.ActiveUsers;
import io.supertokens.config.Config;
import io.supertokens.Main;
import io.supertokens.exceptions.AccessTokenPayloadError;
import io.supertokens.exceptions.AccessTokenValidityOutOfRangeException;
import io.supertokens.exceptions.TokenTheftDetectedException;
import io.supertokens.exceptions.UnauthorisedException;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.output.Logging;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.pluginInterface.RECIPE_ID;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.session.Session;
import io.supertokens.session.accessToken.AccessToken;
import io.supertokens.session.info.SessionInformationHolder;
import io.supertokens.utils.SemVer;
import io.supertokens.utils.Utils;
import io.supertokens.webserver.InputParser;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

public class RefreshSessionAPI extends WebserverAPI {
    private static final long serialVersionUID = 7142317017402226537L;

    public RefreshSessionAPI(Main main) {
        super(main, RECIPE_ID.SESSION.toString());
    }

    @Override
    public String getPath() {
        return "/recipe/session/refresh";
    }

    @Override
    protected boolean isAvailableInReadOnlyMode() {
        // Session refresh keeps working on a read-only core, in a degraded form: the refresh token is checked
        // against the database and a new access token is minted, but nothing is written, so the refresh token is
        // not rotated. See Session.refreshSessionReadOnly.
        return true;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        SemVer version = super.getVersionFromRequest(req);

        // API is app specific, but session is updated based on tenantId obtained from the refreshToken
        JsonObject input = InputParser.parseJsonObjectOrThrowError(req);
        String refreshToken = InputParser.parseStringOrThrowError(input, "refreshToken", false);
        String antiCsrfToken = InputParser.parseStringOrThrowError(input, "antiCsrfToken", true);
        Boolean enableAntiCsrf = InputParser.parseBooleanOrThrowError(input, "enableAntiCsrf", false);
        Boolean useDynamicSigningKey = version.greaterThanOrEqualTo(SemVer.v3_0)
                ? InputParser.parseBooleanOrThrowError(input, "useDynamicSigningKey", version.lesserThan(SemVer.v5_0))
                : null;
        // Optional per-mint access token validity override (ms), CDI >= 5.6 only (PLAN-002 decision 11).
        // Shorten-only; validated against the configured access_token_validity in Session.refreshSession.
        Long accessTokenValidity = version.greaterThanOrEqualTo(SemVer.v5_6)
                ? InputParser.parseLongOrThrowError(input, "accessTokenValidity", true)
                : null;

        assert enableAntiCsrf != null;
        assert refreshToken != null;

        TenantIdentifier tenantIdentifierForLogging = null;
        try {
            tenantIdentifierForLogging = getTenantIdentifier(req);
        } catch (TenantOrAppNotFoundException e) {
            throw new ServletException(e);
        }

        try {
            // Before the app is resolved, and not as an argument of the call below: the two have to come from the
            // same state of the apps and tenants, which another thread can reload in between (see
            // getHostTheCoreDoesNotKnow).
            String hostTheCoreDoesNotKnow = getHostTheCoreDoesNotKnow(req);
            AppIdentifier appIdentifier = this.getAppIdentifier(req);
            AccessToken.VERSION accessTokenVersion = AccessToken.getAccessTokenVersionForCDI(version);

            // Skip the userid_mapping lookup and the activity-log write when the same session user_id was
            // marked active recently. With default 1h access tokens and diverse user_ids this gate rarely
            // fires — refreshes are typically further apart than the throttle window. Its real value is
            // capping the blast radius of refresh loops, burst patterns (e.g. many tabs refreshing at once),
            // and load tests that concentrate on a small user set; it is not expected to move the needle on
            // steady-state per-request latency. This short-circuit is itself part of the throttle, so it is
            // bypassed (every refresh records) when activity_log_throttle_enabled is off. The refresh asks this
            // with the session's user_id inside its transaction (SQL storages only) and, when it says yes, writes
            // the token_refresh event in that same transaction.
            boolean throttleEnabled = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main)
                    .getActivityLogThrottleEnabled();
            boolean[] recordedTokenRefresh = new boolean[1];
            SessionInformationHolder sessionInfo = Session.refreshSession(appIdentifier, main,
                    refreshToken, antiCsrfToken,
                    enableAntiCsrf, accessTokenVersion,
                    useDynamicSigningKey == null ? null : Boolean.FALSE.equals(useDynamicSigningKey), version,
                    accessTokenValidity, sessionUserId -> {
                        recordedTokenRefresh[0] = !throttleEnabled
                                || !ActiveUsers.wasRecentlyActive(appIdentifier, sessionUserId);
                        return recordedTokenRefresh[0];
                    }, hostTheCoreDoesNotKnow);

            if (throttleEnabled && recordedTokenRefresh[0]) {
                // Mark by the session's user_id so the next refresh can short-circuit the mapping lookup, not
                // just the write. Meaningful only while throttling is on.
                ActiveUsers.markRecentlyActive(appIdentifier, sessionInfo.session.userId);
            }

            JsonObject result = sessionInfo.toJsonObject();

            if (version.greaterThanOrEqualTo(SemVer.v2_21)) {
                result.remove("idRefreshToken");
            }

            // A read-only core does not rotate the refresh token, so it serves the one it was given. A backend
            // whose SDK leaves the client's credentials alone when a refresh response carries none can be spared a
            // late degraded response undoing a rotation a read-write core made in the meantime: it sets
            // read_only_mode_returns_refresh_token to false, and the refresh token is left out here, as is the
            // anti-CSRF token the client already has (see Session.refreshSessionReadOnly).
            if (ReadOnlyMode.isEnabled(main)
                    && !Config.getBaseConfig(main).isReadOnlyModeReturnsRefreshToken()) {
                result.remove("refreshToken");
            }

            if (version.lesserThan(SemVer.v3_0)) {
                result.get("session").getAsJsonObject().remove("tenantId");
            }
            if (version.lesserThan(SemVer.v4_0)) {
                result.get("session").getAsJsonObject().remove("recipeUserId");
            }
            result.addProperty("status", "OK");
            super.sendJsonResponse(200, result, resp);
        } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException |
                 UnsupportedJWTSigningAlgorithmException e) {
            throw new ServletException(e);
        } catch (AccessTokenValidityOutOfRangeException e) {
            throw new ServletException(new BadRequestException(e.getMessage()));
        } catch (AccessTokenPayloadError | UnauthorisedException e) {
            Logging.debug(main, tenantIdentifierForLogging,
                    Utils.exceptionStacktraceToString(e));
            JsonObject reply = new JsonObject();
            reply.addProperty("status", "UNAUTHORISED");
            reply.addProperty("message", e.getMessage());
            // CDI >= 5.6: a recent refresh-token reuse reported as UNAUTHORISED carries its subtype so
            // consumers can route recent-reuse vs ordinary unauthorised. Null on every other unauthorised.
            if (e instanceof UnauthorisedException && ((UnauthorisedException) e).reuseSubtype != null) {
                reply.addProperty("recentTokenReuseSubtype", ((UnauthorisedException) e).reuseSubtype.name());
            }
            super.sendJsonResponse(200, reply, resp);
        } catch (TokenTheftDetectedException e) {
            Logging.debug(main, tenantIdentifierForLogging,
                    Utils.exceptionStacktraceToString(e));
            JsonObject reply = new JsonObject();
            reply.addProperty("status", "TOKEN_THEFT_DETECTED");

            JsonObject session = new JsonObject();
            session.addProperty("handle", e.sessionHandle);
            session.addProperty("userId", e.primaryUserId);
            session.addProperty("recipeUserId", e.recipeUserId);
            reply.add("session", session);
            // CDI >= 5.6 refresh-time detection carries the reuse subtype (RECENT_PREV / ORPHANED_BRANCH /
            // STALE_LINEAGE); null on legacy (CDI <= 5.4) theft so those responses stay byte-identical.
            if (e.reuseSubtype != null) {
                reply.addProperty("recentTokenReuseSubtype", e.reuseSubtype.name());
            }

            super.sendJsonResponse(200, reply, resp);
        }
    }
}
