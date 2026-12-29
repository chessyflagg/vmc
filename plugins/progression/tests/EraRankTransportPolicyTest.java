import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.EraRankRewardPlanner;
import io.wasteland.progression.season.EraRankRewardPlanner.Eligibility;
import io.wasteland.progression.season.EraRankRewardRuntime;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.travel.PublicRouteDirectory;
import io.wasteland.progression.travel.TravelCouponPolicy;
import io.wasteland.progression.travel.TravelCouponPolicy.BlockClass;
import io.wasteland.progression.travel.TravelCouponPolicy.ClaimDecision;
import io.wasteland.progression.travel.TravelCouponPolicy.Denial;
import io.wasteland.progression.travel.TravelCouponPolicy.RegionDecision;
import io.wasteland.progression.travel.TravelCouponPolicy.Target;
import io.wasteland.progression.travel.TravelCouponPolicy.WorldProbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * P3-120 single generic policy test:
 * 1) Era rank final rules (threshold >=10, 3/1/1, no fill, deterministic ties, Era IV without 5th era,
 *    trusted ledger-only runtime grant + cold idempotency + own-only history).
 * 2) Pure travel coupon safety policy (coordinates, loaded/generated chunks, border, height, claim,
 *    region, safe landing, hazards) and fail-closed default public route directory.
 */
public final class EraRankTransportPolicyTest {
    private static int assertions = 0;
    private static final List<UUID> PLAYERS = java.util.stream.Stream.of(io.wasteland.progression.season.QaSeasonFixtureBuilder.SYNTH_ALICE, io.wasteland.progression.season.QaSeasonFixtureBuilder.SYNTH_BOB, io.wasteland.progression.season.QaSeasonFixtureBuilder.SYNTH_CAROL, io.wasteland.progression.season.QaSeasonFixtureBuilder.QA_P3_WARP1).sorted(java.util.Comparator.comparing(UUID::toString)).toList();
    private static final UUID P1=PLAYERS.get(0),P2=PLAYERS.get(1),P3=PLAYERS.get(2),P4=PLAYERS.get(3);

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static FrozenChapterRules chapter(String seasonId, int ch, int weight) {
        int era = (ch - 1) / 4;
        return FrozenChapterRules.freeze(seasonId, 1, ch, era, ch == 1 ? List.of() : List.of(ch - 1),
                List.of(new GoalSpec("g_" + ch, 1, true, "visit", weight==20 ? 20 : 10, 100)), Map.of("IRON_INGOT", 8));
    }

    private static void complete(SeasonLedger sl, int ch, Map<UUID, Integer> contribs, String tag) {
        int i = 0;
        for (var e : contribs.entrySet()) {
            sl.creditObservation(ch, "g_" + ch, e.getKey(), tag + "-c" + ch + "-" + (++i), e.getValue());
        }
        check(sl.isChapterCompleted(ch), "chapter " + ch + " completed");
    }

    private static void confirmEra(SeasonLedger sl, int era) {
        check(sl.requestEraAdvance(P1), "request era " + era);
        check(sl.beginApplyEraAdvance(), "begin apply era " + era);
        check(sl.confirmEraAdvance(era, true), "confirm era " + era);
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Files.createDirectories(root);
        testRankRulesAndRuntime(root.resolve("rank"));
        testTravelPolicy();

        System.out.println("P3_120_ERA_RANK_TRANSPORT_POLICY_TESTS_OK assertions=" + assertions);
    }

    private static void testRankRulesAndRuntime(Path dir) throws Exception {
        Files.createDirectories(dir);

        // ---- A) Tie-break by exact total, then effective-contribution chapter count, then canonical UUID.
        Path acctA = dir.resolve("acct-a.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(dir.resolve("season-a.ledger"), "s-rank-a", chapter("s-rank-a", 1, 100));
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(acctA)) {
            complete(sl, 1, Map.of(P1, 10), "a");
            sl.openChapter(chapter("s-rank-a", 2, 100));
            complete(sl, 2, Map.of(P2, 10), "a");
            sl.openChapter(chapter("s-rank-a", 3, 100));
            complete(sl, 3, Map.of(P3, 10), "a");
            sl.openChapter(chapter("s-rank-a", 4, 100));
            complete(sl, 4, Map.of(P4, 10), "a");

            check(EraRankRewardPlanner.eligibility(sl, 0) == Eligibility.ERA_NOT_CONFIRMED, "era 0 needs safe-dawn confirm");
            expectThrows(() -> EraRankRewardPlanner.computeImmutableEraPlan(sl, 0), "unconfirmed era refuses plan");
            expectThrows(() -> EraRankRewardPlanner.computeImmutableEraPlan(sl, 4), "no 5th era");

            confirmEra(sl, 0);
            var plan = EraRankRewardPlanner.computeImmutableEraPlan(sl, 0);
            check(plan.winners().size() == 3 && plan.totalCouponsPlanned() == 5L, "top3 3/1/1 total 5");
            check(plan.winners().get(0).player().equals(P1) && plan.winners().get(0).coordCoupons() == 3L, "P1 rank1 via UUID tie");
            check(plan.winners().get(1).player().equals(P2) && plan.winners().get(1).coordCoupons() == 1L, "P2 rank2");
            check(plan.winners().get(2).player().equals(P3) && plan.winners().get(2).coordCoupons() == 1L, "P3 rank3");
            check(plan.winners().stream().noneMatch(w -> w.player().equals(P4)), "rank4 not awarded, no fill");

            EraRankRewardRuntime rt = new EraRankRewardRuntime(sl, acct);
            var r1 = rt.reconcile();
            check(r1.errors().isEmpty() && r1.applied().size() == 3, "runtime applied 3 verified winners");
            var r2 = rt.reconcile();
            check(r2.errors().isEmpty() && r2.applied().isEmpty() && r2.alreadyApplied().size() == 3, "runtime idempotent");
            check(rt.ownAwards(P1).size() == 1 && rt.ownAwards(P1).get(0).coupons() == 3L, "own award history P1");
            check(rt.ownAwards(P4).isEmpty(), "non-winner has no own award");
        }
        // Cold reopen: persisted account ledger grants dedupe again and remain owner-scoped.
        try (AccountEntitlementLedger reopened = AccountEntitlementLedger.openExisting(acctA)) {
            check(reopened.balance(P1, EntitlementKind.ERA_COORD_COUPON) == 3L, "P1 persisted 3");
            check(reopened.ownAppliedGrants(P2).size() == 1 && reopened.ownAppliedGrants(P1).size() == 1, "own histories separated");
            check(reopened.ownAppliedGrants(P4).isEmpty(), "P4 still empty");
        }

        // ---- B) Threshold >=10 in at least one chapter + fewer than 3 eligible => no fill.
        // weight=100, target=20: contributor 19 => 95; contributor 1 => 5 (not qualified).
        try (SeasonLedger sl = SeasonLedger.createNew(dir.resolve("season-b.ledger"), "s-rank-b", chapter("s-rank-b", 1, 20))) {
            complete(sl, 1, Map.of(P1, 19, P4, 1), "b");
            sl.openChapter(chapter("s-rank-b", 2, 20));
            complete(sl, 2, Map.of(P2, 19, P4, 1), "b");
            sl.openChapter(chapter("s-rank-b", 3, 20));
            complete(sl, 3, Map.of(P1, 19, P4, 1), "b");
            sl.openChapter(chapter("s-rank-b", 4, 20));
            complete(sl, 4, Map.of(P2, 19, P4, 1), "b");
            confirmEra(sl, 0);
            var plan = EraRankRewardPlanner.computeImmutableEraPlan(sl, 0);
            check(plan.winners().size() == 2 && plan.totalCouponsPlanned() == 4L, "only 2 qualified -> [3,1], no fill");
            check(plan.winners().get(0).player().equals(P1) && plan.winners().get(1).player().equals(P2), "UUID order tie");
            check(plan.winners().stream().noneMatch(w -> w.player().equals(P4)), "all chapters <10 excluded despite 4 active chapters");
        }

        // ---- C) Era IV completes with C16; no fifth era / no extra transition needed.
        try (SeasonLedger sl = SeasonLedger.createNew(dir.resolve("season-c.ledger"), "s-rank-c", chapter("s-rank-c", 1, 100))) {
            complete(sl, 1, Map.of(P1, 10), "c");
            sl.openChapter(chapter("s-rank-c", 2, 100)); complete(sl, 2, Map.of(P1, 10), "c");
            sl.openChapter(chapter("s-rank-c", 3, 100)); complete(sl, 3, Map.of(P1, 10), "c");
            sl.openChapter(chapter("s-rank-c", 4, 100)); complete(sl, 4, Map.of(P1, 10), "c");
            confirmEra(sl, 0);
            for (int ch = 5; ch <= 8; ch++) { sl.openChapter(chapter("s-rank-c", ch, 100)); complete(sl, ch, Map.of(P1, 10), "c"); }
            confirmEra(sl, 1);
            for (int ch = 9; ch <= 12; ch++) { sl.openChapter(chapter("s-rank-c", ch, 100)); complete(sl, ch, Map.of(P1, 10), "c"); }
            confirmEra(sl, 2);
            for (int ch = 13; ch <= 16; ch++) { sl.openChapter(chapter("s-rank-c", ch, 100)); complete(sl, ch, Map.of(P1, 10), "c"); }
            check(sl.currentEra() == 3, "era IV still currentEra=3 before any fifth-era transition");
            check(EraRankRewardPlanner.eligibility(sl, 3) == Eligibility.ELIGIBLE, "Era IV eligible on C16 completion");
            var era4 = EraRankRewardPlanner.computeImmutableEraPlan(sl, 3);
            check(era4.winners().size() == 1 && era4.winners().get(0).coordCoupons() == 3L, "Era IV solo gets 3 without 5th era");
        }
    }

    private static void testTravelPolicy() {
        check(TravelCouponPolicy.WARMUP_TICKS == 200, "10s warmup = 200 ticks");
        check(Integer.valueOf(12).equals(TravelCouponPolicy.parseCoordinate(" +12 ")), "integer parse");
        check(Integer.valueOf(-30_000_000).equals(TravelCouponPolicy.parseCoordinate("-30000000")), "min coord parse");
        check(TravelCouponPolicy.parseCoordinate("12.5") == null, "decimal rejected");
        check(TravelCouponPolicy.parseCoordinate("30000001") == null, "overflow coord rejected");
        check(TravelCouponPolicy.parseCoordinate("1e3") == null, "scientific rejected");
        check(TravelCouponPolicy.parseTarget("1", "x", "2") == null, "bad target rejected");

        FakeWorld w = new FakeWorld();
        Target ok = new Target(10, 64, 10);
        w.put(10, 63, 10, BlockClass.SAFE_SUPPORT);
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.OK, "safe target OK");

        w.put(10, 63, 10, BlockClass.HAZARD_LAVA);
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.NO_SAFE_SUPPORT, "lava below unsafe");
        w.put(10, 63, 10, BlockClass.SAFE_SUPPORT);

        w.put(10, 64, 10, BlockClass.HAZARD_WATER);
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.HAZARD_BLOCK, "water at feet rejected");
        w.put(10, 64, 10, BlockClass.SOLID_BLOCKED);
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.FEET_NOT_AIR, "feet blocked");
        w.put(10, 64, 10, BlockClass.AIR_LIKE);

        w.put(10, 65, 10, BlockClass.HAZARD_LAVA);
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.HAZARD_BLOCK, "lava at head rejected");
        w.put(10, 65, 10, BlockClass.SAFE_SUPPORT);
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.HEAD_NOT_AIR, "head blocked");
        w.put(10, 65, 10, BlockClass.AIR_LIKE);

        w.put(11, 64, 10, BlockClass.HAZARD_WATER);
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.HAZARD_BLOCK, "adjacent water rejected");
        w.put(11, 64, 10, BlockClass.AIR_LIKE);

        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.PRIVATE_DENIED, RegionDecision.ALLOWED).denial() == Denial.PRIVATE_CLAIM, "private claim denied");
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.API_UNAVAILABLE, RegionDecision.ALLOWED).denial() == Denial.LAND_API_UNAVAILABLE, "claim API unavailable fails closed");
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.LOCKED).denial() == Denial.LOCKED_PUBLIC_REGION, "unopened public region denied");
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.PROTECTED).denial() == Denial.PROTECTED_AREA, "protected core denied");
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.UNAVAILABLE).denial() == Denial.REGION_SERVICE_UNAVAILABLE, "region API unavailable fails closed");

        w.loaded = false;
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.CHUNK_NOT_LOADED, "unloaded chunk rejected");
        w.loaded = true;
        w.generated = false;
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.CHUNK_NOT_GENERATED, "ungenerated chunk rejected");
        w.generated = true;
        w.insideBorder = false;
        check(TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.WORLD_BORDER, "outside border rejected");
        w.insideBorder = true;
        check(TravelCouponPolicy.validate(new Target(10, 320, 10), w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.OUT_OF_HEIGHT, "out of height rejected");
        check(TravelCouponPolicy.validate(new Target(10, -64, 10), w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.OUT_OF_HEIGHT, "below min height rejected");
        check(TravelCouponPolicy.validate(null, w, ClaimDecision.ALLOWED, RegionDecision.ALLOWED).denial() == Denial.BAD_COORDINATES, "null target rejected");

        check(PublicRouteDirectory.NONE.resolveForTravel(P1, "npc_survivor_liaison").isEmpty(),
                "default public route directory is fail-closed (no visited/provider evidence)");
    }

    private static final class FakeWorld implements WorldProbe {
        final Map<String, BlockClass> blocks = new HashMap<>();
        boolean loaded = true;
        boolean generated = true;
        boolean insideBorder = true;

        void put(int x, int y, int z, BlockClass c) { blocks.put(x + "," + y + "," + z, c); }

        @Override public int minHeight() { return -64; }
        @Override public int maxHeight() { return 320; }
        @Override public boolean chunkLoaded(int chunkX, int chunkZ) { return loaded; }
        @Override public boolean chunkGenerated(int chunkX, int chunkZ) { return generated; }
        @Override public boolean insideWorldBorder(int x, int y, int z) { return insideBorder; }
        @Override public BlockClass blockAt(int x, int y, int z) {
            return blocks.getOrDefault(x + "," + y + "," + z, BlockClass.AIR_LIKE);
        }
    }

    @FunctionalInterface interface ThrowingRunnable { void run() throws Exception; }

    private static void expectThrows(ThrowingRunnable r, String msg) {
        boolean threw = false;
        try { r.run(); } catch (Exception ex) { threw = true; }
        check(threw, "expected exception: " + msg);
    }
}
