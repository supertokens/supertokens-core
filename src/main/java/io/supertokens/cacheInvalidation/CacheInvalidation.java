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
 *
 * <p>Nothing tells who sent a message: PostgreSQL lets any role that can connect to the database send one. A message
 * can only make the receiver reload, so what is bounded here is how often it reloads: the next reload starts no
 * sooner than {@link #MIN_APPLY_INTERVAL_MS} after the previous one ended, and at most
 * {@link #MAX_FEATURE_FLAG_APPS_PENDING} apps and {@link #MAX_TENANTS_PENDING} tenants are remembered one by one. A
 * message is also acted on only for what
 * the database it arrived on holds, which is where a core publishes it: the tenant configs on the base database,
 * an app's enabled features on the app's own database. So a role of one tenant's database cannot make the core
 * reload the tenant list or the enabled features of apps in other databases.
 */
public class CacheInvalidation extends ResourceDistributor.SingletonResource {

    private static final String RESOURCE_KEY = "io.supertokens.cacheInvalidation.CacheInvalidation";
    private static final String VERSION = "1";
    private static final String FEATURE_FLAG = "ff";
    private static final String TENANT_CONFIG = "tc";
    static final long DEBOUNCE_MS = 200;
    static final long MIN_APPLY_INTERVAL_MS = 1000;
    static final int MAX_FEATURE_FLAG_APPS_PENDING = 1000;
    // a tenant message names the tenant that changed, and up to this many are reloaded one by one, the way the
    // core that made the change reloads it; beyond that, or when no tenant is named, the whole tenant list is
    // refreshed once instead
    static final int MAX_TENANTS_PENDING = 20;
    private static final long SHUTDOWN_WAIT_SECONDS = 10;

    private final Main main;
    private final String nodeId = UUID.randomUUID().toString();

    // subscriptions by storage instance: a reload that replaces a storage closes the old instance (and with it its
    // subscription), so identity is what tells us which ones are still current
    private final Map<Storage, CacheInvalidationSubscription> subscriptions = new IdentityHashMap<>();
    private final ReentrantLock subscriptionsLock = new ReentrantLock();

    private final ReentrantLock pendingLock = new ReentrantLock();
    private boolean allTenantConfigsPending = false;
    private final Set<TenantIdentifier> tenantsPending = new LinkedHashSet<>();
    // app -> the user pools (databases) on which a message named it
    private final Map<AppIdentifier, Set<String>> featureFlagAppsPending = new HashMap<>();
    private final Set<String> featureFlagUserPoolsPending = new HashSet<>();
    // true from when a reload is scheduled until it has finished
    private boolean applyScheduled = false;
    private long nextApplyNotBeforeNanos = System.nanoTime();
    private ScheduledExecutorService executor = null;
    private volatile boolean shutDown = false;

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

    public static boolean isEnabled(Main main) {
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
            // called with the storages loaded (at startup, and after a reload under the resource distributor
            // lock), so the base storage is there to compare against
            String baseUserPoolId = StorageLayer.getBaseStorage(main).getUserPoolId();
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
                            new Listener(userPoolId, userPoolId.equals(baseUserPoolId))));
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
     * Closes the subscriptions and stops the background thread, waiting for a reload that is already running: it
     * may be loading a storage, which the caller is about to close along with the others. Called when the core
     * stops.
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
        ScheduledExecutorService executor;
        instance.pendingLock.lock();
        try {
            executor = instance.executor;
            if (executor != null) {
                executor.shutdownNow();
            }
        } finally {
            instance.pendingLock.unlock();
        }
        if (executor == null) {
            return;
        }
        try {
            if (!executor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Logging.error(main, TenantIdentifier.BASE_TENANT, "A reload started by a cache invalidation message "
                        + "is still running after " + SHUTDOWN_WAIT_SECONDS + " seconds; stopping without it.",
                        false);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private final class Listener implements CacheInvalidationListener {
        private final String userPoolId;
        // decided when the subscription is made: the listener thread must not look storages up itself, since a
        // reload on another thread can have them briefly missing, which would drop the message
        private final boolean isBaseDatabase;

        private Listener(String userPoolId, boolean isBaseDatabase) {
            this.userPoolId = userPoolId;
            this.isBaseDatabase = isBaseDatabase;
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
                schedule(() -> {
                    Set<String> namedOn = featureFlagAppsPending.get(app);
                    if (namedOn != null) {
                        namedOn.add(userPoolId);
                    } else if (featureFlagAppsPending.size() < MAX_FEATURE_FLAG_APPS_PENDING) {
                        // whether the app lives in this database is checked when the reload runs: by then a
                        // tenant config change that arrived with this message has been applied
                        featureFlagAppsPending.put(app, new HashSet<>(Set.of(userPoolId)));
                    } else {
                        // too many to remember one by one (the app is whatever the sender wrote): reload every
                        // app of this database instead
                        featureFlagUserPoolsPending.add(userPoolId);
                    }
                });
            } else if (TENANT_CONFIG.equals(parts[2])) {
                // the tenant configs live in the base database only; a core never publishes this anywhere else
                if (isBaseDatabase) {
                    TenantIdentifier tenant = parts.length >= 6
                            ? new TenantIdentifier(parts[3], parts[4], parts[5]) : null;
                    schedule(() -> {
                        if (tenant != null && tenantsPending.size() < MAX_TENANTS_PENDING) {
                            tenantsPending.add(tenant);
                        } else {
                            allTenantConfigsPending = true;
                        }
                    });
                }
            }
        }

        @Override
        public void onConnected() {
            // anything committed before we listened may have been missed: reload what this database holds
            ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_LISTENING, null);
            schedule(() -> {
                featureFlagUserPoolsPending.add(userPoolId);
                if (isBaseDatabase) {
                    allTenantConfigsPending = true;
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
            scheduleApplyIfPending();
        } finally {
            pendingLock.unlock();
        }
    }

    // Called with pendingLock held. One reload at a time, and the next one starts no sooner than
    // MIN_APPLY_INTERVAL_MS (or, if that is longer, the time the previous one took) after the previous one ended:
    // however many messages arrive, reloading takes at most half of the time. What arrives in the meantime waits
    // for that next reload.
    private void scheduleApplyIfPending() {
        if (shutDown || applyScheduled) {
            return;
        }
        if (!allTenantConfigsPending && tenantsPending.isEmpty() && featureFlagAppsPending.isEmpty()
                && featureFlagUserPoolsPending.isEmpty()) {
            return;
        }
        if (executor == null) {
            executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "supertokens-cache-invalidation");
                t.setDaemon(true);
                return t;
            });
        }
        applyScheduled = true;
        long untilNextAllowedMs = TimeUnit.NANOSECONDS.toMillis(nextApplyNotBeforeNanos - System.nanoTime());
        executor.schedule(this::apply, Math.max(DEBOUNCE_MS, untilNextAllowedMs), TimeUnit.MILLISECONDS);
    }

    private void apply() {
        boolean allTenantConfigs;
        List<TenantIdentifier> tenants;
        Map<AppIdentifier, Set<String>> appsNamed;
        Set<String> userPools;
        pendingLock.lock();
        try {
            allTenantConfigs = allTenantConfigsPending;
            tenants = new ArrayList<>(tenantsPending);
            appsNamed = new HashMap<>(featureFlagAppsPending);
            userPools = new HashSet<>(featureFlagUserPoolsPending);
            allTenantConfigsPending = false;
            tenantsPending.clear();
            featureFlagAppsPending.clear();
            featureFlagUserPoolsPending.clear();
        } finally {
            pendingLock.unlock();
        }
        long startedNanos = System.nanoTime();
        try {
            if (shutDown) {
                return;
            }
            MultitenancyHelper multitenancy = MultitenancyHelper.getInstance(main);
            if (allTenantConfigs) {
                // the same reload the periodic SyncCoreConfigWithDb does; it also reloads the resources (feature
                // flags included) of the tenants that changed
                multitenancy.refreshTenantsInCoreBasedOnChangesInCoreConfigOrIfTenantListChanged(true);
            } else if (!tenants.isEmpty()) {
                // the same reload the core that made the change does: only the named tenants (and, for an app
                // or a connection URI domain, the tenants under it) are compared with the database instead of
                // every tenant, all against one read of it, with at most one reload for all of them. A tenant
                // that is not in the database or this core, or is unchanged, reloads nothing.
                List<TenantIdentifier> tenantsThatChanged = multitenancy.refreshAfterKnownTenantChanges(tenants);
                multitenancy.incrementalReloadResources(tenantsThatChanged);
            }
            Set<AppIdentifier> apps = appsToReloadFeaturesOf(appsNamed, userPools);
            for (AppIdentifier app : apps) {
                if (shutDown) {
                    return;
                }
                reloadFeatureFlag(app);
            }
            ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.CACHE_INVALIDATION_APPLIED, null);
        } catch (Exception e) {
            Logging.error(main, TenantIdentifier.BASE_TENANT,
                    "Applying cache invalidation messages failed; the periodic refresh will pick the changes up: "
                            + e.getMessage(), false, e);
        } finally {
            pendingLock.lock();
            try {
                long finishedNanos = System.nanoTime();
                nextApplyNotBeforeNanos = finishedNanos + Math.max(
                        TimeUnit.MILLISECONDS.toNanos(MIN_APPLY_INTERVAL_MS), finishedNanos - startedNanos);
                applyScheduled = false;
                scheduleApplyIfPending();
            } finally {
                pendingLock.unlock();
            }
        }
    }

    // Looked up under the resource distributor lock: a storage reload on another thread clears and re-adds the
    // storages under it, and an app looked up in between would be taken for one this core doesn't have.
    private Set<AppIdentifier> appsToReloadFeaturesOf(Map<AppIdentifier, Set<String>> appsNamed,
                                                      Set<String> userPools)
            throws ResourceDistributor.FuncException {
        // A message names whatever app its sender wrote, and looking up an app this core doesn't have walks every
        // resource before it fails. So the named apps are first checked against this core's tenant list, which is
        // read without a lock: under the lock only apps this core has are looked up, and with none of them (and
        // no database to reload every app of) the lock isn't taken at all.
        Set<AppIdentifier> appsOfThisCore = new HashSet<>();
        for (TenantConfig tenant : MultitenancyHelper.getInstance(main).getAllTenants()) {
            appsOfThisCore.add(tenant.tenantIdentifier.toAppIdentifier());
        }
        Map<AppIdentifier, Set<String>> knownAppsNamed = new HashMap<>();
        for (Map.Entry<AppIdentifier, Set<String>> named : appsNamed.entrySet()) {
            if (appsOfThisCore.contains(named.getKey())) {
                knownAppsNamed.put(named.getKey(), named.getValue());
            }
        }
        if (knownAppsNamed.isEmpty() && userPools.isEmpty()) {
            return new HashSet<>();
        }
        return main.getResourceDistributor().withResourceDistributorLock(() -> {
            Set<AppIdentifier> apps = new HashSet<>();
            for (Map.Entry<AppIdentifier, Set<String>> named : knownAppsNamed.entrySet()) {
                // only where a core publishes it: on the database the app's enabled features are stored in
                try {
                    Storage storage = StorageLayer.getStorage(named.getKey().getAsPublicTenantIdentifier(), main);
                    if (named.getValue().contains(storage.getUserPoolId())) {
                        apps.add(named.getKey());
                    }
                } catch (TenantOrAppNotFoundException e) {
                    // not an app of this core (deleted meanwhile, or never one)
                }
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
            return apps;
        });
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
