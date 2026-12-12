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

package io.supertokens.cronjobs.rollupUserLastActive;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.supertokens.Main;
import io.supertokens.config.Config;
import io.supertokens.cronjobs.CronTask;
import io.supertokens.cronjobs.CronTaskTest;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.ActiveUsersSQLStorage;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.LastActiveRollupBatch;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.storageLayer.StorageLayer;
import org.jetbrains.annotations.TestOnly;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Derives {@code user_last_active} from the {@code activity_log} by periodically folding recent activity
 * events into the projection (and reconciling users linked away within the window). The folded set is the
 * semantic activity events plus the activity-implying lifecycle events — see {@code RollupEventTypes#FOLD_SET}.
 * Runs once per unique storage via the representative-tenant overload.
 *
 * <p>Per pass:
 * <ul>
 *   <li>A skip-when-idle gate consumes a per-storage in-memory dirty flag ({@link RollupDirtySignal}) set by
 *   the rollup-relevant emit paths. When the flag is clean and the pass is not forced, the cron returns
 *   without borrowing a connection, so an idle pool (with {@code minimum_idle_connections}) stays asleep.
 *   <li>The first pass after startup cannot trust a clean flag (activity may predate this instance — e.g.
 *   rows written by the direct last-active writer), so on a clean first pass it does a cheap
 *   {@link ActivityLogSQLStorage#hasUnfoldedActivitySince} existence check instead.
 *   <li>Every {@link #BACKSTOP_EVERY_N_TICKS}-th tick is an unconditional backstop fold regardless of the
 *   flag, closing the gap where the sole dirty instance dies before folding.
 *   <li>The fold window is {@code max(watermark - MARGIN, now - retention)}; on a missing watermark it falls
 *   back to {@code now - retention}. Retention comes from {@code activity_log_retention_days} via the
 *   representative tenant.
 *   <li>The window is folded in slices of at most {@link #SLICE_MS}, and each slice in batches of at most
 *   {@code activity_log_rollup_batch_size} users, each batch in its own transaction; the transaction of a slice's
 *   last batch also advances the watermark to the slice's end (the last slice's watermark is the run-start time,
 *   and its fold stays open-ended like the unsliced fold). Every statement must fit well inside the storage
 *   connection's socket timeout: a fold that outlasts it is rolled back with its watermark and retried on every
 *   pass, so the projection never catches up (core#1531, where one hour held about 466k active users). The
 *   time window alone doesn't bound that, the number of users in it does, hence the batches. A pass stops after
 *   {@link #PASS_BUDGET_MS}, checked after every batch, and leaves the rest of the backlog (with the dirty flag
 *   set) to the next tick.
 *   <br>Known, accepted effect of slicing: a slice's reconcile only sees the {@code account_linking} events in
 *   that slice. When a recipe user was active in an earlier slice and linked to a primary user in a later one,
 *   the earlier slice credits the recipe user's own row and the later slice removes it. If a pass stops
 *   between those slices (budget, failure, restart), active-user counts include both the recipe and the
 *   primary user until a later pass folds the slice with the link. This only happens while a backlog is being
 *   caught up and heals itself; checking each user's current link inside every slice would cost an extra
 *   lookup per folded user on every pass.
 *   <li>Each batch that leaves users for a next one stores its cursor (the slice and its last user) under
 *   {@link #BATCH_CURSOR_KEY} in its own transaction, so a pass that stops between batches (budget, failure,
 *   skip) leaves the watermark alone and the next pass continues that slice after the cursor, as long as the
 *   slice still holds the storage's progress, rather than starting it over: a slice with more batches than fit
 *   in one budget still completes. The continued slice starts at the new window start for the users after the
 *   cursor; the users before it are not read again over the margin before the cursor's slice (only matters for
 *   rows that became visible after the previous slice was folded, while a backlog is being caught up).
 *   <li>The last batch, the reconcile, the watermark advance and the cursor reset of a slice happen in one
 *   transaction, and the watermark advances only when the fold actually ran: a
 *   storage whose fold skips because a concurrent instance holds its rollup lock returns
 *   {@code SKIPPED}, and this pass then leaves the
 *   watermark where it was (re-arming the dirty flag) so the unfolded window is retried, rather than
 *   advancing past a window it never folded. The
 *   watermark lives in the key-value store under a reserved key, written via the representative tenant and
 *   one backup tenant of the same storage (another app's tenant if there is one), so removing the
 *   representative from the storage doesn't remove the storage's progress with it.
 *   The representative is the first tenant of the storage's userPoolId group
 *   ({@link StorageLayer#REPRESENTATIVE_ORDER}): the public app's public tenant when the storage has it. It
 *   still changes when an app or tenant that sorts first is added to or removed from the storage, and
 *   before 12.5.2 it was picked by hash order, so other tenants may hold an older or newer watermark. So a
 *   pass reads the watermark of every tenant in the group and works from the latest one. Each stored
 *   watermark was written in the transaction of a fold that covered the whole storage, so every one of them
 *   is a valid "folded up to here" point and the latest is the true progress. A watermark in the future
 *   (written by an instance whose clock ran ahead) is not taken at face value: under another tenant it is
 *   overwritten by the pass, since passes don't otherwise rewrite it and it would win once real time caught up
 *   with it, and counts only as progress up to the margin before it (further ahead it is used only when no
 *   watermark is stored at all, as a pass within the lookback below); on the representative or the backup it
 *   stands for the latest pass, and if it is more than the margin ahead the pass works from
 *   {@link #FUTURE_WATERMARK_LOOKBACK_MS} before its run start instead of re-folding the retention window, or
 *   from the other row's stored value if that is earlier, whatever its age: a costlier re-fold is preferred
 *   to skipping activity. So skew beyond the margin can only make a pass miss activity committed after the
 *   skewed pass's fold when no pass ran for longer than that lookback after it.
 *   Reading only the representative's would restart a storage whose representative changed from that
 *   tenant's stale watermark, or from {@code now - retention} if it has none: a re-fold of up to the whole
 *   retention window, during which recent activity is not folded, and which on a large storage may not
 *   finish at all, until unfolded activity ages out of retention and is lost.
 *   <li>On failure — or on a skipped fold — the dirty flag is re-armed so the next tick retries.
 * </ul>
 *
 * <p>Correctness does not depend on cross-instance coordination: the fold is idempotent
 * ({@code GREATEST} on conflict), and a pass works from the latest believable watermark of the storage's
 * tenants (an older value written by a concurrent pass only widens the next window). The storage layer's
 * advisory lock — where supported — merely collapses redundant concurrent work and is not a correctness
 * requirement.
 */
public class RollupUserLastActive extends CronTask {

    public static final String RESOURCE_KEY = "io.supertokens.cronjobs.rollupUserLastActive.RollupUserLastActive";

    // Reserved key under which the per-storage fold watermark (a millisecond timestamp string) is stored in
    // the key-value store, addressed via the representative tenant and its backup.
    public static final String WATERMARK_KEY = "last_active_rollup_watermark";

    // Reserved key under which the representative tenant holds the cursor of a slice that a pass stopped in the
    // middle of (see the class comment), or an empty value once that slice's last batch has run.
    public static final String BATCH_CURSOR_KEY = "last_active_rollup_batch_cursor";

    // How far behind the stored watermark each window reaches, to absorb clock skew and rows that became
    // visible just after a previous pass's snapshot (bounded by transaction visibility and the emit
    // throttle). Comfortably larger than the 5-minute emit throttle; overlap is harmless because the fold
    // is idempotent.
    private static final long WINDOW_MARGIN_MS = 15 * 60 * 1000L;

    // Where a pass starts when the representative's or the backup's watermark is more than the margin in the
    // future, i.e. the latest pass ran on an instance whose clock is ahead. That pass folded everything up to
    // when it ran, but its value doesn't say when that was; falling back to now - retention would re-fold the
    // whole retention window after every such pass. Covers the hourly backstop, so nothing is missed as long
    // as the skewed pass ran within the last hour, and keeps the window to about two slices.
    static final long FUTURE_WATERMARK_LOOKBACK_MS = 60 * 60 * 1000L;

    // Every Nth tick folds unconditionally (ignoring the dirty flag) so a lost dirty signal — e.g. the only
    // instance that saw the activity dies before folding — cannot stall the projection indefinitely. With a
    // 600s interval this is roughly hourly, well inside the retention horizon.
    private static final int BACKSTOP_EVERY_N_TICKS = 6;

    // Upper bound of one slice's window. A normal pass (watermark - MARGIN .. now, about 25 minutes) is a single
    // slice; only a backlog is split.
    static final long SLICE_MS = 60 * 60 * 1000L;

    // How long one pass may keep folding slices before it yields to the next tick, so a deep backlog
    // (e.g. after an upgrade, or the retention fallback) is caught up over several passes instead of holding
    // the cron thread and a pooled connection for its whole duration.
    static final long PASS_BUDGET_MS = 5 * 60 * 1000L;

    // After this many consecutive failed passes for a storage, every further failure is logged to the console
    // as well, so a rollup that cannot make progress is visible in the deployment's logs.
    static final int CONSOLE_ALERT_AFTER_N_FAILURES = 3;

    private static class PerStorageState {
        boolean startupDone = false;
        long passCount = 0;
        int consecutiveFailures = 0;
    }

    private long sliceMs = SLICE_MS;
    private long passBudgetMs = PASS_BUDGET_MS;

    // Per-storage cron state (first-run tracking + tick counting for the backstop). Only ever touched by the
    // cron's own thread(s): passes never overlap (scheduleWithFixedDelay) and a given storage is handled by
    // one thread per pass.
    private final ConcurrentHashMap<String, PerStorageState> stateByUserPoolId = new ConcurrentHashMap<>();

    private RollupUserLastActive(Main main, List<List<TenantIdentifier>> tenantsInfo) {
        super("RollupUserLastActive", main, tenantsInfo, false);
    }

    public static RollupUserLastActive init(Main main, List<List<TenantIdentifier>> tenantsInfo) {
        return (RollupUserLastActive) main.getResourceDistributor()
                .setResource(new TenantIdentifier(null, null, null), RESOURCE_KEY,
                        new RollupUserLastActive(main, tenantsInfo));
    }

    @Override
    protected void doTaskPerStorage(TenantIdentifier representative, Storage storage) throws Exception {
        // Only SQL storages that carry both the activity log and the active-users projection can be folded;
        // e.g. non-SQL stores are skipped.
        if (!(storage instanceof ActiveUsersSQLStorage) || !(storage instanceof ActivityLogSQLStorage)) {
            return;
        }
        ActiveUsersSQLStorage activeUsersStorage = (ActiveUsersSQLStorage) storage;
        ActivityLogSQLStorage activityLogStorage = (ActivityLogSQLStorage) storage;

        String userPoolId = storage.getUserPoolId();
        PerStorageState state = stateByUserPoolId.computeIfAbsent(userPoolId, k -> new PerStorageState());

        boolean firstRun = !state.startupDone;
        boolean backstopDue = !firstRun && (state.passCount % BACKSTOP_EVERY_N_TICKS == 0);
        boolean forced = firstRun || backstopDue;
        state.passCount++;

        RollupDirtySignal dirtySignal = RollupDirtySignal.getInstance(main);
        boolean wasDirty = dirtySignal.consumeDirty(userPoolId);

        if (!forced && !wasDirty) {
            // Nothing new to fold and no forced pass — skip without touching the connection pool.
            return;
        }

        try {
            long runStart = System.currentTimeMillis();
            int retentionDays = Config.getConfig(representative, main).getActivityLogRetentionDays();
            // Upper bound of users folded per transaction. A fold costs a few random index and heap reads per
            // active user, so its duration follows the number of users, not of events: on a 40M-user dataset
            // capped at 3,000 IOPS a batch of 20k took 5-15 s, against the PostgreSQL plugin's 60 s socket
            // timeout (core#1531).
            int foldBatchUsers = Config.getConfig(representative, main).getActivityLogRollupBatchSize();
            long retentionMs = retentionDays * 24L * 60L * 60L * 1000L;

            List<TenantIdentifier> group = getTenantsInSameUserPool(representative);
            TenantIdentifier backup = getWatermarkBackupTenant(group, representative);
            // Other tenants' rows holding a watermark in the future: overwritten by the pass's last slice, with
            // its run start, so they never move back to an earlier slice's end. A 12.5.1 instance still reads
            // its own representative's row, which may be one of these.
            List<TenantIdentifier> futureRows = new ArrayList<>();
            Long watermark = getLatestWatermark(activeUsersStorage, group, representative, backup, runStart,
                    futureRows);
            long windowStart = watermark == null
                    ? runStart - retentionMs
                    : Math.max(watermark - WINDOW_MARGIN_MS, runStart - retentionMs);

            if (firstRun && !wasDirty && !backstopDue) {
                // A fresh dirty flag can't be trusted; only fold if there is actually something to fold.
                // The fold is inclusive of windowStart (created_at >= windowStart) while
                // hasUnfoldedActivitySince is strict (created_at > sinceMillis), so probe at windowStart - 1
                // to keep the existence check aligned with the fold: a row landing exactly on windowStart
                // must not make the check skip a fold the fold itself would perform.
                if (!activityLogStorage.hasUnfoldedActivitySince(windowStart - 1)) {
                    state.startupDone = true;
                    state.consecutiveFailures = 0;
                    return;
                }
            }

            KeyValueInfo storedCursor = activeUsersStorage.getKeyValue(representative, BATCH_CURSOR_KEY);
            boolean cursorStored = storedCursor != null && !storedCursor.value.isEmpty();
            BatchCursor cursor = cursorStored ? BatchCursor.parse(main, representative, storedCursor.value) : null;
            // Resume a stored cursor only while its slice still holds the storage's progress point; otherwise
            // (another pass folded past it, or it is in the future) fold the window from its first batch.
            long progress = watermark == null ? windowStart : Math.max(watermark, windowStart);
            if (cursor != null && !(cursor.from <= progress && progress < cursor.to && cursor.to < runStart)) {
                cursor = null;
            }

            AppIdentifier appIdentifier = representative.toAppIdentifier();
            long sliceStart = windowStart;
            boolean caughtUp = false;
            boolean outOfBudget = false;
            while (true) {
                final long from = sliceStart;
                // A resumed slice keeps the end it had, so its cursor still applies.
                final long to = cursor != null ? cursor.to : Math.min(sliceStart + sliceMs, runStart);
                // The last slice stays open-ended, exactly like the unsliced fold: activity stamped after the
                // run start (another instance's clock running ahead) is folded now rather than a pass later.
                // Its watermark is still the run start, so the next window re-reads that overlap.
                final long foldEnd = to >= runStart ? Long.MAX_VALUE : to;
                // The part of the slice that every user up to a cursor written in this slice has been folded over:
                // a resumed cursor's users were folded from its own start, the rest from this slice's.
                final long cursorFrom = cursor != null ? Math.max(cursor.from, from) : from;
                // The rollup consumes the activity log to maintain a derived projection; it emits no audit
                // events of its own, so it runs through the audited-transaction combinator's zero-event path.
                // The combinator owns the commit.
                // Each batch commits on its own, with its cursor; the transaction of the slice's last batch
                // advances the watermark and clears the cursor.
                LastActiveRollupBatch[] batch = new LastActiveRollupBatch[]{cursor == null ? null : cursor.after};
                cursor = null;
                do {
                    final LastActiveRollupBatch after = batch[0];
                    final boolean clearCursor = cursorStored;
                    activityLogStorage.startAuditedTransaction(appIdentifier, con -> {
                        batch[0] = activeUsersStorage.rollupLastActiveFromActivityLogBatch_Transaction(con, from,
                                foldEnd, after, foldBatchUsers);
                        if (batch[0].outcome == LastActiveRollupBatch.Outcome.MORE) {
                            activeUsersStorage.setKeyValue_Transaction(representative, con, BATCH_CURSOR_KEY,
                                    new KeyValueInfo(new BatchCursor(cursorFrom, to, batch[0]).toJson()));
                        } else if (batch[0].outcome == LastActiveRollupBatch.Outcome.DONE && clearCursor) {
                            activeUsersStorage.setKeyValue_Transaction(representative, con, BATCH_CURSOR_KEY,
                                    new KeyValueInfo(""));
                        }
                        if (batch[0].outcome == LastActiveRollupBatch.Outcome.DONE) {
                            // Advance the watermark only when the fold actually ran, and only to this slice's end
                            // (the run-start time for the last slice, not "now after the fold"): the next window
                            // reaches back to watermark - MARGIN, so under-advancing is always safe. A skipped fold
                            // (another instance holds the storage's rollup lock) folded nothing on this
                            // connection, so advancing here would strand the unfolded window — on a null-watermark
                            // catch-up the deep backlog would never be re-folded, since later windows only reach
                            // back MARGIN.
                            activeUsersStorage.setKeyValue_Transaction(representative, con, WATERMARK_KEY,
                                    new KeyValueInfo(String.valueOf(to)));
                            if (backup != null) {
                                activeUsersStorage.setKeyValue_Transaction(backup, con, WATERMARK_KEY,
                                        new KeyValueInfo(String.valueOf(to)));
                            }
                            if (to >= runStart) {
                                for (TenantIdentifier tenant : futureRows) {
                                    activeUsersStorage.setKeyValue_Transaction(tenant, con, WATERMARK_KEY,
                                            new KeyValueInfo(String.valueOf(to)));
                                }
                            }
                        }
                        return AuditedResult.withoutAudit(null,
                                "The last-active rollup maintains a derived projection by folding existing "
                                        + "activity-log events into the user_last_active projection; it consumes the "
                                        + "audit log rather than producing new events.");
                    });
                    if (batch[0].outcome != LastActiveRollupBatch.Outcome.SKIPPED) {
                        cursorStored = batch[0].outcome == LastActiveRollupBatch.Outcome.MORE;
                    }
                    if (batch[0].outcome == LastActiveRollupBatch.Outcome.MORE
                            && System.currentTimeMillis() - runStart >= passBudgetMs) {
                        // A busy slice has many batches: stop between them too, or one slice could hold the
                        // pass far past its budget and the cron's interval. The batch's cursor is committed,
                        // so the next pass continues the slice from there.
                        outOfBudget = true;
                        break;
                    }
                } while (batch[0].outcome == LastActiveRollupBatch.Outcome.MORE);

                if (batch[0].outcome == LastActiveRollupBatch.Outcome.SKIPPED) {
                    // The fold was skipped (a concurrent instance holds the rollup lock and is folding).
                    // Leave the watermark where the last folded slice put it and stop this pass.
                    break;
                }
                state.startupDone = true;
                if (outOfBudget) {
                    Logging.info(main, representative, "Last-active rollup is catching up: stopped within the "
                            + "slice up to " + to + ", " + ((runStart - from) / 60000)
                            + " minutes of activity left for the next pass", true);
                    break;
                }
                if (to >= runStart) {
                    caughtUp = true;
                    break;
                }
                sliceStart = to;
                if (System.currentTimeMillis() - runStart >= passBudgetMs) {
                    Logging.info(main, representative, "Last-active rollup is catching up: folded up to " + to
                            + ", " + ((runStart - to) / 60000) + " minutes of activity left for the next pass",
                            true);
                    break;
                }
            }

            state.consecutiveFailures = 0;
            if (!caughtUp) {
                // Skipped or out of budget: re-arm the dirty flag so the next tick continues from the watermark.
                dirtySignal.markDirty(userPoolId);
            }
        } catch (Exception e) {
            // Re-arm the dirty flag so the next tick retries this storage.
            dirtySignal.markDirty(userPoolId);
            state.consecutiveFailures++;
            if (state.consecutiveFailures >= CONSOLE_ALERT_AFTER_N_FAILURES) {
                // The cron framework logs task exceptions to the error log only; a rollup that keeps failing
                // leaves user_last_active (and every active-user count) frozen, so surface it on the console.
                // The console line carries only the message (the stack trace goes to the error log), so the
                // cause is part of the message: operators who only collect deployment logs still see it.
                Logging.error(main, representative, "Last-active rollup failed " + state.consecutiveFailures
                        + " passes in a row for this storage; user_last_active is not advancing. Cause: "
                        + describeCause(e), true, e);
            }
            throw e;
        }
    }

    /* The exception and its innermost cause, e.g. "StorageQueryException <- SQLException: socket timeout". */
    static String describeCause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String rootText = root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
        return root == e ? rootText : e.getClass().getSimpleName() + " <- " + rootText;
    }

    /*
     * The latest watermark stored under any tenant of the storage's group (see the class comment), or null if
     * none of them has one. Plain auto-committed reads, one per tenant: no transaction is needed just to fetch
     * the watermark. A value that doesn't parse is skipped like a missing one, so one bad row can't stop the
     * rollup. A value in the future was written by an instance whose clock ran ahead:
     * - Under the representative or the backup, every pass rewrites it, so it is the latest pass's. Up to the
     *   margin ahead it is used as it is, like any skew the margin absorbs. Further ahead it is replaced by
     *   runStart - FUTURE_WATERMARK_LOOKBACK_MS: ignoring it would fall back to now - retention after every
     *   pass of the skewed instance, and clamping it to the run start would skip whatever that pass didn't
     *   fold. That substitute is a guess, unlike a stored value, so it never wins over stored progress: when
     *   the other of the two rows holds a believable value (they differ only after the representative or
     *   backup changed), the pass starts from the earlier of the guess and the latest believable value.
     *   Starting early only re-folds (the fold is idempotent); starting late would skip unfolded activity, so
     *   this holds whatever the stored value's age: a newly chosen row's old value costs a longer re-fold once,
     *   which is preferred to losing activity.
     *   When both rows are in the future the guess is used, so a stale row of another tenant doesn't make
     *   every pass after a skewed one re-fold from that row.
     * - Under any other tenant, no pass rewrites it, so it would beat the real progress once real time came
     *   within the margin of it and skip the activity in between. The tenant is added to futureRows for the
     *   pass to overwrite. Up to the margin ahead (clock drift between instances, or a 12.5.1 instance's pass
     *   during a rolling upgrade, which writes only under its own representative), it counts as progress up
     *   to the margin before it: the pass that wrote it ran at most the margin earlier and folded up to then.
     *   Further ahead it says nothing about when its pass ran, so it is not used. Only when no watermark is
     *   stored at all does the pass work from the lookback guess rather than re-fold the retention window:
     *   stored progress of any age is kept, since a far-future value doesn't show that the activity after it
     *   was folded.
     */
    private Long getLatestWatermark(ActiveUsersSQLStorage storage, List<TenantIdentifier> group,
                                    TenantIdentifier representative, TenantIdentifier backup, long runStart,
                                    List<TenantIdentifier> futureRows) throws Exception {
        Long latest = null;
        boolean skewedRow = false;
        boolean believableRow = false;
        boolean farFutureOrphan = false;
        for (TenantIdentifier tenant : group) {
            KeyValueInfo info = storage.getKeyValue(tenant, WATERMARK_KEY);
            if (info == null) {
                continue;
            }
            long value;
            try {
                value = Long.parseLong(info.value);
            } catch (NumberFormatException e) {
                Logging.warn(main, tenant, "Ignoring an unparsable last-active rollup watermark: " + info.value);
                continue;
            }
            boolean rewrittenByEveryPass = tenant.equals(representative) || tenant.equals(backup);
            if (rewrittenByEveryPass && value > runStart + WINDOW_MARGIN_MS) {
                Logging.warn(main, tenant, "Last-active rollup watermark in the future: " + value + " (now: "
                        + runStart + "); folding from " + (FUTURE_WATERMARK_LOOKBACK_MS / 60000)
                        + " minutes ago instead");
                skewedRow = true;
                continue;
            } else if (!rewrittenByEveryPass && value > runStart) {
                futureRows.add(tenant);
                if (value > runStart + WINDOW_MARGIN_MS) {
                    Logging.warn(main, tenant, "Ignoring and overwriting a last-active rollup watermark in the "
                            + "future: " + value + " (now: " + runStart + ")");
                    farFutureOrphan = true;
                    continue;
                }
                value -= WINDOW_MARGIN_MS;
            }
            if (rewrittenByEveryPass) {
                believableRow = true;
            }
            if (latest == null || value > latest) {
                latest = value;
            }
        }
        if (skewedRow) {
            long guess = runStart - FUTURE_WATERMARK_LOOKBACK_MS;
            if (believableRow) {
                return Math.min(guess, latest);
            }
            return latest == null ? guess : Math.max(guess, latest);
        }
        if (farFutureOrphan && latest == null) {
            return runStart - FUTURE_WATERMARK_LOOKBACK_MS;
        }
        return latest;
    }

    /*
     * The tenant that holds a second copy of the watermark, so that removing the representative from the
     * storage (deleting its app or tenant, or moving it to another storage) doesn't take the storage's progress
     * with it: key_value rows are deleted with their tenant, and a moved tenant is no longer read. The first
     * tenant of another app in the group, since deleting an app removes all its tenants, otherwise the first
     * other tenant; null when the representative is alone in its group. Fixed at one extra row, so a slice
     * writes two rows however many tenants the storage has.
     */
    static TenantIdentifier getWatermarkBackupTenant(List<TenantIdentifier> group, TenantIdentifier representative) {
        TenantIdentifier sameApp = null;
        for (TenantIdentifier tenant : group) {
            if (tenant.equals(representative)) {
                continue;
            }
            if (!tenant.toAppIdentifier().equals(representative.toAppIdentifier())) {
                return tenant;
            }
            if (sameApp == null) {
                sameApp = tenant;
            }
        }
        return sameApp;
    }

    /*
     * Where a slice that a pass stopped in the middle of continues: every user up to {@link #after} (in the
     * fold's (app id, user id) order) has been folded over [from, to), to being the slice's end. Stored as JSON
     * under the representative only; losing it (e.g. with the representative) only means the slice is folded
     * from its first batch again.
     */
    private static class BatchCursor {
        final long from;
        final long to;
        final LastActiveRollupBatch after;

        BatchCursor(long from, long to, LastActiveRollupBatch after) {
            this.from = from;
            this.to = to;
            this.after = after;
        }

        String toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("from", from);
            json.addProperty("to", to);
            json.addProperty("appId", after.lastAppId);
            json.addProperty("userId", after.lastUserId);
            return json.toString();
        }

        /* null, with a warning, for a value that doesn't parse: the slice is then folded from its first batch. */
        static BatchCursor parse(Main main, TenantIdentifier tenant, String value) {
            try {
                JsonObject json = JsonParser.parseString(value).getAsJsonObject();
                return new BatchCursor(json.get("from").getAsLong(), json.get("to").getAsLong(),
                        LastActiveRollupBatch.more(json.get("appId").getAsString(),
                                json.get("userId").getAsString()));
            } catch (RuntimeException e) {
                Logging.warn(main, tenant, "Ignoring an unparsable last-active rollup batch cursor: " + value);
                return null;
            }
        }
    }

    @Override
    public int getIntervalTimeSeconds() {
        if (Main.isTesting) {
            Integer interval = CronTaskTest.getInstance(main).getIntervalInSeconds(RESOURCE_KEY);
            if (interval != null) {
                return interval;
            }
        }
        // Every 10 minutes.
        return 600;
    }

    @Override
    public int getInitialWaitTimeSeconds() {
        if (!Main.isTesting) {
            return getIntervalTimeSeconds();
        }
        Integer waitTime = CronTaskTest.getInstance(main).getInitialWaitTimeInSeconds(RESOURCE_KEY);
        if (waitTime != null) {
            return waitTime;
        }
        return 0;
    }

    @TestOnly
    public void setSliceAndPassBudgetForTesting(long sliceMs, long passBudgetMs) {
        this.sliceMs = sliceMs;
        this.passBudgetMs = passBudgetMs;
    }

    @TestOnly
    public int getConsecutiveFailuresForTesting(String userPoolId) {
        PerStorageState state = stateByUserPoolId.get(userPoolId);
        return state == null ? 0 : state.consecutiveFailures;
    }

    @TestOnly
    public static RollupUserLastActive getNewInstanceForTesting(Main main,
                                                                List<List<TenantIdentifier>> tenantsInfo) {
        return new RollupUserLastActive(main, tenantsInfo);
    }

    @TestOnly
    public void runOncePerStorageForTesting(TenantIdentifier representative, Storage storage) throws Exception {
        doTaskPerStorage(representative, storage);
    }

    /**
     * Synchronously folds every unique storage once, so a test can make activity emitted through the
     * activity log visible in {@code user_last_active} without waiting for the scheduled cron. After the
     * PLAN-011 cutover the rollup is the sole writer of the projection, so tests that assert active-user
     * counts must trigger a fold between the activity and the assertion. Idempotent and monotonic
     * ({@code GREATEST} on conflict), so it is safe to call repeatedly across a test's checkpoints.
     */
    @TestOnly
    public static void runOnceForAllStoragesForTesting(Main main) throws Exception {
        List<List<TenantIdentifier>> tenantsInfo = StorageLayer.getTenantsWithUniqueUserPoolId(main);
        RollupUserLastActive cron = new RollupUserLastActive(main, tenantsInfo);
        for (List<TenantIdentifier> group : tenantsInfo) {
            TenantIdentifier representative = group.get(0);
            cron.doTaskPerStorage(representative, StorageLayer.getStorage(representative, main));
        }
    }
}
