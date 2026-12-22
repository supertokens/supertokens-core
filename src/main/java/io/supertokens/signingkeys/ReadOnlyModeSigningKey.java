/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 *
 */

package io.supertokens.signingkeys;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.exceptions.ReadOnlyModeException;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTAsymmetricSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.output.Logging;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The key a core in read-only mode signs the access tokens it mints with.
 *
 * <p>It is a key of its own, for the sessions that use the dynamic signing key, so that such a token is not signed
 * with any key a read-write core signs with. Every core that is not in read-only mode creates it when the database
 * has none, once per app on an SQL storage, and every core publishes it in JWKS with its other keys, whether or
 * not it is in read-only mode: verifiers have the key long before a read-only core is first used, and it does not
 * matter which core they take their JWKS from. A read-only core only ever reads the key: when the database has
 * none, a dynamic JWT refresh gets 503 rather than a token a verifier might not accept.
 *
 * <p>The key is stored as one entry in the app's public tenant and is never rotated by the cores. Each core reads
 * it from the database once, and then again from time to time in the job that reads the database for such things
 * ({@link #readAgainWhereDue(Main)}), so that a key withdrawn or replaced in the database is neither published nor
 * signed with by a running core for longer than about a minute. After its first read, a request never waits for the
 * database for this key, on any core.
 */
public class ReadOnlyModeSigningKey extends ResourceDistributor.SingletonResource {
    public static final String RESOURCE_KEY = "io.supertokens.signingKeys.ReadOnlyModeSigningKey";

    // Name of the entry that stores the key, in the same "publicKey|privateKey" form as the other signing keys.
    public static final String KEY_VALUE_NAME = "read_only_mode_access_token_signing_key";
    // Verifiers know the key by this id. It starts with "d-" because that is how an SDK tells an access token that
    // was signed with a dynamic key from one signed with the static key: any other prefix, and the SDK asks for a
    // refresh instead of verifying the token (supertokens-golang, getSessionHelper). The rest tells a token that
    // was minted in read-only mode apart from the JWT header alone.
    public static final String KEY_ID_PREFIX = "d-ro-";
    private static final String ALGORITHM = "RS256";
    // How long a core in read-only mode goes between two reads of the database for the key. That is how long it
    // keeps signing with a key that was withdrawn or replaced in the database, and publishing one that was.
    private static final long READ_AGAIN_AFTER_MILLIS = 60 * 1000;

    // Every publisher needs a polling interval to pick up a new key, then every verifier needs one JWKS
    // lifetime. Measure from the stored creation time, not process start: restarting a standby must neither
    // skip the wait for a replacement nor postpone use of an already published key.
    static final long JWKS_MAX_AGE_SECONDS = 600;
    private static final long PUBLICATION_DELAY_MILLIS = READ_AGAIN_AFTER_MILLIS + JWKS_MAX_AGE_SECONDS * 1000;
    private static volatile long publicationDelayMillis = PUBLICATION_DELAY_MILLIS;

    @TestOnly
    public static void skipPublicationDelayForTesting(boolean skip) {
        publicationDelayMillis = skip ? 0 : PUBLICATION_DELAY_MILLIS;
    }

    // READ_AGAIN_AFTER_MILLIS, for a test that must not wait a minute for it.
    private static volatile long readAgainAfterMillis = READ_AGAIN_AFTER_MILLIS;

    @TestOnly
    public static void setReadAgainAfterMillisForTesting(long millis) {
        readAgainAfterMillis = millis;
    }

    private final Main main;
    private final AppIdentifier appIdentifier;
    // What the database had at the last read. null before the first one, and when the database has no key.
    // Immutable once stored.
    private volatile JWTSigningKeyInfo key;
    // When the database was last read for the key; 0 before the first read.
    private volatile long lastLoadAt;

    private ReadOnlyModeSigningKey(AppIdentifier appIdentifier, Main main) throws TenantOrAppNotFoundException {
        this.main = main;
        this.appIdentifier = appIdentifier;
        if (StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            // Querying the storage here would wait for its pool initialisation (see
            // StorageLayer.isStorageStillInitialising). The key is created or loaded on first use instead.
            return;
        }
        try {
            this.get();
        } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException e) {
            if (ReadOnlyMode.isEnabled(main)) {
                // A request asks for the key again (see get), and gets the same answer as for anything else this
                // core cannot read from its database.
                Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(),
                        "Error while reading the read-only mode signing key", false, e);
            }
            // Otherwise logged by get(): nothing of a request of that core fails for the key.
        }
    }

    public static ReadOnlyModeSigningKey getInstance(AppIdentifier appIdentifier, Main main)
            throws TenantOrAppNotFoundException {
        return (ReadOnlyModeSigningKey) main.getResourceDistributor()
                .getResource(appIdentifier, RESOURCE_KEY);
    }

    @TestOnly
    public static ReadOnlyModeSigningKey getInstance(Main main) {
        try {
            return getInstance(ResourceDistributor.getAppForTesting().toAppIdentifier(), main);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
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
                            new ReadOnlyModeSigningKey(app, main));
                } catch (TenantOrAppNotFoundException e) {
                    Logging.error(main, app.getAsPublicTenantIdentifier(), e.getMessage(), false);
                    // continue loading other resources
                }
            }
        }
        main.getResourceDistributor().replaceResourcesWithResourceKey(RESOURCE_KEY, newResources);
    }

    /**
     * Asks every key of this core to read the database again when its last read is a while ago. For the job that
     * reads the database now and then ({@code SyncCoreConfigWithDb}): it runs once a minute on a core that is not in
     * read-only mode, which reads the key again at each run, and every few seconds on one in read-only mode, which
     * reads it again once {@link #READ_AGAIN_AFTER_MILLIS} have passed since the last read.
     *
     * <p>This is the only way a running core learns of a key withdrawn or replaced in the database, so every core
     * that publishes or signs with the key has to run that job.
     */
    public static void readAgainWhereDue(Main main) {
        for (ResourceDistributor.SingletonResource resource : main.getResourceDistributor()
                .getAllResourcesWithResourceKey(RESOURCE_KEY).values()) {
            ((ReadOnlyModeSigningKey) resource).readAgainWhereDue();
        }
    }

    /**
     * The key, or null when the database has none.
     *
     * <p>The database is read for it here only by the first caller: a core that is not in read-only mode creates it
     * then, and one in read-only mode reads it. Every later call is a lookup in memory, on any core and for any
     * caller, also one that holds a connection of its own; what the database has now is read by the job (see
     * {@link #readAgainWhereDue(Main)}).
     *
     * <p>A core that is not in read-only mode only publishes the key, so when it cannot be created or read that is
     * logged and null is returned: no request of that core fails for this key, and it is tried again by the job. A
     * core in read-only mode signs with the key and only reads. When its first read fails it has nothing to serve,
     * and the caller is answered as for anything else it cannot read from its database.
     */
    @Nullable
    public JWTSigningKeyInfo get()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        if (this.lastLoadAt != 0) {
            return this.key;
        }
        if (ReadOnlyMode.isEnabled(main)) {
            return reload();
        }
        try {
            return createIfMissing();
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            // Not retried by the next request, which has the same answer from memory, but by the job (see
            // readAgainWhereDue): a request of this core does not go to the database for it again and again.
            this.lastLoadAt = System.currentTimeMillis();
            Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(),
                    "Could not create or read the read-only mode signing key. It is not published until it can be.",
                    false, e);
            return null;
        }
    }

    // Publication (get) is immediate. Signing is deliberately separate: a verifier can still have the previous
    // JWKS even when this core and its replica already have the replacement.
    public JWTSigningKeyInfo getForSigning()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        JWTSigningKeyInfo current = get();
        if (current == null || System.currentTimeMillis() - current.createdAtTime < publicationDelayMillis) {
            throw new ReadOnlyModeException("Read-only mode: the access token signing key is not ready yet.",
                    ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
        }
        return current;
    }

    // See readAgainWhereDue(Main). A resource whose app's storage was still initialising when it was made reads or
    // creates the key here once that is over, so that it does not depend on a request for it.
    void readAgainWhereDue() {
        if (StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            // The job would wait for the pool; the first caller reads the key instead (see get).
            return;
        }
        if (ReadOnlyMode.isEnabled(main) && System.currentTimeMillis() - this.lastLoadAt < readAgainAfterMillis) {
            return;
        }
        try {
            if (ReadOnlyMode.isEnabled(main)) {
                reload();
            } else {
                // Read first, as that is all it takes while the database has the key. Only when the database has
                // none at all is one made, as at the first read.
                if (reload() == null) {
                    createIfMissing();
                }
            }
        } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException e) {
            // What was read before is kept, and the job tries again. Not an error to report on every run: when a
            // database cannot be read, that is reported by what asked for it.
            Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(),
                    "Could not read the read-only mode signing key again. What was read before is kept.");
        }
    }

    /**
     * The key of an app as its resource last read it from the database, or null when the app has no such resource
     * yet or it has not read one. Nothing is read here and no resource is created: creating one reads the database,
     * and on a core that is not in read-only mode it is also the moment the key is created. For a caller that must
     * neither (see SigningKeys#getAllKeysWithoutRefresh); every other caller asks the resource itself (see
     * {@link #getInstance} and {@link #get}).
     */
    @Nullable
    public static JWTSigningKeyInfo getCached(AppIdentifier appIdentifier, Main main) {
        ResourceDistributor.SingletonResource resource = main.getResourceDistributor()
                .getExactResource(appIdentifier, RESOURCE_KEY);
        return resource == null ? null : ((ReadOnlyModeSigningKey) resource).key;
    }

    /**
     * Reads the key from the database and replaces the cached one with what it finds (nothing when there is none).
     * It only reads, so it is what a core in read-only mode does when it is asked for the key.
     */
    @Nullable
    private JWTSigningKeyInfo reload()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        JWTSigningKeyInfo loaded = null;
        Storage storage = StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main);
        if (storage.getType() == STORAGE_TYPE.SQL) {
            KeyValueInfo fromStorage = storage.getKeyValue(this.appIdentifier.getAsPublicTenantIdentifier(),
                    KEY_VALUE_NAME);
            if (fromStorage != null) {
                loaded = fromStorage(fromStorage);
            }
        }
        this.key = loaded;
        this.lastLoadAt = System.currentTimeMillis();
        return loaded;
    }

    // Makes sure the database has the key, and returns it. The read and the write run in one transaction and the
    // read locks the entry on storages that support it, so cores that start at the same time on the same database
    // end up with the one key that was stored first.
    @Nullable
    private JWTSigningKeyInfo createIfMissing()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        Storage storage = StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main);
        if (!(storage instanceof ActivityLogSQLStorage)) {
            // Not an SQL storage of this core (which only has read-only mode on SQL storages): there is nothing
            // to create, and a read answers whether the database has the key.
            return reload();
        }
        ActivityLogSQLStorage sqlStorage = (ActivityLogSQLStorage) storage;
        TenantIdentifier publicTenant = this.appIdentifier.getAsPublicTenantIdentifier();
        KeyValueInfo stored = sqlStorage.startAuditedTransaction(this.appIdentifier, con -> {
            KeyValueInfo fromStorage = sqlStorage.getKeyValue_Transaction(publicTenant, con, KEY_VALUE_NAME);
            if (fromStorage == null) {
                Utils.PubPriKey keyPair;
                try {
                    keyPair = Utils.generateNewPubPriKey();
                } catch (NoSuchAlgorithmException e) {
                    throw new StorageTransactionLogicException(e);
                }
                fromStorage = new KeyValueInfo(keyPair.toString(), System.currentTimeMillis());
                sqlStorage.setKeyValue_Transaction(publicTenant, con, KEY_VALUE_NAME, fromStorage);
            }
            // Creating a system's own signing key changes nothing of a user's or a tenant's, so there is no
            // activity to log.
            return AuditedResult.withoutAudit(fromStorage,
                    "Creates the core's own signing key for read-only mode when the database has none; a system "
                            + "setting, not a change to a user's or a tenant's data.");
        });
        // Remembered only once the transaction has committed: a key that did not get stored must not be served.
        return fromStorage(stored);
    }

    @Nonnull
    private JWTSigningKeyInfo fromStorage(@Nonnull KeyValueInfo fromStorage) {
        JWTSigningKeyInfo loaded = new JWTAsymmetricSigningKeyInfo(KEY_ID_PREFIX + fromStorage.createdAtTime,
                fromStorage.createdAtTime, ALGORITHM, fromStorage.value);
        this.key = loaded;
        this.lastLoadAt = System.currentTimeMillis();
        return loaded;
    }
}
