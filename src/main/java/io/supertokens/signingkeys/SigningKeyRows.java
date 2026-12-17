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
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.storageLayer.StorageLayer;

import javax.annotation.Nullable;
import java.security.spec.InvalidKeySpecException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * How signing key rows are stored and read, for every algorithm.
 *
 * <p>
 * Dynamic rows: an RS256 row holds {@code <public>|<private>} with no prefix, as it always has (legacy rows use
 * {@code ;}). A row of another algorithm holds {@code <algorithm name>:<public>|<private>}. Static rows carry the
 * algorithm name in their own column.
 * </p>
 *
 * <p>
 * Usability is decided here, once, where rows are read from storage. Per-request code only compares creation times.
 * </p>
 */
final class SigningKeyRows {

    private SigningKeyRows() {
    }

    /**
     * A row that was read from storage and can be used.
     */
    static final class UsableRow {
        final SigningAlgorithm algorithm;
        // the key material without any prefix
        final String value;
        final SigningKeyPair keyPair;

        private UsableRow(SigningAlgorithm algorithm, String value, SigningKeyPair keyPair) {
            this.algorithm = algorithm;
            this.value = value;
            this.keyPair = keyPair;
        }
    }

    /**
     * The algorithms an app keeps keys for: RS256, plus what its two settings name. RS256 comes first.
     */
    static List<SigningAlgorithm> requiredAlgorithms(Main main, AppIdentifier appIdentifier)
            throws TenantOrAppNotFoundException {
        List<SigningAlgorithm> required = new ArrayList<>();
        required.add(SigningAlgorithm.RS256);
        if (StorageLayer.getStorage(appIdentifier.getAsPublicTenantIdentifier(), main).getType()
                != STORAGE_TYPE.SQL) {
            // keys of the other algorithms are created in SQL transactions only
            return Collections.unmodifiableList(required);
        }
        CoreConfig config = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main);
        for (SigningAlgorithm algorithm : new SigningAlgorithm[]{config.getAccessTokenSigningAlgorithm(),
                config.getOAuthTokenSigningAlgorithm()}) {
            if (!required.contains(algorithm)) {
                required.add(algorithm);
            }
        }
        return Collections.unmodifiableList(required);
    }

    /**
     * What a dynamic row stores for a key pair.
     */
    static String storedDynamicValue(SigningKeyPair keyPair) {
        if (keyPair.getAlgorithm() == SigningAlgorithm.RS256) {
            return keyPair.toStoredString();
        }
        return keyPair.getAlgorithm().getName() + ":" + keyPair.toStoredString();
    }

    /**
     * Reads a dynamic row. Returns null, after one WARN, for a row that can't be used: an unknown prefix, material
     * that doesn't parse or is of another key type, or Falcon halves that don't belong together.
     */
    @Nullable
    static UsableRow readDynamicRow(Main main, AppIdentifier appIdentifier, String kid, String stored,
                                    FalconPairChecks.Load falconPairChecks) {
        SigningAlgorithm algorithm = SigningAlgorithm.RS256;
        String value = stored;
        int prefixEnd = stored == null ? -1 : stored.indexOf(':');
        if (prefixEnd >= 0) {
            String prefix = stored.substring(0, prefixEnd);
            algorithm = null;
            for (SigningAlgorithm candidate : SigningAlgorithm.values()) {
                if (candidate != SigningAlgorithm.RS256 && candidate.getName().equals(prefix)) {
                    algorithm = candidate;
                }
            }
            if (algorithm == null) {
                warnSkipped(main, appIdentifier, kid, "its algorithm prefix is not known");
                return null;
            }
            value = stored.substring(prefixEnd + 1);
        }
        return read(main, appIdentifier, kid, algorithm, value, stored, falconPairChecks);
    }

    /**
     * Reads a static row, given its algorithm column and its key material. Returns null, after one WARN, for a row
     * that can't be used.
     */
    @Nullable
    static UsableRow readStaticRow(Main main, AppIdentifier appIdentifier, String kid, String algorithmName,
                                   String value, FalconPairChecks.Load falconPairChecks) {
        SigningAlgorithm algorithm;
        try {
            algorithm = SigningAlgorithm.fromName(algorithmName);
        } catch (Exception e) {
            warnSkipped(main, appIdentifier, kid, "its algorithm is not known");
            return null;
        }
        return read(main, appIdentifier, kid, algorithm, value, value, falconPairChecks);
    }

    /**
     * Whether a static row holds a usable RS256 key: the same decision {@link #readStaticRow} makes for it, for the
     * transaction that creates the RS256 static key. One WARN if the row says RS256 and its material is no such key.
     */
    static boolean isUsableRS256StaticRow(Main main, AppIdentifier appIdentifier, String kid, String algorithmName,
                                          String value) {
        if (!SigningAlgorithm.RS256.getName().equalsIgnoreCase(algorithmName)) {
            return false;
        }
        // only Falcon rows need the pair check record
        return read(main, appIdentifier, kid, SigningAlgorithm.RS256, value, value, null) != null;
    }

    @Nullable
    private static UsableRow read(Main main, AppIdentifier appIdentifier, String kid, SigningAlgorithm algorithm,
                                  String value, String stored,
                                  @Nullable FalconPairChecks.Load falconPairChecks) {
        SigningKeyPair keyPair;
        try {
            keyPair = algorithm.parseKeyPair(value);
        } catch (InvalidKeySpecException | RuntimeException e) {
            // never log the material, nor the parser's message, which may quote it
            warnSkipped(main, appIdentifier, kid, "it is not a valid " + algorithm.getName() + " key");
            return null;
        }
        if (algorithm == SigningAlgorithm.FALCON_R3 && !falconPairChecks.check(kid, stored, keyPair)) {
            warnSkipped(main, appIdentifier, kid, "its public and private halves don't belong together");
            return null;
        }
        return new UsableRow(algorithm, value, keyPair);
    }

    private static void warnSkipped(Main main, AppIdentifier appIdentifier, String kid, String reason) {
        Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(),
                "Skipping signing key " + kid + ": " + reason
                        + ". It is not used for signing or verification, and is not in the JWKS.");
    }

    /**
     * Whether the keys hold one of the algorithm that can sign now, or will be able to once its overlap has passed:
     * that is, whether no new key of the algorithm is due. The keys are usable ones only, so this only compares
     * creation times.
     */
    static boolean hasKeyAbleToSign(List<SigningKeys.KeyInfo> keys, SigningAlgorithm algorithm, long now,
                                    long updateInterval, long overlap) {
        long createdAfter = now - updateInterval + overlap;
        for (SigningKeys.KeyInfo key : keys) {
            if (key.getSigningAlgorithm() == algorithm && createdAfter <= key.createdAtTime) {
                return true;
            }
        }
        return false;
    }
}
