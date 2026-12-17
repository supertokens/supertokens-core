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
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.session.jwt.JWT;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import io.supertokens.utils.Utils;
import org.jetbrains.annotations.TestOnly;

import javax.annotation.Nullable;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/**
 * Verifies a token against the key its kid names, for session access tokens (v3+) and for OAuth tokens. The key's
 * algorithm must be exactly the one the token's header names, so a token never chooses how its signature is checked.
 *
 * <p>
 * It also keeps two counts per app. Rejections: tokens whose key was found and that then failed here. Forged tokens
 * produce these, so their WARN is for diagnosis only. Disagreements: RS256 tokens rejected here that the check the
 * core used before accepts with the same key. That takes a validly signed token, so their ERROR is a regression
 * signal.
 * </p>
 */
public final class TokenVerifier {

    public enum EntryPoint {
        SESSION_VERIFY("session verify"),
        REVOCATION("revocation"),
        LOGOUT("logout"),
        INTROSPECTION("introspection"),
        OTHER("other");

        private final String description;

        EntryPoint(String description) {
            this.description = description;
        }

        @Override
        public String toString() {
            return description;
        }
    }

    // a log line names at most this many kids
    private static final int MAX_KIDS_IN_LOG = 10;
    private static final long DEFAULT_LOG_INTERVAL_MS = 60 * 1000;

    private static volatile long logIntervalMS = DEFAULT_LOG_INTERVAL_MS;
    private static volatile Predicate<JWT.JWTPreParseInfo> forcedRejection = null;

    private static final Map<Main, Map<AppIdentifier, Counts>> COUNTS = new WeakHashMap<>();

    private static final class Counts {
        // since the last WARN
        long rejections = 0;
        final Set<String> rejectionAlgorithms = new TreeSet<>();
        final Set<EntryPoint> rejectionEntryPoints = EnumSet.noneOf(EntryPoint.class);
        long lastRejectionLog = 0;
        long totalRejections = 0;
        final EnumSet<EntryPoint> allRejectionEntryPoints = EnumSet.noneOf(EntryPoint.class);

        // since the last ERROR
        long disagreements = 0;
        final Set<EntryPoint> disagreementEntryPoints = EnumSet.noneOf(EntryPoint.class);
        final Set<String> disagreementKids = new TreeSet<>();
        long lastDisagreementLog = 0;
        long totalDisagreements = 0;
    }

    private TokenVerifier() {
    }

    /**
     * @param jwt       a token of version 3 or later, as {@link JWT#preParseJWTInfo(String)} returned it
     * @param publicKey the key the token's kid names
     * @return true only if the key's algorithm is the header's and the signature verifies
     */
    public static boolean verify(Main main, AppIdentifier appIdentifier, JWT.JWTPreParseInfo jwt,
                                 SigningPublicKey publicKey, EntryPoint entryPoint) {
        Predicate<JWT.JWTPreParseInfo> forced = forcedRejection;
        boolean accepted = (forced == null || !forced.test(jwt))
                && publicKey.getAlgorithm().getJwsAlg().equals(jwt.alg)
                && SigningAlgorithm.verifyJws(jwt.header + "." + jwt.payload + "." + jwt.signature, publicKey);
        if (accepted) {
            return true;
        }

        boolean disagreement = SigningAlgorithm.RS256.getJwsAlg().equals(jwt.alg)
                && previousCheckAccepts(jwt, publicKey);
        recordRejection(main, appIdentifier, jwt, publicKey, entryPoint, disagreement);
        return false;
    }

    // The check the core used for every token before: any exception is a rejection.
    private static boolean previousCheckAccepts(JWT.JWTPreParseInfo jwt, SigningPublicKey publicKey) {
        try {
            return Utils.verifyWithPublicKey(jwt.header + "." + jwt.payload, jwt.signature, publicKey.getEncoded(),
                    true);
        } catch (Exception e) {
            return false;
        }
    }

    private static void recordRejection(Main main, AppIdentifier appIdentifier, JWT.JWTPreParseInfo jwt,
                                        SigningPublicKey publicKey, EntryPoint entryPoint, boolean disagreement) {
        String rejectionLine = null;
        String disagreementLine = null;
        long now = System.currentTimeMillis();

        Counts counts = getCounts(main, appIdentifier);
        synchronized (counts) {
            counts.rejections++;
            counts.totalRejections++;
            // the header's value is one of the four identifiers: pre-parsing refuses the rest
            counts.rejectionAlgorithms.add(jwt.alg.equals(publicKey.getAlgorithm().getJwsAlg()) ? jwt.alg
                    : jwt.alg + " (key: " + publicKey.getAlgorithm().getJwsAlg() + ")");
            counts.rejectionEntryPoints.add(entryPoint);
            counts.allRejectionEntryPoints.add(entryPoint);
            if (now - counts.lastRejectionLog >= logIntervalMS) {
                rejectionLine = counts.rejections + " token(s) failed verification against the signing key their kid"
                        + " names since the last such message. Algorithms: " + counts.rejectionAlgorithms
                        + ". Entry points: " + counts.rejectionEntryPoints
                        + ". Forged tokens cause this too, so it is for diagnosis only.";
                counts.rejections = 0;
                counts.rejectionAlgorithms.clear();
                counts.rejectionEntryPoints.clear();
                counts.lastRejectionLog = now;
            }

            if (disagreement) {
                counts.disagreements++;
                counts.totalDisagreements++;
                counts.disagreementEntryPoints.add(entryPoint);
                if (jwt.kid != null && counts.disagreementKids.size() < MAX_KIDS_IN_LOG) {
                    counts.disagreementKids.add(jwt.kid);
                }
                if (now - counts.lastDisagreementLog >= logIntervalMS) {
                    disagreementLine = counts.disagreements + " RS256 token(s) were rejected since the last such"
                            + " message, although the signature check used before this version accepts them with the"
                            + " same key. Entry points: " + counts.disagreementEntryPoints + ". Key ids: "
                            + counts.disagreementKids + ". Please report this to the SuperTokens team.";
                    counts.disagreements = 0;
                    counts.disagreementEntryPoints.clear();
                    counts.disagreementKids.clear();
                    counts.lastDisagreementLog = now;
                }
            }
        }

        // logged outside the lock
        if (rejectionLine != null) {
            Logging.warn(main, appIdentifier.getAsPublicTenantIdentifier(), rejectionLine);
        }
        if (disagreementLine != null) {
            Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(), disagreementLine, false);
        }
    }

    /**
     * Drops the counts of every app that is not in the list: an app that is gone keeps none. Called when the apps'
     * signing key resources are loaded (see {@link SigningKeys#loadForAllTenants}).
     */
    static void forgetAppsOtherThan(Main main, Collection<AppIdentifier> apps) {
        synchronized (COUNTS) {
            Map<AppIdentifier, Counts> counts = COUNTS.get(main);
            if (counts != null) {
                counts.keySet().retainAll(new HashSet<>(apps));
            }
        }
    }

    private static Counts getCounts(Main main, AppIdentifier appIdentifier) {
        synchronized (COUNTS) {
            return COUNTS.computeIfAbsent(main, m -> new HashMap<>()).computeIfAbsent(appIdentifier, a -> new Counts());
        }
    }

    @TestOnly
    public static Set<AppIdentifier> getAppsWithCounts(Main main) {
        synchronized (COUNTS) {
            Map<AppIdentifier, Counts> counts = COUNTS.get(main);
            return counts == null ? new HashSet<>() : new HashSet<>(counts.keySet());
        }
    }

    /**
     * The tokens of an app rejected so far.
     */
    @TestOnly
    public static long getRejectionCount(Main main, AppIdentifier appIdentifier) {
        Counts counts = getCounts(main, appIdentifier);
        synchronized (counts) {
            return counts.totalRejections;
        }
    }

    /**
     * The entry points the rejected tokens of an app came through so far.
     */
    @TestOnly
    public static Set<EntryPoint> getRejectionEntryPoints(Main main, AppIdentifier appIdentifier) {
        Counts counts = getCounts(main, appIdentifier);
        synchronized (counts) {
            return EnumSet.copyOf(counts.allRejectionEntryPoints);
        }
    }

    /**
     * The RS256 tokens of an app rejected so far that the previous check accepts.
     */
    @TestOnly
    public static long getDisagreementCount(Main main, AppIdentifier appIdentifier) {
        Counts counts = getCounts(main, appIdentifier);
        synchronized (counts) {
            return counts.totalDisagreements;
        }
    }

    /**
     * Makes the verifier reject the tokens the predicate matches, as if their signature check had failed.
     *
     * @param rejectIf null removes the hook
     */
    @TestOnly
    public static void setForcedRejection(@Nullable Predicate<JWT.JWTPreParseInfo> rejectIf) {
        forcedRejection = rejectIf;
    }

    /**
     * @param intervalMS the least time between two log lines of one kind for one app. null restores the default.
     */
    @TestOnly
    public static void setLogIntervalMS(@Nullable Long intervalMS) {
        logIntervalMS = intervalMS == null ? DEFAULT_LOG_INTERVAL_MS : intervalMS;
    }
}
