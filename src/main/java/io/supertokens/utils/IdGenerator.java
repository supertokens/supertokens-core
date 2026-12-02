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

package io.supertokens.utils;

import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Generates user IDs and session handles in the format the app chose with the {@code user_id_format} config.
 * <p>
 * Each app has its own UUID v7 state, kept per {@link Main} so that test processes do not share it. The v7 IDs
 * follow RFC 9562 with a fixed-length dedicated counter (section 6.2, method 1): the IDs one app gets from this
 * core always sort in the order they were made, including IDs made in the same millisecond. Two cores serving
 * the same app only order their IDs against each other by millisecond.
 */
public class IdGenerator extends ResourceDistributor.SingletonResource {

    private static final String RESOURCE_KEY = "io.supertokens.utils.IdGenerator";

    // Entries are never removed; a deleted app leaves one small object behind until the core restarts.
    private final ConcurrentHashMap<AppIdentifier, UUIDv7> v7ByApp = new ConcurrentHashMap<>();

    private IdGenerator() {
    }

    private static IdGenerator getInstance(Main main) {
        try {
            return (IdGenerator) main.getResourceDistributor()
                    .getResource(new TenantIdentifier(null, null, null), RESOURCE_KEY);
        } catch (TenantOrAppNotFoundException e) {
            return (IdGenerator) main.getResourceDistributor()
                    .setResource(new TenantIdentifier(null, null, null), RESOURCE_KEY, new IdGenerator());
        }
    }

    public static String generate(AppIdentifier appIdentifier, Main main) throws TenantOrAppNotFoundException {
        CoreConfig config = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main);
        if (config.getUserIdFormat() == CoreConfig.USER_ID_FORMAT.V4) {
            return Utils.getUUID();
        }
        return getInstance(main).v7ByApp.computeIfAbsent(appIdentifier, k -> new UUIDv7())
                .next(System.currentTimeMillis());
    }

    public static class UUIDv7 {

        // The counter fills rand_a (12 bits) and the top 14 bits of rand_b. The other 48 bits are random.
        private static final int COUNTER_BITS = 26;
        private static final int MAX_COUNTER = (1 << COUNTER_BITS) - 1;

        private final SecureRandom random = new SecureRandom();
        private long lastMillis = -1;
        private int counter;

        public synchronized String next(long nowMillis) {
            if (nowMillis > lastMillis) {
                lastMillis = nowMillis;
                counter = newCounterStart();
            } else if (counter == MAX_COUNTER) {
                // The counter is used up for this millisecond (or the clock went back far enough for that to
                // happen), so move the timestamp ahead of the clock as RFC 9562 allows, instead of repeating
                // or going backwards.
                lastMillis++;
                counter = newCounterStart();
            } else {
                // Same millisecond, or the clock went backwards: keep the last timestamp and count up.
                counter++;
            }

            long mostSigBits = (lastMillis << 16) | 0x7000L | (counter >>> 14);
            long leastSigBits = 0x8000000000000000L | ((long) (counter & 0x3fff) << 48)
                    | (random.nextLong() & 0x0000ffffffffffffL);
            return new UUID(mostSigBits, leastSigBits).toString();
        }

        // The top counter bit starts at 0, which leaves at least 2^25 IDs before the counter runs out.
        private int newCounterStart() {
            return random.nextInt(1 << (COUNTER_BITS - 1));
        }
    }
}
