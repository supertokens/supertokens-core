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
 */

package io.supertokens.cacheInvalidation;

import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ResourceDistributor;
import io.supertokens.config.Config;
import io.supertokens.featureflag.EEFeatureFlagInterface;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.cacheInvalidation.CacheInvalidationListener;
import io.supertokens.pluginInterface.cacheInvalidation.CacheInvalidationSubscription;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.storageLayer.StorageLayer;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Tells the other core instances that share a database when something they cache has changed, so they reload it
 * right away instead of at their next periodic refresh. The periodic refreshes stay; this only shortens the delay.
 *
 * <p>Two things are covered: the app and tenant configs (refreshed every 60 s by SyncCoreConfigWithDb) and an app's
 * enabled paid features (read from the database every 4 hours). The write that changes them publishes a message in
 * its own transaction, so the others hear of it only once it has committed. A message is a hint, not data: the
 * receiver reloads from the database the same way its periodic refresh does.
 *
 * <p>Each instance subscribes once per database it uses. A storage calls {@link CacheInvalidationListener#onConnected}
 * after it starts listening (and after every reconnect); messages sent before that may have been missed, so the
 * receiver then reloads what that database holds. An instance ignores its own messages: it has already applied
 * the change. Messages are coalesced for {@link #DEBOUNCE_MS} and applied on one background thread.
 */
public class CacheInvalidation extends ResourceDistributor.SingletonResource {

    private static final String RESOURCE_KEY = "io.supertokens.cacheInvalidation.CacheInvalidation";
    private static final String VERSION = "1";
    private static final String FEATURE_FLAG = "ff";
    private static final String TENANT_CONFIG = "tc";
    static final long DEBOUNCE_MS = 200;

    private final Main main;
    private final String nodeId = UUID.randomUUID().toString();

    // subscriptions by storage instance: a reload that replaces a storage closes the old instance (and with it its
    // subscription), so identity is what tells us which ones are still current
    private final Map<Storage, CacheInvalidationSubscription> subscriptions = new IdentityHashMap<>();
    private final ReentrantLock subscriptionsLock = new ReentrantLock();

    private final ReentrantLock pendingLock = new ReentrantLock();
    private boolean tenantConfigsPending = false;
    private final Set<AppIdentifier> featureFlagAppsPending = new HashSet<>();
    private final Set<String> featureFlagUserPoolsPending = new HashSet<>();
    private boolean applyScheduled = false;
    private ScheduledExecutorService executor = null;
    private boolean shutDown = false;

    private CacheInvalidation(Main main) {
        this.main = main;
    }

    public static CacheInvalidation getInstance(Main main) {
        try {
            return (CacheInvalidation) main.getResourceDistributor()
                    .getResource(TenantIdentifier.BASE_TENANT, RESOURCE_KEY);
        } catch (TenantOrAppNotFoundException e) {
            return (CacheInvalidation) main.getResourceDistributor()
                    .setResource(TenantIdentifier.BASE_TENANT, RESOURCE_KEY, new CacheInvalidation(main));
        }
    }

    private static boolean isEnabled(Main main) {
        return Config.getBaseConfig(main).isCacheInvalidationNotificationsEnabled();
    }

    /**
     * Publishes, in the caller's transaction on the app's storage, that the app's enabled features changed.
     */
    public static void publishFeatureFlagChange_Transaction(Main main, SQLStorage storage, TransactionConnection con,
                                                            AppIdentifier appIdentifier)
            throws StorageQueryException {
        if (!isEnabled(main)) {
            return;
        }
        storage.publishCacheInvalidation_Transaction(con, String.join("|", VERSION,
                getInstance(main).nodeId, FEATURE_FLAG, appIdentifier.getConnectionUriDomain(),
                appIdentifier.getAppId()));
    }

    /**
     * Publishes, in the caller's transaction on the base storage, that a tenant, app or connection URI domain was
     * created, updated or deleted.
     */
    public static void publishTenantConfigChange_Transaction(Main main, SQLStorage baseStorage,
                                                             TransactionConnection con,
                                                             TenantIdentifier tenantIdentifier)
            throws StorageQueryException {
        if (!isEnabled(main)) {
            return;
        }
        baseStorage.publishCacheInvalidation_Transaction(con, String.join("|", VERSION,
                getInstance(main).nodeId, TENANT_CONFIG, tenantIdentifier.getConnectionUriDomain(),
                tenantIdentifier.getAppId(), tenantIdentifier.getTenantId()));
    }

    /**
     * Subscribes to every database the core currently uses (one subscription per user pool) and drops the
     * subscriptions of storages that are no longer used. Called whenever the set of storages may have changed.
     */
    public void syncSubscriptions() {
        if (!isEnabled(main)) {
            return;
        }
        subscriptionsLock.lock();
        try {
            if (shutDown) {
                return;
            }
            Set<Storage> current = Collections.newSetFromMap(new IdentityHashMap<>());
            for (List<TenantIdentifier> tenants : StorageLayer.getTenantsWithUniqueUserPoolId(main)) {
                try {
                    current.add(StorageLayer.getStorage(tenants.get(0), main));
                } catch (TenantOrAppNotFoundException e) {
                    // removed while we were looking; the next sync drops it
                }
            }
            Iterator<Map.Entry<Storage, CacheInvalidationSubscription>> it = subscriptions.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Storage, CacheInvalidationSubscription> entry = it.next();
                if (!current.contains(entry.getKey())) {
                    entry.getValue().close();
                    it.remove();
                }
            }
            for (Storage storage : current) {
                if (subscriptions.containsKey(storage) || !(storage instanceof SQLStorage)) {
                    continue;
                }
                String userPoolId = storage.getUserPoolId();
                try {
                    subscriptions.put(storage, ((SQLStorage) storage).subscribeToCacheInvalidations(
                            new Listener(userPoolId)));
                } catch (StorageQueryException e) {
                    Logging.error(main, TenantIdentifier.BASE_TENANT,
                            "Could not subscribe to cache invalidation messages; this database's settings are "
                                    + "refreshed periodically only: " + e.getMessage(), false, e);
                }
            }
        } finally {
            subscriptionsLock.unlock();
        }
    }

    /**
     * Stops the background thread and closes the subscriptions. Called when the core stops.
     */
    public static void shutdown(Main main) {
        CacheInvalidation instance;
        try {
            instance = (CacheInvalidation) main.getResourceDistributor()
                    .getResource(TenantIdentifier.BASE_TENANT, RESOURCE_KEY);
        } catch (TenantOrAppNotFoundException e) {
            return;
        }
        instance.subscriptionsLock.lock();
        try {
            instance.shutDown = true;
            for (CacheInvalidationSubscription subscription : instance.subscriptions.values()) {
                subscription.close();
            }
            instance.subscriptions.clear();
        } finally {
            instance.subscriptionsLock.unlock();
        }
        instance.pendingLock.lock();
        try {
            if (instance.executor != null) {
                instance.executor.shutdownNow();
            }
        } finally {
            instance.pendingLock.unlock();
        }
    }

    private final class Listener implements CacheInvalidationListener {
        private final String userPoolId;

        private Listener(String userPoolId) {
            this.userPoolId = userPoolId;
        }

        @Override
        public void onMessage(String payload) {
            String[] parts = payload.split("\\|", -1);
            if (parts.length < 3 || !VERSION.equals(parts[0])) {
                // a newer core in a mixed-version deployment; its change still arrives through the periodic refresh
                return;
            }
            if (nodeId.equals(parts[1])) {
                return;
            }
            if (FEATURE_FLAG.equals(parts[2]) && parts.length >= 5) {
                AppIdentifier app = new AppIdentifier(parts[3], parts[4]);
                schedule(() -> featureFlagAppsPending.add(app));
            } else if (TENANT_CONFIG.equals(parts[2])) {
                schedule(() -> tenantConfigsPending = true);
            }
        }

        @Override
        public void onConnected() {
            // anything committed before we listened may have been missed: reload what this database holds
            ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_LISTENING, null);
            boolean isBase = userPoolId.equals(StorageLayer.getBaseStorage(main).getUserPoolId());
            schedule(() -> {
                featureFlagUserPoolsPending.add(userPoolId);
                if (isBase) {
                    tenantConfigsPending = true;
                }
            });
        }
    }

    private void schedule(Runnable addPending) {
        pendingLock.lock();
        try {
            if (shutDown) {
                return;
            }
            addPending.run();
            if (!applyScheduled) {
                if (executor == null) {
                    executor = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "supertokens-cache-invalidation");
                        t.setDaemon(true);
                        return t;
                    });
                }
                applyScheduled = true;
                executor.schedule(this::apply, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
            }
        } finally {
            pendingLock.unlock();
        }
    }

    private void apply() {
        boolean tenantConfigs;
        Set<AppIdentifier> apps;
        Set<String> userPools;
        pendingLock.lock();
        try {
            tenantConfigs = tenantConfigsPending;
            apps = new HashSet<>(featureFlagAppsPending);
            userPools = new HashSet<>(featureFlagUserPoolsPending);
            tenantConfigsPending = false;
            featureFlagAppsPending.clear();
            featureFlagUserPoolsPending.clear();
            applyScheduled = false;
        } finally {
            pendingLock.unlock();
        }
        try {
            if (tenantConfigs) {
                // the same reload the periodic SyncCoreConfigWithDb does; it also reloads the resources (feature
                // flags included) of the tenants that changed
                MultitenancyHelper.getInstance(main)
                        .refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
            }
            if (!userPools.isEmpty()) {
                for (TenantConfig tenant : MultitenancyHelper.getInstance(main).getAllTenants()) {
                    if (!tenant.tenantIdentifier.getTenantId().equals(TenantIdentifier.DEFAULT_TENANT_ID)) {
                        continue;
                    }
                    AppIdentifier app = tenant.tenantIdentifier.toAppIdentifier();
                    try {
                        Storage storage = StorageLayer.getStorage(app.getAsPublicTenantIdentifier(), main);
                        if (userPools.contains(storage.getUserPoolId())) {
                            apps.add(app);
                        }
                    } catch (TenantOrAppNotFoundException e) {
                        // deleted meanwhile
                    }
                }
            }
            for (AppIdentifier app : apps) {
                reloadFeatureFlag(app);
            }
            ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, null);
        } catch (Exception e) {
            Logging.error(main, TenantIdentifier.BASE_TENANT,
                    "Applying cache invalidation messages failed; the periodic refresh will pick the changes up: "
                            + e.getMessage(), false, e);
        }
    }

    private void reloadFeatureFlag(AppIdentifier app) {
        try {
            EEFeatureFlagInterface eeFeatureFlag = FeatureFlag.getInstance(main, app).getEeFeatureFlagInstance();
            if (eeFeatureFlag == null) {
                return;
            }
            // makes the next read go to the database, then reads once so that read happens here, not in a request
            eeFeatureFlag.updateEnabledFeaturesValueReadFromDbTime(-1);
            eeFeatureFlag.getEnabledFeatures();
        } catch (TenantOrAppNotFoundException e) {
            // the app was deleted meanwhile
        } catch (StorageQueryException e) {
            Logging.error(main, app.getAsPublicTenantIdentifier(),
                    "Reloading the enabled features failed; the periodic refresh will pick the change up: "
                            + e.getMessage(), false, e);
        }
    }
}
