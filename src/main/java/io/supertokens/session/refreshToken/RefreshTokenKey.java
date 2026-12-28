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

package io.supertokens.session.refreshToken;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.exceptions.QuitProgramException;
import io.supertokens.exceptions.ReadOnlyModeException;
import io.supertokens.output.Logging;
import io.supertokens.output.ProblemLogger;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.KeyValueInfoWithLastUpdated;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.session.SessionStorage;
import io.supertokens.pluginInterface.session.noSqlStorage.SessionNoSQLStorage_1;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nullable;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import io.supertokens.auditlog.UnauditedTransaction;

public class RefreshTokenKey extends ResourceDistributor.SingletonResource {

    private static final String RESOURCE_KEY = "io.supertokens.session.refreshToken.RefreshTokenKey";
    private final Main main;
    private volatile String key;
    private final AppIdentifier appIdentifier;
    private final ProblemLogger problemLogger;
    // When the key was last read from storage successfully, for the WARN the job logs while a read fails.
    private volatile long lastSuccessfulReadAt;

    private RefreshTokenKey(AppIdentifier appIdentifier, Main main) throws
            TenantOrAppNotFoundException {
        this.main = main;
        this.appIdentifier = appIdentifier;
        this.problemLogger = new ProblemLogger(main, appIdentifier.getAsPublicTenantIdentifier());
        if (StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            // querying a storage that is still initialising would wait for it; the start-up check or the job reads
            // the key once that is over
            return;
        }
        try {
            this.refreshKey();
        } catch (StorageQueryException | StorageTransactionLogicException | ReadOnlyModeException e) {
            Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(), "Error while fetching refresh token key",
                    false, e);
        }
    }

    public static RefreshTokenKey getInstance(AppIdentifier appIdentifier, Main main)
            throws TenantOrAppNotFoundException {
        return (RefreshTokenKey) main.getResourceDistributor()
                .getResource(appIdentifier, RESOURCE_KEY);
    }

    // Forgets the cached key, so that a test can tell a request that answers from memory from one that goes to the
    // database.
    @TestOnly
    public void clearCachedKeyForTesting() {
        this.key = null;
    }

    @TestOnly
    public static RefreshTokenKey getInstance(Main main) {
        try {
            return getInstance(new AppIdentifier(null, null), main);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The refresh token signing key as the resource of this app has cached it, or null when the app has no such
     * resource yet or it has not read one. Nothing is read here and no resource is created, in the style of
     * {@code ReadOnlyModeSigningKey.getCached}: the readiness check of a core in read-only mode asks this, and it
     * must neither read the database nor create the resource of an app that has none.
     */
    @Nullable
    public static String getCached(AppIdentifier appIdentifier, Main main) {
        ResourceDistributor.SingletonResource resource = main.getResourceDistributor()
                .getExactResource(appIdentifier, RESOURCE_KEY);
        if (resource == null) {
            return null;
        }
        return ((RefreshTokenKey) resource).key;
    }

    public static void loadForAllTenants(Main main, List<AppIdentifier> apps,
                                         List<TenantIdentifier> tenantsThatChanged) {
        Map<ResourceDistributor.KeyClass, ResourceDistributor.SingletonResource> existingResources =
                main.getResourceDistributor()
                        .getAllResourcesWithResourceKey(RESOURCE_KEY);
        Map<ResourceDistributor.KeyClass, ResourceDistributor.SingletonResource> newResources =
                new HashMap<>();
        for (AppIdentifier app : apps) {
            ResourceDistributor.SingletonResource resource = existingResources.get(
                    new ResourceDistributor.KeyClass(app, RESOURCE_KEY));
            if (resource != null && !tenantsThatChanged.contains(app.getAsPublicTenantIdentifier())) {
                newResources.put(new ResourceDistributor.KeyClass(app, RESOURCE_KEY), resource);
            } else {
                try {
                    newResources.put(new ResourceDistributor.KeyClass(app, RESOURCE_KEY),
                            new RefreshTokenKey(app, main));
                } catch (TenantOrAppNotFoundException e) {
                    Logging.error(main, app.getAsPublicTenantIdentifier(), e.getMessage(), false);
                    // continue loading other resources
                }
            }
        }
        main.getResourceDistributor().replaceResourcesWithResourceKey(RESOURCE_KEY, newResources);
    }

    public String getKey() throws StorageQueryException, StorageTransactionLogicException,
            TenantOrAppNotFoundException {
        String cached = this.key;
        if (cached != null) {
            return cached;
        }
        if (ReadOnlyMode.isEnabled(main)) {
            // A request never waits for the database for this key in read-only mode: the caches are read before the
            // core serves and kept current by the job (see refreshKey and readAgainWhereDue(Main)).
            throw new ReadOnlyModeException(
                    "Read-only mode: the refresh token signing key has not been read from the database yet.",
                    ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
        }
        return refreshKey();
    }

    /**
     * Reads the refresh token signing key from storage and caches it; on a core that is not in read-only mode it
     * creates the key when storage has none. Used where reading is right: the constructor, the start-up check in
     * Main, and the job in read-only mode. A failed read keeps what was read before. On a core in read-only mode a
     * database without a key throws {@link ReadOnlyModeException}.
     */
    public synchronized String refreshKey() throws StorageQueryException, StorageTransactionLogicException,
            TenantOrAppNotFoundException {
        String loaded = maybeGenerateNewKeyAndUpdateInDb();
        this.key = loaded;
        this.lastSuccessfulReadAt = System.currentTimeMillis();
        return loaded;
    }

    // Called by the job of a core in read-only mode (SyncCoreConfigWithDb): reads the key for an app whose key is
    // not cached yet. Each app is handled in its own try/catch, so that one app whose storage cannot be read stops
    // neither the other apps nor the job.
    public static void readAgainWhereDue(Main main) {
        for (ResourceDistributor.SingletonResource resource : main.getResourceDistributor()
                .getAllResourcesWithResourceKey(RESOURCE_KEY).values()) {
            RefreshTokenKey refreshTokenKey = (RefreshTokenKey) resource;
            try {
                refreshTokenKey.readAgainWhereDue();
            } catch (Exception e) {
                Logging.warn(main, refreshTokenKey.appIdentifier.getAsPublicTenantIdentifier(),
                        "Could not refresh the refresh token signing key of app "
                                + refreshTokenKey.appIdentifier.getAsPublicTenantIdentifier() + ": "
                                + e.getMessage());
            }
        }
    }

    private void readAgainWhereDue() {
        if (StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            return;
        }
        if (this.key != null) {
            return;
        }
        try {
            refreshKey();
            this.problemLogger.ok("The refresh token signing key of app "
                    + appIdentifier.getAsPublicTenantIdentifier() + " can be read from the database again.");
        } catch (ReadOnlyModeException e) {
            long now = System.currentTimeMillis();
            this.problemLogger.warn("The refresh token signing key of app "
                    + appIdentifier.getAsPublicTenantIdentifier() + " could not be read: " + e.getMessage() + " ("
                    + ProblemLogger.lastSuccessfulRead(this.lastSuccessfulReadAt, now) + ").");
        } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException e) {
            long now = System.currentTimeMillis();
            this.problemLogger.warn("Could not read the refresh token signing key of app "
                    + appIdentifier.getAsPublicTenantIdentifier() + " again ("
                    + ProblemLogger.lastSuccessfulRead(this.lastSuccessfulReadAt, now) + "): " + e.getMessage());
        }
    }

    @UnauditedTransaction(justification = "System signing-key or certificate housekeeping; no user-facing state change to audit.")
    private String maybeGenerateNewKeyAndUpdateInDb()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        SessionStorage storage = (SessionStorage) StorageLayer.getStorage(
                this.appIdentifier.getAsPublicTenantIdentifier(), main);

        if (storage.getType() == STORAGE_TYPE.SQL) {

            SessionSQLStorage sqlStorage = (SessionSQLStorage) storage;

            try {
                // start transaction
                return sqlStorage.startTransaction(con -> {
                    String key = null;
                    KeyValueInfo keyFromStorage = sqlStorage.getRefreshTokenSigningKey_Transaction(appIdentifier, con);
                    if (keyFromStorage != null) {
                        key = keyFromStorage.value;
                    }

                    if (key == null) {
                        if (ReadOnlyMode.isEnabled(main)) {
                            // This core may not create the key. A read-write core has to, and until then there is
                            // none: asked to retry, as everything else this core cannot find and a lagging replica
                            // may just not have received yet.
                            throw new ReadOnlyModeException(
                                    "Read-only mode: the database has no refresh token signing key for this app. A " +
                                            "read-write core creates it.",
                                    ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
                        }
                        try {
                            key = Utils.generateNewSigningKey();
                        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
                            throw new StorageTransactionLogicException(e);
                        }
                        try {
                            sqlStorage.setRefreshTokenSigningKey_Transaction(appIdentifier, con,
                                    new KeyValueInfo(key, System.currentTimeMillis()));
                        } catch (TenantOrAppNotFoundException e) {
                            throw new StorageTransactionLogicException(e);
                        }
                    }

                    sqlStorage.commitTransaction(con);
                    return key;

                });
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                throw e;
            }

        } else if (storage.getType() == STORAGE_TYPE.NOSQL_1) {
            SessionNoSQLStorage_1 noSQLStorage = (SessionNoSQLStorage_1) storage;

            while (true) {

                String key = null;
                KeyValueInfoWithLastUpdated keyFromStorage = noSQLStorage.getRefreshTokenSigningKey_Transaction();
                if (keyFromStorage != null) {
                    key = keyFromStorage.value;
                }

                if (key == null) {
                    try {
                        key = Utils.generateNewSigningKey();
                    } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
                        throw new StorageTransactionLogicException(e);
                    }
                    boolean success = noSQLStorage.setRefreshTokenSigningKey_Transaction(
                            new KeyValueInfoWithLastUpdated(key, System.currentTimeMillis(),
                                    keyFromStorage == null ? null : keyFromStorage.lastUpdatedSign));

                    if (!success) {
                        // something else already updated this particular field. So we must try again.
                        continue;
                    }
                }

                return key;
            }
        }

        throw new QuitProgramException("Unsupported storage type detected");
    }
}