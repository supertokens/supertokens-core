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

package io.supertokens.multitenancy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.TestOnly;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.authRecipe.AuthRecipe;
import io.supertokens.cacheInvalidation.CacheInvalidation;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.featureflag.exceptions.FeatureNotEnabledException;
import io.supertokens.migration.MigrationModeTransition;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.MigrationMode;
import io.supertokens.pluginInterface.authRecipe.exceptions.AnotherPrimaryUserWithEmailAlreadyExistsException;
import io.supertokens.pluginInterface.authRecipe.exceptions.AnotherPrimaryUserWithPhoneNumberAlreadyExistsException;
import io.supertokens.pluginInterface.authRecipe.exceptions.AnotherPrimaryUserWithThirdPartyInfoAlreadyExistsException;
import io.supertokens.multitenancy.exception.BadPermissionException;
import io.supertokens.multitenancy.exception.CannotDeleteNullAppIdException;
import io.supertokens.multitenancy.exception.CannotDeleteNullConnectionUriDomainException;
import io.supertokens.multitenancy.exception.CannotDeleteNullTenantException;
import io.supertokens.multitenancy.exception.CannotModifyBaseConfigException;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.authRecipe.sqlStorage.AuthRecipeSQLStorage;
import io.supertokens.pluginInterface.emailpassword.exceptions.DuplicateEmailException;
import io.supertokens.pluginInterface.authRecipe.exceptions.UnknownUserIdException;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.MultitenancyStorage;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.DuplicateClientTypeException;
import io.supertokens.pluginInterface.multitenancy.exceptions.DuplicateTenantException;
import io.supertokens.pluginInterface.multitenancy.exceptions.DuplicateThirdPartyIdException;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.multitenancy.sqlStorage.MultitenancySQLStorage;
import io.supertokens.pluginInterface.passwordless.exception.DuplicatePhoneNumberException;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.pluginInterface.thirdparty.exception.DuplicateThirdPartyUserException;
import io.supertokens.pluginInterface.accountinfo.AccountInfoStorage;
import io.supertokens.pluginInterface.useridmapping.LockedUser;
import io.supertokens.pluginInterface.useridmapping.UserLockingStorage;
import io.supertokens.pluginInterface.useridmapping.UserNotFoundForLockingException;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.thirdparty.InvalidProviderConfigException;
import io.supertokens.thirdparty.ThirdParty;
import io.supertokens.useridmapping.UserIdMapping;
import io.supertokens.useridmapping.UserIdMappingOptOut;
import io.supertokens.auditlog.UnauditedTransaction;
import io.supertokens.auditlog.lifecycle.GroupPresence;
import io.supertokens.auditlog.lifecycle.LifecycleAuditEvent;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditLogEvent;
import io.supertokens.pluginInterface.auditlog.AuditedResult;

public class Multitenancy extends ResourceDistributor.SingletonResource {

    /*
        Permissions for Multitenancy CRUD operations:
            Create or update - Parent and self can perform the operation
            List - Queried from parent -> returns parent + all the children
            Delete - Only parent can delete a child

        `checkPermissionsForCreateOrUpdate` below checks for the create/update API.
        For the list and delete APIs, checks are implemented in their respective API implementations
     */

    public static void checkPermissionsForCreateOrUpdate(Main main, TenantIdentifier sourceTenant,
                                                         TenantIdentifier targetTenant)
            throws BadPermissionException, CannotModifyBaseConfigException, FeatureNotEnabledException,
            TenantOrAppNotFoundException, StorageQueryException, InvalidConfigException,
            InvalidProviderConfigException {

        {
            if (!targetTenant.equals(new TenantIdentifier(null, null, null))) {
                if (Arrays.stream(FeatureFlag.getInstance(main, new AppIdentifier(null, null)).getEnabledFeatures())
                        .noneMatch(ee_features -> ee_features == EE_FEATURES.MULTI_TENANCY)) {
                    throw new FeatureNotEnabledException(EE_FEATURES.MULTI_TENANCY);
                }
            }
        }

        // Then we check for permissions based on sourceTenant
        {
            if (!targetTenant.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID)) {
                // this means that we are creating or updating a tenant and must use the public or same tenant
                // to do this
                if (!sourceTenant.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID)
                        && !sourceTenant.getTenantId().equals(targetTenant.getTenantId())) {
                    throw new BadPermissionException(
                            "You must use the public or same tenant to add/update a tenant");
                }
                if (!sourceTenant.toAppIdentifier().equals(targetTenant.toAppIdentifier())) {
                    throw new BadPermissionException("You must use the same app to create/update a tenant");
                }
            } else if (!targetTenant.getAppId().equals(TenantIdentifier.DEFAULT_APP_ID)) {
                // this means that we are creating a new app for this connectionuridomain and must use the public or
                // same app and public tenant for this
                if (!sourceTenant.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID)
                        || (!sourceTenant.getAppId().equals(TenantIdentifier.DEFAULT_APP_ID) &&
                        !sourceTenant.getAppId().equals(targetTenant.getAppId()))) {
                    throw new BadPermissionException(
                            "You must use the public or same app to add/update an app");
                }
                if (!sourceTenant.getConnectionUriDomain()
                        .equals(targetTenant.getConnectionUriDomain())) {
                    throw new BadPermissionException(
                            "You must use the same connection URI domain to create/update an app");
                }
            } else if (!targetTenant.getConnectionUriDomain()
                    .equals(TenantIdentifier.DEFAULT_CONNECTION_URI)) {
                // this means that we are creating or updating a connectionUriDomain, and must use either the
                // base tenant, or the public app and public tenant of the same connectionUriDomain, to do this.
                // Comparing only the connectionUriDomain string would let a principal scoped to an app under the
                // CUD (e.g. (cud, app, public)) pass as "self" for the CUD's public tenant and rewrite the CUD's
                // config, including its api_keys, which escalates to sibling apps. See GHSA-4rf2-xqvf-8rcx.
                boolean sourceIsBase = sourceTenant.equals(new TenantIdentifier(null, null, null));
                boolean sourceIsSameCudPublic =
                        sourceTenant.getConnectionUriDomain().equals(targetTenant.getConnectionUriDomain())
                                && sourceTenant.getAppId().equals(TenantIdentifier.DEFAULT_APP_ID)
                                && sourceTenant.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID);
                if (!sourceIsBase && !sourceIsSameCudPublic) {
                    throw new BadPermissionException(
                            "You must use the default or same connectionUriDomain to create/update a " +
                                    "connectionUriDomain");
                }
            } else {
                // target is the base tenant (empty connectionUriDomain, public app, public tenant). Only the
                // base tenant itself may create/update it. Otherwise a source scoped to an app or CUD could
                // reach the base tenant by omitting the identifier in the request body (which resolves to the
                // base tenant) and change its configuration, e.g. firstFactors and enabled recipes. Core config
                // is separately refused for the base tenant, so this is not key theft. See GHSA-4rf2-xqvf-8rcx
                // (variant 2).
                if (!sourceTenant.equals(new TenantIdentifier(null, null, null))) {
                    throw new BadPermissionException(
                            "You must use the default tenant to create/update the base tenant");
                }
            }
        }
    }

    private static void validateConfigJsonForInvalidKeys(Main main, JsonObject coreConfig)
            throws InvalidConfigException {
        Set<String> coreFields = CoreConfig.getValidFields();
        Set<String> storageFields = StorageLayer.getBaseStorage(main).getValidFieldsInConfig();

        for (Map.Entry<String, JsonElement> entry : coreConfig.entrySet()) {
            if (!coreFields.contains(entry.getKey()) && !storageFields.contains(entry.getKey())) {
                throw new InvalidConfigException("Invalid config key: " + entry.getKey());
            }
        }
    }

    // Returns the apps whose disable_user_id_mapping the write can turn on, with each database to decide it in; the
    // write must then go through UserIdMappingOptOut.overwriteTenantConfigDisablingUserIdMapping.
    private static List<UserIdMappingOptOut.DisablingTarget> validateTenantConfig(Main main,
                                                                               TenantConfig targetTenantConfig,
                                             boolean shouldPreventProtecterdConfigUpdate,
                                             boolean skipThirdPartyConfigValidation)
            throws IOException, InvalidConfigException, InvalidProviderConfigException, BadPermissionException,
            TenantOrAppNotFoundException, CannotModifyBaseConfigException, StorageQueryException {

        List<UserIdMappingOptOut.DisablingTarget> userIdMappingDisablingTargets = new ArrayList<>();

        // first we don't allow changing of core config for base tenant - since that comes from config.yaml file.
        if (targetTenantConfig.tenantIdentifier.equals(new TenantIdentifier(null, null, null))) {
            if (targetTenantConfig.coreConfig.entrySet().size() > 0) {
                throw new CannotModifyBaseConfigException();
            }
        }

        // Verify that the keys in the coreConfig is valid
        validateConfigJsonForInvalidKeys(main, targetTenantConfig.coreConfig);

        // we check if the core config provided is correct
        {
            if (shouldPreventProtecterdConfigUpdate) {

                JsonObject currentConfig = new JsonObject();
                TenantConfig tenantInfo = getTenantInfo(main, targetTenantConfig.tenantIdentifier);
                if (tenantInfo != null) {
                    currentConfig = tenantInfo.coreConfig;
                }

                for (String s : StorageLayer.getStorage(new TenantIdentifier(null, null, null), main)
                        .getProtectedConfigsFromSuperTokensSaaSUsers()) {
                    if (targetTenantConfig.coreConfig.has(s) &&
                            !targetTenantConfig.coreConfig.get(s).equals(currentConfig.get(s))) {
                        throw new BadPermissionException("Not allowed to modify DB related configs.");
                    }
                }

                for (String s : CoreConfig.PROTECTED_CONFIGS) {
                    if (targetTenantConfig.coreConfig.has(s) &&
                            !targetTenantConfig.coreConfig.get(s).equals(currentConfig.get(s))) {
                        throw new BadPermissionException("Not allowed to modify protected configs.");
                    }
                }
            }

            // Build the tenant list including the target (for config inheritance resolution)
            TenantConfig[] existingTenants = getAllTenants(main);
            boolean updated = false;
            for (int i = 0; i < existingTenants.length; i++) {
                if (existingTenants[i].tenantIdentifier.equals(targetTenantConfig.tenantIdentifier)) {
                    existingTenants[i] = targetTenantConfig;
                    updated = true;
                    break;
                }
            }
            if (!updated) {
                TenantConfig[] oldTenants = existingTenants;
                existingTenants = new TenantConfig[oldTenants.length + 1];
                for (int i = 0; i < oldTenants.length; i++) {
                    existingTenants[i] = oldTenants[i];
                }
                existingTenants[existingTenants.length - 1] = targetTenantConfig;
            }

            TenantIdentifier targetTenantIdentifier = targetTenantConfig.tenantIdentifier;
            boolean hasAffectedDescendants = !targetTenantIdentifier.equals(TenantIdentifier.BASE_TENANT) &&
                    targetTenantIdentifier.getTenantId()
                    .equals(TenantIdentifier.DEFAULT_TENANT_ID) && Arrays.stream(existingTenants).anyMatch(tenant ->
                    !tenant.tenantIdentifier.equals(targetTenantIdentifier) &&
                            inheritsConfigFrom(tenant.tenantIdentifier, targetTenantIdentifier));

            Map<TenantIdentifier, JsonObject> changedConfigs = new HashMap<>();
            if (hasAffectedDescendants) {
                // App and CUD configs are parents in the config hierarchy. Validate the complete prospective state
                // because changing a parent also changes every descendant that inherits from it.
                Map<ResourceDistributor.KeyClass, JsonObject> normalisedConfigs =
                        Config.getNormalisedConfigsForAllTenants(
                                existingTenants,
                                Config.getBaseConfigAsJsonObject(main));
                Config.assertAllTenantConfigsAreValid(main, normalisedConfigs, existingTenants);
                for (Map.Entry<ResourceDistributor.KeyClass, JsonObject> entry : normalisedConfigs.entrySet()) {
                    // tenants outside the target's app/CUD keep their effective config
                    if (inheritsConfigFrom(entry.getKey().getTenantIdentifier(), targetTenantIdentifier)) {
                        changedConfigs.put(entry.getKey().getTenantIdentifier(), entry.getValue());
                    }
                }
            } else {
                // A leaf tenant update cannot change another tenant's effective config.
                JsonObject normalisedConfig = Config.getNormalisedConfigForTenant(
                        targetTenantConfig.tenantIdentifier, existingTenants,
                        Config.getBaseConfigAsJsonObject(main));
                Config.assertSingleTenantConfigIsValid(main, targetTenantConfig.tenantIdentifier,
                        normalisedConfig, targetTenantConfig);
                changedConfigs.put(targetTenantConfig.tenantIdentifier, normalisedConfig);
            }

            userIdMappingDisablingTargets = assertNoUserIdMappingsWhereMappingGetsDisabled(main,
                    targetTenantIdentifier, changedConfigs);
        }

        // Validate migration_mode state-machine transitions. We only enforce this when the
        // proposed coreConfig actually carries a migration_mode entry — if it's absent, the
        // existing value persists unchanged (no transition). The expensive backfill-pending
        // probe inside MigrationModeTransition only runs for transitions whose target is MIGRATED.
        //
        // Freshly created CUDs/tenants (no existing tenantInfo) are exempt: there is no prior
        // mode to transition from, so they may be created with whatever migration_mode they
        // declare. The state-machine rules only constrain updates to an already-existing tenant.
        if (targetTenantConfig.coreConfig.has("migration_mode")) {
            TenantConfig tenantInfo = getTenantInfo(main, targetTenantConfig.tenantIdentifier);
            if (tenantInfo != null) {
                MigrationMode oldMode = parseMigrationModeOrDefault(tenantInfo.coreConfig);
                MigrationMode newMode = parseMigrationModeOrDefault(targetTenantConfig.coreConfig);
                MigrationModeTransition.validate(main,
                        targetTenantConfig.tenantIdentifier.toAppIdentifier(),
                        oldMode, newMode);
            }
        }

        // validate third party config
        if (!skipThirdPartyConfigValidation) {
            ThirdParty.verifyThirdPartyProvidersArray(targetTenantConfig.thirdPartyConfig.providers);
        }
        return userIdMappingDisablingTargets;
    }

    // Whether the tenant is the target or one of its descendants in the config hierarchy (the target being an app's
    // or CUD's public tenant).
    private static boolean inheritsConfigFrom(TenantIdentifier tenant, TenantIdentifier target) {
        return tenant.getConnectionUriDomain().equals(target.getConnectionUriDomain()) &&
                (target.getAppId().equals(TenantIdentifier.DEFAULT_APP_ID) ||
                        tenant.getAppId().equals(target.getAppId()));
    }

    // disable_user_id_mapping hides existing mappings, so it can only be on for an app whose databases have none.
    // The check runs against the database each prospective config selects, not the one currently loaded, so it
    // also covers an app that moves to another database while the flag is on. An app that already has the flag on
    // isn't re-checked on databases it already uses (also when a new tenant joins one): they were checked when the
    // flag was turned on, and mapping creation is rejected since then. An app being created has no mappings yet.
    // With disable_user_id_mapping_force on, nothing is checked: existing mappings are ignored.
    //
    // This check is a fast, lock-free answer for the config API, from this core's loaded config. The returned
    // targets are what the write decides again under locks, from the stored config (see
    // UserIdMappingOptOut.overwriteTenantConfigDisablingUserIdMapping): every app whose flag the write can change,
    // which is every app inheriting from the written row when that is an app's or a connection uri domain's public
    // tenant, and any app moving to a database it doesn't use yet. Any other write, such as one to a tenant that
    // isn't public, can't turn the flag on anywhere, and takes the plain write path.
    private static List<UserIdMappingOptOut.DisablingTarget> assertNoUserIdMappingsWhereMappingGetsDisabled(
            Main main, TenantIdentifier targetTenantIdentifier, Map<TenantIdentifier, JsonObject> configs)
            throws InvalidConfigException, StorageQueryException {
        List<UserIdMappingOptOut.DisablingTarget> targets = new ArrayList<>();
        // one pass over the loaded storages: user pools per app, and a loaded storage per user pool
        Map<TenantIdentifier, String> loadedTenantUserPools = new HashMap<>();
        Map<AppIdentifier, Set<String>> appUserPools = new HashMap<>();
        Map<String, Storage> loadedStorages = new HashMap<>();
        for (Map.Entry<ResourceDistributor.KeyClass, ResourceDistributor.SingletonResource> resource : main
                .getResourceDistributor().getAllResourcesWithResourceKey(StorageLayer.RESOURCE_KEY).entrySet()) {
            Storage storage = ((StorageLayer) resource.getValue()).getUnderlyingStorage();
            TenantIdentifier tenantIdentifier = resource.getKey().getTenantIdentifier();
            loadedTenantUserPools.put(tenantIdentifier, storage.getUserPoolId());
            appUserPools.computeIfAbsent(tenantIdentifier.toAppIdentifier(), k -> new HashSet<>())
                    .add(storage.getUserPoolId());
            loadedStorages.putIfAbsent(storage.getUserPoolId(), storage);
        }
        // the base tenant's core config can't be changed, so writing it changes no app's flag
        boolean writesAPublicTenantRow = !targetTenantIdentifier.equals(TenantIdentifier.BASE_TENANT)
                && targetTenantIdentifier.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID);

        Set<String> checked = new HashSet<>();
        for (Map.Entry<TenantIdentifier, JsonObject> entry : configs.entrySet()) {
            TenantIdentifier tenantIdentifier = entry.getKey();
            AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();
            Set<String> currentUserPools = appUserPools.get(appIdentifier);
            if (currentUserPools == null) {
                continue; // the app is being created, so its databases have no mappings for it
            }
            String userPoolId = StorageLayer.getNewStorageInstance(main, entry.getValue(), tenantIdentifier, true)
                    .getUserPoolId();
            if (!checked.add(appIdentifier.getConnectionUriDomain() + "|" + appIdentifier.getAppId() + "|"
                    + userPoolId)) {
                continue;
            }
            boolean usesDatabaseAlready = currentUserPools.contains(userPoolId);
            Storage storage = loadedStorages.get(userPoolId);
            if (writesAPublicTenantRow || !usesDatabaseAlready) {
                targets.add(new UserIdMappingOptOut.DisablingTarget(appIdentifier, storage, usesDatabaseAlready));
            }

            JsonElement disabled = entry.getValue().get("disable_user_id_mapping");
            if (disabled == null || disabled.isJsonNull() || !disabled.getAsBoolean()) {
                continue;
            }
            JsonElement forced = entry.getValue().get("disable_user_id_mapping_force");
            if (forced != null && !forced.isJsonNull() && forced.getAsBoolean()) {
                continue;
            }
            boolean alreadyDisabled = UserIdMapping.isUserIdMappingDisabled(main, appIdentifier);
            // Turning force off is checked like turning the flag on: the app must not have mappings either way.
            boolean forceGetsTurnedOff = alreadyDisabled && UserIdMappingOptOut.isForced(main, appIdentifier);
            if (alreadyDisabled && !forceGetsTurnedOff && usesDatabaseAlready) {
                continue;
            }
            if (storage == null) {
                // Checking a database this core has not loaded would mean initialising it here.
                if (!loadedTenantUserPools.containsKey(tenantIdentifier)) {
                    throw new InvalidConfigException("disable_user_id_mapping cannot be on while a tenant is added "
                            + "on a database that is not loaded yet: turn disable_user_id_mapping off for the app, "
                            + "add the tenant, then turn it back on");
                }
                throw new InvalidConfigException(UserIdMapping.DATABASE_NOT_LOADED_MESSAGE);
            }
            if (StorageUtils.getUserIdMappingStorage(storage).hasUserIdMappings(appIdentifier)) {
                throw new InvalidConfigException(forceGetsTurnedOff
                        ? UserIdMapping.CANNOT_TURN_OFF_FORCE_WITH_MAPPINGS_MESSAGE
                        : alreadyDisabled
                        ? UserIdMapping.NEW_DATABASE_HAS_MAPPINGS_MESSAGE
                        : UserIdMapping.CANNOT_DISABLE_WITH_MAPPINGS_MESSAGE);
            }
        }
        return targets;
    }

    /**
     * Extracts migration_mode from a coreConfig JSON, defaulting to LEGACY when absent or
     * unparseable. Mirrors the read-side coercion in PostgreSQLConfig.getMigrationMode so the
     * transition validator agrees with the runtime parser.
     */
    private static MigrationMode parseMigrationModeOrDefault(JsonObject coreConfig) {
        if (coreConfig == null || !coreConfig.has("migration_mode")) {
            return MigrationMode.LEGACY;
        }
        try {
            return MigrationMode.valueOf(coreConfig.get("migration_mode").getAsString().toUpperCase());
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            return MigrationMode.LEGACY;
        }
    }

    @TestOnly
    public static boolean addNewOrUpdateAppOrTenant(Main main, TenantIdentifier sourceTenant, TenantConfig newTenant)
            throws CannotModifyBaseConfigException, BadPermissionException,
            StorageQueryException, FeatureNotEnabledException, IOException, InvalidConfigException,
            InvalidProviderConfigException, TenantOrAppNotFoundException {
        checkPermissionsForCreateOrUpdate(main, sourceTenant, newTenant.tenantIdentifier);
        return addNewOrUpdateAppOrTenant(main, newTenant, false);
    }

    @TestOnly
    public static boolean addNewOrUpdateAppOrTenant(Main main, TenantConfig newTenant,
                                                    boolean shouldPreventDbConfigUpdate)
            throws InvalidProviderConfigException, StorageQueryException, FeatureNotEnabledException,
            TenantOrAppNotFoundException, IOException, InvalidConfigException, CannotModifyBaseConfigException,
            BadPermissionException {
        return addNewOrUpdateAppOrTenant(main, newTenant, shouldPreventDbConfigUpdate, false, true);
    }


    public static boolean addNewOrUpdateAppOrTenant(Main main, TenantConfig newTenant,
                                                    boolean shouldPreventProtectedConfigUpdate,
                                                    boolean skipThirdPartyConfigValidation,
                                                    boolean forceReloadResources)
            throws CannotModifyBaseConfigException, BadPermissionException,
            StorageQueryException, FeatureNotEnabledException, IOException, InvalidConfigException,
            InvalidProviderConfigException, TenantOrAppNotFoundException {

        if (StorageLayer.getBaseStorage(main).getType() != STORAGE_TYPE.SQL) {
            if (newTenant.tenantIdentifier.equals(TenantIdentifier.BASE_TENANT)) {
                return true;
            } else {
                throw new UnsupportedOperationException();
            }
        }

        // TODO: adding a new tenant is not thread safe here - for example, one can add a new connectionuridomain
        //  such that they both point to the same user pool ID by trying to add them in parallel. This is not such
        //  a big issue at the moment, but we want to solve this by taking appropriate database locks on
        //  connectionuridomain, appid and tenantid.

        List<UserIdMappingOptOut.DisablingTarget> userIdMappingDisablingTargets = validateTenantConfig(main,
                newTenant, shouldPreventProtectedConfigUpdate, skipThirdPartyConfigValidation);

        boolean creationInSharedDbSucceeded = false;
        List<TenantIdentifier> tenantsThatChanged = new ArrayList<>();
        try {
            createTenantInBaseStorage(main, newTenant);
            creationInSharedDbSucceeded = true;
            // Use the fast refresh path that skips the expensive normalized config diff.
            // We know exactly which tenant changed — it's the one we just created.
            // This incrementally loads config + storage for just the new tenant.
            tenantsThatChanged = MultitenancyHelper.getInstance(main)
                    .refreshAfterKnownTenantChange(newTenant.tenantIdentifier);
            try {
                ((MultitenancyStorage) StorageLayer.getStorage(newTenant.tenantIdentifier, main))
                        .addTenantIdInTargetStorage(newTenant.tenantIdentifier);
            } catch (TenantOrAppNotFoundException e) {
                // it should never come here, since we just added the tenant above.. but just in case.
                return addNewOrUpdateAppOrTenant(main, newTenant, shouldPreventProtectedConfigUpdate,
                        skipThirdPartyConfigValidation, forceReloadResources);
            }
            publishTenantIsInItsOwnStorage(main, newTenant.tenantIdentifier);
            return true;
        } catch (DuplicateTenantException e) {
            if (!creationInSharedDbSucceeded) {
                try {
                    if (userIdMappingDisablingTargets.isEmpty()) {
                        overwriteTenantConfigInBaseStorage(main, newTenant);
                    } else {
                        UserIdMappingOptOut.overwriteTenantConfigDisablingUserIdMapping(main, newTenant,
                                userIdMappingDisablingTargets);
                    }
                    // Use the fast refresh path for the update case as well.
                    tenantsThatChanged = MultitenancyHelper.getInstance(main)
                            .refreshAfterKnownTenantChange(newTenant.tenantIdentifier);

                    // we do this extra step cause if previously an attempt to add a tenant failed midway,
                    // such that the main tenant was added in the user pool, but did not get created
                    // in the tenant specific db (cause it's not happening in a transaction), then we
                    // do this to make it consistent.
                    ((MultitenancyStorage) StorageLayer.getStorage(newTenant.tenantIdentifier, main))
                            .addTenantIdInTargetStorage(newTenant.tenantIdentifier);
                    // it comes here only if the tenant was missing from its own storage until now (otherwise the
                    // line above throws DuplicateTenantException)
                    publishTenantIsInItsOwnStorage(main, newTenant.tenantIdentifier);
                    return false;
                } catch (TenantOrAppNotFoundException ex) {
                    // this can happen cause of a race condition if the tenant was deleted in the middle
                    // of it being recreated.
                    return addNewOrUpdateAppOrTenant(main, newTenant, shouldPreventProtectedConfigUpdate,
                            skipThirdPartyConfigValidation, forceReloadResources);
                } catch (DuplicateTenantException ex) {
                    // we treat this as a success
                    return false;
                } catch (DuplicateThirdPartyIdException overWriteException) {
                    throw new InvalidProviderConfigException(
                            "Duplicate ThirdPartyId was specified in the providers list.");
                } catch (DuplicateClientTypeException overWriteException) {
                    throw new InvalidProviderConfigException("Duplicate clientType was specified in the clients list.");
                }
            } else {
                // we ignore this since it should technically never come here cause it means that the
                // creation in the shared db succeeded, but not in the tenant specific db
                // but if it ever does come here, it doesn't really matter anyway.
                publishTenantIsInItsOwnStorage(main, newTenant.tenantIdentifier);
                return true;
            }
        } catch (DuplicateThirdPartyIdException e) {
            throw new InvalidProviderConfigException("Duplicate ThirdPartyId was specified in the providers list.");
        } catch (DuplicateClientTypeException e) {
            throw new InvalidProviderConfigException("Duplicate clientType was specified in the clients list.");
        } finally {
            if (forceReloadResources) {
                // Config + storage are already loaded by refreshAfterKnownTenantChange.
                // Only load the remaining resources here (feature flags, signing keys, cronjobs).
                MultitenancyHelper.getInstance(main).incrementalReloadResources(tenantsThatChanged);
            }
        }
    }

    // The base storage writes of a tenant, app or connection URI domain. An update or a delete runs in its own
    // transaction together with the message that tells the other core instances sharing the base database to
    // reload the tenant list. A create does not carry the message: a new tenant is usable only once it is in its
    // own storage too, which is a second write, so the message follows that one (publishTenantIsInItsOwnStorage).

    private static final String TENANT_CONFIG_WRITE_NOT_AUDITED = "tenant config writes are not audit events; the "
            + "transaction carries the message telling the other core instances to reload the tenant configs.";

    private static final String TENANT_CREATE_NOT_AUDITED = "tenant config writes are not audit events.";

    private static final String TENANT_MESSAGE_NOT_AUDITED = "no data is written; the transaction only carries the "
            + "message telling the other core instances to reload the tenant configs.";

    // Tells the other core instances of a new tenant or app once it is in its own storage. A message sent with the
    // base storage write would reach them before that: they would load an app whose signing keys cannot be created
    // yet (the keys refer to the app's row in its own storage), and for a tenant on a new database they would all
    // initialise that database at the same time as this instance. If the message cannot be sent, the tenant is
    // still created; the others then find it at their next periodic refresh.
    private static void publishTenantIsInItsOwnStorage(Main main, TenantIdentifier created) {
        if (!CacheInvalidation.isEnabled(main)) {
            return;
        }
        MultitenancySQLStorage base = (MultitenancySQLStorage) StorageLayer.getMultitenancyStorage(main);
        try {
            ((ActivityLogSQLStorage) base).startAuditedTransaction(created.toAppIdentifier(), con -> {
                CacheInvalidation.publishTenantConfigChange_Transaction(main, base, con, created);
                return AuditedResult.withoutAudit(null, TENANT_MESSAGE_NOT_AUDITED);
            });
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            Logging.error(main, created, "Could not tell the other core instances of the new tenant; they will find "
                    + "it at their next periodic refresh: " + e.getMessage(), false, e);
        }
    }

    private static void createTenantInBaseStorage(Main main, TenantConfig newTenant)
            throws DuplicateTenantException, DuplicateThirdPartyIdException, DuplicateClientTypeException,
            StorageQueryException {
        MultitenancySQLStorage base = (MultitenancySQLStorage) StorageLayer.getMultitenancyStorage(main);
        try {
            ((ActivityLogSQLStorage) base).startAuditedTransaction(newTenant.tenantIdentifier.toAppIdentifier(),
                    con -> {
                        try {
                            base.createTenant_Transaction(con, newTenant);
                        } catch (DuplicateTenantException | DuplicateThirdPartyIdException |
                                 DuplicateClientTypeException e) {
                            throw new StorageTransactionLogicException(e);
                        }
                        return AuditedResult.withoutAudit(null, TENANT_CREATE_NOT_AUDITED);
                    });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof DuplicateTenantException) {
                throw (DuplicateTenantException) e.actualException;
            }
            if (e.actualException instanceof DuplicateThirdPartyIdException) {
                throw (DuplicateThirdPartyIdException) e.actualException;
            }
            if (e.actualException instanceof DuplicateClientTypeException) {
                throw (DuplicateClientTypeException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
    }

    private static void overwriteTenantConfigInBaseStorage(Main main, TenantConfig newTenant)
            throws TenantOrAppNotFoundException, DuplicateThirdPartyIdException, DuplicateClientTypeException,
            StorageQueryException {
        MultitenancySQLStorage base = (MultitenancySQLStorage) StorageLayer.getMultitenancyStorage(main);
        try {
            ((ActivityLogSQLStorage) base).startAuditedTransaction(newTenant.tenantIdentifier.toAppIdentifier(),
                    con -> {
                        try {
                            base.overwriteTenantConfig_Transaction(con, newTenant);
                        } catch (TenantOrAppNotFoundException | DuplicateThirdPartyIdException |
                                 DuplicateClientTypeException e) {
                            // wrapped so that every storage hands it back unchanged (the in-memory one turns a
                            // TenantOrAppNotFoundException that escapes a transaction into a StorageQueryException)
                            throw new StorageTransactionLogicException(e);
                        }
                        CacheInvalidation.publishTenantConfigChange_Transaction(main, base, con,
                                newTenant.tenantIdentifier);
                        return AuditedResult.withoutAudit(null, TENANT_CONFIG_WRITE_NOT_AUDITED);
                    });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            }
            if (e.actualException instanceof DuplicateThirdPartyIdException) {
                throw (DuplicateThirdPartyIdException) e.actualException;
            }
            if (e.actualException instanceof DuplicateClientTypeException) {
                throw (DuplicateClientTypeException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
    }

    private interface BaseStorageDelete {
        boolean delete(MultitenancySQLStorage base, TransactionConnection con) throws StorageQueryException;
    }

    private static boolean deleteInBaseStorage(Main main, TenantIdentifier deleted, BaseStorageDelete delete)
            throws StorageQueryException {
        MultitenancySQLStorage base = (MultitenancySQLStorage) StorageLayer.getMultitenancyStorage(main);
        try {
            return ((ActivityLogSQLStorage) base).startAuditedTransaction(deleted.toAppIdentifier(), con -> {
                boolean didExist = delete.delete(base, con);
                CacheInvalidation.publishTenantConfigChange_Transaction(main, base, con, deleted);
                return AuditedResult.withoutAudit(didExist, TENANT_CONFIG_WRITE_NOT_AUDITED);
            });
        } catch (StorageTransactionLogicException e) {
            throw new StorageQueryException(e.actualException);
        }
    }

    public static boolean deleteTenant(TenantIdentifier tenantIdentifier, Main main)
            throws TenantOrAppNotFoundException, CannotDeleteNullTenantException, StorageQueryException {
        if (tenantIdentifier.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID)) {
            throw new CannotDeleteNullTenantException();
        }
        try {
            ((MultitenancyStorage) StorageLayer.getStorage(tenantIdentifier, main))
                    .deleteTenantIdInTargetStorage(tenantIdentifier);
        } catch (TenantOrAppNotFoundException e) {
            // we ignore this since it may have been that past deletion attempt deleted this successfully,
            // but not from the main table.
        }
        boolean didExist = deleteInBaseStorage(main, tenantIdentifier,
                (base, con) -> base.deleteTenantInfoInBaseStorage_Transaction(con, tenantIdentifier));
        MultitenancyHelper.getInstance(main).refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        return didExist;
    }

    public static boolean deleteApp(AppIdentifier appIdentifier, Main main)
            throws TenantOrAppNotFoundException, CannotDeleteNullAppIdException, BadPermissionException,
            StorageQueryException {
        if (appIdentifier.getAppId().equals(AppIdentifier.DEFAULT_APP_ID)) {
            throw new CannotDeleteNullAppIdException();
        }
        if (getAllTenantsForApp(appIdentifier, main).length > 1) {
            throw new BadPermissionException(
                    "Please delete all tenants except the public tenant for this app before calling the delete API");
        }
        try {
            ((MultitenancyStorage) StorageLayer.getStorage(appIdentifier.getAsPublicTenantIdentifier(), main))
                    .deleteTenantIdInTargetStorage(appIdentifier.getAsPublicTenantIdentifier());
        } catch (TenantOrAppNotFoundException e) {
            // we ignore this since it may have been that past deletion attempt deleted this successfully,
            // but not from the main table.
        }
        boolean didExist = deleteInBaseStorage(main, appIdentifier.getAsPublicTenantIdentifier(),
                (base, con) -> base.deleteAppInfoInBaseStorage_Transaction(con, appIdentifier));
        MultitenancyHelper.getInstance(main).refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        return didExist;
    }

    public static boolean deleteConnectionUriDomain(String connectionUriDomain, Main main)
            throws TenantOrAppNotFoundException, CannotDeleteNullConnectionUriDomainException, BadPermissionException,
            StorageQueryException {
        if (connectionUriDomain == null || connectionUriDomain.equals(TenantIdentifier.DEFAULT_CONNECTION_URI)) {
            throw new CannotDeleteNullConnectionUriDomainException();
        }
        TenantConfig[] tenants = getAllAppsAndTenantsForConnectionUriDomain(connectionUriDomain, main);
        Set<String> uniqueAppIds = new HashSet<>();
        for (TenantConfig t : tenants) {
            uniqueAppIds.add(t.tenantIdentifier.getAppId());
        }

        if (uniqueAppIds.size() > 1) {
            throw new BadPermissionException(
                    "Please delete all apps except the public appID for this connectionUriDomain before calling the " +
                            "delete API.");
        }
        try {
            if (StorageLayer.getStorage(
                    new TenantIdentifier(connectionUriDomain, null, null), main) == StorageLayer.getBaseStorage(main)) {
                // This means that the CUD does not exist, and nothing needs to be done
                return false;
            }

            ((MultitenancyStorage) StorageLayer.getStorage(
                    new TenantIdentifier(connectionUriDomain, null, null), main))
                    .deleteTenantIdInTargetStorage(new TenantIdentifier(connectionUriDomain, null, null));
        } catch (TenantOrAppNotFoundException e) {
            // we ignore this since it may have been that past deletion attempt deleted this successfully,
            // but not from the main table.
        }
        boolean didExist = deleteInBaseStorage(main, new TenantIdentifier(connectionUriDomain, null, null),
                (base, con) -> base.deleteConnectionUriDomainInfoInBaseStorage_Transaction(con, connectionUriDomain));
        MultitenancyHelper.getInstance(main).refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        return didExist;
    }

    public static boolean addUserIdToTenant(Main main, TenantIdentifier tenantIdentifier, Storage storage,
                                            String userId)
            throws TenantOrAppNotFoundException, UnknownUserIdException, StorageQueryException,
            FeatureNotEnabledException, DuplicateEmailException, DuplicatePhoneNumberException,
            DuplicateThirdPartyUserException, AnotherPrimaryUserWithPhoneNumberAlreadyExistsException,
            AnotherPrimaryUserWithEmailAlreadyExistsException,
            AnotherPrimaryUserWithThirdPartyInfoAlreadyExistsException {
        if (Arrays.stream(FeatureFlag.getInstance(main, new AppIdentifier(null, null)).getEnabledFeatures())
                .noneMatch(ee_features -> ee_features == EE_FEATURES.MULTI_TENANCY)) {
            throw new FeatureNotEnabledException(EE_FEATURES.MULTI_TENANCY);
        }

        AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);
        UserLockingStorage userLockingStorage = (UserLockingStorage) storage;
        AccountInfoStorage accountInfoStorage = (AccountInfoStorage) storage;
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();
        long now = System.currentTimeMillis();
        try {
            // startAuditedTransaction owns the commit and writes the tenant_association event on the same
            // connection as the mapping change, so the event cannot be lost relative to the association it
            // records.
            return auditStorage.startAuditedTransaction(appIdentifier, con -> {
                try {
                    // IMPORTANT: Lock the user being added FIRST to serialize with concurrent linking operations.
                    // The locking mechanism automatically locks the primary user too if this user is linked.
                    // This ensures that if the user is being linked concurrently, we either see the linked state
                    // (if linking completed before our lock) or the linking waits for our operation to complete.
                    LockedUser lockedUser = userLockingStorage.lockUser(appIdentifier, con, userId);

                    // Capture the group's tenant-presence before the association (after the lock, so it is a
                    // consistent snapshot): any member id resolves to its group via getPrimaryUserById_Transaction.
                    AuthRecipeUserInfo groupInfo = authRecipeStorage.getPrimaryUserById_Transaction(appIdentifier,
                            con, userId);
                    GroupPresence groupBefore = groupInfo != null
                            ? new GroupPresence(groupInfo.getSupertokensUserId(),
                                    new ArrayList<>(groupInfo.tenantIds))
                            : new GroupPresence(userId, new ArrayList<>());

                    // After locking, check if the user is part of a primary user group (either IS primary or IS linked)
                    // The locking mechanism already locked the primary user if this user is linked.
                    if (lockedUser.getPrimaryUserId() != null) {
                        accountInfoStorage.addTenantIdToPrimaryUser_Transaction(tenantIdentifier, con, lockedUser);
                    }

                    // Add the user to the tenant
                    // Note: user may not be in any tenants yet (CDI 3.0 allows disassociation from all tenants)
                    // This will not happen in CDI >= 4.0 because we will not allow disassociation from all tenants
                    boolean result = ((MultitenancySQLStorage) storage).addUserIdToTenant_Transaction(tenantIdentifier,
                            con, userId);
                    if (!result) {
                        // The user was already in the tenant: no count-affecting mutation, so no event is emitted.
                        return AuditedResult.withoutAudit(false,
                                "User was already associated with the tenant (addUserIdToTenant_Transaction "
                                        + "returned false): a no-op with no count change, so no tenant_association "
                                        + "event is emitted.");
                    }
                    AuditLogEvent event = LifecycleAuditEvent.forTenantAssociation(appIdentifier, userId,
                            groupBefore.primaryOrRecipeUserId, groupBefore, tenantIdentifier.getTenantId(), now);
                    return new AuditedResult<>(true, event);
                } catch (TenantOrAppNotFoundException | UnknownUserIdException | DuplicatePhoneNumberException |
                         DuplicateThirdPartyUserException | DuplicateEmailException |
                         AnotherPrimaryUserWithPhoneNumberAlreadyExistsException |
                         AnotherPrimaryUserWithEmailAlreadyExistsException |
                         AnotherPrimaryUserWithThirdPartyInfoAlreadyExistsException e) {
                    throw new StorageTransactionLogicException(e);
                } catch (UserNotFoundForLockingException e) {
                    // User doesn't exist
                    throw new StorageTransactionLogicException(new UnknownUserIdException());
                }
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof DuplicateEmailException) {
                throw (DuplicateEmailException) e.actualException;
            } else if (e.actualException instanceof DuplicatePhoneNumberException) {
                throw (DuplicatePhoneNumberException) e.actualException;
            } else if (e.actualException instanceof DuplicateThirdPartyUserException) {
                throw (DuplicateThirdPartyUserException) e.actualException;
            } else if (e.actualException instanceof TenantOrAppNotFoundException) {
                throw (TenantOrAppNotFoundException) e.actualException;
            } else if (e.actualException instanceof UnknownUserIdException) {
                throw (UnknownUserIdException) e.actualException;
            } else if (e.actualException instanceof AnotherPrimaryUserWithPhoneNumberAlreadyExistsException) {
                throw (AnotherPrimaryUserWithPhoneNumberAlreadyExistsException) e.actualException;
            } else if (e.actualException instanceof AnotherPrimaryUserWithEmailAlreadyExistsException) {
                throw (AnotherPrimaryUserWithEmailAlreadyExistsException) e.actualException;
            } else if (e.actualException instanceof AnotherPrimaryUserWithThirdPartyInfoAlreadyExistsException) {
                throw (AnotherPrimaryUserWithThirdPartyInfoAlreadyExistsException) e.actualException;
            }
            throw new StorageQueryException(e.actualException);
        }
    }

    public static boolean removeUserIdFromTenant(Main main, TenantIdentifier tenantIdentifier, Storage storage,
                                                 String userId, String externalUserId)
            throws FeatureNotEnabledException, TenantOrAppNotFoundException, StorageQueryException,
            UnknownUserIdException {
        if (Arrays.stream(FeatureFlag.getInstance(main, new AppIdentifier(null, null)).getEnabledFeatures())
                .noneMatch(ee_features -> ee_features == EE_FEATURES.MULTI_TENANCY)) {
            throw new FeatureNotEnabledException(EE_FEATURES.MULTI_TENANCY);
        }

        boolean finalDidExist = false;
        // The non-auth-recipe cleanup is not count-affecting (it removes roles/metadata-style mappings, not an
        // auth user's presence in the tenant), so it stays a separate step outside the audited transaction.
        boolean didExist = AuthRecipe.deleteNonAuthRecipeUser(tenantIdentifier, storage,
                externalUserId == null ? userId : externalUserId);
        finalDidExist = finalDidExist || didExist;
        if (externalUserId != null && UserIdMapping.alsoCleanUpSuperTokensUserId(main,
                tenantIdentifier.toAppIdentifier(), externalUserId, userId)) {
            didExist = AuthRecipe.deleteNonAuthRecipeUser(tenantIdentifier, storage, userId);
            finalDidExist = finalDidExist || didExist;
        }

        AuthRecipeSQLStorage authRecipeStorage = StorageUtils.getAuthRecipeStorage(storage);
        UserLockingStorage userLockingStorage = (UserLockingStorage) storage;
        ActivityLogSQLStorage auditStorage = (ActivityLogSQLStorage) storage;
        MultitenancySQLStorage mtStorage = (MultitenancySQLStorage) storage;
        AppIdentifier appIdentifier = tenantIdentifier.toAppIdentifier();
        long now = System.currentTimeMillis();
        try {
            // startAuditedTransaction owns the commit and writes the tenant_disassociation event on the same
            // connection as the mapping change, so the event cannot be lost relative to the disassociation it
            // records.
            didExist = auditStorage.startAuditedTransaction(appIdentifier, con -> {
                try {
                    // Lock the user first so the before-presence snapshot is consistent with the removal (the same
                    // ordering as addUserIdToTenant). A user that does not exist locks nothing and removes nothing:
                    // a no-op with no count change, so no event is emitted.
                    userLockingStorage.lockUser(appIdentifier, con, userId);
                } catch (UserNotFoundForLockingException e) {
                    // The pre-audit code removed the mapping unconditionally (no lock) and could thus delete a
                    // mapping row for a userId with no user. Relying on the FK invariant that an auth user's
                    // tenant mapping cannot exist without the user row, a userId that cannot be locked has no
                    // mapping to remove, so returning false (nothing removed) is correct and matches
                    // addUserIdToTenant, which also locks the user first.
                    return AuditedResult.withoutAudit(false,
                            "User does not exist, so no mapping was removed: a no-op with no count change, so no "
                                    + "tenant_disassociation event is emitted.");
                }

                // Capture the group's tenant-presence before the disassociation (after the lock, so it is a
                // consistent snapshot): any member id resolves to its group via getPrimaryUserById_Transaction.
                AuthRecipeUserInfo groupInfo = authRecipeStorage.getPrimaryUserById_Transaction(appIdentifier,
                        con, userId);
                GroupPresence groupBefore = groupInfo != null
                        ? new GroupPresence(groupInfo.getSupertokensUserId(),
                                new ArrayList<>(groupInfo.tenantIds))
                        : new GroupPresence(userId, new ArrayList<>());

                boolean removed = mtStorage.removeUserIdFromTenant_Transaction(tenantIdentifier, con, userId);
                if (!removed) {
                    // The user was not associated with the tenant: no count-affecting mutation, so no event.
                    return AuditedResult.withoutAudit(false,
                            "User was not associated with the tenant (removeUserIdFromTenant_Transaction returned "
                                    + "false): a no-op with no count change, so no tenant_disassociation event is "
                                    + "emitted.");
                }
                // Re-read the group's presence after the mapping is removed. Removing one member's mapping only
                // drops the group from the tenant if no other member of the group is still associated with it,
                // so the group can remain present (a no-op for the count) even though this member left. The
                // read-side interpreter decrements only when the group was present before and absent after, so
                // the after-list — not derivable from the before-list plus the removed member — is recorded.
                AuthRecipeUserInfo groupInfoAfter = authRecipeStorage.getPrimaryUserById_Transaction(appIdentifier,
                        con, userId);
                GroupPresence groupAfter = groupInfoAfter != null
                        ? new GroupPresence(groupInfoAfter.getSupertokensUserId(),
                                new ArrayList<>(groupInfoAfter.tenantIds))
                        : new GroupPresence(userId, new ArrayList<>());
                AuditLogEvent event = LifecycleAuditEvent.forTenantDisassociation(appIdentifier, userId,
                        groupBefore.primaryOrRecipeUserId, groupBefore, groupAfter, tenantIdentifier.getTenantId(),
                        now);
                return new AuditedResult<>(true, event);
            });
        } catch (StorageTransactionLogicException e) {
            throw new StorageQueryException(e.actualException);
        }
        finalDidExist = finalDidExist || didExist;

        return finalDidExist;
    }

    public static TenantConfig getTenantInfo(Main main, TenantIdentifier tenantIdentifier) {
        // we do not refresh the tenant list here cause this function is called
        // often from all the APIs and anyway, we have a cronjob that refreshes this list
        // regularly.
        TenantConfig[] tenants = MultitenancyHelper.getInstance(main).getAllTenants();
        for (TenantConfig t : tenants) {
            if (t.tenantIdentifier.equals(tenantIdentifier)) {
                return t;
            }
        }
        return null;
    }

    public static TenantConfig[] getAllTenantsForApp(AppIdentifier appIdentifier, Main main) {
        MultitenancyHelper.getInstance(main).refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        TenantConfig[] tenants = MultitenancyHelper.getInstance(main).getAllTenants();
        List<TenantConfig> tenantList = new ArrayList<>();

        for (TenantConfig t : tenants) {
            if (!t.tenantIdentifier.toAppIdentifier().equals(appIdentifier)) {
                continue;
            }
            tenantList.add(t);
        }

        TenantConfig[] finalResult = new TenantConfig[tenantList.size()];
        for (int i = 0; i < tenantList.size(); i++) {
            finalResult[i] = tenantList.get(i);
        }
        return finalResult;
    }

    public static TenantConfig[] getAllAppsAndTenantsForConnectionUriDomain(String connectionUriDomain, Main main) {
        if (connectionUriDomain == null) {
            connectionUriDomain = TenantIdentifier.DEFAULT_CONNECTION_URI;
        }
        MultitenancyHelper.getInstance(main).refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        TenantConfig[] tenants = MultitenancyHelper.getInstance(main).getAllTenants();
        List<TenantConfig> tenantList = new ArrayList<>();

        for (TenantConfig t : tenants) {
            if (!t.tenantIdentifier.getConnectionUriDomain().equals(connectionUriDomain)) {
                continue;
            }
            tenantList.add(t);
        }

        TenantConfig[] finalResult = new TenantConfig[tenantList.size()];
        for (int i = 0; i < tenantList.size(); i++) {
            finalResult[i] = tenantList.get(i);
        }
        return finalResult;
    }

    public static TenantConfig[] getAllTenants(Main main) {
        MultitenancyHelper.getInstance(main).refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
        return MultitenancyHelper.getInstance(main).getAllTenants();
    }

    public static void saveWebsiteAndAPIDomainForApp(Storage storage, AppIdentifier appIdentifier, String websiteDomain,
                                                     String apiDomain)
            throws StorageQueryException, TenantOrAppNotFoundException {
        if (websiteDomain != null) {
            storage.setKeyValue(appIdentifier.getAsPublicTenantIdentifier(), "websiteDomain",
                    new KeyValueInfo(websiteDomain, System.currentTimeMillis()));
        }
        if (apiDomain != null) {
            storage.setKeyValue(appIdentifier.getAsPublicTenantIdentifier(), "apiDomain",
                    new KeyValueInfo(apiDomain, System.currentTimeMillis()));
        }
    }

    public static String getWebsiteDomain(Storage storage, AppIdentifier appIdentifier)
            throws StorageQueryException, TenantOrAppNotFoundException {
        KeyValueInfo websiteDomain = storage.getKeyValue(appIdentifier.getAsPublicTenantIdentifier(), "websiteDomain");
        return websiteDomain == null ? null : websiteDomain.value;
    }

    public static String getAPIDomain(Storage storage, AppIdentifier appIdentifier)
            throws StorageQueryException, TenantOrAppNotFoundException {
        KeyValueInfo apiDomain = storage.getKeyValue(appIdentifier.getAsPublicTenantIdentifier(), "apiDomain");
        return apiDomain == null ? null : apiDomain.value;
    }
}
