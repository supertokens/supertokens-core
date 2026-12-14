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

package io.supertokens.webserver;

import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ResourceDistributor;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import org.jetbrains.annotations.TestOnly;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounds how many request threads a single connection URI domain (CUD) may hold at once, enforced only while the
 * shared Tomcat pool the request runs on is saturated. There is one instance per CUD (keyed by the CUD's base tenant
 * so all its apps/tenants share a single in-flight counter) and one process-wide counter per request pool of all
 * requests in flight on it on this core, all tied to the {@link Main} instance via the {@link ResourceDistributor}
 * so they die with it. The pools are the main connector's own, which runs HTTP/1.1 requests, and the one HTTP/2
 * streams run on (see {@link Webserver#isOnHttp2StreamPool()}); each is as large as max_server_pool_size, so each
 * is compared with the saturation threshold on its own.
 *
 * <p>The cap and the saturation threshold are passed in per request (read from the live config), so a config
 * reload applies to the next request with no state migration; a {@code Semaphore} sized at construction could not
 * be resized while permits are out, which is why plain {@link AtomicInteger}s are used instead.
 */
public class ConcurrencyLimiter extends ResourceDistributor.SingletonResource {

    private static final String RESOURCE_KEY = "io.supertokens.webserver.ConcurrencyLimiter";
    private static final String GLOBAL_RESOURCE_KEY = "io.supertokens.webserver.ConcurrencyLimiter.global";
    private static final String GLOBAL_HTTP2_RESOURCE_KEY = "io.supertokens.webserver.ConcurrencyLimiter.global.http2";

    // a saturated CUD is rejected on every request; log the WARN at most once per this window so it cannot flood
    private static final long WARN_INTERVAL_MILLIS = 60 * 1000;

    // requests from this CUD currently in flight on this core
    private final AtomicInteger inFlight = new AtomicInteger();

    // last time (epoch millis) this CUD's rejection WARN was logged; rate-limits the WARN to one per window
    private volatile long lastWarnAtMillis = 0;

    // all requests currently in flight on this core's connector pool and on its HTTP/2 stream pool; shared by every
    // CUD's limiter of this Main
    private final AtomicInteger globalInFlight;
    private final AtomicInteger globalHttp2InFlight;

    private ConcurrencyLimiter(AtomicInteger globalInFlight, AtomicInteger globalHttp2InFlight) {
        this.globalInFlight = globalInFlight;
        this.globalHttp2InFlight = globalHttp2InFlight;
    }

    // process-wide in-flight counter holder, one per Main and pool, keyed at the base tenant
    private static class GlobalCounter extends ResourceDistributor.SingletonResource {
        private final AtomicInteger count = new AtomicInteger();
    }

    private static AtomicInteger getGlobalCounter(Main main, boolean onHttp2StreamPool) {
        TenantIdentifier baseTenant = new TenantIdentifier(null, null, null);
        String key = onHttp2StreamPool ? GLOBAL_HTTP2_RESOURCE_KEY : GLOBAL_RESOURCE_KEY;
        try {
            return ((GlobalCounter) main.getResourceDistributor().getResource(baseTenant, key)).count;
        } catch (TenantOrAppNotFoundException e) {
            return ((GlobalCounter) main.getResourceDistributor()
                    .setResource(baseTenant, key, new GlobalCounter())).count;
        }
    }

    public static ConcurrencyLimiter getInstance(Main main, TenantIdentifier tenantIdentifier)
            throws TenantOrAppNotFoundException {
        // one limiter per connection URI domain: key by the CUD's base tenant so all apps/tenants of the CUD
        // share one in-flight counter
        TenantIdentifier cud = new TenantIdentifier(tenantIdentifier.getConnectionUriDomain(), null, null);
        try {
            return (ConcurrencyLimiter) main.getResourceDistributor().getResource(cud, RESOURCE_KEY);
        } catch (TenantOrAppNotFoundException e) {
            // Only create a limiter for a CUD that actually exists, otherwise a flood of requests for unknown
            // CUDs could fill memory (mirrors RequestStats.getInstance). setResource is idempotent
            // (putIfAbsent), so racing threads share the instance that actually got stored.
            if (Multitenancy.getTenantInfo(main, cud) == null) {
                throw e;
            }
            return (ConcurrencyLimiter) main.getResourceDistributor()
                    .setResource(cud, RESOURCE_KEY,
                            new ConcurrencyLimiter(getGlobalCounter(main, false), getGlobalCounter(main, true)));
        }
    }

    /**
     * Increments both the per-CUD and the process-wide in-flight counter of the request's pool, then decides whether
     * this request may proceed. The counters are bumped first so the check is made against a state that already
     * includes this request; a rejected request rolls both back so it never leaves a stale increment. The caller
     * MUST call {@link #release(boolean)} with the same pool in a finally when (and only when) this returns true.
     *
     * @param limit               this CUD's {@code max_concurrent_requests_per_cud} (0 = unlimited)
     * @param saturationThreshold in-flight count on the request's pool above which caps are enforced
     * @param onHttp2StreamPool   whether the request runs on the HTTP/2 stream pool
     * @return true if the request may proceed, false to reject with 429
     */
    public boolean tryAcquire(int limit, int saturationThreshold, boolean onHttp2StreamPool) {
        AtomicInteger poolInFlight = onHttp2StreamPool ? globalHttp2InFlight : globalInFlight;
        int global = poolInFlight.incrementAndGet();
        int mine = inFlight.incrementAndGet();
        if (limit > 0 && mine > limit && global > saturationThreshold) {
            inFlight.decrementAndGet();
            poolInFlight.decrementAndGet();
            return false;
        }
        return true;
    }

    public void release(boolean onHttp2StreamPool) {
        inFlight.decrementAndGet();
        (onHttp2StreamPool ? globalHttp2InFlight : globalInFlight).decrementAndGet();
    }

    /**
     * Counts a request toward the process-wide in-flight total of its pool only: it adds to the saturation that
     * gates every CUD's cap, but is charged to no CUD's quota and is never rejected. Used for requests that have not
     * proved they belong to the CUD named by their Host header (see {@code WebserverAPI.serviceRequest}). The caller
     * MUST call {@link #releaseGlobalOnly} with the same pool in a finally.
     */
    public static void acquireGlobalOnly(Main main, boolean onHttp2StreamPool) {
        getGlobalCounter(main, onHttp2StreamPool).incrementAndGet();
    }

    public static void releaseGlobalOnly(Main main, boolean onHttp2StreamPool) {
        getGlobalCounter(main, onHttp2StreamPool).decrementAndGet();
    }

    public int inFlight() {
        return inFlight.get();
    }

    /**
     * Records a request that was just rejected with 429 for this CUD, for observability. It bumps the app's
     * {@code concurrentRequestsRejected} counter in {@link RequestStats} (scraped by the SaaS via
     * {@code /requests/stats}), adds the {@link ProcessState.PROCESS_STATE#CONCURRENT_REQUEST_LIMIT_HIT} test
     * state, and logs a single WARN — but at most once per CUD per {@link #WARN_INTERVAL_MILLIS}, because a
     * saturated tenant is rejected on every request and would otherwise flood the log. This is best-effort and
     * never throws, so it can never interfere with sending the 429 to the client.
     * <p>
     * {@code limit} is the cap that was just enforced (read by the caller from the CUD's base tenant), so the WARN
     * reports it even when {@code tenantIdentifier} names a tenant that does not exist under its app. Only requests
     * authenticated for an existing app are charged to a CUD's quota, so the request's app exists here; the
     * fallback to the CUD's base app only covers an app removed while the request was in flight.
     */
    public void onRejected(Main main, TenantIdentifier tenantIdentifier, int limit) {
        ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.CONCURRENT_REQUEST_LIMIT_HIT, null);
        try {
            RequestStats.getInstance(main, tenantIdentifier.toAppIdentifier()).incrementConcurrentRequestsRejected();
        } catch (TenantOrAppNotFoundException e) {
            // the app was removed while the request was in flight; count it against the CUD's base app
            try {
                RequestStats.getInstance(main,
                                new TenantIdentifier(tenantIdentifier.getConnectionUriDomain(), null, null)
                                        .toAppIdentifier())
                        .incrementConcurrentRequestsRejected();
            } catch (TenantOrAppNotFoundException e2) {
                // the CUD was removed between acquiring and rejecting; nothing to count for it
            }
        }
        if (shouldWarnNow(System.currentTimeMillis())) {
            String cud = tenantIdentifier.getConnectionUriDomain();
            Logging.warn(main, tenantIdentifier, "Concurrent request cap (" + limit + ") reached for "
                    + (cud == null ? "" : cud) + "; rejecting with 429");
        }
    }

    // returns true (and records the time) at most once per WARN_INTERVAL_MILLIS; synchronized so concurrent
    // rejections on the same CUD produce exactly one WARN per window rather than racing on the check-then-set
    private synchronized boolean shouldWarnNow(long now) {
        if (now - lastWarnAtMillis >= WARN_INTERVAL_MILLIS) {
            lastWarnAtMillis = now;
            return true;
        }
        return false;
    }

    /**
     * Current number of requests in flight for the CUD of {@code tenantIdentifier}, or 0 if no limiter exists yet
     * for that CUD. Read-only: unlike {@link #getInstance}, it never creates a limiter, so reporting stats has no
     * side effects.
     */
    public static int getInFlightForCud(Main main, TenantIdentifier tenantIdentifier) {
        TenantIdentifier cud = new TenantIdentifier(tenantIdentifier.getConnectionUriDomain(), null, null);
        try {
            return ((ConcurrencyLimiter) main.getResourceDistributor().getResource(cud, RESOURCE_KEY)).inFlight();
        } catch (TenantOrAppNotFoundException e) {
            return 0;
        }
    }

    @TestOnly
    public static int getGlobalInFlightForTesting(Main main) {
        return getGlobalCounter(main, false).get() + getGlobalCounter(main, true).get();
    }
}
