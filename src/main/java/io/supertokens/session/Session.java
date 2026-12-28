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

package io.supertokens.session;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ActiveUsers;
import io.supertokens.pluginInterface.auditlog.ActivityEventType;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditLogEvent;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.ResourceDistributor;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.exceptions.AccessTokenPayloadError;
import io.supertokens.exceptions.AccessTokenValidityOutOfRangeException;
import io.supertokens.exceptions.ReadOnlyModeException;
import io.supertokens.exceptions.RefreshTokenReuseSubtype;
import io.supertokens.exceptions.TokenTheftDetectedException;
import io.supertokens.exceptions.TryRefreshTokenException;
import io.supertokens.exceptions.UnauthorisedException;
import io.supertokens.output.Logging;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeStorage;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.authRecipe.LoginMethod;
import io.supertokens.pluginInterface.authRecipe.sqlStorage.AuthRecipeSQLStorage;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.session.SessionStorage;
import io.supertokens.pluginInterface.session.noSqlStorage.SessionNoSQLStorage_1;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.pluginInterface.useridmapping.LockedUser;
import io.supertokens.pluginInterface.useridmapping.UserLockingStorage;
import io.supertokens.pluginInterface.useridmapping.UserNotFoundForLockingException;
import io.supertokens.pluginInterface.useridmapping.sqlStorage.UserIdMappingSQLStorage;
import io.supertokens.session.accessToken.AccessToken;
import io.supertokens.session.accessToken.AccessToken.AccessTokenInfo;
import io.supertokens.session.info.SessionInfo;
import io.supertokens.session.info.SessionInformationHolder;
import io.supertokens.session.info.TokenInfo;
import io.supertokens.session.jwt.JWT;
import io.supertokens.session.refreshToken.RefreshToken;
import io.supertokens.session.refreshToken.RefreshTokenKey;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.useridmapping.UserIdMapping;
import io.supertokens.useridmapping.UserIdMappingOptOut;
import io.supertokens.useridmapping.UserIdType;
import io.supertokens.utils.SemVer;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SignatureException;
import java.security.spec.InvalidKeySpecException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import io.supertokens.auditlog.UnauditedTransaction;

public class Session {

    // Test-only hook fired inside createNewSession, under the account-linking user lock, immediately before
    // the session row is inserted. Lets a test hold the lock at that exact point to deterministically
    // interleave session creation with a concurrent unlinkAccounts (GHSA-2pc4-vw9j-454c). Null in production.
    private static volatile Runnable createSessionBeforeInsertHook = null;

    @TestOnly
    public static void setCreateSessionBeforeInsertHook(Runnable hook) {
        createSessionBeforeInsertHook = hook;
    }

    // Validates the optional per-mint access token validity override (PLAN-002 decision 11, CDI >= 5.6).
    // Shorten-only: 0 < param <= the tenant's effective configured access_token_validity. Out-of-range is a hard
    // rejection (mapped to a 400 by the webserver), never a clamp. A null override (the common case) is a no-op.
    // access_token_validity is @NotConflictingInApp, so the tenant's value is the whole app's value.
    private static void validateAccessTokenValidityOverride(TenantIdentifier tenantIdentifier, Main main,
                                                            @Nullable Long accessTokenValidity)
            throws TenantOrAppNotFoundException, AccessTokenValidityOutOfRangeException {
        if (accessTokenValidity == null) {
            return;
        }
        long configuredValidity = Config.getConfig(tenantIdentifier, main).getAccessTokenValidityInMillis();
        if (accessTokenValidity <= 0 || accessTokenValidity > configuredValidity) {
            throw new AccessTokenValidityOutOfRangeException(
                    "accessTokenValidity must be greater than 0 and at most the configured access_token_validity ("
                            + configuredValidity + " ms)");
        }
    }

    @TestOnly
    public static SessionInformationHolder createNewSession(TenantIdentifier tenantIdentifier, Storage storage,
                                                            Main main,
                                                            @Nonnull String recipeUserId,
                                                            @Nonnull JsonObject userDataInJWT,
                                                            @Nonnull JsonObject userDataInDatabase)
            throws NoSuchAlgorithmException, StorageQueryException, InvalidKeyException,
            InvalidKeySpecException, StorageTransactionLogicException, SignatureException, IllegalBlockSizeException,
            BadPaddingException, InvalidAlgorithmParameterException, NoSuchPaddingException, UnauthorisedException,
            JWT.JWTException, UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError {
        try {
            return createNewSession(tenantIdentifier, storage, main, recipeUserId, userDataInJWT, userDataInDatabase,
                    false, AccessToken.getLatestVersion(), false);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static SessionInformationHolder createNewSession(Main main,
                                                            @Nonnull String recipeUserId,
                                                            @Nonnull JsonObject userDataInJWT,
                                                            @Nonnull JsonObject userDataInDatabase)
            throws NoSuchAlgorithmException, StorageQueryException, InvalidKeyException,
            InvalidKeySpecException, StorageTransactionLogicException, SignatureException, IllegalBlockSizeException,
            BadPaddingException, InvalidAlgorithmParameterException, NoSuchPaddingException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError {
        Storage storage = StorageLayer.getStorage(main);
        try {
            return createNewSession(
                    ResourceDistributor.getAppForTesting(), storage, main,
                    recipeUserId, userDataInJWT, userDataInDatabase, false, AccessToken.getLatestVersion(), false);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    // @TestOnly overload carrying a per-mint access token validity override (PLAN-002 decision 11); lets tests
    // exercise the shortened-validity mint and its range validation directly.
    @TestOnly
    public static SessionInformationHolder createNewSession(Main main,
                                                            @Nonnull String recipeUserId,
                                                            @Nonnull JsonObject userDataInJWT,
                                                            @Nonnull JsonObject userDataInDatabase,
                                                            @Nullable Long accessTokenValidity)
            throws NoSuchAlgorithmException, StorageQueryException, InvalidKeyException,
            InvalidKeySpecException, StorageTransactionLogicException, SignatureException, IllegalBlockSizeException,
            BadPaddingException, InvalidAlgorithmParameterException, NoSuchPaddingException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, AccessTokenValidityOutOfRangeException {
        Storage storage = StorageLayer.getStorage(main);
        try {
            return createNewSession(
                    ResourceDistributor.getAppForTesting(), storage, main,
                    recipeUserId, userDataInJWT, userDataInDatabase, false, AccessToken.getLatestVersion(), false,
                    accessTokenValidity);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static SessionInformationHolder createNewSession(Main main, @Nonnull String recipeUserId,
                                                            @Nonnull JsonObject userDataInJWT,
                                                            @Nonnull JsonObject userDataInDatabase,
                                                            boolean enableAntiCsrf, AccessToken.VERSION version,
                                                            boolean useStaticKey)
            throws NoSuchAlgorithmException, StorageQueryException, InvalidKeyException,
            InvalidKeySpecException, StorageTransactionLogicException, SignatureException, IllegalBlockSizeException,
            BadPaddingException, InvalidAlgorithmParameterException, NoSuchPaddingException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError {
        Storage storage = StorageLayer.getStorage(main);
        try {
            return createNewSession(
                    ResourceDistributor.getAppForTesting(), storage, main,
                    recipeUserId, userDataInJWT, userDataInDatabase, enableAntiCsrf, version, useStaticKey);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    public static SessionInformationHolder createNewSession(TenantIdentifier tenantIdentifier, Storage storage,
                                                            Main main, @Nonnull String recipeUserId,
                                                            @Nonnull JsonObject userDataInJWT,
                                                            @Nonnull JsonObject userDataInDatabase,
                                                            boolean enableAntiCsrf, AccessToken.VERSION version,
                                                            boolean useStaticKey)
            throws NoSuchAlgorithmException, StorageQueryException, InvalidKeyException,
            InvalidKeySpecException, StorageTransactionLogicException, SignatureException, IllegalBlockSizeException,
            BadPaddingException, InvalidAlgorithmParameterException, NoSuchPaddingException, AccessTokenPayloadError,
            UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException {
        try {
            return createNewSession(tenantIdentifier, storage, main, recipeUserId, userDataInJWT, userDataInDatabase,
                    enableAntiCsrf, version, useStaticKey, null);
        } catch (AccessTokenValidityOutOfRangeException e) {
            // Unreachable: a null override never fails range validation. Kept off this legacy signature so
            // existing callers are unaffected.
            throw new IllegalStateException(e);
        }
    }

    // accessTokenValidity (ms): the optional per-mint access token validity override (PLAN-002 decision 11,
    // CDI >= 5.6). null keeps the configured access_token_validity. When set it is validated shorten-only
    // (0 < param <= configured) - out-of-range throws AccessTokenValidityOutOfRangeException (the webserver
    // maps it to a 400, never a clamp). Nothing about the override is persisted.
    public static SessionInformationHolder createNewSession(TenantIdentifier tenantIdentifier, Storage storage,
                                                            Main main, @Nonnull String recipeUserId,
                                                            @Nonnull JsonObject userDataInJWT,
                                                            @Nonnull JsonObject userDataInDatabase,
                                                            boolean enableAntiCsrf, AccessToken.VERSION version,
                                                            boolean useStaticKey, @Nullable Long accessTokenValidity)
            throws NoSuchAlgorithmException, StorageQueryException, InvalidKeyException,
            InvalidKeySpecException, StorageTransactionLogicException, SignatureException, IllegalBlockSizeException,
            BadPaddingException, InvalidAlgorithmParameterException, NoSuchPaddingException, AccessTokenPayloadError,
            UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException,
            AccessTokenValidityOutOfRangeException {
        validateAccessTokenValidityOverride(tenantIdentifier, main, accessTokenValidity);
        // Reject a protected claim in the JWT payload before the session row is written. The access token is
        // minted after the locked insert (GHSA-2pc4-vw9j-454c), so leaving this to AccessTokenInfo.toJSON() would
        // fail the request but keep the session row. V1/V2 nest the payload under userData, so nothing collides.
        AccessTokenInfo.withoutDegradedClaim(userDataInJWT);
        if (version != AccessToken.VERSION.V1 && version != AccessToken.VERSION.V2 &&
                Arrays.stream(AccessTokenInfo.getRequiredAndProtectedProps(version)).anyMatch(userDataInJWT::has)) {
            throw new AccessTokenPayloadError("The user payload contains protected field");
        }
        String sessionHandle = UUID.randomUUID().toString();
        if (!tenantIdentifier.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID)) {
            sessionHandle += "_" + tenantIdentifier.getTenantId();
        }

        String primaryUserId = recipeUserId;
        String antiCsrfToken = enableAntiCsrf ? UUID.randomUUID().toString() : null;

        if (storage.getType() == STORAGE_TYPE.SQL) {
            io.supertokens.pluginInterface.useridmapping.UserIdMapping userIdMapping = UserIdMapping.getUserIdMapping(
                    main, tenantIdentifier.toAppIdentifier(), storage, recipeUserId, UserIdType.EXTERNAL);
            if (userIdMapping != null) {
                recipeUserId = userIdMapping.superTokensUserId;
            }
            final String recipeUserIdSupertokens = recipeUserId;

            // The recipe user's external id is independent of account link/unlink, so resolve it before
            // the lock. It goes into the tokens and the session row.
            HashMap<String, String> recipeExternal = UserIdMapping.getUserIdMappingForSuperTokensUserIds(
                    main, tenantIdentifier.toAppIdentifier(), storage,
                    new ArrayList<>(Arrays.asList(recipeUserIdSupertokens)));
            final String recipeUserIdExternal = recipeExternal.getOrDefault(recipeUserIdSupertokens,
                    recipeUserIdSupertokens);

            final TokenInfo refreshToken = RefreshToken.createNewRefreshToken(tenantIdentifier, main,
                    sessionHandle, recipeUserIdExternal, null, antiCsrfToken);
            final String refreshTokenHash2 = Utils.hashSHA256(Utils.hashSHA256(refreshToken.token));

            UserLockingStorage lockingStorage = (UserLockingStorage) storage;
            SessionSQLStorage sessionStorage = (SessionSQLStorage) StorageUtils.getSessionStorage(storage);
            final JsonObject userDataInDatabaseF = userDataInDatabase;
            final JsonObject userDataInJWTF = userDataInJWT;
            final boolean useStaticKeyF = useStaticKey;
            final String sessionHandleF = sessionHandle;

            String primaryUserIdSupertokens;
            try {
                // Resolve the primary user id and insert the session under the same user lock that account
                // link/unlink take, in one transaction. This serializes session creation with unlinkAccounts:
                // the session is either created against the current identity and then caught by the unlink's
                // in-transaction revocation, or created after the unlink resolves the new identity. Closes the
                // window where a session created concurrently with an unlink survived it (GHSA-2pc4-vw9j-454c).
                ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
                primaryUserIdSupertokens = auditStorage.startAuditedTransaction(tenantIdentifier.toAppIdentifier(),
                        con -> {
                    try {
                        LockedUser locked = lockingStorage.lockUser(tenantIdentifier.toAppIdentifier(), con,
                                recipeUserIdSupertokens);
                        String pid = locked.getPrimaryUserId() != null ? locked.getPrimaryUserId()
                                : recipeUserIdSupertokens;
                        Runnable beforeInsert = createSessionBeforeInsertHook;
                        if (beforeInsert != null) {
                            beforeInsert.run();
                        }
                        sessionStorage.createNewSession_Transaction(con, tenantIdentifier, sessionHandleF,
                                recipeUserIdExternal, refreshTokenHash2, userDataInDatabaseF, refreshToken.expiry,
                                userDataInJWTF, refreshToken.createdTime, useStaticKeyF);
                        // Session creation writes its own session_create activity row (ActiveUsers.updateLastActive,
                        // below), so the locked insert itself carries no audit event.
                        return AuditedResult.withoutAudit(pid, "Session creation writes its own session_create "
                                + "activity row; the locked insert serializes with account link/unlink "
                                + "(GHSA-2pc4-vw9j-454c).");
                    } catch (UserNotFoundForLockingException | TenantOrAppNotFoundException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                });
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof UserNotFoundForLockingException) {
                    // The recipe user is not in the account-linking table, so no unlink can target it and
                    // there is no race to guard against. Fall back to the unlocked insert.
                    primaryUserIdSupertokens = recipeUserIdSupertokens;
                    sessionStorage.createNewSession(tenantIdentifier, sessionHandle, recipeUserIdExternal,
                            refreshTokenHash2, userDataInDatabase, refreshToken.expiry, userDataInJWT,
                            refreshToken.createdTime, useStaticKey);
                } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                } else {
                    throw e;
                }
            }

            // External id for the primary user id resolved under the lock (may differ from the recipe id).
            HashMap<String, String> primaryExternal = UserIdMapping.getUserIdMappingForSuperTokensUserIds(
                    main, tenantIdentifier.toAppIdentifier(), storage,
                    new ArrayList<>(Arrays.asList(primaryUserIdSupertokens)));
            primaryUserId = primaryExternal.getOrDefault(primaryUserIdSupertokens, primaryUserIdSupertokens);

            TokenInfo accessToken = AccessToken.createNewAccessToken(tenantIdentifier, main, sessionHandle,
                    recipeUserIdExternal, primaryUserId, Utils.hashSHA256(refreshToken.token), null, userDataInJWT,
                    antiCsrfToken, null, version, useStaticKey, true, accessTokenValidity); // fresh mint: apply jitter

            // The one activity row for this session (unthrottled): feeds the last-active fold and records the
            // handle. SuperTokens (not external) ids: the fold credits primary_or_recipe_user_id and guards it
            // against app_id_to_user_id, which holds SuperTokens ids.
            ActiveUsers.updateLastActive(tenantIdentifier, storage, main, recipeUserIdSupertokens,
                    primaryUserIdSupertokens, sessionHandle, ActivityEventType.SESSION_CREATE);

            TokenInfo idRefreshToken = new TokenInfo(UUID.randomUUID().toString(), refreshToken.expiry,
                    refreshToken.createdTime);
            return new SessionInformationHolder(
                    new SessionInfo(sessionHandle, primaryUserId, recipeUserIdExternal, userDataInJWT,
                            tenantIdentifier.getTenantId()),
                    accessToken,
                    refreshToken, idRefreshToken, antiCsrfToken);
        }

        // Non-SQL storage: no account linking, so no lock is needed.
        final TokenInfo refreshToken = RefreshToken.createNewRefreshToken(tenantIdentifier, main,
                sessionHandle, recipeUserId, null,
                antiCsrfToken);

        TokenInfo accessToken = AccessToken.createNewAccessToken(tenantIdentifier, main, sessionHandle,
                recipeUserId, primaryUserId, Utils.hashSHA256(refreshToken.token), null, userDataInJWT, antiCsrfToken,
                null, version, useStaticKey, true, accessTokenValidity); // fresh mint: apply jitter

        StorageUtils.getSessionStorage(storage)
                .createNewSession(tenantIdentifier, sessionHandle, recipeUserId,
                        Utils.hashSHA256(Utils.hashSHA256(refreshToken.token)), userDataInDatabase, refreshToken.expiry,
                        userDataInJWT, refreshToken.createdTime, useStaticKey);

        // The one activity row for this session (unthrottled): feeds the last-active fold and records the handle.
        ActiveUsers.updateLastActive(tenantIdentifier, storage, main, recipeUserId, primaryUserId, sessionHandle,
                ActivityEventType.SESSION_CREATE);

        TokenInfo idRefreshToken = new TokenInfo(UUID.randomUUID().toString(), refreshToken.expiry,
                refreshToken.createdTime);
        return new SessionInformationHolder(
                new SessionInfo(sessionHandle, primaryUserId, recipeUserId, userDataInJWT,
                        tenantIdentifier.getTenantId()),
                accessToken,
                refreshToken, idRefreshToken, antiCsrfToken);
    }

    @TestOnly
    public static SessionInformationHolder regenerateToken(Main main,
                                                           @Nonnull String token,
                                                           @Nullable JsonObject userDataInJWT)
            throws StorageQueryException, StorageTransactionLogicException,
            UnauthorisedException, InvalidKeySpecException, SignatureException, NoSuchAlgorithmException,
            InvalidKeyException, JWT.JWTException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TryRefreshTokenException {
        try {
            return regenerateToken(ResourceDistributor.getAppForTesting().toAppIdentifier(), main, token, userDataInJWT);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    /*
     * Question: If the incoming access token is expired, do we throw try refresh token error and not update the db?
     * We should update in database, in SDK session object and not throw an error, nor set any cookie. This is
     * because, the user has already verified the session for this API. If it has expired, the refresh API will be
     * called, and the new JWT info will be set in the token then.
     *
     * Question: If the incoming session has been revoked, do we throw an unauthorised error?
     * Yes. It's important that the user knows that this has happened.
     *
     * Question: If this regenerates session tokens, while another API revokes it, then how will that work?
     * This is OK since the other API will cause a clearing of idRefreshToken and this will not set that. This means
     * that next API call, only the access token will go and that will not pass. In fact, it will be removed.
     *
     *
     */
    public static SessionInformationHolder regenerateToken(AppIdentifier appIdentifier, Main main,
                                                           @Nonnull String token,
                                                           @Nullable JsonObject userDataInJWT)
            throws StorageQueryException, StorageTransactionLogicException,
            UnauthorisedException, InvalidKeySpecException, SignatureException, NoSuchAlgorithmException,
            InvalidKeyException, JWT.JWTException, TryRefreshTokenException,
            UnsupportedJWTSigningAlgorithmException,
            AccessTokenPayloadError, TenantOrAppNotFoundException {

        // We assume the token has already been verified at this point. It may be expired or JWT signing key may have
        // changed for it...
        AccessTokenInfo accessToken = AccessToken.getInfoFromAccessTokenWithoutVerifying(appIdentifier, token);
        TenantIdentifier tenantIdentifier = accessToken.tenantIdentifier;
        Storage storage = StorageLayer.getStorage(accessToken.tenantIdentifier, main);
        io.supertokens.pluginInterface.session.SessionInfo sessionInfo = getSession(tenantIdentifier, storage,
                accessToken.sessionHandle);
        JsonObject newJWTUserPayload = userDataInJWT == null ? sessionInfo.userDataInJWT
                : userDataInJWT;
        updateSession(tenantIdentifier, storage, accessToken.sessionHandle, null, newJWTUserPayload,
                accessToken.version);

        // if the above succeeds but the below fails, it's OK since the client will get server error and will try
        // again. In this case, the JWT data will be updated again since the API will get the old JWT. In case there
        // is a refresh call, the new JWT will get the new data.
        if (accessToken.expiryTime < System.currentTimeMillis()) {
            // in this case, we set the should not set the access token in the response since they will have to call
            // the refresh API anyway.
            return new SessionInformationHolder(
                    new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId, accessToken.recipeUserId,
                            newJWTUserPayload,
                            tenantIdentifier.getTenantId()), null, null, null,
                    null);
        }

        TokenInfo newAccessToken = AccessToken.createNewAccessToken(tenantIdentifier, main,
                accessToken.sessionHandle, accessToken.recipeUserId, accessToken.primaryUserId,
                accessToken.refreshTokenHash1, accessToken.parentRefreshTokenHash1, newJWTUserPayload,
                accessToken.antiCsrfToken, accessToken.expiryTime, accessToken.version, sessionInfo.useStaticKey,
                false, null, null, accessToken.isDegraded());

        return new SessionInformationHolder(
                new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId, accessToken.recipeUserId,
                        newJWTUserPayload,
                        tenantIdentifier.getTenantId()),
                new TokenInfo(newAccessToken.token, newAccessToken.expiry, newAccessToken.createdTime), null, null,
                null);
    }

    @Deprecated
    public static SessionInformationHolder regenerateTokenBeforeCDI2_21(AppIdentifier appIdentifier, Main main,
                                                                        @Nonnull String token,
                                                                        @Nullable JsonObject userDataInJWT)
            throws StorageQueryException, StorageTransactionLogicException,
            UnauthorisedException, InvalidKeySpecException, SignatureException, NoSuchAlgorithmException,
            InvalidKeyException, JWT.JWTException, TryRefreshTokenException,
            UnsupportedJWTSigningAlgorithmException,
            AccessTokenPayloadError, TenantOrAppNotFoundException {

        // We assume the token has already been verified at this point. It may be expired or JWT signing key may have
        // changed for it...
        AccessTokenInfo accessToken = AccessToken.getInfoFromAccessTokenWithoutVerifying(appIdentifier, token);
        TenantIdentifier tenantIdentifier = accessToken.tenantIdentifier;
        Storage storage = StorageLayer.getStorage(accessToken.tenantIdentifier, main);
        io.supertokens.pluginInterface.session.SessionInfo sessionInfo = getSession(tenantIdentifier, storage,
                accessToken.sessionHandle);
        JsonObject newJWTUserPayload = userDataInJWT == null ? sessionInfo.userDataInJWT
                : userDataInJWT;
        updateSessionBeforeCDI2_21(
                tenantIdentifier, storage,
                accessToken.sessionHandle, null, newJWTUserPayload);

        // if the above succeeds but the below fails, it's OK since the client will get server error and will try
        // again. In this case, the JWT data will be updated again since the API will get the old JWT. In case there
        // is a refresh call, the new JWT will get the new data.
        if (accessToken.expiryTime < System.currentTimeMillis()) {
            // in this case, we set the should not set the access token in the response since they will have to call
            // the refresh API anyway.
            return new SessionInformationHolder(
                    new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId, accessToken.recipeUserId,
                            newJWTUserPayload,
                            tenantIdentifier.getTenantId()), null, null, null,
                    null);
        }

        TokenInfo newAccessToken = AccessToken.createNewAccessToken(accessToken.tenantIdentifier, main,
                accessToken.sessionHandle,
                accessToken.recipeUserId, accessToken.primaryUserId,
                accessToken.refreshTokenHash1, accessToken.parentRefreshTokenHash1, newJWTUserPayload,
                accessToken.antiCsrfToken, accessToken.expiryTime, accessToken.version, sessionInfo.useStaticKey,
                false, null, null, accessToken.isDegraded());

        return new SessionInformationHolder(
                new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId, accessToken.recipeUserId,
                        newJWTUserPayload,
                        tenantIdentifier.getTenantId()),
                new TokenInfo(newAccessToken.token, newAccessToken.expiry, newAccessToken.createdTime), null, null,
                null);
    }

    @TestOnly
    public static SessionInformationHolder getSession(Main main, @Nonnull String token, @Nullable String antiCsrfToken,
                                                      boolean enableAntiCsrf, Boolean doAntiCsrfCheck,
                                                      boolean checkDatabase)
            throws StorageQueryException,
            StorageTransactionLogicException, TryRefreshTokenException, UnauthorisedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError {
        // No CDI version supplied -> legacy (CDI <= 5.4) verify semantics, byte-identical to before the
        // stateless-verification work. Existing tests keep exercising the old behaviour through this overload.
        return getSession(main, token, antiCsrfToken, enableAntiCsrf, doAntiCsrfCheck, checkDatabase, SemVer.v5_4);
    }

    @TestOnly
    public static SessionInformationHolder getSession(Main main, @Nonnull String token, @Nullable String antiCsrfToken,
                                                      boolean enableAntiCsrf, Boolean doAntiCsrfCheck,
                                                      boolean checkDatabase, SemVer cdiVersion)
            throws StorageQueryException,
            StorageTransactionLogicException, TryRefreshTokenException, UnauthorisedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError {
        try {
            return getSession(ResourceDistributor.getAppForTesting().toAppIdentifier(), main, token, antiCsrfToken, enableAntiCsrf,
                    doAntiCsrfCheck, checkDatabase, cdiVersion);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    // Legacy overload without an explicit CDI version -> CDI <= 5.4 verify semantics. Retained so callers and
    // tests that predate stateless verification keep compiling and behaving identically.
    public static SessionInformationHolder getSession(AppIdentifier appIdentifier, Main main, @Nonnull String token,
                                                      @Nullable String antiCsrfToken,
                                                      boolean enableAntiCsrf, Boolean doAntiCsrfCheck,
                                                      boolean checkDatabase) throws StorageQueryException,
            StorageTransactionLogicException, TryRefreshTokenException, UnauthorisedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TenantOrAppNotFoundException {
        return getSession(appIdentifier, main, token, antiCsrfToken, enableAntiCsrf, doAntiCsrfCheck, checkDatabase,
                SemVer.v5_4);
    }

    // pass antiCsrfToken to disable csrf check for this request
    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static SessionInformationHolder getSession(AppIdentifier appIdentifier, Main main, @Nonnull String token,
                                                      @Nullable String antiCsrfToken,
                                                      boolean enableAntiCsrf, Boolean doAntiCsrfCheck,
                                                      boolean checkDatabase, SemVer cdiVersion)
            throws StorageQueryException,
            StorageTransactionLogicException, TryRefreshTokenException, UnauthorisedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TenantOrAppNotFoundException {

        AccessTokenInfo accessToken = AccessToken.getInfoFromAccessToken(appIdentifier, main, token,
                doAntiCsrfCheck && enableAntiCsrf);
        TenantIdentifier tenantIdentifier = accessToken.tenantIdentifier;
        Storage storage = StorageLayer.getStorage(accessToken.tenantIdentifier, main);

        if (enableAntiCsrf && doAntiCsrfCheck
                && (antiCsrfToken == null || !antiCsrfToken.equals(accessToken.antiCsrfToken))) {
            throw new TryRefreshTokenException("anti-csrf check failed");
        }

        io.supertokens.pluginInterface.session.SessionInfo sessionInfoForBlacklisting = null;
        if (checkDatabase) {
            sessionInfoForBlacklisting = StorageUtils.getSessionStorage(storage)
                    .getSession(tenantIdentifier, accessToken.sessionHandle);
            if (sessionInfoForBlacklisting == null) {
                throw new UnauthorisedException("Either the session has ended or has been blacklisted");
            }
        }

        boolean payloadChanged = sessionInfoForBlacklisting != null && !accessToken.userData.equals(
                AccessTokenInfo.sessionPayload(sessionInfoForBlacklisting.userDataInJWT));
        if (cdiVersion.greaterThanOrEqualTo(SemVer.v5_6)) {
            // ===== CDI >= 5.6: stateless verification (PLAN-002 unit 6, decisions 5-6). No DB write and no
            // token mint on any path; rotation now happens exclusively at refresh (unit 5). The
            // parentRefreshTokenHash1 == null precondition on the legacy early-return is dropped: any validly
            // signed, unexpired token short-circuits here. =====
            Boolean payloadUpdateAvailable = null;
            if (checkDatabase) {
                // sessionInfoForBlacklisting is non-null (existence checked above).
                // Fork rejection (decision 5 / option J): the access token's refresh lineage must still match
                // current or prev; otherwise its branch was rotated out -> force a refresh, where the real reuse
                // checks live. Not TOKEN_THEFT: a >= 2-generation-old still-unexpired in-flight token is a benign
                // false positive, so Unauthorised makes it cost one refresh round-trip and nothing more.
                String currentHash = sessionInfoForBlacklisting.refreshTokenHash2;
                String prevHash = sessionInfoForBlacklisting.prevRefreshTokenHash2;
                boolean lineageOk;
                try {
                    String tokenHash2 = Utils.hashSHA256(accessToken.refreshTokenHash1);
                    lineageOk = tokenHash2.equals(currentHash) || tokenHash2.equals(prevHash);
                    if (!lineageOk && accessToken.parentRefreshTokenHash1 != null) {
                        // Covers un-promoted-child tokens minted by old-CDI refreshes (parent still current/prev).
                        String parentHash2 = Utils.hashSHA256(accessToken.parentRefreshTokenHash1);
                        lineageOk = parentHash2.equals(currentHash) || parentHash2.equals(prevHash);
                    }
                } catch (NoSuchAlgorithmException e) {
                    throw new IllegalStateException(e);
                }
                if (!lineageOk) {
                    throw new UnauthorisedException("rotated-out token branch; refresh required");
                }
                // H3: report payload staleness as a read-only flag (computed from data already fetched); the
                // implicit verify-time token swap is gone. No token is minted here.
                payloadUpdateAvailable = payloadChanged;
            }
            return new SessionInformationHolder(
                    new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId, accessToken.recipeUserId,
                            accessToken.userData, tenantIdentifier.getTenantId()),
                    null, null, null, null, payloadUpdateAvailable);
        }

        if (accessToken.parentRefreshTokenHash1 == null && !payloadChanged) {
            // this means that the refresh token associated with this access token is
            // already the parent - and JWT payload doesn't need to be updated.
            return new SessionInformationHolder(
                    new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId, accessToken.recipeUserId,
                            accessToken.userData,
                            tenantIdentifier.getTenantId()), null, null,
                    null, null);
        }

        ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.GET_SESSION_NEW_TOKENS, null);

        if (StorageUtils.getSessionStorage(storage).getType() == STORAGE_TYPE.SQL) {
            SessionSQLStorage sessionStorage = (SessionSQLStorage) StorageUtils.getSessionStorage(storage);
            try {
                CoreConfig config = Config.getConfig(tenantIdentifier, main);
                warmSigningMaterial(tenantIdentifier, main);
                return sessionStorage.startTransaction(con -> {
                    try {

                        io.supertokens.pluginInterface.session.SessionInfo sessionInfo = sessionStorage
                                .getSessionInfo_Transaction(tenantIdentifier, con,
                                        accessToken.sessionHandle);

                        if (sessionInfo == null) {
                            sessionStorage.commitTransaction(con);
                            throw new UnauthorisedException("Session missing in db");
                        }

                        boolean promote = accessToken.parentRefreshTokenHash1 != null && sessionInfo.refreshTokenHash2
                                .equals(Utils.hashSHA256(accessToken.parentRefreshTokenHash1));
                        if (promote
                                || sessionInfo.refreshTokenHash2.equals(Utils.hashSHA256(accessToken.refreshTokenHash1))
                                || payloadChanged) {
                            if (promote) {
                                // Dual-write invariant (PLAN-002 decision 10): a write that changes
                                // refresh_token_hash_2 also records the retired hash as prev and the rotation
                                // timestamp, so sessions migrate safely across CDI versions in both directions.
                                long now = System.currentTimeMillis();
                                sessionStorage.updateSessionInfo_Transaction(tenantIdentifier, con,
                                        accessToken.sessionHandle,
                                        Utils.hashSHA256(accessToken.refreshTokenHash1),
                                        sessionInfo.refreshTokenHash2, now,
                                        now + config.getRefreshTokenValidityInMillis(), sessionInfo.useStaticKey);
                            }
                            sessionStorage.commitTransaction(con);

                            TokenInfo newAccessToken = remintAfterVerification(tenantIdentifier, main,
                                    accessToken, sessionInfo.userDataInJWT, sessionInfo.useStaticKey);

                            return new SessionInformationHolder(
                                    new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId,
                                            accessToken.recipeUserId,
                                            sessionInfo.userDataInJWT, tenantIdentifier.getTenantId()),
                                    new TokenInfo(newAccessToken.token, newAccessToken.expiry,
                                            newAccessToken.createdTime),
                                    null, null, null);
                        }

                        sessionStorage.commitTransaction(con);
                        return new SessionInformationHolder(
                                new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId,
                                        accessToken.recipeUserId, accessToken.userData,
                                        tenantIdentifier.getTenantId()),
                                // here we purposely use accessToken.userData instead of sessionInfo.userDataInJWT
                                // because we are not returning a new access token
                                null, null, null, null);
                    } catch (UnauthorisedException | NoSuchAlgorithmException |
                             InvalidKeyException | InvalidKeySpecException | SignatureException |
                             UnsupportedJWTSigningAlgorithmException | AccessTokenPayloadError |
                             TenantOrAppNotFoundException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                });
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof UnauthorisedException) {
                    throw (UnauthorisedException) e.actualException;
                } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                if (e.actualException instanceof AccessTokenPayloadError) {
                    throw (AccessTokenPayloadError) e.actualException;
                }
                throw e;
            }
        } else if (StorageUtils.getSessionStorage(storage).getType() ==
                STORAGE_TYPE.NOSQL_1) {
            SessionNoSQLStorage_1 sessionStorage = (SessionNoSQLStorage_1) StorageUtils.getSessionStorage(storage);
            while (true) {
                try {

                    io.supertokens.pluginInterface.session.noSqlStorage.SessionInfoWithLastUpdated sessionInfo =
                            sessionStorage
                                    .getSessionInfo_Transaction(accessToken.sessionHandle);

                    if (sessionInfo == null) {
                        throw new UnauthorisedException("Session missing in db");
                    }

                    boolean promote = accessToken.parentRefreshTokenHash1 != null && sessionInfo.refreshTokenHash2
                            .equals(Utils.hashSHA256(accessToken.parentRefreshTokenHash1));
                    if (promote || sessionInfo.refreshTokenHash2.equals(Utils.hashSHA256(accessToken.refreshTokenHash1))
                            || payloadChanged) {
                        if (promote) {
                            boolean success = sessionStorage.updateSessionInfo_Transaction(accessToken.sessionHandle,
                                    Utils.hashSHA256(accessToken.refreshTokenHash1),
                                    System.currentTimeMillis() + Config.getConfig(tenantIdentifier, main)
                                            .getRefreshTokenValidityInMillis(),
                                    sessionInfo.lastUpdatedSign, sessionInfo.useStaticKey);
                            if (!success) {
                                continue;
                            }
                        }

                        TokenInfo newAccessToken = remintAfterVerification(tenantIdentifier, main,
                                accessToken, sessionInfo.userDataInJWT, sessionInfo.useStaticKey);

                        return new SessionInformationHolder(
                                new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId,
                                        accessToken.recipeUserId,
                                        sessionInfo.userDataInJWT, tenantIdentifier.getTenantId()),
                                new TokenInfo(newAccessToken.token, newAccessToken.expiry, newAccessToken.createdTime),
                                null, null, null);
                    }

                    return new SessionInformationHolder(
                            new SessionInfo(accessToken.sessionHandle, accessToken.primaryUserId,
                                    accessToken.recipeUserId, accessToken.userData,
                                    tenantIdentifier.getTenantId()),
                            // here we purposely use accessToken.userData instead of sessionInfo.userDataInJWT
                            // because we are not returning a new access token
                            null, null, null, null);
                } catch (NoSuchAlgorithmException | InvalidKeyException
                         | InvalidKeySpecException | SignatureException e) {
                    throw new StorageTransactionLogicException(e);
                }
            }
        } else {
            throw new UnsupportedOperationException("");
        }
    }

    // Before CDI 5.6, verification can promote a child refresh token or update the payload. Neither is a
    // refresh: a degraded access token must keep its original expiry and marker, even on a read-write core.
    private static TokenInfo remintAfterVerification(TenantIdentifier tenant, Main main, AccessTokenInfo token,
                                                     JsonObject payload, boolean useStaticKey)
            throws StorageQueryException, StorageTransactionLogicException, InvalidKeyException,
            NoSuchAlgorithmException, InvalidKeySpecException, SignatureException, TenantOrAppNotFoundException,
            AccessTokenPayloadError, UnsupportedJWTSigningAlgorithmException {
        if (token.version == AccessToken.VERSION.V1 && !token.isDegraded()) {
            return AccessToken.createNewAccessTokenV1(tenant, main, token.sessionHandle, token.recipeUserId,
                    token.refreshTokenHash1, null, payload, token.antiCsrfToken);
        }
        return AccessToken.createNewAccessToken(tenant, main, token.sessionHandle, token.recipeUserId,
                token.primaryUserId, token.refreshTokenHash1, null, payload, token.antiCsrfToken,
                token.isDegraded() ? token.expiryTime : null, token.version, useStaticKey, false, null, null,
                token.isDegraded());
    }

    @TestOnly
    public static SessionInformationHolder refreshSession(Main main, @Nonnull String refreshToken,
                                                          @Nullable String antiCsrfToken, boolean enableAntiCsrf,
                                                          AccessToken.VERSION accessTokenVersion)
            throws StorageTransactionLogicException,
            UnauthorisedException, StorageQueryException, TokenTheftDetectedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError {
        // No CDI version supplied -> legacy (CDI <= 5.4) refresh semantics, byte-identical to before the
        // refresh-time rotation work. Existing tests keep exercising the old behaviour through this overload.
        return refreshSession(main, refreshToken, antiCsrfToken, enableAntiCsrf, accessTokenVersion, SemVer.v5_4);
    }

    @TestOnly
    public static SessionInformationHolder refreshSession(Main main, @Nonnull String refreshToken,
                                                          @Nullable String antiCsrfToken, boolean enableAntiCsrf,
                                                          AccessToken.VERSION accessTokenVersion, SemVer cdiVersion)
            throws StorageTransactionLogicException,
            UnauthorisedException, StorageQueryException, TokenTheftDetectedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError {
        try {
            return refreshSession(ResourceDistributor.getAppForTesting().toAppIdentifier(), main, refreshToken, antiCsrfToken,
                    enableAntiCsrf, accessTokenVersion, null, cdiVersion);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    // @TestOnly overload carrying a per-mint access token validity override (PLAN-002 decision 11); lets tests
    // drive the CDI >= 5.6 refresh mint with a shortened validity without going over HTTP (CDI 5.6 is not yet
    // advertised - see the PR description).
    @TestOnly
    public static SessionInformationHolder refreshSession(Main main, @Nonnull String refreshToken,
                                                          @Nullable String antiCsrfToken, boolean enableAntiCsrf,
                                                          AccessToken.VERSION accessTokenVersion, SemVer cdiVersion,
                                                          @Nullable Long accessTokenValidity)
            throws StorageTransactionLogicException,
            UnauthorisedException, StorageQueryException, TokenTheftDetectedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError,
            AccessTokenValidityOutOfRangeException {
        try {
            return refreshSession(ResourceDistributor.getAppForTesting().toAppIdentifier(), main, refreshToken,
                    antiCsrfToken, enableAntiCsrf, accessTokenVersion, null, cdiVersion, accessTokenValidity);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    // Legacy overload without an explicit CDI version -> CDI <= 5.4 refresh semantics. Retained so callers
    // and tests that predate refresh-time rotation keep compiling and behaving identically.
    public static SessionInformationHolder refreshSession(AppIdentifier appIdentifier, Main main,
                                                          @Nonnull String refreshToken,
                                                          @Nullable String antiCsrfToken, boolean enableAntiCsrf,
                                                          AccessToken.VERSION accessTokenVersion,
                                                          Boolean shouldUseStaticKey)
            throws StorageTransactionLogicException,
            UnauthorisedException, StorageQueryException, TokenTheftDetectedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TenantOrAppNotFoundException {
        return refreshSession(appIdentifier, main, refreshToken, antiCsrfToken, enableAntiCsrf, accessTokenVersion,
                shouldUseStaticKey, SemVer.v5_4);
    }

    // Overload without a per-mint validity override -> configured access_token_validity, unchanged behaviour.
    public static SessionInformationHolder refreshSession(AppIdentifier appIdentifier, Main main,
                                                          @Nonnull String refreshToken,
                                                          @Nullable String antiCsrfToken, boolean enableAntiCsrf,
                                                          AccessToken.VERSION accessTokenVersion,
                                                          Boolean shouldUseStaticKey, SemVer cdiVersion)
            throws StorageTransactionLogicException,
            UnauthorisedException, StorageQueryException, TokenTheftDetectedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TenantOrAppNotFoundException {
        try {
            return refreshSession(appIdentifier, main, refreshToken, antiCsrfToken, enableAntiCsrf, accessTokenVersion,
                    shouldUseStaticKey, cdiVersion, null);
        } catch (AccessTokenValidityOutOfRangeException e) {
            // Unreachable: a null override never fails range validation.
            throw new IllegalStateException(e);
        }
    }

    // Overload that records no token_refresh activity event.
    public static SessionInformationHolder refreshSession(AppIdentifier appIdentifier, Main main,
                                                          @Nonnull String refreshToken,
                                                          @Nullable String antiCsrfToken, boolean enableAntiCsrf,
                                                          AccessToken.VERSION accessTokenVersion,
                                                          Boolean shouldUseStaticKey, SemVer cdiVersion,
                                                          @Nullable Long accessTokenValidity)
            throws StorageTransactionLogicException,
            UnauthorisedException, StorageQueryException, TokenTheftDetectedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TenantOrAppNotFoundException,
            AccessTokenValidityOutOfRangeException {
        return refreshSession(appIdentifier, main, refreshToken, antiCsrfToken, enableAntiCsrf, accessTokenVersion,
                shouldUseStaticKey, cdiVersion, accessTokenValidity, null, null);
    }

    // accessTokenValidity (ms): the optional per-mint access token validity override (PLAN-002 decision 11,
    // CDI >= 5.6). null keeps the configured access_token_validity. When set it is validated shorten-only
    // (0 < param <= configured) and applies only to the CDI >= 5.6 rotation mint (refresh cases 1 and 3); it is
    // never persisted, and the refresh token validity/expiry is not overridable.
    //
    // recordTokenRefreshFor: the caller's throttle decision for the token_refresh activity event, asked with the
    // refreshed session's user id; null records none. On SQL storages a recorded event is written in the
    // refresh's own transaction, so a failed event write fails the refresh and nothing commits.
    //
    // hostTheCoreDoesNotKnow: read-only mode only, the host of the request when this core does not know it as a
    // connection URI domain (see WebserverAPI.getHostTheCoreDoesNotKnow); null for every other call.
    public static SessionInformationHolder refreshSession(AppIdentifier appIdentifier, Main main,
                                                          @Nonnull String refreshToken,
                                                          @Nullable String antiCsrfToken, boolean enableAntiCsrf,
                                                          AccessToken.VERSION accessTokenVersion,
                                                          Boolean shouldUseStaticKey, SemVer cdiVersion,
                                                          @Nullable Long accessTokenValidity,
                                                          @Nullable Predicate<String> recordTokenRefreshFor,
                                                          @Nullable String hostTheCoreDoesNotKnow)
            throws StorageTransactionLogicException,
            UnauthorisedException, StorageQueryException, TokenTheftDetectedException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TenantOrAppNotFoundException,
            AccessTokenValidityOutOfRangeException {
        RefreshToken.RefreshTokenInfo refreshTokenInfo;
        try {
            refreshTokenInfo = RefreshToken.getInfoFromRefreshToken(appIdentifier, main, refreshToken);
        } catch (UnauthorisedException e) {
            if (ReadOnlyMode.isEnabled(main) && hostTheCoreDoesNotKnow != null) {
                // Read-only mode: the request was handled as one for the base domain's app, and its token was read
                // with that app's key. The host can be a domain this core has not read of yet (see
                // WebserverAPI.getHostTheCoreDoesNotKnow), so this can be a good token that was read with the wrong
                // key. The caller is then asked to retry, like for everything else this core cannot confirm from its
                // database: rejecting the token could sign a user out. Only under a domain this core knows is a
                // token that does not open rejected.
                throw new ReadOnlyModeException(READ_ONLY_MODE_DOMAIN_UNKNOWN,
                        ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
            }
            throw e;
        }

        if (enableAntiCsrf && refreshTokenInfo.antiCsrfToken != null) {
            // anti csrf is enabled, and the refresh token contains an anticsrf token (it's not the older version)
            if (!refreshTokenInfo.antiCsrfToken.equals(antiCsrfToken)) {
                throw new UnauthorisedException("Anti CSRF token missing, or not matching");
            }
        }

        TenantIdentifier tenantIdentifier = refreshTokenInfo.tenantIdentifier;
        Storage storage = StorageLayer.getStorage(refreshTokenInfo.tenantIdentifier, main);
        validateAccessTokenValidityOverride(tenantIdentifier, main, accessTokenValidity);
        if (ReadOnlyMode.isEnabled(main)) {
            return refreshSessionReadOnly(tenantIdentifier, storage, main, refreshToken, refreshTokenInfo,
                    enableAntiCsrf, accessTokenVersion, shouldUseStaticKey, accessTokenValidity);
        }
        return refreshSessionHelper(
                tenantIdentifier, storage, main, refreshToken, refreshTokenInfo, enableAntiCsrf, accessTokenVersion,
                shouldUseStaticKey, cdiVersion, accessTokenValidity, recordTokenRefreshFor);
    }

    private static final String READ_ONLY_MODE_SESSION_UNKNOWN =
            "The core is running in read-only mode and could not confirm this session from its database. " +
                    "Retry later.";
    private static final String READ_ONLY_MODE_DOMAIN_UNKNOWN =
            "The core is running in read-only mode and does not know the domain this request was sent to. " +
                    "Retry later.";

    // Read-only mode: this core may not write, so a refresh here rotates nothing, records nothing and revokes
    // nothing. The refresh token is checked against the session as the database has it and only a new access
    // token is minted. The refresh token is returned unchanged, so the token chain is exactly as it was, and the
    // first refresh on a read-write core afterwards rotates it as if the outage had not happened.
    //
    // What the database says cannot be taken as final, because it can be a replica that lags behind the primary: a
    // session it does not have yet, or a token that is not the current one in its copy, can be lag rather than a
    // rejected credential. Every outcome that depends on the session row is therefore reported with a
    // ReadOnlyModeException (503, retry later) and never as unauthorised, so that a lagging replica cannot sign a
    // user out. Of what was decided before the session was read (in refreshSession) only the anti-CSRF check is
    // final: a token that does not open is rejected there only under a domain this core knows.
    //
    // The session's current refresh token is served, and so is a child of it: a refresh with CDI 5.5 or earlier
    // hands out a child and promotes it in the database only when it is used the next time, so with those versions
    // the token a client holds is usually such a child, also on a replica that is fully up to date. Any other
    // token, a previous one or a child of a branch that was rotated out, gets the retry answer: a read-write core
    // answers it by revoking the session, which this core cannot do, and telling the two apart needs that write.
    //
    // The access token carries the degraded claim (AccessTokenInfo.DEGRADED_CLAIM), next to the session payload
    // and not inside it. A session that uses the dynamic signing key gets the key of read-only mode
    // (ReadOnlyModeSigningKey) once published, otherwise a retry. A session that uses the static
    // key keeps that key, because an SDK refuses an access token of such a session that was signed with any other
    // key. So it is the claim that marks the token, in every case, and not the key.
    private static SessionInformationHolder refreshSessionReadOnly(
            TenantIdentifier tenantIdentifier, Storage storage, Main main, @Nonnull String refreshToken,
            RefreshToken.RefreshTokenInfo refreshTokenInfo, boolean enableAntiCsrf,
            AccessToken.VERSION accessTokenVersion, Boolean shouldUseStaticKey, @Nullable Long accessTokenValidity)
            throws StorageTransactionLogicException, UnauthorisedException, StorageQueryException,
            UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError, TenantOrAppNotFoundException {
        SessionStorage sessionStorage = StorageUtils.getSessionStorage(storage);
        if (sessionStorage.getType() != STORAGE_TYPE.SQL) {
            // Main.init refuses to start a read-only core on another storage type, so this is not reached.
            throw new ReadOnlyModeException("Session refresh in read-only mode is supported with SQL storages only.",
                    ReadOnlyMode.RETRY_AFTER_NOT_SERVED_SECONDS);
        }
        try {
            // Nothing here reads the database for a signing key or waits for a lock, so that a refresh takes no
            // longer than its one bounded read below: the keys are in memory before the core serves and are kept
            // current by the job (see SigningKeys, ReadOnlyModeSigningKey and RefreshTokenKey), and a key that is
            // not in memory is a retry, from its getter. Nor does the refresh ask for more than the key of the token
            // it mints: a session with the static key does not depend on the dynamic keys, and a dynamic JWT only
            // on the key of read-only mode.
            // What the read-write refresh reads as well (see getSessionInfo_Transaction), so that the session's
            // user id is the one it reports: for a linked login method the primary user's id. In a transaction of
            // its own that takes no row lock and cannot write (see SessionSQLStorage.getSessionInfo), as a
            // database that refuses writes needs.
            io.supertokens.pluginInterface.session.SessionInfo sessionInfo;
            try {
                sessionInfo = ((SessionSQLStorage) sessionStorage).getSessionInfo(tenantIdentifier,
                        refreshTokenInfo.sessionHandle);
            } catch (UnsupportedOperationException e) {
                // Logged with the cause, which names the storage: that is for the operator and not for the caller.
                Logging.error(main, tenantIdentifier,
                        "Read-only mode: the storage cannot read a session without locking it", false, e);
                throw new ReadOnlyModeException("Session refresh in read-only mode needs a storage that reads a " +
                        "session without locking it, and this one cannot.",
                        ReadOnlyMode.RETRY_AFTER_NOT_SERVED_SECONDS);
            }
            if (sessionInfo == null || sessionInfo.expiry <= System.currentTimeMillis()) {
                throw new ReadOnlyModeException(READ_ONLY_MODE_SESSION_UNKNOWN);
            }
            String presentedHash = Utils.hashSHA256(Utils.hashSHA256(refreshToken));
            boolean isTheCurrentOne = presentedHash.equals(sessionInfo.refreshTokenHash2);
            if (!isTheCurrentOne && !refreshTokenChildMatches(refreshTokenInfo, sessionInfo.refreshTokenHash2)) {
                throw new ReadOnlyModeException(READ_ONLY_MODE_SESSION_UNKNOWN);
            }

            boolean useStaticKey = shouldUseStaticKey != null ? shouldUseStaticKey : sessionInfo.useStaticKey;
            String antiCsrfToken = null;
            // Whether the access token's anti-CSRF token is a fresh one, which the client has to learn from the
            // response, or the one the refresh token carries, which the client already has.
            boolean freshAntiCsrfToken = false;
            if (enableAntiCsrf) {
                // The refresh token is returned unchanged, so it keeps the anti-CSRF token embedded in it, and the
                // access token has to carry that same one. A refresh token from before anti-CSRF existed has none:
                // it gets a fresh one for the access token only. It is not stored, so nothing is written.
                freshAntiCsrfToken = refreshTokenInfo.antiCsrfToken == null;
                antiCsrfToken = freshAntiCsrfToken ? UUID.randomUUID().toString() : refreshTokenInfo.antiCsrfToken;
            }
            // Static sessions and the two oldest formats keep their usual keys. For dynamic JWTs the
            // dedicated key must be published before use: never fall back to a replica's old dynamic key.
            boolean getsTheKeyOfReadOnlyMode = !useStaticKey && accessTokenVersion != AccessToken.VERSION.V1
                    && accessTokenVersion != AccessToken.VERSION.V2;
            JWTSigningKeyInfo keyOfReadOnlyMode = getsTheKeyOfReadOnlyMode
                    ? ReadOnlyModeSigningKey.getInstance(tenantIdentifier.toAppIdentifier(), main).getForSigning()
                    : null;
            TokenInfo accessToken = AccessToken.createNewAccessToken(tenantIdentifier, main,
                    refreshTokenInfo.sessionHandle, sessionInfo.recipeUserId, sessionInfo.userId,
                    Utils.hashSHA256(refreshToken),
                    // The access token is for the refresh token as it was presented, and says of it what the
                    // access token of a read-write core says of a current refresh token (that it is its own, with
                    // no parent) or of a child of the current one (its parent, as the token names it).
                    isTheCurrentOne ? null : refreshTokenInfo.parentRefreshTokenHash1,
                    sessionInfo.userDataInJWT, antiCsrfToken,
                    readOnlyModeAccessTokenExpiry(tenantIdentifier, main, accessTokenValidity, sessionInfo.expiry),
                    accessTokenVersion, useStaticKey, false, null, keyOfReadOnlyMode, true);

            TokenInfo unchangedRefreshToken = new TokenInfo(refreshToken, sessionInfo.expiry,
                    sessionInfo.timeCreated);
            TokenInfo idRefreshToken = new TokenInfo(UUID.randomUUID().toString(), unchangedRefreshToken.expiry,
                    unchangedRefreshToken.createdTime);
            // With read_only_mode_returns_refresh_token false the response leaves out what the client already has:
            // the refresh token (see RefreshSessionAPI) and the anti-CSRF token embedded in it, which the access
            // token carries. A backend whose SDK then keeps the client's credentials cannot be made to undo, by a
            // late degraded response, a rotation a read-write core made in the meantime. A fresh anti-CSRF token is
            // still returned: the client has no other way to learn it.
            boolean leavesOutTheClientsCredentials =
                    !Config.getBaseConfig(main).isReadOnlyModeReturnsRefreshToken() && !freshAntiCsrfToken;
            SessionInformationHolder refreshed = new SessionInformationHolder(
                    new SessionInfo(refreshTokenInfo.sessionHandle, sessionInfo.userId,
                            sessionInfo.recipeUserId, sessionInfo.userDataInJWT, tenantIdentifier.getTenantId()),
                    accessToken, unchangedRefreshToken, idRefreshToken,
                    leavesOutTheClientsCredentials ? null : antiCsrfToken);
            logFirstReadOnlyModeRefresh(main, tenantIdentifier);
            return refreshed;
        } catch (NoSuchAlgorithmException | InvalidKeyException | InvalidKeySpecException | SignatureException e) {
            throw new StorageTransactionLogicException(e);
        }
    }

    // Read-only mode mints short-lived tokens only: at most read_only_mode_access_token_validity_seconds, never
    // for longer than the session's own validity or than the validity the caller asked for, and never past the
    // session's expiry. The session is not extended here, as a refresh on a read-write core extends it, so an
    // access token that outlived it would be valid after the session ended.
    private static long readOnlyModeAccessTokenExpiry(TenantIdentifier tenantIdentifier, Main main,
                                                        @Nullable Long accessTokenValidity, long sessionExpiry)
            throws TenantOrAppNotFoundException {
        long validity = Config.getConfig(tenantIdentifier, main).getAccessTokenValidityInMillis();
        if (accessTokenValidity != null) {
            validity = Math.min(validity, accessTokenValidity);
        }
        validity = Math.min(validity, Config.getBaseConfig(main).getReadOnlyModeAccessTokenValidityInMillis());
        // Pass an absolute expiry to the mint. Adding a relative duration to a second clock reading there
        // could put expiry past the session boundary if this thread was descheduled between the two calls.
        long now = System.currentTimeMillis();
        if (sessionExpiry <= now) {
            // The session ended between the read above and now.
            throw new ReadOnlyModeException(READ_ONLY_MODE_SESSION_UNKNOWN);
        }
        // A JWT keeps its expiry in whole seconds and drops the milliseconds (see AccessTokenInfo), so a session
        // that ends within the current second would be minted a token whose exp is not later than its iat: expired
        // the moment it is issued. Floor the expiry of every format the same way before deciding, and ask to retry
        // when nothing would be left of it. The floor never moves the expiry past the session's own.
        long expiry = Math.min(now + validity, sessionExpiry);
        expiry -= expiry % 1000;
        if (expiry <= now) {
            throw new ReadOnlyModeException(READ_ONLY_MODE_SESSION_UNKNOWN);
        }
        return expiry;
    }

    // One warning per process, with the first refresh it serves in read-only mode, so that the mode is visible in
    // the logs of a core that has been running for a while and not only at its start.
    private static final AtomicBoolean readOnlyModeRefreshLogged = new AtomicBoolean(false);

    private static void logFirstReadOnlyModeRefresh(Main main, TenantIdentifier tenantIdentifier) {
        if (readOnlyModeRefreshLogged.compareAndSet(false, true)) {
            Logging.warn(main, tenantIdentifier,
                    "Read-only mode: this core is serving session refreshes without rotating the refresh token, " +
                            "so refresh tokens are not rotated and sessions are not revoked while it does. Route " +
                            "traffic back to a read-write core when the primary database can take writes again.");
        }
    }

    // True when the presented refresh token is a child (via its token-internal parent hash) of the refresh
    // token whose double-hash is parentHash2. Mirrors the legacy Case B lineage test; used by the CDI >= 5.6
    // flow for case 2 (child of current -> promote+rotate) and ORPHANED_BRANCH classification (child of prev).
    private static boolean refreshTokenChildMatches(RefreshToken.RefreshTokenInfo info, String parentHash2)
            throws NoSuchAlgorithmException {
        return (info.type == RefreshToken.TYPE.FREE && info.parentRefreshTokenHash2 != null
                && info.parentRefreshTokenHash2.equals(parentHash2))
                || (info.parentRefreshTokenHash1 != null
                && Utils.hashSHA256(info.parentRefreshTokenHash1).equals(parentHash2));
    }

    // Builds the refresh response for a CDI >= 5.6 rotation (cases 1/2/3): a fresh access token whose
    // parentRefreshTokenHash1 is null (there is exactly one live token and no lineage-acceptance rule on
    // CDI 5.6 - decision 3), alongside the just-minted refresh token.
    private static SessionInformationHolder buildRefreshedSession(TenantIdentifier tenantIdentifier, Main main,
            String sessionHandle, io.supertokens.pluginInterface.session.SessionInfo sessionInfo,
            TokenInfo newRefreshToken, String antiCsrfToken, AccessToken.VERSION accessTokenVersion,
            boolean useStaticKey, @Nullable Long accessTokenValidity)
            throws StorageQueryException, StorageTransactionLogicException, InvalidKeyException,
            NoSuchAlgorithmException, TenantOrAppNotFoundException, InvalidKeySpecException, SignatureException,
            AccessTokenPayloadError, UnsupportedJWTSigningAlgorithmException {
        TokenInfo newAccessToken = AccessToken.createNewAccessToken(tenantIdentifier, main, sessionHandle,
                sessionInfo.recipeUserId, sessionInfo.userId, Utils.hashSHA256(newRefreshToken.token),
                null, sessionInfo.userDataInJWT, antiCsrfToken, null, accessTokenVersion, useStaticKey,
                true, accessTokenValidity); // fresh mint: apply access_token_validity_jitter
        TokenInfo idRefreshToken = new TokenInfo(UUID.randomUUID().toString(), newRefreshToken.expiry,
                newRefreshToken.createdTime);
        return new SessionInformationHolder(
                new SessionInfo(sessionHandle, sessionInfo.userId, sessionInfo.recipeUserId,
                        sessionInfo.userDataInJWT, tenantIdentifier.getTenantId()),
                newAccessToken, newRefreshToken, idRefreshToken, antiCsrfToken);
    }

    // The refresh's audited result: with the token_refresh activity event when the caller's throttle decision asks
    // for one, attributed to the SuperTokens user id. The mapping lookup runs on the refresh's connection and is
    // skipped for an app with disable_user_id_mapping on. The event is also left in refreshEvent[0] for the
    // post-commit bookkeeping.
    private static AuditedResult<SessionInformationHolder> withTokenRefreshEvent(
            Main main, TransactionConnection con, TenantIdentifier tenantIdentifier, Storage storage,
            SessionInformationHolder refreshed, @Nullable Predicate<String> recordTokenRefreshFor,
            AuditLogEvent[] refreshEvent)
            throws StorageQueryException, TenantOrAppNotFoundException {
        if (recordTokenRefreshFor == null || !recordTokenRefreshFor.test(refreshed.session.userId)) {
            return AuditedResult.withoutAudit(refreshed, "The caller's activity throttle skips the token_refresh "
                    + "event for this refresh.");
        }
        io.supertokens.pluginInterface.useridmapping.UserIdMapping userIdMapping = UserIdMapping.getUserIdMapping(
                main, con, tenantIdentifier.toAppIdentifier(), storage, refreshed.session.userId, UserIdType.ANY);
        String userId = userIdMapping != null ? userIdMapping.superTokensUserId : refreshed.session.userId;
        AuditLogEvent event = ActiveUsers.activityEventForTransaction(tenantIdentifier, main, userId, userId, null,
                ActivityEventType.TOKEN_REFRESH);
        if (event == null) {
            return AuditedResult.withoutAudit(refreshed, "The activity throttle skips the token_refresh event for "
                    + "this refresh.");
        }
        refreshEvent[0] = event;
        return new AuditedResult<>(refreshed, event);
    }

    // Warms the signing-material caches while this thread holds no DB connection. Token minting inside the
    // transaction lambdas of getSession/refreshSessionHelper is then served from cache: any key-cache refresh
    // that is due (cold start, dynamic-key rotation window) does its DB round trip here instead of checking
    // out a second connection while the transaction holds the first - which deadlocks the pool once pool-size
    // requests do it concurrently.
    private static void warmSigningMaterial(TenantIdentifier tenantIdentifier, Main main)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        SigningKeys.getInstance(tenantIdentifier.toAppIdentifier(), main).getAllKeys();
        RefreshTokenKey.getInstance(tenantIdentifier.toAppIdentifier(), main).getKey();
    }

    private static SessionInformationHolder refreshSessionHelper(
            TenantIdentifier tenantIdentifier, Storage storage, Main main, String refreshToken,
            RefreshToken.RefreshTokenInfo refreshTokenInfo,
            boolean enableAntiCsrf,
            AccessToken.VERSION accessTokenVersion, Boolean shouldUseStaticKey, SemVer cdiVersion,
            @Nullable Long accessTokenValidity, @Nullable Predicate<String> recordTokenRefreshFor)
            throws StorageTransactionLogicException, UnauthorisedException, StorageQueryException,
            TokenTheftDetectedException, UnsupportedJWTSigningAlgorithmException, AccessTokenPayloadError,
            TenantOrAppNotFoundException {
        ////////////////////////////////////////// SQL/////////////////////////////////////////////
        //////////////////////////////////////////////////////////////////////////////////////////////
        //////////////////////////////////////////////////////////////////////////////////////////////
        //////////////////////////////////////////////////////////////////////////////////////////////
        //////////////////////////////////////////////////////////////////////////////////////////////
        //////////////////////////////////////////////////////////////////////////////////////////////
        if (StorageUtils.getSessionStorage(storage).getType() == STORAGE_TYPE.SQL) {
            SessionSQLStorage sessionStorage = (SessionSQLStorage) StorageUtils.getSessionStorage(storage);
            ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
            // The token_refresh event written with the refresh, if any; set by the transaction's last attempt.
            AuditLogEvent[] refreshEvent = new AuditLogEvent[1];
            try {
                CoreConfig config = Config.getConfig(tenantIdentifier, main);
                warmSigningMaterial(tenantIdentifier, main);
                SessionInformationHolder result = auditStorage.startAuditedTransaction(
                        tenantIdentifier.toAppIdentifier(), con -> {
                    refreshEvent[0] = null;
                    try {
                        String sessionHandle = refreshTokenInfo.sessionHandle;
                        io.supertokens.pluginInterface.session.SessionInfo sessionInfo = sessionStorage
                                .getSessionInfo_Transaction(tenantIdentifier, con, sessionHandle);

                        if (sessionInfo == null || sessionInfo.expiry < System.currentTimeMillis()) {
                            sessionStorage.commitTransaction(con);
                            throw new UnauthorisedException("Session missing in db or has expired");
                        }
                        boolean useStaticKey =
                                shouldUseStaticKey != null ? shouldUseStaticKey : sessionInfo.useStaticKey;

                        if (cdiVersion.greaterThanOrEqualTo(SemVer.v5_6)) {
                            // ===== CDI >= 5.6: refresh-time rotation with grace window (PLAN-002 cases 1-4) =====
                            long now = System.currentTimeMillis();
                            String presentedHash2 = Utils.hashSHA256(Utils.hashSHA256(refreshToken));
                            String currentHash = sessionInfo.refreshTokenHash2;
                            String prevHash = sessionInfo.prevRefreshTokenHash2;
                            Long rotatedAt = sessionInfo.refreshTokenRotatedAt;
                            long graceMs = config.getRefreshTokenRotationGracePeriodInMillis();

                            // Case 1 (presented == current) and case 2 (presented is an un-promoted child of
                            // current, minted by an old-CDI refresh) both rotate; the token being retired is the
                            // presented one, so prev := presentedHash2 in both.
                            if (presentedHash2.equals(currentHash)
                                    || refreshTokenChildMatches(refreshTokenInfo, currentHash)) {
                                String antiCsrfToken = enableAntiCsrf ? UUID.randomUUID().toString() : null;
                                final TokenInfo newRefreshToken = RefreshToken.createNewRefreshToken(
                                        tenantIdentifier, main, sessionHandle, sessionInfo.recipeUserId,
                                        Utils.hashSHA256(refreshToken), antiCsrfToken);
                                sessionStorage.updateSessionInfo_Transaction(tenantIdentifier, con, sessionHandle,
                                        Utils.hashSHA256(Utils.hashSHA256(newRefreshToken.token)),
                                        presentedHash2, now, now + config.getRefreshTokenValidityInMillis(),
                                        useStaticKey);
                                return withTokenRefreshEvent(main, con, tenantIdentifier, storage,
                                        buildRefreshedSession(tenantIdentifier, main, sessionHandle, sessionInfo,
                                                newRefreshToken, antiCsrfToken, accessTokenVersion, useStaticKey,
                                                accessTokenValidity),
                                        recordTokenRefreshFor, refreshEvent);
                            }

                            // Case 3: presented == prev within the grace window -> re-rotate. Single write of
                            // current only; prev, rotated_at and expiry stay put so repeated retries with the
                            // window root keep recovering for the whole window. The child displaced here is dead.
                            if (prevHash != null && rotatedAt != null && presentedHash2.equals(prevHash)
                                    && now <= rotatedAt + graceMs) {
                                String antiCsrfToken = enableAntiCsrf ? UUID.randomUUID().toString() : null;
                                final TokenInfo newRefreshToken = RefreshToken.createNewRefreshToken(
                                        tenantIdentifier, main, sessionHandle, sessionInfo.recipeUserId,
                                        Utils.hashSHA256(refreshToken), antiCsrfToken);
                                sessionStorage.updateSessionInfo_Transaction(tenantIdentifier, con, sessionHandle,
                                        Utils.hashSHA256(Utils.hashSHA256(newRefreshToken.token)),
                                        prevHash, rotatedAt, sessionInfo.expiry, useStaticKey);
                                ProcessState.getInstance(main).addState(
                                        ProcessState.PROCESS_STATE.REFRESH_TOKEN_GRACE_PERIOD_HIT, null);
                                Logging.debug(main, tenantIdentifier,
                                        "Refresh token rotation grace-window re-rotation for session "
                                                + sessionHandle + " (" + (now - rotatedAt) + "ms since rotation)");
                                return withTokenRefreshEvent(main, con, tenantIdentifier, storage,
                                        buildRefreshedSession(tenantIdentifier, main, sessionHandle, sessionInfo,
                                                newRefreshToken, antiCsrfToken, accessTokenVersion, useStaticKey,
                                                accessTokenValidity),
                                        recordTokenRefreshFor, refreshEvent);
                            }

                            // Case 4: reuse. Classify, log telemetry, and report per recent_token_reuse_behaviour.
                            // The session is revoked in the outer catch for every subtype (decision 4).
                            RefreshTokenReuseSubtype subtype;
                            if (prevHash != null && presentedHash2.equals(prevHash)) {
                                subtype = RefreshTokenReuseSubtype.RECENT_PREV;   // matched prev, window expired
                            } else if (prevHash != null && refreshTokenChildMatches(refreshTokenInfo, prevHash)) {
                                subtype = RefreshTokenReuseSubtype.ORPHANED_BRANCH; // displaced by a grace re-rotation
                            } else {
                                subtype = RefreshTokenReuseSubtype.STALE_LINEAGE;
                            }
                            sessionStorage.commitTransaction(con);
                            ProcessState.getInstance(main).addState(
                                    ProcessState.PROCESS_STATE.REFRESH_TOKEN_REUSE_DETECTED, null);
                            Logging.debug(main, tenantIdentifier, "Refresh token reuse (" + subtype
                                    + ") detected for session " + sessionHandle
                                    + (rotatedAt != null ? " (" + (now - rotatedAt) + "ms since rotation)" : ""));
                            // STALE_LINEAGE is always theft; RECENT_PREV / ORPHANED_BRANCH follow the config.
                            if (subtype == RefreshTokenReuseSubtype.STALE_LINEAGE
                                    || !"UNAUTHORISED".equals(config.getRecentTokenReuseBehaviour())) {
                                throw new TokenTheftDetectedException(sessionHandle, sessionInfo.recipeUserId,
                                        sessionInfo.userId, subtype);
                            }
                            throw new UnauthorisedException("refresh token reuse detected", subtype);
                        }

                        // ===== Legacy (CDI <= 5.4): byte-identical behaviour, plus the dual-write invariant
                        // (decision 10) so that any write which changes refresh_token_hash_2 also records prev
                        // and rotated_at, keeping sessions safe to cross CDI versions mid-lifetime. =====
                        if (sessionInfo.refreshTokenHash2.equals(Utils.hashSHA256(Utils.hashSHA256(refreshToken)))) {
                            if (useStaticKey != sessionInfo.useStaticKey) {
                                // We do not update anything except the static key status -> refresh_token_hash_2 is
                                // unchanged, so the existing rotation state is preserved (not a rotation).
                                sessionStorage.updateSessionInfo_Transaction(tenantIdentifier, con, sessionHandle,
                                        sessionInfo.refreshTokenHash2, sessionInfo.prevRefreshTokenHash2,
                                        sessionInfo.refreshTokenRotatedAt, sessionInfo.expiry,
                                        useStaticKey);
                            }

                            // at this point, the input refresh token is the parent one.
                            String antiCsrfToken = enableAntiCsrf ? UUID.randomUUID().toString() : null;
                            final TokenInfo newRefreshToken = RefreshToken.createNewRefreshToken(
                                    tenantIdentifier, main, sessionHandle,
                                    sessionInfo.recipeUserId, Utils.hashSHA256(refreshToken), antiCsrfToken);

                            TokenInfo newAccessToken = AccessToken.createNewAccessToken(tenantIdentifier,
                                    main, sessionHandle,
                                    sessionInfo.recipeUserId, sessionInfo.userId,
                                    Utils.hashSHA256(newRefreshToken.token),
                                    Utils.hashSHA256(refreshToken), sessionInfo.userDataInJWT, antiCsrfToken,
                                    null, accessTokenVersion,
                                    useStaticKey, true, null); // fresh mint: apply access_token_validity_jitter

                            TokenInfo idRefreshToken = new TokenInfo(UUID.randomUUID().toString(),
                                    newRefreshToken.expiry, newRefreshToken.createdTime);

                            return withTokenRefreshEvent(main, con, tenantIdentifier, storage,
                                    new SessionInformationHolder(
                                            new SessionInfo(sessionHandle, sessionInfo.userId,
                                                    sessionInfo.recipeUserId, sessionInfo.userDataInJWT,
                                                    tenantIdentifier.getTenantId()),
                                            newAccessToken, newRefreshToken, idRefreshToken, antiCsrfToken),
                                    recordTokenRefreshFor, refreshEvent);
                        }

                        if ((refreshTokenInfo.type == RefreshToken.TYPE.FREE
                                && refreshTokenInfo.parentRefreshTokenHash2 != null
                                && refreshTokenInfo.parentRefreshTokenHash2.equals(sessionInfo.refreshTokenHash2))
                                || (refreshTokenInfo.parentRefreshTokenHash1 != null
                                && Utils.hashSHA256(refreshTokenInfo.parentRefreshTokenHash1)
                                .equals(sessionInfo.refreshTokenHash2))) {
                            // Case B promote: refresh_token_hash_2 changes, so record prev := old current + now.
                            long nowLegacy = System.currentTimeMillis();
                            sessionStorage.updateSessionInfo_Transaction(tenantIdentifier, con, sessionHandle,
                                    Utils.hashSHA256(Utils.hashSHA256(refreshToken)),
                                    sessionInfo.refreshTokenHash2, nowLegacy,
                                    nowLegacy + config.getRefreshTokenValidityInMillis(),
                                    useStaticKey);

                            // Case-B promoted the presented token; null tells the caller to retry AFTER this
                            // transaction has returned its connection to the pool. Recursing here (the previous
                            // shape) checked out a second connection while still holding this one, deadlocking
                            // the pool at pool-size concurrent Case-B refreshes.
                            return AuditedResult.withoutAudit(null, "Legacy (CDI <= 5.4) Case-B promote: the "
                                    + "retry that follows this transaction performs the refresh and writes its "
                                    + "token_refresh event.");
                        }

                        sessionStorage.commitTransaction(con);

                        throw new TokenTheftDetectedException(sessionHandle, sessionInfo.recipeUserId,
                                sessionInfo.userId);

                    } catch (UnauthorisedException | NoSuchAlgorithmException | InvalidKeyException
                             | AccessTokenPayloadError | TokenTheftDetectedException | InvalidKeySpecException
                             | SignatureException | NoSuchPaddingException | InvalidAlgorithmParameterException
                             | IllegalBlockSizeException | BadPaddingException |
                             UnsupportedJWTSigningAlgorithmException |
                             TenantOrAppNotFoundException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                });
                if (refreshEvent[0] != null) {
                    ActiveUsers.activityEventCommitted(main, tenantIdentifier.toAppIdentifier(), storage,
                            refreshEvent[0]);
                }
                if (result == null) {
                    // Case-B promote: retry now that the transaction above has released its connection, so a
                    // refresh never holds more than one connection at a time. The re-read sees the promoted
                    // state and takes the plain rotation path.
                    return refreshSessionHelper(tenantIdentifier, storage, main, refreshToken, refreshTokenInfo,
                            enableAntiCsrf, accessTokenVersion, shouldUseStaticKey, cdiVersion,
                            accessTokenValidity, recordTokenRefreshFor);
                }
                return result;
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof UnauthorisedException) {
                    UnauthorisedException ue = (UnauthorisedException) e.actualException;
                    if (ue.reuseSubtype != null) {
                        // CDI >= 5.6 recent-reuse reported as Unauthorised: the session is still revoked
                        // (decision 4 - the config alters reporting only, never enforcement).
                        revokeSessionUsingSessionHandles(tenantIdentifier, storage,
                                new String[]{refreshTokenInfo.sessionHandle});
                    }
                    throw ue;
                } else if (e.actualException instanceof TokenTheftDetectedException) {
                    TokenTheftDetectedException te = (TokenTheftDetectedException) e.actualException;
                    if (te.reuseSubtype != null) {
                        // CDI >= 5.6 reuse: revoke server-side so revocation no longer depends on the SDK acting
                        // on the theft response. Legacy (CDI <= 5.4) theft has a null subtype and is untouched.
                        revokeSessionUsingSessionHandles(tenantIdentifier, storage,
                                new String[]{refreshTokenInfo.sessionHandle});
                    }
                    throw te;
                } else if (e.actualException instanceof AccessTokenPayloadError) {
                    throw (AccessTokenPayloadError) e.actualException;
                } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                throw e;
            }

            ////////////////////////////////////////// NOSQL_1/////////////////////////////////////////////
            //////////////////////////////////////////////////////////////////////////////////////////////
            //////////////////////////////////////////////////////////////////////////////////////////////
            //////////////////////////////////////////////////////////////////////////////////////////////
            //////////////////////////////////////////////////////////////////////////////////////////////
            //////////////////////////////////////////////////////////////////////////////////////////////
        } else if (StorageUtils.getSessionStorage(storage).getType() ==
                STORAGE_TYPE.NOSQL_1) {
            SessionNoSQLStorage_1 sessionStorage = (SessionNoSQLStorage_1) StorageUtils.getSessionStorage(storage);
            while (true) {
                try {
                    String sessionHandle = refreshTokenInfo.sessionHandle;
                    io.supertokens.pluginInterface.session.noSqlStorage.SessionInfoWithLastUpdated sessionInfo =
                            sessionStorage
                                    .getSessionInfo_Transaction(sessionHandle);

                    if (sessionInfo == null || sessionInfo.expiry < System.currentTimeMillis()) {
                        throw new UnauthorisedException("Session missing in db or has expired");
                    }

                    boolean useStaticKey = shouldUseStaticKey != null ? shouldUseStaticKey : sessionInfo.useStaticKey;

                    if (sessionInfo.refreshTokenHash2.equals(Utils.hashSHA256(Utils.hashSHA256(refreshToken)))) {
                        if (sessionInfo.useStaticKey != useStaticKey) {
                            // We do not update anything except the static key status
                            boolean success = sessionStorage.updateSessionInfo_Transaction(sessionHandle,
                                    sessionInfo.refreshTokenHash2, sessionInfo.expiry,
                                    sessionInfo.lastUpdatedSign, useStaticKey);
                            if (!success) {
                                continue;
                            }
                        }
                        // at this point, the input refresh token is the parent one.
                        String antiCsrfToken = enableAntiCsrf ? UUID.randomUUID().toString() : null;

                        final TokenInfo newRefreshToken = RefreshToken.createNewRefreshToken(
                                tenantIdentifier, main, sessionHandle,
                                sessionInfo.recipeUserId, Utils.hashSHA256(refreshToken), antiCsrfToken);
                        TokenInfo newAccessToken = AccessToken.createNewAccessToken(tenantIdentifier, main,
                                sessionHandle,
                                sessionInfo.recipeUserId, sessionInfo.userId, Utils.hashSHA256(newRefreshToken.token),
                                Utils.hashSHA256(refreshToken), sessionInfo.userDataInJWT, antiCsrfToken,
                                null, accessTokenVersion,
                                useStaticKey, true, null); // fresh mint: apply access_token_validity_jitter

                        TokenInfo idRefreshToken = new TokenInfo(UUID.randomUUID().toString(), newRefreshToken.expiry,
                                newRefreshToken.createdTime);

                        return new SessionInformationHolder(
                                new SessionInfo(sessionHandle, sessionInfo.userId, sessionInfo.recipeUserId,
                                        sessionInfo.userDataInJWT,
                                        tenantIdentifier.getTenantId()),
                                newAccessToken, newRefreshToken, idRefreshToken, antiCsrfToken);
                    }

                    if ((refreshTokenInfo.type == RefreshToken.TYPE.FREE
                            && refreshTokenInfo.parentRefreshTokenHash2 != null
                            && refreshTokenInfo.parentRefreshTokenHash2.equals(sessionInfo.refreshTokenHash2))
                            || (refreshTokenInfo.parentRefreshTokenHash1 != null
                            && Utils.hashSHA256(refreshTokenInfo.parentRefreshTokenHash1)
                            .equals(sessionInfo.refreshTokenHash2))) {
                        boolean success = sessionStorage.updateSessionInfo_Transaction(sessionHandle,
                                Utils.hashSHA256(Utils.hashSHA256(refreshToken)),
                                System.currentTimeMillis() +
                                        Config.getConfig(tenantIdentifier, main).getRefreshTokenValidityInMillis(),
                                sessionInfo.lastUpdatedSign, useStaticKey);
                        if (!success) {
                            continue;
                        }
                        return refreshSessionHelper(
                                tenantIdentifier, storage, main, refreshToken, refreshTokenInfo,
                                enableAntiCsrf, accessTokenVersion, shouldUseStaticKey, cdiVersion,
                                accessTokenValidity, recordTokenRefreshFor);
                    }

                    throw new TokenTheftDetectedException(sessionHandle, sessionInfo.recipeUserId, sessionInfo.userId);

                } catch (NoSuchAlgorithmException | InvalidKeyException
                         | InvalidKeySpecException | SignatureException | NoSuchPaddingException
                         | InvalidAlgorithmParameterException | IllegalBlockSizeException | BadPaddingException e) {
                    throw new StorageTransactionLogicException(e);
                }
            }

        } else {
            throw new UnsupportedOperationException("");
        }
    }

    @TestOnly
    public static String[] revokeSessionUsingSessionHandles(Main main,
                                                            String[] sessionHandles)
            throws StorageQueryException {
        Storage storage = StorageLayer.getStorage(main);
        return revokeSessionUsingSessionHandles(main,
                ResourceDistributor.getAppForTesting().toAppIdentifier(), storage,
                sessionHandles);
    }

    public static String[] revokeSessionUsingSessionHandles(Main main,
                                                            AppIdentifier appIdentifier,
                                                            Storage storage,
                                                            String[] sessionHandles)
            throws StorageQueryException {

        Map<String, List<String>> sessionHandleMap = new HashMap<>();

        for (String sessionHandle : sessionHandles) {
            String tenantId = getTenantIdFromSessionHandle(sessionHandle);
            if (tenantId == null) {
                tenantId = TenantIdentifier.DEFAULT_TENANT_ID;
            }
            if (!sessionHandleMap.containsKey(tenantId)) {
                sessionHandleMap.put(tenantId, new ArrayList<>());
            }

            sessionHandleMap.get(tenantId).add(sessionHandle);
        }

        List<String> revokedSessionHandles = new ArrayList<>();

        for (String tenantId : sessionHandleMap.keySet()) {
            String[] sessionHandlesForTenant = sessionHandleMap.get(tenantId).toArray(new String[0]);

            TenantIdentifier tenantIdentifier = new TenantIdentifier(appIdentifier.getConnectionUriDomain(),
                    appIdentifier.getAppId(), tenantId);
            Storage tenantStorage = null;
            try {
                tenantStorage = StorageLayer.getStorage(tenantIdentifier, main);
            } catch (TenantOrAppNotFoundException e) {
                // ignore as this can happen if the tenant has been deleted after fetching the sessionHandles
                continue;
            }

            String[] sessionHandlesRevokedForTenant = revokeSessionUsingSessionHandles(tenantIdentifier, tenantStorage,
                    sessionHandlesForTenant);
            revokedSessionHandles.addAll(Arrays.asList(sessionHandlesRevokedForTenant));
        }

        return revokedSessionHandles.toArray(new String[0]);
    }

    private static String[] revokeSessionUsingSessionHandles(TenantIdentifier tenantIdentifier,
                                                             Storage storage,
                                                             String[] sessionHandles)
            throws StorageQueryException {
        Set<String> validHandles = new HashSet<>();

        if (sessionHandles.length > 1) {
            // we need to identify which sessionHandles are valid if there are more than one sessionHandles to revoke
            // if there is only one sessionHandle to revoke, we would know if it was valid by the number of revoked
            // sessions
            for (String sessionHandle : sessionHandles) {
                if (((SessionStorage) storage)
                        .getSession(tenantIdentifier, sessionHandle) != null) {
                    validHandles.add(sessionHandle);
                }
            }
        }

        int numberOfSessionsRevoked = ((SessionStorage) storage)
                .deleteSession(tenantIdentifier, sessionHandles);

        // most of the time we will enter the below if statement
        if (numberOfSessionsRevoked == sessionHandles.length) {
            return sessionHandles;
        } else if (numberOfSessionsRevoked == 0) {
            return new String[0];
        } else {
            List<String> revokedSessionHandles = new ArrayList<>();
            for (String sessionHandle : sessionHandles) {
                if (!validHandles.contains(sessionHandle)) {
                    continue; // no need to check if the sessionHandle was invalid in the first place
                }
                if (((SessionStorage) storage)
                        .getSession(tenantIdentifier, sessionHandle) == null) {
                    revokedSessionHandles.add(sessionHandle);
                }
            }
            return revokedSessionHandles.toArray(new String[0]);
        }
    }

    @TestOnly
    public static String[] revokeAllSessionsForUser(Main main, String userId) throws StorageQueryException {
        Storage storage = StorageLayer.getStorage(main);
        return revokeAllSessionsForUser(main,
                ResourceDistributor.getAppForTesting().toAppIdentifier(), storage, userId, true);
    }

    public static String[] revokeAllSessionsForUser(Main main, AppIdentifier appIdentifier,
                                                    Storage storage, String userId,
                                                    boolean revokeSessionsForLinkedAccounts)
            throws StorageQueryException {
        String[] sessionHandles = getAllNonExpiredSessionHandlesForUser(main, appIdentifier, storage, userId,
                revokeSessionsForLinkedAccounts);
        return revokeSessionUsingSessionHandles(main, appIdentifier, storage, sessionHandles);
    }

    public static String[] revokeAllSessionsForUser(Main main, TenantIdentifier tenantIdentifier, Storage storage,
                                                    String userId, boolean revokeSessionsForLinkedAccounts)
            throws StorageQueryException {
        String[] sessionHandles = getAllNonExpiredSessionHandlesForUser(main, tenantIdentifier, storage, userId,
                revokeSessionsForLinkedAccounts);
        return revokeSessionUsingSessionHandles(main, tenantIdentifier.toAppIdentifier(), storage,
                sessionHandles);
    }

    // POST /recipe/session/remove with a userId and revokeAcrossAllTenants: revokes the user's sessions in every
    // tenant of the app and records the user's sign_out. storage is the user's storage: the reads, the deletes and the
    // sign_out run in one transaction on storage, over the tenants it backs. Session creation does not tie a session
    // to the user's storage, so a tenant on another storage can hold sessions under the user's ids too: those are
    // revoked as before, in a separate write on that storage. If only such a write revoked anything and the id is not
    // a user (an id resolves to the first storage that uses it for anything), the transaction recorded no sign_out,
    // so it is recorded on storage afterwards. On a non-SQL storage this revokes as before, without a sign_out.
    public static String[] signOutAllSessionsForUser(Main main, AppIdentifier appIdentifier, Storage storage,
                                                     String userId, boolean revokeSessionsForLinkedAccounts)
            throws StorageQueryException, TenantOrAppNotFoundException {
        if (storage.getType() != STORAGE_TYPE.SQL) {
            return revokeAllSessionsForUser(main, appIdentifier, storage, userId, revokeSessionsForLinkedAccounts);
        }
        List<TenantIdentifier> tenantsOnStorage = new ArrayList<>();
        Map<TenantIdentifier, Storage> tenantsOnOtherStorages = new LinkedHashMap<>();
        for (TenantConfig tenant : Multitenancy.getAllTenantsForApp(appIdentifier, main)) {
            Storage tenantStorage;
            try {
                tenantStorage = StorageLayer.getStorage(tenant.tenantIdentifier, main);
            } catch (TenantOrAppNotFoundException e) {
                // this might happen when a tenant was deleted after the tenant list was fetched
                continue;
            }
            if (tenantStorage.getUserPoolId().equals(storage.getUserPoolId())) {
                tenantsOnStorage.add(tenant.tenantIdentifier);
            } else {
                tenantsOnOtherStorages.put(tenant.tenantIdentifier, tenantStorage);
            }
        }

        SignOut signOut = signOutAllSessionsForUser(main, appIdentifier, storage, userId,
                revokeSessionsForLinkedAccounts, tenantsOnStorage);

        List<String> revoked = new ArrayList<>(signOut.revokedSessionHandles);
        boolean revokedElsewhere = false;
        for (Map.Entry<TenantIdentifier, Storage> tenant : tenantsOnOtherStorages.entrySet()) {
            String[] sessionHandles = getNonExpiredSessionHandlesOfUserIds(tenant.getKey(), tenant.getValue(),
                    signOut.userIds);
            if (sessionHandles.length == 0) {
                continue;
            }
            Logging.debug(main, tenant.getKey(), "Revoking sessions of user " + userId + " in app "
                    + appIdentifier.getAppId() + ": tenant " + tenant.getKey().getTenantId() + " is on storage "
                    + tenant.getValue().getUserPoolId() + ", not on the user's storage " + storage.getUserPoolId()
                    + ", so its sessions are revoked in a separate write on that storage.");
            String[] revokedThere = revokeSessionUsingSessionHandles(tenant.getKey(), tenant.getValue(),
                    sessionHandles);
            revoked.addAll(Arrays.asList(revokedThere));
            revokedElsewhere |= revokedThere.length > 0;
        }
        if (revokedElsewhere && !signOut.signOutRecorded) {
            recordSignOut(main, appIdentifier, storage, userId);
        }
        return revoked.toArray(new String[0]);
    }

    // POST /recipe/session/remove with a userId for one tenant: revokes the user's sessions in tenantIdentifier and
    // records the user's sign_out, in one transaction on storage, the tenant's storage. On a non-SQL storage this
    // revokes as before, without a sign_out.
    public static String[] signOutAllSessionsForUser(Main main, TenantIdentifier tenantIdentifier, Storage storage,
                                                     String userId, boolean revokeSessionsForLinkedAccounts)
            throws StorageQueryException, TenantOrAppNotFoundException {
        if (storage.getType() != STORAGE_TYPE.SQL) {
            return revokeAllSessionsForUser(main, tenantIdentifier, storage, userId, revokeSessionsForLinkedAccounts);
        }
        return signOutAllSessionsForUser(main, tenantIdentifier.toAppIdentifier(), storage, userId,
                revokeSessionsForLinkedAccounts, List.of(tenantIdentifier)).revokedSessionHandles
                .toArray(new String[0]);
    }

    private static class SignOut {
        final List<String> revokedSessionHandles;
        // the ids the user's sessions are stored under
        final Set<String> userIds;
        final boolean signOutRecorded;

        SignOut(List<String> revokedSessionHandles, Set<String> userIds, boolean signOutRecorded) {
            this.revokedSessionHandles = revokedSessionHandles;
            this.userIds = userIds;
            this.signOutRecorded = signOutRecorded;
        }
    }

    // Records the sign_out for userId on storage in its own transaction, attributed like the one
    // signOutAllSessionsForUser writes (the app's public tenant, the SuperTokens id). For sessions revoked only on
    // another storage, outside that transaction.
    private static void recordSignOut(Main main, AppIdentifier appIdentifier, Storage storage, String userId)
            throws StorageQueryException, TenantOrAppNotFoundException {
        AuditLogEvent[] event = new AuditLogEvent[1];
        try {
            ((ActivityLogSQLStorage) storage).startAuditedTransaction(appIdentifier, con -> {
                event[0] = signOutEvent(main, con, appIdentifier.getAsPublicTenantIdentifier(), storage, userId,
                        true, Set.of());
                return new AuditedResult<>(Boolean.TRUE, event[0]);
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
        ActiveUsers.activityEventCommitted(main, appIdentifier, storage, event[0]);
    }

    // Revokes the user's sessions in tenants, all backed by the SQL storage, and writes the user's sign_out, in one
    // transaction. The sign_out is recorded against the app's public tenant and the user's SuperTokens id, as before,
    // also when the user had no sessions, unless userId is not a user of the app either: then nothing is written.
    private static SignOut signOutAllSessionsForUser(Main main, AppIdentifier appIdentifier, Storage storage,
                                                     String userId, boolean revokeSessionsForLinkedAccounts,
                                                     List<TenantIdentifier> tenants)
            throws StorageQueryException, TenantOrAppNotFoundException {
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        SessionSQLStorage sessionStorage = (SessionSQLStorage) storage;
        AuditLogEvent[] signOutEvent = new AuditLogEvent[1];
        SignOut signOut;
        try {
            signOut = auditStorage.startAuditedTransaction(appIdentifier, con -> {
                signOutEvent[0] = null;
                Set<String> userIds = getUserIdsToFindSessionsBy(main, appIdentifier, userId,
                        revokeSessionsForLinkedAccounts, new TransactionLookups(main, appIdentifier, storage, con));
                List<String> revoked = new ArrayList<>();
                for (TenantIdentifier tenant : tenants) {
                    List<String> sessionHandles = new ArrayList<>();
                    for (String currUserId : userIds) {
                        sessionHandles.addAll(Arrays.asList(
                                sessionStorage.getAllNonExpiredSessionHandlesForUser_Transaction(con, tenant,
                                        currUserId)));
                    }
                    // The handles were read in this transaction, so a shortfall means another request revoked some
                    // of them since; they are revoked all the same.
                    if (!sessionHandles.isEmpty() && sessionStorage.deleteSession_Transaction(con, tenant,
                            sessionHandles.toArray(new String[0])) > 0) {
                        revoked.addAll(sessionHandles);
                    }
                }
                AuditLogEvent event = signOutEvent(main, con, appIdentifier.getAsPublicTenantIdentifier(), storage,
                        userId, !revoked.isEmpty(), userIds);
                signOutEvent[0] = event;
                if (event == null) {
                    return AuditedResult.withoutAudit(new SignOut(revoked, userIds, false), "Nothing was revoked "
                            + "and the userId is not a user of the app, so there is no sign_out to record.");
                }
                return new AuditedResult<>(new SignOut(revoked, userIds, true), event);
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
        if (signOutEvent[0] != null) {
            ActiveUsers.activityEventCommitted(main, appIdentifier, storage, signOutEvent[0]);
        }
        return signOut;
    }

    // POST /recipe/session/remove with sessionHandles: revokes the sessions and records a sign_out for each user
    // whose session it revoked, on the storage the session was deleted from. The handles are grouped by the storage
    // of their tenant, and each storage's reads, deletes and sign_outs run in one transaction, which writes nothing
    // when the storage holds none of the sessions. On a non-SQL storage this revokes as before, without a sign_out.
    // Every caller of this endpoint gets the sign_out, including the dashboard and an SDK revoking a session after a
    // legacy token-theft response (no reuse subtype): that is recorded as the victim's sign_out, by design. A reused
    // session the core revokes itself (CDI 5.6+) goes through revokeSessionUsingSessionHandles and records none, and
    // an SDK's later revoke of the same handle finds nothing to revoke, so it records none either.
    public static String[] signOutSessionsUsingSessionHandles(Main main, AppIdentifier appIdentifier,
                                                              String[] sessionHandles)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Map<String, Storage> storages = new LinkedHashMap<>();
        // Each transaction locks the sessions it reads until it commits, so they are read in one order, by tenant
        // id and handle: two requests revoking overlapping handles then never wait for each other's locks in a cycle.
        Map<String, Map<TenantIdentifier, List<String>>> sessionHandlesByStorage = new LinkedHashMap<>();
        for (String sessionHandle : sessionHandles) {
            String tenantId = getTenantIdFromSessionHandle(sessionHandle);
            TenantIdentifier tenantIdentifier = new TenantIdentifier(appIdentifier.getConnectionUriDomain(),
                    appIdentifier.getAppId(), tenantId == null ? TenantIdentifier.DEFAULT_TENANT_ID : tenantId);
            Storage storage = StorageLayer.getStorage(tenantIdentifier, main);
            storages.putIfAbsent(storage.getUserPoolId(), storage);
            sessionHandlesByStorage.computeIfAbsent(storage.getUserPoolId(),
                            k -> new TreeMap<>(Comparator.comparing(TenantIdentifier::getTenantId)))
                    .computeIfAbsent(tenantIdentifier, k -> new ArrayList<>()).add(sessionHandle);
        }
        for (Map<TenantIdentifier, List<String>> tenants : sessionHandlesByStorage.values()) {
            for (List<String> handles : tenants.values()) {
                Collections.sort(handles);
            }
        }

        List<String> revoked = new ArrayList<>();
        for (Map.Entry<String, Map<TenantIdentifier, List<String>>> entry : sessionHandlesByStorage.entrySet()) {
            Storage storage = storages.get(entry.getKey());
            if (storage.getType() != STORAGE_TYPE.SQL) {
                for (Map.Entry<TenantIdentifier, List<String>> tenant : entry.getValue().entrySet()) {
                    revoked.addAll(Arrays.asList(revokeSessionUsingSessionHandles(tenant.getKey(), storage,
                            tenant.getValue().toArray(new String[0]))));
                }
                continue;
            }
            revoked.addAll(signOutSessionsUsingSessionHandles(main, appIdentifier, storage, entry.getValue()));
        }
        return revoked.toArray(new String[0]);
    }

    private static List<String> signOutSessionsUsingSessionHandles(Main main, AppIdentifier appIdentifier,
                                                                   Storage storage,
                                                                   Map<TenantIdentifier, List<String>> sessionHandles)
            throws StorageQueryException, TenantOrAppNotFoundException {
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        SessionSQLStorage sessionStorage = (SessionSQLStorage) storage;
        List<AuditLogEvent> signOutEvents = new ArrayList<>();
        List<String> revoked;
        try {
            revoked = auditStorage.startAuditedTransaction(appIdentifier, con -> {
                signOutEvents.clear();
                List<String> revokedHandles = new ArrayList<>();
                // the user id of each revoked session's user, with the tenant of its first revoked session
                Map<String, TenantIdentifier> users = new LinkedHashMap<>();
                for (Map.Entry<TenantIdentifier, List<String>> tenant : sessionHandles.entrySet()) {
                    List<String> sessionsOfTenant = new ArrayList<>();
                    for (String sessionHandle : tenant.getValue()) {
                        io.supertokens.pluginInterface.session.SessionInfo sessionInfo = sessionStorage
                                .getSessionInfo_Transaction(tenant.getKey(), con, sessionHandle);
                        if (sessionInfo != null) {
                            sessionsOfTenant.add(sessionHandle);
                            users.putIfAbsent(sessionInfo.userId, tenant.getKey());
                        }
                    }
                    if (!sessionsOfTenant.isEmpty()) {
                        sessionStorage.deleteSession_Transaction(con, tenant.getKey(),
                                sessionsOfTenant.toArray(new String[0]));
                        revokedHandles.addAll(sessionsOfTenant);
                    }
                }
                for (Map.Entry<String, TenantIdentifier> user : users.entrySet()) {
                    signOutEvents.add(signOutEvent(main, con, user.getValue(), storage, user.getKey(), true,
                            Set.of()));
                }
                if (signOutEvents.isEmpty()) {
                    return AuditedResult.withoutAudit(revokedHandles, "None of the sessions exists: nothing was "
                            + "revoked, so there is no sign_out.");
                }
                return new AuditedResult<>(revokedHandles, signOutEvents.get(0),
                        signOutEvents.subList(1, signOutEvents.size()).toArray(new AuditLogEvent[0]));
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
        for (AuditLogEvent event : signOutEvents) {
            ActiveUsers.activityEventCommitted(main, appIdentifier, storage, event);
        }
        return revoked;
    }

    // The sign_out activity event for userId, attributed to its SuperTokens user id. The mapping lookup runs on the
    // transaction's connection and is skipped for an app with disable_user_id_mapping on.
    // The sign_out for userId, attributed to its SuperTokens id. Returns null, so no event is written, when no
    // session was revoked (revokedAny is false) and neither userId nor any of sessionUserIds, the ids its sessions
    // were looked up by (under disable_user_id_mapping_force they include the SuperTokens id of an external id), is
    // a user of the app: an arbitrary id then adds no activity row, and one longer than the activity log's user_id
    // column cannot fail the request.
    private static AuditLogEvent signOutEvent(Main main, TransactionConnection con, TenantIdentifier tenantIdentifier,
                                              Storage storage, String userId, boolean revokedAny,
                                              Set<String> sessionUserIds)
            throws StorageQueryException, TenantOrAppNotFoundException {
        AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();
        io.supertokens.pluginInterface.useridmapping.UserIdMapping userIdMapping = UserIdMapping.getUserIdMapping(
                main, con, appIdentifier, storage, userId, UserIdType.ANY);
        String superTokensUserId = userIdMapping != null ? userIdMapping.superTokensUserId : userId;
        if (!revokedAny && !isUserOfApp(con, appIdentifier, storage, superTokensUserId, sessionUserIds)) {
            return null;
        }
        // sign_out is never throttled, so there is always an event
        return Objects.requireNonNull(ActiveUsers.activityEventForTransaction(tenantIdentifier, main,
                superTokensUserId, superTokensUserId, null, ActivityEventType.SIGN_OUT));
    }

    private static boolean isUserOfApp(TransactionConnection con, AppIdentifier appIdentifier, Storage storage,
                                       String superTokensUserId, Set<String> otherUserIds)
            throws StorageQueryException {
        AuthRecipeSQLStorage authStorage = (AuthRecipeSQLStorage) storage;
        if (authStorage.doesUserIdExist_Transaction(con, appIdentifier, superTokensUserId)) {
            return true;
        }
        for (String userId : otherUserIds) {
            if (!userId.equals(superTokensUserId) && authStorage.doesUserIdExist_Transaction(con, appIdentifier,
                    userId)) {
                return true;
            }
        }
        return false;
    }

    @TestOnly
    public static String[] getAllNonExpiredSessionHandlesForUser(Main main, String userId)
            throws StorageQueryException {
        Storage storage = StorageLayer.getStorage(main);
        return getAllNonExpiredSessionHandlesForUser(main,
                ResourceDistributor.getAppForTesting().toAppIdentifier(), storage, userId, true);
    }

    public static String[] getAllNonExpiredSessionHandlesForUser(
            Main main, AppIdentifier appIdentifier, Storage storage, String userId,
            boolean fetchSessionsForAllLinkedAccounts)
            throws StorageQueryException {
        TenantConfig[] tenants = Multitenancy.getAllTenantsForApp(
                appIdentifier, main);

        List<String> sessionHandles = new ArrayList<>();

        Set<String> userIds = getUserIdsToFindSessionsBy(main, appIdentifier, userId,
                fetchSessionsForAllLinkedAccounts && storage.getType().equals(STORAGE_TYPE.SQL),
                new AutoCommitLookups(main, appIdentifier, storage));

        for (String currUserId : userIds) {
            for (TenantConfig tenant : tenants) {
                try {
                    sessionHandles.addAll(Arrays.asList(getNonExpiredSessionHandlesOfUserIds(
                            tenant.tenantIdentifier, StorageLayer.getStorage(tenant.tenantIdentifier, main),
                            Set.of(currUserId))));

                } catch (TenantOrAppNotFoundException e) {
                    // this might happen when a tenant was deleted after the tenant list was fetched
                    // it is okay to exclude that tenant in the results here
                }
            }
        }

        return sessionHandles.toArray(new String[0]);
    }

    public static String[] getAllNonExpiredSessionHandlesForUser(
            Main main, TenantIdentifier tenantIdentifier, Storage storage, String userId,
            boolean fetchSessionsForAllLinkedAccounts)
            throws StorageQueryException {
        Set<String> userIds = getUserIdsToFindSessionsBy(main, tenantIdentifier.toAppIdentifier(), userId,
                fetchSessionsForAllLinkedAccounts,
                new AutoCommitLookups(main, tenantIdentifier.toAppIdentifier(), storage));
        return getNonExpiredSessionHandlesOfUserIds(tenantIdentifier, storage, userIds);
    }

    private static String[] getNonExpiredSessionHandlesOfUserIds(TenantIdentifier tenantIdentifier, Storage storage,
                                                                 Set<String> userIds)
            throws StorageQueryException {
        List<String> sessionHandles = new ArrayList<>();
        for (String currUserId : userIds) {
            sessionHandles.addAll(List.of(((SessionStorage) storage)
                    .getAllNonExpiredSessionHandlesForUser(tenantIdentifier, currUserId)));
        }
        return sessionHandles.toArray(new String[0]);
    }

    // The ids a user's sessions are stored under. A session is stored under the recipe user id of the login method
    // it was created with, in its external form if that recipe user has a user id mapping, and callers may pass either
    // form. So this returns the given id and, if asked, the user ids of the account's linked login methods together
    // with their external ids; an external id given as userId is resolved to its SuperTokens id to find the account.
    // Mappings are read through the opt-out aware wrappers, so an app with disable_user_id_mapping reads none.
    //
    // With disable_user_id_mapping_force on, the core ignores the app's user id mappings and reports its users by
    // their SuperTokens user ids, but sessions created before that are stored under the external ids, and those
    // sessions keep reporting the external id as their user id. So a user's sessions can be stored under both ids,
    // and callers may pass either. For a forced app this resolves both ways, reading the mappings ignoring the
    // opt-out (as user deletion and link/unlink do): an external id is also resolved to its SuperTokens id, linked
    // login methods are looked up for both the given id and the resolved one, and then the external id of each id's
    // mapping is added. Nothing is replaced, only added: a mapping created with `force: true` on
    // POST /recipe/userid/map may name another user's SuperTokens id, and then listing or revoking either user's
    // sessions includes the other user's sessions too, as the config description documents.
    private static Set<String> getUserIdsToFindSessionsBy(Main main, AppIdentifier appIdentifier, String userId,
                                                          boolean fetchSessionsForAllLinkedAccounts,
                                                          UserLookups lookups)
            throws StorageQueryException {
        boolean forced = UserIdMappingOptOut.isForced(main, appIdentifier);
        Set<String> userIds = new HashSet<>();
        userIds.add(userId);
        List<String> superTokensUserIds = new ArrayList<>();
        superTokensUserIds.add(userId);
        if (forced) {
            io.supertokens.pluginInterface.useridmapping.UserIdMapping mapping =
                    lookups.getUserIdMappingIgnoringOptOut(userId, UserIdType.EXTERNAL);
            if (mapping != null && !mapping.superTokensUserId.equals(userId)) {
                superTokensUserIds.add(mapping.superTokensUserId);
                userIds.add(mapping.superTokensUserId);
            }
        }
        if (fetchSessionsForAllLinkedAccounts) {
            List<AuthRecipeUserInfo> primaryUsers = new ArrayList<>();
            for (String superTokensUserId : superTokensUserIds) {
                AuthRecipeUserInfo primaryUser = lookups.getPrimaryUserById(superTokensUserId);
                if (primaryUser != null) {
                    primaryUsers.add(primaryUser);
                }
            }
            if (primaryUsers.isEmpty() && !forced) {
                // userId may be the external id of a mapped user
                io.supertokens.pluginInterface.useridmapping.UserIdMapping mapping =
                        lookups.getUserIdMapping(userId, UserIdType.EXTERNAL);
                if (mapping != null) {
                    AuthRecipeUserInfo primaryUser = lookups.getPrimaryUserById(mapping.superTokensUserId);
                    if (primaryUser != null) {
                        primaryUsers.add(primaryUser);
                    }
                }
            }
            ArrayList<String> linkedSuperTokensUserIds = new ArrayList<>();
            for (AuthRecipeUserInfo primaryUser : primaryUsers) {
                for (LoginMethod lM : primaryUser.loginMethods) {
                    userIds.add(lM.getSupertokensUserId());
                    linkedSuperTokensUserIds.add(lM.getSupertokensUserId());
                }
            }
            if (!forced && !linkedSuperTokensUserIds.isEmpty()) {
                userIds.addAll(lookups.getExternalUserIds(linkedSuperTokensUserIds));
            }
        }
        if (forced) {
            for (String id : new ArrayList<>(userIds)) {
                io.supertokens.pluginInterface.useridmapping.UserIdMapping mapping =
                        lookups.getUserIdMappingIgnoringOptOut(id, UserIdType.SUPERTOKENS);
                if (mapping != null) {
                    userIds.add(mapping.externalUserId);
                }
            }
        }
        return userIds;
    }

    // The reads getUserIdsToFindSessionsBy makes, so revoking sessions can make them on its transaction's
    // connection. getUserIdMapping and getExternalUserIds read nothing for an app with disable_user_id_mapping on.
    private interface UserLookups {
        io.supertokens.pluginInterface.useridmapping.UserIdMapping getUserIdMapping(String userId,
                                                                                    UserIdType userIdType)
                throws StorageQueryException;

        io.supertokens.pluginInterface.useridmapping.UserIdMapping getUserIdMappingIgnoringOptOut(String userId,
                                                                                                  UserIdType userIdType)
                throws StorageQueryException;

        AuthRecipeUserInfo getPrimaryUserById(String userId) throws StorageQueryException;

        Collection<String> getExternalUserIds(ArrayList<String> superTokensUserIds) throws StorageQueryException;
    }

    private static class AutoCommitLookups implements UserLookups {
        private final Main main;
        private final AppIdentifier appIdentifier;
        private final Storage storage;

        AutoCommitLookups(Main main, AppIdentifier appIdentifier, Storage storage) {
            this.main = main;
            this.appIdentifier = appIdentifier;
            this.storage = storage;
        }

        @Override
        public io.supertokens.pluginInterface.useridmapping.UserIdMapping getUserIdMapping(String userId,
                                                                                           UserIdType userIdType)
                throws StorageQueryException {
            return UserIdMapping.getUserIdMapping(main, appIdentifier, storage, userId, userIdType);
        }

        @Override
        public io.supertokens.pluginInterface.useridmapping.UserIdMapping getUserIdMappingIgnoringOptOut(
                String userId, UserIdType userIdType) throws StorageQueryException {
            return UserIdMapping.getUserIdMappingIgnoringOptOut(appIdentifier, storage, userId, userIdType);
        }

        @Override
        public AuthRecipeUserInfo getPrimaryUserById(String userId) throws StorageQueryException {
            return ((AuthRecipeStorage) storage).getPrimaryUserById(appIdentifier, userId);
        }

        @Override
        public Collection<String> getExternalUserIds(ArrayList<String> superTokensUserIds)
                throws StorageQueryException {
            return UserIdMapping.getUserIdMappingForSuperTokensUserIds(main, appIdentifier, storage,
                    superTokensUserIds).values();
        }
    }

    private static class TransactionLookups implements UserLookups {
        private final Main main;
        private final AppIdentifier appIdentifier;
        private final Storage storage;
        private final TransactionConnection con;

        TransactionLookups(Main main, AppIdentifier appIdentifier, Storage storage, TransactionConnection con) {
            this.main = main;
            this.appIdentifier = appIdentifier;
            this.storage = storage;
            this.con = con;
        }

        @Override
        public io.supertokens.pluginInterface.useridmapping.UserIdMapping getUserIdMapping(String userId,
                                                                                           UserIdType userIdType)
                throws StorageQueryException {
            return UserIdMapping.getUserIdMapping(main, con, appIdentifier, storage, userId, userIdType);
        }

        @Override
        public io.supertokens.pluginInterface.useridmapping.UserIdMapping getUserIdMappingIgnoringOptOut(
                String userId, UserIdType userIdType) throws StorageQueryException {
            return UserIdMapping.getUserIdMappingIgnoringOptOut(con, appIdentifier, storage, userId, userIdType);
        }

        @Override
        public AuthRecipeUserInfo getPrimaryUserById(String userId) throws StorageQueryException {
            return ((AuthRecipeSQLStorage) storage).getPrimaryUserById_Transaction(appIdentifier, con, userId);
        }

        @Override
        public Collection<String> getExternalUserIds(ArrayList<String> superTokensUserIds)
                throws StorageQueryException {
            List<String> externalUserIds = new ArrayList<>();
            if (UserIdMappingOptOut.isReadSkipped(main, appIdentifier)) {
                return externalUserIds;
            }
            for (io.supertokens.pluginInterface.useridmapping.UserIdMapping mapping :
                    ((UserIdMappingSQLStorage) storage).getMultipleUserIdMapping_Transaction(con, appIdentifier,
                            superTokensUserIds, true)) {
                externalUserIds.add(mapping.externalUserId);
            }
            return externalUserIds;
        }
    }

    @TestOnly
    public static JsonObject getSessionData(Main main, String sessionHandle)
            throws StorageQueryException, UnauthorisedException {
        Storage storage = StorageLayer.getStorage(main);
        return getSessionData(
                ResourceDistributor.getAppForTesting(), storage,
                sessionHandle);
    }

    @Deprecated
    public static JsonObject getSessionData(TenantIdentifier tenantIdentifier, Storage storage,
                                            String sessionHandle)
            throws StorageQueryException, UnauthorisedException {
        io.supertokens.pluginInterface.session.SessionInfo session = StorageUtils.getSessionStorage(storage)
                .getSession(tenantIdentifier, sessionHandle);
        if (session == null || session.expiry <= System.currentTimeMillis()) {
            throw new UnauthorisedException("Session does not exist.");
        }
        return session.userDataInDatabase;
    }

    @TestOnly
    public static JsonObject getJWTData(Main main, String sessionHandle)
            throws StorageQueryException, UnauthorisedException {
        Storage storage = StorageLayer.getStorage(main);
        return getJWTData(
                ResourceDistributor.getAppForTesting(), storage,
                sessionHandle);
    }

    @Deprecated
    public static JsonObject getJWTData(TenantIdentifier tenantIdentifier, Storage storage, String sessionHandle)
            throws StorageQueryException, UnauthorisedException {
        io.supertokens.pluginInterface.session.SessionInfo session = StorageUtils.getSessionStorage(storage)
                .getSession(tenantIdentifier, sessionHandle);
        if (session == null || session.expiry <= System.currentTimeMillis()) {
            throw new UnauthorisedException("Session does not exist.");
        }
        return session.userDataInJWT;
    }

    @TestOnly
    public static io.supertokens.pluginInterface.session.SessionInfo getSession(Main main, String sessionHandle)
            throws StorageQueryException, UnauthorisedException {
        Storage storage = StorageLayer.getStorage(main);
        return getSession(
                ResourceDistributor.getAppForTesting(), storage,
                sessionHandle);
    }

    /**
     * Used to retrieve all session information for a given session handle.
     * Used by:
     * - /recipe/session GET
     */
    public static io.supertokens.pluginInterface.session.SessionInfo getSession(
            TenantIdentifier tenantIdentifier, Storage storage, String sessionHandle)
            throws StorageQueryException, UnauthorisedException {
        io.supertokens.pluginInterface.session.SessionInfo session = StorageUtils.getSessionStorage(storage)
                .getSession(tenantIdentifier, sessionHandle);

        // If there is no session, or session is expired
        if (session == null || session.expiry <= System.currentTimeMillis()) {
            throw new UnauthorisedException("Session does not exist.");
        }

        return session;
    }

    @TestOnly
    public static void updateSession(Main main, String sessionHandle,
                                     @Nullable JsonObject sessionData,
                                     @Nullable JsonObject jwtData,
                                     AccessToken.VERSION version)
            throws StorageQueryException, UnauthorisedException, AccessTokenPayloadError {
        Storage storage = StorageLayer.getStorage(main);
        updateSession(ResourceDistributor.getAppForTesting(), storage,
                sessionHandle, sessionData, jwtData, version);
    }

    public static void updateSession(TenantIdentifier tenantIdentifier, Storage storage,
                                     String sessionHandle, @Nullable JsonObject sessionData,
                                     @Nullable JsonObject jwtData, AccessToken.VERSION version)
            throws StorageQueryException, UnauthorisedException, AccessTokenPayloadError {
        if (jwtData != null) {
            AccessTokenInfo.withoutDegradedClaim(jwtData);
        }
        if (jwtData != null &&
                Arrays.stream(AccessTokenInfo.getRequiredAndProtectedProps(version)).anyMatch(jwtData::has)) {
            throw new AccessTokenPayloadError("The user payload contains protected field");
        }

        io.supertokens.pluginInterface.session.SessionInfo session = StorageUtils.getSessionStorage(storage)
                .getSession(tenantIdentifier, sessionHandle);
        // If there is no session, or session is expired
        if (session == null || session.expiry <= System.currentTimeMillis()) {
            throw new UnauthorisedException("Session does not exist.");
        }

        int numberOfRowsAffected = StorageUtils.getSessionStorage(storage)
                .updateSession(tenantIdentifier, sessionHandle, sessionData, jwtData);
        if (numberOfRowsAffected != 1) {
            throw new UnauthorisedException("Session does not exist.");
        }
    }

    @Deprecated
    public static void updateSessionBeforeCDI2_21(TenantIdentifier tenantIdentifier, Storage storage,
                                                  String sessionHandle, @Nullable JsonObject sessionData,
                                                  @Nullable JsonObject jwtData)
            throws StorageQueryException, UnauthorisedException {
        if (jwtData != null) {
            // The core's own claim is not stored in a session payload (see updateSession above).
            AccessTokenInfo.withoutDegradedClaim(jwtData);
        }

        io.supertokens.pluginInterface.session.SessionInfo session = StorageUtils.getSessionStorage(storage)
                .getSession(tenantIdentifier, sessionHandle);
        // If there is no session, or session is expired
        if (session == null || session.expiry <= System.currentTimeMillis()) {
            throw new UnauthorisedException("Session does not exist.");
        }

        int numberOfRowsAffected = StorageUtils.getSessionStorage(storage)
                .updateSession(tenantIdentifier, sessionHandle, sessionData,
                        jwtData);
        if (numberOfRowsAffected != 1) {
            throw new UnauthorisedException("Session does not exist.");
        }
    }

    public static String getTenantIdFromSessionHandle(String sessionHandle) {
        String[] parts = sessionHandle.split("_");
        if (parts.length == 1) {
            return null;
        }

        return parts[1];
    }
}
