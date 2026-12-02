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

package io.supertokens.emailpassword;

import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import org.jetbrains.annotations.TestOnly;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.auditlog.AuditLog;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditLogEvent;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.auditlog.lifecycle.LifecycleAuditEvent;
import io.supertokens.authRecipe.AuthRecipe;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.pluginInterface.authRecipe.exceptions.EmailChangeNotAllowedException;
import io.supertokens.emailpassword.exceptions.ResetPasswordInvalidTokenException;
import io.supertokens.emailpassword.exceptions.UnsupportedPasswordHashingFormatException;
import io.supertokens.emailpassword.exceptions.WrongCredentialsException;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.multitenancy.exception.BadPermissionException;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.RECIPE_ID;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.authRecipe.LoginMethod;
import io.supertokens.pluginInterface.authRecipe.sqlStorage.AuthRecipeSQLStorage;
import io.supertokens.pluginInterface.bulkimport.BulkImportStorage;
import io.supertokens.pluginInterface.emailpassword.EmailPasswordImportUser;
import io.supertokens.pluginInterface.emailpassword.PasswordResetTokenInfo;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicateEmailException;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicatePasswordResetTokenException;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicateUserIdException;
import io.supertokens.pluginInterface.authRecipe.exceptions.UnknownUserIdException;
import io.supertokens.pluginInterface.emailpassword.sqlStorage.EmailPasswordSQLStorage;
import io.supertokens.pluginInterface.emailverification.sqlStorage.EmailVerificationSQLStorage;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.pluginInterface.useridmapping.LockedUser;
import io.supertokens.pluginInterface.useridmapping.UserLockingStorage;
import io.supertokens.pluginInterface.useridmapping.UserNotFoundForLockingException;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.useridmapping.UserIdType;
import io.supertokens.utils.IdGenerator;
import io.supertokens.utils.Utils;
import io.supertokens.webserver.WebserverAPI;
import io.supertokens.auditlog.UnauditedTransaction;

public class EmailPassword {

    private static final String SUPERTOKENS_PLACEHOLDER_EMAIL_DOMAIN = "@stfakeemail.supertokens.com";

    // Prefixes of the built-in third-party provider ids of the backend SDKs (a thirdPartyId starting with one of
    // these selects that built-in provider, e.g. "google-workspaces" or "github-enterprise").
    private static final String[] BUILT_IN_THIRD_PARTY_ID_PREFIXES = {"active-directory", "apple", "bitbucket",
            "boxy-saml", "discord", "facebook", "github", "gitlab", "google", "linkedin", "okta", "saml", "twitter"};

    public static class ImportUserResponse {
        public boolean didUserAlreadyExist;
        public AuthRecipeUserInfo user;

        public ImportUserResponse(boolean didUserAlreadyExist, AuthRecipeUserInfo user) {
            this.didUserAlreadyExist = didUserAlreadyExist;
            this.user = user;
        }
    }

    @TestOnly
    public static long getPasswordResetTokenLifetimeForTests(Main main) {
        try {
            return getPasswordResetTokenLifetime(ResourceDistributor.getAppForTesting(), main);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long getPasswordResetTokenLifetime(TenantIdentifier tenantIdentifier, Main main)
            throws TenantOrAppNotFoundException {
        return Config.getConfig(tenantIdentifier, main).getPasswordResetTokenLifetime();
    }

    @TestOnly
    public static AuthRecipeUserInfo signUp(Main main, @Nonnull String email, @Nonnull String password)
            throws DuplicateEmailException, StorageQueryException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return signUp(ResourceDistributor.getAppForTesting(), storage,
                    main, email, password);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    public static AuthRecipeUserInfo signUp(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                            @Nonnull String email, @Nonnull String password)
            throws DuplicateEmailException, StorageQueryException, TenantOrAppNotFoundException,
            BadPermissionException {
        return signUp(tenantIdentifier, storage, main, email, password, email);
    }

    /**
     * @param email           the normalised email the user is created with
     * @param emailAsProvided the email as sent by the caller, before normalisation. It is only used to match the
     *                        local part of a placeholder email against an (external) user id, since user ids are
     *                        case-sensitive while normalisation lower-cases the email.
     */
    public static AuthRecipeUserInfo signUp(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                            @Nonnull String email, @Nonnull String password,
                                            @Nullable String emailAsProvided)
            throws DuplicateEmailException, StorageQueryException, TenantOrAppNotFoundException,
            BadPermissionException {

        TenantConfig config = Multitenancy.getTenantInfo(main, tenantIdentifier);
        if (config == null) {
            throw new TenantOrAppNotFoundException(tenantIdentifier);
        }

        String hashedPassword = PasswordHashing.getInstance(main)
                .createHashWithSalt(tenantIdentifier.toAppIdentifier(), password);

        EmailPasswordSQLStorage epStorage = StorageUtils.getEmailPasswordStorage(storage);
        EmailVerificationSQLStorage evStorage = StorageUtils.getEmailVerificationStorage(storage);
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();
        // Read before the transaction from the in-memory tenant configs; only needed for a dotted placeholder.
        Set<String> configuredThirdPartyIds = mayHaveThirdPartyPlaceholderShape(email)
                ? getConfiguredThirdPartyIdsLowerCase(appIdentifier, main) : new HashSet<>();

        while (true) {
            String userId = IdGenerator.generate(appIdentifier, main);
            long timeJoined = System.currentTimeMillis();

            try {
                // Create the user (and, for the placeholder email of a user without email, mark it verified) and emit
                // its user_creation event atomically on the same connection, so the event cannot be lost relative
                // to the creation it records. The user-id retry loop on DuplicateUserIdException stays outside the
                // transaction.
                AuthRecipeUserInfo newUser = auditStorage.startAuditedTransaction(appIdentifier, con -> {
                    try {
                        // Checked before the new user is inserted, so the new user's own id can never match.
                        boolean isPlaceholderEmailOfUserWithoutEmail =
                                isPlaceholderEmailOfUserWithoutEmail_Transaction(main, storage, con, appIdentifier,
                                        email, emailAsProvided, configuredThirdPartyIds);
                        AuthRecipeUserInfo user = epStorage.signUp_Transaction(tenantIdentifier, con, userId, email,
                                hashedPassword, timeJoined);
                        if (isPlaceholderEmailOfUserWithoutEmail) {
                            // Such a placeholder is treated as pre-verified; do it on the same connection so the
                            // user, its verification and the user_creation event all commit (or roll back) together.
                            evStorage.updateIsEmailVerified_Transaction(appIdentifier, con,
                                    user.getSupertokensUserId(), email, true);
                            user.loginMethods[0].setVerified(); // newly created user has only one loginMethod
                        }
                        AuditLogEvent event = LifecycleAuditEvent.forUserCreation(appIdentifier,
                                user.getSupertokensUserId(), tenantIdentifier.getTenantId(), timeJoined);
                        return new AuditedResult<>(user, event);
                    } catch (DuplicateUserIdException | DuplicateEmailException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                });

                AuditLog.emit(main, storage, tenantIdentifier, new AuditLogEvent(
                        tenantIdentifier.getAppId(), tenantIdentifier.getTenantId(),
                        newUser.getSupertokensUserId(), newUser.getSupertokensUserId(),
                        "emailpassword_sign_up", "success", "email", email,
                        System.currentTimeMillis(), null));
                return newUser;
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof DuplicateUserIdException) {
                    // we retry with a new userId (while loop)
                    continue;
                } else if (e.actualException instanceof DuplicateEmailException) {
                    throw (DuplicateEmailException) e.actualException;
                } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                throw new StorageQueryException(e.actualException);
            }
        }
    }

    /**
     * Returns true only for the placeholder email the backend SDKs generate when a user that has no email address on
     * any of its login methods adds a password factor: {@code <userId>@stfakeemail.supertokens.com}, where
     * {@code <userId>} is the id of an existing user of this app (a SuperTokens user id, or an external user id from
     * user id mapping) and neither that user nor any login method of its primary user has an email.
     * It returns false (the new login method is created unverified) for everything else, in particular:
     * - addresses on {@code *.fakeemail.com},
     * - local parts with the shape of a third-party placeholder ({@code <thirdPartyUserId>.<thirdPartyId>}), where
     *   the part after a '.' is a built-in provider id of the SDKs or a thirdPartyId configured in a tenant of the app,
     * - local parts that are not the id of an existing user, or whose user already has an email (the SDKs only
     *   generate this placeholder for users without one).
     */
    private static boolean isPlaceholderEmailOfUserWithoutEmail_Transaction(Main main, Storage storage,
                                                                            TransactionConnection con,
                                                                            AppIdentifier appIdentifier,
                                                                            String email, String emailAsProvided,
                                                                            Set<String> configuredThirdPartyIds)
            throws StorageQueryException {
        if (!email.endsWith(SUPERTOKENS_PLACEHOLDER_EMAIL_DOMAIN)) {
            return false;
        }
        List<String> candidateUserIds = new ArrayList<>();
        candidateUserIds.add(email.substring(0, email.length() - SUPERTOKENS_PLACEHOLDER_EMAIL_DOMAIN.length()));
        if (emailAsProvided != null && email.equals(Utils.normaliseEmail(emailAsProvided))) {
            // user ids are case-sensitive, so also try the local part as the caller sent it
            String trimmed = emailAsProvided.trim();
            String localPartAsProvided = trimmed.substring(0,
                    trimmed.length() - SUPERTOKENS_PLACEHOLDER_EMAIL_DOMAIN.length());
            if (!candidateUserIds.contains(localPartAsProvided)) {
                candidateUserIds.add(localPartAsProvided);
            }
        }

        AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);
        List<AuthRecipeUserInfo> matchedUsers = new ArrayList<>();
        for (String candidate : candidateUserIds) {
            if (candidate.isEmpty() || hasThirdPartyPlaceholderShape(candidate, configuredThirdPartyIds)) {
                // third-party placeholders are never auto-verified
                return false;
            }
            AuthRecipeUserInfo userBySuperTokensId = authRecipeStorage.getPrimaryUserById_Transaction(appIdentifier,
                    con, candidate);
            if (userBySuperTokensId != null) {
                matchedUsers.add(userBySuperTokensId);
            }
            // read through the opt-out: with disable_user_id_mapping on, external ids aren't resolved here either
            io.supertokens.pluginInterface.useridmapping.UserIdMapping mapping =
                    io.supertokens.useridmapping.UserIdMapping.getUserIdMapping(main, con, appIdentifier, storage,
                            candidate, UserIdType.EXTERNAL);
            if (mapping != null) {
                AuthRecipeUserInfo userByExternalId = authRecipeStorage.getPrimaryUserById_Transaction(
                        appIdentifier, con, mapping.superTokensUserId);
                if (userByExternalId != null) {
                    matchedUsers.add(userByExternalId);
                }
            }
        }
        if (matchedUsers.isEmpty()) {
            return false;
        }
        // Every user the local part refers to must be without any email, as the SDKs only generate this placeholder
        // for such users; otherwise fail closed.
        for (AuthRecipeUserInfo user : matchedUsers) {
            for (LoginMethod loginMethod : user.loginMethods) {
                if (loginMethod.email != null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean mayHaveThirdPartyPlaceholderShape(String email) {
        return email.endsWith(SUPERTOKENS_PLACEHOLDER_EMAIL_DOMAIN) &&
                email.substring(0, email.length() - SUPERTOKENS_PLACEHOLDER_EMAIL_DOMAIN.length()).contains(".");
    }

    private static Set<String> getConfiguredThirdPartyIdsLowerCase(AppIdentifier appIdentifier, Main main) {
        Set<String> result = new HashSet<>();
        // In-memory snapshot of the tenant configs (no DB read or refresh on the sign-up path).
        for (TenantConfig tenantConfig : MultitenancyHelper.getInstance(main).getAllTenants()) {
            if (!tenantConfig.tenantIdentifier.toAppIdentifier().equals(appIdentifier)
                    || tenantConfig.thirdPartyConfig == null) {
                continue;
            }
            for (ThirdPartyConfig.Provider provider : tenantConfig.thirdPartyConfig.providers) {
                if (provider != null && provider.thirdPartyId != null) {
                    result.add(provider.thirdPartyId.toLowerCase());
                }
            }
        }
        return result;
    }

    /**
     * True if the local part looks like {@code <thirdPartyUserId>.<thirdPartyId>}: the text after some '.' starts
     * with a built-in provider id prefix of the SDKs, or equals a thirdPartyId configured in a tenant of the app.
     * Compared case-insensitively, since the email is lower-cased on sign-up.
     */
    private static boolean hasThirdPartyPlaceholderShape(String localPart, Set<String> configuredThirdPartyIds) {
        int dot = localPart.indexOf('.');
        while (dot >= 0) {
            String suffix = localPart.substring(dot + 1).toLowerCase();
            if (configuredThirdPartyIds.contains(suffix)) {
                return true;
            }
            for (String prefix : BUILT_IN_THIRD_PARTY_ID_PREFIXES) {
                if (suffix.startsWith(prefix)) {
                    return true;
                }
            }
            dot = localPart.indexOf('.', dot + 1);
        }
        return false;
    }

    @TestOnly
    public static ImportUserResponse importUserWithPasswordHash(Main main, @Nonnull String email,
                                                                @Nonnull String passwordHash, @Nullable
                                                                CoreConfig.PASSWORD_HASHING_ALG hashingAlgorithm)
            throws StorageQueryException, StorageTransactionLogicException, UnsupportedPasswordHashingFormatException {
        try {
            Storage storage = StorageLayer.getStorage(main);

            return importUserWithPasswordHash(
                    ResourceDistributor.getAppForTesting(), storage, main, email,
                    passwordHash, hashingAlgorithm);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static ImportUserResponse importUserWithPasswordHash(TenantIdentifier tenantIdentifier, Storage storage,
                                                                Main main, @Nonnull String email,
                                                                @Nonnull String passwordHash, @Nullable
                                                                CoreConfig.PASSWORD_HASHING_ALG hashingAlgorithm)
            throws StorageQueryException, StorageTransactionLogicException, UnsupportedPasswordHashingFormatException,
            TenantOrAppNotFoundException, BadPermissionException {

        TenantConfig config = Multitenancy.getTenantInfo(main, tenantIdentifier);
        if (config == null) {
            throw new TenantOrAppNotFoundException(tenantIdentifier);
        }

        PasswordHashingUtils.assertSuperTokensSupportInputPasswordHashFormat(
                tenantIdentifier.toAppIdentifier(), main,
                passwordHash, hashingAlgorithm);

        EmailPasswordSQLStorage epStorage = StorageUtils.getEmailPasswordStorage(storage);
        ImportUserResponse response = null;

        try {
            long timeJoined = System.currentTimeMillis();
            response = createUserWithPasswordHash(tenantIdentifier, storage, main, email, passwordHash, timeJoined);
        } catch (DuplicateEmailException e) {
            AuthRecipeUserInfo[] allUsers = epStorage.listPrimaryUsersByEmail(tenantIdentifier, email);
            AuthRecipeUserInfo userInfoToBeUpdated = null;
            LoginMethod loginMethod = null;
            for (AuthRecipeUserInfo currUser : allUsers) {
                for (LoginMethod currLM : currUser.loginMethods) {
                    if (currLM.email.equals(email) && currLM.recipeId == RECIPE_ID.EMAIL_PASSWORD && currLM.tenantIds.contains(tenantIdentifier.getTenantId())) {
                        userInfoToBeUpdated = currUser;
                        loginMethod = currLM;
                        break;
                    }
                }
            }

            if (userInfoToBeUpdated != null) {
                LoginMethod finalLoginMethod = loginMethod;
                epStorage.startTransaction(con -> {
                    epStorage.updateUsersPassword_Transaction(tenantIdentifier.toAppIdentifier(), con,
                            finalLoginMethod.getSupertokensUserId(), passwordHash);
                    // reset tokens issued before the import were meant to replace the previous password
                    epStorage.deleteAllPasswordResetTokensForUser_Transaction(tenantIdentifier.toAppIdentifier(),
                            con, finalLoginMethod.getSupertokensUserId());
                    return null;
                });
                response = new ImportUserResponse(true, userInfoToBeUpdated);
            }
        }
        return response;
    }

    // The transaction opened directly below (the duplicate-email password update) is a non-count-affecting
    // mutation and remains on the @UnauditedTransaction allowlist (PLAN-012 backlog). The user *import* path,
    // by contrast, now goes through startAuditedTransaction and emits its user_import event atomically.
    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static ImportUserResponse createUserWithPasswordHash(TenantIdentifier tenantIdentifier, Storage storage,
            Main main,
            @Nonnull String email,
            @Nonnull String passwordHash, long timeJoined)
            throws StorageQueryException, DuplicateEmailException, TenantOrAppNotFoundException,
            StorageTransactionLogicException {
        EmailPasswordSQLStorage epStorage = StorageUtils.getEmailPasswordStorage(storage);
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();
        while (true) {
            String userId = IdGenerator.generate(appIdentifier, main);
            try {
                // Create the user and emit its user_creation event atomically on the same connection; the user-id
                // retry loop on DuplicateUserIdException stays outside the transaction.
                AuthRecipeUserInfo userInfo = auditStorage.startAuditedTransaction(appIdentifier, con -> {
                    try {
                        AuthRecipeUserInfo user = epStorage.signUp_Transaction(tenantIdentifier, con, userId, email,
                                passwordHash, timeJoined);
                        // This is the CDI import-with-password-hash path, not an interactive sign-up: emit
                        // user_import (like bulk import) rather than user_creation, so the imported user counts
                        // toward user totals but is excluded from the last-active rollup / MAU fold.
                        AuditLogEvent event = LifecycleAuditEvent.forUserImport(appIdentifier,
                                user.getSupertokensUserId(), tenantIdentifier.getTenantId(), timeJoined);
                        return new AuditedResult<>(user, event);
                    } catch (DuplicateUserIdException | DuplicateEmailException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                });
                return new ImportUserResponse(false, userInfo);
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof DuplicateUserIdException) {
                    // we retry with a new userId
                    continue;
                } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                } else if (!(e.actualException instanceof DuplicateEmailException)) {
                    throw new StorageQueryException(e.actualException);
                }
                // DuplicateEmailException: an email-password user with this email already exists in the tenant.
                if (epStorage instanceof BulkImportStorage) {
                    throw (DuplicateEmailException) e.actualException;
                }
                AuthRecipeUserInfo[] allUsers = epStorage.listPrimaryUsersByEmail(tenantIdentifier, email);
                AuthRecipeUserInfo userInfoToBeUpdated = null;
                LoginMethod loginMethod = null;
                for (AuthRecipeUserInfo currUser : allUsers) {
                    for (LoginMethod currLM : currUser.loginMethods) {
                        if (currLM.email.equals(email) && currLM.recipeId == RECIPE_ID.EMAIL_PASSWORD &&
                                currLM.tenantIds.contains(tenantIdentifier.getTenantId())) {
                            userInfoToBeUpdated = currUser;
                            loginMethod = currLM;
                            break;
                        }
                    }
                }

                if (userInfoToBeUpdated != null) {
                    LoginMethod finalLoginMethod = loginMethod;
                    epStorage.startTransaction(con -> {
                        epStorage.updateUsersPassword_Transaction(tenantIdentifier.toAppIdentifier(), con,
                                finalLoginMethod.getSupertokensUserId(), passwordHash);
                        // reset tokens issued before the import were meant to replace the previous password
                        epStorage.deleteAllPasswordResetTokensForUser_Transaction(tenantIdentifier.toAppIdentifier(),
                                con, finalLoginMethod.getSupertokensUserId());
                        return null;
                    });
                    return new ImportUserResponse(true, userInfoToBeUpdated);
                }
                // No matching user to update (e.g. the duplicate is on another tenant): retry the create loop,
                // matching the original behaviour.
            }
        }
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static void createMultipleUsersWithPasswordHash(Storage storage,
                                                           List<EmailPasswordImportUser> usersToImport)
            throws StorageQueryException, TenantOrAppNotFoundException, StorageTransactionLogicException {

            EmailPasswordSQLStorage epStorage = StorageUtils.getEmailPasswordStorage(storage);
            epStorage.startTransaction(con -> {
                epStorage.signUpMultipleViaBulkImport_Transaction(con, usersToImport);
                return null;
            });
    }

    @TestOnly
    public static ImportUserResponse importUserWithPasswordHash(Main main, @Nonnull String email,
                                                                @Nonnull String passwordHash)
            throws StorageQueryException, StorageTransactionLogicException, UnsupportedPasswordHashingFormatException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return importUserWithPasswordHash(
                    ResourceDistributor.getAppForTesting(), storage,
                    main, email, passwordHash, null);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static AuthRecipeUserInfo signIn(Main main, @Nonnull String email,
                                            @Nonnull String password)
            throws StorageQueryException, WrongCredentialsException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return signIn(ResourceDistributor.getAppForTesting(), storage,
                    main, email, password);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    public static AuthRecipeUserInfo signIn(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                            @Nonnull String email,
                                            @Nonnull String password)
            throws StorageQueryException, WrongCredentialsException, TenantOrAppNotFoundException,
            BadPermissionException {

        TenantConfig config = Multitenancy.getTenantInfo(main, tenantIdentifier);
        if (config == null) {
            throw new TenantOrAppNotFoundException(tenantIdentifier);
        }

        AuthRecipeUserInfo[] users = StorageUtils.getEmailPasswordStorage(storage)
                .listPrimaryUsersByEmail(tenantIdentifier, email);

        AuthRecipeUserInfo user = null;
        LoginMethod lM = null;
        for (AuthRecipeUserInfo currUser : users) {
            for (LoginMethod currLM : currUser.loginMethods) {
                if (currLM.recipeId == RECIPE_ID.EMAIL_PASSWORD && currLM.email.equals(email) &&
                        currLM.tenantIds.contains(tenantIdentifier.getTenantId())) {
                    user = currUser;
                    lM = currLM;
                }
            }
        }

        if (user == null) {
            // do the same password verification work as for an existing account
            try {
                PasswordHashing.getInstance(main).verifyPasswordWithDummyHash(tenantIdentifier.toAppIdentifier(),
                        password);
            } catch (Exception ignored) {
            }
            throw new WrongCredentialsException();
        }

        try {
            if (!PasswordHashing.getInstance(main)
                    .verifyPasswordWithHash(tenantIdentifier.toAppIdentifier(), password,
                            lM.passwordHash)) {
                throw new WrongCredentialsException();
            }
        } catch (WrongCredentialsException e) {
            throw e;
        } catch (IllegalStateException e) {
            if (e.getMessage().equals("'firebase_password_hashing_signer_key' cannot be null")) {
                throw e;
            }
            throw new WrongCredentialsException();

        } catch (Exception ignored) {
            throw new WrongCredentialsException();
        }

        AuditLog.emit(main, storage, tenantIdentifier, new AuditLogEvent(
                tenantIdentifier.getAppId(), tenantIdentifier.getTenantId(),
                lM.getSupertokensUserId(), user.getSupertokensUserId(),
                "emailpassword_sign_in", "success", "email", email,
                System.currentTimeMillis(), null));
        return user;
    }

    @TestOnly
    public static String generatePasswordResetTokenBeforeCdi4_0(Main main, String userId)
            throws InvalidKeySpecException, NoSuchAlgorithmException, StorageQueryException, UnknownUserIdException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return generatePasswordResetTokenBeforeCdi4_0(
                    ResourceDistributor.getAppForTesting(), storage,
                    main, userId);
        } catch (TenantOrAppNotFoundException | BadPermissionException | WebserverAPI.BadRequestException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static String generatePasswordResetTokenBeforeCdi4_0WithoutAddingEmail(Main main, String userId)
            throws InvalidKeySpecException, NoSuchAlgorithmException, StorageQueryException, UnknownUserIdException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return generatePasswordResetToken(
                    ResourceDistributor.getAppForTesting(), storage,
                    main, userId, null);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestOnly
    public static String generatePasswordResetToken(Main main, String userId, String email)
            throws InvalidKeySpecException, NoSuchAlgorithmException, StorageQueryException, UnknownUserIdException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return generatePasswordResetToken(
                    ResourceDistributor.getAppForTesting(), storage,
                    main, userId, email);
        } catch (TenantOrAppNotFoundException | BadPermissionException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String generatePasswordResetTokenBeforeCdi4_0(TenantIdentifier tenantIdentifier, Storage storage,
                                                                Main main,
                                                                String userId)
            throws InvalidKeySpecException, NoSuchAlgorithmException, StorageQueryException, UnknownUserIdException,
            TenantOrAppNotFoundException, BadPermissionException, WebserverAPI.BadRequestException {
        AuthRecipeUserInfo user = AuthRecipe.getUserById(tenantIdentifier.toAppIdentifier(), storage, userId);
        if (user == null) {
            throw new UnknownUserIdException();
        }
        if (user.loginMethods.length > 1) {
            throw new WebserverAPI.BadRequestException("Please use CDI version >= 4.0");
        }
        if (user.loginMethods[0].email == null ||
                user.loginMethods[0].recipeId != RECIPE_ID.EMAIL_PASSWORD) {
            // this used to be the behaviour of the older CDI version and it was enforced via a fkey constraint
            throw new UnknownUserIdException();
        }
        return generatePasswordResetToken(tenantIdentifier, storage, main, userId, user.loginMethods[0].email);
    }

    public static String generatePasswordResetToken(TenantIdentifier tenantIdentifier, Storage storage, Main main,
                                                    String userId, String email)
            throws InvalidKeySpecException, NoSuchAlgorithmException, StorageQueryException, UnknownUserIdException,
            TenantOrAppNotFoundException, BadPermissionException {

        TenantConfig config = Multitenancy.getTenantInfo(main, tenantIdentifier);
        if (config == null) {
            throw new TenantOrAppNotFoundException(tenantIdentifier);
        }

        AuthRecipeUserInfo tokenUser = email == null ? null
                : AuthRecipe.getUserById(tenantIdentifier.toAppIdentifier(), storage, userId);
        if (tokenUser != null && !isResetTokenEmailStillOnAccount(tokenUser, email)) {
            // Kept issuing (no new status for this API), but the token will be rejected when consumed.
            Logging.warn(main, tenantIdentifier, "Password reset token created for an email that does not belong "
                    + "to any login method of the user; it will be rejected when consumed.");
        }

        while (true) {

            // we first generate a password reset token
            byte[] random = new byte[64];
            byte[] salt = new byte[64];

            new SecureRandom().nextBytes(random);
            new SecureRandom().nextBytes(salt);

            int iterations = 1000;
            String token = Utils
                    .toHex(Utils.pbkdf2(Utils.bytesToString(random).toCharArray(), salt, iterations, 64 * 6));

            // we make it URL safe:
            token = Utils.convertToBase64(token);
            token = token.replace("=", "");
            token = token.replace("/", "");
            token = token.replace("+", "");

            String hashedToken = Utils.hashSHA256(token);

            try {
                StorageUtils.getEmailPasswordStorage(storage).addPasswordResetToken(
                        tenantIdentifier.toAppIdentifier(), new PasswordResetTokenInfo(userId,
                                hashedToken, System.currentTimeMillis() +
                                getPasswordResetTokenLifetime(tenantIdentifier, main), email));
                return token;
            } catch (DuplicatePasswordResetTokenException ignored) {
            }
        }
    }

    @TestOnly
    @Deprecated
    public static String resetPassword(Main main, String token,
                                       String password)
            throws ResetPasswordInvalidTokenException, NoSuchAlgorithmException, StorageQueryException,
            StorageTransactionLogicException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return resetPassword(ResourceDistributor.getAppForTesting(), storage,
                    main, token, password);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Deprecated
    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static String resetPassword(TenantIdentifier tenantIdentifier, Storage storage, Main main, String token,
                                       String password)
            throws ResetPasswordInvalidTokenException, NoSuchAlgorithmException, StorageQueryException,
            StorageTransactionLogicException, TenantOrAppNotFoundException {
        String hashedToken = Utils.hashSHA256(token);
        String hashedPassword = PasswordHashing.getInstance(main)
                .createHashWithSalt(tenantIdentifier.toAppIdentifier(), password);
        EmailPasswordSQLStorage epStorage = StorageUtils.getEmailPasswordStorage(storage);

        PasswordResetTokenInfo resetInfo = epStorage.getPasswordResetTokenInfo(
                tenantIdentifier.toAppIdentifier(), hashedToken);

        if (resetInfo == null) {
            throw new ResetPasswordInvalidTokenException();
        }

        final String userId = resetInfo.userId;
        AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);
        UserLockingStorage lockingStorage = (UserLockingStorage) storage;

        try {
            return epStorage.startTransaction(con -> {

                // Lock the user before reading its tokens, in the same order as updateUsersEmailOrPassword, so a
                // token is either consumed before a credential change or deleted by it.
                try {
                    lockingStorage.lockUser(tenantIdentifier.toAppIdentifier(), con, userId);
                } catch (UserNotFoundForLockingException e) {
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                PasswordResetTokenInfo[] allTokens = epStorage.getAllPasswordResetTokenInfoForUser_Transaction(
                        tenantIdentifier.toAppIdentifier(), con,
                        userId);

                PasswordResetTokenInfo matchedToken = null;
                for (PasswordResetTokenInfo tok : allTokens) {
                    if (tok.token.equals(hashedToken)) {
                        matchedToken = tok;
                        break;
                    }
                }

                if (matchedToken == null) {
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                epStorage.deleteAllPasswordResetTokensForUser_Transaction(tenantIdentifier.toAppIdentifier(),
                        con,
                        userId);

                if (matchedToken.tokenExpiry < System.currentTimeMillis()) {
                    epStorage.commitTransaction(con);
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                if (matchedToken.email != null && !isResetTokenEmailStillOnAccount(
                        authRecipeStorage.getPrimaryUserById_Transaction(tenantIdentifier.toAppIdentifier(), con,
                                userId), matchedToken.email)) {
                    // the email the token was sent to no longer belongs to the account
                    epStorage.commitTransaction(con);
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                epStorage.updateUsersPassword_Transaction(tenantIdentifier.toAppIdentifier(), con, userId,
                        hashedPassword);

                epStorage.commitTransaction(con);
                return userId;
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof ResetPasswordInvalidTokenException) {
                throw (ResetPasswordInvalidTokenException) e.actualException;
            }
            throw e;
        }
    }

    @TestOnly
    public static ConsumeResetPasswordTokenResult consumeResetPasswordToken(Main main, String token)
            throws ResetPasswordInvalidTokenException, NoSuchAlgorithmException, StorageQueryException,
            StorageTransactionLogicException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return consumeResetPasswordToken(ResourceDistributor.getAppForTesting(), storage,
                    token);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    public static class ConsumeResetPasswordTokenResult {
        public String userId;
        public String email;

        public ConsumeResetPasswordTokenResult(String userId, String email) {
            this.userId = userId;
            this.email = email;
        }
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static ConsumeResetPasswordTokenResult consumeResetPasswordToken(
            TenantIdentifier tenantIdentifier, Storage storage, String token)
            throws ResetPasswordInvalidTokenException, NoSuchAlgorithmException, StorageQueryException,
            StorageTransactionLogicException, TenantOrAppNotFoundException {
        String hashedToken = Utils.hashSHA256(token);

        EmailPasswordSQLStorage epStorage = StorageUtils.getEmailPasswordStorage(storage);

        PasswordResetTokenInfo resetInfo = epStorage.getPasswordResetTokenInfo(
                tenantIdentifier.toAppIdentifier(), hashedToken);

        if (resetInfo == null) {
            throw new ResetPasswordInvalidTokenException();
        }

        final String userId = resetInfo.userId;
        AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);
        UserLockingStorage lockingStorage = (UserLockingStorage) storage;

        try {
            return epStorage.startTransaction(con -> {

                // Lock the user before reading its tokens, in the same order as updateUsersEmailOrPassword, so a
                // token is either consumed before a credential change or deleted by it.
                try {
                    lockingStorage.lockUser(tenantIdentifier.toAppIdentifier(), con, userId);
                } catch (UserNotFoundForLockingException e) {
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                PasswordResetTokenInfo[] allTokens = epStorage.getAllPasswordResetTokenInfoForUser_Transaction(
                        tenantIdentifier.toAppIdentifier(), con,
                        userId);

                PasswordResetTokenInfo matchedToken = null;
                for (PasswordResetTokenInfo tok : allTokens) {
                    if (tok.token.equals(hashedToken)) {
                        matchedToken = tok;
                        break;
                    }
                }

                if (matchedToken == null) {
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                epStorage.deleteAllPasswordResetTokensForUser_Transaction(tenantIdentifier.toAppIdentifier(),
                        con,
                        userId);

                if (matchedToken.tokenExpiry < System.currentTimeMillis()) {
                    epStorage.commitTransaction(con);
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                if (matchedToken.email != null && !isResetTokenEmailStillOnAccount(
                        authRecipeStorage.getPrimaryUserById_Transaction(tenantIdentifier.toAppIdentifier(), con,
                                userId), matchedToken.email)) {
                    // the email the token was sent to no longer belongs to the account
                    epStorage.commitTransaction(con);
                    throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                }

                epStorage.commitTransaction(con);
                if (matchedToken.email == null) {
                    // this is possible if the token was generated before migration, and then consumed
                    // after migration
                    // Read on the transaction's own connection: the surrounding startTransaction still holds a
                    // connection from this pool, so borrowing a second one here is the nested same-pool acquisition
                    // (pool-exhaustion) pattern the connection guard flags.
                    AuthRecipeUserInfo user = AuthRecipe.getUserById_Transaction(tenantIdentifier.toAppIdentifier(),
                            con, storage, userId);
                    if (user == null) {
                        throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                    }
                    if (user.loginMethods.length > 1) {
                        throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                    }
                    if (user.loginMethods[0].email == null ||
                            user.loginMethods[0].recipeId != RECIPE_ID.EMAIL_PASSWORD) {
                        throw new StorageTransactionLogicException(new ResetPasswordInvalidTokenException());
                    }
                    return new ConsumeResetPasswordTokenResult(matchedToken.userId, user.loginMethods[0].email);
                }
                return new ConsumeResetPasswordTokenResult(matchedToken.userId, matchedToken.email);
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof ResetPasswordInvalidTokenException) {
                throw (ResetPasswordInvalidTokenException) e.actualException;
            }
            throw e;
        }
    }

    // A reset token is bound to the email it was sent to: that email must still belong to the account. This is
    // checked against every login method of the account, not only the email-password login method with the
    // token's user id, because the SDKs also issue tokens for the primary user id with the email of another
    // linked login method, to add an email-password login method with that email.
    // Tokens issued before an email or password change of the email-password login method are deleted by that
    // change (updateUsersEmailOrPassword).
    private static boolean isResetTokenEmailStillOnAccount(AuthRecipeUserInfo user, String tokenEmail) {
        if (user == null || tokenEmail == null) {
            return false;
        }
        String email = Utils.normaliseEmail(tokenEmail);
        for (LoginMethod lM : user.loginMethods) {
            if (lM.email != null && email.equals(Utils.normaliseEmail(lM.email))) {
                return true;
            }
        }
        return false;
    }

    @TestOnly
    public static void updateUsersEmailOrPassword(Main main,
                                                  @Nonnull String userId, @Nullable String email,
                                                  @Nullable String password)
            throws StorageQueryException, StorageTransactionLogicException,
            UnknownUserIdException, DuplicateEmailException, EmailChangeNotAllowedException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            updateUsersEmailOrPassword(ResourceDistributor.getAppForTesting().toAppIdentifier(), storage,
                    main, userId, email, password);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @UnauditedTransaction(justification = "Legacy unaudited transaction (PLAN-012 backlog); pending conversion to startAuditedTransaction or read-only exemption.")
    public static void updateUsersEmailOrPassword(AppIdentifier appIdentifier, Storage storage, Main main,
                                                  @Nonnull String userId, @Nullable String email,
                                                  @Nullable String password)
            throws StorageQueryException, StorageTransactionLogicException,
            UnknownUserIdException, DuplicateEmailException, TenantOrAppNotFoundException,
            EmailChangeNotAllowedException {
        EmailPasswordSQLStorage epStorage = StorageUtils.getEmailPasswordStorage(storage);
        AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);
        UserLockingStorage lockingStorage = (UserLockingStorage) storage;
        try {
            epStorage.startTransaction(transaction -> {
                try {
                    // Acquire lock on the user to prevent race conditions during email/password update
                    LockedUser lockedUser;
                    try {
                        lockedUser = lockingStorage.lockUser(appIdentifier, transaction, userId);
                    } catch (UserNotFoundForLockingException e) {
                        throw new StorageTransactionLogicException(new UnknownUserIdException());
                    }

                    AuthRecipeUserInfo user = authRecipeStorage.getPrimaryUserById_Transaction(appIdentifier,
                            transaction, userId);

                    if (user == null) {
                        throw new StorageTransactionLogicException(new UnknownUserIdException());
                    }
                    boolean foundEmailPasswordLoginMethod = false;
                    for (LoginMethod lm : user.loginMethods) {
                        if (lm.recipeId == RECIPE_ID.EMAIL_PASSWORD && lm.getSupertokensUserId().equals(userId)) {
                            foundEmailPasswordLoginMethod = true;
                            break;
                        }
                    }
                    if (!foundEmailPasswordLoginMethod) {
                        throw new StorageTransactionLogicException(new UnknownUserIdException());
                    }

                    if (email != null) {
                        try {
                            epStorage.updateUsersEmail_Transaction(appIdentifier, transaction, userId, email);
                        } catch (DuplicateEmailException | EmailChangeNotAllowedException | UnknownUserIdException e) {
                            throw new StorageTransactionLogicException(e);
                        }
                    }

                    if (password != null) {
                        String hashedPassword = PasswordHashing.getInstance(main)
                                .createHashWithSalt(appIdentifier, password);
                        epStorage.updateUsersPassword_Transaction(appIdentifier, transaction, userId,
                                hashedPassword);
                    }

                    if (email != null || password != null) {
                        // Reset tokens issued before the change were sent to the previous email or meant to
                        // replace the previous password; they must not outlive the change.
                        epStorage.deleteAllPasswordResetTokensForUser_Transaction(appIdentifier, transaction,
                                userId);
                    }

                    epStorage.commitTransaction(transaction);
                    return null;
                } catch (TenantOrAppNotFoundException e) {
                    throw new StorageTransactionLogicException(e);
                }
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof UnknownUserIdException) {
                throw (UnknownUserIdException) e.actualException;
            } else if (e.actualException instanceof DuplicateEmailException) {
                throw (DuplicateEmailException) e.actualException;
            } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            } else if (e.actualException instanceof EmailChangeNotAllowedException) {
                throw (EmailChangeNotAllowedException) e.actualException;
            }
            throw e;
        }
    }

    @Deprecated
    @TestOnly
    public static AuthRecipeUserInfo getUserUsingId(Main main, String userId)
            throws StorageQueryException {
        try {
            Storage storage = StorageLayer.getStorage(main);
            return getUserUsingId(ResourceDistributor.getAppForTesting().toAppIdentifier(), storage, userId);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Deprecated
    public static AuthRecipeUserInfo getUserUsingId(AppIdentifier appIdentifier, Storage storage, String userId)
            throws StorageQueryException, TenantOrAppNotFoundException {
        AuthRecipeUserInfo result = StorageUtils.getAuthRecipeStorage(storage)
                .getPrimaryUserById(appIdentifier, userId);
        if (result == null) {
            return null;
        }
        for (LoginMethod lM : result.loginMethods) {
            if (lM.getSupertokensUserId().equals(userId) && lM.recipeId == RECIPE_ID.EMAIL_PASSWORD) {
                return AuthRecipeUserInfo.create(lM.getSupertokensUserId(), result.isPrimaryUser, lM);
            }
        }
        return null;
    }

    @Deprecated
    public static AuthRecipeUserInfo getUserUsingEmail(TenantIdentifier tenantIdentifier, Storage storage,
                                                       String email)
            throws StorageQueryException, TenantOrAppNotFoundException {
        AuthRecipeUserInfo[] users = StorageUtils.getEmailPasswordStorage(storage).listPrimaryUsersByEmail(
                tenantIdentifier, email);
        // filter used based on login method
        for (AuthRecipeUserInfo user : users) {
            for (LoginMethod lM : user.loginMethods) {
                if (lM.email.equals(email) && lM.recipeId == RECIPE_ID.EMAIL_PASSWORD) {
                    return user;
                }
            }
        }
        return null;
    }
}
