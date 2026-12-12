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
import io.supertokens.ProcessState;
import io.supertokens.cronjobs.CronTaskTest;
import io.supertokens.cronjobs.rollupUserLastActive.RollupDirtySignal;
import io.supertokens.cronjobs.rollupUserLastActive.RollupUserLastActive;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.inmemorydb.Start;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.LastActiveRollupBatch;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.multitenant.api.TestMultitenancyAPIHelper;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Behavioural tests for the {@link RollupUserLastActive} cron on the in-memory (SQLite) storage: the
 * dirty-flag idle gate, the run-start watermark advance, the first-run existence check, the long-gap
 * catch-up clamped to retention, and the periodic unconditional backstop fold.
 *
 * <p>The cron auto-registered by {@code Main} is neutralised per test by giving it an enormous initial
 * wait and interval, so the only passes that run are the ones the test drives explicitly on a fresh
 * {@link RollupUserLastActive#getNewInstanceForTesting} instance. Advisory-lock collapse under concurrent
 * instances is a PostgreSQL property (no advisory lock in the single-instance in-memory store) and is
 * covered by the postgresql plugin's own rollup tests.
 */
public class RollupUserLastActiveTest {

    private static final String APP_ID = "public";
    private static final String ACTIVITY_LOG = "activity_log";
    private static final String USER_LAST_ACTIVE = "user_last_active";

    private static final long DAY_MS = 24L * 60L * 60L * 1000L;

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

    /**
     * A dirty pass folds pending activity and advances the watermark; a subsequent clean, non-forced pass
     * skips entirely (does not fold newly-inserted activity, does not move the watermark); once re-armed,
     * the next pass folds the new activity.
     */
    @Test
    public void dirtyPassFoldsAndAdvancesWatermarkWhileACleanPassIsANoOp() throws Exception {
        TestFixture f = startFixture();

        long base = System.currentTimeMillis();
        String userA = "rollup-cron-A";
        String userB = "rollup-cron-B";

        insertUserLastActiveEvent(f.storage, userA, base + 1000);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(Long.valueOf(base + 1000), getLastActive(f.storage, userA));
        Long watermarkAfterFold = getWatermark(f.storage, f.representative);
        assertNotNull(watermarkAfterFold);

        // New activity, but the flag is clean and this is not a forced pass — the cron must skip it.
        insertUserLastActiveEvent(f.storage, userB, base + 2000);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertNull(getLastActive(f.storage, userB));
        assertEquals(watermarkAfterFold, getWatermark(f.storage, f.representative));

        // Re-arm the flag (as an emit path would) — now the pass folds the new activity.
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(Long.valueOf(base + 2000), getLastActive(f.storage, userB));

        stopFixture(f);
    }

    /**
     * The first pass after startup cannot trust a clean flag, so it runs the cheap existence check and folds
     * activity that predates the flag (e.g. rows written by the direct last-active writer).
     */
    @Test
    public void firstRunExistenceCheckFoldsPendingActivityDespiteACleanFlag() throws Exception {
        TestFixture f = startFixture();

        long base = System.currentTimeMillis();
        String user = "rollup-cron-startup";

        // Activity exists, but nothing marked the flag dirty.
        insertUserLastActiveEvent(f.storage, user, base + 1000);

        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertEquals(Long.valueOf(base + 1000), getLastActive(f.storage, user));
        assertNotNull(getWatermark(f.storage, f.representative));

        stopFixture(f);
    }

    /**
     * The first pass after startup, with a clean flag and nothing to fold, skips without writing a
     * watermark (the existence check short-circuits it).
     */
    @Test
    public void firstRunExistenceCheckSkipsWhenThereIsNothingToFold() throws Exception {
        TestFixture f = startFixture();

        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertNull(getWatermark(f.storage, f.representative));

        stopFixture(f);
    }

    /**
     * A long outage: the watermark lags far behind. The next window widens to catch the backlog, but is
     * clamped to the retention horizon — activity older than retention (whose partition would be dropped
     * anyway) is not folded, while activity within retention is.
     */
    @Test
    public void longGapFoldsBacklogClampedToRetention() throws Exception {
        TestFixture f = startFixture();

        long now = System.currentTimeMillis();
        String userWithinRetention = "rollup-cron-within";
        String userBeyondRetention = "rollup-cron-beyond";

        // Watermark far in the past — as if the cron had not run for 60 days.
        setWatermark(f.storage, f.representative, now - 60 * DAY_MS);

        // Default retention is 31 days.
        insertUserLastActiveEvent(f.storage, userWithinRetention, now - 20 * DAY_MS);
        insertUserLastActiveEvent(f.storage, userBeyondRetention, now - 40 * DAY_MS);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertEquals(Long.valueOf(now - 20 * DAY_MS), getLastActive(f.storage, userWithinRetention));
        assertNull(getLastActive(f.storage, userBeyondRetention));

        stopFixture(f);
    }

    /**
     * Even with a clean flag, the backstop tick (every Nth pass) folds unconditionally, so a lost dirty
     * signal cannot stall the projection indefinitely.
     */
    @Test
    public void backstopTickFoldsWithoutADirtyFlag() throws Exception {
        TestFixture f = startFixture();

        long base = System.currentTimeMillis();
        String user = "rollup-cron-backstop";

        // Pass 1: first run, clean flag, nothing to fold -> existence check skips.
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        // Activity arrives but the flag stays clean (e.g. the instance that saw it died).
        insertUserLastActiveEvent(f.storage, user, base + 1000);

        // Passes 2..6 are clean, non-forced -> all skip; the activity stays unfolded.
        for (int i = 0; i < 5; i++) {
            f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        }
        assertNull(getLastActive(f.storage, user));

        // The 7th pass is the backstop (passCount hits the interval) -> folds despite the clean flag.
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(Long.valueOf(base + 1000), getLastActive(f.storage, user));

        stopFixture(f);
    }

    /**
     * When the fold transaction throws, the dirty flag — consumed at the top of the pass — must be re-armed
     * so the next tick retries the storage instead of silently dropping the pending activity. Forces the
     * failure by removing the projection table the fold writes into.
     */
    @Test
    public void aFailedFoldReArmsTheDirtyFlagForRetry() throws Exception {
        TestFixture f = startFixture();

        long base = System.currentTimeMillis();
        insertUserLastActiveEvent(f.storage, "rollup-cron-fail", base + 1000);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        // Make the fold's INSERT fail: drop the table it writes into.
        dropUserLastActiveTable(f.storage);

        try {
            f.cron.runOncePerStorageForTesting(f.representative, f.storage);
            fail("expected the fold to throw once its target table is gone");
        } catch (Exception expected) {
            // The pass consumed the dirty flag at its top; the failure handler must re-arm it.
        }

        // Re-armed: consuming it now returns true (and clears it again).
        assertTrue(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));

        stopFixture(f);
    }

    /**
     * A pass whose fold is skipped — a concurrent instance holds the storage's rollup lock, so the fold
     * returns {@code false} and writes nothing — must not advance the watermark, and must re-arm the dirty
     * flag so the next tick retries. This pins the catch-up loss case: with a null watermark, advancing on a
     * skipped fold would strand the deep backlog forever, since later windows only reach back the margin.
     * Modelled by a spy whose {@code rollupLastActiveFromActivityLog_Transaction} reports it did nothing;
     * every other call (transaction, key-value, existence check) runs against the real shared storage.
     */
    @Test
    public void aSkippedFoldDoesNotAdvanceTheWatermarkAndReArmsForRetry() throws Exception {
        TestFixture f = startFixture();

        long base = System.currentTimeMillis();
        insertUserLastActiveEvent(f.storage, "rollup-skip", base + 1000);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        // A lock loser: the fold reports it folded nothing (another instance holds the rollup lock).
        Start skippingStorage = Mockito.spy(f.storage);
        Mockito.doReturn(false).when(skippingStorage)
                .rollupLastActiveFromActivityLog_Transaction(Mockito.any(), Mockito.anyLong(), Mockito.anyLong());

        // Null watermark before the pass — the deep-catch-up loss case.
        assertNull(getWatermark(f.storage, f.representative));

        f.cron.runOncePerStorageForTesting(f.representative, skippingStorage);

        // The skipped fold advanced nothing: the watermark stays absent, so the deep window is re-foldable.
        assertNull(getWatermark(f.storage, f.representative));
        // And the dirty flag is re-armed for the next tick.
        assertTrue(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));

        stopFixture(f);
    }

    private static final long HOUR_MS = 60L * 60L * 1000L;

    /**
     * A backlog is folded in bounded slices, each its own transaction, so no single fold has to cover the
     * whole window. That is what keeps one fold inside the storage connection's socket timeout: an unbounded
     * fold over a large backlog times out, rolls back with its watermark, and retries an even larger window
     * on every pass, so it never catches up.
     */
    @Test
    public void aBacklogIsFoldedInBoundedSlices() throws Exception {
        TestFixture f = startFixture();

        long now = System.currentTimeMillis();
        setWatermark(f.storage, f.representative, now - 10 * HOUR_MS);
        insertUserLastActiveEvent(f.storage, "rollup-slice-early", now - 9 * HOUR_MS);
        insertUserLastActiveEvent(f.storage, "rollup-slice-late", now - 2 * HOUR_MS);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        Start spy = Mockito.spy(f.storage);
        f.cron.setSliceAndPassBudgetForTesting(HOUR_MS, Long.MAX_VALUE);
        f.cron.runOncePerStorageForTesting(f.representative, spy);

        // 10h15m window (watermark - 15 min margin) in 1h slices -> 11 bounded folds, never an unbounded one.
        Mockito.verify(spy, Mockito.times(11))
                .rollupLastActiveFromActivityLog_Transaction(Mockito.any(), Mockito.anyLong(), Mockito.anyLong());
        Mockito.verify(spy, Mockito.never())
                .rollupLastActiveFromActivityLog_Transaction(Mockito.any(), Mockito.anyLong());
        assertEquals(Long.valueOf(now - 9 * HOUR_MS), getLastActive(f.storage, "rollup-slice-early"));
        assertEquals(Long.valueOf(now - 2 * HOUR_MS), getLastActive(f.storage, "rollup-slice-late"));
        // Caught up: the watermark reached the run start and the dirty flag is not re-armed.
        assertTrue(getWatermark(f.storage, f.representative) >= now);
        assertFalse(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));

        stopFixture(f);
    }

    /**
     * A pass that runs out of its time budget keeps what it folded (the watermark is advanced per slice) and
     * leaves the rest of the backlog, with the dirty flag re-armed, to the next pass.
     */
    @Test
    public void aPassOutOfBudgetKeepsItsProgressAndContinuesNextPass() throws Exception {
        TestFixture f = startFixture();

        long now = System.currentTimeMillis();
        long watermark = now - 10 * HOUR_MS;
        setWatermark(f.storage, f.representative, watermark);
        insertUserLastActiveEvent(f.storage, "rollup-budget-early", now - 10 * HOUR_MS + 1000);
        insertUserLastActiveEvent(f.storage, "rollup-budget-late", now - 2 * HOUR_MS);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        // A zero budget: every pass folds exactly one slice.
        f.cron.setSliceAndPassBudgetForTesting(HOUR_MS, 0);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        long firstSliceEnd = watermark - 15 * 60 * 1000L + HOUR_MS;
        assertEquals(Long.valueOf(firstSliceEnd), getWatermark(f.storage, f.representative));
        assertEquals(Long.valueOf(now - 10 * HOUR_MS + 1000), getLastActive(f.storage, "rollup-budget-early"));
        assertNull(getLastActive(f.storage, "rollup-budget-late"));
        assertTrue(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));

        // The next pass resumes from the advanced watermark (minus the margin), not from the old one.
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(Long.valueOf(firstSliceEnd - 15 * 60 * 1000L + HOUR_MS),
                getWatermark(f.storage, f.representative));

        stopFixture(f);
    }

    /**
     * A slice with more active users than one batch is folded in several transactions, each batch continuing
     * after the previous batch's last user; only the transaction of the last batch advances the watermark
     * (core#1531: one statement folding every user of a busy hour outlasted the socket timeout on every pass).
     */
    @Test
    public void aSliceWithMoreUsersThanABatchIsFoldedInSeveralTransactions() throws Exception {
        Utils.setValueInConfig("activity_log_rollup_batch_size", "2");
        TestFixture f = startFixture();

        long now = System.currentTimeMillis();
        setWatermark(f.storage, f.representative, now - 30 * 60 * 1000L);
        insertUserLastActiveEvent(f.storage, "rollup-batch", now - 10 * 60 * 1000L);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        // Two full batches, then the real fold finishes the window.
        Start spy = Mockito.spy(f.storage);
        Mockito.doReturn(LastActiveRollupBatch.more(APP_ID, "a"))
                .doReturn(LastActiveRollupBatch.more(APP_ID, "b"))
                .doCallRealMethod()
                .when(spy).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(), Mockito.anyLong(),
                        Mockito.anyLong(), Mockito.any(), Mockito.anyInt());
        f.cron.runOncePerStorageForTesting(f.representative, spy);

        ArgumentCaptor<LastActiveRollupBatch> after = ArgumentCaptor.forClass(LastActiveRollupBatch.class);
        Mockito.verify(spy, Mockito.times(3)).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(),
                Mockito.anyLong(), Mockito.anyLong(), after.capture(), Mockito.eq(2));
        assertNull(after.getAllValues().get(0));
        assertEquals("a", after.getAllValues().get(1).lastUserId);
        assertEquals("b", after.getAllValues().get(2).lastUserId);
        assertEquals(Long.valueOf(now - 10 * 60 * 1000L), getLastActive(f.storage, "rollup-batch"));
        assertTrue(getWatermark(f.storage, f.representative) >= now);
        assertFalse(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));

        stopFixture(f);
    }

    /**
     * The pass budget is also checked between the batches of a slice, so a slice with many batches can't hold
     * the pass past its budget (and the cron's interval). The batch cursor is stored in each batch's transaction,
     * so the next pass resumes the slice after the last committed batch instead of starting it over.
     */
    @Test
    public void aPassOutOfBudgetStopsBetweenBatchesAndTheNextPassResumesTheSlice() throws Exception {
        TestFixture f = startFixture();

        long now = System.currentTimeMillis();
        long watermark = now - 30 * 60 * 1000L;
        setWatermark(f.storage, f.representative, watermark);
        insertUserLastActiveEvent(f.storage, "rollup-batch-budget", now - 10 * 60 * 1000L);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        // A zero budget: the pass stops after its first committed batch.
        f.cron.setSliceAndPassBudgetForTesting(HOUR_MS, 0);
        Start spy = Mockito.spy(f.storage);
        Mockito.doReturn(LastActiveRollupBatch.more(APP_ID, "a"))
                .doReturn(LastActiveRollupBatch.more(APP_ID, "b"))
                .doCallRealMethod()
                .when(spy).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(), Mockito.anyLong(),
                        Mockito.anyLong(), Mockito.any(), Mockito.anyInt());
        f.cron.runOncePerStorageForTesting(f.representative, spy);

        Mockito.verify(spy, Mockito.times(1)).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(),
                Mockito.anyLong(), Mockito.anyLong(), Mockito.any(), Mockito.anyInt());
        assertEquals(Long.valueOf(watermark), getWatermark(f.storage, f.representative));
        assertTrue(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));

        // The next pass continues the slice after "a", then folds the rest of the window from the slice's end.
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.setSliceAndPassBudgetForTesting(HOUR_MS, Long.MAX_VALUE);
        Start spy2 = Mockito.spy(f.storage);
        f.cron.runOncePerStorageForTesting(f.representative, spy2);

        ArgumentCaptor<Long> from = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> to = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<LastActiveRollupBatch> after = ArgumentCaptor.forClass(LastActiveRollupBatch.class);
        Mockito.verify(spy2, Mockito.times(2)).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(),
                from.capture(), to.capture(), after.capture(), Mockito.anyInt());
        assertEquals(Long.valueOf(watermark - 15 * 60 * 1000L), from.getAllValues().get(0));
        assertEquals("a", after.getAllValues().get(0).lastUserId);
        assertEquals(to.getAllValues().get(0), from.getAllValues().get(1));
        assertNull(after.getAllValues().get(1));
        assertEquals(Long.valueOf(now - 10 * 60 * 1000L), getLastActive(f.storage, "rollup-batch-budget"));
        assertTrue(getWatermark(f.storage, f.representative) >= now);
        assertFalse(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));
        // The slice's last batch cleared the cursor.
        KeyValueInfo cursor = f.storage.getKeyValue(f.representative, RollupUserLastActive.BATCH_CURSOR_KEY);
        assertTrue(cursor == null || cursor.value.isEmpty());

        stopFixture(f);
    }

    /**
     * A stored batch cursor whose slice ends at or before the storage's progress (e.g. another instance folded
     * past it) is ignored: the pass folds its window from the first batch.
     */
    @Test
    public void aBatchCursorBehindTheWatermarkIsIgnored() throws Exception {
        TestFixture f = startFixture();

        long now = System.currentTimeMillis();
        setWatermark(f.storage, f.representative, now - 30 * 60 * 1000L);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        f.cron.setSliceAndPassBudgetForTesting(HOUR_MS, 0);
        Start spy = Mockito.spy(f.storage);
        Mockito.doReturn(LastActiveRollupBatch.more(APP_ID, "a"))
                .doCallRealMethod()
                .when(spy).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(), Mockito.anyLong(),
                        Mockito.anyLong(), Mockito.any(), Mockito.anyInt());
        f.cron.runOncePerStorageForTesting(f.representative, spy);

        // Another instance folds past the cursor's slice.
        setWatermark(f.storage, f.representative, System.currentTimeMillis());
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.setSliceAndPassBudgetForTesting(HOUR_MS, Long.MAX_VALUE);
        Start spy2 = Mockito.spy(f.storage);
        f.cron.runOncePerStorageForTesting(f.representative, spy2);

        ArgumentCaptor<LastActiveRollupBatch> after = ArgumentCaptor.forClass(LastActiveRollupBatch.class);
        Mockito.verify(spy2, Mockito.times(1)).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(),
                Mockito.anyLong(), Mockito.anyLong(), after.capture(), Mockito.anyInt());
        assertNull(after.getValue());

        stopFixture(f);
    }

    /**
     * A batch that fails after earlier batches of the slice committed leaves the watermark where it was, so the
     * next pass folds the slice again, resuming after the last committed batch.
     */
    @Test
    public void aFailedBatchLeavesTheWatermarkForTheNextPass() throws Exception {
        TestFixture f = startFixture();

        long now = System.currentTimeMillis();
        long watermark = now - 30 * 60 * 1000L;
        setWatermark(f.storage, f.representative, watermark);
        insertUserLastActiveEvent(f.storage, "rollup-batch-fail", now - 10 * 60 * 1000L);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);

        Start spy = Mockito.spy(f.storage);
        Mockito.doReturn(LastActiveRollupBatch.more(APP_ID, "a"))
                .doThrow(new StorageQueryException(new SQLException("socket timeout")))
                .when(spy).rollupLastActiveFromActivityLogBatch_Transaction(Mockito.any(), Mockito.anyLong(),
                        Mockito.anyLong(), Mockito.any(), Mockito.anyInt());
        try {
            f.cron.runOncePerStorageForTesting(f.representative, spy);
            fail("expected the failed batch to fail the pass");
        } catch (Exception expected) {
        }

        assertEquals(Long.valueOf(watermark), getWatermark(f.storage, f.representative));
        assertTrue(RollupDirtySignal.getInstance(f.main).consumeDirty(f.userPoolId));

        // The next pass folds the slice from the same watermark.
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(Long.valueOf(now - 10 * 60 * 1000L), getLastActive(f.storage, "rollup-batch-fail"));
        assertTrue(getWatermark(f.storage, f.representative) >= now);

        stopFixture(f);
    }

    /**
     * Consecutive failed passes are counted per storage (from the third one on they are also logged to the
     * console, with the cause), and a pass that succeeds resets the count.
     */
    @Test
    public void consecutiveFailuresAreCountedAndResetBySuccess() throws Exception {
        TestFixture f = startFixture();

        insertUserLastActiveEvent(f.storage, "rollup-fail-count", System.currentTimeMillis() - 1000);
        Start failing = Mockito.spy(f.storage);
        Mockito.doThrow(new StorageQueryException(new java.sql.SQLException("simulated socket timeout")))
                .when(failing)
                .rollupLastActiveFromActivityLog_Transaction(Mockito.any(), Mockito.anyLong(), Mockito.anyLong());

        java.io.PrintStream originalErr = System.err;
        java.io.ByteArrayOutputStream console = new java.io.ByteArrayOutputStream();
        try {
            for (int i = 1; i <= 3; i++) {
                if (i == 3) {
                    System.setErr(new java.io.PrintStream(console, true));
                }
                RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
                try {
                    f.cron.runOncePerStorageForTesting(f.representative, failing);
                    fail("expected the fold to throw");
                } catch (Exception expected) {
                    // counted below
                }
                assertEquals(i, f.cron.getConsecutiveFailuresForTesting(f.userPoolId));
            }
        } finally {
            System.setErr(originalErr);
        }
        // the third failure's console alert names the cause, not just the failure count
        String alert = console.toString();
        assertTrue(alert, alert.contains("failed 3 passes in a row"));
        assertTrue(alert, alert.contains("SQLException: simulated socket timeout"));

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(0, f.cron.getConsecutiveFailuresForTesting(f.userPoolId));
        assertNotNull(getLastActive(f.storage, "rollup-fail-count"));

        stopFixture(f);
    }

    /**
     * Several tenants share one storage, and each can hold a watermark: the representative tenant (the first in
     * the storage's tenant group) is not stable, so an earlier representative, or a manual fix-up, may have left
     * a newer watermark under another tenant. A pass works from the latest watermark of any tenant in the
     * storage, not from the representative's own stale one.
     */
    @Test
    public void aPassWorksFromTheLatestWatermarkOfAnyTenantInTheStorage() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        // The representative's watermark is two weeks old; another tenant's is an hour old and is the true
        // progress of the storage's rollup.
        setWatermark(f.storage, f.representative, now - 14 * DAY_MS);
        setWatermark(f.storage, other, now - 60 * 60 * 1000L);

        // A probe between the two watermarks: a pass that starts from the representative's stale watermark
        // (or from retention) folds it, a pass that starts from the latest watermark does not.
        String probe = "rollup-latest-probe";
        String fresh = "rollup-latest-fresh";
        insertUserLastActiveEvent(f.storage, probe, now - 3 * DAY_MS);
        insertUserLastActiveEvent(f.storage, fresh, now - 10 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertEquals(Long.valueOf(now - 10 * 60 * 1000L), getLastActive(f.storage, fresh));
        assertNull(getLastActive(f.storage, probe));
        // The pass writes its progress under the representative, which is now the latest again.
        Long written = getWatermark(f.storage, f.representative);
        assertNotNull(written);
        assertTrue(written >= now);

        stopFixture(f);
    }

    /**
     * When the representative changes (a tenant was added or removed, a reload, a restart), the new
     * representative has no watermark of its own. Its first pass continues from the previous representative's
     * watermark instead of re-folding the whole retention window.
     */
    @Test
    public void aNewRepresentativeContinuesFromThePreviousRepresentativesWatermark() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier next = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        String first = "rollup-switch-first";
        insertUserLastActiveEvent(f.storage, first, now - 5 * 60 * 1000L);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(Long.valueOf(now - 5 * 60 * 1000L), getLastActive(f.storage, first));
        Long previous = getWatermark(f.storage, f.representative);
        assertNotNull(previous);
        assertNull(getWatermark(f.storage, next));

        // A probe well before the previous watermark: only a pass that falls back to now - retention folds it.
        String probe = "rollup-switch-probe";
        String second = "rollup-switch-second";
        insertUserLastActiveEvent(f.storage, probe, now - 3 * DAY_MS);
        insertUserLastActiveEvent(f.storage, second, now + 1000);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(next, f.storage);

        assertEquals(Long.valueOf(now + 1000), getLastActive(f.storage, second));
        assertNull(getLastActive(f.storage, probe));
        Long written = getWatermark(f.storage, next);
        assertNotNull(written);
        assertTrue(written >= previous);

        stopFixture(f);
    }

    /**
     * An instance whose clock ran ahead left a watermark far in the future under a tenant that is no longer the
     * representative. Passes rewrite only the representative's (and its backup's) row, so if that value were
     * trusted it would win every pass and keep the window in the future. It is ignored: the pass works from the
     * latest believable watermark, and activity between that one and now is folded.
     */
    @Test
    public void aFutureWatermarkUnderAnotherTenantDoesNotStallTheRollup() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        setWatermark(f.storage, f.representative, now - 60 * 60 * 1000L);
        setWatermark(f.storage, other, now + 2 * DAY_MS);

        // gap: after the representative's real progress but more than the margin before now, so a pass that
        // clamped the future value to the run start (instead of ignoring it) would skip it.
        String gap = "rollup-future-gap";
        String fresh = "rollup-future-fresh";
        insertUserLastActiveEvent(f.storage, gap, now - 40 * 60 * 1000L);
        insertUserLastActiveEvent(f.storage, fresh, now - 10 * 60 * 1000L);

        for (int i = 0; i < 2; i++) {
            RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
            f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        }

        assertEquals(Long.valueOf(now - 40 * 60 * 1000L), getLastActive(f.storage, gap));
        assertEquals(Long.valueOf(now - 10 * 60 * 1000L), getLastActive(f.storage, fresh));
        Long written = getWatermark(f.storage, f.representative);
        assertNotNull(written);
        assertTrue(written >= now && written < now + DAY_MS);
        // The future value is overwritten, so it can't win once real time comes within the margin of it.
        Long orphan = getWatermark(f.storage, other);
        assertNotNull(orphan);
        assertTrue(orphan < now + DAY_MS);

        stopFixture(f);
    }

    /**
     * The representative's app is deleted between two passes, and its watermark row goes with it (key_value
     * cascades with the tenant). Each pass also writes its progress under a tenant of another app in the
     * storage, so the next representative continues from there instead of re-folding from now - retention.
     */
    @Test
    public void removingTheRepresentativesAppKeepsTheStoragesProgress() throws Exception {
        // A tenant id only to switch multitenancy on; the test's representatives are the apps' public tenants.
        TestFixture f = startFixture("t1");
        TenantIdentifier base = new TenantIdentifier(null, null, null);
        TestMultitenancyAPIHelper.createApp(f.main, base, "aaa", true, true, true, new JsonObject());
        TestMultitenancyAPIHelper.createApp(f.main, base, "bbb", true, true, true, new JsonObject());
        TenantIdentifier repA = new TenantIdentifier(null, "aaa", null);
        TenantIdentifier repB = new TenantIdentifier(null, "bbb", null);

        long now = System.currentTimeMillis();
        String first = "rollup-removed-first";
        insertUserLastActiveEvent(f.storage, first, now - 5 * 60 * 1000L);
        RollupUserLastActive cron1 = RollupUserLastActive.getNewInstanceForTesting(f.main,
                StorageLayer.getTenantsWithUniqueUserPoolId(f.main));
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        cron1.runOncePerStorageForTesting(repA, f.storage);
        assertEquals(Long.valueOf(now - 5 * 60 * 1000L), getLastActive(f.storage, first));
        assertNotNull(getWatermark(f.storage, repA));

        TestMultitenancyAPIHelper.deleteApp(base, "aaa", f.main);

        // A probe well before the first pass's watermark: only a pass that falls back to now - retention folds it.
        String probe = "rollup-removed-probe";
        insertUserLastActiveEvent(f.storage, probe, now - 3 * DAY_MS);

        RollupUserLastActive cron2 = RollupUserLastActive.getNewInstanceForTesting(f.main,
                StorageLayer.getTenantsWithUniqueUserPoolId(f.main));
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        cron2.runOncePerStorageForTesting(repB, f.storage);

        assertNull(getLastActive(f.storage, probe));
        assertNotNull(getWatermark(f.storage, repB));

        stopFixture(f);
    }

    /**
     * An unparsable watermark under one tenant is skipped: the pass works from another tenant's valid one.
     */
    @Test
    public void anUnparsableWatermarkIsSkippedInFavourOfAnotherTenantsValidOne() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        f.storage.setKeyValue(f.representative, RollupUserLastActive.WATERMARK_KEY, new KeyValueInfo("not-a-number"));
        setWatermark(f.storage, other, now - 60 * 60 * 1000L);

        String probe = "rollup-unparsable-probe";
        String fresh = "rollup-unparsable-fresh";
        insertUserLastActiveEvent(f.storage, probe, now - 3 * DAY_MS);
        insertUserLastActiveEvent(f.storage, fresh, now - 10 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertEquals(Long.valueOf(now - 10 * 60 * 1000L), getLastActive(f.storage, fresh));
        assertNull(getLastActive(f.storage, probe));
        Long written = getWatermark(f.storage, f.representative);
        assertNotNull(written);
        assertTrue(written >= now);

        stopFixture(f);
    }

    /**
     * When no tenant has a usable watermark, the pass doesn't fail: it falls back to now - retention like a
     * storage that has none, and replaces the representative's bad value.
     */
    @Test
    public void onlyUnparsableWatermarksFallBackToRetention() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        f.storage.setKeyValue(f.representative, RollupUserLastActive.WATERMARK_KEY, new KeyValueInfo("garbage"));
        f.storage.setKeyValue(other, RollupUserLastActive.WATERMARK_KEY, new KeyValueInfo(""));

        String probe = "rollup-all-unparsable-probe";
        insertUserLastActiveEvent(f.storage, probe, now - 3 * DAY_MS);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertEquals(Long.valueOf(now - 3 * DAY_MS), getLastActive(f.storage, probe));
        assertEquals(0, f.cron.getConsecutiveFailuresForTesting(f.userPoolId));
        Long written = getWatermark(f.storage, f.representative);
        assertNotNull(written);
        assertTrue(written >= now);

        stopFixture(f);
    }

    /**
     * An instance whose clock runs more than the margin ahead completes a normal pass, so the representative's
     * and the backup's rows (the only rows a pass writes) both hold a value in the future. The next pass of a
     * correctly-clocked instance must not treat that as "no watermark" and re-fold the whole retention window:
     * it works from a bounded lookback before its run start instead.
     */
    @Test
    public void aSkewedInstancesPassDoesNotMakeTheNextPassRefoldTheRetentionWindow() throws Exception {
        TestFixture f = startFixture("t1", "t2");

        long now = System.currentTimeMillis();
        String first = "rollup-skewed-first";
        insertUserLastActiveEvent(f.storage, first, now - 60 * 1000L);
        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        assertEquals(Long.valueOf(now - 60 * 1000L), getLastActive(f.storage, first));

        // The skewed instance's pass (clock an hour ahead) writes its run start into the same rows.
        long skewed = System.currentTimeMillis() + 60 * 60 * 1000L;
        int rowsWritten = 0;
        for (TenantIdentifier t : groupOf(f)) {
            if (getWatermark(f.storage, t) != null) {
                setWatermark(f.storage, t, skewed);
                rowsWritten++;
            }
        }
        assertEquals(2, rowsWritten);

        // probe: long folded already, only a pass that falls back to now - retention folds it again.
        // recent: within the bounded lookback, folded by the next pass.
        String probe = "rollup-skewed-probe";
        String recent = "rollup-skewed-recent";
        insertUserLastActiveEvent(f.storage, probe, now - 20 * DAY_MS);
        insertUserLastActiveEvent(f.storage, recent, now - 30 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertNull(getLastActive(f.storage, probe));
        assertEquals(Long.valueOf(now - 30 * 60 * 1000L), getLastActive(f.storage, recent));
        Long written = getWatermark(f.storage, f.representative);
        assertNotNull(written);
        assertTrue(written >= now && written < skewed);

        stopFixture(f);
    }

    /**
     * A watermark a little in the future (within the margin) under a tenant that passes don't rewrite: once real
     * time catches up with it, it would beat the storage's real progress and the window would start after
     * activity no pass has folded yet. It is not used, and the pass overwrites it so it can't win later either.
     */
    @Test
    public void anOrphanedFutureWatermarkIsNotUsedAndIsOverwritten() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        // The previous pass ran 10 minutes ago; the orphan is 14 minutes ahead, inside the margin.
        setWatermark(f.storage, f.representative, now - 10 * 60 * 1000L);
        setWatermark(f.storage, other, now + 14 * 60 * 1000L);

        String afterPreviousPass = "rollup-orphan-after-previous-pass";
        insertUserLastActiveEvent(f.storage, afterPreviousPass, now - 5 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        long afterPass = System.currentTimeMillis();

        assertEquals(Long.valueOf(now - 5 * 60 * 1000L), getLastActive(f.storage, afterPreviousPass));
        Long orphan = getWatermark(f.storage, other);
        assertNotNull(orphan);
        assertTrue(orphan >= now && orphan <= afterPass);

        stopFixture(f);
    }

    /**
     * The representative and the backup disagree, which happens only after one of them changed: the
     * representative holds believable progress from three hours ago, the backup (a former representative) a
     * value two days in the future from an instance whose clock ran ahead. The bounded lookback is only a guess,
     * so it must not win over the stored progress: the pass starts from the earlier of the two and folds the
     * activity in between.
     */
    @Test
    public void aFutureBackupDoesNotWinOverTheRepresentativesEarlierProgress() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier backup = groupOf(f).get(1);

        long now = System.currentTimeMillis();
        setWatermark(f.storage, f.representative, now - 3 * 60 * 60 * 1000L);
        setWatermark(f.storage, backup, now + 2 * DAY_MS);

        // pending: after the representative's progress, before the guessed start (run start - 1 hour).
        // probe: long before the representative's progress, so only a deeper fallback would fold it.
        String pending = "rollup-future-backup-pending";
        String probe = "rollup-future-backup-probe";
        insertUserLastActiveEvent(f.storage, pending, now - 2 * 60 * 60 * 1000L);
        insertUserLastActiveEvent(f.storage, probe, now - 20 * DAY_MS);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        long afterPass = System.currentTimeMillis();

        assertEquals(Long.valueOf(now - 2 * 60 * 60 * 1000L), getLastActive(f.storage, pending));
        assertNull(getLastActive(f.storage, probe));
        Long written = getWatermark(f.storage, backup);
        assertNotNull(written);
        assertTrue(written >= now && written <= afterPass);

        stopFixture(f);
    }

    /**
     * The representative is in the future after a skewed pass, and the backup was just chosen and holds a row
     * from long ago (e.g. a pre-12.5.2 representative's). That row is stored progress and the lookback only a
     * guess, so the pass starts from the row, whatever its age: a longer re-fold, once, rather than risking
     * activity the skewed pass didn't fold.
     */
    @Test
    public void aStaleNewBackupIsRefoldedFromRatherThanSkippedAfterASkewedPass() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier backup = groupOf(f).get(1);

        long now = System.currentTimeMillis();
        setWatermark(f.storage, f.representative, now + 2 * DAY_MS);
        setWatermark(f.storage, backup, now - 20 * DAY_MS);

        // older: after the backup's progress, long before the lookback; only a pass from the backup folds it.
        String older = "rollup-stale-backup-older";
        String recent = "rollup-stale-backup-recent";
        insertUserLastActiveEvent(f.storage, older, now - 19 * DAY_MS);
        insertUserLastActiveEvent(f.storage, recent, now - 30 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        for (int i = 0; i < 3 && !Long.valueOf(now - 30 * 60 * 1000L).equals(getLastActive(f.storage, recent)); i++) {
            f.cron.runOncePerStorageForTesting(f.representative, f.storage);
            RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        }

        assertEquals(Long.valueOf(now - 19 * DAY_MS), getLastActive(f.storage, older));
        assertEquals(Long.valueOf(now - 30 * 60 * 1000L), getLastActive(f.storage, recent));

        stopFixture(f);
    }

    /**
     * Rolling upgrade from 12.5.1: an old-version instance writes the watermark only under its own (hash-order)
     * representative, which to this version is just another tenant, and the representative and backup rows are
     * still empty. Its clock runs a few seconds ahead of this instance's. That value is the storage's real
     * progress: the pass must work from it rather than re-fold the retention window, and must overwrite it with
     * its run start, not with an old slice end the old instance would then re-fold from.
     */
    @Test
    public void aSlightlyFutureWatermarkUnderAnotherTenantIsTheStoragesProgress() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        setWatermark(f.storage, other, now + 30 * 1000L);

        // probe: long folded already, only a pass falling back to now - retention folds it again.
        // recent: after the old instance's pass would have, within the margin; folded by this pass.
        String probe = "rollup-upgrade-probe";
        String recent = "rollup-upgrade-recent";
        insertUserLastActiveEvent(f.storage, probe, now - 20 * DAY_MS);
        insertUserLastActiveEvent(f.storage, recent, now - 5 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        long afterPass = System.currentTimeMillis();

        assertNull(getLastActive(f.storage, probe));
        assertEquals(Long.valueOf(now - 5 * 60 * 1000L), getLastActive(f.storage, recent));
        Long orphan = getWatermark(f.storage, other);
        assertNotNull(orphan);
        assertTrue(orphan >= now && orphan <= afterPass);
        Long written = getWatermark(f.storage, f.representative);
        assertNotNull(written);
        assertTrue(written >= now && written <= afterPass);

        stopFixture(f);
    }

    /**
     * The only stored value is far in the future under another tenant: it says nothing about when its pass ran,
     * so it is not used, but the pass works from the bounded lookback instead of re-folding the retention window.
     */
    @Test
    public void aFarFutureWatermarkUnderAnotherTenantAloneDoesNotRefoldTheRetentionWindow() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        setWatermark(f.storage, other, now + 2 * DAY_MS);

        String probe = "rollup-far-orphan-probe";
        String recent = "rollup-far-orphan-recent";
        insertUserLastActiveEvent(f.storage, probe, now - 20 * DAY_MS);
        insertUserLastActiveEvent(f.storage, recent, now - 30 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);
        long afterPass = System.currentTimeMillis();

        assertNull(getLastActive(f.storage, probe));
        assertEquals(Long.valueOf(now - 30 * 60 * 1000L), getLastActive(f.storage, recent));
        Long orphan = getWatermark(f.storage, other);
        assertNotNull(orphan);
        assertTrue(orphan >= now && orphan <= afterPass);

        stopFixture(f);
    }

    /**
     * The representative and backup agree on progress from 7 hours ago (a backlog being worked through), and
     * another tenant holds a value far in the future (e.g. a 12.5.1 instance whose clock runs ahead, during a
     * rolling upgrade). That value doesn't show the activity after the stored progress was folded, so the pass
     * must keep working from the stored progress, not jump to the lookback.
     */
    @Test
    public void aFarFutureWatermarkUnderAnotherTenantDoesNotSkipTheStoredProgress() throws Exception {
        TestFixture f = startFixture("t1", "t2");
        TenantIdentifier backup = groupOf(f).get(1);
        TenantIdentifier other = anotherTenantInTheStorage(f);

        long now = System.currentTimeMillis();
        setWatermark(f.storage, f.representative, now - 7 * 60 * 60 * 1000L);
        setWatermark(f.storage, backup, now - 7 * 60 * 60 * 1000L);
        setWatermark(f.storage, other, now + 2 * DAY_MS);

        String backlog = "rollup-far-orphan-backlog";
        insertUserLastActiveEvent(f.storage, backlog, now - 210 * 60 * 1000L);

        RollupDirtySignal.getInstance(f.main).markDirty(f.userPoolId);
        f.cron.runOncePerStorageForTesting(f.representative, f.storage);

        assertEquals(Long.valueOf(now - 210 * 60 * 1000L), getLastActive(f.storage, backlog));
        Long orphan = getWatermark(f.storage, other);
        assertNotNull(orphan);
        assertTrue(orphan < now + DAY_MS);

        stopFixture(f);
    }

    // ---- fixture ----

    private static class TestFixture {
        io.supertokens.Main main;
        TestingProcessManager.TestingProcess process;
        Start storage;
        TenantIdentifier representative;
        String userPoolId;
        RollupUserLastActive cron;
    }

    private TestFixture startFixture(String... tenantIds) throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args, false);
        process.getProcess().setForceInMemoryDB();
        if (tenantIds.length > 0) {
            FeatureFlagTestContent.getInstance(process.getProcess())
                    .setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES, new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});
        }
        // Neutralise the auto-registered rollup cron so only the test-driven passes run.
        CronTaskTest.getInstance(process.getProcess())
                .setInitialWaitTimeInSeconds(RollupUserLastActive.RESOURCE_KEY, 24 * 3600);
        CronTaskTest.getInstance(process.getProcess())
                .setIntervalInSeconds(RollupUserLastActive.RESOURCE_KEY, 24 * 3600);
        process.startProcess();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        // Tenants of the public app on the same (in-memory) storage, so they share one user pool group.
        for (String tenantId : tenantIds) {
            TestMultitenancyAPIHelper.createTenant(process.getProcess(), new TenantIdentifier(null, null, null),
                    tenantId, true, true, true, new JsonObject());
        }

        TestFixture f = new TestFixture();
        f.main = process.getProcess();
        f.process = process;
        f.storage = (Start) StorageLayer.getStorage(process.getProcess());
        List<List<TenantIdentifier>> tenantsInfo = StorageLayer.getTenantsWithUniqueUserPoolId(process.getProcess());
        f.representative = tenantsInfo.get(0).get(0);
        f.userPoolId = f.storage.getUserPoolId();
        f.cron = RollupUserLastActive.getNewInstanceForTesting(process.getProcess(), tenantsInfo);
        return f;
    }

    private List<TenantIdentifier> groupOf(TestFixture f) {
        for (List<TenantIdentifier> g : f.cron.getTenantsInfo()) {
            if (g.contains(f.representative)) {
                return g;
            }
        }
        fail("the representative is in no tenant group");
        return null;
    }

    private TenantIdentifier anotherTenantInTheStorage(TestFixture f) {
        List<TenantIdentifier> group = groupOf(f);
        assertEquals(3, group.size());
        // The last tenant of the group: the one after the representative holds the backup copy of the watermark.
        TenantIdentifier other = group.get(group.size() - 1);
        if (other.equals(f.representative)) {
            fail("the storage has no tenant besides the representative");
        }
        return other;
    }

    private void stopFixture(TestFixture f) throws Exception {
        f.process.kill();
        assertNotNull(f.process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // ---- helpers ----

    private Long getWatermark(Start storage, TenantIdentifier representative) throws Exception {
        KeyValueInfo info = storage.getKeyValue(representative, RollupUserLastActive.WATERMARK_KEY);
        return info == null ? null : Long.parseLong(info.value);
    }

    private void setWatermark(Start storage, TenantIdentifier representative, long millis) throws Exception {
        storage.setKeyValue(representative, RollupUserLastActive.WATERMARK_KEY,
                new KeyValueInfo(String.valueOf(millis)));
    }

    private Long getLastActive(Start storage, String userId) throws Exception {
        String query = "SELECT last_active_time FROM " + USER_LAST_ACTIVE + " WHERE app_id = ? AND user_id = ?";
        return storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            try (PreparedStatement pst = sqlCon.prepareStatement(query)) {
                pst.setString(1, APP_ID);
                pst.setString(2, userId);
                try (ResultSet rs = pst.executeQuery()) {
                    return rs.next() ? Long.valueOf(rs.getLong(1)) : null;
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private void dropUserLastActiveTable(Start storage) throws Exception {
        storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            try (PreparedStatement pst = sqlCon.prepareStatement("DROP TABLE " + USER_LAST_ACTIVE)) {
                pst.executeUpdate();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            storage.commitTransaction(con);
            return null;
        });
    }

    private void insertUserLastActiveEvent(Start storage, String userId, long createdAt) throws Exception {
        // The fold now credits a user only if their auth record (app_id_to_user_id) lives on this storage, so
        // seed a mapping for the user. Best-effort and idempotent.
        ensureUserMappingBestEffort(storage, userId);
        // For an activity event the user is its own primary_or_recipe_user_id. 'sign_in' is a folded type.
        String query = "INSERT INTO " + ACTIVITY_LOG
                + " (app_id, tenant_id, recipe_user_id, primary_or_recipe_user_id, event_type, status, created_at)"
                + " VALUES (?, 'public', ?, ?, 'sign_in', 'success', ?)";
        storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            try (PreparedStatement pst = sqlCon.prepareStatement(query)) {
                pst.setString(1, APP_ID);
                pst.setString(2, userId);
                pst.setString(3, userId);
                pst.setLong(4, createdAt);
                pst.executeUpdate();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            storage.commitTransaction(con);
            return null;
        });
    }

    private void ensureUserMappingBestEffort(Start storage, String userId) throws Exception {
        String query = "INSERT OR IGNORE INTO app_id_to_user_id"
                + " (app_id, user_id, recipe_id, primary_or_recipe_user_id) VALUES (?, ?, 'emailpassword', ?)";
        storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            try (PreparedStatement pst = sqlCon.prepareStatement(query)) {
                pst.setString(1, APP_ID);
                pst.setString(2, userId);
                pst.setString(3, userId);
                pst.executeUpdate();
                storage.commitTransaction(con);
            } catch (Exception ignored) {
                // No app row (deleted-app case): the fold's residency guard must skip this user.
            }
            return null;
        });
    }
}
