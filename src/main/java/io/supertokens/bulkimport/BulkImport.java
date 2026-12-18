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

package io.supertokens.bulkimport;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

import io.supertokens.Main;
import io.supertokens.authRecipe.AuthRecipe;
import io.supertokens.emailpassword.EmailPassword;
import io.supertokens.emailpassword.PasswordHashing;
import io.supertokens.auditlog.lifecycle.GroupPresence;
import io.supertokens.auditlog.lifecycle.LifecycleAuditEvent;
import io.supertokens.featureflag.exceptions.FeatureNotEnabledException;
import io.supertokens.output.Logging;
import io.supertokens.passwordless.Passwordless;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditLogEvent;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.pluginInterface.authRecipe.ACCOUNT_INFO_TYPE;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.authRecipe.exceptions.AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException;
import io.supertokens.pluginInterface.authRecipe.exceptions.CannotBecomePrimarySinceRecipeUserIdAlreadyLinkedWithPrimaryUserIdException;
import io.supertokens.pluginInterface.authRecipe.exceptions.UnknownUserIdException;
import io.supertokens.pluginInterface.bulkimport.BulkImportStorage.BULK_IMPORT_USER_STATUS;
import io.supertokens.pluginInterface.bulkimport.BulkImportUser;
import io.supertokens.pluginInterface.bulkimport.BulkImportUser.LoginMethod;
import io.supertokens.pluginInterface.bulkimport.BulkImportUser.TotpDevice;
import io.supertokens.pluginInterface.bulkimport.BulkImportUser.UserRole;
import io.supertokens.pluginInterface.bulkimport.ImportUserBase;
import io.supertokens.pluginInterface.bulkimport.PrimaryUser;
import io.supertokens.pluginInterface.bulkimport.exceptions.BulkImportBatchInsertException;
import io.supertokens.pluginInterface.authRecipe.exceptions.CannotLinkSinceRecipeUserIdAlreadyLinkedWithAnotherPrimaryUserIdException;
import io.supertokens.pluginInterface.authRecipe.exceptions.InputUserIdIsNotAPrimaryUserException;
import io.supertokens.pluginInterface.authRecipe.sqlStorage.AuthRecipeSQLStorage;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.pluginInterface.useridmapping.UserLockingStorage;
import io.supertokens.pluginInterface.useridmapping.UserNotFoundForLockingException;
import io.supertokens.bulkimport.exceptions.InvalidBulkImportDataException;
import io.supertokens.pluginInterface.bulkimport.sqlStorage.BulkImportProxySQLStorage;
import io.supertokens.pluginInterface.bulkimport.sqlStorage.BulkImportSQLStorage;
import io.supertokens.pluginInterface.emailpassword.EmailPasswordImportUser;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicateEmailException;
import io.supertokens.pluginInterface.emailverification.sqlStorage.EmailVerificationSQLStorage;
import io.supertokens.pluginInterface.exceptions.DbInitException;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.passwordless.PasswordlessImportUser;
import io.supertokens.pluginInterface.passwordless.exception.DuplicatePhoneNumberException;
import io.supertokens.pluginInterface.thirdparty.ThirdPartyImportUser;
import io.supertokens.pluginInterface.thirdparty.exception.DuplicateThirdPartyUserException;
import io.supertokens.pluginInterface.totp.TOTPDevice;
import io.supertokens.pluginInterface.useridmapping.exception.UnknownSuperTokensUserIdException;
import io.supertokens.pluginInterface.useridmapping.exception.UserIdMappingAlreadyExistsException;
import io.supertokens.pluginInterface.userroles.exception.UnknownRoleException;
import io.supertokens.thirdparty.ThirdParty;
import io.supertokens.totp.Totp;
import io.supertokens.useridmapping.UserIdMapping;
import io.supertokens.usermetadata.UserMetadata;
import io.supertokens.userroles.UserRoles;
import io.supertokens.utils.Utils;
import jakarta.servlet.ServletException;
import io.supertokens.auditlog.UnauditedTransaction;

// Error codes ensure globally unique and identifiable errors in Bulk Import.
// Current range: E001 to E046.

public class BulkImport {

    // Maximum number of users that can be added in a single /bulk-import/users POST request
    public static final int MAX_USERS_TO_ADD = 10000;
    // Maximum number of users to return in a single page when calling /bulk-import/users GET
    public static final int GET_USERS_PAGINATION_MAX_LIMIT = 500;
    // Default number of users to return when no specific limit is given in /bulk-import/users GET
    public static final int GET_USERS_DEFAULT_LIMIT = 100;
    // Maximum number of users that can be deleted in a single operation
    public static final int DELETE_USERS_MAX_LIMIT = 500;
    // Time interval in seconds between two consecutive runs of ProcessBulkImportUsers Cron Job
    public static final int PROCESS_USERS_INTERVAL_SECONDS = 5*60; // 5 minutes
    private static final Logger log = LoggerFactory.getLogger(BulkImport.class);

    // This map allows reusing proxy storage for all tenants in the app and closing connections after import.

    public static void addUsers(AppIdentifier appIdentifier, Storage storage, List<BulkImportUser> users)
            throws StorageQueryException, TenantOrAppNotFoundException {
        while (true) {
            try {
                StorageUtils.getBulkImportStorage(storage).addBulkImportUsers(appIdentifier, users);
                break;
            } catch (StorageQueryException sqe) {
                if (sqe.getCause() instanceof io.supertokens.pluginInterface.bulkimport.exceptions.DuplicateUserIdException) {
                    // We re-generate the user id for every user and retry
                    for (BulkImportUser user : users) {
                        user.id = Utils.getUUID();
                    }
                } else {
                    throw sqe;
                }
            }
        }
    }

    public static BulkImportUserPaginationContainer getUsers(AppIdentifier appIdentifier, Storage storage,
            int limit, @Nullable BULK_IMPORT_USER_STATUS status, @Nullable String paginationToken)
            throws StorageQueryException, BulkImportUserPaginationToken.InvalidTokenException {
        List<BulkImportUser> users;

        BulkImportSQLStorage bulkImportStorage = StorageUtils.getBulkImportStorage(storage);

        if (paginationToken == null) {
            users = bulkImportStorage
                    .getBulkImportUsers(appIdentifier, limit + 1, status, null, null);
        } else {
            BulkImportUserPaginationToken tokenInfo = BulkImportUserPaginationToken.extractTokenInfo(paginationToken);
            users = bulkImportStorage
                    .getBulkImportUsers(appIdentifier, limit + 1, status, tokenInfo.bulkImportUserId,
                            tokenInfo.createdAt);
        }

        String nextPaginationToken = null;
        int maxLoop = users.size();
        if (users.size() == limit + 1) {
            maxLoop = limit;
            BulkImportUser user = users.get(limit);
            nextPaginationToken = new BulkImportUserPaginationToken(user.id, user.createdAt).generateToken();
        }

        List<BulkImportUser> resultUsers = users.subList(0, maxLoop);
        return new BulkImportUserPaginationContainer(resultUsers, nextPaginationToken);
    }

    public static List<String> deleteUsers(AppIdentifier appIdentifier, Storage storage, String[] userIds)
            throws StorageQueryException {
        return StorageUtils.getBulkImportStorage(storage).deleteBulkImportUsers(appIdentifier, userIds);
    }

    public static long getBulkImportUsersCount(AppIdentifier appIdentifier, Storage storage,
            @Nullable BULK_IMPORT_USER_STATUS status)
            throws StorageQueryException {
        return StorageUtils.getBulkImportStorage(storage).getBulkImportUsersCount(appIdentifier, status);
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static synchronized AuthRecipeUserInfo importUser(Main main, AppIdentifier appIdentifier,
            BulkImportUser user)
            throws StorageQueryException, InvalidConfigException, IOException, TenantOrAppNotFoundException,
            DbInitException, BulkImportBatchInsertException {
        // Since all the tenants of a user must share the storage, we will just use the
        // storage of the first tenantId of the first loginMethod
        TenantIdentifier firstTenantIdentifier = new TenantIdentifier(appIdentifier.getConnectionUriDomain(),
                appIdentifier.getAppId(), user.loginMethods.get(0).tenantIds.get(0));

        LoginMethod primaryLM = BulkImportUserUtils.getPrimaryLoginMethod(user);

        // A single-connection import: one proxy storage per user pool of the app, each on its own dedicated
        // one-connection pool, all released when done.
        try (BulkImportProxyStoragePools pools = BulkImportProxyStoragePools.openForApp(main, appIdentifier, 1);
             BulkImportWorkerStorages storages = pools.createStoragesForWorker()) {
            BulkImportProxySQLStorage bulkImportProxyStorage = storages.forTenant(firstTenantIdentifier);
            return bulkImportProxyStorage.startTransaction(con -> {
                try {
                    processUsersImportSteps(main, appIdentifier, bulkImportProxyStorage, List.of(user),
                            storages.all());

                    bulkImportProxyStorage.commitTransactionForBulkImportProxyStorage();

                    AuthRecipeUserInfo importedUser = AuthRecipe.getUserById(appIdentifier, bulkImportProxyStorage,
                            primaryLM.superTokensUserId);
                    io.supertokens.useridmapping.UserIdMapping.populateExternalUserIdForUsers(main, appIdentifier,
                            bulkImportProxyStorage, new AuthRecipeUserInfo[] { importedUser });

                    return importedUser;
                } catch (StorageTransactionLogicException e) {
                    // We need to rollback the transaction manually because we have overridden that in the proxy storage
                    bulkImportProxyStorage.rollbackTransactionForBulkImportProxyStorage();
                    throw e;
                }
            });
        } catch (StorageTransactionLogicException e) {
            if(e.actualException instanceof BulkImportBatchInsertException){
                throw (BulkImportBatchInsertException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
    }

    /**
     * Imports the login methods of {@code user} into the existing primary user {@code primaryUserId}, instead of
     * creating a new user. Every login method is inserted as its own recipe user and then linked to the primary user
     * in the same transaction, through the same storage call (and so the same conflict checks and account-info
     * reservation) as {@code AuthRecipe.linkAccounts}. Nothing is committed if any login method can't be imported or
     * linked.
     *
     * <p>Only login methods can be imported this way: the record must not mark a login method as primary, and must
     * not carry an externalUserId, user metadata, user roles or TOTP devices (those belong to the existing user and
     * have their own APIs). If the target isn't a primary user yet (and isn't linked to one), it is made one first,
     * in the same transaction.
     *
     * <p>Activity: this is an import, so it records no {@code account_linking} or {@code user_import} event, neither
     * of which describes it (no group is created, and no two existing groups merge). The last-active rollup credits
     * {@code account_linking}, so recording one would make every user who gets a login method imported count as
     * active. What does change is the group's tenant presence: for each tenant the imported login methods bring that
     * the group wasn't in, one {@code tenant_association} event is recorded, which is the same net effect on the
     * per-tenant user counts as importing the login method as a new user and then linking it.
     */
    public static synchronized AuthRecipeUserInfo importLoginMethodsIntoExistingUser(Main main,
            AppIdentifier appIdentifier, BulkImportUser user, String primaryUserId)
            throws StorageQueryException, InvalidConfigException, IOException, TenantOrAppNotFoundException,
            DbInitException, BulkImportBatchInsertException, InvalidBulkImportDataException {
        validateUserForImportIntoExistingUser(user);

        TenantIdentifier firstTenantIdentifier = new TenantIdentifier(appIdentifier.getConnectionUriDomain(),
                appIdentifier.getAppId(), user.loginMethods.get(0).tenantIds.get(0));

        try (BulkImportProxyStoragePools pools = BulkImportProxyStoragePools.openForApp(main, appIdentifier, 1);
             BulkImportWorkerStorages storages = pools.createStoragesForWorker()) {
            BulkImportProxySQLStorage bulkImportProxyStorage = storages.forTenant(firstTenantIdentifier);
            // The proxy storage holds one connection and commits only on commitTransactionForBulkImportProxyStorage
            // (its commitTransaction does nothing), so the nested transactions below, the audited one that writes
            // the tenant_association events included, all commit or roll back together with this one.
            return ((ActivityLogSQLStorage) bulkImportProxyStorage).startAuditedTransaction(appIdentifier, con -> {
                try {
                    importIntoExistingUserSteps(main, appIdentifier, bulkImportProxyStorage, con, user,
                            primaryUserId);

                    bulkImportProxyStorage.commitTransactionForBulkImportProxyStorage();

                    AuthRecipeUserInfo updatedUser = AuthRecipe.getUserById(appIdentifier, bulkImportProxyStorage,
                            primaryUserId);
                    io.supertokens.useridmapping.UserIdMapping.populateExternalUserIdForUsers(main, appIdentifier,
                            bulkImportProxyStorage, new AuthRecipeUserInfo[] { updatedUser });
                    return AuditedResult.withoutAudit(updatedUser, "The audit events of this import are the "
                            + "tenant_association events, written by emitImportIntoExistingUserLifecycleEvents in a "
                            + "nested audited transaction on this connection; this transaction adds none of its own.");
                } catch (StorageTransactionLogicException e) {
                    bulkImportProxyStorage.rollbackTransactionForBulkImportProxyStorage();
                    throw e;
                }
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof BulkImportBatchInsertException) {
                throw (BulkImportBatchInsertException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
    }

    private static void validateUserForImportIntoExistingUser(BulkImportUser user)
            throws InvalidBulkImportDataException {
        List<String> errors = new ArrayList<>();
        if (user.loginMethods.stream().anyMatch(lM -> lM.isPrimary)) {
            errors.add("E045: A login method can't be marked isPrimary when it is imported into an existing user.");
        }
        if (user.externalUserId != null) {
            errors.add("E046: externalUserId can't be set when login methods are imported into an existing user.");
        }
        if (user.userMetadata != null || (user.userRoles != null && !user.userRoles.isEmpty())
                || (user.totpDevices != null && !user.totpDevices.isEmpty())) {
            errors.add("E047: Only loginMethods can be imported into an existing user: userMetadata, userRoles and "
                    + "totpDevices must be left out.");
        }
        if (!errors.isEmpty()) {
            throw new InvalidBulkImportDataException(errors);
        }
    }

    private static void importIntoExistingUserSteps(Main main, AppIdentifier appIdentifier, Storage storage,
            TransactionConnection con, BulkImportUser user, String primaryUserId)
            throws StorageTransactionLogicException {
        try {
            if (!Utils.isAccountLinkingEnabled(main, appIdentifier)) {
                throw importIntoExistingUserError(primaryUserId, "E019: Account linking feature is not enabled for "
                        + "this app. Please contact support to enable it.");
            }
            AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);

            // Lock the existing user first, the same row lock linking takes, so its group can't change (be linked,
            // unlinked, deleted or moved between tenants) between reading its tenant presence and linking to it.
            try {
                ((UserLockingStorage) storage).lockUser(appIdentifier, con, primaryUserId);
            } catch (UserNotFoundForLockingException e) {
                throw importIntoExistingUserError(primaryUserId,
                        "E048: The user " + primaryUserId + " to import into doesn't exist.");
            }
            AuthRecipeUserInfo existingUser = authRecipeStorage.getPrimaryUserById_Transaction(appIdentifier, con,
                    primaryUserId);
            if (existingUser == null) {
                throw importIntoExistingUserError(primaryUserId,
                        "E048: The user " + primaryUserId + " to import into doesn't exist.");
            }
            if (!existingUser.getSupertokensUserId().equals(primaryUserId)) {
                // The id is a login method linked into another user's group: import into that group's primary.
                throw importIntoExistingUserError(primaryUserId, "E049: The user " + primaryUserId
                        + " to import into is linked to the primary user " + existingUser.getSupertokensUserId()
                        + ". Import into that user instead.");
            }
            if (!existingUser.isPrimaryUser) {
                // A user that isn't linked to anyone yet is made a primary user first, in this transaction, the
                // same way POST /recipe/accountlinking/user/primary does (which records no lifecycle event: the
                // group and its tenants don't change). If the import fails later, this is rolled back with it.
                try {
                    authRecipeStorage.makePrimaryUser_Transaction(appIdentifier, con, primaryUserId);
                } catch (AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException e) {
                    throw importIntoExistingUserError(primaryUserId, "E052: The user " + primaryUserId
                            + " to import into can't become a primary user: its account info is already associated "
                            + "with another primary user (" + e.primaryUserId + ").");
                } catch (UnknownUserIdException
                         | CannotBecomePrimarySinceRecipeUserIdAlreadyLinkedWithPrimaryUserIdException e) {
                    // Not reachable: the user was found above under its lock, and isn't linked to anyone.
                    throw new StorageTransactionLogicException(e);
                }
            }
            GroupPresence groupBefore = AuthRecipe.groupPresenceInTransaction(authRecipeStorage, appIdentifier, con,
                    primaryUserId);

            // Insert each login method as its own recipe user (none is primary, so none is linked yet), with
            // its email verification state, then link each one to the existing user.
            processUsersLoginMethods(main, appIdentifier, storage, List.of(user));
            verifyMultipleEmailForAllLoginMethods(appIdentifier, storage, List.of(user));
            for (LoginMethod loginMethod : user.loginMethods) {
                try {
                    authRecipeStorage.linkAccounts_Transaction(appIdentifier, con, loginMethod.superTokensUserId,
                            primaryUserId);
                } catch (AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException e) {
                    throw importIntoExistingUserError(primaryUserId, "E050: A login method can't be imported into "
                            + "the user " + primaryUserId + ": its account info is already associated with another "
                            + "primary user (" + e.primaryUserId + ").");
                } catch (UnknownUserIdException | InputUserIdIsNotAPrimaryUserException
                         | CannotLinkSinceRecipeUserIdAlreadyLinkedWithAnotherPrimaryUserIdException e) {
                    // Not reachable: the target was checked above under its lock, and the recipe user was just
                    // created in this transaction.
                    throw new StorageTransactionLogicException(e);
                }
            }

            emitImportIntoExistingUserLifecycleEvents(appIdentifier, storage, user, groupBefore);
        } catch (StorageQueryException | TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(e);
        }
    }

    private static StorageTransactionLogicException importIntoExistingUserError(String primaryUserId,
            String message) {
        return new StorageTransactionLogicException(new BulkImportBatchInsertException("translated",
                Map.of(primaryUserId, new Exception(message))));
    }

    /**
     * Records the count-affecting effect of importing login methods into an existing user: one
     * {@code tenant_association} on the existing group for each tenant the imported login methods add to it, each
     * carrying the group's presence before that tenant. See {@link #importLoginMethodsIntoExistingUser} for why no
     * {@code user_import} or {@code account_linking} event is recorded.
     */
    private static void emitImportIntoExistingUserLifecycleEvents(AppIdentifier appIdentifier, Storage storage,
            BulkImportUser user, GroupPresence groupBefore)
            throws StorageQueryException, StorageTransactionLogicException {
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        long now = System.currentTimeMillis();
        String groupUserId = groupBefore.primaryOrRecipeUserId;
        auditStorage.startAuditedTransaction(appIdentifier, con -> {
            List<AuditLogEvent> events = new ArrayList<>();
            List<String> presenceSoFar = new ArrayList<>(groupBefore.tenantIds);
            for (LoginMethod loginMethod : user.loginMethods) {
                for (String tenantId : loginMethod.tenantIds) {
                    if (presenceSoFar.contains(tenantId)) {
                        continue;
                    }
                    events.add(LifecycleAuditEvent.forTenantAssociation(appIdentifier,
                            loginMethod.superTokensUserId, groupUserId,
                            new GroupPresence(groupUserId, new ArrayList<>(presenceSoFar)), tenantId, now));
                    presenceSoFar.add(tenantId);
                }
            }
            if (events.isEmpty()) {
                return AuditedResult.<Void>withoutAudit(null,
                        "The imported login methods are only in tenants the existing user is already in, so the "
                                + "per-tenant user counts don't change and there is no tenant_association to write.");
            }
            return new AuditedResult<Void>(null, events.get(0),
                    events.subList(1, events.size()).toArray(new AuditLogEvent[0]));
        });
    }

    public static void processUsersImportSteps(Main main, AppIdentifier appIdentifier,
            Storage bulkImportProxyStorage, List<BulkImportUser> users, Storage[] allStoragesForApp)
            throws StorageTransactionLogicException {
        try {
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Reserving account infos for primary users");
            reservePrimaryAccountInfos(main, appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Reserving account infos for primary users DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing login methods..");
            processUsersLoginMethods(main, appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing login methods DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Normalizing time joined for primary users..");
            // The per-recipe imports above insert each login-method row with its own time_joined into
            // primary_or_recipe_user_time_joined. For linked groups whose members have divergent
            // per-method time_joined this breaks the pagination cursor invariant (every row in a group
            // must carry the group's MIN(time_joined)). Restore it now that all recipes' login methods
            // are in — a linked group can span recipes, so this runs once, after processUsersLoginMethods.
            normalizeTimeJoinedForPrimaryUsers(appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Normalizing time joined for primary users DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating user id mappings..");
            createMultipleUserIdMapping(main, appIdentifier, users, allStoragesForApp);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating user id mappings DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Verifying email addresses..");
            verifyMultipleEmailForAllLoginMethods(appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Verifying email addresses DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating TOTP devices..");
            createMultipleTotpDevices(main, appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating TOTP devices DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating user metadata..");
            createMultipleUserMetadata(appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating user metadata DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating user roles..");
            createMultipleUserRoles(main, appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Creating user roles DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Emitting bulk-import lifecycle events..");
            emitBulkImportLifecycleEvents(appIdentifier, bulkImportProxyStorage, users);
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Emitting bulk-import lifecycle events DONE");
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "Effective processUsersImportSteps DONE");
        } catch ( StorageQueryException | FeatureNotEnabledException |
                  TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(e);
        }
    }

    /**
     * Records the count-affecting effect of a bulk import in the activity log, mirroring what the interactive
     * paths emit but for users brought in as a batch. Per imported user (group) it writes one
     * {@code user_import} event for the first tenant the group lands in, then one {@code tenant_association}
     * event for every remaining tenant. A {@code user_import} is folded into user counts exactly like a
     * {@code user_creation} (+1 in its tenant); it carries its own type so the last-active rollup — which an
     * interactive sign-up may feed but an import must not — can tell the two apart.
     *
     * <p>Written through {@code startAuditedTransaction}, which persists the returned events on the bulk-import
     * proxy storage's single held connection (its commit is a no-op on the proxy), so they land atomically with
     * the import at {@code commitTransactionForBulkImportProxyStorage} and are rolled back with it on failure —
     * the same combinator, and hence the same atomicity guarantee, the interactive emit sites use.
     */
    private static void emitBulkImportLifecycleEvents(AppIdentifier appIdentifier, Storage storage,
            List<BulkImportUser> users) throws StorageQueryException, StorageTransactionLogicException {
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        long now = System.currentTimeMillis();
        auditStorage.startAuditedTransaction(appIdentifier, con -> {
            List<AuditLogEvent> events = new ArrayList<>();
            for (BulkImportUser user : users) {
                // The group's id is its primary login method's supertokens user id (or the oldest login
                // method's, if none is marked primary) — the same id the interactive path counts a group by.
                String groupUserId = BulkImportUserUtils.getPrimaryLoginMethod(user).superTokensUserId;
                List<String> tenantIds = distinctTenantIdsInOrder(user);
                if (tenantIds.isEmpty()) {
                    // Defensive: an imported user always lands in at least one tenant (import is keyed off
                    // loginMethods.get(0).tenantIds.get(0)), so this is unreachable in practice.
                    continue;
                }
                events.add(LifecycleAuditEvent.forUserImport(appIdentifier, groupUserId, tenantIds.get(0), now));
                // Build the group's tenant presence up one tenant at a time so each tenant_association carries
                // the before-presence the read-side interpreter needs to count it only when newly present —
                // the same sequence associating the user to those tenants one by one would produce.
                List<String> presenceSoFar = new ArrayList<>();
                presenceSoFar.add(tenantIds.get(0));
                for (int i = 1; i < tenantIds.size(); i++) {
                    GroupPresence groupBefore = new GroupPresence(groupUserId, new ArrayList<>(presenceSoFar));
                    events.add(LifecycleAuditEvent.forTenantAssociation(appIdentifier, groupUserId, groupUserId,
                            groupBefore, tenantIds.get(i), now));
                    presenceSoFar.add(tenantIds.get(i));
                }
            }
            if (events.isEmpty()) {
                return AuditedResult.<Void>withoutAudit(null,
                        "No users in this batch resolved to a tenant to import into, so there are no "
                                + "user_import or tenant_association events to write.");
            }
            return new AuditedResult<Void>(null, events.get(0),
                    events.subList(1, events.size()).toArray(new AuditLogEvent[0]));
        });
    }

    /**
     * The group's tenant presence: the order-preserving union of every login method's tenants. Order matters
     * only so the "first" tenant that carries the {@code user_import} is deterministic.
     */
    private static List<String> distinctTenantIdsInOrder(BulkImportUser user) {
        LinkedHashSet<String> tenantIds = new LinkedHashSet<>();
        for (LoginMethod loginMethod : user.loginMethods) {
            if (loginMethod.tenantIds != null) {
                tenantIds.addAll(loginMethod.tenantIds);
            }
        }
        return new ArrayList<>(tenantIds);
    }

    private static void normalizeTimeJoinedForPrimaryUsers(AppIdentifier appIdentifier, Storage storage,
            List<BulkImportUser> users) throws StorageQueryException, StorageTransactionLogicException {
        List<String> primaryUserIds = new ArrayList<>();
        for (BulkImportUser user : users) {
            user.loginMethods.stream().filter(lM -> lM.isPrimary).findFirst()
                    .ifPresent(lM -> primaryUserIds.add(lM.superTokensUserId));
        }
        AuthRecipe.updateTimeJoinedForBulkImportedPrimaryUsers(storage, appIdentifier, primaryUserIds);
    }

    public static void processUsersLoginMethods(Main main, AppIdentifier appIdentifier, Storage storage,
                                              List<BulkImportUser> users) throws StorageTransactionLogicException {
        //sort login methods together
        Logging.debug(main, TenantIdentifier.BASE_TENANT, "Sorting login methods by recipeId..");
        Map<String, List<LoginMethod>> sortedLoginMethods = new HashMap<>();
        Map<String, String> primaryUserIdMap = new HashMap<>();

        for (BulkImportUser user: users) {
            boolean isPrimary = user.loginMethods.stream().anyMatch(lM -> lM.isPrimary);
            String primaryUserId = null;
            if (isPrimary) {
                primaryUserId = user.loginMethods.stream().filter(lM -> lM.isPrimary).findFirst().get().superTokensUserId;
            }

            for(LoginMethod loginMethod : user.loginMethods){
                if(!sortedLoginMethods.containsKey(loginMethod.recipeId)) {
                    sortedLoginMethods.put(loginMethod.recipeId, new ArrayList<>());
                }
                sortedLoginMethods.get(loginMethod.recipeId).add(loginMethod);
                if (isPrimary) {
                    primaryUserIdMap.put(loginMethod.superTokensUserId, primaryUserId);
                }
            }
        }

        List<ImportUserBase> importedUsers = new ArrayList<>();
        {
            // On the first iteration, just import the primary users. Otherwise, we end up with foreign key issues.
            if (sortedLoginMethods.containsKey("emailpassword")) {
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing emailpassword login methods..");
                importedUsers.addAll(
                        processEmailPasswordLoginMethods(main, storage, sortedLoginMethods.get("emailpassword").stream().filter(lM -> lM.isPrimary).toList(),
                                appIdentifier, primaryUserIdMap));
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing emailpassword login methods DONE");
            }
            if (sortedLoginMethods.containsKey("thirdparty")) {
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing thirdparty login methods..");
                importedUsers.addAll(
                        processThirdpartyLoginMethods(main, storage, sortedLoginMethods.get("thirdparty").stream().filter(lM -> lM.isPrimary).toList(),
                                appIdentifier, primaryUserIdMap));
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing thirdparty login methods DONE");
            }
            if (sortedLoginMethods.containsKey("passwordless")) {
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing passwordless login methods..");
                importedUsers.addAll(processPasswordlessLoginMethods(main, appIdentifier, storage,
                        sortedLoginMethods.get("passwordless").stream().filter(lM -> lM.isPrimary).toList(), primaryUserIdMap));
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing passwordless login methods DONE");
            }
        }
        {
            // On the first iteration, just import the primary users. Otherwise, we end up with foreign key issues.
            if (sortedLoginMethods.containsKey("emailpassword")) {
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing emailpassword login methods..");
                importedUsers.addAll(
                        processEmailPasswordLoginMethods(main, storage, sortedLoginMethods.get("emailpassword").stream().filter(lM -> !lM.isPrimary).toList(),
                                appIdentifier, primaryUserIdMap));
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing emailpassword login methods DONE");
            }
            if (sortedLoginMethods.containsKey("thirdparty")) {
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing thirdparty login methods..");
                importedUsers.addAll(
                        processThirdpartyLoginMethods(main, storage, sortedLoginMethods.get("thirdparty").stream().filter(lM -> !lM.isPrimary).toList(),
                                appIdentifier, primaryUserIdMap));
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing thirdparty login methods DONE");
            }
            if (sortedLoginMethods.containsKey("passwordless")) {
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing passwordless login methods..");
                importedUsers.addAll(processPasswordlessLoginMethods(main, appIdentifier, storage,
                        sortedLoginMethods.get("passwordless").stream().filter(lM -> !lM.isPrimary).toList(), primaryUserIdMap));
                Logging.debug(main, TenantIdentifier.BASE_TENANT, "Processing passwordless login methods DONE");
            }
        }

        Set<String> actualKeys = new HashSet<>(sortedLoginMethods.keySet());
        List.of("emailpassword", "thirdparty", "passwordless").forEach(actualKeys::remove);
        if(!actualKeys.isEmpty()){
            throw new StorageTransactionLogicException(
                    new IllegalArgumentException("E001: Unknown recipeId(s) [" +
                            actualKeys.stream().map(s -> s+" ") + "] for loginMethod."));
        }
    }

    private static List<? extends ImportUserBase> processPasswordlessLoginMethods(Main main, AppIdentifier appIdentifier, Storage storage,
                                                                                  List<LoginMethod> loginMethods,
                                                                                  Map<String, String> primaryUserIdMap)
            throws StorageTransactionLogicException {
        try {
            List<PasswordlessImportUser> usersToImport = new ArrayList<>();
            for (LoginMethod loginMethod : loginMethods) {
                String primaryUserId = primaryUserIdMap.get(loginMethod.superTokensUserId);
                usersToImport.add(new PasswordlessImportUser(loginMethod.superTokensUserId, loginMethod.phoneNumber,
                        loginMethod.email, appIdentifier, loginMethod.timeJoinedInMSSinceEpoch, primaryUserId, loginMethod.tenantIds));
            }

            Passwordless.createPasswordlessUsers(storage, usersToImport);
            return usersToImport;
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            Logging.debug(main, TenantIdentifier.BASE_TENANT, "exception: " + e.getMessage());
            if (e.getCause() instanceof BulkImportBatchInsertException) {
                Map<String, Exception> errorsByPosition = ((BulkImportBatchInsertException) e.getCause()).exceptionByUserId;
                for (String userid : errorsByPosition.keySet()) {
                    Exception exception = errorsByPosition.get(userid);
                    if (exception instanceof DuplicateEmailException) {
                        String message = "E006: A user with email "
                                + loginMethods.stream()
                                .filter(loginMethod -> loginMethod.superTokensUserId.equals(userid))
                                .findFirst().get().email + " already exists in passwordless loginMethod.";
                        errorsByPosition.put(userid, new Exception(message));
                    } else if (exception instanceof DuplicatePhoneNumberException) {
                        String message = "E007: A user with phoneNumber "
                                + loginMethods.stream()
                                .filter(loginMethod -> loginMethod.superTokensUserId.equals(userid))
                                .findFirst().get().phoneNumber + " already exists in passwordless loginMethod.";
                        errorsByPosition.put(userid, new Exception(message));
                    }
                }
                throw new StorageTransactionLogicException(
                        new BulkImportBatchInsertException("translated", errorsByPosition));
            }
            throw new StorageTransactionLogicException(e);
        } catch (TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(new Exception("E008: " + e.getMessage()));
        }
    }

    private static List<? extends ImportUserBase> processThirdpartyLoginMethods(Main main, Storage storage, List<LoginMethod> loginMethods,
                                                                                AppIdentifier appIdentifier,
                                                                                Map<String, String> primaryUserIdMap)
            throws StorageTransactionLogicException {
        try {
            List<ThirdPartyImportUser> usersToImport = new ArrayList<>();
            for (LoginMethod loginMethod: loginMethods){
                String primaryUserId = primaryUserIdMap.get(loginMethod.superTokensUserId);
                usersToImport.add(new ThirdPartyImportUser(loginMethod.email, loginMethod.superTokensUserId, loginMethod.thirdPartyId,
                        loginMethod.thirdPartyUserId, appIdentifier, loginMethod.timeJoinedInMSSinceEpoch, primaryUserId, loginMethod.tenantIds));
            }
            ThirdParty.createMultipleThirdPartyUsers(storage, usersToImport);

            return usersToImport;
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            if (e.getCause() instanceof BulkImportBatchInsertException) {
                Map<String, Exception> errorsByPosition = ((BulkImportBatchInsertException) e.getCause()).exceptionByUserId;
                for (String userid : errorsByPosition.keySet()) {
                    Exception exception = errorsByPosition.get(userid);
                    if (exception instanceof DuplicateThirdPartyUserException) {
                        LoginMethod loginMethodForError = loginMethods.stream()
                                .filter(loginMethod -> loginMethod.superTokensUserId.equals(userid))
                                .findFirst().get();
                        String message = "E005: A user with thirdPartyId " + loginMethodForError.thirdPartyId
                                + " and thirdPartyUserId " + loginMethodForError.thirdPartyUserId
                                + " already exists in thirdparty loginMethod.";
                        errorsByPosition.put(userid, new Exception(message));
                    }
                }
                throw new StorageTransactionLogicException(
                        new BulkImportBatchInsertException("translated", errorsByPosition));
            }
            throw new StorageTransactionLogicException(e);
        } catch (TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(new Exception("E004: " + e.getMessage()));
        }
    }

    private static List<? extends ImportUserBase>  processEmailPasswordLoginMethods(Main main, Storage storage, List<LoginMethod> loginMethods,
                                                                                    AppIdentifier appIdentifier,
                                                                                    Map<String, String> primaryUserIdMap)
            throws StorageTransactionLogicException {
        try {

            //prepare data for batch import
            List<EmailPasswordImportUser> usersToImport = new ArrayList<>();
            for(LoginMethod emailPasswordLoginMethod : loginMethods) {

                TenantIdentifier tenantIdentifierForLoginMethod =  new TenantIdentifier(appIdentifier.getConnectionUriDomain(),
                        appIdentifier.getAppId(), emailPasswordLoginMethod.tenantIds.get(0)); // the cron runs per app. The app stays the same, the tenant can change

                String passwordHash = emailPasswordLoginMethod.passwordHash;
                if (passwordHash == null && emailPasswordLoginMethod.plainTextPassword != null) {
                    passwordHash = PasswordHashing.getInstance(main)
                            .createHashWithSalt(tenantIdentifierForLoginMethod.toAppIdentifier(), emailPasswordLoginMethod.plainTextPassword);
                }
                emailPasswordLoginMethod.passwordHash = passwordHash;
                String primaryUserId = primaryUserIdMap.get(emailPasswordLoginMethod.superTokensUserId);
                usersToImport.add(new EmailPasswordImportUser(emailPasswordLoginMethod.superTokensUserId, emailPasswordLoginMethod.email,
                        emailPasswordLoginMethod.passwordHash, appIdentifier, emailPasswordLoginMethod.timeJoinedInMSSinceEpoch, primaryUserId, emailPasswordLoginMethod.tenantIds));
            }

            EmailPassword.createMultipleUsersWithPasswordHash(storage, usersToImport);

            return usersToImport;
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            if(e.getCause() instanceof BulkImportBatchInsertException){
                Map<String, Exception> errorsByPosition = ((BulkImportBatchInsertException) e.getCause()).exceptionByUserId;
                for(String userid : errorsByPosition.keySet()){
                    Exception exception = errorsByPosition.get(userid);
                    if(exception instanceof DuplicateEmailException){
                        String message = "E003: A user with email "
                                + loginMethods.stream().filter(loginMethod -> loginMethod.superTokensUserId.equals(userid))
                                .findFirst().get().email + " already exists in emailpassword loginMethod.";
                        errorsByPosition.put(userid, new Exception(message));
                    }
                }
                throw new StorageTransactionLogicException(new BulkImportBatchInsertException("translated", errorsByPosition));
            }
            throw new StorageTransactionLogicException(e);
        } catch (TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(new Exception("E002: " + e.getMessage()));
        }
    }

    private static void reservePrimaryAccountInfos(Main main,
                                                   AppIdentifier appIdentifier, Storage storage,
                                                   List<BulkImportUser> users)
            throws StorageTransactionLogicException, StorageQueryException, FeatureNotEnabledException,
            TenantOrAppNotFoundException {

        List<PrimaryUser> primaryUsers = new ArrayList<>();

        for (var user : users) {
            if (user.loginMethods.stream().noneMatch(lM -> lM.isPrimary)) {
                continue; // not a primary user
            }

            Set<PrimaryUser.AccountInfo> accountInfos = new HashSet<>();
            Set<String> tenantIds = new HashSet<>();
            String primaryUserId = null;
            for (var lM : user.loginMethods) {
                if (lM.isPrimary) {
                    primaryUserId = lM.superTokensUserId;
                }
                tenantIds.addAll(lM.tenantIds);

                if (lM.email != null) {
                    accountInfos.add(new PrimaryUser.AccountInfo(ACCOUNT_INFO_TYPE.EMAIL, lM.email));
                }
                if (lM.phoneNumber != null) {
                    accountInfos.add(new PrimaryUser.AccountInfo(ACCOUNT_INFO_TYPE.PHONE_NUMBER, lM.phoneNumber));
                }
                if (lM.thirdPartyId != null) {
                    accountInfos.add(new PrimaryUser.AccountInfo(ACCOUNT_INFO_TYPE.THIRD_PARTY,
                            new io.supertokens.pluginInterface.authRecipe.LoginMethod.ThirdParty(lM.thirdPartyId, lM.thirdPartyUserId).getAccountInfoValue()));
                }
            }

            primaryUsers.add(new PrimaryUser(appIdentifier, accountInfos.stream().toList(), tenantIds.stream().toList(), primaryUserId));
        }

        if (primaryUsers.isEmpty()) {
            return;
        }

        try {
            AuthRecipe.reservePrimaryUserAccountInfos(main, storage, appIdentifier, primaryUsers);
        } catch (StorageQueryException e) {
            if(e.getCause() instanceof BulkImportBatchInsertException){
                Map<String, Exception> errorsByPosition = ((BulkImportBatchInsertException) e.getCause()).exceptionByUserId;
                for (String userid : errorsByPosition.keySet()) {
                    Exception exception = errorsByPosition.get(userid);
                    if (exception instanceof UnknownUserIdException) {
                        String message =  "E020: We tried to create the primary user for the userId "
                                + userid
                                + " but it doesn't exist. This should not happen. Please contact support.";
                        errorsByPosition.put(userid, new Exception(message));
                    } else if (exception instanceof CannotBecomePrimarySinceRecipeUserIdAlreadyLinkedWithPrimaryUserIdException) {
                        String message = "E021: We tried to create the primary user for the userId "
                                + userid
                                + " but it is already linked with another primary user.";
                        errorsByPosition.put(userid, new Exception(message));
                    } else if (exception instanceof AccountInfoAlreadyAssociatedWithAnotherPrimaryUserIdException) {
                        String message = "E022: We tried to create the primary user for the userId "
                                + userid
                                + " but the account info is already associated with another primary user.";
                        errorsByPosition.put(userid, new Exception(message));
                    }
                }
                throw new StorageTransactionLogicException(
                        new BulkImportBatchInsertException("translated", errorsByPosition));
            }
            throw new StorageTransactionLogicException(e);
        } catch (TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(new Exception("E018: " + e.getMessage()));
        } catch (FeatureNotEnabledException e) {
            throw new StorageTransactionLogicException(new Exception("E019: " + e.getMessage()));
        }
    }

    public static void createMultipleUserIdMapping(Main main, AppIdentifier appIdentifier,
                                           List<BulkImportUser> users, Storage[] storages) throws StorageTransactionLogicException {
        // Users are validated when they are added, but the config can be turned on while they wait in the queue.
        if (UserIdMapping.isUserIdMappingDisabled(main, appIdentifier)) {
            Map<String, Exception> errorsByUserId = new HashMap<>();
            for (BulkImportUser user : users) {
                if (user.externalUserId != null) {
                    errorsByUserId.put(BulkImportUserUtils.getPrimaryLoginMethod(user).superTokensUserId,
                            new Exception("E035: Cannot set externalUserId: "
                                    + UserIdMapping.USER_ID_MAPPING_DISABLED_MESSAGE));
                }
            }
            if (!errorsByUserId.isEmpty()) {
                throw new StorageTransactionLogicException(
                        new BulkImportBatchInsertException("translated", errorsByUserId));
            }
        }

        Map<String, String> superTokensUserIdToExternalUserId = new HashMap<>();
        for(BulkImportUser user: users) {
            if(user.externalUserId != null) {
                LoginMethod primaryLoginMethod = BulkImportUserUtils.getPrimaryLoginMethod(user);
                superTokensUserIdToExternalUserId.put(primaryLoginMethod.superTokensUserId, user.externalUserId);
                primaryLoginMethod.externalUserId = user.externalUserId;
            }
        }
        try {
            if(!superTokensUserIdToExternalUserId.isEmpty()) {
                UserIdMapping.createMultipleUserIdMappings(
                        main, appIdentifier, storages,
                        superTokensUserIdToExternalUserId,
                        false, true);
            }
        } catch (StorageQueryException e) {
            if(e.getCause() instanceof BulkImportBatchInsertException) {
                Map<String, Exception> errorsByPosition = ((BulkImportBatchInsertException) e.getCause()).exceptionByUserId;
                for (String userid : errorsByPosition.keySet()) {
                    Exception exception = errorsByPosition.get(userid);
                    if (exception instanceof ServletException && exception.getCause() != null
                            && UserIdMapping.USER_ID_MAPPING_DISABLED_MESSAGE.equals(
                                    exception.getCause().getMessage())) {
                        // disable_user_id_mapping was turned on while the batch was being imported
                        errorsByPosition.put(userid, new Exception("E035: Cannot set externalUserId: "
                                + UserIdMapping.USER_ID_MAPPING_DISABLED_MESSAGE));
                    } else if (exception instanceof ServletException) {
                        String message =  "E030: " + e.getMessage();
                        errorsByPosition.put(userid, new Exception(message));
                    } else if (exception instanceof UserIdMappingAlreadyExistsException) {
                        String message = "E031: A user with externalId " + superTokensUserIdToExternalUserId.get(userid) + " already exists";
                        errorsByPosition.put(userid, new Exception(message));
                    } else if (exception instanceof UnknownSuperTokensUserIdException) {
                        String message = "E032: We tried to create the externalUserId mapping for the superTokenUserId "
                                + userid
                                + " but it doesn't exist. This should not happen. Please contact support.";
                        errorsByPosition.put(userid, new Exception(message));
                    }
                }
                throw new StorageTransactionLogicException(
                        new BulkImportBatchInsertException("translated", errorsByPosition));
            }
            throw new StorageTransactionLogicException(e);
        }
    }

    public static void createMultipleUserMetadata(AppIdentifier appIdentifier, Storage storage, List<BulkImportUser> users)
            throws StorageTransactionLogicException {

        Map<String, JsonObject> usersMetadata = new HashMap<>();
        for(BulkImportUser user: users) {
            if (user.userMetadata != null) {
                usersMetadata.put(BulkImportUserUtils.getPrimaryLoginMethod(user).getSuperTokenOrExternalUserId(), user.userMetadata);
            }
        }

        try {
            if(!usersMetadata.isEmpty()) {
                UserMetadata.updateMultipleUsersMetadata(appIdentifier, storage, usersMetadata);
            }
        } catch (TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(new Exception("E040: " + e.getMessage()));
        } catch (StorageQueryException e) {
            throw new StorageTransactionLogicException(e);
        }
    }

    public static void createMultipleUserRoles(Main main, AppIdentifier appIdentifier, Storage storage,
                                               List<BulkImportUser> users) throws StorageTransactionLogicException {
        Map<TenantIdentifier, Map<String, List<String>>> rolesToUserByTenant = gatherRolesForUsersByTenant(appIdentifier, users);
        try {
            if(!rolesToUserByTenant.isEmpty()){
                UserRoles.addMultipleRolesToMultipleUsers(main, appIdentifier, storage, rolesToUserByTenant);
            }
        } catch (TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(new Exception("E033: " + e.getMessage()));
        } catch (StorageTransactionLogicException e) {
            if(e.actualException instanceof BulkImportBatchInsertException){
                Map<String, Exception> errorsByPosition = ((BulkImportBatchInsertException) e.getCause()).exceptionByUserId;
                for (String userid : errorsByPosition.keySet()) {
                    Exception exception = errorsByPosition.get(userid);
                    if (exception instanceof UnknownRoleException) {
                        String message = "E034: Role does not exist! You need to pre-create the role before " +
                                "assigning it to the user.";
                        errorsByPosition.put(userid, new Exception(message));
                    }
                }
                throw new StorageTransactionLogicException(new BulkImportBatchInsertException("roles errors translated", errorsByPosition));
            } else {
                throw new StorageTransactionLogicException(e);
            }
        }

    }

    private static Map<TenantIdentifier, Map<String, List<String>>> gatherRolesForUsersByTenant(AppIdentifier appIdentifier, List<BulkImportUser> users) {
        Map<TenantIdentifier, Map<String, List<String>>> rolesToUserByTenant = new HashMap<>();
        for (BulkImportUser user : users) {
            if (user.userRoles != null) {
                for (UserRole userRole : user.userRoles) {
                    for (String tenantId : userRole.tenantIds) {
                        TenantIdentifier tenantIdentifier = new TenantIdentifier(
                                appIdentifier.getConnectionUriDomain(), appIdentifier.getAppId(),
                                tenantId);
                        if(!rolesToUserByTenant.containsKey(tenantIdentifier)){

                            rolesToUserByTenant.put(tenantIdentifier, new HashMap<>());
                        }
                        String userIdToUse = user.externalUserId != null ?
                                user.externalUserId : user.id;
                        if(!rolesToUserByTenant.get(tenantIdentifier).containsKey(userIdToUse)){
                            rolesToUserByTenant.get(tenantIdentifier).put(userIdToUse, new ArrayList<>());
                        }
                        rolesToUserByTenant.get(tenantIdentifier).get(userIdToUse).add(userRole.role);
                    }
                }
            }
        }
        return rolesToUserByTenant;
    }

    public static void verifyMultipleEmailForAllLoginMethods(AppIdentifier appIdentifier, Storage storage,
                                                             List<BulkImportUser> users)
            throws StorageTransactionLogicException {

        Map<String, String> emailToUserId = collectVerifiedEmailAddressesByUserIds(users);
        try {
            verifyCollectedEmailAddressesForUsers(appIdentifier, storage, emailToUserId);
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            if (e.getCause() instanceof BulkImportBatchInsertException) {
                Map<String, Exception> errorsByPosition =
                        ((BulkImportBatchInsertException) e.getCause()).exceptionByUserId;
                for (String userid : errorsByPosition.keySet()) {
                    Exception exception = errorsByPosition.get(userid);
                    if (exception instanceof DuplicateEmailException) {
                        String message =
                                "E043: Email " + errorsByPosition.get(userid) + " is already verified for the user";
                        errorsByPosition.put(userid, new Exception(message));
                    } else if (exception instanceof NullPointerException) {
                        String message = "E044: null email address was found for the userId " + userid +
                                " while verifying the email";
                        errorsByPosition.put(userid, new Exception(message));
                    }
                }
                throw new StorageTransactionLogicException(
                        new BulkImportBatchInsertException("translated", errorsByPosition));
            }
            throw new StorageTransactionLogicException(e);
        }
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    private static void verifyCollectedEmailAddressesForUsers(AppIdentifier appIdentifier, Storage storage,
                                                              Map<String, String> emailToUserId)
            throws StorageQueryException, StorageTransactionLogicException {
        if(!emailToUserId.isEmpty()) {
            EmailVerificationSQLStorage emailVerificationSQLStorage = StorageUtils
                    .getEmailVerificationStorage(storage);
            emailVerificationSQLStorage.startTransaction(con -> {
                emailVerificationSQLStorage
                        .updateMultipleIsEmailVerified_Transaction(appIdentifier, con,
                                emailToUserId, true); //only the verified email addresses are expected to be in the map

                emailVerificationSQLStorage.commitTransaction(con);
                return null;
            });
        }
    }

    @NotNull
    private static Map<String, String> collectVerifiedEmailAddressesByUserIds(List<BulkImportUser> users) {
        Map<String, String> emailToUserId = new LinkedHashMap<>();
        for (BulkImportUser user : users) {
            for (LoginMethod lm : user.loginMethods) {
                //we skip passwordless` 'null' email addresses
                if (lm.isVerified && !(lm.recipeId.equals("passwordless") && lm.email == null)) {
                    //collect the verified email addresses for the userId
                    emailToUserId.put(lm.getSuperTokenOrExternalUserId(), lm.email);
                }
            }
        }
        return emailToUserId;
    }

    public static void createMultipleTotpDevices(Main main, AppIdentifier appIdentifier,
                                                 Storage storage, List<BulkImportUser> users)
            throws StorageTransactionLogicException {
        List<TOTPDevice> devices = new ArrayList<>();
        for (BulkImportUser user : users) {
            if (user.totpDevices != null) {
                for(TotpDevice device : user.totpDevices){
                    TOTPDevice totpDevice = new TOTPDevice(BulkImportUserUtils.getPrimaryLoginMethod(user).getSuperTokenOrExternalUserId(),
                            device.deviceName, device.secretKey, device.period, device.skew, true,
                            System.currentTimeMillis());
                    devices.add(totpDevice);
                }
            }
        }
        try {
            if(!devices.isEmpty()){
                Totp.createDevices(main, appIdentifier, storage, devices);
            }
        } catch (StorageQueryException e) {
            throw new StorageTransactionLogicException(
                    new Exception("E036: " + redactTotpSecrets(e.getMessage(), devices)));
        } catch (FeatureNotEnabledException e) {
            throw new StorageTransactionLogicException(new Exception("E037: " + e.getMessage()));
        }
    }

    public static final String REDACTED_SQL_LITERAL = "'<redacted>'";

    // A failed JDBC batch quotes the statement's bound values in its message ("Batch entry 0 INSERT ... VALUES
    // (('<id>'), ('<email>'), ('<password hash>')) was aborted"). Every bulk import error that is stored, logged or
    // returned goes through this, so none of those values (password hashes included) leave the core. Replaces what
    // the regex '(?:[^']|'')*' matches, in one pass: java.util.regex recurses once per repetition of a group and
    // overflows the stack on a long literal.
    public static String redactSqlLiterals(String message) {
        if (message == null) {
            return null;
        }
        StringBuilder redacted = new StringBuilder(message.length());
        int copiedUpTo = 0;
        int start;
        while ((start = message.indexOf('\'', copiedUpTo)) >= 0) {
            int end = -1;
            int lastEscapedQuote = -1;
            for (int i = start + 1; i < message.length(); i++) {
                if (message.charAt(i) != '\'') {
                    continue;
                }
                if (i + 1 < message.length() && message.charAt(i + 1) == '\'') {
                    lastEscapedQuote = i;
                    i++;
                    continue;
                }
                end = i;
                break;
            }
            if (end < 0) {
                // unterminated: like the regex, the literal ends at the last escaped quote, if there is one
                if (lastEscapedQuote < 0) {
                    break;
                }
                end = lastEscapedQuote;
            }
            redacted.append(message, copiedUpTo, start).append(REDACTED_SQL_LITERAL);
            copiedUpTo = end + 1;
        }
        return redacted.append(message, copiedUpTo, message.length()).toString();
    }

    // Below this length a secret cannot be removed from a message by substring replacement without also
    // rewriting unrelated text, so the message is dropped instead.
    private static final int MIN_TOTP_SECRET_LENGTH_FOR_REDACTION = 8;

    public static final String TOTP_DEVICE_ERROR_DETAILS_OMITTED =
            "Failed to create TOTP devices (details omitted as they may contain TOTP secrets)";

    // Database errors for batch inserts can echo the inserted values. This message is stored as the bulk import
    // user's error message and can be logged, so the TOTP secrets are removed from it.
    public static String redactTotpSecrets(String message, List<TOTPDevice> devices) {
        if (message == null) {
            return null;
        }
        // The secrets as they may appear in the message: verbatim, or as an escaped SQL string literal
        Set<String> secrets = new HashSet<>();
        for (TOTPDevice device : devices) {
            if (device.secretKey != null && !device.secretKey.isEmpty()) {
                secrets.add(device.secretKey);
                secrets.add(device.secretKey.replace("'", "''"));
            }
        }
        if (secrets.isEmpty()) {
            return message;
        }
        for (String secret : secrets) {
            if (secret.length() < MIN_TOTP_SECRET_LENGTH_FOR_REDACTION) {
                return TOTP_DEVICE_ERROR_DETAILS_OMITTED;
            }
        }
        // Single pass, longest secrets first, so that a secret that is a substring of another one cannot leave
        // parts of the longer one in the message
        List<String> secretsLongestFirst = new ArrayList<>(secrets);
        secretsLongestFirst.sort((a, b) -> Integer.compare(b.length(), a.length()));
        String alternation = secretsLongestFirst.stream().map(Pattern::quote).collect(Collectors.joining("|"));
        return Pattern.compile(alternation).matcher(message).replaceAll(Matcher.quoteReplacement("<redacted>"));
    }
}
