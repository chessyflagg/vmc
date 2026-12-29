package io.wasteland.progression.season;

import io.wasteland.progression.season.AccountEntitlementLedger.AppliedGrant;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.GrantOutcome;
import io.wasteland.progression.season.AccountEntitlementLedger.GrantResult;
import io.wasteland.progression.season.EraRankRewardPlanner.Eligibility;
import io.wasteland.progression.season.EraRankRewardPlanner.EraRankEntry;
import io.wasteland.progression.season.EraRankRewardPlanner.EraRewardPlan;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java thin runtime for era rank coordinate coupon backfill/reconciliation (P3-120).
 *
 * Trust boundary:
 * - Never accepts a caller-supplied player/amount/entry. It ONLY recomputes plans from the real,
 *   already-persisted {@link SeasonLedger} through {@link EraRankRewardPlanner}.
 * - Grants go directly into the existing {@link AccountEntitlementLedger} durable idempotent grant
 *   map using the trusted unique receipt id derived from season + era + winner + rank.
 * - No new persistent ledger, no second database, no in-memory grant state. Crash between winners
 *   is healed by idempotent readback on the next reconcile; conflicting plans fail closed and
 *   never double-grant.
 * - History lives permanently in AccountEntitlementLedger grant entries and is queryable per
 *   owner only via {@link AccountEntitlementLedger#ownAppliedGrants(UUID)}.
 */
public final class EraRankRewardRuntime {
    private static final Pattern RANK_RECEIPT =
            Pattern.compile("^.+:era([1-4]):([0-9a-fA-F-]{36}):coord_rank([1-3])$");
    private static final ReconcileReport EMPTY_REPORT = new ReconcileReport(0, List.of(), List.of(), List.of());

    private final SeasonLedger season;
    private final AccountEntitlementLedger accounts;
    private String lastSignature = "";
    private boolean lastHadErrors = true;

    public record GrantAudit(int era, int rank, UUID player, String sourceReceiptId, long coupons,
                             GrantOutcome outcome) {}

    public record ReconcileReport(int eligibleEras, List<GrantAudit> applied, List<GrantAudit> alreadyApplied,
                                  List<String> errors) {
        public ReconcileReport {
            applied = List.copyOf(applied);
            alreadyApplied = List.copyOf(alreadyApplied);
            errors = List.copyOf(errors);
        }
        public int totalWinnersProcessed() { return applied.size() + alreadyApplied.size(); }
    }

    public record OwnRankAward(int eraNumber, int rank, long coupons, String sourceReceiptId) {}

    public EraRankRewardRuntime(SeasonLedger season, AccountEntitlementLedger accounts) {
        this.season = Objects.requireNonNull(season, "season");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
    }

    /** Full reconcile: recomputes all eligible eras and idempotently applies any missing grants. */
    public ReconcileReport reconcile() {
        ReconcileReport report = reconcileAll(season, accounts);
        lastSignature = ledgerSignature();
        lastHadErrors = !report.errors().isEmpty();
        return report;
    }

    /** Cheap tick helper: only writes when eligibility inputs changed or the previous run had errors. */
    public ReconcileReport reconcileIfChanged() {
        String sig = ledgerSignature();
        if (sig.equals(lastSignature) && !lastHadErrors) return EMPTY_REPORT;
        return reconcile();
    }

    /** Static pure entry for cold-start/test use; still recomputes every plan from the real ledger. */
    public static ReconcileReport reconcileAll(SeasonLedger season, AccountEntitlementLedger accounts) {
        Objects.requireNonNull(season, "season");
        Objects.requireNonNull(accounts, "accounts");
        List<GrantAudit> applied = new ArrayList<>();
        List<GrantAudit> already = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (season.fault().isPresent()) {
            errors.add("SEASON_LEDGER_FAULT");
            return new ReconcileReport(0, applied, already, errors);
        }
        if (accounts.fault().isPresent()) {
            errors.add("ACCOUNT_LEDGER_FAULT");
            return new ReconcileReport(0, applied, already, errors);
        }
        int eligibleEras = 0;
        for (int era = 0; era <= 3; era++) {
            Eligibility el = EraRankRewardPlanner.eligibility(season, era);
            if (el != Eligibility.ELIGIBLE) continue;
            eligibleEras++;
            final EraRewardPlan plan;
            try {
                plan = EraRankRewardPlanner.computeImmutableEraPlan(season, era);
            } catch (RuntimeException ex) {
                errors.add("era" + (era + 1) + " PLAN_RECOMPUTE_FAILED");
                continue;
            }
            for (EraRankEntry entry : plan.winners()) {
                if (entry.coordCoupons() <= 0L) continue;
                try {
                    GrantResult result = accounts.grantFromVerifiedReceipt(
                            entry.sourceReceiptId(),
                            entry.player(),
                            Map.of(EntitlementKind.ERA_COORD_COUPON, entry.coordCoupons()));
                    GrantAudit audit = new GrantAudit(era + 1, entry.rank(), entry.player(),
                            entry.sourceReceiptId(), entry.coordCoupons(), result.outcome());
                    if (result.outcome() == GrantOutcome.APPLIED) applied.add(audit);
                    else already.add(audit);
                } catch (IllegalStateException ex) {
                    String msg = ex.getMessage() == null ? "" : ex.getMessage();
                    errors.add("era" + (era + 1) + " rank" + entry.rank()
                            + (msg.startsWith("GRANT_CONFLICT") ? " GRANT_CONFLICT" : " GRANT_REJECTED"));
                } catch (RuntimeException ex) {
                    errors.add("era" + (era + 1) + " rank" + entry.rank() + " GRANT_ERROR_" + ex.getClass().getSimpleName());
                }
            }
        }
        return new ReconcileReport(eligibleEras, applied, already, errors);
    }

    private String ledgerSignature() {
        StringBuilder sb = new StringBuilder();
        sb.append(season.currentEra()).append('|').append(season.eraTransitionState()).append('|');
        for (int ch = 1; ch <= 16; ch++) sb.append(season.isChapterCompleted(ch) ? '1' : '0');
        return sb.toString();
    }

    /** Own-account grant history parsed from durable receipts; never reveals other players. */
    public List<OwnRankAward> ownAwards(UUID ownPlayer) {
        Objects.requireNonNull(ownPlayer, "ownPlayer");
        List<OwnRankAward> out = new ArrayList<>();
        for (AppliedGrant g : accounts.ownAppliedGrants(ownPlayer)) {
            long coupons = g.granted().getOrDefault(EntitlementKind.ERA_COORD_COUPON, 0L);
            if (coupons <= 0L) continue;
            Matcher m = RANK_RECEIPT.matcher(g.sourceReceiptId());
            if (!m.matches()) continue;
            try {
                int era = Integer.parseInt(m.group(1));
                int rank = Integer.parseInt(m.group(3));
                out.add(new OwnRankAward(era, rank, coupons, g.sourceReceiptId()));
            } catch (NumberFormatException ignored) {
                // strict token format already checked; defensive only
            }
        }
        out.sort(Comparator.comparingInt(OwnRankAward::eraNumber)
                .thenComparingInt(OwnRankAward::rank)
                .thenComparing(OwnRankAward::sourceReceiptId));
        return List.copyOf(out);
    }

    /** Player-facing own status lines: only own history and own current plan position (no UUIDs). */
    public List<String> ownStatusLines(UUID ownPlayer) {
        Objects.requireNonNull(ownPlayer, "ownPlayer");
        List<String> lines = new ArrayList<>();
        lines.add("【时代排名坐标券 · 本人记录】");
        List<OwnRankAward> awards = ownAwards(ownPlayer);
        if (awards.isEmpty()) {
            lines.add("  暂无已入账的时代排名坐标券记录。");
        } else {
            for (OwnRankAward a : awards) {
                lines.add("  已到账：时代 " + a.eraNumber() + " 第 " + a.rank() + " 名，坐标券 ×" + a.coupons());
            }
        }
        boolean anyCurrent = false;
        for (int era = 0; era <= 3; era++) {
            Eligibility el = EraRankRewardPlanner.eligibility(season, era);
            if (el != Eligibility.ELIGIBLE) continue;
            anyCurrent = true;
            EraRewardPlan plan;
            try {
                plan = EraRankRewardPlanner.computeImmutableEraPlan(season, era);
            } catch (RuntimeException ex) {
                lines.add("  当前赛季时代 " + (era + 1) + "：结算重算待核对。");
                continue;
            }
            EraRankEntry mine = null;
            for (EraRankEntry e : plan.winners()) {
                if (e.player().equals(ownPlayer)) { mine = e; break; }
            }
            if (mine == null) {
                lines.add("  当前赛季时代 " + (era + 1) + "：未进入奖励名次（须至少一章有效贡献≥10）。");
            } else {
                boolean credited = accounts.hasAppliedGrant(mine.sourceReceiptId(), ownPlayer,
                        Map.of(EntitlementKind.ERA_COORD_COUPON, mine.coordCoupons()));
                lines.add("  当前赛季时代 " + (era + 1) + "：第 " + mine.rank() + " 名，应得坐标券 ×"
                        + mine.coordCoupons() + "（" + (credited ? "已入账" : "待补发核对") + "）。");
            }
        }
        if (!anyCurrent) lines.add("  当前尚无已结算且确认的时代排名奖励。");
        return List.copyOf(lines);
    }

    /** Console safe aggregate: counts only, zero UUIDs/player names. */
    public List<String> consoleSummaryLines() {
        int ownGrants = 0;
        for (int era = 0; era <= 3; era++) {
            if (EraRankRewardPlanner.eligibility(season, era) != Eligibility.ELIGIBLE) continue;
            try {
                ownGrants += EraRankRewardPlanner.computeImmutableEraPlan(season, era).winners().size();
            } catch (RuntimeException ignored) {
            }
        }
        return List.of("[P3-EraRank] eraRankRewards=ACTIVE eligibleWinnerCount=" + ownGrants
                + " lastReconcileErrors=" + (lastHadErrors ? "YES_OR_NOT_RUN" : "NONE"));
    }
}
