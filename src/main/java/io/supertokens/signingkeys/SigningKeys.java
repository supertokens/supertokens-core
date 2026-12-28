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

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ResourceDistributor;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.output.Logging;
import io.supertokens.output.ProblemLogger;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTAsymmetricSigningKeyInfo;
import io.supertokens.exceptions.ReadOnlyModeException;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import java.math.BigInteger;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.supertokens.utils.Utils.getPublicKeyFromString;

public class SigningKeys extends ResourceDistributor.SingletonResource {
    private static final String RESOURCE_KEY = "io.supertokens.signingKeys.SigningKeys";
    private final Main main;
    private final AppIdentifier appIdentifier;

    // Both caches are immutable snapshots swapped whole: readers use the volatile reference lock-free, and
    // refreshLock guards only the right to refresh - never the reads. During a rotation window every request
    // thread notices "refresh due" at once; exactly one wins tryLock and goes to the DB, everyone else keeps
    // serving the cached keys, which stay valid throughout the window (that is what
    // access_token_dynamic_signing_key_overlap provides). Only callers that cannot answer from a stale cache
    // wait: a cold start (nothing cached) and the unknown-kid verification path (AccessToken), which need the
    // refresh RESULT and block on refreshLock for the one in-flight refresh instead of each redoing it.
    private volatile List<KeyInfo> dynamicKeys;
    private volatile List<JWTSigningKeyInfo> staticKeys;
    // In read-only mode no key is ever created, so the "time for a new key" state in getDynamicKeys does not end by
    // itself. The job then re-reads the keys from the database at most this often, which is how a read-only core
    // picks up a key that a read-write core created in the meantime. It is also the longest lifetime a JWKS answer
    // gets in that state, so that a poll plus an answer a verifier cached stay below the overlap window.
    public static final long DEFAULT_READ_ONLY_MODE_KEY_REFRESH_MILLIS = 20 * 1000;
    private static volatile long readOnlyModeKeyRefreshMillis = DEFAULT_READ_ONLY_MODE_KEY_REFRESH_MILLIS;
    private volatile long lastReadOnlyModeRefreshAt;
    // When both caches were last read successfully, for the WARN the job logs while a read fails.
    private volatile long lastSuccessfulRefreshAt;
    private final ProblemLogger problemLogger;
    private final java.util.concurrent.locks.ReentrantLock refreshLock =
            new java.util.concurrent.locks.ReentrantLock();


    public static SigningKeys getInstance(AppIdentifier appIdentifier, Main main)
            throws TenantOrAppNotFoundException {
        return (SigningKeys) main.getResourceDistributor()
                .getResource(appIdentifier, RESOURCE_KEY);
    }

    @TestOnly
    public static SigningKeys getInstance(Main main) {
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
                            new SigningKeys(app, main));
                } catch (Exception e) {
                    Logging.error(main, app.getAsPublicTenantIdentifier(), e.getMessage(), false);
                    // continue loading other resources
                }
            }
        }
        main.getResourceDistributor().replaceResourcesWithResourceKey(RESOURCE_KEY, newResources);
    }

    private SigningKeys(AppIdentifier appIdentifier, Main main) {
        this.main = main;
        this.appIdentifier = appIdentifier;
        this.problemLogger = new ProblemLogger(main, appIdentifier.getAsPublicTenantIdentifier());
        if (ReadOnlyMode.isEnabled(main) && !StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            // Read the caches as soon as the resource exists (at start-up, and when a tenant reload brings a new
            // app), so that a request of a core in read-only mode never has to read them itself.
            try {
                refreshFromStorage();
            } catch (Exception e) {
                Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(),
                        "Error while reading the signing keys", false, e);
            }
        }
    }

    @TestOnly
    public static void setReadOnlyModeKeyRefreshMillisForTesting(long millis) {
        readOnlyModeKeyRefreshMillis = millis;
    }

    @TestOnly
    public static void resetReadOnlyModeKeyRefreshMillisForTesting() {
        readOnlyModeKeyRefreshMillis = DEFAULT_READ_ONLY_MODE_KEY_REFRESH_MILLIS;
    }

    // Empties the caches as if the core had not read them yet, so that a test can tell a request that answers from
    // memory from one that goes to the database.
    @TestOnly
    public void clearCachesForTesting() {
        this.dynamicKeys = null;
        this.staticKeys = null;
    }

    /**
     * Whether both key caches have been read from storage and a dynamic key is among them that can still verify
     * tokens. Memory-only: reads the volatile references, never the database, and creates nothing for an app that
     * has no resource yet. The readiness check of a core in read-only mode asks this before it answers READY,
     * because the JWKS is served from these caches and answers 503 without such a key (see {@link #getDynamicKeys}
     * and {@link #getStaticKeys}).
     */
    public static boolean areCachesLoaded(AppIdentifier appIdentifier, Main main) {
        ResourceDistributor.SingletonResource resource = main.getResourceDistributor()
                .getExactResource(appIdentifier, RESOURCE_KEY);
        if (resource == null) {
            return false;
        }
        SigningKeys signingKeys = (SigningKeys) resource;
        List<KeyInfo> dynamicKeys = signingKeys.dynamicKeys;
        List<JWTSigningKeyInfo> staticKeys = signingKeys.staticKeys;
        if (dynamicKeys == null || staticKeys == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        return dynamicKeys.stream().anyMatch(key -> key.expiryTime >= now);
    }

    // Reads both caches from storage now, whether or not another thread changed them, and returns the dynamic keys.
    // It is what fills the caches before a read-only core serves anything (Main) and what the job runs
    // (readAgainWhereDue(Main)); a request in read-only mode never refreshes them itself.
    public List<KeyInfo> refreshFromStorage()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        refreshLock.lock();
        try {
            return refreshFromStorageLocked();
        } finally {
            refreshLock.unlock();
        }
    }

    private List<KeyInfo> refreshFromStorageLocked()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        this.lastReadOnlyModeRefreshAt = System.currentTimeMillis();
        // a static legacy key moves into the JWT signing keys read below, so move it before reading either kind
        AccessTokenSigningKey.getInstance(appIdentifier, main).ensureLegacyKeyTransferred();
        ProcessState.getInstance(this.main)
                .addState(ProcessState.PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS, null);
        List<KeyInfo> dynamic = AccessTokenSigningKey.getInstance(appIdentifier, main)
                .getOrCreateAndGetSigningKeys();
        ProcessState.getInstance(this.main)
                .addState(ProcessState.PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS, null);
        List<JWTSigningKeyInfo> staticKeys =
                JWTSigningKey.getInstance(appIdentifier, main).getAllSigningKeys();
        // Both are assigned only once both reads succeeded: a failed read keeps what was read before. The static
        // keys are assigned first, and the dynamic keys, which say whether the caches are there, last: a reader in
        // read-only mode that finds no dynamic keys answers 503, while one that found them and no static keys yet
        // would answer a JWKS without the static keys (see getStaticKeys).
        this.staticKeys = staticKeys;
        this.dynamicKeys = dynamic;
        this.lastSuccessfulRefreshAt = System.currentTimeMillis();
        return dynamic;
    }

    // Called by the job of a core in read-only mode (SyncCoreConfigWithDb): re-reads an app's caches when they are
    // cold, or when a rotation is overdue, nothing valid or no static key is cached, and the poll interval has
    // passed. Each app is handled in its own try/catch, so that one app whose storage cannot be read stops neither
    // the other apps nor the job.
    public static void readAgainWhereDue(Main main) {
        for (ResourceDistributor.SingletonResource resource : main.getResourceDistributor()
                .getAllResourcesWithResourceKey(RESOURCE_KEY).values()) {
            SigningKeys signingKeys = (SigningKeys) resource;
            try {
                signingKeys.readAgainWhereDue();
            } catch (Exception e) {
                // Unexpected: the resource logs the failures it knows of. One app must not stop the others.
                Logging.warn(main, signingKeys.appIdentifier.getAsPublicTenantIdentifier(),
                        "Could not refresh the signing keys of app "
                                + signingKeys.appIdentifier.getAsPublicTenantIdentifier() + ": " + e.getMessage());
            }
        }
    }

    private void readAgainWhereDue() {
        if (StorageLayer.isStorageStillInitialising(main, appIdentifier)) {
            return;
        }
        try {
            if (!isRefreshDue()) {
                return;
            }
            refreshFromStorage();
            this.problemLogger.ok("The signing keys of app " + appIdentifier.getAsPublicTenantIdentifier()
                    + " can be read from the database again.");
        } catch (Exception e) {
            long now = System.currentTimeMillis();
            this.problemLogger.warn("Could not refresh the signing keys of app "
                    + appIdentifier.getAsPublicTenantIdentifier() + " from its database; the keys read before are "
                    + "kept (" + ProblemLogger.lastSuccessfulRead(this.lastSuccessfulRefreshAt, now) + "): "
                    + e.getMessage());
        }
    }

    private boolean isRefreshDue() throws TenantOrAppNotFoundException {
        List<KeyInfo> cachedDynamic = this.dynamicKeys;
        if (cachedDynamic == null || this.staticKeys == null) {
            // A cold cache is read at the next run of the job, without waiting for the poll interval.
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - this.lastReadOnlyModeRefreshAt < readOnlyModeKeyRefreshMillis) {
            return false;
        }
        List<KeyInfo> valid = cachedDynamic.stream().filter(k -> k.expiryTime >= now)
                .collect(Collectors.toList());
        if (valid.isEmpty()) {
            return true;
        }
        if (this.staticKeys.isEmpty()) {
            // A static JWT signing key can appear while this core runs: a read-write core creates it with the first
            // session that uses the static key. Nothing else would make this core look for it before the next
            // dynamic rotation, days away.
            return true;
        }
        CoreConfig config = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main);
        return now + AccessTokenSigningKey.getInstance(appIdentifier, main).getDynamicSigningKeyOverlapMS() >
                valid.get(0).createdAtTime + config.getAccessTokenDynamicSigningKeyUpdateIntervalInMillis();
    }

    public JWTSigningKeyInfo getSigningKeyById(String kid)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return this.getAllKeys().stream()
                .filter(jwtSigningKeyInfo -> Objects.equals(jwtSigningKeyInfo.keyId, kid)).findAny()
                .orElse(null);
    }

    public List<JWTSigningKeyInfo> getAllKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {

        return Stream.concat(
                Stream.concat(
                        getDynamicKeys().stream().map(Utils::getJWTSigningKeyInfoFromKeyInfo),
                        getStaticKeys().stream()
                ),
                readOnlyModeKey(true)
        ).collect(Collectors.toList());
    }

    // The key of read-only mode, published after the others (see ReadOnlyModeSigningKey). An empty stream when the
    // database has none. getAllKeys asks the resource, which reads the database for the key only at the first ask
    // (creating it on a core that is not in read-only mode): only a caller that holds no connection does that.
    // getAllKeysWithoutRefresh looks in memory only, and without creating the resource of an app that has none.
    private Stream<JWTSigningKeyInfo> readOnlyModeKey(boolean askTheResource)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException {
        JWTSigningKeyInfo info = askTheResource
                ? ReadOnlyModeSigningKey.getInstance(appIdentifier, main).get()
                : ReadOnlyModeSigningKey.getCached(appIdentifier, main);
        return info == null ? Stream.empty() : Stream.of(info);
    }

    // Cache-only variant of getAllKeys for verifying a token inside a storage transaction: never triggers the
    // rotation-window refresh in getDynamicKeys, so it acquires no DB connection on top of the one the
    // caller's transaction already holds. The refresh happens at the caller's pre-transaction warm-up, where
    // the thread holds no connection. Falls back to the refreshing path only when nothing is cached to serve.
    public List<JWTSigningKeyInfo> getAllKeysWithoutRefresh()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        List<KeyInfo> dynamic = null;
        List<KeyInfo> cached = this.dynamicKeys;
        if (cached != null) {
            dynamic = cached.stream().filter(k -> k.expiryTime >= System.currentTimeMillis())
                    .collect(Collectors.toList());
        }
        if (dynamic == null || dynamic.isEmpty()) {
            dynamic = getDynamicKeys();
        }
        return Stream.concat(
                Stream.concat(
                        dynamic.stream().map(Utils::getJWTSigningKeyInfoFromKeyInfo),
                        getStaticKeys().stream()
                ),
                readOnlyModeKey(false)
        ).collect(Collectors.toList());
    }

    public List<KeyInfo> getDynamicKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (ReadOnlyMode.isEnabled(main)) {
            // A request never waits for the database or for a refresh in read-only mode: the caches are read before
            // the core serves and re-read by the job (see refreshFromStorage and readAgainWhereDue(Main)).
            List<KeyInfo> cached = this.dynamicKeys;
            if (cached == null) {
                throw new ReadOnlyModeException("Read-only mode: the access token signing keys have not been read " +
                        "from the database yet.", ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
            }
            // This filters the list down to keys that can be used to verify tokens
            List<KeyInfo> res = cached.stream().filter(k -> k.expiryTime >= System.currentTimeMillis())
                    .collect(Collectors.toList());
            if (res.isEmpty()) {
                // The replica can be behind a rotation, or all its keys can have aged out. Never generate a
                // replacement or serve an expired key; the job re-reads them.
                throw new ReadOnlyModeException("Read-only mode: the database has no access token signing key for " +
                        "this app. A read-write core creates it.",
                        ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
            }
            // Even when a rotation is overdue the cached key stays valid through the overlap; the job looks for
            // the replacement.
            return res;
        }

        CoreConfig config = Config.getConfig(this.appIdentifier.getAsPublicTenantIdentifier(), main);

        if (this.dynamicKeys == null) {
            // cold start: nothing to serve stale, so wait for the (single) in-flight refresh
            updateKeyCacheIfNotChanged(Collections.emptyList());
        }

        // This filters the list down to keys that can be used to verify tokens
        List<KeyInfo> res = this.dynamicKeys.stream().filter(k -> k.expiryTime >= System.currentTimeMillis())
                .collect(Collectors.toList());

        // if we don't have any available keys
        if (res.size() == 0) {
            // nothing valid to serve, so wait for the refresh result
            updateKeyCacheIfNotChanged(
                    res.stream().map(Utils::getJWTSigningKeyInfoFromKeyInfo).collect(Collectors.toList()));
            return getDynamicKeys();
        }

        // if we should generate a key we can use after dynamicSigningKeyOverlapMS
        if (System.currentTimeMillis() +
                AccessTokenSigningKey.getInstance(appIdentifier, main).getDynamicSigningKeyOverlapMS() >
                res.get(0).createdAtTime + config.getAccessTokenDynamicSigningKeyUpdateIntervalInMillis()
        ) {
            List<JWTSigningKeyInfo> knownKeys =
                    res.stream().map(Utils::getJWTSigningKeyInfoFromKeyInfo).collect(Collectors.toList());
            if (tryUpdateKeyCacheIfNotChanged(knownKeys)) {
                return getDynamicKeys();
            }
            // another thread is already refreshing; the current key stays usable throughout the overlap
            // window, so serve it instead of queueing behind the refresh
        }

        return res;
    }

    public List<JWTSigningKeyInfo> getStaticKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (ReadOnlyMode.isEnabled(main)) {
            // The job loads the static keys; until then there are none to publish (and a static-key refresh is
            // answered with a retry by getStaticKeyForAlgorithm).
            List<JWTSigningKeyInfo> cached = this.staticKeys;
            return cached == null ? Collections.emptyList() : cached;
        }
        if (this.staticKeys == null) {
            refreshLock.lock();
            try {
                if (this.staticKeys == null) {
                    this.staticKeys = JWTSigningKey.getInstance(appIdentifier, main).getAllSigningKeys();
                }
            } finally {
                refreshLock.unlock();
            }
        }

        return this.staticKeys;
    }

    public JWTSigningKeyInfo getStaticKeyForAlgorithm(JWTSigningKey.SupportedAlgorithms algorithm)
            throws StorageQueryException, StorageTransactionLogicException, UnsupportedJWTSigningAlgorithmException,
            TenantOrAppNotFoundException {
        if (ReadOnlyMode.isEnabled(main)) {
            List<JWTSigningKeyInfo> cachedStaticKeys = this.staticKeys;
            if (cachedStaticKeys == null) {
                throw new ReadOnlyModeException("Read-only mode: the JWT signing keys have not been read from the " +
                        "database yet.", ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
            }
            for (JWTSigningKeyInfo cachedKey : cachedStaticKeys) {
                if (algorithm.equalsString(cachedKey.algorithm)) {
                    return cachedKey;
                }
            }
            // This core may not create one; a read-write core creates the static keys, and the job loads them.
            throw new ReadOnlyModeException("Read-only mode: the database has no JWT signing key for this app and " +
                    "this algorithm. A read-write core creates it.",
                    ReadOnlyMode.RETRY_AFTER_NOT_READ_YET_SECONDS);
        }
        // Static keys are never rotated, so a cached key for the algorithm is authoritative. This keeps the
        // steady state DB-free: token minting calls this while already holding a transaction connection, and
        // the getOrCreate below opens its own transaction - a second connection held on top of the first,
        // which deadlocks the pool at pool-size concurrent mints (see Session.refreshSessionHelper).
        List<JWTSigningKeyInfo> cachedStaticKeys = this.staticKeys;
        if (cachedStaticKeys != null) {
            for (JWTSigningKeyInfo cachedKey : cachedStaticKeys) {
                if (algorithm.equalsString(cachedKey.algorithm)) {
                    return cachedKey;
                }
            }
        }

        JWTSigningKeyInfo key = JWTSigningKey.getInstance(appIdentifier, main)
                .getOrCreateAndGetKeyForAlgorithm(algorithm);

        List<JWTSigningKeyInfo> keyCache = getAllKeys();
        // if the new key is not in the cache, we know we need to refresh it, except if something in the background
        // already refreshed it
        if (keyCache.stream().noneMatch(k -> Objects.equals(k.keyId, key.keyId))) {
            updateKeyCacheIfNotChanged(keyCache);
        }

        return key;
    }

    public KeyInfo getLatestIssuedDynamicKey()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return pickKeyForSigning(getDynamicKeys());
    }

    // Cache-only variant for token minting inside a storage transaction: never triggers a cache refresh, so
    // it acquires no DB connection on top of the one the caller's transaction already holds. During a
    // rotation window this serves the outgoing key, which remains valid for signing throughout the overlap
    // period; the refresh itself happens at the pre-transaction warm-up (Session's getAllKeys() call) where
    // the thread holds no connection. Falls back to the refreshing path only when nothing is cached to serve.
    public KeyInfo getLatestIssuedDynamicKeyWithoutRefresh()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        List<KeyInfo> cached = this.dynamicKeys;
        if (cached != null) {
            List<KeyInfo> valid = cached.stream().filter(k -> k.expiryTime >= System.currentTimeMillis())
                    .collect(Collectors.toList());
            if (!valid.isEmpty()) {
                return pickKeyForSigning(valid);
            }
        }
        return getLatestIssuedDynamicKey();
    }

    private KeyInfo pickKeyForSigning(List<KeyInfo> dynamicKeys)
            throws TenantOrAppNotFoundException {
        CoreConfig config = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main);

        KeyInfo latest = dynamicKeys.get(0);
        if (dynamicKeys.size() > 1 && // if we have more than 1 available
                latest.createdAtTime +
                        AccessTokenSigningKey.getInstance(appIdentifier, main).getDynamicSigningKeyOverlapMS() >
                        System.currentTimeMillis() &&  // the latest isn't old enough
                System.currentTimeMillis() < dynamicKeys.get(1).createdAtTime +
                        config.getAccessTokenDynamicSigningKeyUpdateIntervalInMillis() // the one before can still be
            // used to
            // sign
        ) {
            return dynamicKeys.get(1);
        } else {
            return latest;
        }
    }

    public long getCacheDurationInSeconds()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return getCacheDurationInSeconds(getDynamicKeys());
    }

    private long getCacheDurationInSeconds(List<KeyInfo> dynamicKeys) throws TenantOrAppNotFoundException {
        CoreConfig config = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main);

        KeyInfo latest = dynamicKeys.get(0);

        long timeLeftForNewKeyCreation = (
                latest.createdAtTime
                        + config.getAccessTokenDynamicSigningKeyUpdateIntervalInMillis()
                        - AccessTokenSigningKey.getInstance(appIdentifier, main).getDynamicSigningKeyOverlapMS()
                        - System.currentTimeMillis()) / 1000;
        // The dedicated key can be replaced independently of the dynamic-key rotation schedule. Bound every
        // publisher, including read-write cores and answers sent before the dedicated key has been created.
        long cacheSeconds = ReadOnlyModeSigningKey.JWKS_MAX_AGE_SECONDS;
        if (!ReadOnlyMode.isEnabled(main) || timeLeftForNewKeyCreation > 0) {
            cacheSeconds = Math.min(cacheSeconds, timeLeftForNewKeyCreation);
        } else {
            // Rotation is overdue and this core can only poll for the replacement: a verifier that takes this
            // answer has to come back by the time the core may poll again, so that a poll plus a cached answer
            // stay below the overlap window.
            long millisUntilNextPoll = this.lastReadOnlyModeRefreshAt + readOnlyModeKeyRefreshMillis
                    - System.currentTimeMillis();
            long cacheMillis = Math.min(readOnlyModeKeyRefreshMillis, Math.max(millisUntilNextPoll, 1000));
            cacheSeconds = cacheMillis / 1000;
        }
        return Math.max(cacheSeconds, 1);
    }

    public long getDynamicSigningKeyExpiryTime()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        long createdAtTime = getLatestIssuedDynamicKey().createdAtTime;
        return createdAtTime + Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main)
                .getAccessTokenDynamicSigningKeyUpdateIntervalInMillis();
    }

    // Blocking single-flight refresh: waits for refreshLock, so use it only from callers that NEED the
    // refresh result - a cold start (nothing cached) or the unknown-kid verification path (AccessToken).
    // Once the lock is acquired, the all-known check below skips the DB trip if another thread already
    // refreshed while we waited.
    public void updateKeyCacheIfNotChanged(List<JWTSigningKeyInfo> oldKeyInfo)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        refreshLock.lock();
        try {
            updateKeyCacheIfNotChangedLocked(oldKeyInfo);
        } finally {
            refreshLock.unlock();
        }
    }

    // Non-blocking single-flight refresh for callers that can serve the stale cache (the rotation-window
    // path in getDynamicKeys): refresh only if no other thread is already at it. Returns whether this thread
    // performed (or at least got to skip-check) the refresh; false means one is in flight elsewhere.
    private boolean tryUpdateKeyCacheIfNotChanged(List<JWTSigningKeyInfo> oldKeyInfo)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (!refreshLock.tryLock()) {
            return false;
        }
        try {
            updateKeyCacheIfNotChangedLocked(oldKeyInfo);
        } finally {
            refreshLock.unlock();
        }
        return true;
    }

    // Only one thread refreshes the cache at a time; if multiple threads try at the same time, we avoid
    // multiple trips to the DB by checking if their info is up-to-date, i.e.: if all currently cached keys
    // were known to them. (Read-write locks would not help here: getDynamicKeys would have to upgrade from
    // the read lock to the write lock, which ReentrantReadWriteLock cannot do - and the point is that readers
    // never wait at all.)
    private void updateKeyCacheIfNotChangedLocked(List<JWTSigningKeyInfo> oldKeyInfo)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        // Taken as the time of this refresh whether or not the caches are read below: the poll interval of a
        // read-only core is measured from the attempt that read them.
        this.lastReadOnlyModeRefreshAt = System.currentTimeMillis();
        // a static legacy key moves into the JWT signing keys read below, so move it before reading either kind
        AccessTokenSigningKey.getInstance(appIdentifier, main).ensureLegacyKeyTransferred();
        if (this.dynamicKeys == null ||
                // First we disregard expired keys - it doesn't matter if they were known or not
                this.dynamicKeys.stream().filter(k -> k.expiryTime >= System.currentTimeMillis())
                        // then check if all keys currently in the cache exists in the parameter
                        .allMatch(storedKey -> oldKeyInfo.stream()
                                .anyMatch(oldKey -> Objects.equals(oldKey.keyId, storedKey.id)))) {
            // key has not changed since we previously tried to use it... So we update it from the db, creating a new
            // key if necessary
            ProcessState.getInstance(this.main)
                    .addState(ProcessState.PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS, null);
            this.dynamicKeys = AccessTokenSigningKey.getInstance(appIdentifier, main).getOrCreateAndGetSigningKeys();
        }

        if (this.staticKeys == null ||
                // we want to refresh if all keys we are storing were known before
                this.staticKeys.stream().allMatch(storedKey -> oldKeyInfo.stream()
                        .anyMatch(oldKey -> Objects.equals(oldKey.keyId, storedKey.keyId)))) {
            // key has not changed since we previously tried to use it... So we update it from the db
            ProcessState.getInstance(this.main)
                    .addState(ProcessState.PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS, null);
            this.staticKeys = JWTSigningKey.getInstance(appIdentifier, main).getAllSigningKeys();
        }
        this.lastSuccessfulRefreshAt = System.currentTimeMillis();
    }

    /**
     * Used to return public keys that a JWT verifier will use. Note returns an empty array if there are no keys in
     * storage.
     *
     * @return JSON array containing the JWKs
     * @throws StorageQueryException            If there is an error interacting with the database
     * @throws StorageTransactionLogicException If there is an error interacting with the database
     * @throws NoSuchAlgorithmException         If there is an error when using Java's cryptography packages
     * @throws InvalidKeySpecException          If there is an error when using Java's cryptography packages
     */
    public List<JsonObject> getJWKS() throws StorageQueryException, StorageTransactionLogicException,
            NoSuchAlgorithmException, InvalidKeySpecException, UnsupportedJWTSigningAlgorithmException,
            TenantOrAppNotFoundException {
        return toJWKS(this.getAllKeys());
    }

    // The JWKS body and its cache lifetime, computed from the same dynamic keys: a refresh by another thread between
    // the two would pair a body without the new key with a lifetime computed from it.
    public JWKSWithCacheDuration getJWKSWithCacheDuration() throws StorageQueryException,
            StorageTransactionLogicException, NoSuchAlgorithmException, InvalidKeySpecException,
            UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException {
        List<KeyInfo> dynamic = getDynamicKeys();
        List<JWTSigningKeyInfo> staticKeys = getStaticKeys();
        JWTSigningKeyInfo readOnlyModeKey = ReadOnlyModeSigningKey.getInstance(appIdentifier, main).get();
        List<JWTSigningKeyInfo> keys = new ArrayList<>();
        for (KeyInfo keyInfo : dynamic) {
            keys.add(Utils.getJWTSigningKeyInfoFromKeyInfo(keyInfo));
        }
        keys.addAll(staticKeys);
        if (readOnlyModeKey != null) {
            keys.add(readOnlyModeKey);
        }
        return new JWKSWithCacheDuration(toJWKS(keys), getCacheDurationInSeconds(dynamic),
                readOnlyModeKey != null);
    }

    public static class JWKSWithCacheDuration {
        public final List<JsonObject> jwks;
        public final long cacheDurationSeconds;
        // Whether the key of read-only mode was in this answer: JWKSPublicAPI bounds its cache lifetime when it is
        // missing.
        public final boolean hasReadOnlyModeKey;

        JWKSWithCacheDuration(List<JsonObject> jwks, long cacheDurationSeconds, boolean hasReadOnlyModeKey) {
            this.jwks = jwks;
            this.cacheDurationSeconds = cacheDurationSeconds;
            this.hasReadOnlyModeKey = hasReadOnlyModeKey;
        }
    }

    private List<JsonObject> toJWKS(List<JWTSigningKeyInfo> keys) throws NoSuchAlgorithmException,
            InvalidKeySpecException {
        List<JsonObject> jwks = new ArrayList<>();

        for (JWTSigningKeyInfo currentKeyInfo : keys) {
            // We only use asymmetric keys
            if (currentKeyInfo instanceof JWTAsymmetricSigningKeyInfo) {
                JWTSigningKey.SupportedAlgorithms algorithm = JWTSigningKey.SupportedAlgorithms
                        .valueOf(currentKeyInfo.algorithm);
                // TODO: In the future with more asymmetric algorithms [ES256 for example] we will need a provider
                // system for the public key + JWK - Nemi
                PublicKey publicKey = getPublicKeyFromString(((JWTAsymmetricSigningKeyInfo) currentKeyInfo).publicKey,
                        algorithm);

                if (publicKey instanceof RSAPublicKey) {
                    JsonObject jwk = new JsonObject();

                    // Most verifiers seem to expect kty and alg to be in upper case so forcing that here
                    jwk.addProperty("kty", algorithm.getAlgorithmType().toUpperCase());
                    jwk.addProperty("kid", currentKeyInfo.keyId);
                    jwk.addProperty("n", Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(toBytesUnsigned(((RSAPublicKey) publicKey).getModulus())));
                    jwk.addProperty("e", Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(toBytesUnsigned(((RSAPublicKey) publicKey).getPublicExponent())));
                    jwk.addProperty("alg", currentKeyInfo.algorithm.toUpperCase());
                    jwk.addProperty("use", "sig"); // We generate JWKs that are meant to be used for signature
                    // verification

                    jwks.add(jwk);
                } else {
                    // we don't do anything here because there could be other keys in the array
                    // that could still be valid.
                }
            }
        }

        return jwks;
    }

    public static class KeyInfo {
        public String id;
        public String value;
        public long createdAtTime;
        public long expiryTime;
        public String algorithm;


        KeyInfo(String id, String value, long createdAtTime, String algorithm) {
            this(id, value, createdAtTime, Long.MAX_VALUE, algorithm);
        }

        KeyInfo(String id, String value, long createdAtTime, long validityDuration, String algorithm) {
            this.id = id;
            this.value = value;
            this.createdAtTime = createdAtTime;
            this.expiryTime = createdAtTime + validityDuration;
            this.algorithm = algorithm;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || !(o instanceof KeyInfo)) return false;

            KeyInfo keyInfo = (KeyInfo) o;

            if (createdAtTime != keyInfo.createdAtTime) return false;
            if (expiryTime != keyInfo.expiryTime) return false;
            if (!id.equals(keyInfo.id)) return false;
            if (!value.equals(keyInfo.value)) return false;
            return algorithm.equals(keyInfo.algorithm);
        }

        @Override
        public int hashCode() {
            int result = id.hashCode();
            result = 31 * result + value.hashCode();
            result = 31 * result + (int) (createdAtTime ^ (createdAtTime >>> 32));
            result = 31 * result + (int) (expiryTime ^ (expiryTime >>> 32));
            result = 31 * result + algorithm.hashCode();
            return result;
        }
    }

    /**
     * Returns a byte array representation of the specified big integer
     * without the sign bit.
     *
     * @param bigInt The big integer to be converted. Must not be
     *               {@code null}.
     * @return A byte array representation of the big integer, without the
     * sign bit.
     */
    private static byte[] toBytesUnsigned(final BigInteger bigInt) {

        // Copied from Apache Commons Codec 1.8

        int bitlen = bigInt.bitLength();

        // round bitlen
        bitlen = ((bitlen + 7) >> 3) << 3;
        final byte[] bigBytes = bigInt.toByteArray();

        if (((bigInt.bitLength() % 8) != 0) && (((bigInt.bitLength() / 8) + 1) == (bitlen / 8))) {

            return bigBytes;

        }

        // set up params for copying everything but sign bit
        int startSrc = 0;
        int len = bigBytes.length;

        // if bigInt is exactly byte-aligned, just skip signbit in copy
        if ((bigInt.bitLength() % 8) == 0) {

            startSrc = 1;
            len--;
        }

        final int startDst = bitlen / 8 - len; // to pad w/ nulls as per spec
        final byte[] resizedBytes = new byte[bitlen / 8];
        System.arraycopy(bigBytes, startSrc, resizedBytes, startDst, len);
        return resizedBytes;
    }
}
