/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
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
 *
 */

package io.supertokens.signingkeys;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.exceptions.ReadOnlyModeException;
import io.supertokens.output.Logging;
import io.supertokens.output.ProblemLogger;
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
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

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
 * ({@link #readAgainWhereDue(Main)}), so that, for as long as the database can be read, a key withdrawn or replaced
 * in it is neither published nor signed with by a running core for longer than about a minute. A core in read-only
 * mode that cannot read its database keeps publishing the key, and goes on signing with it for at most ten minutes
 * after its last successful read (see {@link #getForSigning()}). After its first read, a request never waits for
 * the database for this key, on any core.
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

    @TestOnly
    public static void resetReadAgainAfterMillisForTesting() {
        readAgainAfterMillis = READ_AGAIN_AFTER_MILLIS;
    }

    // How old the last successful read of the key may be before a core in read-only mode stops signing with it.
    // Publishing it in JWKS does not stop with age: while the database is away this core can be the only JWKS a
    // verifier can reach.
    private static final long MAX_UNCONFIRMED_KEY_AGE_MILLIS = 10 * 60 * 1000;
    private static volatile long maxUnconfirmedKeyAgeMillis = MAX_UNCONFIRMED_KEY_AGE_MILLIS;

    @TestOnly
    public static void setMaxUnconfirmedKeyAgeMillisForTesting(long millis) {
        maxUnconfirmedKeyAgeMillis = millis;
    }

    @TestOnly
    public static void resetMaxUnconfirmedKeyAgeMillisForTesting() {
        maxUnconfirmedKeyAgeMillis = MAX_UNCONFIRMED_KEY_AGE_MILLIS;
    }

    // The value of a probe signature checking that the stored private key matches the stored public key.
    private static final String MATCH_PROBE = "supertokens-read-only-mode-signing-key-probe";

    private final Main main;
    private final AppIdentifier appIdentifier;
    private final ProblemLogger problemLogger;
    // The key and the time of its last successful read, replaced together: a reader cannot see a key with the time
    // of another read. null before the first read.
    private volatile Snapshot snapshot;
    // Whether the one ERROR for signing with a key that could not be confirmed was logged since the last read.
    private final AtomicBoolean unconfirmedSigningLogged = new AtomicBoolean(false);

    private static final class Snapshot {
        // What the database had at that read. null when the database has no key, or a malformed one.
        final JWTSigningKeyInfo key;
        // When the database was last read successfully; 0 before the first read.
        final long lastLoadAt;

        Snapshot(@Nullable JWTSigningKeyInfo key, long lastLoadAt) {
            this.key = key;
            this.lastLoadAt = lastLoadAt;
        }
    }

    private ReadOnlyModeSigningKey(AppIdentifier appIdentifier, Main main) throws TenantOrAppNotFoundException {
        this.main = main;
        this.appIdentifier = appIdentifier;
        this.problemLogger = new ProblemLogger(main, appIdentifier.getAsPublicTenantIdentifier());
        if (StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            // Querying the storage here would wait for its pool initialisation (see
            // StorageLayer.isStorageStillInitialising). The key is created or loaded by the job or at start-up.
            return;
        }
        try {
            if (ReadOnlyMode.isEnabled(main)) {
                readFromStorage();
            } else {
                this.get();
            }
        } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException e) {
            if (ReadOnlyMode.isEnabled(main)) {
                // The job reads the key again (see readAgainWhereDue). Until then a request gets the answer for a
                // key that was never read.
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
                } catch (Exception e) {
                    // A bad app must stop neither the start-up nor the other apps.
                    Logging.error(main, app.getAsPublicTenantIdentifier(),
                            "Could not load the read-only mode signing key: " + e.getMessage(), false);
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
            ReadOnlyModeSigningKey keyResource = (ReadOnlyModeSigningKey) resource;
            try {
                keyResource.readAgainWhereDue();
            } catch (Exception e) {
                // One app's failure must stop neither the job nor the other apps.
                Logging.warn(main, keyResource.appIdentifier.getAsPublicTenantIdentifier(),
                        "Could not refresh the read-only mode signing key of app "
                                + keyResource.appIdentifier.getAsPublicTenantIdentifier() + ": " + e.getMessage());
            }
        }
    }

    /**
     * The key, or null when the database has none.
     *
     * <p>The database is read for it here only by the first caller on a core that is not in read-only mode, which
     * creates it then. On a core in read-only mode this never reads: the constructor and {@link #refreshFromStorage()}
     * do before the core serves, and the job does after that (see {@link #readAgainWhereDue(Main)}). Every call is
     * a lookup in memory, on any core and for any caller, also one that holds a connection of its own.
     *
     * <p>A core that is not in read-only mode only publishes the key, so when it cannot be created or read that is
     * logged and null is returned: no request of that core fails for this key, and it is tried again by the job. A
     * core in read-only mode signs with the key and only reads. When its first read fails it has nothing to serve,
     * and the caller is answered as for anything else it cannot read from its database.
     */
    @Nullable
    public JWTSigningKeyInfo get()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        Snapshot current = this.snapshot;
        if (ReadOnlyMode.isEnabled(main)) {
            return current == null ? null : current.key;
        }
        if (current != null) {
            return current.key;
        }
        try {
            return createIfMissing();
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            // Not retried by the next request, which has the same answer from memory, but by the job (see
            // readAgainWhereDue): a request of this core does not go to the database for it again and again.
            this.snapshot = new Snapshot(null, System.currentTimeMillis());
            Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(),
                    "Could not create or read the read-only mode signing key. It is not published until it can be.",
                    false, e);
            return null;
        }
    }

    /**
     * Reads the key from the database now and replaces the cached snapshot. It never creates the key. A core in
     * read-only mode calls it before it serves anything (Main), so that a request never reads the database for the
     * key.
     */
    @Nullable
    public JWTSigningKeyInfo refreshFromStorage()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        return readFromStorage();
    }

    // Whether the cached key can be signed with at this moment. Memory-only: reads the snapshot and the clock, and
    // never the database.
    public enum SigningAvailability {
        READY,
        KEY_NOT_READY_YET,
        KEY_NOT_CONFIRMED
    }

    // One look at the snapshot: the key, when it was last confirmed and whether it can be signed with right now.
    private static final class SigningState {
        final JWTSigningKeyInfo key;
        final long lastLoadAt;
        final long now;
        final SigningAvailability availability;

        SigningState(JWTSigningKeyInfo key, long lastLoadAt, long now, SigningAvailability availability) {
            this.key = key;
            this.lastLoadAt = lastLoadAt;
            this.now = now;
            this.availability = availability;
        }
    }

    private SigningState signingState() {
        Snapshot current = this.snapshot;
        long now = System.currentTimeMillis();
        JWTSigningKeyInfo key = current == null ? null : current.key;
        long lastLoadAt = current == null ? 0 : current.lastLoadAt;
        SigningAvailability availability;
        if (key == null || now - key.createdAtTime < publicationDelayMillis) {
            availability = SigningAvailability.KEY_NOT_READY_YET;
        } else if (lastLoadAt == 0 || now - lastLoadAt > maxUnconfirmedKeyAgeMillis) {
            availability = SigningAvailability.KEY_NOT_CONFIRMED;
        } else {
            availability = SigningAvailability.READY;
        }
        return new SigningState(key, lastLoadAt, now, availability);
    }

    /**
     * Whether the cached key can be signed with right now. Memory-only: reads the cached snapshot and the clock,
     * and never the database. {@link #getForSigning()} applies this same condition in read-only mode, and the
     * readiness check asks it as well, so that a core that answers READY signs with the key and one that answers
     * 503 does not.
     */
    public SigningAvailability getSigningAvailability() {
        return signingState().availability;
    }

    /**
     * The same for a caller that has the app identifier, without creating the resource of an app that has none
     * (creating one reads the database on a core that is not in read-only mode). For the readiness check.
     */
    public static SigningAvailability getSigningAvailability(AppIdentifier appIdentifier, Main main) {
        ResourceDistributor.SingletonResource resource = main.getResourceDistributor()
                .getExactResource(appIdentifier, RESOURCE_KEY);
        if (resource == null) {
            return SigningAvailability.KEY_NOT_READY_YET;
        }
        return ((ReadOnlyModeSigningKey) resource).getSigningAvailability();
    }

    // Publication (get) is immediate. Signing is deliberately separate: a verifier can still have the previous
    // JWKS even when this core and its replica already have the replacement. A core in read-only mode also stops
    // signing with a key it could not confirm for a long time, while it keeps publishing it.
    public JWTSigningKeyInfo getForSigning()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        long now = System.currentTimeMillis();
        if (ReadOnlyMode.isEnabled(main)) {
            SigningState state = signingState();
            if (state.availability == SigningAvailability.KEY_NOT_READY_YET) {
                throw new ReadOnlyModeException("Read-only mode: the access token signing key is not ready yet.",
                        ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
            }
            if (state.availability == SigningAvailability.KEY_NOT_CONFIRMED) {
                long lastLoadAt = state.lastLoadAt;
                if (this.unconfirmedSigningLogged.compareAndSet(false, true)) {
                    Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(),
                            "Read-only mode: the read-only mode signing key of app "
                                    + appIdentifier.getAsPublicTenantIdentifier() + " has not been confirmed for "
                                    + (lastLoadAt == 0 ? "any time" : (state.now - lastLoadAt) + " ms")
                                    + "; refusing to sign dynamic JWT refreshes with it until the database can be "
                                    + "read again. The key is still published in JWKS.", true);
                }
                throw new ReadOnlyModeException("Read-only mode: the access token signing key could not be " +
                        "confirmed recently. Retry later.", ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
            }
            return state.key;
        }
        JWTSigningKeyInfo current = get();
        if (current == null || now - current.createdAtTime < publicationDelayMillis) {
            throw new ReadOnlyModeException("Read-only mode: the access token signing key is not ready yet.",
                    ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
        }
        return current;
    }

    // See readAgainWhereDue(Main). A resource whose app's storage was still initialising when it was made reads or
    // creates the key here once that is over, so that it does not depend on a request for it.
    private void readAgainWhereDue() {
        if (StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            // The job would wait for the pool; a later run reads the key once that is over.
            return;
        }
        Snapshot current = this.snapshot;
        long lastLoadAt = current == null ? 0 : current.lastLoadAt;
        if (ReadOnlyMode.isEnabled(main) && System.currentTimeMillis() - lastLoadAt < readAgainAfterMillis) {
            return;
        }
        try {
            if (ReadOnlyMode.isEnabled(main)) {
                readFromStorage();
            } else {
                // Read first, as that is all it takes while the database has the key. Only when the database has
                // none at all is one made, as at the first read. A malformed row stays as it is: replacing a key
                // is the operator's decision.
                if (readFromStorage() == null) {
                    createIfMissing();
                }
            }
        } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException |
                 ReadOnlyModeException e) {
            // What was read before is kept, and the job tries again later.
            long now = System.currentTimeMillis();
            this.problemLogger.warn("Could not read the read-only mode signing key of app "
                    + appIdentifier.getAsPublicTenantIdentifier() + " again; what was read before is kept ("
                    + ProblemLogger.lastSuccessfulRead(lastLoadAt, now) + "): " + e.getMessage());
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
        if (resource == null) {
            return null;
        }
        Snapshot snapshot = ((ReadOnlyModeSigningKey) resource).snapshot;
        return snapshot == null ? null : snapshot.key;
    }

    /**
     * Reads the key from the database and replaces the cached one with what it finds (nothing when there is none,
     * and nothing when the stored value is malformed, which is logged and treated as a missing key). It only reads,
     * so it is what a core in read-only mode does.
     */
    @Nullable
    private JWTSigningKeyInfo readFromStorage()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        Storage storage = StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main);
        KeyValueInfo fromStorage = null;
        if (storage.getType() == STORAGE_TYPE.SQL) {
            fromStorage = storage.getKeyValue(this.appIdentifier.getAsPublicTenantIdentifier(), KEY_VALUE_NAME);
        }
        return updateSnapshotFromStored(fromStorage);
    }

    // Makes sure the database has the key, and returns it. The read and the write run in one transaction and the
    // read locks the entry on storages that support it, so cores that start at the same time on the same database
    // end up with the one key that was stored first. An entry that is there is never overwritten, malformed or not.
    @Nullable
    private JWTSigningKeyInfo createIfMissing()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        Storage storage = StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main);
        if (!(storage instanceof ActivityLogSQLStorage)) {
            // Not an SQL storage of this core (which only has read-only mode on SQL storages): there is nothing
            // to create, and a read answers whether the database has the key.
            return readFromStorage();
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
        return updateSnapshotFromStored(stored);
    }

    // Stores the snapshot for what a read of the database returned and returns the usable key (null when there is
    // none or it is malformed).
    @Nullable
    private JWTSigningKeyInfo updateSnapshotFromStored(@Nullable KeyValueInfo fromStorage) {
        JWTSigningKeyInfo loaded = null;
        if (fromStorage == null) {
            this.problemLogger.ok("The read-only mode signing key of app "
                    + appIdentifier.getAsPublicTenantIdentifier() + " can be read from the database again.");
        } else {
            loaded = parseStoredKey(fromStorage);
            if (loaded != null) {
                this.problemLogger.ok("The read-only mode signing key of app "
                        + appIdentifier.getAsPublicTenantIdentifier() + " can be read from the database again.");
            }
        }
        this.snapshot = new Snapshot(loaded, System.currentTimeMillis());
        this.unconfirmedSigningLogged.set(false);
        return loaded;
    }

    // Validates the stored value before it is used: both halves present, parseable as RSA keys for RS256, and the
    // pair matches. A value that fails is logged and treated as no key; this never throws.
    @Nullable
    private JWTSigningKeyInfo parseStoredKey(@Nonnull KeyValueInfo fromStorage) {
        String value = fromStorage.value == null ? "" : fromStorage.value;
        // Split at the first separator and keep empty parts, so that "|abc", "abc|" and "|" are all caught.
        String[] parts = value.split("[|;]", 2);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return malformedKey("it does not have both a public and a private key");
        }
        try {
            PublicKey publicKey = Utils.getPublicKeyFromString(parts[0], JWTSigningKey.SupportedAlgorithms.RS256);
            PrivateKey privateKey = Utils.getPrivateKeyFromString(parts[1], JWTSigningKey.SupportedAlgorithms.RS256);
            if (!(publicKey instanceof RSAPublicKey) || !(privateKey instanceof RSAPrivateKey)) {
                return malformedKey("the keys are not RSA keys");
            }
            String signature = Utils.signWithPrivateKey(MATCH_PROBE, parts[1], false);
            if (!Utils.verifyWithPublicKey(MATCH_PROBE, signature, parts[0], false)) {
                return malformedKey("the private key does not match the public key");
            }
            return new JWTAsymmetricSigningKeyInfo(KEY_ID_PREFIX + fromStorage.createdAtTime,
                    fromStorage.createdAtTime, ALGORITHM, parts[0], parts[1]);
        } catch (Exception e) {
            return malformedKey("it is not a valid RSA key pair: " + e.getMessage());
        }
    }

    @Nullable
    private JWTSigningKeyInfo malformedKey(String reason) {
        Snapshot current = this.snapshot;
        long lastSuccessfulReadAt = current == null ? 0 : current.lastLoadAt;
        long now = System.currentTimeMillis();
        this.problemLogger.warn("The read-only mode signing key stored for app "
                + appIdentifier.getAsPublicTenantIdentifier() + " is malformed and is ignored: " + reason + "; "
                + ProblemLogger.lastSuccessfulRead(lastSuccessfulReadAt, now) + ".");
        return null;
    }
}
