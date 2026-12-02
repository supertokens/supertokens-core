/*
 *    Copyright (c) 2021, VRAI Labs and/or its affiliates. All rights reserved.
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

package io.supertokens.thirdparty;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.auditlog.AuditLog;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditLogEvent;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.auditlog.lifecycle.LifecycleAuditEvent;
import io.supertokens.pluginInterface.authRecipe.exceptions.EmailChangeNotAllowedException;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.multitenancy.exception.BadPermissionException;
import io.supertokens.pluginInterface.RECIPE_ID;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.authRecipe.LoginMethod;
import io.supertokens.pluginInterface.authRecipe.exceptions.UnknownUserIdException;
import io.supertokens.pluginInterface.authRecipe.sqlStorage.AuthRecipeSQLStorage;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicateEmailException;
import io.supertokens.pluginInterface.emailverification.sqlStorage.EmailVerificationSQLStorage;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.pluginInterface.thirdparty.ThirdPartyImportUser;
import io.supertokens.pluginInterface.thirdparty.exception.DuplicateThirdPartyUserException;
import io.supertokens.pluginInterface.thirdparty.exception.DuplicateUserIdException;
import io.supertokens.pluginInterface.thirdparty.sqlStorage.ThirdPartySQLStorage;
import io.supertokens.pluginInterface.useridmapping.LockedUser;
import io.supertokens.pluginInterface.useridmapping.UserLockingStorage;
import io.supertokens.pluginInterface.useridmapping.UserNotFoundForLockingException;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.IdGenerator;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nonnull;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import io.supertokens.auditlog.UnauditedTransaction;

public class ThirdParty {

    public static class SignInUpResponse {
        public boolean createdNewUser;
        public AuthRecipeUserInfo user;

        public SignInUpResponse(boolean createdNewUser, AuthRecipeUserInfo user) {
            this.createdNewUser = createdNewUser;
            this.user = user;
        }
    }

    // we have two signInUp APIs since in version 2.7, we used to also verify the email
    // as seen below. But then, in newer versions, we stopped doing that cause of
    // https://github.com/supertokens/supertokens-core/issues/295, so we changed the API spec.
    @Deprecated
    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static SignInUpResponse signInUp2_7(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                               String thirdPartyId, String thirdPartyUserId, String email,
                                               boolean isEmailVerified)
            throws StorageQueryException, TenantOrAppNotFoundException {
        SignInUpResponse response = null;
        try {
            response = signInUpHelper(tenantIdentifier, storage, main, thirdPartyId, thirdPartyUserId,
                    email);
        } catch (EmailChangeNotAllowedException e) {
            throw new RuntimeException(e);
        }

        if (isEmailVerified) {
            try {
                SignInUpResponse finalResponse = response;
                EmailVerificationSQLStorage evStorage = StorageUtils.getEmailVerificationStorage(storage);

                // this assert is there cause this function should only be used for older CDIs in which
                // account linking was not available. So loginMethod length will always be 1.
                assert (finalResponse.user.loginMethods.length == 1);
                String recipeUserId = finalResponse.user.loginMethods[0].getSupertokensUserId();
                evStorage.startTransaction(con -> markEmailVerifiedIfStillCurrent_Transaction(
                        tenantIdentifier.toAppIdentifier(), storage, con, recipeUserId, thirdPartyId,
                        thirdPartyUserId, email));
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                throw new StorageQueryException(e);
            }
        }

        return response;
    }

    @TestOnly
    public static SignInUpResponse signInUp2_7(Main main,
                                               String thirdPartyId, String thirdPartyUserId, String email,
                                               boolean isEmailVerified) throws StorageQueryException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return signInUp2_7(
                    ResourceDistributor.getAppForTesting(), storage, main,
                    thirdPartyId, thirdPartyUserId, email, isEmailVerified);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static SignInUpResponse signInUp(Main main, String thirdPartyId, String thirdPartyUserId, String email)
            throws StorageQueryException, EmailChangeNotAllowedException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return signInUp(
                    ResourceDistributor.getAppForTesting(), storage, main,
                    thirdPartyId, thirdPartyUserId, email, false);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static SignInUpResponse signInUp(Main main, String thirdPartyId, String thirdPartyUserId, String email,
                                            boolean isEmailVerified)
            throws StorageQueryException, EmailChangeNotAllowedException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return signInUp(
                    ResourceDistributor.getAppForTesting(), storage, main,
                    thirdPartyId, thirdPartyUserId, email, isEmailVerified);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static SignInUpResponse signInUp(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                            String thirdPartyId,
                                            String thirdPartyUserId, String email)
            throws StorageQueryException, TenantOrAppNotFoundException, BadPermissionException,
            EmailChangeNotAllowedException {
        return signInUp(tenantIdentifier, storage, main, thirdPartyId, thirdPartyUserId, email, false);
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static SignInUpResponse signInUp(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                            String thirdPartyId,
                                            String thirdPartyUserId, String email, boolean isEmailVerified)
            throws StorageQueryException, TenantOrAppNotFoundException, BadPermissionException,
            EmailChangeNotAllowedException {

        TenantConfig config = Multitenancy.getTenantInfo(main, tenantIdentifier);
        if (config == null) {
            throw new TenantOrAppNotFoundException(tenantIdentifier);
        }

        SignInUpResponse response = signInUpHelper(tenantIdentifier, storage, main, thirdPartyId, thirdPartyUserId,
                email);

        if (isEmailVerified) {
            for (LoginMethod lM : response.user.loginMethods) {
                if (isThisTenantsLoginMethod(lM, tenantIdentifier, thirdPartyId, thirdPartyUserId)) {
                    try {
                        // The caller vouched for `email` only. lM.email may have been re-read after the email update
                        // transaction committed, so a concurrent sign in may have changed it in the meantime.
                        EmailVerificationSQLStorage evStorage = StorageUtils.getEmailVerificationStorage(storage);
                        String recipeUserId = lM.getSupertokensUserId();
                        boolean markedAsVerified = evStorage.startTransaction(
                                con -> markEmailVerifiedIfStillCurrent_Transaction(tenantIdentifier.toAppIdentifier(),
                                        storage, con, recipeUserId, thirdPartyId, thirdPartyUserId, email));
                        if (markedAsVerified && email.equals(lM.email)) {
                            lM.setVerified();
                        }
                    } catch (StorageTransactionLogicException e) {
                        if (e.actualException instanceof TenantOrAppNotFoundException) {
                            throw (TenantOrAppNotFoundException) e.actualException;
                        }
                        throw new StorageQueryException(e);
                    }
                    break;
                }
            }
        }

        AuditLog.emit(main, storage, tenantIdentifier, new AuditLogEvent(
                tenantIdentifier.getAppId(), tenantIdentifier.getTenantId(),
                response.user.getSupertokensUserId(), response.user.getSupertokensUserId(),
                response.createdNewUser ? "thirdparty_sign_up" : "thirdparty_sign_in",
                "success", thirdPartyId, email,
                System.currentTimeMillis(), null));
        return response;
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    private static SignInUpResponse signInUpHelper(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                                   String thirdPartyId, String thirdPartyUserId,
                                                   String email) throws StorageQueryException,
            TenantOrAppNotFoundException, EmailChangeNotAllowedException {
        ThirdPartySQLStorage tpStorage = StorageUtils.getThirdPartyStorage(storage);
        while (true) {
            // loop for sign in + sign up

            long timeJoined = System.currentTimeMillis();

            try {
                return createThirdPartyUser(tenantIdentifier, storage, main, thirdPartyId, thirdPartyUserId, email, timeJoined);
            } catch (DuplicateThirdPartyUserException e) {
                // The user already exists, we will try to update the email if needed below
            }

            // we try to get user and update their email
            AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();
            AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);

            { // Try without transaction, because in most cases we might not need to update the email
                AuthRecipeUserInfo userFromDb = null;

                AuthRecipeUserInfo[] usersFromDb = authRecipeStorage.listPrimaryUsersByThirdPartyInfo(
                        appIdentifier,
                        thirdPartyId, thirdPartyUserId);
                for (AuthRecipeUserInfo user : usersFromDb) {
                    if (hasThisTenantsLoginMethod(user, tenantIdentifier, thirdPartyId, thirdPartyUserId)) {
                        if (userFromDb != null) {
                            throw new IllegalStateException("Should never happen");
                        }
                        userFromDb = user;
                    }
                }
                if (userFromDb == null) {
                    continue; // try to create the user again
                }

                LoginMethod lM = null;
                for (LoginMethod loginMethod : userFromDb.loginMethods) {
                    if (isThisTenantsLoginMethod(loginMethod, tenantIdentifier, thirdPartyId, thirdPartyUserId)) {
                        lM = loginMethod;
                        break;
                    }
                }

                if (lM == null) {
                    throw new IllegalStateException("Should never come here");
                }

                if (email.equals(lM.email)) {
                    return new SignInUpResponse(false, userFromDb);
                } else {
                    // Email needs updating, so repeat everything in a transaction
                    try {
                        UserLockingStorage lockingStorage = (UserLockingStorage) storage;

                        tpStorage.startTransaction(con -> {
                            AuthRecipeUserInfo userFromDb1 = null;

                            AuthRecipeUserInfo[] usersFromDb1 =
                                    authRecipeStorage.listPrimaryUsersByThirdPartyInfo_Transaction(
                                            appIdentifier,
                                            con,
                                            thirdPartyId, thirdPartyUserId);
                            for (AuthRecipeUserInfo user : usersFromDb1) {
                                if (hasThisTenantsLoginMethod(user, tenantIdentifier, thirdPartyId, thirdPartyUserId)) {
                                    if (userFromDb1 != null) {
                                        throw new IllegalStateException("Should never happen");
                                    }
                                    userFromDb1 = user;
                                }
                            }

                            if (userFromDb1 == null) {
                                tpStorage.commitTransaction(con);
                                return null;
                            }

                            LoginMethod lM1 = null;
                            for (LoginMethod loginMethod : userFromDb1.loginMethods) {
                                if (isThisTenantsLoginMethod(loginMethod, tenantIdentifier, thirdPartyId,
                                        thirdPartyUserId)) {
                                    lM1 = loginMethod;
                                    break;
                                }
                            }

                            if (lM1 == null) {
                                throw new IllegalStateException("Should never come here");
                            }

                            if (!email.equals(lM1.email)) {
                                try {
                                    // Acquire lock on the user to prevent race conditions during email update
                                    LockedUser lockedUser = lockingStorage.lockUser(appIdentifier, con,
                                            lM1.getSupertokensUserId());

                                    tpStorage.updateUserEmail_Transaction(appIdentifier, con, lM1.getSupertokensUserId(),
                                            thirdPartyId, thirdPartyUserId, email);
                                } catch (EmailChangeNotAllowedException | DuplicateEmailException |
                                         UnknownUserIdException e) {
                                    throw new StorageTransactionLogicException(e);
                                } catch (UserNotFoundForLockingException e) {
                                    throw new StorageTransactionLogicException(new UnknownUserIdException());
                                }
                            }

                            tpStorage.commitTransaction(con);
                            return null;
                        });
                    } catch (StorageTransactionLogicException e) {
                        if (e.actualException instanceof EmailChangeNotAllowedException) {
                            throw (EmailChangeNotAllowedException) e.actualException;
                        } else if (e.actualException instanceof DuplicateEmailException) {
                            throw new IllegalStateException("should never happen", e);
                        } else if (e.actualException instanceof UnknownUserIdException) {
                            throw new IllegalStateException("should never happen", e);
                        }
                        throw new StorageQueryException(e);
                    }
                }
            }

            AuthRecipeUserInfo user = getUser(tenantIdentifier, storage, thirdPartyId, thirdPartyUserId);
            return new SignInUpResponse(false, user);
        }
    }

    /**
     * The same (thirdPartyId, thirdPartyUserId) can belong to different recipe users in different tenants, and those
     * may even be linked to the same primary user. Only the recipe user of the signing-in tenant may be touched.
     */
    private static boolean isThisTenantsLoginMethod(LoginMethod loginMethod, TenantIdentifier tenantIdentifier,
                                                    String thirdPartyId, String thirdPartyUserId) {
        return loginMethod.thirdParty != null && loginMethod.thirdParty.id.equals(thirdPartyId) &&
                loginMethod.thirdParty.userId.equals(thirdPartyUserId) &&
                loginMethod.tenantIds.contains(tenantIdentifier.getTenantId());
    }

    // A primary user is a member of every tenant of its login methods, so tenant membership alone also matches a
    // primary user whose (thirdPartyId, thirdPartyUserId) login method belongs to another tenant.
    private static boolean hasThisTenantsLoginMethod(AuthRecipeUserInfo user, TenantIdentifier tenantIdentifier,
                                                     String thirdPartyId, String thirdPartyUserId) {
        for (LoginMethod loginMethod : user.loginMethods) {
            if (isThisTenantsLoginMethod(loginMethod, tenantIdentifier, thirdPartyId, thirdPartyUserId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Marks `email` as verified for the recipe user, but only if it is still the email of that user's third party
     * login method. The user is locked first, so a concurrent email update for the same user cannot slip in between
     * the check and the write. Returns whether the email was marked as verified. Commits the transaction.
     */
    private static boolean markEmailVerifiedIfStillCurrent_Transaction(AppIdentifier appIdentifier, Storage storage,
                                                                       TransactionConnection con, String recipeUserId,
                                                                       String thirdPartyId, String thirdPartyUserId,
                                                                       String email)
            throws StorageQueryException, StorageTransactionLogicException {
        EmailVerificationSQLStorage evStorage = StorageUtils.getEmailVerificationStorage(storage);
        try {
            ((UserLockingStorage) storage).lockUser(appIdentifier, con, recipeUserId);
        } catch (UserNotFoundForLockingException e) {
            // the user was deleted concurrently, there is nothing to verify
            evStorage.commitTransaction(con);
            return false;
        }

        AuthRecipeUserInfo user = StorageUtils.getAuthRecipeStorage(storage)
                .getPrimaryUserById_Transaction(appIdentifier, con, recipeUserId);
        String currentEmail = null;
        if (user != null) {
            for (LoginMethod lM : user.loginMethods) {
                if (lM.getSupertokensUserId().equals(recipeUserId) && lM.thirdParty != null &&
                        lM.thirdParty.id.equals(thirdPartyId) && lM.thirdParty.userId.equals(thirdPartyUserId)) {
                    currentEmail = lM.email;
                    break;
                }
            }
        }

        if (!email.equals(currentEmail)) {
            evStorage.commitTransaction(con);
            return false;
        }

        try {
            evStorage.updateIsEmailVerified_Transaction(appIdentifier, con, recipeUserId, email, true);
        } catch (TenantOrAppNotFoundException e) {
            throw new StorageTransactionLogicException(e);
        }
        evStorage.commitTransaction(con);
        return true;
    }

    public static SignInUpResponse createThirdPartyUser(TenantIdentifier tenantIdentifier, Storage storage, Main main,
            String thirdPartyId, String thirdPartyUserId, String email, long timeJoined)
            throws StorageQueryException, TenantOrAppNotFoundException, DuplicateThirdPartyUserException {
        ThirdPartySQLStorage tpStorage = StorageUtils.getThirdPartyStorage(storage);
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();

        while (true) {
            // loop for sign up
            String userId = IdGenerator.generate(appIdentifier, main);

            try {
                // Create the user and emit its user_creation event atomically on the same connection, so the
                // event cannot be lost relative to the creation it records. The user-id retry loop on
                // DuplicateUserIdException stays outside the transaction.
                AuthRecipeUserInfo createdUser = auditStorage.startAuditedTransaction(appIdentifier, con -> {
                    try {
                        AuthRecipeUserInfo user = tpStorage.signUp_Transaction(tenantIdentifier, con, userId, email,
                                new LoginMethod.ThirdParty(thirdPartyId, thirdPartyUserId), timeJoined);
                        AuditLogEvent event = LifecycleAuditEvent.forUserCreation(appIdentifier,
                                user.getSupertokensUserId(), tenantIdentifier.getTenantId(), timeJoined);
                        return new AuditedResult<>(user, event);
                    } catch (DuplicateUserIdException | DuplicateThirdPartyUserException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                });
                return new SignInUpResponse(true, createdUser);
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof DuplicateUserIdException) {
                    // we try again with a new userId
                    continue;
                } else if (e.actualException instanceof DuplicateThirdPartyUserException) {
                    throw (DuplicateThirdPartyUserException) e.actualException;
                } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                throw new StorageQueryException(e.actualException);
            }
        }
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static void createMultipleThirdPartyUsers(Storage storage,
                                                     List<ThirdPartyImportUser> usersToImport)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {

            ThirdPartySQLStorage tpStorage = StorageUtils.getThirdPartyStorage(storage);
            tpStorage.startTransaction(con -> {
                tpStorage.importThirdPartyUsers_Transaction(con, usersToImport);
                tpStorage.commitTransaction(con);
                return null;
            });
    }

    @Deprecated
    public static AuthRecipeUserInfo getUser(AppIdentifier appIdentifier, Storage storage, String userId)
            throws StorageQueryException {
        AuthRecipeUserInfo result = StorageUtils.getAuthRecipeStorage(storage)
                .getPrimaryUserById(appIdentifier, userId);
        if (result == null) {
            return null;
        }
        for (LoginMethod lM : result.loginMethods) {
            if (lM.getSupertokensUserId().equals(userId) && lM.recipeId == RECIPE_ID.THIRD_PARTY) {
                return AuthRecipeUserInfo.create(lM.getSupertokensUserId(), result.isPrimaryUser,
                        lM);
            }
        }
        return null;
    }

    @Deprecated
    @TestOnly
    public static AuthRecipeUserInfo getUser(Main main, String userId) throws StorageQueryException {
        Storage storage = StorageLayer.getStorage(main);
        return getUser(ResourceDistributor.getAppForTesting().toAppIdentifier(), storage, userId);
    }

    public static AuthRecipeUserInfo getUser(TenantIdentifier tenantIdentifier, Storage storage,
                                             String thirdPartyId,
                                             String thirdPartyUserId)
            throws StorageQueryException {
        return StorageUtils.getThirdPartyStorage(storage)
                .getPrimaryUserByThirdPartyInfo(tenantIdentifier, thirdPartyId, thirdPartyUserId);
    }

    @TestOnly
    public static AuthRecipeUserInfo getUser(Main main, String thirdPartyId, String thirdPartyUserId)
            throws StorageQueryException {
        Storage storage = StorageLayer.getStorage(main);
        return getUser(
                ResourceDistributor.getAppForTesting(), storage,
                thirdPartyId, thirdPartyUserId);
    }

    @Deprecated
    public static AuthRecipeUserInfo[] getUsersByEmail(TenantIdentifier tenantIdentifier, Storage storage,
                                                       @Nonnull String email)
            throws StorageQueryException {
        AuthRecipeUserInfo[] users = StorageUtils.getThirdPartyStorage(storage)
                .listPrimaryUsersByEmail(tenantIdentifier, email);
        List<AuthRecipeUserInfo> result = new ArrayList<>();
        for (AuthRecipeUserInfo user : users) {
            for (LoginMethod lM : user.loginMethods) {
                if (lM.recipeId == RECIPE_ID.THIRD_PARTY && lM.email.equals(email)) {
                    result.add(user);
                }
            }
        }
        return result.toArray(new AuthRecipeUserInfo[0]);
    }

    public static void verifyThirdPartyProvidersArray(ThirdPartyConfig.Provider[] providers)
            throws InvalidProviderConfigException {

        HashSet<String> thirdPartyIds = new HashSet<>();

        if (providers != null) {
            for (ThirdPartyConfig.Provider provider : providers) {
                if (thirdPartyIds.contains(provider.thirdPartyId)) {
                    throw new InvalidProviderConfigException(
                            "Duplicate ThirdPartyId was specified in the providers list.");
                }
                thirdPartyIds.add(provider.thirdPartyId);

                verifyThirdPartyProvider(provider);
            }
        }
    }

    private static void verifyThirdPartyProvider(ThirdPartyConfig.Provider provider)
            throws InvalidProviderConfigException {

        if (provider.thirdPartyId == null || provider.thirdPartyId.isEmpty()) {
            throw new InvalidProviderConfigException("thirdPartyId cannot be null or empty");
        }

        HashSet<String> clientTypes = new HashSet<>();
        for (ThirdPartyConfig.ProviderClient client : provider.clients) {
            if (clientTypes.contains(client.clientType)) {
                throw new InvalidProviderConfigException("Duplicate clientType was specified in the clients list.");
            }
            clientTypes.add(client.clientType);

            verifyThirdPartyProviderClient(client, provider.thirdPartyId);
        }
    }

    private static void verifyThirdPartyProviderClient(ThirdPartyConfig.ProviderClient client, String thirdPartyId)
            throws InvalidProviderConfigException {

        if (client.clientId == null) {
            throw new InvalidProviderConfigException("clientId cannot be null");
        }

        if (client.scope != null && Arrays.asList(client.scope).contains(null)) {
            throw new InvalidProviderConfigException("scope array cannot contain a null");
        }

        if (thirdPartyId.startsWith("apple")) {
            String errorMessage = "a non empty string value must be specified for keyId, teamId and privateKey in the" +
                    " additionalConfig for Apple provider";

            try {
                if (
                        client.additionalConfig == null ||
                                !client.additionalConfig.has("keyId") ||
                                client.additionalConfig.get("keyId").isJsonNull() ||
                                client.additionalConfig.get("keyId").getAsString().isEmpty() ||
                                !client.additionalConfig.getAsJsonPrimitive("keyId").isString() ||

                                !client.additionalConfig.has("teamId") ||
                                client.additionalConfig.get("teamId").isJsonNull() ||
                                client.additionalConfig.get("teamId").getAsString().isEmpty() ||
                                !client.additionalConfig.getAsJsonPrimitive("teamId").isString() ||

                                !client.additionalConfig.has("privateKey") ||
                                client.additionalConfig.get("privateKey").isJsonNull() ||
                                client.additionalConfig.get("privateKey").getAsString().isEmpty() ||
                                !client.additionalConfig.getAsJsonPrimitive("privateKey").isString()
                ) {

                    throw new InvalidProviderConfigException(errorMessage);
                }
            } catch (ClassCastException e) {
                throw new InvalidProviderConfigException(errorMessage);
            }
        } else if (thirdPartyId.startsWith("google-workspaces")) {
            if (client.additionalConfig != null && client.additionalConfig.has("hd")) {
                String errorMessage = "hd in additionalConfig must be a non empty string value";
                try {
                    if (client.additionalConfig.get("hd").isJsonNull() ||
                            !client.additionalConfig.getAsJsonPrimitive("hd").isString() ||
                            client.additionalConfig.get("hd").getAsString().isEmpty()) {
                        throw new InvalidProviderConfigException(errorMessage);
                    }
                } catch (ClassCastException e) {
                    throw new InvalidProviderConfigException(errorMessage);
                }
            }
        } else if (thirdPartyId.startsWith("boxy-saml")) {
            String errorMessage = "a non empty string value must be specified for boxyURL in the additionalConfig for" +
                    " Boxy SAML provider";

            try {
                if (client.additionalConfig != null && client.additionalConfig.has("boxyURL")) {
                    if (client.additionalConfig.get("boxyURL").isJsonNull() ||
                            client.additionalConfig.get("boxyURL").getAsString().isEmpty() ||
                            !client.additionalConfig.getAsJsonPrimitive("boxyURL").isString()) {

                        throw new InvalidProviderConfigException(errorMessage);
                    }
                }
            } catch (ClassCastException e) {
                throw new InvalidProviderConfigException(errorMessage);
            }
        }
    }
}
