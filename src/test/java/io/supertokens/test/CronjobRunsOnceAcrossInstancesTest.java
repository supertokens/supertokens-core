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

package io.supertokens.test;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.cronjobs.CronTask;
import io.supertokens.cronjobs.Cronjobs;
import io.supertokens.cronjobs.deleteExpiredSessions.DeleteExpiredSessions;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.multitenancy.*;
import io.supertokens.storageLayer.StorageLayer;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/*
 * Cron jobs that opt into runsOncePerIntervalAcrossInstances do their work for a storage (or app) once per interval
 * between all core instances on the same database (supertokens-core#1520).
 *
 * Two kinds of "other instance" are used: a second core process (the in-memory database is shared by every core in
 * the JVM), and a second job object with the same name inside one core. A job object picks its instance id when it
 * is created, so two objects behave like two instances, and inside one core they also share the storage's key lock,
 * which is what the race test needs. Every test uses its own job name, so markers never leak between tests.
 */
public class CronjobRunsOnceAcrossInstancesTest {

    private static final int ONE_HOUR = 3600;

    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @Rule
    public TestRule retryFlaky = Utils.retryFlakyTest();

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    /* A job that counts its passes, per storage or per app. */
    static class CountingJob extends CronTask {
        final AtomicInteger runs = new AtomicInteger();
        final Set<AppIdentifier> appsRun = Collections.synchronizedSet(new HashSet<>());
        // when set, the next pass throws instead of finishing its work
        final AtomicBoolean failNextRun = new AtomicBoolean(false);
        // when set, the next pass throws an Error (as a plugin/core version mismatch would), not an Exception
        final AtomicBoolean errorNextRun = new AtomicBoolean(false);
        // tenants whose per-tenant task always fails
        final Set<TenantIdentifier> failingTenants = Collections.synchronizedSet(new HashSet<>());
        final AtomicInteger tenantRuns = new AtomicInteger();
        private final boolean onceAcrossInstances;
        private final int intervalSeconds;
        private final long workMillis;

        CountingJob(String jobName, Main main, boolean isPerApp, boolean onceAcrossInstances, int intervalSeconds,
                    long workMillis) {
            this(jobName, main, baseTenantOnly(), isPerApp, onceAcrossInstances, intervalSeconds, workMillis);
        }

        CountingJob(String jobName, Main main, List<List<TenantIdentifier>> tenantsInfo, boolean isPerApp,
                    boolean onceAcrossInstances, int intervalSeconds, long workMillis) {
            super(jobName, main, tenantsInfo, isPerApp);
            this.onceAcrossInstances = onceAcrossInstances;
            this.intervalSeconds = intervalSeconds;
            this.workMillis = workMillis;
        }

        static CountingJob perStorage(String jobName, Main main) {
            return new CountingJob(jobName, main, false, true, ONE_HOUR, 0);
        }

        private static List<List<TenantIdentifier>> baseTenantOnly() {
            List<List<TenantIdentifier>> tenantsInfo = new ArrayList<>();
            tenantsInfo.add(List.of(TenantIdentifier.BASE_TENANT));
            return tenantsInfo;
        }

        @Override
        protected boolean runsOncePerIntervalAcrossInstances() {
            return onceAcrossInstances;
        }

        @Override
        protected void doTaskPerStorage(Storage storage) throws Exception {
            work();
        }

        @Override
        protected void doTaskPerApp(AppIdentifier app) throws Exception {
            appsRun.add(app);
            work();
        }

        @Override
        protected void doTaskPerTenant(TenantIdentifier tenant) throws Exception {
            if (failingTenants.contains(tenant)) {
                throw new IllegalStateException("simulated failure for one tenant");
            }
            tenantRuns.incrementAndGet();
        }

        private void work() throws InterruptedException {
            if (errorNextRun.getAndSet(false)) {
                throw new NoSuchMethodError("simulated Error from this pass's work");
            }
            if (failNextRun.getAndSet(false)) {
                throw new IllegalStateException("simulated failure of this pass's work");
            }
            runs.incrementAndGet();
            if (workMillis > 0) {
                Thread.sleep(workMillis);
            }
        }

        @Override
        public int getIntervalTimeSeconds() {
            return intervalSeconds;
        }

        @Override
        public int getInitialWaitTimeSeconds() {
            return 0;
        }
    }

    private static String uniqueJobName() {
        return "AcrossInstancesProbe-" + UUID.randomUUID();
    }

    private static String markerKey(String jobName) {
        return CronTask.LAST_RUN_KEY_PREFIX + jobName;
    }

    private static void writeMarker(Main main, TenantIdentifier tenant, String jobName, String instanceId,
                                    long claimedAtMillis) throws Exception {
        StorageLayer.getStorage(tenant, main).setKeyValue(tenant, markerKey(jobName),
                new KeyValueInfo(instanceId, claimedAtMillis));
    }

    private static KeyValueInfo readMarker(Main main, TenantIdentifier tenant, String jobName) throws Exception {
        return StorageLayer.getStorage(tenant, main).getKeyValue(tenant, markerKey(jobName));
    }

    // Skips of the given job only: the built-in cleanup jobs also run when a test core starts, and with two cores
    // on one database they skip too.
    private static long skips(Main main, String jobName) {
        return ProcessState.getInstance(main)
                .getEventsByName(ProcessState.PROCESS_STATE.CRON_TASK_SKIPPED_RAN_ELSEWHERE).stream()
                .filter(e -> e.data != null && jobName.equals(e.data.get("jobName").getAsString()))
                .count();
    }

    private static TestingProcessManager.TestingProcess startCore() throws InterruptedException {
        return startCore(false);
    }

    private static TestingProcessManager.TestingProcess startCore(boolean multitenancy) throws InterruptedException {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        if (multitenancy) {
            FeatureFlagTestContent.getInstance(process.getProcess())
                    .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        }
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        return process;
    }

    // Used in finally blocks, so it never throws over the test's own failure. A core that another still-running
    // core shares the database with is stopped without wiping the data.
    private static void stopQuietly(TestingProcessManager.TestingProcess process, boolean wipeData) {
        try {
            process.kill(wipeData);
            process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED);
        } catch (Exception ignored) {
        }
    }

    @Test
    public void secondCoreOnTheSameDatabaseSkipsWorkTheFirstDidWithinTheInterval() throws Exception {
        TestingProcessManager.TestingProcess first = startCore();
        TestingProcessManager.TestingProcess second = startCore();
        try {
            String jobName = uniqueJobName();
            CountingJob onFirst = CountingJob.perStorage(jobName, first.getProcess());
            CountingJob onSecond = CountingJob.perStorage(jobName, second.getProcess());

            onFirst.run();
            onSecond.run();

            assertEquals(1, onFirst.runs.get());
            assertEquals(0, onSecond.runs.get());
            assertEquals(1, skips(second.getProcess(), jobName));
        } finally {
            stopQuietly(second, false);
            stopQuietly(first, true);
        }
    }

    @Test
    public void anInstanceIsNeverHeldBackByItsOwnClaim() throws Exception {
        // A single core already spaces its own runs an interval apart; its marker must not change that.
        TestingProcessManager.TestingProcess process = startCore();
        try {
            String jobName = uniqueJobName();
            CountingJob job = CountingJob.perStorage(jobName, process.getProcess());

            job.run();
            job.run();
            job.run();

            assertEquals(3, job.runs.get());
            assertEquals(0, skips(process.getProcess(), jobName));
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void runsWhenTheLastClaimIsOlderThanTheInterval() throws Exception {
        // The instance that claimed the last run has gone away: once the interval is over, another one takes over.
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Main main = process.getProcess();
            String jobName = uniqueJobName();
            long claimedAt = System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(ONE_HOUR) - 1000;
            writeMarker(main, TenantIdentifier.BASE_TENANT, jobName, "instance-that-went-away", claimedAt);

            CountingJob job = CountingJob.perStorage(jobName, main);
            long before = System.currentTimeMillis();
            job.run();

            assertEquals(1, job.runs.get());
            KeyValueInfo marker = readMarker(main, TenantIdentifier.BASE_TENANT, jobName);
            assertNotEquals("instance-that-went-away", marker.value);
            assertTrue(marker.createdAtTime >= before);
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void skipsWhenAnotherInstanceClaimedJustInsideTheInterval() throws Exception {
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Main main = process.getProcess();
            String jobName = uniqueJobName();
            long claimedAt = System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(ONE_HOUR) + 60_000;
            writeMarker(main, TenantIdentifier.BASE_TENANT, jobName, "other-instance", claimedAt);

            CountingJob job = CountingJob.perStorage(jobName, main);
            job.run();

            assertEquals(0, job.runs.get());
            // a skipped run leaves the other instance's claim as it was
            KeyValueInfo marker = readMarker(main, TenantIdentifier.BASE_TENANT, jobName);
            assertEquals("other-instance", marker.value);
            assertEquals(claimedAt, marker.createdAtTime);
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void aClaimSlightlyInTheFutureCountsButOneAnIntervalAheadIsIgnored() throws Exception {
        // Another instance's clock running ahead by less than an interval still holds the job off; a claim more than
        // an interval in the future comes from a clock that is badly off and must not hold the job off for that long.
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Main main = process.getProcess();
            long now = System.currentTimeMillis();

            String slightlyAhead = uniqueJobName();
            writeMarker(main, TenantIdentifier.BASE_TENANT, slightlyAhead, "fast-clock",
                    now + TimeUnit.MINUTES.toMillis(5));
            CountingJob held = CountingJob.perStorage(slightlyAhead, main);
            held.run();
            assertEquals(0, held.runs.get());

            String farAhead = uniqueJobName();
            writeMarker(main, TenantIdentifier.BASE_TENANT, farAhead, "broken-clock",
                    now + TimeUnit.SECONDS.toMillis(2 * ONE_HOUR));
            CountingJob notHeld = CountingJob.perStorage(farAhead, main);
            notHeld.run();
            assertEquals(1, notHeld.runs.get());
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void jobsThatDoNotOptInIgnoreAndNeverWriteMarkers() throws Exception {
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Main main = process.getProcess();

            String withForeignMarker = uniqueJobName();
            writeMarker(main, TenantIdentifier.BASE_TENANT, withForeignMarker, "other-instance",
                    System.currentTimeMillis());
            CountingJob everywhere = new CountingJob(withForeignMarker, main, false, false, ONE_HOUR, 0);
            everywhere.run();
            assertEquals(1, everywhere.runs.get());

            String withoutMarker = uniqueJobName();
            CountingJob alsoEverywhere = new CountingJob(withoutMarker, main, false, false, ONE_HOUR, 0);
            alsoEverywhere.run();
            assertEquals(1, alsoEverywhere.runs.get());
            assertNull(readMarker(main, TenantIdentifier.BASE_TENANT, withoutMarker));
            assertEquals(0, skips(main, withForeignMarker));
            assertEquals(0, skips(main, withoutMarker));
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void perAppJobsClaimEachAppsRunUnderThatAppsPublicTenant() throws Exception {
        TestingProcessManager.TestingProcess first = startCore(true);
        TestingProcessManager.TestingProcess second = null;
        try {
            TenantIdentifier otherApp = new TenantIdentifier(null, "a1", null);
            Multitenancy.addNewOrUpdateAppOrTenant(first.getProcess(), new TenantConfig(otherApp,
                    new EmailPasswordConfig(true), new ThirdPartyConfig(true, null), new PasswordlessConfig(true),
                    null, null, new JsonObject()), false);
            // started after the app exists, so it loads it too
            second = startCore(true);

            List<List<TenantIdentifier>> bothApps = List.of(List.of(TenantIdentifier.BASE_TENANT, otherApp));
            String jobName = uniqueJobName();
            CountingJob onFirst = new CountingJob(jobName, first.getProcess(), bothApps, true, true, ONE_HOUR, 0);
            CountingJob onSecond = new CountingJob(jobName, second.getProcess(), bothApps, true, true, ONE_HOUR, 0);

            onFirst.run();
            onSecond.run();

            assertEquals(Set.of(TenantIdentifier.BASE_TENANT.toAppIdentifier(), otherApp.toAppIdentifier()),
                    onFirst.appsRun);
            assertEquals(Set.of(), onSecond.appsRun);
            assertEquals(2, skips(second.getProcess(), jobName));
            assertNotNull(readMarker(first.getProcess(), TenantIdentifier.BASE_TENANT, jobName));
            assertNotNull(readMarker(first.getProcess(), otherApp, jobName));
        } finally {
            if (second != null) {
                stopQuietly(second, false);
            }
            stopQuietly(first, true);
        }
    }

    @Test
    public void aClaimWhoseWorkFailedIsReleasedSoTheNextInstanceRetries() throws Exception {
        // Without the release, every other instance would skip until the failed claim is an interval old.
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Main main = process.getProcess();
            String jobName = uniqueJobName();
            CountingJob failing = CountingJob.perStorage(jobName, main);
            CountingJob other = CountingJob.perStorage(jobName, main);

            failing.failNextRun.set(true);
            failing.run();
            assertEquals(0, failing.runs.get());

            other.run();
            assertEquals(1, other.runs.get());
            assertEquals(0, skips(main, jobName));
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void aClaimWhoseWorkThrewAnErrorIsReleasedToo() throws Exception {
        // An Error (not an Exception) escaping the work must not leave a claim that holds every other instance off.
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Main main = process.getProcess();
            String jobName = uniqueJobName();
            CountingJob failing = CountingJob.perStorage(jobName, main);
            CountingJob other = CountingJob.perStorage(jobName, main);

            failing.errorNextRun.set(true);
            failing.run();
            assertEquals(0, failing.runs.get());

            other.run();
            assertEquals(1, other.runs.get());
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void oneFailingTenantDoesNotReleaseTheClaimForTheWholeStorage() throws Exception {
        // Otherwise one broken tenant would make every instance rerun the storage's whole job every interval.
        TestingProcessManager.TestingProcess process = startCore(true);
        try {
            Main main = process.getProcess();
            TenantIdentifier t1 = new TenantIdentifier(null, null, "t1");
            Multitenancy.addNewOrUpdateAppOrTenant(main, new TenantConfig(t1, new EmailPasswordConfig(true),
                    new ThirdPartyConfig(true, null), new PasswordlessConfig(true), null, null, new JsonObject()),
                    false);
            List<List<TenantIdentifier>> oneStorage = List.of(List.of(TenantIdentifier.BASE_TENANT, t1));
            String jobName = uniqueJobName();
            CountingJob claimer = new CountingJob(jobName, main, oneStorage, false, true, ONE_HOUR, 0);
            CountingJob other = new CountingJob(jobName, main, oneStorage, false, true, ONE_HOUR, 0);
            claimer.failingTenants.add(t1);

            claimer.run();
            assertEquals(1, claimer.tenantRuns.get());

            other.run();
            assertEquals(0, other.tenantRuns.get());
            assertEquals(1, skips(main, jobName));

            // but when every tenant fails, the run failed as a whole, and the claim is released
            String allFailJob = uniqueJobName();
            CountingJob allFail = new CountingJob(allFailJob, main, oneStorage, false, true, ONE_HOUR, 0);
            CountingJob retry = new CountingJob(allFailJob, main, oneStorage, false, true, ONE_HOUR, 0);
            allFail.failingTenants.addAll(List.of(TenantIdentifier.BASE_TENANT, t1));
            allFail.run();
            retry.run();
            assertEquals(2, retry.tenantRuns.get());
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void ofInstancesCheckingAtTheSameMomentExactlyOneRuns() throws Exception {
        // Without the lock taken when the marker is read, several of these would read "no claim" and all run.
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Main main = process.getProcess();
            String jobName = uniqueJobName();
            int instances = 6;
            List<CountingJob> jobs = new ArrayList<>();
            for (int i = 0; i < instances; i++) {
                // each object has its own instance id, so each acts as a separate instance
                jobs.add(new CountingJob(jobName, main, false, true, ONE_HOUR, 0));
            }

            CountDownLatch go = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (CountingJob job : jobs) {
                Thread t = new Thread(() -> {
                    try {
                        go.await();
                        job.run();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                t.start();
                threads.add(t);
            }
            go.countDown();
            for (Thread t : threads) {
                t.join(TimeUnit.SECONDS.toMillis(60));
                assertFalse("a job did not finish", t.isAlive());
            }

            int totalRuns = jobs.stream().mapToInt(j -> j.runs.get()).sum();
            assertEquals(1, totalRuns);
            assertEquals(instances - 1, skips(main, jobName));
        } finally {
            stopQuietly(process, true);
        }
    }

    @Test
    public void builtInCleanupJobRunsOnceBetweenTwoCores() throws Exception {
        // DeleteExpiredSessions is one of the jobs that opt in: of two cores on one database, the one that checks
        // second leaves the interval's pass to the other.
        String jobName = "RemoveOldSessions";
        TestingProcessManager.TestingProcess first = startCore();
        TestingProcessManager.TestingProcess second = startCore();
        try {
            // Both cores run it once as they start (no initial wait in tests); whichever checks second skips.
            long deadline = System.currentTimeMillis() + 20_000;
            while (skips(first.getProcess(), jobName) + skips(second.getProcess(), jobName) < 1
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            long skipsAtStart = skips(first.getProcess(), jobName) + skips(second.getProcess(), jobName);
            assertEquals(1, skipsAtStart);

            DeleteExpiredSessions.getInstance(first.getProcess()).run();
            DeleteExpiredSessions.getInstance(second.getProcess()).run();

            // the core holding the claim runs again (its own claim never holds it back); the other one skips
            assertEquals(skipsAtStart + 1,
                    skips(first.getProcess(), jobName) + skips(second.getProcess(), jobName));
        } finally {
            stopQuietly(second, false);
            stopQuietly(first, true);
        }
    }

    @Test
    public void exactlyTheExpiredDataCleanupJobsOptIn() throws Exception {
        // Jobs that keep per-instance state or must run on every instance (config sync, telemetry, license check,
        // bulk import, the last-active rollup, backfill) must keep running everywhere.
        TestingProcessManager.TestingProcess process = startCore();
        try {
            Method optsIn = CronTask.class.getDeclaredMethod("runsOncePerIntervalAcrossInstances");
            optsIn.setAccessible(true);
            Set<String> optedIn = new TreeSet<>();
            for (CronTask task : Cronjobs.getInstance(process.getProcess()).getTasks()) {
                if ((boolean) optsIn.invoke(task)) {
                    optedIn.add(task.getClass().getSimpleName());
                }
            }
            assertEquals(new TreeSet<>(List.of(
                    "CleanUpWebauthNExpiredDataCron",
                    "CleanupActivityLogPartitions",
                    "CleanupOAuthSessionsAndChallenges",
                    "DeleteExpiredAccessTokenSigningKeys",
                    "DeleteExpiredDashboardSessions",
                    "DeleteExpiredEmailVerificationTokens",
                    "DeleteExpiredPasswordResetTokens",
                    "DeleteExpiredPasswordlessDevices",
                    "DeleteExpiredSAMLData",
                    "DeleteExpiredSessions",
                    "DeleteExpiredTotpTokens")), optedIn);
        } finally {
            stopQuietly(process, true);
        }
    }
}
