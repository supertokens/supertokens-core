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
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nullable;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    //
    // The caches hold the usable keys of every algorithm (see SigningKeyRows), each with its parsed key pair:
    // per-request code never parses a stored key.
    private volatile List<KeyInfo> dynamicKeys;
    private volatile JWTSigningKey.StaticKeys staticKeys;
    private final java.util.concurrent.locks.ReentrantLock refreshLock =
            new java.util.concurrent.locks.ReentrantLock();

    // When either cache was last loaded from storage. Every load counts. See reloadIfStale.
    private volatile long lastLoadTime = 0;
    // When a throttled reload, or a refresh of the dynamic keys for the JWKS, last failed on storage. The next
    // throttled reload waits for the throttle interval too, and the JWKS reads no storage until then, so that a
    // storage that fails is read at most once per interval, as one that works.
    private volatile long lastFailedThrottledReloadTime = 0;
    private static final long DEFAULT_THROTTLED_RELOAD_INTERVAL_MS = 30000;
    private static volatile long throttledReloadIntervalMS = DEFAULT_THROTTLED_RELOAD_INTERVAL_MS;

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

    @TestOnly
    public static void setThrottledReloadIntervalMS(@Nullable Long intervalMS) {
        throttledReloadIntervalMS = intervalMS == null ? DEFAULT_THROTTLED_RELOAD_INTERVAL_MS : intervalMS;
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
        TokenVerifier.forgetAppsOtherThan(main, apps);
    }

    private SigningKeys(AppIdentifier appIdentifier, Main main) {
        this.main = main;
        this.appIdentifier = appIdentifier;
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
                getDynamicKeys().stream().map(Utils::getJWTSigningKeyInfoFromKeyInfo),
                getStaticKeys().stream()
        ).collect(Collectors.toList());
    }

    // Cache-only variant of getAllKeys for verifying a token inside a storage transaction: never triggers the
    // rotation-window refresh in getDynamicKeys, so it acquires no DB connection on top of the one the
    // caller's transaction already holds. The refresh happens at the caller's pre-transaction warm-up, where
    // the thread holds no connection. Falls back to the refreshing path only when nothing is cached to serve.
    public List<JWTSigningKeyInfo> getAllKeysWithoutRefresh()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return Stream.concat(
                getDynamicKeysWithoutRefresh().stream().map(Utils::getJWTSigningKeyInfoFromKeyInfo),
                getStaticKeys().stream()
        ).collect(Collectors.toList());
    }

    private List<KeyInfo> getDynamicKeysWithoutRefresh()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        List<KeyInfo> cached = this.dynamicKeys;
        if (cached != null) {
            List<KeyInfo> dynamic = unexpired(cached);
            if (!dynamic.isEmpty()) {
                return dynamic;
            }
        }
        return getDynamicKeys();
    }

    /**
     * The public key that verifies tokens carrying the given kid, or null if no usable key has it. Refreshes the
     * dynamic keys when that is due, as {@link #getAllKeys()} does.
     */
    @Nullable
    public SigningPublicKey getVerificationKey(String kid)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return findVerificationKey(getDynamicKeys(), getStaticKeysSnapshot(), kid);
    }

    /**
     * Cache-only variant of {@link #getVerificationKey(String)}, for verifying a token inside a storage
     * transaction. It reads what this instance holds in memory and never loads, so the caller must have warmed
     * this instance before: a key that is not in memory is not found.
     */
    @Nullable
    public SigningPublicKey getVerificationKeyWithoutRefresh(String kid) {
        List<KeyInfo> cachedDynamicKeys = this.dynamicKeys;
        return findVerificationKey(cachedDynamicKeys == null ? Collections.emptyList() : unexpired(cachedDynamicKeys),
                this.staticKeys, kid);
    }

    @Nullable
    private static SigningPublicKey findVerificationKey(List<KeyInfo> dynamic,
                                                        @Nullable JWTSigningKey.StaticKeys staticKeys, String kid) {
        if (kid == null) {
            return null;
        }
        for (KeyInfo key : dynamic) {
            if (kid.equals(key.id)) {
                return key.getKeyPair().getPublicKey();
            }
        }
        SigningKeyPair staticKeyPair = staticKeys == null ? null : staticKeys.keyPairs.get(kid);
        return staticKeyPair == null ? null : staticKeyPair.getPublicKey();
    }

    private static List<KeyInfo> unexpired(List<KeyInfo> keys) {
        long now = System.currentTimeMillis();
        return keys.stream().filter(k -> k.expiryTime >= now).collect(Collectors.toList());
    }

    private static List<KeyInfo> keysOf(List<KeyInfo> keys, SigningAlgorithm algorithm) {
        return keys.stream().filter(k -> k.getSigningAlgorithm() == algorithm).collect(Collectors.toList());
    }

    // Whether a key of the algorithm exists that can sign, or will once its overlap has passed. Only compares
    // creation times: the cached keys are all usable.
    private boolean hasKeyAbleToSign(List<KeyInfo> keys, SigningAlgorithm algorithm)
            throws TenantOrAppNotFoundException {
        CoreConfig config = Config.getConfig(this.appIdentifier.getAsPublicTenantIdentifier(), main);
        return SigningKeyRows.hasKeyAbleToSign(keys, algorithm, System.currentTimeMillis(),
                config.getAccessTokenDynamicSigningKeyUpdateIntervalInMillis(),
                AccessTokenSigningKey.getInstance(appIdentifier, main).getDynamicSigningKeyOverlapMS());
    }

    /**
     * The usable dynamic keys of every algorithm that can still verify a token, newest first.
     */
    public List<KeyInfo> getDynamicKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (this.dynamicKeys == null) {
            // cold start: nothing to serve stale, so wait for the (single) in-flight refresh
            updateKeyCacheIfNotChanged(Collections.emptyList());
        }

        // This filters the list down to keys that can be used to verify tokens
        List<KeyInfo> res = unexpired(this.dynamicKeys);

        // A refresh is due when a required algorithm has no key, or when the next key of one should be generated,
        // so that we can use it after dynamicSigningKeyOverlapMS
        List<SigningAlgorithm> required = SigningKeyRows.requiredAlgorithms(main, appIdentifier);
        boolean hasNothingToServe = false;
        boolean refreshDue = false;
        for (SigningAlgorithm algorithm : required) {
            if (keysOf(res, algorithm).isEmpty()) {
                hasNothingToServe = true;
                refreshDue = true;
            } else if (!hasKeyAbleToSign(res, algorithm)) {
                refreshDue = true;
            }
        }
        if (!refreshDue) {
            return res;
        }

        List<JWTSigningKeyInfo> known = res.stream().map(Utils::getJWTSigningKeyInfoFromKeyInfo)
                .collect(Collectors.toList());
        if (hasNothingToServe) {
            // nothing valid to serve for a required algorithm, so wait for the refresh result
            updateKeyCacheIfNotChanged(known);
        } else if (!tryUpdateKeyCacheIfNotChanged(known)) {
            // another thread is already refreshing; the current keys stay usable throughout the overlap
            // window, so serve them instead of queueing behind the refresh
            return res;
        }

        // One refresh per call at most. If a required algorithm is still without a key able to sign, the next call
        // tries again.
        res = unexpired(this.dynamicKeys);
        for (SigningAlgorithm algorithm : required) {
            if (!hasKeyAbleToSign(res, algorithm)) {
                Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                        "No " + algorithm.getName() + " dynamic signing key able to sign after a refresh of the "
                                + "signing keys. Serving the cached keys.");
            }
        }
        return res;
    }

    public List<JWTSigningKeyInfo> getStaticKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return getStaticKeysSnapshot().keys;
    }

    private JWTSigningKey.StaticKeys getStaticKeysSnapshot()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (this.staticKeys == null) {
            refreshLock.lock();
            try {
                if (this.staticKeys == null) {
                    this.staticKeys = JWTSigningKey.getInstance(appIdentifier, main).loadStaticKeys();
                    this.lastLoadTime = System.currentTimeMillis();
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
        // Static keys are never rotated, so a cached key for the algorithm is authoritative. This keeps the
        // steady state DB-free: token minting calls this while already holding a transaction connection, and
        // the getOrCreate below opens its own transaction - a second connection held on top of the first,
        // which deadlocks the pool at pool-size concurrent mints (see Session.refreshSessionHelper).
        JWTSigningKey.StaticKeys cachedStaticKeys = this.staticKeys;
        if (cachedStaticKeys != null) {
            for (JWTSigningKeyInfo cachedKey : cachedStaticKeys.keys) {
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

    /**
     * The app's static key of an algorithm. A cached key is served without touching storage. A missing key is
     * created, whether or not the app's settings name the algorithm: under the refresh lock, so that concurrent
     * first calls cost one transaction, and in a transaction that never adds a second key (see
     * {@link JWTSigningKey}). Both caches are then reloaded.
     */
    public JWTSigningKeyInfo getStaticKeyForAlgorithm(SigningAlgorithm algorithm)
            throws StorageQueryException, StorageTransactionLogicException, UnsupportedJWTSigningAlgorithmException,
            TenantOrAppNotFoundException {
        if (algorithm == SigningAlgorithm.RS256) {
            return getStaticKeyForAlgorithm(JWTSigningKey.SupportedAlgorithms.RS256);
        }

        JWTSigningKeyInfo cachedKey = cachedStaticKey(algorithm);
        if (cachedKey != null) {
            return cachedKey;
        }

        // taken before any pool connection: see the lock order in JWTSigningKey
        refreshLock.lock();
        try {
            cachedKey = cachedStaticKey(algorithm);
            if (cachedKey != null) {
                return cachedKey;
            }
            JWTSigningKey.getInstance(appIdentifier, main).createFirstKeyIfMissing(algorithm);
            loadBothCachesLocked(Collections.emptyList());
            cachedKey = cachedStaticKey(algorithm);
            if (cachedKey == null) {
                throw new IllegalStateException("No " + algorithm.getName() + " static signing key after creating it");
            }
            return cachedKey;
        } finally {
            refreshLock.unlock();
        }
    }

    @Nullable
    private JWTSigningKeyInfo cachedStaticKey(SigningAlgorithm algorithm) {
        JWTSigningKey.StaticKeys cachedStaticKeys = this.staticKeys;
        if (cachedStaticKeys != null) {
            for (JWTSigningKeyInfo cachedKey : cachedStaticKeys.keys) {
                if (cachedStaticKeys.keyPairs.get(cachedKey.keyId).getAlgorithm() == algorithm) {
                    return cachedKey;
                }
            }
        }
        return null;
    }

    /**
     * The parsed key pair of a static key this instance has cached, or null.
     */
    @Nullable
    public SigningKeyPair getCachedStaticKeyPair(String kid) {
        JWTSigningKey.StaticKeys cachedStaticKeys = this.staticKeys;
        return cachedStaticKeys == null ? null : cachedStaticKeys.keyPairs.get(kid);
    }

    public KeyInfo getLatestIssuedDynamicKey()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return pickKeyForSigning(keysOf(getDynamicKeys(), SigningAlgorithm.RS256));
    }

    /**
     * The dynamic key of an algorithm to sign with now. For an algorithm the app's settings don't name, the key is
     * created on first use, and the next one when none can sign any more: under the refresh lock, so that concurrent
     * first calls cost one transaction. Both caches are then reloaded.
     */
    public KeyInfo getLatestIssuedDynamicKey(SigningAlgorithm algorithm)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (algorithm == SigningAlgorithm.RS256) {
            return getLatestIssuedDynamicKey();
        }

        // refreshes the keys of the algorithms the settings name
        List<KeyInfo> keys = keysOf(getDynamicKeys(), algorithm);
        if (!isOnDemandKeyDue(keys, algorithm)) {
            return pickKeyForSigning(keys);
        }

        // taken before any pool connection
        refreshLock.lock();
        try {
            keys = keysOf(unexpired(this.dynamicKeys), algorithm);
            if (isOnDemandKeyDue(keys, algorithm)) {
                loadBothCachesLocked(Collections.singletonList(algorithm));
                keys = keysOf(unexpired(this.dynamicKeys), algorithm);
            }
        } finally {
            refreshLock.unlock();
        }
        if (keys.isEmpty()) {
            throw new UnsupportedJWTSigningAlgorithmException();
        }
        return pickKeyForSigning(keys);
    }

    // getDynamicKeys keeps the series of the required algorithms going. The key of any other algorithm is
    // created when it is asked for.
    private boolean isOnDemandKeyDue(List<KeyInfo> keysOfAlgorithm, SigningAlgorithm algorithm)
            throws TenantOrAppNotFoundException {
        if (keysOfAlgorithm.isEmpty()) {
            return true;
        }
        return !SigningKeyRows.requiredAlgorithms(main, appIdentifier).contains(algorithm)
                && !hasKeyAbleToSign(keysOfAlgorithm, algorithm);
    }

    // Cache-only variant for token minting inside a storage transaction: never triggers a cache refresh, so
    // it acquires no DB connection on top of the one the caller's transaction already holds. During a
    // rotation window this serves the outgoing key, which remains valid for signing throughout the overlap
    // period; the refresh itself happens at the pre-transaction warm-up (Session's getAllKeys() call) where
    // the thread holds no connection. Falls back to the refreshing path only when nothing is cached to serve.
    public KeyInfo getLatestIssuedDynamicKeyWithoutRefresh()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        return getLatestIssuedDynamicKeyWithoutRefresh(SigningAlgorithm.RS256);
    }

    public KeyInfo getLatestIssuedDynamicKeyWithoutRefresh(SigningAlgorithm algorithm)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        List<KeyInfo> cached = this.dynamicKeys;
        if (cached != null) {
            List<KeyInfo> valid = keysOf(unexpired(cached), algorithm);
            if (!valid.isEmpty()) {
                return pickKeyForSigning(valid);
            }
        }
        return getLatestIssuedDynamicKey(algorithm);
    }

    // The keys are those of one algorithm, newest first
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

    /**
     * The JWKS max-age: the time until the next dynamic key is due, taking the soonest over every algorithm that
     * has a dynamic key still in its signing window. One second, the minimum, while a key is due and could not be
     * created because storage fails.
     */
    public long getCacheDurationInSeconds()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        CoreConfig config = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main);
        long updateInterval = config.getAccessTokenDynamicSigningKeyUpdateIntervalInMillis();
        long overlap = AccessTokenSigningKey.getInstance(appIdentifier, main).getDynamicSigningKeyOverlapMS();
        long now = System.currentTimeMillis();

        // only the public JWKS API asks for this, right after getJWKS: it must not fail where that didn't
        List<KeyInfo> dynamicKeys = getDynamicKeysOrServeCachedKeys();
        long timeLeftForNewKeyCreation = Long.MAX_VALUE;
        Set<SigningAlgorithm> seen = EnumSet.noneOf(SigningAlgorithm.class);
        for (KeyInfo key : dynamicKeys) {
            // newest first, so the first key of each algorithm is its latest
            if (seen.add(key.getSigningAlgorithm()) && now < key.createdAtTime + updateInterval) {
                timeLeftForNewKeyCreation = Math.min(timeLeftForNewKeyCreation,
                        (key.createdAtTime + updateInterval - overlap - now) / 1000);
            }
        }
        if (timeLeftForNewKeyCreation == Long.MAX_VALUE) {
            return 1;
        }
        return Math.max(timeLeftForNewKeyCreation, 1); // minimum 1 second of cache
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
            this.lastLoadTime = System.currentTimeMillis();
        }

        if (this.staticKeys == null ||
                // we want to refresh if all keys we are storing were known before
                this.staticKeys.keys.stream().allMatch(storedKey -> oldKeyInfo.stream()
                        .anyMatch(oldKey -> Objects.equals(oldKey.keyId, storedKey.keyId)))) {
            // key has not changed since we previously tried to use it... So we update it from the db
            ProcessState.getInstance(this.main)
                    .addState(ProcessState.PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS, null);
            this.staticKeys = JWTSigningKey.getInstance(appIdentifier, main).loadStaticKeys();
            this.lastLoadTime = System.currentTimeMillis();
        }
    }

    // A load of both caches, whatever they hold. One process state per cache, as above. The dynamic load also
    // creates the next key of each given algorithm that has none able to sign.
    private void loadBothCachesLocked(List<SigningAlgorithm> onDemandAlgorithms)
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        AccessTokenSigningKey.getInstance(appIdentifier, main).ensureLegacyKeyTransferred();
        ProcessState.getInstance(this.main)
                .addState(ProcessState.PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS, null);
        this.dynamicKeys = AccessTokenSigningKey.getInstance(appIdentifier, main)
                .getOrCreateAndGetSigningKeys(onDemandAlgorithms);
        ProcessState.getInstance(this.main)
                .addState(ProcessState.PROCESS_STATE.UPDATING_ACCESS_TOKEN_SIGNING_KEYS, null);
        this.staticKeys = JWTSigningKey.getInstance(appIdentifier, main).loadStaticKeys();
        this.lastLoadTime = System.currentTimeMillis();
    }

    /**
     * The throttled reload. Each core instance caches an app's keys, and a key another instance created is only
     * seen at the next load. This reloads both caches when the last load is older than the throttle interval. It
     * never waits: if another thread holds the refresh lock, the caller uses the cache as it is.
     *
     * <p>
     * Only the JWKS and the OAuth kid-miss path call it. Signing and session verification never do, so their steady
     * state stays storage-free. It must not be called while holding a storage connection.
     * </p>
     *
     * <p>
     * A reload that fails on storage is thrown to the caller that ran it, and leaves the caches as they were. It
     * counts for the throttle like a load: the calls of the next interval don't read storage, and return false.
     * </p>
     *
     * @return whether this call reloaded the caches
     */
    public boolean reloadIfStale()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (!isThrottledReloadDue()) {
            return false;
        }
        if (!refreshLock.tryLock()) {
            return false;
        }
        try {
            if (!isThrottledReloadDue()) {
                // another thread reloaded, or failed to, between the check and the lock
                return false;
            }
            try {
                loadBothCachesLocked(Collections.emptyList());
            } catch (StorageQueryException | StorageTransactionLogicException | RuntimeException e) {
                this.lastFailedThrottledReloadTime = System.currentTimeMillis();
                throw e;
            }
            return true;
        } finally {
            refreshLock.unlock();
        }
    }

    private boolean isThrottledReloadDue() {
        return System.currentTimeMillis() - Math.max(this.lastLoadTime, this.lastFailedThrottledReloadTime)
                > throttledReloadIntervalMS;
    }

    // Whether a read of storage for the JWKS failed within the throttle interval
    private boolean isBackingOffAfterFailedReload() {
        return System.currentTimeMillis() - this.lastFailedThrottledReloadTime <= throttledReloadIntervalMS;
    }

    // The JWKS must not depend on storage while this instance has keys to serve: backend SDKs fetch it to verify
    // tokens without calling the core. So its reload is best effort. Only an instance with nothing cached reports
    // the failure, since it has no key to serve.
    private void reloadIfStaleOrServeCachedKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        try {
            reloadIfStale();
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            if (this.dynamicKeys == null || this.staticKeys == null) {
                throw e;
            }
            Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(),
                    "Could not reload the signing keys from storage for the JWKS. Serving the keys this instance "
                            + "has cached, and trying again in " + (throttledReloadIntervalMS / 1000)
                            + " seconds. A key created on another core instance since the last load is missing "
                            + "from the JWKS until then.", false, e);
        }
    }

    // The dynamic keys for the JWKS and its max-age. getDynamicKeys reads storage when the next key of a required
    // algorithm is due, or when one has no key left, and the keys in memory verify tokens just the same while that
    // read fails. So here it is best effort too: a failure is logged and starts the back-off of the throttled
    // reload, during which this reads no storage. Only an instance with no cached key to serve reports the failure.
    private List<KeyInfo> getDynamicKeysOrServeCachedKeys()
            throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException,
            UnsupportedJWTSigningAlgorithmException {
        if (isBackingOffAfterFailedReload()) {
            List<KeyInfo> cachedKeys = cachedKeysToServeForJWKS();
            if (!cachedKeys.isEmpty()) {
                return cachedKeys;
            }
        }
        try {
            return getDynamicKeys();
        } catch (StorageQueryException | StorageTransactionLogicException e) {
            List<KeyInfo> cachedKeys = cachedKeysToServeForJWKS();
            if (cachedKeys.isEmpty()) {
                throw e;
            }
            this.lastFailedThrottledReloadTime = System.currentTimeMillis();
            Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(),
                    "Could not refresh the dynamic signing keys from storage for the JWKS. Serving the keys this "
                            + "instance has cached, and trying again in " + (throttledReloadIntervalMS / 1000)
                            + " seconds. A signing key that is due is not created until then.", false, e);
            return cachedKeys;
        }
    }

    // The unexpired dynamic keys in memory, or nothing when either cache was never loaded: the JWKS is made of both
    private List<KeyInfo> cachedKeysToServeForJWKS() {
        List<KeyInfo> cachedDynamicKeys = this.dynamicKeys;
        if (cachedDynamicKeys == null || this.staticKeys == null) {
            return Collections.emptyList();
        }
        return unexpired(cachedDynamicKeys);
    }

    /**
     * Used to return public keys that a JWT verifier will use: the dynamic keys of every algorithm, newest first,
     * then the static keys. Note returns an empty array if there are no keys in storage.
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
        // so that a key created on another core instance shows up here within the throttle interval
        reloadIfStaleOrServeCachedKeys();

        List<JsonObject> jwks = new ArrayList<>();
        for (KeyInfo key : getDynamicKeysOrServeCachedKeys()) {
            addJWK(jwks, key.id, key.getKeyPair());
        }
        JWTSigningKey.StaticKeys staticKeysSnapshot = getStaticKeysSnapshot();
        for (JWTSigningKeyInfo key : staticKeysSnapshot.keys) {
            addJWK(jwks, key.keyId, staticKeysSnapshot.keyPairs.get(key.keyId));
        }
        return jwks;
    }

    private void addJWK(List<JsonObject> jwks, String kid, SigningKeyPair keyPair) {
        try {
            jwks.add(keyPair.getAlgorithm().toJwk(kid, keyPair.getPublicKey()));
        } catch (RuntimeException e) {
            // there could be other keys in the array that are still valid
            Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                    "Leaving signing key " + kid + " out of the JWKS: it could not be exported");
        }
    }

    public static class KeyInfo {
        public String id;
        // the stored key material, without the algorithm prefix a stored row may carry
        public String value;
        public long createdAtTime;
        public long expiryTime;
        // the algorithm's canonical name
        public String algorithm;
        // parsed once, when the row was read from storage
        private final transient SigningKeyPair keyPair;

        KeyInfo(String id, String value, long createdAtTime, long validityDuration, SigningKeyPair keyPair) {
            this.id = id;
            this.value = value;
            this.createdAtTime = createdAtTime;
            this.expiryTime = createdAtTime + validityDuration;
            this.algorithm = keyPair.getAlgorithm().getName();
            this.keyPair = keyPair;
        }

        public SigningAlgorithm getSigningAlgorithm() {
            return this.keyPair.getAlgorithm();
        }

        public SigningKeyPair getKeyPair() {
            return this.keyPair;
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
}
