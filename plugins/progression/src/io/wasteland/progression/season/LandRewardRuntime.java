package io.wasteland.progression.season;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Main-thread lifecycle driver. Owns no ledger, native data or global scheduler tasks. */
public final class LandRewardRuntime implements AutoCloseable {
    public static final long FALLBACK_TICKS = 1200; // 60 seconds, not every tick
    public static final List<Long> JOIN_DELAYS = List.of(20L, 40L, 100L, 200L);
    public interface Task { void cancel(); }
    public interface Scheduler {
        Task later(long ticks, Runnable work);
        Task repeat(long ticks, Runnable work);
    }
    private final SeasonLedger season;
    private final AccountEntitlementLedger accounts;
    private final NativeLandEntitlementPort port;
    private final LandRewardCoordinator core;
    private final Scheduler scheduler;
    private final BooleanSupplier authorized;
    private final Predicate<UUID> allowed;
    private final Consumer<String> audit;
    private final Set<UUID> online = new HashSet<>();
    private final Map<UUID, Task> retries = new HashMap<>();
    private final Map<UUID, LandRewardCoordinator.ProjectionOutcome> outcomes = new HashMap<>();
    private final Runnable completionListener = this::settlementChanged;
    private Task fallback;
    private boolean started, closed, busy;
    private String state = "INACTIVE";

    public LandRewardRuntime(SeasonLedger season, AccountEntitlementLedger accounts,
                             NativeLandEntitlementPort port, Scheduler scheduler,
                             BooleanSupplier authorized, Predicate<UUID> allowed, Consumer<String> audit) {
        this.season = Objects.requireNonNull(season);
        this.accounts = Objects.requireNonNull(accounts);
        this.port = Objects.requireNonNull(port);
        this.core = new LandRewardCoordinator(season, accounts, port);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.authorized = Objects.requireNonNull(authorized);
        this.allowed = Objects.requireNonNull(allowed);
        this.audit = Objects.requireNonNull(audit);
    }
    public void start(Collection<UUID> present) {
        if (started || closed || !authorized.getAsBoolean()) return;
        started = true;
        season.addCompletionListener(completionListener);
        fallback = scheduler.repeat(FALLBACK_TICKS, this::pulse);
        for (UUID id : present) joined(id);
        pulse(); // cold-start recovery only from real frozen settlements
    }
    public void joined(UUID id) {
        if (!started || closed || !allowed.test(id)) return;
        quit(id);
        online.add(id);
        retry(id, 0);
    }
    private void retry(UUID id, int attempt) {
        if (attempt >= JOIN_DELAYS.size() || closed || !online.contains(id)) return;
        retries.put(id, scheduler.later(JOIN_DELAYS.get(attempt), () -> {
            retries.remove(id);
            if (closed || !online.contains(id)) return;
            safeEntry(id);
            var out = outcomes.get(id);
            if (out == null || out.effectiveTotal() < 0) retry(id, attempt + 1);
        }));
    }
    /** Called after a genuine contribution, or before an actual native command. No amount input. */
    public void safeEntry(UUID id) {
        if (!online.contains(id) || !allowed.test(id)) return;
        pulse();
    }
    /** Also called by genuine external completion notifications; the notification is NOT evidence. */
    public void settlementChanged() { pulse(); }

    public void pulse() {
        if (!started || closed || busy) return;
        busy = true;
        try {
            if (!authorized.getAsBoolean()) { close(); return; }
            if (season.fault().isPresent() || accounts.fault().isPresent()) {
                outcomes.clear(); state("LEDGER_FAULT"); return;
            }
            if (!port.planningAvailable()) { outcomes.clear(); state("NATIVE_UNAVAILABLE"); return; }
            boolean trusted = true;
            for (UUID id : List.copyOf(online)) {
                if (!allowed.test(id)) { quit(id); continue; }
                var out = core.refreshOnline(id);
                outcomes.put(id, out);
                // Never use an old online snapshot after a failed live read for NEW allocation.
                if (out.effectiveTotal() < 0) trusted = false;
            }
            if (!trusted) { state("PENDING_NATIVE_VERIFICATION"); return; }
            String sid = season.activeSeasonId();
            for (int ch = 1; ch <= 16; ch++) {
                if (!season.isChapterCompleted(ch)) break;
                if (accounts.landPlan(sid, ch).isPresent()) continue;
                var rules = season.frozenRules(ch).orElseThrow();
                try { LandRewardState.requirePolicy(rules); }
                catch (RuntimeException absentOrInvalid) {
                    // 52 requires every predecessor plan: do not invent a zero plan for old freezes.
                    state("WAITING_FROZEN_POLICY_C" + ch); return;
                }
                if (!season.settledScoresForChapter(ch).keySet().stream().allMatch(allowed)) {
                    state("NON_SYNTHETIC_SETTLEMENT_C" + ch); return;
                }
                if ((ch - 1) / 4 != 0) {
                    // Force detached reads BEFORE planning (fast retain may hide same-name ext nodes).
                    // Offline players retain their LAST trusted baseline; unknown players stay pending.
                    var scores = season.settledScoresForChapter(ch);
                    boolean unknown = scores.entrySet().stream().anyMatch(e ->
                            LandRewardAllocator.eligible(e.getValue()) && accounts.landBaseline(e.getKey()).isEmpty());
                    if (!unknown) for (var e : scores.entrySet()) {
                        if (!LandRewardAllocator.eligible(e.getValue()) || !online.contains(e.getKey())) continue;
                        var out = core.refreshOnline(e.getKey(), true);
                        outcomes.put(e.getKey(), out);
                        if (out.effectiveTotal() < 0) { state("PENDING_BASELINE_C" + ch); return; }
                    }
                }
                var result = core.reserveChapter(ch);
                if (!result.planned()) { state("PENDING_BASELINE_C" + ch); return; }
                audit.accept("PLANNED c=" + ch + " binding=" + result.plan().bindingHash()
                        + " source=" + result.plan().settlementHash());
                // Finish durable booking first, then synchronously project before returning to gameplay.
                boolean projected = true;
                for (UUID id : List.copyOf(online)) {
                    var out = core.refreshOnline(id);
                    outcomes.put(id, out);
                    if (out.effectiveTotal() < 0) projected = false;
                }
                if (!projected) { state("PENDING_PROJECTION"); return; }
            }
            state("READY");
        } catch (RuntimeException | LinkageError ex) {
            outcomes.clear(); state("PENDING_RECONCILIATION_" + ex.getClass().getSimpleName());
        } finally { busy = false; }
    }
    private void state(String next) {
        if (!next.equals(state)) { state = next; audit.accept(next); }
    }
    /** Self-query verifies native effective, but NEVER triggers reservation/new rewards. */
    public void refreshStatus(UUID id) {
        if (!started || closed || busy || !online.contains(id) || !allowed.test(id)) return;
        try {
            if (!authorized.getAsBoolean()) { close(); return; }
            outcomes.put(id, core.refreshOnline(id));
        } catch (RuntimeException | LinkageError ex) {
            outcomes.remove(id); state("PENDING_NATIVE_VERIFICATION");
        }
    }

    /** No UUIDs, scores, other players or numeric promises for not-yet-planned chapters. */
    public String ownStatus(UUID id) {
        if (!allowed.test(id)) return "领地 QA 未授权。";
        var out = outcomes.get(id);
        String effective = out == null || out.effectiveTotal() < 0 ? "待核对" : "" + out.effectiveTotal();
        int pending = 0;
        for (int ch = 1; ch <= 16; ch++) {
            if (!season.isChapterCompleted(ch) || accounts.landPlan(season.activeSeasonId(), ch).isPresent()) continue;
            var score = season.settledScoresForChapter(ch).get(id);
            if (score != null && LandRewardAllocator.eligible(score)) {
                try { LandRewardState.requirePolicy(season.frozenRules(ch).orElseThrow()); pending++; }
                catch (RuntimeException ignored) { /* no frozen entitlement */ }
            }
        }
        return "领地 earned=" + accounts.landEarnedUnits(id) + " · pending=" + pending
                + "章（未承诺数量） · native effective=" + effective
                + " · " + state + (out == null ? "" : " / " + out.status());
    }
    public void quit(UUID id) {
        Task task = retries.remove(id);
        if (task != null) task.cancel();
        online.remove(id); outcomes.remove(id);
        try { core.clearOwn(id); }
        catch (RuntimeException | LinkageError ex) { state("CLEANUP_PENDING"); }
    }
    /** Native disable is not a ledger failure. Enable recovers through the same cache-only path. */
    public void nativeUnavailable() {
        if (closed) return;
        outcomes.clear();
        for (Task task : retries.values()) task.cancel();
        retries.clear();
        port.clearAll();
        state("NATIVE_UNAVAILABLE");
    }
    public void nativeAvailable() {
        if (closed) return;
        for (UUID id : List.copyOf(online)) { Task old = retries.remove(id); if (old != null) old.cancel(); retry(id, 0); }
    }
    @Override public void close() {
        if (closed) return;
        closed = true;
        season.removeCompletionListener(completionListener);
        if (fallback != null) fallback.cancel();
        for (Task task : retries.values()) task.cancel();
        retries.clear(); outcomes.clear(); online.clear();
        port.clearAll();
        state("CLOSED");
    }
}
