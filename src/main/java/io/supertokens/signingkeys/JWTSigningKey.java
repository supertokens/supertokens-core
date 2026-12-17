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

package io.supertokens.signingkeys;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.exceptions.QuitProgramException;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTAsymmetricSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.JWTRecipeStorage;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.JWTSymmetricSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.exceptions.DuplicateKeyIdException;
import io.supertokens.pluginInterface.jwt.nosqlstorage.JWTRecipeNoSQLStorage_1;
import io.supertokens.pluginInterface.jwt.sqlstorage.JWTRecipeSQLStorage;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;
import io.supertokens.auditlog.UnauditedTransaction;

public class JWTSigningKey extends ResourceDistributor.SingletonResource {
    public static final String RESOURCE_KEY = "io.supertokens.signingKeys.JWTSigningKey";
    private final Main main;
    private final AppIdentifier appIdentifier;

    public static JWTSigningKey getInstance(AppIdentifier appIdentifier, Main main)
            throws TenantOrAppNotFoundException {
        return (JWTSigningKey) main.getResourceDistributor()
                .getResource(appIdentifier, RESOURCE_KEY);
    }

    @TestOnly
    public static JWTSigningKey getInstance(Main main) {
        try {
            return getInstance(new AppIdentifier(null, null), main);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void loadForAllTenants(Main main, List<AppIdentifier> apps, List<TenantIdentifier> tenantsThatChanged) {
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
                    JWTSigningKey jwtSigningKey = new JWTSigningKey(app, main);
                    // Register before generateKeysForSupportedAlgos so getInstance() can find it
                    // (generateKeysForSupportedAlgos calls getInstance internally)
                    main.getResourceDistributor().setResource(app, RESOURCE_KEY, jwtSigningKey);
                    newResources.put(new ResourceDistributor.KeyClass(app, RESOURCE_KEY), jwtSigningKey);
                    // Querying a storage that is still initialising would wait for it (see
                    // StorageLayer.isStorageStillInitialising); the keys are then created on first use.
                    if (!StorageLayer.isStorageStillInitialising(main, app)) {
                        jwtSigningKey.generateKeysForSupportedAlgos(main);
                    }
                } catch (Exception e) {
                    Logging.error(main, app.getAsPublicTenantIdentifier(), e.getMessage(), false);
                    // continue loading other resources
                }
            }
        }
        main.getResourceDistributor().replaceResourcesWithResourceKey(RESOURCE_KEY, newResources);

        // an app that is gone keeps no lock
        synchronized (FIRST_KEY_LOCKS) {
            Map<AppIdentifier, ReentrantLock> locks = FIRST_KEY_LOCKS.get(main);
            if (locks != null) {
                locks.keySet().retainAll(new HashSet<>(apps));
            }
        }
    }

    public enum SupportedAlgorithms {
        RS256;

        public String getAlgorithmType() {
            if (this == SupportedAlgorithms.RS256) {
                return "rsa";
            }

            return "";
        }

        public boolean equalsString(String algorithmString) {
            return this.name().equalsIgnoreCase(algorithmString);
        }
    }


    private JWTSigningKey(AppIdentifier appIdentifier, Main main)
            throws UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException {
        this.appIdentifier = appIdentifier;
        this.main = main;
    }

    /**
     * The usable static keys of an app, as read from storage at one moment, with their parsed key pairs.
     */
    static final class StaticKeys {
        // in the order storage returned them
        final List<JWTSigningKeyInfo> keys;
        // by kid
        final Map<String, SigningKeyPair> keyPairs;

        private StaticKeys(List<JWTSigningKeyInfo> keys, Map<String, SigningKeyPair> keyPairs) {
            this.keys = Collections.unmodifiableList(keys);
            this.keyPairs = Collections.unmodifiableMap(keyPairs);
        }
    }

    // One lock per app in this JVM, for creating the first static key of an algorithm other than RS256. The
    // storage lock taken in that transaction serialises it across core instances; this one covers the in-memory
    // storage. Lock order: SigningKeys' refresh lock, this lock, the transaction's connection, the storage lock.
    // It is not a field of this resource, which a change to the app's settings replaces: two instances of it can
    // then be in use at once. loadForAllTenants drops the lock of an app that is gone.
    private static final Map<Main, Map<AppIdentifier, ReentrantLock>> FIRST_KEY_LOCKS = new WeakHashMap<>();

    private static ReentrantLock firstKeyLock(Main main, AppIdentifier appIdentifier) {
        synchronized (FIRST_KEY_LOCKS) {
            return FIRST_KEY_LOCKS.computeIfAbsent(main, m -> new HashMap<>())
                    .computeIfAbsent(appIdentifier, a -> new ReentrantLock());
        }
    }

    @TestOnly
    public static Set<AppIdentifier> getAppsWithFirstKeyLock(Main main) {
        synchronized (FIRST_KEY_LOCKS) {
            Map<AppIdentifier, ReentrantLock> locks = FIRST_KEY_LOCKS.get(main);
            return locks == null ? new HashSet<>() : new HashSet<>(locks.keySet());
        }
    }

    // Creates the static key of each algorithm the app requires: RS256, and what its settings name. An app without
    // the settings never gets a key of another algorithm.
    private void generateKeysForSupportedAlgos(Main main)
            throws TenantOrAppNotFoundException, UnsupportedJWTSigningAlgorithmException {
        for (SigningAlgorithm currentAlgorithm : SigningKeyRows.requiredAlgorithms(main, appIdentifier)) {
            try {
                if (currentAlgorithm == SigningAlgorithm.RS256) {
                    JWTSigningKey.getInstance(appIdentifier, main)
                            .getOrCreateAndGetKeyForAlgorithm(SupportedAlgorithms.RS256);
                } else {
                    createFirstKeyIfMissing(currentAlgorithm);
                }
            } catch (StorageQueryException | StorageTransactionLogicException e) {
                // Do nothing, when a call to /recipe/jwt POST is made the core will attempt to create a new key
            }
        }
    }

    /**
     * Used to get all signing keys (symmetric or asymmetric) from storage
     *
     * @return List of {@link JWTSigningKeyInfo}. Asymmetric keys use {@link JWTAsymmetricSigningKeyInfo} and
     * symmetric keys use {@link JWTSymmetricSigningKeyInfo}
     * @throws StorageQueryException            If there is an error interacting with the database
     * @throws StorageTransactionLogicException If there is an error interacting with the database
     */
    public List<JWTSigningKeyInfo> getAllSigningKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return loadStaticKeys().keys;
    }

    /**
     * One load of the static keys: the usable keys in storage, after creating the key of each required algorithm
     * that has none.
     */
    StaticKeys loadStaticKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        StaticKeys loaded = readUsableKeys();
        if (isRequiredAlgorithmMissing(loaded)) {
            generateKeysForSupportedAlgos(main);
            loaded = readUsableKeys();
        }
        return loaded;
    }

    private boolean isRequiredAlgorithmMissing(StaticKeys loaded) throws TenantOrAppNotFoundException {
        for (SigningAlgorithm required : SigningKeyRows.requiredAlgorithms(main, appIdentifier)) {
            if (loaded.keyPairs.values().stream().noneMatch(keyPair -> keyPair.getAlgorithm() == required)) {
                return true;
            }
        }
        return false;
    }

    private StaticKeys readUsableKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        List<JWTSigningKeyInfo> rows = readRows();

        FalconPairChecks.Load falconPairChecks = FalconPairChecks.getInstance(appIdentifier, main).startStaticLoad();
        List<JWTSigningKeyInfo> keys = new ArrayList<>();
        Map<String, SigningKeyPair> keyPairs = new HashMap<>();
        for (JWTSigningKeyInfo row : rows) {
            SigningKeyRows.UsableRow usable = SigningKeyRows.readStaticRow(main, appIdentifier, row.keyId,
                    row.algorithm, row.keyString, falconPairChecks);
            if (usable != null && !keyPairs.containsKey(row.keyId)) {
                keys.add(row);
                keyPairs.put(row.keyId, usable.keyPair);
            }
        }
        falconPairChecks.finish();
        return new StaticKeys(keys, keyPairs);
    }

    @UnauditedTransaction(justification = "System signing-key or certificate housekeeping; no user-facing state change to audit.")
    private List<JWTSigningKeyInfo> readRows()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        // a static legacy access token signing key moves into these keys, so move it before reading them
        AccessTokenSigningKey.getInstance(appIdentifier, main).ensureLegacyKeyTransferred();
        JWTRecipeStorage storage = (JWTRecipeStorage) StorageLayer.getStorage(
                this.appIdentifier.getAsPublicTenantIdentifier(), main);

        if (storage.getType() == STORAGE_TYPE.SQL) {
            JWTRecipeSQLStorage sqlStorage = (JWTRecipeSQLStorage) storage;

            return sqlStorage.startTransaction(con -> {
                List<JWTSigningKeyInfo> keys = sqlStorage.getJWTSigningKeys_Transaction(appIdentifier, con);

                sqlStorage.commitTransaction(con);
                return keys;
            });
        } else if (storage.getType() == STORAGE_TYPE.NOSQL_1) {
            JWTRecipeNoSQLStorage_1 noSQLStorage = (JWTRecipeNoSQLStorage_1) storage;

            return noSQLStorage.getJWTSigningKeys_Transaction();
        } else {
            throw new QuitProgramException("Unsupported storage type detected");
        }
    }

    /**
     * Creates the app's static key of an algorithm, unless it has a usable one. See
     * {@link #getOrCreateAndGetKeyForAlgorithm(SigningAlgorithm)}.
     */
    void createFirstKeyIfMissing(SigningAlgorithm algorithm)
            throws UnsupportedJWTSigningAlgorithmException, StorageQueryException, StorageTransactionLogicException,
            TenantOrAppNotFoundException {
        getOrCreateAndGetKeyForAlgorithm(algorithm);
    }

    public JWTSigningKeyInfo getOrCreateAndGetKeyForAlgorithm(SupportedAlgorithms algorithm)
            throws UnsupportedJWTSigningAlgorithmException, StorageQueryException, StorageTransactionLogicException,
            TenantOrAppNotFoundException {
        // the only one there is; the keys of the other signing algorithms go through SigningAlgorithm
        return getOrCreateAndGetKeyForAlgorithm(SigningAlgorithm.fromName(algorithm.name()));
    }

    /**
     * Used to retrieve a key for JWT validation, for a given signing algorithm. If there are no keys in storage
     * that
     * match the given algorithm a new one is generated.
     *
     * @param algorithm The signing algorithm
     * @return {@link JWTSigningKeyInfo} key
     * @throws UnsupportedJWTSigningAlgorithmException If there is an error in the provided algorithm when
     *                                                 getting/generating keys
     * @throws StorageQueryException                   If there is an error interacting with the database
     * @throws StorageTransactionLogicException        If there is an error interacting with the database
     *
     * <p>
     * RS256 keeps the path it always had, except that a row whose material is no RS256 key counts as missing, as for
     * the other algorithms. The first key of another algorithm must never be created twice, so its
     * transaction first reads the dynamic keys, where the postgresql plugin takes a blocking lock per app, then
     * reads the static keys again and inserts only if the algorithm still has no usable key. A per-app lock in this
     * JVM does the same for the in-memory storage.
     * </p>
     */
    @UnauditedTransaction(justification = "System signing-key or certificate housekeeping; no user-facing state change to audit.")
    JWTSigningKeyInfo getOrCreateAndGetKeyForAlgorithm(SigningAlgorithm signingAlgorithm)
            throws UnsupportedJWTSigningAlgorithmException, StorageQueryException, StorageTransactionLogicException,
            TenantOrAppNotFoundException {
        // a static legacy access token signing key becomes an RS256 key here; move it before deciding whether one
        // has to be generated
        AccessTokenSigningKey.getInstance(appIdentifier, main).ensureLegacyKeyTransferred();
        JWTRecipeStorage storage = (JWTRecipeStorage) StorageLayer.getStorage(
                this.appIdentifier.getAsPublicTenantIdentifier(), main);

        if (signingAlgorithm != SigningAlgorithm.RS256) {
            if (storage.getType() != STORAGE_TYPE.SQL) {
                throw new UnsupportedJWTSigningAlgorithmException();
            }
            JWTRecipeSQLStorage sqlStorage = (JWTRecipeSQLStorage) storage;
            SessionSQLStorage sessionStorage = (SessionSQLStorage) storage;
            FalconPairChecks.Load falconPairChecks = FalconPairChecks.getInstance(appIdentifier, main)
                    .startStaticLoad();

            ReentrantLock firstKeyLock = firstKeyLock(main, appIdentifier);
            firstKeyLock.lock();
            try {
                JWTSigningKeyInfo key = sqlStorage.startTransaction(con -> {
                    falconPairChecks.restart();
                    // only for the storage lock it takes
                    sessionStorage.getAccessTokenSigningKeys_Transaction(appIdentifier, con);

                    JWTSigningKeyInfo keyInfo = null;
                    for (JWTSigningKeyInfo row : sqlStorage.getJWTSigningKeys_Transaction(appIdentifier, con)) {
                        // a row that can't be used counts as missing, and is replaced
                        SigningKeyRows.UsableRow usable = SigningKeyRows.readStaticRow(main, appIdentifier,
                                row.keyId, row.algorithm, row.keyString, falconPairChecks);
                        if (keyInfo == null && usable != null && usable.algorithm == signingAlgorithm) {
                            keyInfo = row;
                        }
                    }

                    if (keyInfo == null) {
                        SigningKeyPair keyPair = signingAlgorithm.generateKeyPair();
                        while (true) {
                            try {
                                keyInfo = new JWTAsymmetricSigningKeyInfo("s-" + Utils.getUUID(),
                                        System.currentTimeMillis(), signingAlgorithm.getName(),
                                        keyPair.getPublicKey().getEncoded(), keyPair.getPrivateKey().getEncoded());
                                sqlStorage.setJWTSigningKey_Transaction(appIdentifier, con, keyInfo);
                                break;
                            } catch (DuplicateKeyIdException e) {
                                // Retry with a new key id
                            } catch (TenantOrAppNotFoundException e) {
                                throw new StorageTransactionLogicException(e);
                            }
                        }
                        if (signingAlgorithm == SigningAlgorithm.FALCON_R3) {
                            falconPairChecks.generated(keyInfo.keyId, keyInfo.keyString);
                        }
                    }

                    sqlStorage.commitTransaction(con);
                    return keyInfo;
                });
                // this read every static row, so its Falcon rows become the static table's pair check entries
                falconPairChecks.finish();
                return key;
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                throw e;
            } finally {
                firstKeyLock.unlock();
            }
        }

        SupportedAlgorithms algorithm = SupportedAlgorithms.RS256;

        if (storage.getType() == STORAGE_TYPE.SQL) {
            JWTRecipeSQLStorage sqlStorage = (JWTRecipeSQLStorage) storage;

            try {
                return sqlStorage.startTransaction(con -> {
                    JWTSigningKeyInfo keyInfo = null;

                    List<JWTSigningKeyInfo> keysFromStorage = sqlStorage.getJWTSigningKeys_Transaction(appIdentifier,
                            con);

                    // Loop through the keys and find the first usable one for the algorithm, if there is none a
                    // new key will be created after the loop. A row that can't be used counts as missing here as
                    // it does in the cache (see SigningKeyRows): otherwise this would hand out a key the cache
                    // has skipped, and its replacement would never be created.
                    for (int i = 0; i < keysFromStorage.size(); i++) {
                        JWTSigningKeyInfo currentKey = keysFromStorage.get(i);
                        if (SigningKeyRows.isUsableRS256StaticRow(main, appIdentifier, currentKey.keyId,
                                currentKey.algorithm, currentKey.keyString)) {
                            keyInfo = currentKey;
                            break;
                        }
                    }

                    // If no key was found create a new one
                    if (keyInfo == null) {
                        while (true) {
                            try {
                                keyInfo = generateKeyForAlgorithm(algorithm);
                                sqlStorage.setJWTSigningKey_Transaction(appIdentifier, con, keyInfo);
                                break;
                            } catch (NoSuchAlgorithmException | UnsupportedJWTSigningAlgorithmException e) {
                                throw new StorageTransactionLogicException(e);
                            } catch (DuplicateKeyIdException e) {
                                // Retry with a new key id
                            } catch (TenantOrAppNotFoundException e) {
                                throw new StorageTransactionLogicException(e);
                            }
                        }
                    }

                    sqlStorage.commitTransaction(con);
                    return keyInfo;
                });
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof UnsupportedJWTSigningAlgorithmException) {
                    throw (UnsupportedJWTSigningAlgorithmException) e.actualException;
                }
                if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }

                throw e;
            }
        } else if (storage.getType() == STORAGE_TYPE.NOSQL_1) {
            JWTRecipeNoSQLStorage_1 noSQLStorage = (JWTRecipeNoSQLStorage_1) storage;

            JWTSigningKeyInfo keyInfo = null;

            List<JWTSigningKeyInfo> keysFromStorage = noSQLStorage.getJWTSigningKeys_Transaction();

            // Loop through the keys and find the first one for the algorithm, if the list is empty a new key
            // will be created after the for loop
            for (int i = 0; i < keysFromStorage.size(); i++) {
                JWTSigningKeyInfo currentKey = keysFromStorage.get(i);
                if (currentKey.algorithm.equalsIgnoreCase(algorithm.name())) {
                    keyInfo = currentKey;
                    break;
                }
            }

            // If no key was found create a new one
            if (keyInfo == null) {
                while (true) {
                    try {
                        keyInfo = generateKeyForAlgorithm(algorithm);
                        boolean success = noSQLStorage
                                .setJWTSigningKeyInfoIfNoKeyForAlgorithmExists_Transaction(keyInfo);

                        if (!success) {
                            continue;
                        }

                        break;
                    } catch (NoSuchAlgorithmException e) {
                        throw new StorageTransactionLogicException(e);
                    } catch (DuplicateKeyIdException e) {
                        // Retry with a new key id
                    }
                }
            }

            return keyInfo;
        }

        throw new QuitProgramException("Unsupported storage type detected");
    }

    private JWTSigningKeyInfo generateKeyForAlgorithm(SupportedAlgorithms algorithm)
            throws NoSuchAlgorithmException, UnsupportedJWTSigningAlgorithmException {
        if (algorithm.getAlgorithmType().equalsIgnoreCase("rsa")) {
            long currentTimeInMillis = System.currentTimeMillis();
            Utils.PubPriKey newKey = Utils.generateNewPubPriKey();
            return new JWTAsymmetricSigningKeyInfo("s-" + Utils.getUUID(), currentTimeInMillis, algorithm.name(),
                    newKey.publicKey, newKey.privateKey);
        }

        throw new IllegalArgumentException();
    }
}