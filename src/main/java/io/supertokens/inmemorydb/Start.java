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

package io.supertokens.inmemorydb;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.inmemorydb.config.Config;
import io.supertokens.inmemorydb.config.SQLiteConfig;
import io.supertokens.inmemorydb.queries.*;
import io.supertokens.pluginInterface.*;
import io.supertokens.pluginInterface.accountinfo.AccountInfoStorage;
import io.supertokens.pluginInterface.cacheInvalidation.CacheInvalidationListener;
import io.supertokens.pluginInterface.cacheInvalidation.CacheInvalidationSubscription;
import io.supertokens.pluginInterface.authRecipe.*;
import io.supertokens.pluginInterface.authRecipe.exceptions.*;
import io.supertokens.pluginInterface.authRecipe.sqlStorage.AuthRecipeSQLStorage;
import io.supertokens.pluginInterface.bulkimport.BulkImportStorage;
import io.supertokens.pluginInterface.bulkimport.PrimaryUser;
import io.supertokens.pluginInterface.dashboard.DashboardSearchTags;
import io.supertokens.pluginInterface.dashboard.DashboardSessionInfo;
import io.supertokens.pluginInterface.dashboard.DashboardUser;
import io.supertokens.pluginInterface.dashboard.exceptions.UserIdNotFoundException;
import io.supertokens.pluginInterface.dashboard.sqlStorage.DashboardSQLStorage;
import io.supertokens.pluginInterface.emailpassword.EmailPasswordImportUser;
import io.supertokens.pluginInterface.emailpassword.PasswordResetTokenInfo;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicateEmailException;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicatePasswordResetTokenException;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicateUserIdException;
import io.supertokens.pluginInterface.emailpassword.sqlStorage.EmailPasswordSQLStorage;
import io.supertokens.pluginInterface.emailverification.EmailVerificationStorage;
import io.supertokens.pluginInterface.emailverification.EmailVerificationTokenInfo;
import io.supertokens.pluginInterface.emailverification.exception.DuplicateEmailVerificationTokenException;
import io.supertokens.pluginInterface.emailverification.sqlStorage.EmailVerificationSQLStorage;
import io.supertokens.pluginInterface.exceptions.DbInitException;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTRecipeStorage;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.exceptions.DuplicateKeyIdException;
import io.supertokens.pluginInterface.jwt.sqlstorage.JWTRecipeSQLStorage;
import io.supertokens.inmemorydb.queries.ActivityLogQueries;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditLogEvent;
import io.supertokens.pluginInterface.migration.MigrationBackfillStorage;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.MultitenancyStorage;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.DuplicateClientTypeException;
import io.supertokens.pluginInterface.multitenancy.exceptions.DuplicateTenantException;
import io.supertokens.pluginInterface.multitenancy.exceptions.DuplicateThirdPartyIdException;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.multitenancy.sqlStorage.MultitenancySQLStorage;
import io.supertokens.pluginInterface.oauth.OAuthClient;
import io.supertokens.pluginInterface.oauth.OAuthLogoutChallenge;
import io.supertokens.pluginInterface.oauth.OAuthStorage;
import io.supertokens.pluginInterface.oauth.exception.DuplicateOAuthLogoutChallengeException;
import io.supertokens.pluginInterface.oauth.exception.OAuthClientNotFoundException;
import io.supertokens.pluginInterface.oauth.sqlStorage.OAuthSQLStorage;
import io.supertokens.pluginInterface.opentelemetry.OtelProvider;
import io.supertokens.pluginInterface.passwordless.PasswordlessCode;
import io.supertokens.pluginInterface.passwordless.PasswordlessDevice;
import io.supertokens.pluginInterface.passwordless.PasswordlessImportUser;
import io.supertokens.pluginInterface.passwordless.exception.*;
import io.supertokens.pluginInterface.passwordless.sqlStorage.PasswordlessSQLStorage;
import io.supertokens.pluginInterface.saml.SAMLClaimsInfo;
import io.supertokens.pluginInterface.saml.SAMLClient;
import io.supertokens.pluginInterface.saml.SAMLRelayStateInfo;
import io.supertokens.pluginInterface.saml.SAMLStorage;
import io.supertokens.pluginInterface.session.SessionInfo;
import io.supertokens.pluginInterface.session.SessionStorage;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.pluginInterface.thirdparty.ThirdPartyImportUser;
import io.supertokens.pluginInterface.thirdparty.exception.DuplicateThirdPartyUserException;
import io.supertokens.pluginInterface.thirdparty.sqlStorage.ThirdPartySQLStorage;
import io.supertokens.pluginInterface.totp.TOTPDevice;
import io.supertokens.pluginInterface.totp.TOTPStorage;
import io.supertokens.pluginInterface.totp.TOTPUsedCode;
import io.supertokens.pluginInterface.totp.exception.DeviceAlreadyExistsException;
import io.supertokens.pluginInterface.totp.exception.UnknownDeviceException;
import io.supertokens.pluginInterface.totp.exception.UnknownTotpUserIdException;
import io.supertokens.pluginInterface.totp.exception.UsedCodeAlreadyExistsException;
import io.supertokens.pluginInterface.totp.sqlStorage.TOTPSQLStorage;
import io.supertokens.pluginInterface.useridmapping.*;
import io.supertokens.pluginInterface.useridmapping.exception.UnknownSuperTokensUserIdException;
import io.supertokens.pluginInterface.useridmapping.exception.UserIdMappingAlreadyExistsException;
import io.supertokens.pluginInterface.useridmapping.sqlStorage.UserIdMappingSQLStorage;
import io.supertokens.pluginInterface.usermetadata.UserMetadataStorage;
import io.supertokens.pluginInterface.usermetadata.sqlStorage.UserMetadataSQLStorage;
import io.supertokens.pluginInterface.userroles.UserRolesStorage;
import io.supertokens.pluginInterface.userroles.exception.DuplicateUserRoleMappingException;
import io.supertokens.pluginInterface.userroles.exception.UnknownRoleException;
import io.supertokens.pluginInterface.userroles.sqlStorage.UserRolesSQLStorage;
import io.supertokens.pluginInterface.webauthn.AccountRecoveryTokenInfo;
import io.supertokens.pluginInterface.webauthn.WebAuthNOptions;
import io.supertokens.pluginInterface.webauthn.WebAuthNStoredCredential;
import io.supertokens.pluginInterface.webauthn.exceptions.*;
import io.supertokens.pluginInterface.webauthn.slqStorage.WebAuthNSQLStorage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.TestOnly;
import org.sqlite.SQLiteException;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

public class Start
        implements SessionSQLStorage, EmailPasswordSQLStorage, EmailVerificationSQLStorage, ThirdPartySQLStorage,
        JWTRecipeSQLStorage, PasswordlessSQLStorage, UserMetadataSQLStorage, UserRolesSQLStorage, UserIdMappingStorage,
        UserIdMappingSQLStorage, MultitenancyStorage, MultitenancySQLStorage, TOTPSQLStorage, ActiveUsersStorage,
        ActiveUsersSQLStorage, DashboardSQLStorage, AuthRecipeSQLStorage, OAuthStorage, OAuthSQLStorage, WebAuthNSQLStorage,
        SAMLStorage, UserLockingStorage, AccountInfoStorage, MigrationBackfillStorage, ActivityLogSQLStorage {

    private static final Object appenderLock = new Object();
    private static final String ACCESS_TOKEN_SIGNING_KEY_NAME = "access_token_signing_key";
    private static final String REFRESH_TOKEN_KEY_NAME = "refresh_token_key";
    public static boolean isTesting = false;
    private static boolean silent = false;
    boolean enabled = true;
    private final ResourceDistributor resourceDistributor;
    private String processId;
    private Main main;

    public Start(Main main) {
        this.resourceDistributor = new ResourceDistributor();
        this.main = main;
    }

    public ResourceDistributor getResourceDistributor() {
        return resourceDistributor;
    }

    public String getProcessId() {
        return this.processId;
    }

    @Override
    public void constructor(String processId, boolean silent, boolean isTesting) {
        this.processId = processId;
        Start.silent = silent;
        Start.isTesting = isTesting;
    }

    @Override
    public Storage createBulkImportProxyStorageInstance() {
        throw new UnsupportedOperationException("'createBulkImportProxyStorageInstance' is not supported for in-memory db");
        
    }

    @Override
    public void closeConnectionForBulkImportProxyStorage() throws StorageQueryException {
        throw new UnsupportedOperationException(
                "closeConnectionForBulkImportProxyStorage should only be called from BulkImportProxyStorage");
    }

    @Override
    public void commitTransactionForBulkImportProxyStorage() throws StorageQueryException {
        throw new UnsupportedOperationException(
                "commitTransactionForBulkImportProxyStorage should only be called from BulkImportProxyStorage");
    }

    @Override
    public void rollbackTransactionForBulkImportProxyStorage() throws StorageQueryException {
        throw new UnsupportedOperationException(
                "rollbackTransactionForBulkImportProxyStorage should only be called from BulkImportProxyStorage");
    }

    @Override
    public STORAGE_TYPE getType() {
        return STORAGE_TYPE.SQL;
    }

    @Override
    public void loadConfig(JsonObject ignored, Set<LOG_LEVEL> logLevel, TenantIdentifier tenantIdentifier)
            throws InvalidConfigException {
        Config.loadConfig(this);
    }

    @Override
    public String getUserPoolId() {
        // we do not allow multiple in memory dbs as that is not really useful in any way..
        return "same-user-pool";
    }

    @Override
    public String getConnectionPoolId() {
        // we do not allow multiple in memory dbs as that is not really useful in any way..
        return "same-connection-pool";
    }

    @Override
    public void assertThatConfigFromSameUserPoolIsNotConflicting(JsonObject otherConfig) throws InvalidConfigException {
        // there is nothing to check here cause there is no config specific to in mem db that the user
        // can give anyway.
    }

    @Override
    public void initFileLogging(String infoLogPath, String errorLogPath, OtelProvider otelProvider) {
        // no op
    }

    @Override
    public void stopLogging() {
        // no op
    }

    @Override
    public void initStorage(boolean shouldWait, List<TenantIdentifier> tenantIdentifiers) throws DbInitException {
        if (ConnectionPool.isAlreadyInitialised(this)) {
            return;
        }
        try {
            ConnectionPool.initPool(this, shouldWait);
            GeneralQueries.createTablesIfNotExists(this, this.main);
        } catch (SQLException | StorageQueryException e) {
            throw new DbInitException(e);
        }
    }

    @Override
    public void verifySchema(boolean strictMode) {
        // The in-memory database is created fresh by this process, so it always matches this version's schema.
    }

    @Override
    public <T> T startTransaction(TransactionLogic<T> logic)
            throws StorageTransactionLogicException, StorageQueryException {
        int tries = 0;
        while (true) {
            tries++;
            try {
                return startTransactionHelper(logic);
            } catch (SQLException | StorageQueryException | StorageTransactionLogicException |
                     TenantOrAppNotFoundException e) {
                if ((e instanceof SQLTransactionRollbackException
                        || (e.getMessage() != null && e.getMessage().toLowerCase().contains("deadlock")))
                        && tries < 3) {
                    ProcessState.getInstance(this.main).addState(ProcessState.PROCESS_STATE.DEADLOCK_FOUND, e);
                    continue; // this because deadlocks are not necessarily a result of faulty logic. They can
                    // happen
                }
                if (e instanceof StorageQueryException) {
                    throw (StorageQueryException) e;
                } else if (e instanceof StorageTransactionLogicException) {
                    throw (StorageTransactionLogicException) e;
                }
                throw new StorageQueryException(e);
            }
        }
    }

    private <T> T startTransactionHelper(TransactionLogic<T> logic)
            throws StorageQueryException, StorageTransactionLogicException, SQLException, TenantOrAppNotFoundException {
        Connection con = null;
        try {
            con = ConnectionPool.getConnection(this);
            con.setAutoCommit(false);
            TransactionCounters.transactionOpened();
            // Mark this thread as holding a connection from this pool for the duration of the callback, so a
            // nested same-pool borrow (a helper not threading `con`) is caught by ConnectionPool's guard.
            ConnectionPool.enterTransaction(this);
            try {
                return logic.mainLogicAndCommit(new TransactionConnection(con));
            } finally {
                ConnectionPool.exitTransaction(this);
            }
        } catch (Exception e) {
            if (con != null) {
                con.rollback();
            }
            throw e;
        } finally {
            if (con != null) {
                con.setAutoCommit(true);
                con.close();
            }
        }
    }

    @Override
    public void commitTransaction(TransactionConnection con) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            sqlCon.commit();
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }

    }

    @Override
    public KeyValueInfo getLegacyAccessTokenSigningKey_Transaction(AppIdentifier appIdentifier,
                                                                   TransactionConnection con)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return GeneralQueries.getKeyValue_Transaction(this, sqlCon, appIdentifier.getAsPublicTenantIdentifier(),
                    ACCESS_TOKEN_SIGNING_KEY_NAME);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void removeLegacyAccessTokenSigningKey_Transaction(AppIdentifier appIdentifier,
                                                              TransactionConnection con) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            GeneralQueries.deleteKeyValue_Transaction(this, sqlCon,
                    appIdentifier.getAsPublicTenantIdentifier(), ACCESS_TOKEN_SIGNING_KEY_NAME);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public KeyValueInfo[] getAccessTokenSigningKeys_Transaction(AppIdentifier appIdentifier,
                                                                TransactionConnection con)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return SessionQueries.getAccessTokenSigningKeys_Transaction(this, sqlCon, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addAccessTokenSigningKey_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                     KeyValueInfo info)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            SessionQueries.addAccessTokenSigningKey_Transaction(this, sqlCon, appIdentifier, info.createdAtTime,
                    info.value);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                String errorMessage = e.getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isForeignKeyConstraintError(sqlCon,
                        errorMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void removeAccessTokenSigningKeysBefore(AppIdentifier appIdentifier, long time)
            throws StorageQueryException {
        try {
            SessionQueries.removeAccessTokenSigningKeysBefore(this, appIdentifier, time);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public KeyValueInfo getRefreshTokenSigningKey_Transaction(AppIdentifier appIdentifier,
                                                              TransactionConnection con) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return GeneralQueries.getKeyValue_Transaction(this, sqlCon,
                    appIdentifier.getAsPublicTenantIdentifier(), REFRESH_TOKEN_KEY_NAME);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void setRefreshTokenSigningKey_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                      KeyValueInfo info)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            GeneralQueries.setKeyValue_Transaction(this, sqlCon,
                    appIdentifier.getAsPublicTenantIdentifier(), REFRESH_TOKEN_KEY_NAME, info);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @TestOnly
    @Override
    public void deleteAllInformation() {
        /* no-op */
    }

    @Override
    public void close() {
        ConnectionPool.close(this);
    }

    @Override
    public void createNewSession(TenantIdentifier tenantIdentifier, String sessionHandle, String userId,
                                 String refreshTokenHash2,
                                 JsonObject userDataInDatabase, long expiry, JsonObject userDataInJWT,
                                 long createdAtTime, boolean useStaticKey)
            throws StorageQueryException, TenantOrAppNotFoundException {
        try {
            SessionQueries.createNewSession(this, tenantIdentifier, sessionHandle, userId, refreshTokenHash2,
                    userDataInDatabase, expiry, userDataInJWT, createdAtTime, useStaticKey);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createNewSession_Transaction(TransactionConnection con, TenantIdentifier tenantIdentifier,
                                             String sessionHandle, String userId, String refreshTokenHash2,
                                             JsonObject userDataInDatabase, long expiry, JsonObject userDataInJWT,
                                             long createdAtTime, boolean useStaticKey)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            SessionQueries.createNewSession_Transaction(this, sqlCon, tenantIdentifier, sessionHandle, userId,
                    refreshTokenHash2, userDataInDatabase, expiry, userDataInJWT, createdAtTime, useStaticKey);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();
                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteSessionsOfUser(AppIdentifier appIdentifier, String userId) throws StorageQueryException {
        try {
            SessionQueries.deleteSessionsOfUser(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deleteSessionsOfUser(TenantIdentifier tenantIdentifier, String userId) throws StorageQueryException {
        try {
            return SessionQueries.deleteSessionsOfUser(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int getNumberOfSessions(TenantIdentifier tenantIdentifier) throws StorageQueryException {
        try {
            return SessionQueries.getNumberOfSessions(this, tenantIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int deleteSession(TenantIdentifier tenantIdentifier, String[] sessionHandles) throws StorageQueryException {
        try {
            return SessionQueries.deleteSession(this, tenantIdentifier, sessionHandles);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String[] getAllNonExpiredSessionHandlesForUser(TenantIdentifier tenantIdentifier, String userId)
            throws StorageQueryException {
        try {
            return SessionQueries.getAllNonExpiredSessionHandlesForUser(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    private String[] getAllNonExpiredSessionHandlesForUser(AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            return SessionQueries.getAllNonExpiredSessionHandlesForUser(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteAllExpiredSessions() throws StorageQueryException {
        try {
            SessionQueries.deleteAllExpiredSessions(this);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public KeyValueInfo getKeyValue(TenantIdentifier tenantIdentifier, String key) throws StorageQueryException {
        try {
            return GeneralQueries.getKeyValue(this, tenantIdentifier, key);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void setKeyValue(TenantIdentifier tenantIdentifier, String key, KeyValueInfo info)
            throws StorageQueryException, TenantOrAppNotFoundException {
        try {
            GeneralQueries.setKeyValue(this, tenantIdentifier, key, info);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void setStorageLayerEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    public SessionInfo getSession(TenantIdentifier tenantIdentifier, String sessionHandle)
            throws StorageQueryException {
        try {
            return SessionQueries.getSession(this, tenantIdentifier, sessionHandle);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int updateSession(TenantIdentifier tenantIdentifier, String sessionHandle, @Nullable JsonObject sessionData,
                             @Nullable JsonObject jwtPayload)
            throws StorageQueryException {
        try {
            return SessionQueries.updateSession(this, tenantIdentifier, sessionHandle, sessionData, jwtPayload);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public SessionInfo getSessionInfo_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                  String sessionHandle)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return SessionQueries.getSessionInfo_Transaction(this, sqlCon, tenantIdentifier, sessionHandle);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateSessionInfo_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                              String sessionHandle, String refreshTokenHash2,
                                              String prevRefreshTokenHash2, Long refreshTokenRotatedAt,
                                              long expiry, boolean useStaticKey) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            SessionQueries.updateSessionInfo_Transaction(this, sqlCon, tenantIdentifier, sessionHandle,
                    refreshTokenHash2, prevRefreshTokenHash2, refreshTokenRotatedAt, expiry, useStaticKey);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteSessionsOfUser_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            SessionQueries.deleteSessionsOfUser_Transaction(sqlCon, this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int deleteSession_Transaction(TransactionConnection con, TenantIdentifier tenantIdentifier,
                                         String[] sessionHandles) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return SessionQueries.deleteSession_Transaction(this, sqlCon, tenantIdentifier, sessionHandles);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String[] getAllNonExpiredSessionHandlesForUser_Transaction(TransactionConnection con,
                                                                      TenantIdentifier tenantIdentifier,
                                                                      String userId) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return SessionQueries.getAllNonExpiredSessionHandlesForUser_Transaction(this, sqlCon, tenantIdentifier,
                    userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void setKeyValue_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con, String key,
                                        KeyValueInfo info)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            GeneralQueries.setKeyValue_Transaction(this, sqlCon, tenantIdentifier, key, info);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    // The in-memory database belongs to one core instance, so there is nobody to tell.
    @Override
    public void publishCacheInvalidation_Transaction(TransactionConnection con, String payload) {
    }

    @Override
    public CacheInvalidationSubscription subscribeToCacheInvalidations(CacheInvalidationListener listener) {
        return () -> {
        };
    }

    @Override
    public KeyValueInfo getKeyValue_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                String key) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return GeneralQueries.getKeyValue_Transaction(this, sqlCon, tenantIdentifier, key);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean canBeUsed(JsonObject configJson) {
        return true;
    }

    @Override
    public void updateConfigJsonFromEnv(JsonObject configJson) {
        // do nothing
    }

    @Override
    public boolean isUserIdBeingUsedInNonAuthRecipe(AppIdentifier appIdentifier, String className, String userId)
            throws StorageQueryException {
        // check if the input userId is being used in nonAuthRecipes.
        if (className.equals(SessionStorage.class.getName())) {
            String[] sessionHandlesForUser = getAllNonExpiredSessionHandlesForUser(appIdentifier, userId);
            return sessionHandlesForUser.length > 0;
        } else if (className.equals(UserRolesStorage.class.getName())) {
            String[] roles = getRolesForUser(appIdentifier, userId);
            return roles.length > 0;
        } else if (className.equals(UserMetadataStorage.class.getName())) {
            JsonObject userMetadata = getUserMetadata(appIdentifier, userId);
            return userMetadata != null;
        } else if (className.equals(EmailVerificationStorage.class.getName())) {
            try {
                return EmailVerificationQueries.isUserIdBeingUsedForEmailVerification(this, appIdentifier, userId);
            } catch (SQLException e) {
                throw new StorageQueryException(e);
            }
        } else if (className.equals(TOTPStorage.class.getName())) {
            try {
                TOTPDevice[] devices = TOTPQueries.getDevices(this, appIdentifier, userId);
                return devices.length > 0;
            } catch (SQLException e) {
                throw new StorageQueryException(e);
            }
        } else if (className.equals(TOTPStorage.class.getName())) {
            try {
                TOTPDevice[] devices = TOTPQueries.getDevices(this, appIdentifier, userId);
                return devices.length > 0;
            } catch (SQLException e) {
                throw new StorageQueryException(e);
            }
        } else if (className.equals(JWTRecipeStorage.class.getName())) {
            return false;
        } else {
            throw new IllegalStateException("ClassName: " + className + " is not part of NonAuthRecipeStorage");
        }
    }

    @Override
    public Map<String, List<String>> findNonAuthRecipesWhereForUserIdsUsed(AppIdentifier appIdentifier,
                                                                           List<String> userIds)
            throws StorageQueryException {
        throw new UnsupportedOperationException("'findNonAuthRecipesWhereForUserIdsUsed' is not supported for in-memory db");

    }

    @TestOnly
    @Override
    public void addInfoToNonAuthRecipesBasedOnUserId(TenantIdentifier tenantIdentifier, String className, String userId)
            throws StorageQueryException {
        if (!isTesting) {
            throw new UnsupportedOperationException();
        }

        // add entries to nonAuthRecipe tables with input userId
        if (className.equals(SessionStorage.class.getName())) {
            try {
                createNewSession(tenantIdentifier, "sessionHandle", userId, "refreshTokenHash",
                        new JsonObject(),
                        System.currentTimeMillis() + 1000000, new JsonObject(), System.currentTimeMillis(), false);
            } catch (Exception e) {
                throw new StorageQueryException(e);
            }
        } else if (className.equals(UserRolesStorage.class.getName())) {
            try {
                String role = "testRole";
                this.startTransaction(con -> {
                    try {
                        createNewRoleOrDoNothingIfExists_Transaction(tenantIdentifier.toAppIdentifier(), con, role);
                    } catch (TenantOrAppNotFoundException e) {
                        throw new IllegalStateException(e);
                    }
                    return null;
                });
                try {
                    addRoleToUser(tenantIdentifier, userId, role);
                } catch (Exception e) {
                    throw new StorageTransactionLogicException(e);
                }
            } catch (StorageTransactionLogicException e) {
                throw new StorageQueryException(e.actualException);
            }
        } else if (className.equals(EmailVerificationStorage.class.getName())) {
            try {
                EmailVerificationTokenInfo info = new EmailVerificationTokenInfo(userId, "someToken", 10000,
                        "test123@example.com");
                addEmailVerificationToken(tenantIdentifier, info);

            } catch (DuplicateEmailVerificationTokenException e) {
                throw new StorageQueryException(e);
            } catch (TenantOrAppNotFoundException e) {
                throw new IllegalStateException(e);
            }
        } else if (className.equals(UserMetadataStorage.class.getName())) {
            JsonObject data = new JsonObject();
            data.addProperty("test", "testData");
            try {
                this.startTransaction(con -> {
                    try {
                        setUserMetadata_Transaction(tenantIdentifier.toAppIdentifier(), con, userId, data);
                    } catch (TenantOrAppNotFoundException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                    return null;
                });
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw new IllegalStateException(e);
                }
                throw new StorageQueryException(e);
            }
        } else if (className.equals(TOTPStorage.class.getName())) {
            try {
                TOTPDevice device = new TOTPDevice(userId, "testDevice", "secret", 0, 30, false,
                        System.currentTimeMillis());
                this.startTransaction(con -> {
                    try {
                        long now = System.currentTimeMillis();
                        Connection sqlCon = (Connection) con.getConnection();
                        TOTPQueries.createDevice_Transaction(this, sqlCon, tenantIdentifier.toAppIdentifier(), device);
                        TOTPQueries.insertUsedCode_Transaction(this,
                                sqlCon, tenantIdentifier,
                                new TOTPUsedCode(userId, "123456", true, 1000 + now, now));
                    } catch (SQLException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                    return null;
                });

            } catch (StorageTransactionLogicException e) {
                throw new StorageQueryException(e.actualException);
            }
        } else if (className.equals(JWTRecipeStorage.class.getName())) {
            /* Since JWT recipe tables do not store userId we do not add any data to them */
        } else if (className.equals(BulkImportStorage.class.getName())){
            //ignore
        } else if (className.equals(OAuthStorage.class.getName())) {
            /* Since OAuth tables store client-related data, we don't add user-specific data here */
        } else if (className.equals(SAMLStorage.class.getName())) {
            // no user specific data here
        } else if (className.equals(ActiveUsersStorage.class.getName())) {
            try {
                ActiveUsersQueries.updateUserLastActive(this, tenantIdentifier.toAppIdentifier(), userId);
            } catch (SQLException e) {
                throw new StorageQueryException(e);
            }
        } else {
            throw new IllegalStateException("ClassName: " + className + " is not part of NonAuthRecipeStorage");
        }
    }

    @Override
    public void modifyConfigToAddANewUserPoolForTesting(JsonObject config, int poolNumber) {
        // do nothing cause we have only one in mem db.
    }

    @Override
    public String[] getProtectedConfigsFromSuperTokensSaaSUsers() {
        return new String[0];
    }

    @Override
    public AuthRecipeUserInfo signUp(TenantIdentifier tenantIdentifier, String id, String email, String passwordHash,
                                     long timeJoined)
            throws StorageQueryException, DuplicateUserIdException, DuplicateEmailException,
            TenantOrAppNotFoundException {
        try {
            return EmailPasswordQueries.signUp(this, tenantIdentifier, id, email, passwordHash, timeJoined);
        } catch (StorageTransactionLogicException eTemp) {
            if (eTemp.actualException instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = eTemp.actualException.getMessage();

                if (isUniqueConstraintError(serverMessage, config.getEmailPasswordUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                } else if (isPrimaryKeyError(serverMessage, config.getEmailPasswordUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getEmailPasswordUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new DuplicateUserIdException();
                } else if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    throw new DuplicateEmailException();

                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(eTemp.actualException);
        }
    }

    @Override
    public AuthRecipeUserInfo signUp_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                 String id, String email, String passwordHash, long timeJoined)
            throws StorageQueryException, DuplicateUserIdException, DuplicateEmailException,
            TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return EmailPasswordQueries.signUp_Transaction(this, sqlCon, tenantIdentifier, id, email, passwordHash,
                    timeJoined);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isUniqueConstraintError(serverMessage, config.getEmailPasswordUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                } else if (isPrimaryKeyError(serverMessage, config.getEmailPasswordUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getEmailPasswordUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new DuplicateUserIdException();
                } else if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    throw new DuplicateEmailException();

                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addPasswordResetToken(AppIdentifier appIdentifier, PasswordResetTokenInfo passwordResetTokenInfo)
            throws StorageQueryException, UnknownUserIdException, DuplicatePasswordResetTokenException {
        try {
            EmailPasswordQueries.addPasswordResetToken(this, appIdentifier, passwordResetTokenInfo.userId,
                    passwordResetTokenInfo.token, passwordResetTokenInfo.tokenExpiry, passwordResetTokenInfo.email);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                String serverMessage = e.getMessage();

                if (isPrimaryKeyError(serverMessage, Config.getConfig(this).getPasswordResetTokensTable(),
                        new String[]{"app_id", "user_id", "token"})) {
                    throw new DuplicatePasswordResetTokenException();
                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        Config.getConfig(this).getEmailPasswordUsersTable(),
                        new String[]{"app_id", "user_id"},
                        new Object[]{appIdentifier.getAppId(), passwordResetTokenInfo.userId})) {
                    throw new UnknownUserIdException();
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordResetTokenInfo getPasswordResetTokenInfo(AppIdentifier appIdentifier, String token)
            throws StorageQueryException {
        try {
            return EmailPasswordQueries.getPasswordResetTokenInfo(this, appIdentifier, token);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordResetTokenInfo[] getAllPasswordResetTokenInfoForUser(AppIdentifier appIdentifier,
                                                                        String userId) throws StorageQueryException {
        try {
            return EmailPasswordQueries.getAllPasswordResetTokenInfoForUser(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordResetTokenInfo[] getAllPasswordResetTokenInfoForUser_Transaction(AppIdentifier appIdentifier,
                                                                                    TransactionConnection con,
                                                                                    String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return EmailPasswordQueries.getAllPasswordResetTokenInfoForUser_Transaction(this, sqlCon, appIdentifier,
                    userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteAllPasswordResetTokensForUser_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                                String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            EmailPasswordQueries.deleteAllPasswordResetTokensForUser_Transaction(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateUsersPassword_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String userId,
                                                String newPassword)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            EmailPasswordQueries.updateUsersPassword_Transaction(this, sqlCon, appIdentifier, userId, newPassword);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateUsersEmail_Transaction(AppIdentifier appIdentifier, TransactionConnection conn, String userId,
                                             String email)
            throws StorageQueryException, DuplicateEmailException, EmailChangeNotAllowedException,
            UnknownUserIdException {
        Connection sqlCon = (Connection) conn.getConnection();
        try {
            MigrationMode mode = Config.getConfig(this).getMigrationMode();
            // Acquire lock to get LockedUser for the new API
            LockedUser lockedUser = UserLockingQueries.lockUser(this, sqlCon, appIdentifier, userId);
            if (mode.writesToNewTables()) {
                AccountInfoQueries.updateAccountInfo_Transaction(this, sqlCon, appIdentifier, lockedUser,
                    ACCOUNT_INFO_TYPE.EMAIL, email);
            }
            EmailPasswordQueries.updateUsersEmail_Transaction(this, sqlCon, appIdentifier, userId, email);
        } catch (SQLException e) {
            if (isUniqueConstraintError(e.getMessage(),
                    Config.getConfig(this).getEmailPasswordUserToTenantTable(),
                    new String[]{"app_id", "tenant_id", "email"})) {
                throw new DuplicateEmailException();
            }
            throw new StorageQueryException(e);
        } catch (DuplicatePhoneNumberException | DuplicateThirdPartyUserException | PhoneNumberChangeNotAllowedException e) {
            throw new IllegalStateException("should never happen");
        } catch (UserNotFoundForLockingException e) {
            throw new UnknownUserIdException();
        }
    }

    @Override
    public void deleteEmailPasswordUser_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                    String userId, boolean deleteUserIdMappingToo)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            EmailPasswordQueries.deleteUser_Transaction(sqlCon, this, appIdentifier, userId, deleteUserIdMappingToo);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void signUpMultipleViaBulkImport_Transaction(TransactionConnection connection,
                                                        List<EmailPasswordImportUser> users)
            throws StorageQueryException, StorageTransactionLogicException {
        throw new UnsupportedOperationException("'signUpMultipleViaBulkImport_Transaction' is not supported for in-memory db");
    }

    @Override
    public void deleteExpiredEmailVerificationTokens() throws StorageQueryException {
        try {
            EmailVerificationQueries.deleteExpiredEmailVerificationTokens(this);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public EmailVerificationTokenInfo[] getAllEmailVerificationTokenInfoForUser_Transaction(
            TenantIdentifier tenantIdentifier,
            TransactionConnection con,
            String userId, String email)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return EmailVerificationQueries.getAllEmailVerificationTokenInfoForUser_Transaction(this, sqlCon,
                    tenantIdentifier, userId, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteAllEmailVerificationTokensForUser_Transaction(TenantIdentifier tenantIdentifier,
                                                                    TransactionConnection con, String userId,
                                                                    String email) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            EmailVerificationQueries.deleteAllEmailVerificationTokensForUser_Transaction(this, sqlCon, tenantIdentifier,
                    userId, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateIsEmailVerified_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String userId,
                                                  String email,
                                                  boolean isEmailVerified)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            EmailVerificationQueries.updateUsersIsEmailVerified_Transaction(this, sqlCon, appIdentifier, userId,
                    email, isEmailVerified);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }

            boolean isPSQLPrimKeyError = e instanceof SQLiteException && isPrimaryKeyError(
                    e.getMessage(),
                    Config.getConfig(this).getEmailVerificationTable(),
                    new String[]{"app_id", "user_id", "email"});

            if (!isEmailVerified || !isPSQLPrimKeyError) {
                throw new StorageQueryException(e);
            }
            // we do not throw an error since the email is already verified
        }
    }

    @Override
    public void updateMultipleIsEmailVerified_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                          Map<String, String> emailToUserId,
                                                          boolean isEmailVerified)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            EmailVerificationQueries.updateMultipleUsersIsEmailVerified_Transaction(this, sqlCon, appIdentifier,
                    emailToUserId, isEmailVerified);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }

            boolean isPSQLPrimKeyError = e instanceof SQLiteException && isPrimaryKeyError(
                    e.getMessage(),
                    Config.getConfig(this).getEmailVerificationTable(),
                    new String[]{"app_id", "user_id", "email"});

            if (!isEmailVerified || !isPSQLPrimKeyError) {
                throw new StorageQueryException(e);
            }
            // we do not throw an error since the email is already verified
        }
    }

    @Override
    public void deleteEmailVerificationUserInfo_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                            String userId) throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            EmailVerificationQueries.deleteUserInfo_Transaction(sqlCon, this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deleteEmailVerificationUserInfo(TenantIdentifier tenantIdentifier, String userId)
            throws StorageQueryException {
        try {
            return EmailVerificationQueries.deleteUserInfo(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addEmailVerificationToken(TenantIdentifier tenantIdentifier,
                                          EmailVerificationTokenInfo emailVerificationInfo)
            throws StorageQueryException, DuplicateEmailVerificationTokenException, TenantOrAppNotFoundException {
        try {
            EmailVerificationQueries.addEmailVerificationToken(this, tenantIdentifier, emailVerificationInfo.userId,
                    emailVerificationInfo.token, emailVerificationInfo.tokenExpiry, emailVerificationInfo.email);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isPrimaryKeyError(serverMessage, config.getEmailVerificationTokensTable(),
                        new String[]{"app_id", "tenant_id", "user_id", "email", "token"})) {
                    throw new DuplicateEmailVerificationTokenException();
                }

                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(e);
        }
    }

    @Override
    public EmailVerificationTokenInfo getEmailVerificationTokenInfo(TenantIdentifier tenantIdentifier, String token)
            throws StorageQueryException {
        try {
            return EmailVerificationQueries.getEmailVerificationTokenInfo(this, tenantIdentifier, token);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void revokeAllTokens(TenantIdentifier tenantIdentifier, String userId, String email) throws
            StorageQueryException {
        try {
            EmailVerificationQueries.revokeAllTokens(this, tenantIdentifier, userId, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void unverifyEmail(AppIdentifier appIdentifier, String userId, String email) throws StorageQueryException {
        try {
            EmailVerificationQueries.unverifyEmail(this, appIdentifier, userId, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public EmailVerificationTokenInfo[] getAllEmailVerificationTokenInfoForUser(TenantIdentifier
                                                                                        tenantIdentifier,
                                                                                String userId, String email)
            throws StorageQueryException {
        try {
            return EmailVerificationQueries.getAllEmailVerificationTokenInfoForUser(this, tenantIdentifier, userId,
                    email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean isEmailVerified(AppIdentifier appIdentifier, String userId, String email)
            throws StorageQueryException {
        try {
            return EmailVerificationQueries.isEmailVerified(this, appIdentifier, userId, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateIsEmailVerifiedToExternalUserId(AppIdentifier appIdentifier, String supertokensUserId,
                                                      String externalUserId) throws StorageQueryException {
        EmailVerificationQueries.updateIsEmailVerifiedToExternalUserId(this, appIdentifier, supertokensUserId,
                externalUserId);
    }

    @Override
    public void updateMultipleIsEmailVerifiedToExternalUserIds(AppIdentifier appIdentifier,
                                                               Map<String, String> supertokensUserIdToExternalUserId)
            throws StorageQueryException {
        throw new UnsupportedOperationException("'updateMultipleIsEmailVerifiedToExternalUserIds' is not supported for in-memory db");
    }

    @Override
    public void deleteExpiredPasswordResetTokens() throws StorageQueryException {
        try {
            EmailPasswordQueries.deleteExpiredPasswordResetTokens(this);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateUserEmail_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String userId,
                                            String thirdPartyId, String thirdPartyUserId,
                                            String newEmail)
            throws StorageQueryException, EmailChangeNotAllowedException, DuplicateEmailException,
            UnknownUserIdException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            MigrationMode mode = Config.getConfig(this).getMigrationMode();
            // Acquire lock to get LockedUser for the new API
            LockedUser lockedUser = UserLockingQueries.lockUser(this, sqlCon, appIdentifier, userId);
            if (mode.writesToNewTables()) {
                AccountInfoQueries.updateAccountInfo_Transaction(this, sqlCon, appIdentifier, lockedUser,
                    ACCOUNT_INFO_TYPE.EMAIL, newEmail);
            }
            int updatedRows = ThirdPartyQueries.updateUserEmail_Transaction(this, sqlCon, appIdentifier, userId,
                    thirdPartyId, thirdPartyUserId, newEmail);
            if (updatedRows != 1) {
                // userId does not hold this third party login method; nothing must be changed.
                throw new UnknownUserIdException();
            }
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        } catch (PhoneNumberChangeNotAllowedException | DuplicatePhoneNumberException | DuplicateThirdPartyUserException e) {
            throw new IllegalStateException("should never happen");
        } catch (UserNotFoundForLockingException e) {
            throw new UnknownUserIdException();
        }
    }

    @Override
    public void deleteThirdPartyUser_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId,
                                                 boolean deleteUserIdMappingToo)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            ThirdPartyQueries.deleteUser_Transaction(sqlCon, this, appIdentifier, userId, deleteUserIdMappingToo);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void importThirdPartyUsers_Transaction(TransactionConnection con,
                                                  List<ThirdPartyImportUser> usersToImport)
            throws StorageQueryException, StorageTransactionLogicException {
        throw new UnsupportedOperationException("'importThirdPartyUsers_Transaction' is not supported for in-memory db");
    }

    @Override
    public void importPasswordlessUsers_Transaction(TransactionConnection con,
                                                    List<PasswordlessImportUser> users)
            throws StorageQueryException {
        throw new UnsupportedOperationException("'importPasswordlessUsers_Transaction' is not supported for in-memory db");
    }

    @Override
    public void updateUserEmailAndPhone_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                    String recipeUserId, String newEmail, boolean shouldUpdateEmail,
                                                    String newPhoneNumber, boolean shouldUpdatePhoneNumber)
            throws StorageQueryException, TenantOrAppNotFoundException, UnknownUserIdException, DuplicateEmailException,
            EmailChangeNotAllowedException, DuplicatePhoneNumberException, PhoneNumberChangeNotAllowedException {
        try {
            Connection sqlCon = (Connection) con.getConnection();

            MigrationMode mode = Config.getConfig(this).getMigrationMode();
            // Acquire lock once to get LockedUser for all calls
            LockedUser lockedUser = UserLockingQueries.lockUser(this, sqlCon, appIdentifier, recipeUserId);

            // Update non-nulls first
            if (newEmail != null) {
                if (mode.writesToNewTables()) {
                    AccountInfoQueries.updateAccountInfo_Transaction(this, sqlCon, appIdentifier, lockedUser, ACCOUNT_INFO_TYPE.EMAIL, newEmail);
                }
                int updated_rows = PasswordlessQueries.updateUserEmail_Transaction(this, sqlCon, appIdentifier, recipeUserId,
                        newEmail);
                if (updated_rows != 1) {
                    throw new UnknownUserIdException();
                }
            }
            if (newPhoneNumber != null) {
                if (mode.writesToNewTables()) {
                    AccountInfoQueries.updateAccountInfo_Transaction(this, sqlCon, appIdentifier, lockedUser, ACCOUNT_INFO_TYPE.PHONE_NUMBER, newPhoneNumber);
                }
                int updated_rows = PasswordlessQueries.updateUserPhoneNumber_Transaction(this, sqlCon, appIdentifier, recipeUserId,
                        newPhoneNumber);
                if (updated_rows != 1) {
                    throw new UnknownUserIdException();
                }
            }

            // now update the nulls
            if (newEmail == null && shouldUpdateEmail) {
                if (mode.writesToNewTables()) {
                    AccountInfoQueries.updateAccountInfo_Transaction(this, sqlCon, appIdentifier, lockedUser, ACCOUNT_INFO_TYPE.EMAIL, newEmail);
                }
                int updated_rows = PasswordlessQueries.updateUserEmail_Transaction(this, sqlCon, appIdentifier, recipeUserId,
                        newEmail);
                if (updated_rows != 1) {
                    throw new UnknownUserIdException();
                }
            }
            if (newPhoneNumber == null && shouldUpdatePhoneNumber) {
                if (mode.writesToNewTables()) {
                    AccountInfoQueries.updateAccountInfo_Transaction(this, sqlCon, appIdentifier, lockedUser, ACCOUNT_INFO_TYPE.PHONE_NUMBER, newPhoneNumber);
                }
                int updated_rows = PasswordlessQueries.updateUserPhoneNumber_Transaction(this, sqlCon, appIdentifier, recipeUserId,
                        newPhoneNumber);
                if (updated_rows != 1) {
                    throw new UnknownUserIdException();
                }
            }

        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                String serverMessage = e.getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isUniqueConstraintError(serverMessage,
                        config.getPasswordlessUserToTenantTable(), new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                }
                if (isUniqueConstraintError(serverMessage,
                        config.getPasswordlessUserToTenantTable(), new String[]{"app_id", "tenant_id", "phone_number"})) {
                    throw new DuplicatePhoneNumberException();
                }
            }
            throw new StorageQueryException(e);
        } catch (DuplicateThirdPartyUserException e) {
            throw new IllegalStateException("should never happen", e);
        } catch (UserNotFoundForLockingException e) {
            throw new UnknownUserIdException();
        }
    }

    @Override
    public AuthRecipeUserInfo signUp(
            TenantIdentifier tenantIdentifier, String id, String email,
            LoginMethod.ThirdParty thirdParty, long timeJoined)
            throws StorageQueryException, io.supertokens.pluginInterface.thirdparty.exception.DuplicateUserIdException,
            DuplicateThirdPartyUserException, TenantOrAppNotFoundException {
        try {
            return ThirdPartyQueries.signUp(this, tenantIdentifier, id, email, thirdParty, timeJoined);
        } catch (StorageTransactionLogicException eTemp) {
            if (eTemp.actualException instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = eTemp.actualException.getMessage();

                if (isUniqueConstraintError(serverMessage, config.getThirdPartyUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "third_party_id", "third_party_user_id"})) {
                    throw new DuplicateThirdPartyUserException();
                } else if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    throw new DuplicateThirdPartyUserException();
                } else if (isPrimaryKeyError(serverMessage, config.getThirdPartyUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getThirdPartyUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new io.supertokens.pluginInterface.thirdparty.exception.DuplicateUserIdException();

                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier.toAppIdentifier());

                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(eTemp.actualException);
        }
    }

    @Override
    public AuthRecipeUserInfo signUp_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                 String id, String email, LoginMethod.ThirdParty thirdParty,
                                                 long timeJoined)
            throws StorageQueryException, io.supertokens.pluginInterface.thirdparty.exception.DuplicateUserIdException,
            DuplicateThirdPartyUserException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return ThirdPartyQueries.signUp_Transaction(this, sqlCon, tenantIdentifier, id, email, thirdParty,
                    timeJoined);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isUniqueConstraintError(serverMessage, config.getThirdPartyUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "third_party_id", "third_party_user_id"})) {
                    throw new DuplicateThirdPartyUserException();
                } else if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    throw new DuplicateThirdPartyUserException();
                } else if (isPrimaryKeyError(serverMessage, config.getThirdPartyUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getThirdPartyUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new io.supertokens.pluginInterface.thirdparty.exception.DuplicateUserIdException();

                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier.toAppIdentifier());

                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(e);
        }
    }

    @Override
    public long getUsersCount(TenantIdentifier tenantIdentifier, RECIPE_ID[] includeRecipeIds)
            throws StorageQueryException {
        try {
            return GeneralQueries.getUsersCount(this, tenantIdentifier, includeRecipeIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public long getUsersCount(AppIdentifier appIdentifier, RECIPE_ID[] includeRecipeIds)
            throws StorageQueryException {
        try {
            return GeneralQueries.getUsersCount(this, appIdentifier, includeRecipeIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public long countTenantUsersJoinedSince(TenantIdentifier tenantIdentifier, long sinceMs)
            throws StorageQueryException {
        try {
            return GeneralQueries.countTenantUsersJoinedSince(this, tenantIdentifier, sinceMs);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public long computeTenantUserCountAnchor(TenantIdentifier tenantIdentifier, long sinceMs)
            throws StorageQueryException {
        try {
            return GeneralQueries.computeTenantUserCountAnchor(this, tenantIdentifier, sinceMs);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo[] getUsers(TenantIdentifier tenantIdentifier, @NotNull Integer limit,
                                         @NotNull String timeJoinedOrder,
                                         @Nullable RECIPE_ID[] includeRecipeIds, @Nullable String userId,
                                         @Nullable Long timeJoined, @Nullable DashboardSearchTags dashboardSearchTags)
            throws StorageQueryException {
        try {
            return GeneralQueries.getUsers(this, tenantIdentifier, limit, timeJoinedOrder, includeRecipeIds, userId,
                    timeJoined, dashboardSearchTags);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean doesUserIdExist(AppIdentifier appIdentifier, String userId) throws StorageQueryException {
        try {
            return GeneralQueries.doesUserIdExist(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean doesUserIdExist_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return GeneralQueries.doesUserIdExist_Transaction(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public CanBecomePrimaryResult checkIfLoginMethodCanBecomePrimary(AppIdentifier appIdentifier,
                                                                     String recipeUserId) throws
            StorageQueryException, UnknownUserIdException {
        return AccountInfoQueries.checkIfLoginMethodCanBecomePrimary(this, appIdentifier, recipeUserId);
    }

    @Override
    public CanLinkAccountsResult checkIfLoginMethodsCanBeLinked(AppIdentifier appIdentifier,
                                                                            String primaryUserId, String recipeUserId)
            throws StorageQueryException, UnknownUserIdException {
        return AccountInfoQueries.checkIfLoginMethodsCanBeLinked(this, appIdentifier, primaryUserId, recipeUserId);
    }

    @Override
    public void addTenantIdToPrimaryUser_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                     LockedUser primaryUser)
            throws AnotherPrimaryUserWithThirdPartyInfoAlreadyExistsException, StorageQueryException,
            AnotherPrimaryUserWithEmailAlreadyExistsException, AnotherPrimaryUserWithPhoneNumberAlreadyExistsException {
        MigrationMode mode = Config.getConfig(this).getMigrationMode();
        if (mode.writesToNewTables()) {
            AccountInfoQueries.addTenantIdToPrimaryUser_Transaction(this, con, tenantIdentifier, primaryUser);
        }
    }

    @Override
    public void deleteAccountInfoReservations_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                          String userId) throws StorageQueryException {
        MigrationMode mode = Config.getConfig(this).getMigrationMode();
        if (mode.writesToNewTables()) {
            AccountInfoQueries.removeAccountInfoReservationsForDeletingUser_Transaction(this, con, appIdentifier, userId);
        }
    }

    @Override
    public void reservePrimaryUserAccountInfos_Transaction(TransactionConnection con, List<PrimaryUser> primaryUsers)
            throws StorageQueryException {
        throw new UnsupportedOperationException("'reservePrimaryUserAccountInfos_Transaction' is not supported for in-memory db");
    }

    @Override
    public void updateLastActive(AppIdentifier appIdentifier, String userId) throws StorageQueryException {
        try {
            ActiveUsersQueries.updateUserLastActive(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @TestOnly
    public void updateLastActive(AppIdentifier appIdentifier, String userId, long timestamp)
            throws StorageQueryException {
        try {
            ActiveUsersQueries.updateUserLastActive(this, appIdentifier, userId, timestamp);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public Map<Integer, Integer> countUsersActiveSinceGroupedByDay(AppIdentifier appIdentifier, long sinceTime,
                                                                   long now) throws StorageQueryException {
        // in-memory storage is dev/test only: derive buckets from the existing cumulative counts
        Map<Integer, Integer> buckets = new HashMap<>();
        int previous = 0;
        for (int day = 0; ; day++) {
            long threshold = now - ((long) (day + 1)) * 24 * 60 * 60 * 1000L;
            if (threshold < sinceTime) {
                break;
            }
            int cumulative = countUsersActiveSince(appIdentifier, threshold);
            if (cumulative - previous > 0) {
                buckets.put(day, cumulative - previous);
            }
            previous = cumulative;
        }
        return buckets;
    }

    @Override
    public int countUsersActiveSince(AppIdentifier appIdentifier, long time) throws StorageQueryException {
        try {
            return ActiveUsersQueries.countUsersActiveSince(this, appIdentifier, time);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteUserActive_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            ActiveUsersQueries.deleteUserActive_Transaction(sqlCon, this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean rollupLastActiveFromActivityLog_Transaction(TransactionConnection con, long windowStartMillis)
            throws StorageQueryException {
        return rollupLastActiveFromActivityLog_Transaction(con, windowStartMillis, Long.MAX_VALUE);
    }

    @Override
    public boolean rollupLastActiveFromActivityLog_Transaction(TransactionConnection con, long windowStartMillis,
                                                               long windowEndMillis)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return ActiveUsersQueries.rollupLastActiveFromActivityLog_Transaction(this, sqlCon, windowStartMillis,
                    windowEndMillis);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean doesUserIdExist(TenantIdentifier tenantIdentifier, String userId)
            throws StorageQueryException {
        try {
            return GeneralQueries.doesUserIdExist(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public List<String> findExistingUserIds(AppIdentifier appIdentifier, List<String> userIds)
            throws StorageQueryException {
        throw new UnsupportedOperationException("'findExistingUserIds' is not supported for in-memory db");
    }

    @Override
    public AuthRecipeUserInfo getPrimaryUserById(AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            return GeneralQueries.getPrimaryUserInfoForUserId(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String getPrimaryUserIdStrForUserId(AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            return GeneralQueries.getPrimaryUserIdStrForUserId(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo[] listPrimaryUsersByEmail(TenantIdentifier tenantIdentifier, String email)
            throws StorageQueryException {
        try {
            return GeneralQueries.listPrimaryUsersByEmail(this, tenantIdentifier, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo[] listPrimaryUsersByPhoneNumber(TenantIdentifier tenantIdentifier, String phoneNumber)
            throws StorageQueryException {
        try {
            return GeneralQueries.listPrimaryUsersByPhoneNumber(this, tenantIdentifier, phoneNumber);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo getPrimaryUserByWebauthNCredentialId(TenantIdentifier tenantIdentifier,
                                                                   String webauthNCredentialId)
            throws StorageQueryException {
        try {
            return GeneralQueries.getPrimaryUserByWebauthNCredentialId(this, tenantIdentifier, webauthNCredentialId);
        } catch (SQLException | StorageTransactionLogicException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo getPrimaryUserByThirdPartyInfo(TenantIdentifier tenantIdentifier, String thirdPartyId,
                                                             String thirdPartyUserId) throws StorageQueryException {
        try {
            return GeneralQueries.getPrimaryUserByThirdPartyInfo(this, tenantIdentifier, thirdPartyId,
                    thirdPartyUserId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public List<JWTSigningKeyInfo> getJWTSigningKeys_Transaction(AppIdentifier
                                                                         appIdentifier, TransactionConnection con)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return JWTSigningQueries.getJWTSigningKeys_Transaction(this, sqlCon, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void setJWTSigningKey_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                             JWTSigningKeyInfo info)
            throws StorageQueryException, DuplicateKeyIdException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            JWTSigningQueries.setJWTSigningKeyInfo_Transaction(this, sqlCon, appIdentifier, info);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isPrimaryKeyError(serverMessage, config.getJWTSigningKeysTable(),
                        new String[]{"app_id", "key_id"})) {
                    throw new DuplicateKeyIdException();
                }

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }

            throw new StorageQueryException(e);
        }
    }

    private boolean isUniqueConstraintError(String serverMessage, String tableName, String[] columnNames) {
        // SQLite database throws same error message for UNIQUE constraint and PRIMARY KEY constraint
        return isPrimaryKeyError(serverMessage, tableName, columnNames);
    }

    private boolean isForeignKeyConstraintError(String serverMessage, String tableName, String[] columnNames,
                                                Object[] values) {
        if (!serverMessage.contains("FOREIGN KEY constraint failed")) {
            return false;
        }

        try {
            return QueryExecutorTemplate.execute(this, foreignKeyProbeQuery(tableName, columnNames),
                    foreignKeyProbeSetter(values), result -> !result.next());
        } catch (SQLException | StorageQueryException queryException) {
            throw new RuntimeException(queryException);
        }
    }

    // Connection-taking variant of the above: runs the verification SELECT on the transaction connection
    // already held by the caller instead of borrowing a second one from the in-memory pool. Called from the
    // FK-conflict catch blocks of _Transaction write methods so that classification does not trip the nested
    // same-pool acquisition guard (see ConnectionPool). Classification is identical to the no-connection
    // form — the probe just reads through the caller's own connection.
    private boolean isForeignKeyConstraintError(Connection con, String serverMessage, String tableName,
                                                String[] columnNames, Object[] values) {
        if (!serverMessage.contains("FOREIGN KEY constraint failed")) {
            return false;
        }

        try {
            return QueryExecutorTemplate.execute(con, foreignKeyProbeQuery(tableName, columnNames),
                    foreignKeyProbeSetter(values), result -> !result.next());
        } catch (SQLException | StorageQueryException queryException) {
            throw new RuntimeException(queryException);
        }
    }

    private static String foreignKeyProbeQuery(String tableName, String[] columnNames) {
        StringBuilder query = new StringBuilder();
        query.append("SELECT 1 FROM ").append(tableName).append(" WHERE ");
        for (int i = 0; i < columnNames.length; i++) {
            if (i > 0) {
                query.append(" AND ");
            }
            query.append(columnNames[i] + " = ?");
        }
        return query.toString();
    }

    private static PreparedStatementValueSetter foreignKeyProbeSetter(Object[] values) {
        return pst -> {
            for (int i = 0; i < values.length; i++) {
                if (values[i] instanceof String) {
                    pst.setString(i + 1, (String) values[i]);
                }
            }
        };
    }

    private boolean isPrimaryKeyError(String serverMessage, String tableName, String[] columnNames) {
        if (!serverMessage.contains("UNIQUE constraint failed")) {
            return false;
        }

        String[] columnNamesInError = serverMessage.split(": ")[1].split(", ");
        if (columnNamesInError.length != columnNames.length) {
            return false;
        }

        for (String columnName : columnNames) {
            if (!serverMessage.contains(tableName + "." + columnName)) {
                return false;
            }
        }

        return true;
    }

    @Override
    public PasswordlessDevice getDevice_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection
            con,
                                                    String deviceIdHash)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return PasswordlessQueries.getDevice_Transaction(this, sqlCon, tenantIdentifier, deviceIdHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void incrementDeviceFailedAttemptCount_Transaction(TenantIdentifier tenantIdentifier,
                                                              TransactionConnection con, String deviceIdHash)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            PasswordlessQueries.incrementDeviceFailedAttemptCount_Transaction(this, sqlCon, tenantIdentifier,
                    deviceIdHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }

    }

    @Override
    public PasswordlessCode[] getCodesOfDevice_Transaction(TenantIdentifier
                                                                   tenantIdentifier, TransactionConnection con,
                                                           String deviceIdHash)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return PasswordlessQueries.getCodesOfDevice_Transaction(this, sqlCon, tenantIdentifier, deviceIdHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteDevice_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                         String deviceIdHash) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            PasswordlessQueries.deleteDevice_Transaction(this, sqlCon, tenantIdentifier, deviceIdHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }

    }

    @Override
    public void deleteDevicesByPhoneNumber_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection
            con,
                                                       @Nonnull String phoneNumber)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            PasswordlessQueries.deleteDevicesByPhoneNumber_Transaction(this, sqlCon, tenantIdentifier, phoneNumber);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteDevicesByEmail_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                 @Nonnull String email)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            PasswordlessQueries.deleteDevicesByEmail_Transaction(this, sqlCon, tenantIdentifier, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteDevicesByPhoneNumber_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                       String phoneNumber, String userId) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            PasswordlessQueries.deleteDevicesByPhoneNumber_Transaction(this, sqlCon, appIdentifier, phoneNumber,
                    userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteDevicesByEmail_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String
            email,
                                                 String userId) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            PasswordlessQueries.deleteDevicesByEmail_Transaction(this, sqlCon, appIdentifier, email, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessCode getCodeByLinkCodeHash_Transaction(TenantIdentifier tenantIdentifier,
                                                              TransactionConnection con, String linkCodeHash)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return PasswordlessQueries.getCodeByLinkCodeHash_Transaction(this, sqlCon, tenantIdentifier,
                    linkCodeHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteCode_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                       String deviceIdHash) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            PasswordlessQueries.deleteCode_Transaction(this, sqlCon, tenantIdentifier, deviceIdHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deletePasswordlessUser_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                   String userId, boolean deleteUserIdMappingToo)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            PasswordlessQueries.deleteUser_Transaction(sqlCon, this, appIdentifier, userId, deleteUserIdMappingToo);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createDeviceWithCode(TenantIdentifier tenantIdentifier, @Nullable String email,
                                     @Nullable String phoneNumber, @NotNull String linkCodeSalt,
                                     PasswordlessCode code)
            throws StorageQueryException, DuplicateDeviceIdHashException,
            DuplicateCodeIdException, DuplicateLinkCodeHashException, TenantOrAppNotFoundException {
        if (email == null && phoneNumber == null) {
            throw new IllegalArgumentException("Both email and phoneNumber can't be null");
        }
        try {
            PasswordlessQueries.createDeviceWithCode(this, tenantIdentifier, email, phoneNumber, linkCodeSalt,
                    code);
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof SQLiteException) {
                String serverMessage = e.actualException.getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isPrimaryKeyError(serverMessage, config.getPasswordlessDevicesTable(),
                        new String[]{"app_id", "tenant_id", "device_id_hash"})) {
                    throw new DuplicateDeviceIdHashException();
                }
                if (isPrimaryKeyError(serverMessage, config.getPasswordlessCodesTable(),
                        new String[]{"app_id", "tenant_id", "code_id"})) {
                    throw new DuplicateCodeIdException();
                }
                if (isUniqueConstraintError(serverMessage, config.getPasswordlessCodesTable(),
                        new String[]{"app_id", "tenant_id", "link_code_hash"})) {
                    throw new DuplicateLinkCodeHashException();
                }
                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(e.actualException);
        }
    }

    @Override
    public void createCode(TenantIdentifier tenantIdentifier, PasswordlessCode code)
            throws StorageQueryException, UnknownDeviceIdHash,
            DuplicateCodeIdException, DuplicateLinkCodeHashException {

        try {
            PasswordlessQueries.createCode(this, tenantIdentifier, code);
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof SQLiteException) {
                String serverMessage = e.actualException.getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getPasswordlessDevicesTable(),
                        new String[]{"app_id", "tenant_id", "device_id_hash"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId(), code.deviceIdHash})) {
                    throw new UnknownDeviceIdHash();
                }
                if (isPrimaryKeyError(serverMessage,
                        config.getPasswordlessCodesTable(), new String[]{"app_id", "tenant_id", "code_id"})) {
                    throw new DuplicateCodeIdException();
                }
                if (isUniqueConstraintError(serverMessage,
                        config.getPasswordlessCodesTable(), new String[]{"app_id", "tenant_id", "link_code_hash"})) {
                    throw new DuplicateLinkCodeHashException();
                }
            }

            throw new StorageQueryException(e.actualException);
        }
    }

    @Override
    public AuthRecipeUserInfo createUser(TenantIdentifier tenantIdentifier,
                                         String id,
                                         @javax.annotation.Nullable String email,
                                         @javax.annotation.Nullable
                                         String phoneNumber, long timeJoined)
            throws StorageQueryException,
            DuplicateEmailException, DuplicatePhoneNumberException, DuplicateUserIdException,
            TenantOrAppNotFoundException {
        try {
            return PasswordlessQueries.createUser(this, tenantIdentifier, id, email, phoneNumber, timeJoined);
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.actualException.getMessage();

                if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    // For passwordless, recipe_user_tenants primary key error means duplicate email or phone number
                    // Determine which one based on what was provided
                    if (email != null) {
                        throw new DuplicateEmailException();
                    } else {
                        throw new DuplicatePhoneNumberException();
                    }
                }

                if (isPrimaryKeyError(serverMessage, config.getPasswordlessUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getPasswordlessUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new DuplicateUserIdException();
                }

                if (isUniqueConstraintError(serverMessage,
                        config.getPasswordlessUserToTenantTable(), new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                }

                if (isUniqueConstraintError(serverMessage,
                        config.getPasswordlessUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "phone_number"})) {
                    throw new DuplicatePhoneNumberException();
                }

                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier.toAppIdentifier());
                }

                if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(e.actualException);
        }
    }

    @Override
    public AuthRecipeUserInfo createUser_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                     String id,
                                                     @javax.annotation.Nullable String email,
                                                     @javax.annotation.Nullable String phoneNumber, long timeJoined)
            throws StorageQueryException, DuplicateEmailException, DuplicatePhoneNumberException,
            DuplicateUserIdException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return PasswordlessQueries.createUser_Transaction(this, sqlCon, tenantIdentifier, id, email, phoneNumber,
                    timeJoined);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    // For passwordless, recipe_user_tenants primary key error means duplicate email or phone number
                    // Determine which one based on what was provided
                    if (email != null) {
                        throw new DuplicateEmailException();
                    } else {
                        throw new DuplicatePhoneNumberException();
                    }
                }

                if (isPrimaryKeyError(serverMessage, config.getPasswordlessUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getPasswordlessUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new DuplicateUserIdException();
                }

                if (isUniqueConstraintError(serverMessage,
                        config.getPasswordlessUserToTenantTable(), new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                }

                if (isUniqueConstraintError(serverMessage,
                        config.getPasswordlessUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "phone_number"})) {
                    throw new DuplicatePhoneNumberException();
                }

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier.toAppIdentifier());
                }

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessDevice getDevice(TenantIdentifier tenantIdentifier, String deviceIdHash)
            throws StorageQueryException {
        try {
            return PasswordlessQueries.getDevice(this, tenantIdentifier, deviceIdHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessDevice[] getDevicesByEmail(TenantIdentifier tenantIdentifier, String email)
            throws StorageQueryException {
        try {
            return PasswordlessQueries.getDevicesByEmail(this, tenantIdentifier, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessDevice[] getDevicesByPhoneNumber(TenantIdentifier tenantIdentifier, String phoneNumber)
            throws StorageQueryException {
        try {
            return PasswordlessQueries.getDevicesByPhoneNumber(this, tenantIdentifier, phoneNumber);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessCode[] getCodesOfDevice(TenantIdentifier tenantIdentifier, String deviceIdHash)
            throws StorageQueryException {
        try {
            return PasswordlessQueries.getCodesOfDevice(this, tenantIdentifier, deviceIdHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessCode[] getCodesBefore(TenantIdentifier tenantIdentifier, long time)
            throws StorageQueryException {
        try {
            return PasswordlessQueries.getCodesBefore(this, tenantIdentifier, time);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessCode getCode(TenantIdentifier tenantIdentifier, String codeId) throws
            StorageQueryException {
        try {
            return PasswordlessQueries.getCode(this, tenantIdentifier, codeId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public PasswordlessCode getCodeByLinkCodeHash(TenantIdentifier tenantIdentifier, String linkCodeHash)
            throws StorageQueryException {
        try {
            return PasswordlessQueries.getCodeByLinkCodeHash(this, tenantIdentifier, linkCodeHash);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public JsonObject getUserMetadata(AppIdentifier appIdentifier, String userId) throws StorageQueryException {
        try {
            return UserMetadataQueries.getUserMetadata(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public JsonObject getUserMetadata_Transaction(AppIdentifier appIdentifier, TransactionConnection
            con, String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserMetadataQueries.getUserMetadata_Transaction(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public Map<String, JsonObject> getMultipleUsersMetadatas_Transaction(AppIdentifier appIdentifier,
                                                                         TransactionConnection con,
                                                                         List<String> userIds)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserMetadataQueries.getMultipleUsersMetadatas_Transaction(this, sqlCon, appIdentifier, userIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }



    @Override
    public int setUserMetadata_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String userId,
                                           JsonObject metadata)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserMetadataQueries.setUserMetadata_Transaction(this, sqlCon, appIdentifier, userId,
                    metadata);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void setMultipleUsersMetadatas_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                     Map<String, JsonObject> metadataByUserId)
            throws StorageQueryException, TenantOrAppNotFoundException {
        throw new UnsupportedOperationException("'setMultipleUsersMetadatas_Transaction' is not supported for in-memory db");
    }

    @Override
    public int deleteUserMetadata_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return UserMetadataQueries.deleteUserMetadata_Transaction(sqlCon, this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int deleteUserMetadata(AppIdentifier appIdentifier, String userId) throws StorageQueryException {
        try {
            return UserMetadataQueries.deleteUserMetadata(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addRoleToUser(TenantIdentifier tenantIdentifier, String userId, String role)
            throws StorageQueryException, DuplicateUserRoleMappingException,
            TenantOrAppNotFoundException {
        try {
            UserRolesQueries.addRoleToUser(this, tenantIdentifier, userId, role);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverErrorMessage = e.getMessage();

                if (isPrimaryKeyError(serverErrorMessage, config.getUserRolesTable(),
                        new String[]{"app_id", "tenant_id", "user_id", "role"})) {
                    throw new DuplicateUserRoleMappingException();
                }
                if (isForeignKeyConstraintError(
                        serverErrorMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(e);
        }
    }

    @Override
    public String[] getRolesForUser(TenantIdentifier tenantIdentifier, String userId) throws
            StorageQueryException {
        try {
            return UserRolesQueries.getRolesForUser(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    private String[] getRolesForUser(AppIdentifier appIdentifier, String userId) throws
            StorageQueryException {
        try {
            return UserRolesQueries.getRolesForUser(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String[] getUsersForRole(TenantIdentifier tenantIdentifier, String role) throws
            StorageQueryException {
        try {
            return UserRolesQueries.getUsersForRole(this, tenantIdentifier, role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String[] getPermissionsForRole(AppIdentifier appIdentifier, String role) throws
            StorageQueryException {
        try {
            return UserRolesQueries.getPermissionsForRole(this, appIdentifier, role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String[] getRolesThatHavePermission(AppIdentifier appIdentifier, String permission)
            throws StorageQueryException {
        try {
            return UserRolesQueries.getRolesThatHavePermission(this, appIdentifier, permission);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deleteRole(AppIdentifier appIdentifier, String role) throws StorageQueryException {
        try {
            return UserRolesQueries.deleteRole(this, appIdentifier, role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deleteAllUserRoleAssociationsForRole(AppIdentifier appIdentifier, String role)
            throws StorageQueryException {
        try {
            return UserRolesQueries.deleteAllUserRoleAssociationsForRole(this, appIdentifier, role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String[] getRoles(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return UserRolesQueries.getRoles(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean doesRoleExist(AppIdentifier appIdentifier, String role) throws StorageQueryException {
        try {
            return UserRolesQueries.doesRoleExist(this, appIdentifier, role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int deleteAllRolesForUser(TenantIdentifier tenantIdentifier, String userId) throws
            StorageQueryException {
        try {
            return UserRolesQueries.deleteAllRolesForUser(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deleteRoleForUser_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                 String userId, String role)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserRolesQueries.deleteRoleForUser_Transaction(this, sqlCon, tenantIdentifier, userId,
                    role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean createNewRoleOrDoNothingIfExists_Transaction(AppIdentifier appIdentifier,
                                                                TransactionConnection con, String role)
            throws StorageQueryException, TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserRolesQueries.createNewRoleOrDoNothingIfExists_Transaction(
                    this, sqlCon, appIdentifier, role);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addPermissionToRoleOrDoNothingIfExists_Transaction(AppIdentifier appIdentifier,
                                                                   TransactionConnection con, String role,
                                                                   String permission)
            throws StorageQueryException, UnknownRoleException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            UserRolesQueries.addPermissionToRoleOrDoNothingIfExists_Transaction(this, sqlCon, appIdentifier,
                    role, permission);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverErrorMessage = e.getMessage();
                if (isForeignKeyConstraintError(sqlCon,
                        serverErrorMessage,
                        config.getRolesTable(),
                        new String[]{"app_id", "role"},
                        new Object[]{appIdentifier.getAppId(), role})) {
                    throw new UnknownRoleException();
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deletePermissionForRole_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                       String role, String permission)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserRolesQueries.deletePermissionForRole_Transaction(this, sqlCon, appIdentifier, role,
                    permission);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int deleteAllPermissionsForRole_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                       String role)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserRolesQueries.deleteAllPermissionsForRole_Transaction(this, sqlCon, appIdentifier,
                    role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean doesRoleExist_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String role)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserRolesQueries.doesRoleExist_transaction(this, sqlCon, appIdentifier, role);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public List<String> doesMultipleRoleExist_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                           List<String> roles) throws StorageQueryException {
        throw new UnsupportedOperationException("'doesMultipleRoleExist_Transaction' is not supported for in-memory db");

    }

    @Override
    public void deleteAllRolesForUser_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            UserRolesQueries.deleteAllRolesForUser_Transaction(sqlCon, this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addRolesToUsers_Transaction(TransactionConnection connection,
                                            Map<TenantIdentifier, Map<String, List<String>>> rolesToUserByTenants)
            throws StorageQueryException {
        throw new UnsupportedOperationException("'addRolesToUsers_Transaction' is not supported for in-memory db");
    }

    // Counts every call core makes into the user id mapping storage, and every userid_mapping read the storage makes
    // on its own (user hydration, session lookup, WebAuthn user queries), so tests can assert that a request with
    // disable_user_id_mapping on never reads a mapping.
    private static final AtomicLong userIdMappingCallCount = new AtomicLong();

    public static void countUserIdMappingCall() {
        userIdMappingCallCount.incrementAndGet();
    }

    // Apps with disable_user_id_mapping on, and those of them with disable_user_id_mapping_force on, as core last
    // told this storage. The queries that read userid_mapping on their own skip that read for these apps; for forced
    // apps, refresh still resolves a session created under an external id before force. One immutable value, so a
    // reader never sees one set updated without the other.
    private record UserIdMappingOptOut(Set<AppIdentifier> disabled, Set<AppIdentifier> forced) {
    }

    private volatile UserIdMappingOptOut userIdMappingOptOut = new UserIdMappingOptOut(Set.of(), Set.of());

    @Override
    public void setAppsWithUserIdMappingDisabled(Set<AppIdentifier> appIdentifiers,
                                                 Set<AppIdentifier> forcedAppIdentifiers) {
        this.userIdMappingOptOut = new UserIdMappingOptOut(Set.copyOf(appIdentifiers),
                Set.copyOf(forcedAppIdentifiers));
    }

    public boolean isUserIdMappingDisabled(AppIdentifier appIdentifier) {
        return userIdMappingOptOut.disabled().contains(appIdentifier);
    }

    // The app's opt-out as one value, read from a single snapshot, for a decision that needs both sets.
    public enum UserIdMappingReads { ALL, NONE, NONE_EXCEPT_PRE_FORCE_SESSIONS }

    public UserIdMappingReads getUserIdMappingReads(AppIdentifier appIdentifier) {
        UserIdMappingOptOut optOut = this.userIdMappingOptOut;
        if (!optOut.disabled().contains(appIdentifier)) {
            return UserIdMappingReads.ALL;
        }
        return optOut.forced().contains(appIdentifier) ? UserIdMappingReads.NONE_EXCEPT_PRE_FORCE_SESSIONS
                : UserIdMappingReads.NONE;
    }

    // Whether a query the storage runs on its own should read userid_mapping for this app. Counts the read.
    public boolean readsUserIdMappingFor(AppIdentifier appIdentifier) {
        if (isUserIdMappingDisabled(appIdentifier)) {
            return false;
        }
        countUserIdMappingCall();
        return true;
    }

    @TestOnly
    public static long getUserIdMappingCallCountForTesting() {
        return userIdMappingCallCount.get();
    }

    @TestOnly
    public static void resetUserIdMappingCallCountForTesting() {
        userIdMappingCallCount.set(0);
    }

    @Override
    public void createUserIdMapping(AppIdentifier appIdentifier, String superTokensUserId, String externalUserId,
                                    @org.jetbrains.annotations.Nullable String externalUserIdInfo)
            throws StorageQueryException, UnknownSuperTokensUserIdException, UserIdMappingAlreadyExistsException {
        countUserIdMappingCall();
        try {
            UserIdMappingQueries.createUserIdMapping(this, appIdentifier, superTokensUserId, externalUserId,
                    externalUserIdInfo);
        } catch (SQLException e) {
            throw toCreateUserIdMappingException(e, appIdentifier, superTokensUserId);
        }
    }

    // Translates a failed user id mapping insert into the exception the interface declares for it.
    private StorageQueryException toCreateUserIdMappingException(SQLException e, AppIdentifier appIdentifier,
                                                                 String superTokensUserId)
            throws UnknownSuperTokensUserIdException, UserIdMappingAlreadyExistsException {
        if (e instanceof SQLiteException) {
            SQLiteConfig config = Config.getConfig(this);
            String serverErrorMessage = e.getMessage();

            if (isForeignKeyConstraintError(
                    serverErrorMessage,
                    config.getAppIdToUserIdTable(),
                    new String[]{"app_id", "user_id"},
                    new Object[]{appIdentifier.getAppId(), superTokensUserId})) {
                throw new UnknownSuperTokensUserIdException();
            }

            if (isPrimaryKeyError(serverErrorMessage, config.getUserIdMappingTable(),
                    new String[]{"app_id", "supertokens_user_id", "external_user_id"})) {
                throw new UserIdMappingAlreadyExistsException(true, true);
            }

            if (isUniqueConstraintError(serverErrorMessage, config.getUserIdMappingTable(),
                    new String[]{"app_id", "supertokens_user_id"})) {
                throw new UserIdMappingAlreadyExistsException(true, false);
            }

            if (isUniqueConstraintError(serverErrorMessage, config.getUserIdMappingTable(),
                    new String[]{"app_id", "external_user_id"})) {
                throw new UserIdMappingAlreadyExistsException(false, true);
            }
        }
        return new StorageQueryException(e);
    }

    @Override
    public void createBulkUserIdMapping(AppIdentifier appIdentifier,
                                        Map<String, String> superTokensUserIdToExternalUserId)
            throws StorageQueryException {
        countUserIdMappingCall();
        throw new UnsupportedOperationException("'createBulkUserIdMapping' is not supported for in-memory db");
    }

    @Override
    public boolean deleteUserIdMapping(AppIdentifier appIdentifier, String userId, boolean isSuperTokensUserId)
            throws StorageQueryException {
        countUserIdMappingCall();
        try {
            if (isSuperTokensUserId) {
                return UserIdMappingQueries.deleteUserIdMappingWithSuperTokensUserId(this, appIdentifier,
                        userId);
            }

            return UserIdMappingQueries.deleteUserIdMappingWithExternalUserId(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }

    }

    @Override
    public UserIdMapping getUserIdMapping(AppIdentifier appIdentifier, String userId, boolean isSuperTokensUserId)
            throws StorageQueryException {
        countUserIdMappingCall();
        try {
            if (isSuperTokensUserId) {
                return UserIdMappingQueries.getuseraIdMappingWithSuperTokensUserId(this, appIdentifier,
                        userId);
            }

            return UserIdMappingQueries.getUserIdMappingWithExternalUserId(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public UserIdMapping[] getUserIdMapping(AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        countUserIdMappingCall();
        try {
            return UserIdMappingQueries.getUserIdMappingWithEitherSuperTokensUserIdOrExternalUserId(this,
                    appIdentifier,
                    userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean updateOrDeleteExternalUserIdInfo(AppIdentifier appIdentifier, String userId,
                                                    boolean isSuperTokensUserId,
                                                    @Nullable String externalUserIdInfo) throws StorageQueryException {
        countUserIdMappingCall();

        try {
            if (isSuperTokensUserId) {
                return UserIdMappingQueries.updateOrDeleteExternalUserIdInfoWithSuperTokensUserId(this,
                        appIdentifier, userId, externalUserIdInfo);
            }

            return UserIdMappingQueries.updateOrDeleteExternalUserIdInfoWithExternalUserId(this,
                    appIdentifier, userId, externalUserIdInfo);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean hasUserIdMappings(AppIdentifier appIdentifier) throws StorageQueryException {
        countUserIdMappingCall();
        try {
            return UserIdMappingQueries.hasUserIdMappings(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public HashMap<String, String> getUserIdMappingForSuperTokensIds(AppIdentifier appIdentifier,
                                                                     ArrayList<String> userIds)
            throws StorageQueryException {
        countUserIdMappingCall();
        try {
            return UserIdMappingQueries.getUserIdMappingWithUserIds(this, appIdentifier, userIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createTenant(TenantConfig tenantConfig)
            throws DuplicateTenantException, StorageQueryException, DuplicateThirdPartyIdException,
            DuplicateClientTypeException {
        try {
            MultitenancyQueries.createTenantConfig(this, tenantConfig);
        } catch (StorageTransactionLogicException e) {
            throw toCreateTenantException(e.actualException);
        }
    }

    @Override
    public void createTenant_Transaction(TransactionConnection con, TenantConfig tenantConfig)
            throws DuplicateTenantException, StorageQueryException, DuplicateThirdPartyIdException,
            DuplicateClientTypeException {
        try {
            MultitenancyQueries.createTenantConfig_Transaction(this, (Connection) con.getConnection(), tenantConfig);
        } catch (SQLException e) {
            throw toCreateTenantException(e);
        }
    }

    // Translates a failed tenant config insert into the exception the interface declares for it.
    private StorageQueryException toCreateTenantException(Exception e)
            throws DuplicateTenantException, DuplicateThirdPartyIdException, DuplicateClientTypeException {
        if (e instanceof SQLiteException) {
            String errorMessage = e.getMessage();
            SQLiteConfig config = Config.getConfig(this);
            if (isPrimaryKeyError(errorMessage, config.getTenantConfigsTable(),
                    new String[]{"connection_uri_domain", "app_id", "tenant_id"})) {
                throw new DuplicateTenantException();
            }
            if (isPrimaryKeyError(errorMessage, config.getTenantThirdPartyProvidersTable(),
                    new String[]{"connection_uri_domain", "app_id", "tenant_id", "third_party_id"})) {
                throw new DuplicateThirdPartyIdException();
            }
            if (isPrimaryKeyError(errorMessage, config.getTenantThirdPartyProviderClientsTable(),
                    new String[]{"connection_uri_domain", "app_id", "tenant_id", "third_party_id",
                            "client_type"})) {
                throw new DuplicateClientTypeException();
            }
        }
        return new StorageQueryException(e);
    }

    @Override
    public void addTenantIdInTargetStorage(TenantIdentifier tenantIdentifier)
            throws DuplicateTenantException, StorageQueryException {
        try {
            MultitenancyQueries.addTenantIdInTargetStorage(this, tenantIdentifier);
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof SQLiteException) {
                String errorMessage = e.actualException.getMessage();
                if (isPrimaryKeyError(errorMessage, Config.getConfig(this).getTenantsTable(),
                        new String[]{"app_id", "tenant_id"})) {
                    throw new DuplicateTenantException();
                }
            }
            throw new StorageQueryException(e.actualException);
        }
    }

    @Override
    public void overwriteTenantConfig(TenantConfig tenantConfig)
            throws TenantOrAppNotFoundException, StorageQueryException, DuplicateThirdPartyIdException,
            DuplicateClientTypeException {
        try {
            MultitenancyQueries.overwriteTenantConfig(this, tenantConfig);
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            }
            throw toOverwriteTenantConfigException(e.actualException);
        }
    }

    @Override
    public void overwriteTenantConfig_Transaction(TransactionConnection con, TenantConfig tenantConfig)
            throws TenantOrAppNotFoundException, StorageQueryException, DuplicateThirdPartyIdException,
            DuplicateClientTypeException {
        try {
            MultitenancyQueries.overwriteTenantConfig_Transaction(this, (Connection) con.getConnection(),
                    tenantConfig);
        } catch (SQLException e) {
            throw toOverwriteTenantConfigException(e);
        }
    }

    // Translates a failed tenant config write into the exception the interface declares for it.
    private StorageQueryException toOverwriteTenantConfigException(Exception e)
            throws DuplicateThirdPartyIdException, DuplicateClientTypeException {
        if (e instanceof SQLiteException) {
            SQLiteConfig config = Config.getConfig(this);
            if (isPrimaryKeyError(e.getMessage(),
                    config.getTenantThirdPartyProvidersTable(),
                    new String[]{"connection_uri_domain", "app_id", "tenant_id", "third_party_id"})) {
                throw new DuplicateThirdPartyIdException();
            }

            if (isPrimaryKeyError(e.getMessage(),
                    config.getTenantThirdPartyProviderClientsTable(),
                    new String[]{"connection_uri_domain", "app_id", "tenant_id", "third_party_id",
                            "client_type"})) {
                throw new DuplicateClientTypeException();
            }
        }
        return new StorageQueryException(e);
    }

    @Override
    public Map<TenantIdentifier, JsonObject> getTenantCoreConfigs_Transaction(
            TransactionConnection con, Collection<TenantIdentifier> tenantIdentifiers, boolean lockAgainstConfigWrites)
            throws StorageQueryException {
        try {
            return MultitenancyQueries.getTenantCoreConfigs_Transaction(this, (Connection) con.getConnection(),
                    tenantIdentifiers, lockAgainstConfigWrites);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteTenantIdInTargetStorage(TenantIdentifier tenantIdentifier) throws StorageQueryException {
        MultitenancyQueries.deleteTenantIdInTargetStorage(this, tenantIdentifier);
    }

    @Override
    public boolean deleteTenantInfoInBaseStorage_Transaction(TransactionConnection con,
                                                             TenantIdentifier tenantIdentifier)
            throws StorageQueryException {
        try {
            return MultitenancyQueries.deleteTenantConfig_Transaction(this, (Connection) con.getConnection(),
                    tenantIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deleteAppInfoInBaseStorage_Transaction(TransactionConnection con, AppIdentifier appIdentifier)
            throws StorageQueryException {
        return deleteTenantInfoInBaseStorage_Transaction(con, appIdentifier.getAsPublicTenantIdentifier());
    }

    @Override
    public boolean deleteConnectionUriDomainInfoInBaseStorage_Transaction(TransactionConnection con,
                                                                          String connectionUriDomain)
            throws StorageQueryException {
        return deleteTenantInfoInBaseStorage_Transaction(con, new TenantIdentifier(connectionUriDomain, null, null));
    }

    @Override
    public boolean deleteTenantInfoInBaseStorage(TenantIdentifier tenantIdentifier) throws StorageQueryException {
        return MultitenancyQueries.deleteTenantConfig(this, tenantIdentifier);
    }

    @Override
    public boolean deleteAppInfoInBaseStorage(AppIdentifier appIdentifier) throws StorageQueryException {
        return deleteTenantInfoInBaseStorage(appIdentifier.getAsPublicTenantIdentifier());
    }

    @Override
    public boolean deleteConnectionUriDomainInfoInBaseStorage(String connectionUriDomain) throws StorageQueryException {
        return deleteTenantInfoInBaseStorage(new TenantIdentifier(connectionUriDomain, null, null));
    }

    @Override
    public TenantConfig[] getAllTenants() throws StorageQueryException {
        return MultitenancyQueries.getAllTenants(this);
    }

    @Override
    public boolean addUserIdToTenant_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                 String userId)
            throws StorageQueryException, TenantOrAppNotFoundException, DuplicateEmailException,
            DuplicateThirdPartyUserException, DuplicatePhoneNumberException, UnknownUserIdException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            // First acquire lock on the user - throws UserNotFoundForLockingException if user doesn't exist
            LockedUser lockedUser = UserLockingQueries.lockUser(this, sqlCon, tenantIdentifier.toAppIdentifier(), userId);

            // Get recipe ID from LockedUser (fetched from app_id_to_user_id during lock acquisition)
            String recipeId = GeneralQueries.getRecipeIdForUser_Transaction(lockedUser);

            MigrationMode mode = Config.getConfig(this).getMigrationMode();

            // Track whether the user was already associated in new tables (for return-value computation).
            boolean addedInNewTables = false;
            if (mode.writesToNewTables()) {
                addedInNewTables = AccountInfoQueries.addTenantIdToRecipeUser_Transaction(this, sqlCon, tenantIdentifier, lockedUser);
            }

            // Always call recipe-specific queries so that a deleted user (ghost entry in app_id_to_user_id
            // with no recipe-table rows) throws UnknownUserIdException — mirrors PostgreSQL behaviour.
            boolean added;
            if (recipeId.equals("emailpassword")) {
                added = EmailPasswordQueries.addUserIdToTenant_Transaction(this, sqlCon, tenantIdentifier,
                        userId);
            } else if (recipeId.equals("thirdparty")) {
                added = ThirdPartyQueries.addUserIdToTenant_Transaction(this, sqlCon, tenantIdentifier, userId);
            } else if (recipeId.equals("passwordless")) {
                added = PasswordlessQueries.addUserIdToTenant_Transaction(this, sqlCon, tenantIdentifier,
                        userId);
            } else {
                throw new IllegalStateException("Should never come here!");
            }

            if (mode.writesToNewTables() && !mode.writesToOldTables()) {
                // In MIGRATED mode the new-table insert is authoritative for the return value.
                added = addedInNewTables;
            }

            sqlCon.commit();
            return added;
        } catch (SQLException throwables) {
            SQLiteConfig config = Config.getConfig(this);
            String serverErrorMessage = throwables.getMessage();

            if (isForeignKeyConstraintError(sqlCon,
                    serverErrorMessage,
                    config.getTenantsTable(),
                    new String[]{"app_id", "tenant_id"},
                    new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                throw new TenantOrAppNotFoundException(tenantIdentifier);
            }
            if (isUniqueConstraintError(serverErrorMessage, config.getEmailPasswordUserToTenantTable(),
                    new String[]{"app_id", "tenant_id", "email"})) {
                throw new DuplicateEmailException();
            }
            if (isUniqueConstraintError(serverErrorMessage, config.getThirdPartyUserToTenantTable(),
                    new String[]{"app_id", "tenant_id", "third_party_id", "third_party_user_id"})) {
                throw new DuplicateThirdPartyUserException();
            }
            if (isUniqueConstraintError(serverErrorMessage,
                    Config.getConfig(this).getPasswordlessUserToTenantTable(),
                    new String[]{"app_id", "tenant_id", "phone_number"})) {
                throw new DuplicatePhoneNumberException();
            }
            if (isUniqueConstraintError(serverErrorMessage,
                    Config.getConfig(this).getPasswordlessUserToTenantTable(),
                    new String[]{"app_id", "tenant_id", "email"})) {
                throw new DuplicateEmailException();
            }

            throw new StorageQueryException(throwables);
        } catch (UserNotFoundForLockingException e) {
            throw new UnknownUserIdException();
        }
    }

    @Override
    public boolean removeUserIdFromTenant(TenantIdentifier tenantIdentifier, String userId)
            throws StorageQueryException {
        try {
            return this.startTransaction(con -> {
                Connection sqlCon = (Connection) con.getConnection();
                try {
                    boolean removed = removeUserIdFromTenant_Transaction(sqlCon, tenantIdentifier, userId);
                    sqlCon.commit();
                    return removed;
                } catch (SQLException throwables) {
                    throw new StorageTransactionLogicException(throwables);
                }
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof SQLException) {
                throw new StorageQueryException(e.actualException);
            } else if (e.actualException instanceof StorageQueryException) {
                throw (StorageQueryException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
    }

    @Override
    public boolean removeUserIdFromTenant_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                      String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return removeUserIdFromTenant_Transaction(sqlCon, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    // Connection-taking counterpart of removeUserIdFromTenant: performs the same writes and row locking as the
    // auto-commit version on the caller's connection without committing, so the tenant disassociation and its
    // lifecycle audit event can be committed (or rolled back) together by the caller.
    private boolean removeUserIdFromTenant_Transaction(Connection sqlCon, TenantIdentifier tenantIdentifier,
                                                       String userId)
            throws SQLException, StorageQueryException {
        // First acquire lock on the user - if user doesn't exist, return false
        LockedUser lockedUser;
        try {
            lockedUser = UserLockingQueries.lockUser(this, sqlCon, tenantIdentifier.toAppIdentifier(), userId);
        } catch (UserNotFoundForLockingException e) {
            return false; // No auth user to remove
        }

        // Get recipe ID from LockedUser (fetched from app_id_to_user_id during lock acquisition)
        String recipeId = GeneralQueries.getRecipeIdForUser_Transaction(lockedUser);

        MigrationMode mode = Config.getConfig(Start.this).getMigrationMode();

        if (!mode.writesToOldTables()) {
            // MIGRATED mode: only new tables exist, use their delete result directly
            AccountInfoQueries.removeAccountInfoReservationForPrimaryUserWhileRemovingTenant_Transaction(this, sqlCon, tenantIdentifier, lockedUser);
            return AccountInfoQueries.removeAccountInfoForRecipeUserWhileRemovingTenant_Transaction(this, sqlCon, tenantIdentifier, lockedUser);
        }

        boolean removed;
        if (recipeId.equals("emailpassword")) {
            removed = EmailPasswordQueries.removeUserIdFromTenant_Transaction(this, sqlCon,
                    tenantIdentifier, userId);
        } else if (recipeId.equals("thirdparty")) {
            removed = ThirdPartyQueries.removeUserIdFromTenant_Transaction(this, sqlCon, tenantIdentifier,
                    userId);
        } else if (recipeId.equals("passwordless")) {
            removed = PasswordlessQueries.removeUserIdFromTenant_Transaction(this, sqlCon, tenantIdentifier,
                    userId);
        } else {
            throw new IllegalStateException("Should never come here!");
        }

        if (mode.writesToNewTables()) {
            AccountInfoQueries.removeAccountInfoReservationForPrimaryUserWhileRemovingTenant_Transaction(this, sqlCon, tenantIdentifier, lockedUser);
            AccountInfoQueries.removeAccountInfoForRecipeUserWhileRemovingTenant_Transaction(this, sqlCon, tenantIdentifier, lockedUser);
        }

        return removed;
    }

    @Override
    public boolean deleteDashboardUserWithUserId(AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            return DashboardQueries.deleteDashboardUserWithUserId(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createNewDashboardUserSession(AppIdentifier appIdentifier, String userId, String sessionId,
                                              long timeCreated, long expiry)
            throws StorageQueryException, UserIdNotFoundException {
        try {
            DashboardQueries.createDashboardSession(this, appIdentifier, userId, sessionId, timeCreated,
                    expiry);
        } catch (SQLException e) {
            String message = e.getMessage();
            if (isForeignKeyConstraintError(message, Config.getConfig(this).getDashboardUsersTable(),
                    new String[]{"app_id", "user_id"}, new Object[]{appIdentifier.getAppId(), userId})) {
                throw new UserIdNotFoundException();
            }

            throw new StorageQueryException(e);
        }

    }

    @Override
    public DashboardSessionInfo[] getAllSessionsForUserId(AppIdentifier appIdentifier, String userId) throws
            StorageQueryException {
        try {
            return DashboardQueries.getAllSessionsForUserId(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public DashboardSessionInfo getSessionInfoWithSessionId(AppIdentifier appIdentifier, String sessionId) throws
            StorageQueryException {
        try {
            return DashboardQueries.getSessionInfoWithSessionId(this, appIdentifier, sessionId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean revokeSessionWithSessionId(AppIdentifier appIdentifier, String sessionId)
            throws StorageQueryException {
        try {
            return DashboardQueries.deleteDashboardUserSessionWithSessionId(this, appIdentifier,
                    sessionId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateDashboardUsersEmailWithUserId_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                                String userId,
                                                                String newEmail) throws StorageQueryException,
            io.supertokens.pluginInterface.dashboard.exceptions.DuplicateEmailException, UserIdNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            if (!DashboardQueries.updateDashboardUsersEmailWithUserId_Transaction(this,
                    sqlCon, appIdentifier, userId, newEmail)) {
                throw new UserIdNotFoundException();
            }
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverErrorMessage = e.getMessage();

                if (isUniqueConstraintError(serverErrorMessage,
                        config.getDashboardUsersTable(), new String[]{"app_id", "email"})) {
                    throw new io.supertokens.pluginInterface.dashboard.exceptions.DuplicateEmailException();
                }
            }

            throw new StorageQueryException(e);
        }

    }

    @Override
    public void updateDashboardUsersPasswordWithUserId_Transaction(AppIdentifier appIdentifier,
                                                                   TransactionConnection con, String userId,
                                                                   String newPassword)
            throws StorageQueryException, UserIdNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            if (!DashboardQueries.updateDashboardUsersPasswordWithUserId_Transaction(this,
                    sqlCon, appIdentifier, userId, newPassword)) {
                throw new UserIdNotFoundException();
            }
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public DashboardUser[] getAllDashboardUsers(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return DashboardQueries.getAllDashBoardUsers(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public DashboardUser getDashboardUserByUserId(AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            return DashboardQueries.getDashboardUserByUserId(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createNewDashboardUser(AppIdentifier appIdentifier, DashboardUser userInfo)
            throws StorageQueryException, io.supertokens.pluginInterface.dashboard.exceptions.DuplicateUserIdException,
            io.supertokens.pluginInterface.dashboard.exceptions.DuplicateEmailException, TenantOrAppNotFoundException {
        try {
            DashboardQueries.createDashboardUser(this, appIdentifier, userInfo.userId, userInfo.email,
                    userInfo.passwordHash,
                    userInfo.timeJoined);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverErrorMessage = e.getMessage();

                if (isPrimaryKeyError(serverErrorMessage, config.getDashboardUsersTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new io.supertokens.pluginInterface.dashboard.exceptions.DuplicateUserIdException();
                }
                if (isUniqueConstraintError(serverErrorMessage, config.getDashboardUsersTable(),
                        new String[]{"app_id", "email"})) {
                    throw new io.supertokens.pluginInterface.dashboard.exceptions.DuplicateEmailException();
                }
                if (isForeignKeyConstraintError(
                        serverErrorMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }

            throw new StorageQueryException(e);
        }
    }

    @Override
    public DashboardUser getDashboardUserByEmail(AppIdentifier appIdentifier, String email)
            throws StorageQueryException {
        try {
            return DashboardQueries.getDashboardUserByEmail(this, appIdentifier, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void revokeExpiredSessions() throws StorageQueryException {
        try {
            DashboardQueries.deleteExpiredSessions(this);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    // TOTP recipe:
    @Override
    public void createDevice(AppIdentifier appIdentifier, TOTPDevice device)
            throws DeviceAlreadyExistsException, TenantOrAppNotFoundException, StorageQueryException {
        try {
            startTransaction(con -> {
                try {
                    createDevice_Transaction(con, appIdentifier, device);
                } catch (DeviceAlreadyExistsException | TenantOrAppNotFoundException e) {
                    throw new StorageTransactionLogicException(e);
                }
                return null;
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof DeviceAlreadyExistsException) {
                throw (DeviceAlreadyExistsException) e.actualException;
            } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            } else if (e.actualException instanceof StorageQueryException) {
                throw (StorageQueryException) e.actualException;
            }
        }
    }

    @Override
    public TOTPDevice createDevice_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                               TOTPDevice device)
            throws DeviceAlreadyExistsException, TenantOrAppNotFoundException, StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            TOTPQueries.createDevice_Transaction(this, sqlCon, appIdentifier, device);
            return device;
        } catch (SQLException e) {
            if (isPrimaryKeyError(e.getMessage(), Config.getConfig(this).getTotpUserDevicesTable(),
                    new String[]{"app_id", "user_id", "device_name"})) {
                throw new DeviceAlreadyExistsException();
            } else if (isForeignKeyConstraintError(sqlCon,
                    e.getMessage(),
                    Config.getConfig(this).getAppsTable(),
                    new String[]{"app_id"},
                    new Object[]{appIdentifier.getAppId()})) {
                throw new TenantOrAppNotFoundException(appIdentifier);
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createDevices_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                          List<TOTPDevice> devices)
            throws StorageQueryException, TenantOrAppNotFoundException {
        throw new UnsupportedOperationException("'createDevices_Transaction' is not supported for in-memory db");
    }

    @Override
    public TOTPDevice getDeviceByName_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId,
                                                  String deviceName) throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return TOTPQueries.getDeviceByName_Transaction(this, sqlCon, appIdentifier, userId, deviceName);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void markDeviceAsVerified(AppIdentifier appIdentifier, String userId, String deviceName)
            throws StorageQueryException, UnknownDeviceException {
        try {
            int matchedCount = TOTPQueries.markDeviceAsVerified(this, appIdentifier, userId, deviceName);
            if (matchedCount == 0) {
                // Note matchedCount != updatedCount
                throw new UnknownDeviceException();
            }
            return; // Device was marked as verified
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int deleteDevice_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId,
                                        String deviceName)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return TOTPQueries.deleteDevice_Transaction(this, sqlCon, appIdentifier, userId, deviceName);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void removeUser_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            TOTPQueries.removeUser_Transaction(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean removeUser(TenantIdentifier tenantIdentifier, String userId)
            throws StorageQueryException {
        try {
            return TOTPQueries.removeUser(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateDeviceName(AppIdentifier appIdentifier, String userId, String oldDeviceName, String newDeviceName)
            throws StorageQueryException, DeviceAlreadyExistsException,
            UnknownDeviceException {
        try {
            int updatedCount = TOTPQueries.updateDeviceName(this, appIdentifier, userId, oldDeviceName, newDeviceName);
            if (updatedCount == 0) {
                throw new UnknownDeviceException();
            }
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                String errMsg = e.getMessage();
                if (isPrimaryKeyError(errMsg, Config.getConfig(this).getTotpUserDevicesTable(),
                        new String[]{"app_id", "user_id", "device_name"})) {
                    throw new DeviceAlreadyExistsException();
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public TOTPDevice[] getDevices(AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        try {
            return TOTPQueries.getDevices(this, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public TOTPDevice[] getDevices_Transaction(TransactionConnection con, AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return TOTPQueries.getDevices_Transaction(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public Map<String, TOTPDevice[]> getDevicesForMultipleUsers(AppIdentifier appIdentifier, List<String> userIds)
            throws StorageQueryException {
        if (userIds == null || userIds.isEmpty()) {
            return new HashMap<>();
        }
        Map<String, TOTPDevice[]> result = new HashMap<>();
        for (String userId : userIds) {
            TOTPDevice[] devices = getDevices(appIdentifier, userId);
            if (devices != null && devices.length > 0) {
                result.put(userId, devices);
            }
        }
        return result;
    }

    @Override
    public void insertUsedCode_Transaction(TransactionConnection con, TenantIdentifier tenantIdentifier,
                                           TOTPUsedCode usedCodeObj)
            throws StorageQueryException, UnknownTotpUserIdException, UsedCodeAlreadyExistsException,
            TenantOrAppNotFoundException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            TOTPQueries.insertUsedCode_Transaction(this, sqlCon, tenantIdentifier, usedCodeObj);
        } catch (SQLException e) {
            if (isPrimaryKeyError(e.getMessage(), Config.getConfig(this).getTotpUsedCodesTable(),
                    new String[]{"app_id", "tenant_id", "user_id", "created_time_ms"})) {
                throw new UsedCodeAlreadyExistsException();

            } else if (isForeignKeyConstraintError(sqlCon,
                    e.getMessage(),
                    Config.getConfig(this).getTotpUsersTable(),
                    new String[]{"app_id", "user_id"},
                    new Object[]{tenantIdentifier.getAppId(), usedCodeObj.userId})) {
                throw new UnknownTotpUserIdException();

            } else if (isForeignKeyConstraintError(sqlCon,
                    e.getMessage(),
                    Config.getConfig(this).getTenantsTable(),
                    new String[]{"app_id", "tenant_id"},
                    new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                throw new TenantOrAppNotFoundException(tenantIdentifier);
            }

            throw new StorageQueryException(e);
        }
    }

    @Override
    public TOTPUsedCode[] getAllUsedCodesDescOrder_Transaction(TransactionConnection con,
                                                               TenantIdentifier tenantIdentifier, String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return TOTPQueries.getAllUsedCodesDescOrder_Transaction(this, sqlCon, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public TOTPUsedCode[] getAllUsedCodesDescOrder_Transaction(TransactionConnection con,
                                                               AppIdentifier appIdentifier, String userId)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return TOTPQueries.getAllUsedCodesDescOrder_Transaction(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int removeExpiredCodes(TenantIdentifier tenantIdentifier, long expiredBefore)
            throws StorageQueryException {
        try {
            return TOTPQueries.removeExpiredCodes(this, tenantIdentifier, expiredBefore);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public Set<String> getValidFieldsInConfig() {
        return SQLiteConfig.getValidFields();
    }

    @Override
    public List<ConfigFieldInfo> getPluginConfigFieldsInfo() {
        return new ArrayList<ConfigFieldInfo>();
    }

    @Override
    public void setLogLevels(Set<LOG_LEVEL> logLevels) {
        Config.setLogLevels(this, logLevels);
    }

    @TestOnly
    @Override
    public String[] getAllTablesInTheDatabase() throws StorageQueryException {
        if (!isTesting) {
            throw new UnsupportedOperationException();
        }
        try {
            return GeneralQueries.getAllTablesInTheDatabase(this);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @TestOnly
    @Override
    public String[] getAllTablesInTheDatabaseThatHasDataForAppId(String appId) throws StorageQueryException {
        if (!isTesting) {
            throw new UnsupportedOperationException();
        }
        try {
            return GeneralQueries.getAllTablesInTheDatabaseThatHasDataForAppId(this, appId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo getPrimaryUserById_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                             String userId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return GeneralQueries.getPrimaryUserInfoForUserId_Transaction(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo getPrimaryUserByWebauthNCredentialId_Transaction(TenantIdentifier tenantIdentifier,
                                                                               TransactionConnection con,
                                                                               String credentialId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return GeneralQueries.getPrimaryUserByWebauthNCredentialId_Transaction(this, sqlCon, tenantIdentifier, credentialId);
        } catch (SQLException | StorageTransactionLogicException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo[] listPrimaryUsersByThirdPartyInfo(AppIdentifier appIdentifier,
                                                                 String thirdPartyId,
                                                                 String thirdPartyUserId)
            throws StorageQueryException {
        try {
            return GeneralQueries.listPrimaryUsersByThirdPartyInfo(this, appIdentifier,
                    thirdPartyId, thirdPartyUserId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo[] listPrimaryUsersByThirdPartyInfo_Transaction(AppIdentifier appIdentifier,
                                                                             TransactionConnection con,
                                                                             String thirdPartyId,
                                                                             String thirdPartyUserId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return GeneralQueries.listPrimaryUsersByThirdPartyInfo_Transaction(this, sqlCon, appIdentifier,
                    thirdPartyId, thirdPartyUserId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo[] listPrimaryUsersByEmail_Transaction(TenantIdentifier tenantIdentifier,
                                                                    TransactionConnection con, String email)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return GeneralQueries.listPrimaryUsersByEmail_Transaction(this, sqlCon, tenantIdentifier, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo[] listPrimaryUsersByPhoneNumber_Transaction(TenantIdentifier tenantIdentifier,
                                                                          TransactionConnection con, String phoneNumber)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return GeneralQueries.listPrimaryUsersByPhoneNumber_Transaction(this, sqlCon, tenantIdentifier, phoneNumber);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean makePrimaryUser_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String userId)
            throws StorageQueryException, AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException,
            CannotBecomePrimarySinceRecipeUserIdAlreadyLinkedWithPrimaryUserIdException, UnknownUserIdException {
        try {
            Connection sqlCon = (Connection) con.getConnection();

            // Acquire lock on the user to prevent race conditions
            LockedUser lockedUser;
            try {
                lockedUser = UserLockingQueries.lockUser(this, sqlCon, appIdentifier, userId);
            } catch (UserNotFoundForLockingException e) {
                throw new UnknownUserIdException();
            }

            MigrationMode mode = Config.getConfig(this).getMigrationMode();
            // Use the LockedUser version of addPrimaryUserAccountInfo_Transaction
            boolean didBecomePrimary;
            if (mode.writesToNewTables()) {
                didBecomePrimary = AccountInfoQueries.addPrimaryUserAccountInfo_Transaction(
                        this, sqlCon, appIdentifier, lockedUser);
            } else {
                // In LEGACY mode, skip new table writes; the old path handles conflicts
                didBecomePrimary = true;
            }
            if (didBecomePrimary) {
                GeneralQueries.makePrimaryUser_Transaction(this, sqlCon, appIdentifier, userId);
            }
            return didBecomePrimary;
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean linkAccounts_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String recipeUserId,
                                         String primaryUserId)
            throws StorageQueryException, CannotLinkSinceRecipeUserIdAlreadyLinkedWithAnotherPrimaryUserIdException,
            AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException, InputUserIdIsNotAPrimaryUserException,
            UnknownUserIdException {
        try {
            Connection sqlCon = (Connection) con.getConnection();

            // Acquire locks on both users to prevent race conditions
            LockedUserPair lockedUsers;
            try {
                lockedUsers = UserLockingQueries.lockUsersForLinking(this, sqlCon, appIdentifier, recipeUserId, primaryUserId);
            } catch (UserNotFoundForLockingException e) {
                throw new UnknownUserIdException();
            }

            LockedUser recipeUser = lockedUsers.getRecipeUser();
            LockedUser primaryUser = lockedUsers.getPrimaryUser();

            if (recipeUser.isLinked() && recipeUser.getPrimaryUserId().equals(primaryUser.getPrimaryUserId())) {
                return false;
            }

            MigrationMode mode = Config.getConfig(this).getMigrationMode();
            // Use the LockedUser version of reserveAccountInfoForLinking_Transaction
            boolean didLinkAccounts;
            if (mode.writesToNewTables()) {
                didLinkAccounts = AccountInfoQueries.reserveAccountInfoForLinking_Transaction(
                        this, sqlCon, appIdentifier, recipeUser, primaryUser);
            } else {
                // In LEGACY mode, skip new table writes; the old path handles conflicts
                didLinkAccounts = true;
            }
            if (didLinkAccounts) {
                // Use the resolved primary user ID from LockedUserPair, not the raw parameter
                // (the raw parameter might be a recipe user ID of an already-linked user)
                String resolvedPrimaryUserId = primaryUser.getPrimaryUserId() != null
                        ? primaryUser.getPrimaryUserId() : primaryUserId;
                GeneralQueries.linkAccounts_Transaction(this, sqlCon, appIdentifier, recipeUserId, resolvedPrimaryUserId);
            }
            return didLinkAccounts;
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void unlinkAccounts_Transaction(AppIdentifier appIdentifier, TransactionConnection con, String primaryUserId,
                                           String recipeUserId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            MigrationMode mode = Config.getConfig(this).getMigrationMode();
            // we do not bother returning if a row was updated here or not, cause it's happening
            // in a transaction anyway.
            GeneralQueries.unlinkAccounts_Transaction(this, sqlCon, appIdentifier, primaryUserId, recipeUserId);
            if (mode.writesToNewTables()) {
                AccountInfoQueries.removeAccountInfoReservationForPrimaryUserForUnlinking_Transaction(this, sqlCon, appIdentifier, recipeUserId);
            }
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateTimeJoinedForPrimaryUsers_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                            List<String> primaryUserIds) throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            GeneralQueries.updateTimeJoinedForPrimaryUsers_Transaction(this, sqlCon, appIdentifier, primaryUserIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean checkIfUsesAccountLinking(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return GeneralQueries.checkIfUsesAccountLinking(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int countUsersThatHaveMoreThanOneLoginMethodAndActiveSince(AppIdentifier appIdentifier, long sinceTime)
            throws StorageQueryException {
        try {
            return ActiveUsersQueries.countUsersActiveSinceAndHasMoreThanOneLoginMethod(this, appIdentifier, sinceTime);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int getUsersCountWithMoreThanOneLoginMethod(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return GeneralQueries.getUsersCountWithMoreThanOneLoginMethod(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }


    @Override
    public UserIdMapping getUserIdMapping_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                      String userId, boolean isSuperTokensUserId)
            throws StorageQueryException {
        countUserIdMappingCall();
        try {
            Connection sqlCon = (Connection) con.getConnection();
            if (isSuperTokensUserId) {
                return UserIdMappingQueries.getuseraIdMappingWithSuperTokensUserId_Transaction(this, sqlCon,
                        appIdentifier,
                        userId);
            }

            return UserIdMappingQueries.getUserIdMappingWithExternalUserId_Transaction(this, sqlCon, appIdentifier,
                    userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public UserIdMapping[] getUserIdMapping_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                        String userId)
            throws StorageQueryException {
        countUserIdMappingCall();
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return UserIdMappingQueries.getUserIdMappingWithEitherSuperTokensUserIdOrExternalUserId_Transaction(this,
                    sqlCon,
                    appIdentifier,
                    userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public List<UserIdMapping> getMultipleUserIdMapping_Transaction(TransactionConnection connection,
                                                                    AppIdentifier appIdentifier, List<String> userIds,
                                                                    boolean isSupertokensIds)
            throws StorageQueryException {
        countUserIdMappingCall();
        try {
            Connection sqlCon = (Connection) connection.getConnection();
            return UserIdMappingQueries.getMultipleUserIdMapping_Transaction(this, sqlCon, appIdentifier, userIds,
                    isSupertokensIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    // The in-memory db runs one transaction at a time, so these locks have nothing to serialise.
    @Override
    public void lockAppForUserIdMappingCreation_Transaction(TransactionConnection con, AppIdentifier appIdentifier) {
    }

    @Override
    public void lockAppForDisablingUserIdMapping_Transaction(TransactionConnection con, AppIdentifier appIdentifier) {
    }

    @Override
    public boolean hasUserIdMappings_Transaction(TransactionConnection con, AppIdentifier appIdentifier)
            throws StorageQueryException {
        try {
            return UserIdMappingQueries.hasUserIdMappings_Transaction(this, (Connection) con.getConnection(),
                    appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createUserIdMapping_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                String superTokensUserId, String externalUserId,
                                                @org.jetbrains.annotations.Nullable String externalUserIdInfo)
            throws StorageQueryException, UnknownSuperTokensUserIdException, UserIdMappingAlreadyExistsException {
        countUserIdMappingCall();
        try {
            UserIdMappingQueries.createUserIdMapping_Transaction(this, (Connection) con.getConnection(),
                    appIdentifier, superTokensUserId, externalUserId, externalUserIdInfo);
        } catch (SQLException e) {
            throw toCreateUserIdMappingException(e, appIdentifier, superTokensUserId);
        }
    }

    @Override
    public void createBulkUserIdMapping_Transaction(TransactionConnection con, AppIdentifier appIdentifier,
                                                    Map<String, String> superTokensUserIdToExternalUserId) {
        countUserIdMappingCall();
        throw new UnsupportedOperationException("'createBulkUserIdMapping' is not supported for in-memory db");
    }

    @Override
    public int getUsersCountWithMoreThanOneLoginMethodOrTOTPEnabled(AppIdentifier appIdentifier)
            throws StorageQueryException {
        try {
            return GeneralQueries.getUsersCountWithMoreThanOneLoginMethodOrTOTPEnabled(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int countUsersThatHaveMoreThanOneLoginMethodOrTOTPEnabledAndActiveSince(AppIdentifier appIdentifier,
                                                                                   long sinceTime)
            throws StorageQueryException {
        try {
            return ActiveUsersQueries.countUsersThatHaveMoreThanOneLoginMethodOrTOTPEnabledAndActiveSince(this,
                    appIdentifier, sinceTime);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public OAuthClient getOAuthClientById(AppIdentifier appIdentifier, String clientId)
            throws StorageQueryException, OAuthClientNotFoundException {
        try {
            OAuthClient client =  OAuthQueries.getOAuthClientById(this, clientId, appIdentifier);
            if (client == null) {
                throw new OAuthClientNotFoundException();
            }
            return client;
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addOrUpdateOauthClient(AppIdentifier appIdentifier, String clientId, String clientSecret, boolean isClientCredentialsOnly, boolean enableRefreshTokenRotation)
            throws StorageQueryException, TenantOrAppNotFoundException {
        try {
            OAuthQueries.addOrUpdateOauthClient(this, appIdentifier, clientId, clientSecret, isClientCredentialsOnly, enableRefreshTokenRotation);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                String errorMessage = e.getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isForeignKeyConstraintError(
                        errorMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{appIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(appIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean deleteOAuthClient(AppIdentifier appIdentifier, String clientId) throws StorageQueryException {
        try {
            return OAuthQueries.deleteOAuthClient(this, clientId, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public List<OAuthClient> getOAuthClients(AppIdentifier appIdentifier, List<String> clientIds) throws StorageQueryException {
        try {
            return OAuthQueries.getOAuthClients(this, appIdentifier, clientIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean revokeOAuthTokenByGID(AppIdentifier appIdentifier, String gid) throws StorageQueryException {
        try {
            return OAuthQueries.deleteOAuthSessionByGID(this, appIdentifier, gid);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean revokeOAuthTokenByClientId(AppIdentifier appIdentifier, String clientId)
            throws StorageQueryException {
        try {
            return OAuthQueries.deleteOAuthSessionByClientId(this, appIdentifier, clientId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean revokeOAuthTokenByJTI(AppIdentifier appIdentifier, String gid, String jti)
            throws StorageQueryException {
        try {
            return OAuthQueries.deleteJTIFromOAuthSession(this, appIdentifier, gid, jti);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean revokeOAuthTokenBySessionHandle(AppIdentifier appIdentifier, String sessionHandle)
            throws StorageQueryException {
        try {
            return OAuthQueries.deleteOAuthSessionBySessionHandle(this, appIdentifier, sessionHandle);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addOAuthM2MTokenForStats(AppIdentifier appIdentifier, String clientId, long iat, long exp)
            throws StorageQueryException, OAuthClientNotFoundException {
        // The rollup stats table carries no client_id foreign key (client_id is not part of either
        // stat), so there is no longer an OAuthClientNotFoundException to translate here. The throws
        // clause is retained to keep the OAuthStorage signature unchanged.
        try {
            OAuthQueries.addOAuthM2MTokenForStats(this, appIdentifier, clientId, iat, exp);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteExpiredOAuthM2MTokens(long exp) throws StorageQueryException {
        try {
            OAuthQueries.deleteExpiredOAuthM2MTokens(this, exp);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addOAuthLogoutChallenge(AppIdentifier appIdentifier, String challenge, String clientId,
            String postLogoutRedirectionUri, String sessionHandle, String state, long timeCreated)
            throws StorageQueryException, DuplicateOAuthLogoutChallengeException, OAuthClientNotFoundException {
        try {
            OAuthQueries.addOAuthLogoutChallenge(this, appIdentifier, challenge, clientId, postLogoutRedirectionUri, sessionHandle, state, timeCreated);
        } catch (SQLException e) {
            SQLiteConfig config = Config.getConfig(this);
            String serverMessage = e.getMessage();

            if (isPrimaryKeyError(serverMessage, config.getOAuthLogoutChallengesTable(),
                    new String[]{"app_id", "challenge"})) {
                throw new DuplicateOAuthLogoutChallengeException();
            } else if (isForeignKeyConstraintError(
                serverMessage,
                config.getOAuthClientsTable(),
                new String[]{"app_id", "client_id"},
                new Object[]{appIdentifier.getAppId(), clientId})) {
                    throw new OAuthClientNotFoundException();
                }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public OAuthLogoutChallenge getOAuthLogoutChallenge(AppIdentifier appIdentifier, String challenge) throws StorageQueryException {
        try {
            return OAuthQueries.getOAuthLogoutChallenge(this, appIdentifier, challenge);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteOAuthLogoutChallenge(AppIdentifier appIdentifier, String challenge) throws StorageQueryException {
        try {
            OAuthQueries.deleteOAuthLogoutChallenge(this, appIdentifier, challenge);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteOAuthLogoutChallengesBefore(long time) throws StorageQueryException {
        try {
            OAuthQueries.deleteOAuthLogoutChallengesBefore(this, time);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createOrUpdateOAuthSession(AppIdentifier appIdentifier, String gid, String clientId,
                                           String externalRefreshToken, String internalRefreshToken,
                                           String sessionHandle, String jti, long exp)
            throws StorageQueryException, OAuthClientNotFoundException {
        try {
            OAuthQueries.createOrUpdateOAuthSession(this, appIdentifier, gid, clientId, externalRefreshToken,
                    internalRefreshToken, sessionHandle, jti, exp);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                String errorMessage = e.getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isForeignKeyConstraintError(
                        errorMessage,
                        config.getOAuthClientsTable(),
                        new String[]{"app_id", "client_id"},
                        new Object[]{appIdentifier.getAppId(), clientId})) {
                    throw new OAuthClientNotFoundException();
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String getRefreshTokenMapping(AppIdentifier appIdentifier, String externalRefreshToken)
            throws StorageQueryException {
        try {
            return OAuthQueries.getRefreshTokenMapping(this, appIdentifier, externalRefreshToken);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public String getRefreshTokenMappingForUpdate_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                              String externalRefreshToken)
            throws StorageQueryException {
        try {
            return OAuthQueries.getRefreshTokenMappingForUpdate(this, (Connection) con.getConnection(),
                    appIdentifier, externalRefreshToken);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateOAuthSessionInternal_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                       String gid, String newInternalRefreshToken,
                                                       String sessionHandle, String jti, long exp)
            throws StorageQueryException {
        try {
            OAuthQueries.updateOAuthSessionInternal(this, (Connection) con.getConnection(),
                    appIdentifier, gid, newInternalRefreshToken, sessionHandle, jti, exp);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createOrUpdateOAuthSession_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                       String gid, String clientId, String externalRefreshToken,
                                                       String internalRefreshToken, String sessionHandle, String jti,
                                                       long exp)
            throws StorageQueryException, OAuthClientNotFoundException {
        try {
            OAuthQueries.createOrUpdateOAuthSession_Transaction(this, (Connection) con.getConnection(), appIdentifier,
                    gid, clientId, externalRefreshToken, internalRefreshToken, sessionHandle, jti, exp);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                String errorMessage = e.getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isForeignKeyConstraintError(
                        (Connection) con.getConnection(),
                        errorMessage,
                        config.getOAuthClientsTable(),
                        new String[]{"app_id", "client_id"},
                        new Object[]{appIdentifier.getAppId(), clientId})) {
                    throw new OAuthClientNotFoundException();
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addOAuthM2MTokenForStats_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                     String clientId, long iat, long exp)
            throws StorageQueryException, OAuthClientNotFoundException {
        // as for addOAuthM2MTokenForStats, the stats table has no client_id foreign key to violate
        try {
            OAuthQueries.addOAuthM2MTokenForStats_Transaction(this, (Connection) con.getConnection(), appIdentifier,
                    iat, exp);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteExpiredOAuthSessions(long exp) throws StorageQueryException {
        try {
            OAuthQueries.deleteExpiredOAuthSessions(this, exp);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int countTotalNumberOfOAuthClients(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return OAuthQueries.countTotalNumberOfClients(this, appIdentifier, false);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int countTotalNumberOfClientCredentialsOnlyOAuthClients(AppIdentifier appIdentifier)
            throws StorageQueryException {
        try {
            return OAuthQueries.countTotalNumberOfClients(this, appIdentifier, true);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int countTotalNumberOfOAuthM2MTokensCreatedSince(AppIdentifier appIdentifier, long since)
            throws StorageQueryException {
        try {
            return OAuthQueries.countTotalNumberOfOAuthM2MTokensCreatedSince(this, appIdentifier, since);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int countTotalNumberOfOAuthM2MTokensAlive(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return OAuthQueries.countTotalNumberOfOAuthM2MTokensAlive(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean isOAuthTokenRevokedByGID(AppIdentifier appIdentifier, String gid) throws StorageQueryException {
        try {
            return !OAuthQueries.isOAuthSessionExistsByGID(this, appIdentifier, gid);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public OAuthClient getOAuthClientById_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                      String clientId)
            throws StorageQueryException, OAuthClientNotFoundException {
        try {
            OAuthClient client = OAuthQueries.getOAuthClientById(this, (Connection) con.getConnection(), clientId,
                    appIdentifier);
            if (client == null) {
                throw new OAuthClientNotFoundException();
            }
            return client;
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean isOAuthTokenRevokedByGID_Transaction(AppIdentifier appIdentifier, TransactionConnection con,
                                                        String gid) throws StorageQueryException {
        try {
            return !OAuthQueries.isOAuthSessionExistsByGID(this, (Connection) con.getConnection(), appIdentifier, gid);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean isOAuthTokenRevokedByJTI(AppIdentifier appIdentifier, String gid, String jti)
            throws StorageQueryException {
        try {
            return !OAuthQueries.isOAuthSessionExistsByJTI(this, appIdentifier, gid, jti);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public WebAuthNStoredCredential saveCredentials(TenantIdentifier tenantIdentifier, WebAuthNStoredCredential credential)
            throws StorageQueryException, DuplicateCredentialException,
            UnknownUserIdException, TenantOrAppNotFoundException {
        try {
             return WebAuthNQueries.saveCredential(this, tenantIdentifier, credential);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isPrimaryKeyError(serverMessage, config.getWebAuthNCredentialsTable(),
                        new String[]{"app_id", "rp_id", "id"})) {
                    throw new io.supertokens.pluginInterface.webauthn.exceptions.DuplicateCredentialException();
                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getWebAuthNUsersTable(),
                        new String[]{"user_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new UnknownUserIdException();
                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public WebAuthNOptions saveGeneratedOptions(TenantIdentifier tenantIdentifier, WebAuthNOptions optionsToSave)
            throws StorageQueryException, DuplicateOptionsIdException, TenantOrAppNotFoundException {
        try {
            return WebAuthNQueries.saveOptions(this, tenantIdentifier, optionsToSave);
        } catch (SQLException e) {
            if (e instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = e.getMessage();

                if (isPrimaryKeyError(serverMessage, config.getWebAuthNGeneratedOptionsTable(),
                        new String[]{"app_id", "tenant_id", "id"})) {
                    throw new DuplicateOptionsIdException();
                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                } else if (isForeignKeyConstraintError(
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public WebAuthNOptions loadOptionsById(TenantIdentifier tenantIdentifier, String optionsId)
            throws StorageQueryException {
        try {
            return WebAuthNQueries.loadOptionsById(this, tenantIdentifier, optionsId);
        } catch (SQLException e){
            throw new StorageQueryException(e);
        }
    }

    @Override
    public WebAuthNStoredCredential loadCredentialByIdForUser(TenantIdentifier tenantIdentifier, String credentialId, String recipeUserId)
            throws StorageQueryException {
        try {
            return WebAuthNQueries.loadCredentialByIdForUser(this, tenantIdentifier, credentialId, recipeUserId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public WebAuthNOptions loadOptionsById_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                       String optionsId) throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return WebAuthNQueries.loadOptionsById_Transaction(this, sqlCon, tenantIdentifier, optionsId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public WebAuthNStoredCredential loadCredentialById_Transaction(TenantIdentifier tenantIdentifier,
                                                                  TransactionConnection con, String rpId, String credentialId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return WebAuthNQueries.loadCredentialById_Transaction(this, sqlCon, tenantIdentifier, rpId, credentialId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public WebAuthNStoredCredential loadCredentialByIdInApp_Transaction(TenantIdentifier tenantIdentifier,
                                                                        TransactionConnection con, String credentialId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return WebAuthNQueries.loadCredentialByIdInApp_Transaction(this, sqlCon, tenantIdentifier, credentialId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo signUpWithCredentialsRegister_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                 String userId, String email, String relyingPartyId, WebAuthNStoredCredential credential)
            throws StorageQueryException, io.supertokens.pluginInterface.webauthn.exceptions.DuplicateUserIdException, TenantOrAppNotFoundException,
            DuplicateEmailException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return WebAuthNQueries.signUpWithCredentialRegister_Transaction(this, sqlCon, tenantIdentifier, userId, email, relyingPartyId, credential);
        } catch (StorageTransactionLogicException stle) {
            if (stle.actualException instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = stle.actualException.getMessage();

                if (isUniqueConstraintError(serverMessage, config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                } else if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    throw new DuplicateEmailException();
                } else if (isPrimaryKeyError(serverMessage, config.getWebAuthNUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new io.supertokens.pluginInterface.webauthn.exceptions.DuplicateUserIdException();
                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(stle.actualException);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo signUp_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                                                        String userId, String email, String relyingPartyId)
            throws StorageQueryException, TenantOrAppNotFoundException, DuplicateEmailException,
            io.supertokens.pluginInterface.webauthn.exceptions.DuplicateUserIdException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return WebAuthNQueries.signUp_Transaction(this, sqlCon, tenantIdentifier, userId, email, relyingPartyId);
        } catch (StorageTransactionLogicException stle) {
            if (stle.actualException instanceof SQLiteException) {
                SQLiteConfig config = Config.getConfig(this);
                String serverMessage = stle.actualException.getMessage();

                if (isUniqueConstraintError(serverMessage, config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                } else if (isPrimaryKeyError(serverMessage, config.getRecipeUserTenantsTable(),
                        new String[]{"app_id", "tenant_id", "recipe_id", "account_info_type", "third_party_id", "third_party_user_id", "account_info_value"})) {
                    throw new DuplicateEmailException();
                } else if (isPrimaryKeyError(serverMessage, config.getWebAuthNUsersTable(),
                        new String[]{"app_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getUsersTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"})
                        || isPrimaryKeyError(serverMessage, config.getAppIdToUserIdTable(),
                        new String[]{"app_id", "user_id"})) {
                    throw new io.supertokens.pluginInterface.webauthn.exceptions.DuplicateUserIdException();
                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getAppsTable(),
                        new String[]{"app_id"},
                        new Object[]{tenantIdentifier.getAppId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                } else if (isForeignKeyConstraintError(sqlCon,
                        serverMessage,
                        config.getTenantsTable(),
                        new String[]{"app_id", "tenant_id"},
                        new Object[]{tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()})) {
                    throw new TenantOrAppNotFoundException(tenantIdentifier);
                }
            }

            throw new StorageQueryException(stle.actualException);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AuthRecipeUserInfo getUserInfoByCredentialId_Transaction(TenantIdentifier tenantIdentifier,
                                                                    TransactionConnection con, String credentialId)
            throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            return WebAuthNQueries.getUserInfoByCredentialId_Transaction(this, sqlCon, tenantIdentifier, credentialId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateCounter_Transaction(TenantIdentifier tenantIdentifier,
                                                              TransactionConnection con, String rpId, String credentialId,
                                                              long counter) throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            WebAuthNQueries.updateCounter_Transaction(this, sqlCon, tenantIdentifier, rpId, credentialId, counter);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void removeOptions_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con,
                                          String optionsId) throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            WebAuthNQueries.removeOptions_Transaction(this, sqlCon, tenantIdentifier, optionsId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void addRecoverAccountToken(TenantIdentifier tenantIdentifier, AccountRecoveryTokenInfo accountRecoveryTokenInfo)
            throws DuplicateRecoverAccountTokenException, StorageQueryException {
        try {
            WebAuthNQueries.addRecoverAccountToken(this, tenantIdentifier, accountRecoveryTokenInfo);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void removeCredential(TenantIdentifier tenantIdentifier, String userId, String credentialId)
            throws StorageQueryException, WebauthNCredentialNotExistsException {
        try {
            int rowsUpdated = WebAuthNQueries.removeCredential(this, tenantIdentifier, userId, credentialId);
            if(rowsUpdated < 1) {
                throw new WebauthNCredentialNotExistsException();
            }
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void removeOptions(TenantIdentifier tenantIdentifier, String optionsId)
            throws StorageQueryException, WebauthNOptionsNotExistsException {
        try {
            int rowsUpdated = WebAuthNQueries.removeOptions(this, tenantIdentifier, optionsId);
            if(rowsUpdated < 1) {
                throw new WebauthNOptionsNotExistsException();
            }
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public List<WebAuthNStoredCredential> listCredentialsForUser(TenantIdentifier tenantIdentifier, String userId)
            throws StorageQueryException {
        try {
            return WebAuthNQueries.listCredentials(this, tenantIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateUserEmail(TenantIdentifier tenantIdentifier, String userId, String newEmail)
            throws StorageQueryException, UnknownUserIdException,
            DuplicateEmailException {
        try {
            WebAuthNQueries.updateUserEmail(this, tenantIdentifier, userId, newEmail);
        } catch (StorageQueryException e) {
            if (e.getCause() instanceof SQLiteException){
                String errorMessage = e.getCause().getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isUniqueConstraintError(errorMessage, config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                } else if (isForeignKeyConstraintError(
                        errorMessage,
                        config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"},
                        new Object[]{tenantIdentifier.getAppId(), userId})) {
                    throw new UnknownUserIdException();
                }
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void updateUserEmail_Transaction(TenantIdentifier tenantIdentifier, TransactionConnection con, String userId,
                                            String newEmail)
            throws StorageQueryException, UnknownUserIdException,
            DuplicateEmailException, EmailChangeNotAllowedException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            MigrationMode mode = Config.getConfig(this).getMigrationMode();
            // Acquire lock to get LockedUser for the new API
            LockedUser lockedUser = UserLockingQueries.lockUser(this, sqlCon, tenantIdentifier.toAppIdentifier(), userId);
            if (mode.writesToNewTables()) {
                AccountInfoQueries.updateAccountInfo_Transaction(this, sqlCon, tenantIdentifier.toAppIdentifier(), lockedUser, ACCOUNT_INFO_TYPE.EMAIL, newEmail);
            }
            WebAuthNQueries.updateUserEmail_Transaction(this, sqlCon, tenantIdentifier, userId, newEmail);
        } catch (StorageQueryException e) {
            if (e.getCause() instanceof SQLiteException){
                String errorMessage = e.getCause().getMessage();
                SQLiteConfig config = Config.getConfig(this);

                if (isUniqueConstraintError(errorMessage, config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "email"})) {
                    throw new DuplicateEmailException();
                } else if (isForeignKeyConstraintError(sqlCon,
                        errorMessage,
                        config.getWebAuthNUserToTenantTable(),
                        new String[]{"app_id", "tenant_id", "user_id"},
                        new Object[]{tenantIdentifier.getAppId(), userId})) {
                    throw new UnknownUserIdException();
                }
            }
            throw new StorageQueryException(e);
        } catch (PhoneNumberChangeNotAllowedException | DuplicatePhoneNumberException | DuplicateThirdPartyUserException e) {
            throw new IllegalStateException("should never happen");
        } catch (UserNotFoundForLockingException e) {
            throw new UnknownUserIdException();
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public AccountRecoveryTokenInfo getAccountRecoveryTokenInfoByToken_Transaction(TenantIdentifier tenantIdentifier,
                                                                                   TransactionConnection con,
                                                                                   String token)
            throws StorageQueryException {

        Connection sqlCon = (Connection) con.getConnection();
        try {
            return WebAuthNQueries.getAccountRecoveryTokenInfoByToken_Transaction(this, tenantIdentifier, sqlCon, token);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteAccountRecoveryTokenByEmail_Transaction(TenantIdentifier tenantIdentifier,
                                                              TransactionConnection con, String email)
            throws StorageQueryException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            WebAuthNQueries.deleteAccountRecoveryTokenByEmail_Transaction(this, sqlCon, tenantIdentifier, email);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteExpiredAccountRecoveryTokens() throws StorageQueryException {
        try {
            WebAuthNQueries.deleteExpiredAccountRecoveryTokens(this);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void deleteExpiredGeneratedOptions() throws StorageQueryException {
        try {
            WebAuthNQueries.deleteExpiredGeneratedOptions(this);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public SAMLClient createOrUpdateSAMLClient(TenantIdentifier tenantIdentifier, SAMLClient samlClient)
            throws StorageQueryException, io.supertokens.pluginInterface.saml.exception.DuplicateEntityIdException {
        try {
            return SAMLQueries.createOrUpdateSAMLClient(this, tenantIdentifier, samlClient.clientId, samlClient.clientSecret,
                    samlClient.ssoLoginURL, samlClient.redirectURIs.toString(), samlClient.defaultRedirectURI,
                    samlClient.idpEntityId, samlClient.idpSigningCertificate, samlClient.allowIDPInitiatedLogin,
                    samlClient.enableRequestSigning,
                    samlClient.acsURLs == null ? null : samlClient.acsURLs.toString(),
                    samlClient.attributeMapping == null ? null : samlClient.attributeMapping.toString());
        } catch (SQLException e) {
            String errorMessage = e.getMessage();
            String table = io.supertokens.inmemorydb.config.Config.getConfig(this).getSAMLClientsTable();
            if (isUniqueConstraintError(errorMessage, table, new String[]{"app_id", "tenant_id", "idp_entity_id"})) {
                throw new io.supertokens.pluginInterface.saml.exception.DuplicateEntityIdException();
            }
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean removeSAMLClient(TenantIdentifier tenantIdentifier, String clientId) throws StorageQueryException {
        return SAMLQueries.removeSAMLClient(this, tenantIdentifier, clientId);
    }

    @Override
    public SAMLClient getSAMLClient(TenantIdentifier tenantIdentifier, String clientId) throws StorageQueryException {
        return SAMLQueries.getSAMLClient(this, tenantIdentifier, clientId);
    }

    @Override
    public SAMLClient getSAMLClientByIDPEntityId(TenantIdentifier tenantIdentifier, String idpEntityId) throws StorageQueryException {
        return SAMLQueries.getSAMLClientByIDPEntityId(this, tenantIdentifier, idpEntityId);
    }

    @Override
    public List<SAMLClient> getSAMLClients(TenantIdentifier tenantIdentifier) throws StorageQueryException {
        return SAMLQueries.getSAMLClients(this, tenantIdentifier);
    }

    @Override
    public void saveRelayStateInfo(TenantIdentifier tenantIdentifier, SAMLRelayStateInfo relayStateInfo, long relayStateValidity)  throws StorageQueryException {
        SAMLQueries.saveRelayStateInfo(this, tenantIdentifier, relayStateInfo.relayState, relayStateInfo.clientId, relayStateInfo.state, relayStateInfo.redirectURI, relayStateInfo.inResponseTo, relayStateInfo.acsURL, relayStateValidity);
    }

    @Override
    public SAMLRelayStateInfo getRelayStateInfoAndRemove(TenantIdentifier tenantIdentifier, String relayState) throws StorageQueryException {
        return SAMLQueries.getRelayStateInfoAndRemove(this, tenantIdentifier, relayState);
    }

    @Override
    public boolean markSAMLAssertionConsumed(TenantIdentifier tenantIdentifier, String assertionId, long expiresAt) throws StorageQueryException {
        return SAMLQueries.markSAMLAssertionConsumed(this, tenantIdentifier, assertionId, expiresAt);
    }

    @Override
    public void saveSAMLClaims(TenantIdentifier tenantIdentifier, String clientId, String code, JsonObject claims, long claimsValidity) throws StorageQueryException {
        SAMLQueries.saveSAMLClaims(this, tenantIdentifier, clientId, code, claims.toString(), claimsValidity);
    }

    @Override
    public SAMLClaimsInfo getSAMLClaimsAndRemoveCode(TenantIdentifier tenantIdentifier, String code) throws StorageQueryException {
        return SAMLQueries.getSAMLClaimsAndRemoveCode(this, tenantIdentifier, code);
    }

    @Override
    public void removeExpiredSAMLCodesAndRelayStates() throws StorageQueryException {
        SAMLQueries.removeExpiredSAMLCodesAndRelayStates(this);
    }

    @Override
    public int countSAMLClients(TenantIdentifier tenantIdentifier) throws StorageQueryException {
        return SAMLQueries.countSAMLClients(this, tenantIdentifier);
    }

    // UserLockingStorage implementation

    @Override
    @Nonnull
    public LockedUser lockUser(AppIdentifier appIdentifier, TransactionConnection con, String userId)
            throws StorageQueryException, UserNotFoundForLockingException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserLockingQueries.lockUser(this, sqlCon, appIdentifier, userId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    @Nonnull
    public List<LockedUser> lockUsers(AppIdentifier appIdentifier, TransactionConnection con, List<String> userIds)
            throws StorageQueryException, UserNotFoundForLockingException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserLockingQueries.lockUsers(this, sqlCon, appIdentifier, userIds);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    @Nonnull
    public LockedUserPair lockUsersForLinking(AppIdentifier appIdentifier, TransactionConnection con,
                                               String recipeUserId, String primaryUserId)
            throws StorageQueryException, UserNotFoundForLockingException {
        Connection sqlCon = (Connection) con.getConnection();
        try {
            return UserLockingQueries.lockUsersForLinking(this, sqlCon, appIdentifier, recipeUserId, primaryUserId);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    // AccountInfoStorage implementation

    @Override
    public boolean reserveAccountInfoForLinking_Transaction(
            AppIdentifier appIdentifier,
            TransactionConnection con,
            LockedUser recipeUser,
            LockedUser primaryUser)
            throws StorageQueryException, UnknownUserIdException,
            InputUserIdIsNotAPrimaryUserException,
            CannotLinkSinceRecipeUserIdAlreadyLinkedWithAnotherPrimaryUserIdException,
            AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException {
        MigrationMode mode = Config.getConfig(this).getMigrationMode();
        if (!mode.writesToNewTables()) {
            return true;
        }
        Connection sqlCon = (Connection) con.getConnection();
        return AccountInfoQueries.reserveAccountInfoForLinking_Transaction(
                this, sqlCon, appIdentifier, recipeUser, primaryUser);
    }

    @Override
    public void updateAccountInfo_Transaction(
            AppIdentifier appIdentifier,
            TransactionConnection con,
            LockedUser user,
            ACCOUNT_INFO_TYPE accountInfoType,
            String newAccountInfoValue)
            throws StorageQueryException, UnknownUserIdException,
            EmailChangeNotAllowedException, PhoneNumberChangeNotAllowedException,
            DuplicateEmailException, DuplicatePhoneNumberException, DuplicateThirdPartyUserException {
        MigrationMode mode = Config.getConfig(this).getMigrationMode();
        if (!mode.writesToNewTables()) {
            return;
        }
        Connection sqlCon = (Connection) con.getConnection();
        AccountInfoQueries.updateAccountInfo_Transaction(
                this, sqlCon, appIdentifier, user, accountInfoType, newAccountInfoValue);
    }

    @Override
    public boolean addPrimaryUserAccountInfo_Transaction(
            AppIdentifier appIdentifier,
            TransactionConnection con,
            LockedUser primaryUser)
            throws StorageQueryException, UnknownUserIdException,
            AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException,
            CannotBecomePrimarySinceRecipeUserIdAlreadyLinkedWithPrimaryUserIdException {
        MigrationMode mode = Config.getConfig(this).getMigrationMode();
        if (!mode.writesToNewTables()) {
            return true;
        }
        Connection sqlCon = (Connection) con.getConnection();
        return AccountInfoQueries.addPrimaryUserAccountInfo_Transaction(
                this, sqlCon, appIdentifier, primaryUser);
    }

    @Override
    public void removeAccountInfoReservationForPrimaryUserForUnlinking_Transaction(
            AppIdentifier appIdentifier,
            TransactionConnection con,
            LockedUser recipeUser)
            throws StorageQueryException {
        MigrationMode mode = Config.getConfig(this).getMigrationMode();
        if (!mode.writesToNewTables()) {
            return;
        }
        Connection sqlCon = (Connection) con.getConnection();
        AccountInfoQueries.removeAccountInfoReservationForPrimaryUserForUnlinking_Transaction(
                this, sqlCon, appIdentifier, recipeUser);
    }

    @Override
    public boolean addTenantIdToRecipeUser_Transaction(
            TenantIdentifier tenantIdentifier,
            TransactionConnection con,
            LockedUser user)
            throws StorageQueryException, DuplicateEmailException,
            DuplicateThirdPartyUserException, DuplicatePhoneNumberException {
        MigrationMode mode = Config.getConfig(this).getMigrationMode();
        if (!mode.writesToNewTables()) {
            return false;
        }
        Connection sqlCon = (Connection) con.getConnection();
        return AccountInfoQueries.addTenantIdToRecipeUser_Transaction(
                this, sqlCon, tenantIdentifier, user);
    }

    // MigrationBackfillStorage implementation

    @Override
    public MigrationMode getMigrationMode() {
        return Config.getConfig(this).getMigrationMode();
    }

    @Override
    public int getBackfillPendingUsersCount(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return MigrationBackfillQueries.getBackfillPendingUsersCount(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public int backfillUsersBatch(AppIdentifier appIdentifier, int batchSize) {
        // The in-memory DB starts empty every process, so it never holds pre-12.0
        // legacy rows for the backfill to repair. The counts above are still real
        // queries so that core rules built on them (e.g. the → MIGRATED transition
        // guard) can be exercised against staged data in tests.
        return 0;
    }

    @Override
    public int verifyBackfillCompleteness(AppIdentifier appIdentifier) throws StorageQueryException {
        try {
            return MigrationBackfillQueries.verifyBackfillCompleteness(this, appIdentifier);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    // ActivityLogSQLStorage implementation

    @Override
    public void createActivityLogEntry(TenantIdentifier tenantIdentifier, AuditLogEvent event)
            throws StorageQueryException {
        try {
            ActivityLogQueries.createActivityLogEntry(this, tenantIdentifier, event);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void createActivityLogEntry_Transaction(TransactionConnection con, TenantIdentifier tenantIdentifier,
                                                   AuditLogEvent event) throws StorageQueryException {
        try {
            Connection sqlCon = (Connection) con.getConnection();
            ActivityLogQueries.createActivityLogEntry_Transaction(sqlCon, this, tenantIdentifier, event);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public boolean hasUnfoldedActivitySince(long sinceMillis) throws StorageQueryException {
        try {
            return ActivityLogQueries.hasUnfoldedActivitySince(this, sinceMillis);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public List<AuditLogEvent> getActivityLogEntriesForApp(AppIdentifier appIdentifier, Set<String> eventTypes,
                                                           long fromExclusiveMillis, long toInclusiveMillis, int limit)
            throws StorageQueryException {
        try {
            return ActivityLogQueries.getActivityLogEntriesForApp(this, appIdentifier, eventTypes,
                    fromExclusiveMillis, toInclusiveMillis, limit);
        } catch (SQLException e) {
            throw new StorageQueryException(e);
        }
    }

    @Override
    public void maintainActivityLogPartitions(int retentionDays) throws StorageQueryException {
        // The in-memory (SQLite) store keeps activity_log as a plain, unpartitioned table — there are
        // no partitions to pre-create or drop, so this is a no-op (per the ActivityLogStorage contract).
    }
}
