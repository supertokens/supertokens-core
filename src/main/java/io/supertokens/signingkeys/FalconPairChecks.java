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

package io.supertokens.signingkeys;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Remembers, per app, the outcome of the Falcon pair check of each stored Falcon key, so that every row is checked
 * once on this instance and not on every cache load: the check costs a Falcon signature.
 *
 * <p>
 * This is a resource of its own because a config change of the app rebuilds {@link AccessTokenSigningKey},
 * {@link JWTSigningKey} and {@link SigningKeys}, and the outcomes have to survive that.
 * </p>
 *
 * <p>
 * The entries of dynamic and static rows are kept apart, because the two key caches load separately. A load
 * replaces its own table's entries with the outcomes of the rows it read, and leaves the other table's alone. Each
 * table's entries are an immutable map that is swapped whole. Two racing loads can drop each other's new outcomes;
 * the next load then checks those rows again.
 * </p>
 */
public class FalconPairChecks extends ResourceDistributor.SingletonResource {
    public static final String RESOURCE_KEY = "io.supertokens.signingKeys.FalconPairChecks";

    private volatile Map<String, Outcome> dynamicEntries = Collections.emptyMap();
    private volatile Map<String, Outcome> staticEntries = Collections.emptyMap();

    private FalconPairChecks() {
    }

    public static FalconPairChecks getInstance(AppIdentifier appIdentifier, Main main)
            throws TenantOrAppNotFoundException {
        return (FalconPairChecks) main.getResourceDistributor().getResource(appIdentifier, RESOURCE_KEY);
    }

    @TestOnly
    public static FalconPairChecks getInstance(Main main) {
        try {
            return getInstance(ResourceDistributor.getAppForTesting().toAppIdentifier(), main);
        } catch (TenantOrAppNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void loadForAllTenants(Main main, List<AppIdentifier> apps,
                                         List<TenantIdentifier> tenantsThatChanged) {
        Map<ResourceDistributor.KeyClass, ResourceDistributor.SingletonResource> existingResources =
                main.getResourceDistributor().getAllResourcesWithResourceKey(RESOURCE_KEY);
        Map<ResourceDistributor.KeyClass, ResourceDistributor.SingletonResource> newResources = new HashMap<>();
        for (AppIdentifier app : apps) {
            ResourceDistributor.KeyClass key = new ResourceDistributor.KeyClass(app, RESOURCE_KEY);
            ResourceDistributor.SingletonResource resource = existingResources.get(key);
            // an existing record is kept whatever tenantsThatChanged says: see the class comment
            newResources.put(key, resource != null ? resource : new FalconPairChecks());
        }
        main.getResourceDistributor().replaceResourcesWithResourceKey(RESOURCE_KEY, newResources);
    }

    /**
     * Starts the record of one load of the dynamic key table. Call {@link Load#finish()} once the load succeeded.
     */
    Load startDynamicLoad() {
        return new Load(true, new HashMap<>(this.dynamicEntries));
    }

    /**
     * Starts the record of one load of the static key table. Call {@link Load#finish()} once the load succeeded.
     */
    Load startStaticLoad() {
        return new Load(false, new HashMap<>(this.staticEntries));
    }

    @TestOnly
    public Map<String, Boolean> getDynamicEntries() {
        return outcomes(this.dynamicEntries);
    }

    @TestOnly
    public Map<String, Boolean> getStaticEntries() {
        return outcomes(this.staticEntries);
    }

    private static Map<String, Boolean> outcomes(Map<String, Outcome> entries) {
        Map<String, Boolean> result = new HashMap<>();
        entries.forEach((kid, outcome) -> result.put(kid, outcome.passed));
        return result;
    }

    private static String digest(String stored) {
        try {
            return Utils.hashSHA256(stored);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Outcome {
        private final String storedDigest;
        private final boolean passed;

        private Outcome(String storedDigest, boolean passed) {
            this.storedDigest = storedDigest;
            this.passed = passed;
        }
    }

    final class Load {
        private final boolean dynamic;
        private final Map<String, Outcome> previous;
        private final Map<String, Outcome> read = new HashMap<>();

        private Load(boolean dynamic, Map<String, Outcome> previous) {
            this.dynamic = dynamic;
            this.previous = previous;
        }

        /**
         * Forgets the rows read so far, because the load's transaction starts over. Their outcomes stay known.
         */
        void restart() {
            this.previous.putAll(this.read);
            this.read.clear();
        }

        /**
         * The pair check of a Falcon row this load read. Runs the check only if no earlier load recorded an outcome
         * for this kid and stored value.
         */
        boolean check(String kid, String stored, SigningKeyPair keyPair) {
            String storedDigest = digest(stored);
            Outcome outcome = this.read.get(kid);
            if (outcome == null || !outcome.storedDigest.equals(storedDigest)) {
                outcome = this.previous.get(kid);
            }
            if (outcome == null || !outcome.storedDigest.equals(storedDigest)) {
                outcome = new Outcome(storedDigest, SigningAlgorithm.falconKeyPairMatches(keyPair));
            }
            this.read.put(kid, outcome);
            return outcome.passed;
        }

        /**
         * Records a Falcon key this instance has just generated: it counts as passed without a check.
         */
        void generated(String kid, String stored) {
            this.read.put(kid, new Outcome(digest(stored), true));
        }

        /**
         * Makes the rows this load read its table's entries.
         */
        void finish() {
            Map<String, Outcome> entries = Collections.unmodifiableMap(new HashMap<>(this.read));
            if (this.dynamic) {
                FalconPairChecks.this.dynamicEntries = entries;
            } else {
                FalconPairChecks.this.staticEntries = entries;
            }
        }
    }
}
