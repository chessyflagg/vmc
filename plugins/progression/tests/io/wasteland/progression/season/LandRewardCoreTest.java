package io.wasteland.progression.season;

import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.LandRewardAllocator.*;
import io.wasteland.progression.season.NativeLandEntitlementPort.*;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Synthetic pure-core/adapter-contract tests only. No Bukkit, LandClaim JAR, DAO, SQL or network. */
public final class LandRewardCoreTest {
    private static int checks;
    private static final UUID A = uuid(1), B = uuid(2), C = uuid(3), D = uuid(4);
    private static UUID uuid(int i) { return new UUID(0L, i); }
    private static RationalScore score(long n, long d) {
        return new RationalScore(BigInteger.valueOf(n), BigInteger.valueOf(d));
    }
    private static Candidate c(UUID u, long n, long d, int total, long pending) {
        return new Candidate(u, score(n, d), 0, total, pending);
    }
    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
    private static void reject(Runnable work, String message) {
        boolean rejected = false;
        try { work.run(); } catch (RuntimeException ex) { rejected = true; }
        check(rejected, message);
    }
    private static Map<UUID,Integer> solo(UUID u) { return Map.of(u, 100000); }
    private static Map<UUID,Integer> chapter5() {
        return Map.of(A, 9999, B, 10000, C, 35000, D, 45001);
    }
    private static Map<UUID,Integer> unknownChapter5() {
        return Map.of(A, 40000, B, 30000, C, 20000, D, 10000);
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("explicit in-workspace fixture directory required");
        Path root = Path.of(args[0]);
        Files.createDirectories(root);
        arithmetic();
        thresholdsAndForgery(root.resolve("thresholds"));
        lifecycleAndColdRestart(root.resolve("lifecycle"));
        capEdges(root.resolve("caps"));
        externalRights(root.resolve("external"));
        unknownOffline(root.resolve("unknown"));
        failuresAndRollback(root.resolve("failures"));
        diskFaults(root.resolve("disk"));
        corruption(root.resolve("corruption"));
        System.out.println("LAND_REWARD_CORE_OK checks=" + checks);
    }

    private static void arithmetic() {
        for (long[] f : new long[][]{{0,1},{9999,1000},{10,1},{35,1},{100,1}}) {
            check(LandRewardAllocator.eligible(score(f[0], f[1])) == (f[0] >= 10 * f[1]), "exact threshold");
        }
        for (int count : new int[]{1,2,4,5,10}) {
            List<Candidate> input = new ArrayList<>();
            for (int i = count; i > 0; i--) input.add(c(uuid(i),100,count,9,0));
            for (int era = 0; era < 4; era++) {
                Preview p = LandRewardAllocator.compute(era, input);
                int expected = LandRewardAllocator.buckets(era).stream().limit(count).mapToInt(Integer::intValue).sum();
                check(p.total() == expected, "tie group default retains empty buckets: " + count + "/" + era);
                if (era > 0) check(p.units().get(A).equals(LandRewardAllocator.buckets(era).get(0)), "stable UUID tie");
                Collections.reverse(input);
                check(p.equals(LandRewardAllocator.compute(era, input)), "order independent");
                Preview draft = LandRewardAllocator.compute(era, input, EmptyBucketMode.DRAFT_ROUND_ROBIN);
                check(draft.total() == LandRewardAllocator.buckets(era).stream().mapToInt(Integer::intValue).sum(), "explicit draft only");
            }
        }
        check(LandRewardAllocator.compute(1, List.of(c(A,100,1,9,0))).total() == 2, "solo NOT whole pool");
        check(LandRewardAllocator.compute(3, List.of(c(A,100,1,24,0))).units().get(A) == 1, "24 remaining one");
        check(LandRewardAllocator.compute(3, List.of(c(A,100,1,25,0))).total() == 0, "25 no fallback");
        check(LandRewardAllocator.compute(3, List.of(c(A,100,1,30,0))).total() == 0, "above cap preserve rights");
        check(LandRewardAllocator.compute(3, List.of(c(A,100,1,22,2))).total() == 1, "historical bonus plus pending");
        check(c(A,100,1,9,Long.MAX_VALUE).headroom() == 0, "pending overflow bounded");
        var skip = LandRewardAllocator.compute(3, List.of(c(A,40,1,25,0),c(B,30,1,9,0),c(C,20,1,9,0),c(D,10,1,9,0)));
        check(skip.units().equals(Map.of(B,3,C,2,D,1)), "full rank skipped to next qualified");
        var overflow = LandRewardAllocator.compute(3, List.of(c(A,40,1,24,0),c(B,30,1,9,0),c(C,20,1,9,0),c(D,10,1,9,0)));
        check(overflow.units().equals(Map.of(A,1,B,4,C,1)), "capacity overflow goes to next rank without draft cycling");
        var ties = LandRewardAllocator.compute(1, List.of(c(A,50,1,9,0),new Candidate(B,score(50,1),2,9,0)));
        check(ties.units().get(B) == 2, "evidenced prior active chapters tie break");
        // Unknown-baseline chapter is handled as a frozen pending request before allocation (see unknownOffline).
        reject(() -> LandRewardAllocator.compute(1,List.of(c(A,100,1,9,0),c(B,100,1,9,0))), "invalid total");
        reject(() -> LandRewardAllocator.compute(1,List.of(c(A,50,1,9,0),c(A,50,1,9,0))), "duplicate identity");
        reject(() -> c(A,-1,1,9,0), "negative score");
        reject(() -> c(A,10,1,-1,0), "negative native total");
        reject(() -> LandRewardAllocator.compute(4,List.of()), "no fifth era");
    }

    private static FrozenChapterRules rules(String season, int chapter, boolean enabled) {
        var r = FrozenChapterRules.freeze(season,1,chapter,(chapter-1)/4,
                chapter == 1 ? List.of() : List.of(chapter-1),
                List.of(new GoalSpec("work",1,true,"visit",100000,100)),Map.of("COAL",10));
        return enabled ? r.withContentBindingUtf8("land-v1", "land-test/v1",
                "{\"rewardDefinition\":{\"landSharedPolicy\":\"p3-land-shared-v1\"}}") : r;
    }
    private static void finish(SeasonLedger s, int ch, Map<UUID,Integer> counts) {
        List<EventCredit> events = new ArrayList<>();
        counts.forEach((u,n) -> events.add(new EventCredit(ch,"work",u,"e"+ch+":"+u,n)));
        s.creditBatch(events);
        check(s.isChapterCompleted(ch), "real settled chapter " + ch);
    }
    private static void openNext(SeasonLedger s, int ch, boolean enabled) {
        if ((ch-1)/4 > s.currentEra()) {
            int before = s.currentEra();
            check(s.requestEraAdvance(A) && s.beginApplyEraAdvance() && s.confirmEraAdvance(before,true), "era transition");
        }
        s.openChapter(rules(s.activeSeasonId(),ch,enabled));
    }
    private static SeasonLedger buildSeason(Path file, String name, int last,
                                            java.util.function.IntFunction<Map<UUID,Integer>> contributors,
                                            boolean enabled) throws Exception {
        SeasonLedger s = SeasonLedger.createNew(file, name, rules(name, 1, enabled));
        for (int ch = 1; ch <= last; ch++) {
            if (ch > 1) openNext(s, ch, enabled);
            finish(s, ch, contributors.apply(ch));
        }
        return s;
    }
    private static AccountEntitlementLedger.LandPlanView planOf(LandRewardCoordinator core, int chapter) {
        var outcome = core.reserveChapter(chapter);
        check(outcome.planned() && outcome.plan() != null && outcome.missingBaseline().isEmpty(),
                "chapter planned atomically: " + chapter);
        return outcome.plan();
    }
    private static void reserveThrough(LandRewardCoordinator core, int last) {
        for (int ch = 1; ch <= last; ch++) planOf(core, ch);
    }

    private static final class FakeAccount {
        int configBase = 9, externalMax = 0, bonus = 0, ownNode = 0;
        boolean admin, online = true, untrusted, applyFault, applyThrows, applyRace;
    }
    private static final class FakePort implements NativeLandEntitlementPort {
        final Map<UUID, FakeAccount> accounts = new HashMap<>();
        boolean enabled = true;
        @Override public boolean planningAvailable() { return enabled; }
        int applies, restores, clears;
        FakeAccount acct(UUID u) { return accounts.computeIfAbsent(u, k -> new FakeAccount()); }
        void seed(UUID u, int config, int external, int bonus) {
            FakeAccount a = acct(u); a.configBase = config; a.externalMax = external; a.bonus = bonus;
        }
        int nativeTotal(UUID u) {
            FakeAccount a = acct(u);
            if (a.admin) return Integer.MAX_VALUE;
            return Math.max(Math.max(a.configBase, a.externalMax), a.ownNode) + a.bonus;
        }
        @Override public Observe observe(UUID u) {
            if (!enabled) return Observe.no(Status.GATE_OFF);
            FakeAccount a = acct(u);
            if (!a.online) return Observe.no(Status.NOT_ONLINE);
            if (a.admin) return Observe.no(Status.ADMIN);
            int previous = a.ownNode;
            a.ownNode = 0;
            if (a.untrusted) return new Observe(Status.UNTRUSTED, previous, null);
            int permissionBase = Math.max(a.configBase, a.externalMax);
            return new Observe(Status.OK, previous,
                    new Snapshot(u, a.configBase, permissionBase, a.bonus, permissionBase + a.bonus));
        }
        @Override public int apply(UUID u, int node, Snapshot baseline) {
            applies++;
            FakeAccount a = acct(u);
            if (!enabled || !a.online || a.admin || a.ownNode != 0) return -1;
            if (a.applyThrows) throw new IllegalStateException("native apply exception");
            if (a.applyFault) return -1; // adapter clears untrusted new node
            if (a.applyRace) a.bonus++; // concurrent external/admin change before verification
            a.ownNode = node;
            int expected = Math.max(baseline.permissionBase(), node) + baseline.bonus();
            int actual = Math.max(Math.max(a.configBase, a.externalMax), a.ownNode) + a.bonus;
            if (actual != expected) { a.ownNode = 0; return -1; }
            return actual;
        }
        @Override public void restore(UUID u, int previousNode) {
            restores++;
            FakeAccount a = acct(u);
            if (!a.online || a.admin) { a.ownNode = 0; return; }
            a.ownNode = Math.max(0, previousNode);
        }
        @Override public void clear(UUID u) { clears++; acct(u).ownNode = 0; }
    }

    private static void thresholdsAndForgery(Path dir) throws Exception {
        Files.createDirectories(dir);
        FakePort port = new FakePort();
        for (UUID u : List.of(A,B,C,D)) port.seed(u, 9, 0, 0);
        try (var s = buildSeason(dir.resolve("s"), "threshold", 4, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("a"))) {
            openNext(s, 5, true);
            finish(s, 5, chapter5());
            var core = new LandRewardCoordinator(s, a, port);
            // Settlement-bound baseline observation at contribution/login time (no earned yet).
            for (UUID u : List.of(A,B,C,D)) check(core.refreshOnline(u).status().equals("NO_EARNED"), "baseline only");
            reject(() -> core.reserveChapter(2), "continuous chapter order blocks skipped plan");
            reserveThrough(core, 4);
            var plan = planOf(core, 5);
            check(plan.units().equals(Map.of(D,2,C,1,B,1)), "only exact >=10 settled participants");
            check(core.refreshOnline(A).status().equals("NO_EARNED"), "ineligible/arbitrary player receives nothing");
            check(core.refreshOnline(uuid(99)).status().equals("NO_EARNED"), "online unseen UUID has no earned grant");
            check(port.applies == 0 && a.landEarnedUnits(uuid(99)) == 0, "no arbitrary native or ledger grant");
            reject(() -> plan.units().put(A, 100), "immutable plan view");
            reject(() -> core.reserveChapter(5), "duplicate chapter settlement rejected");
            openNext(s, 6, true);
            reject(() -> core.reserveChapter(6), "incomplete settlement rejected");
            check(a.landReceiptStatus("threshold", 5, A).equals("NONE"), "non-recipient status");
            check(a.landReceiptStatus("threshold", 5, D).equals("AWARDED"), "recipient receipt durable");
        }
        // Old/new freeze without explicit policy or with a second chapter land route is rejected.
        try (var s = buildSeason(dir.resolve("old-s"), "old", 5, ch -> solo(A), false);
             var a = AccountEntitlementLedger.createNew(dir.resolve("old-a"))) {
            var disabled = new LandRewardCoordinator(s, a, NativeLandEntitlementPort.UNAVAILABLE);
            check(disabled.refreshOnline(A).status().equals("GATE_OFF"), "gate-off port keeps zero native effect");
            reject(() -> disabled.reserveChapter(1), "gate default false blocks planning too");
            check(a.landBaseline(A).isEmpty() && a.landPlan("old", 1).isEmpty(), "no ledger or native effect while disabled");
            reject(() -> new LandRewardCoordinator(s, a, port).reserveChapter(1), "old freeze never auto-issues");
        }
        try (var s = buildSeason(dir.resolve("route-s"), "route", 4, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("route-a"))) {
            s.requestEraAdvance(A); s.beginApplyEraAdvance(); s.confirmEraAdvance(0, true);
            var doubleRoute = rules("route", 5, true).withContentBindingUtf8("land-v1", "land-test/v1",
                    "{\"rewardDefinition\":{\"landSharedPolicy\":\"p3-land-shared-v1\",\"tier35Choices\":["
                            + "{\"choiceId\":\"old_land\",\"tierMinScore\":35,\"rewards\":{\"EXTRA_LAND_CHUNK\":1}}]}}");
            s.openChapter(doubleRoute); finish(s, 5, solo(A));
            var core = new LandRewardCoordinator(s, a, port);
            reserveThrough(core, 4);
            reject(() -> core.reserveChapter(5), "new policy refuses second chapter land route");
        }
        // Legacy numeric balance without native mapping evidence still blocks issuance of new land units.
        try (var s = buildSeason(dir.resolve("mapped-s"), "oldrights", 5, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("mapped-a"))) {
            var core = new LandRewardCoordinator(s, a, port);
            core.refreshOnline(A);
            a.grantFromVerifiedReceipt("legacy-land", A, Map.of(EntitlementKind.EXTRA_LAND_CHUNK, 2L));
            reserveThrough(core, 4);
            reject(() -> core.reserveChapter(5), "unknown old land mapping not reissued");
        }
    }

    private static void lifecycleAndColdRestart(Path dir) throws Exception {
        Files.createDirectories(dir);
        FakePort port = new FakePort(); port.seed(A, 9, 0, 0);
        Path sp = dir.resolve("s"), ap = dir.resolve("a");
        try (var s = buildSeason(sp, "life", 5, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(ap)) {
            var core = new LandRewardCoordinator(s, a, port);
            check(core.refreshOnline(A).status().equals("NO_EARNED"), "baseline at nine");
            reserveThrough(core, 5);
            check(a.landEarnedUnits(A) == 2 && a.landReceiptStatus("life",5,A).equals("AWARDED"), "chapter five books two");
            var first = core.refreshOnline(A);
            check(first.status().equals("PROJECTED") && first.node() == 11 && first.effectiveTotal() == 11, "9 -> +2 = 11");
            check(port.acct(A).ownNode == 11 && port.nativeTotal(A) == 11, "single positive own node");
            check(core.refreshOnline(A).effectiveTotal() == 11 && a.landEarnedUnits(A) == 2, "duplicate refresh no accumulation");
            openNext(s, 6, true); finish(s, 6, solo(A));
            var plan6 = planOf(core, 6);
            check(plan6.units().get(A) == 2 && a.landEarnedUnits(A) == 4, "second chapter accumulates once");
            var second = core.refreshOnline(A);
            check(second.projected() && second.node() == 13 && port.nativeTotal(A) == 13, "9 -> +4 = 13, not prior node added twice");
            // Config change: base 9 -> 12 still projects the same earned 4 (total 16) without losing rights.
            port.acct(A).configBase = 12;
            var cfg = core.refreshOnline(A);
            check(cfg.projected() && cfg.effectiveTotal() == 16 && cfg.node() == 16 && a.landEarnedUnits(A) == 4,
                    "config base change recomputes from unprojected base");
            port.acct(A).configBase = 9;
            check(core.refreshOnline(A).effectiveTotal() == 13, "config restored -> 13");
        }
        // Cold restart: attachments are gone; ledger earned and verified snapshot survive; rebuild online.
        port.acct(A).ownNode = 0;
        try (var s = SeasonLedger.openExisting(sp, "life");
             var a = AccountEntitlementLedger.openExisting(ap)) {
            var core = new LandRewardCoordinator(s, a, port);
            check(a.landEarnedUnits(A) == 4 && a.landPlan("life", 5).orElseThrow().units().get(A) == 2, "cold ledger facts");
            check(a.landBaseline(A).orElseThrow().total() == 9, "last trusted baseline persisted");
            var rebuilt = core.refreshOnline(A);
            check(rebuilt.projected() && rebuilt.node() == 13 && port.nativeTotal(A) == 13, "cold restart online re-projection");
            reject(() -> core.reserveChapter(6), "duplicate reservation still rejected after cold restart");
        }
    }

    private static void capEdges(Path dir) throws Exception {
        Files.createDirectories(dir);
        // Baseline 24 can receive only one despite a two-unit era-II solo bucket.
        FakePort p24 = new FakePort(); p24.seed(A, 9, 24, 0);
        try (var s = buildSeason(dir.resolve("s24"), "cap24", 5, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("a24"))) {
            var core = new LandRewardCoordinator(s, a, p24);
            check(core.refreshOnline(A).status().equals("NO_EARNED"), "24 existing preserved, no projection yet");
            reserveThrough(core, 4);
            var plan = planOf(core, 5);
            check(plan.units().get(A) == 1 && plan.unallocated() == 3, "24 only one, no substitute invented");
            check(a.landEarnedUnits(A) == 1, "only one durable unit");
            var out = core.refreshOnline(A);
            check(out.projected() && out.effectiveTotal() == 25 && p24.nativeTotal(A) == 25, "24 + 1 = 25");
        }
        // At 25 / above 25 / admin: existing rights kept, no new positive or negative node.
        for (int baseline : new int[]{25, 30}) {
            FakePort p = new FakePort(); p.seed(A, 9, baseline, 0);
            try (var s = buildSeason(dir.resolve("s"+baseline), "cap"+baseline, 5, ch -> solo(A), true);
                 var a = AccountEntitlementLedger.createNew(dir.resolve("a"+baseline))) {
                var core = new LandRewardCoordinator(s, a, p);
                core.refreshOnline(A);
                reserveThrough(core, 4);
                var plan = planOf(core, 5);
                check(plan.units().isEmpty(), "at/over 25 no new units");
                var out = core.refreshOnline(A);
                check(out.status().equals("CAPPED_EXISTING") && p.acct(A).ownNode == 0 && p.nativeTotal(A) == baseline,
                        "existing >25 preserved, no negative/false node");
                check(a.landEarnedUnits(A) == 0, "no ledger inflation at cap");
            }
        }
        FakePort admin = new FakePort(); admin.seed(A, 9, 0, 0); admin.acct(A).admin = true;
        try (var s = buildSeason(dir.resolve("sadm"), "admin", 5, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("aadm"))) {
            var core = new LandRewardCoordinator(s, a, admin);
            check(core.refreshOnline(A).status().equals("ADMIN"), "admin not trusted into ledger");
            check(a.landBaseline(A).isEmpty(), "admin baseline not recorded");
            reserveThrough(core, 4);
            var pending = core.reserveChapter(5);
            check(!pending.planned() && pending.status() == AccountEntitlementLedger.LandReserveOutcome.Status.PENDING_BASELINE
                    && pending.missingBaseline().equals(List.of(A)), "admin unknown stays in pending chapter, not excluded");
            check(a.landPlan("admin", 5).isEmpty() && a.landMissingBaselines("admin", 5).orElseThrow().equals(List.of(A)),
                    "no plan before trusted non-admin baseline");
            check(a.landReceiptStatus("admin", 5, A).equals("PENDING_VERIFICATION"), "pending shown");
            check(core.refreshOnline(A).status().equals("ADMIN") && admin.applies == 0, "admin never gets new node");
            check(admin.acct(A).ownNode == 0 && a.landEarnedUnits(A) == 0 && a.landPlan("admin", 5).isEmpty(),
                    "admin remains pending, no grant or negative node");
        }
    }

    private static void externalRights(Path dir) throws Exception {
        Files.createDirectories(dir);
        // Contract example: external node 14 + native bonus 2 + earned 3 = 19.
        FakePort port = new FakePort(); port.seed(A, 9, 14, 2);
        try (var s = buildSeason(dir.resolve("s"), "external", 9,
                ch -> ch == 9 ? solo(A) : solo(B), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("a"))) {
            var core = new LandRewardCoordinator(s, a, port);
            check(core.refreshOnline(A).status().equals("NO_EARNED"), "external baseline 14+2");
            check(core.refreshOnline(B).status().equals("NO_EARNED"), "other contributor baseline 9");
            reserveThrough(core, 9);
            check(a.landPlan("external", 9).orElseThrow().units().get(A) == 3, "era III solo books three");
            check(a.landEarnedUnits(A) == 3, "only chapter nine earned by A");
            var out = core.refreshOnline(A);
            check(out.projected() && out.node() == 17 && out.effectiveTotal() == 19 && port.nativeTotal(A) == 19,
                    "14 external + 2 bonus + 3 earned = 19, node=17 not 19");
            // External permission grows to 20: cap clamps to 25, earned ledger untouched.
            port.acct(A).externalMax = 20;
            var raised = core.refreshOnline(A);
            check(raised.projected() && raised.effectiveTotal() == 25 && port.nativeTotal(A) == 25 && a.landEarnedUnits(A) == 3,
                    "external addition clamps at 25");
            check(port.acct(A).ownNode == 23, "node = 25 - bonus 2");
            // External node withdrawn (including a previously false node now gone): earned 3 restored.
            port.acct(A).externalMax = 0;
            var restored = core.refreshOnline(A);
            check(restored.projected() && restored.node() == 12 && restored.effectiveTotal() == 14 && port.nativeTotal(A) == 14,
                    "withdraw external rights restores earned three over bonus 2");
            // Native bonus 20 alone is 29 > cap: preserve all, add nothing, never remove ledger.
            port.acct(A).bonus = 20;
            var high = core.refreshOnline(A);
            check(high.status().equals("CAPPED_EXISTING") && port.acct(A).ownNode == 0 && port.nativeTotal(A) == 29,
                    "historical bonus over cap preserved, no node");
            check(a.landEarnedUnits(A) == 3, "earned not deleted when capped by native bonus");
            port.acct(A).bonus = 2; port.acct(A).externalMax = 14;
            check(core.refreshOnline(A).effectiveTotal() == 19, "earned restored again after cap clears");
        }
    }

    private static void unknownOffline(Path dir) throws Exception {
        Files.createDirectories(dir);
        FakePort port = new FakePort();
        for (UUID u : List.of(B,C,D)) port.seed(u, 9, 0, 0);
        port.seed(A, 9, 0, 0); port.acct(A).online = false; // never verified yet
        try (var s = buildSeason(dir.resolve("s"), "unknown", 4, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("a"))) {
            openNext(s, 5, true); finish(s, 5, unknownChapter5());
            var core = new LandRewardCoordinator(s, a, port);
            for (UUID u : List.of(B,C,D)) check(core.refreshOnline(u).status().equals("NO_EARNED"), "known baseline");
            reserveThrough(core, 4);
            // Chapter 5 has one never-verified contributor A: whole chapter is frozen pending, no candidate dropped.
            var pending = core.reserveChapter(5);
            check(!pending.planned() && pending.plan() == null
                    && pending.status() == AccountEntitlementLedger.LandReserveOutcome.Status.PENDING_BASELINE
                    && pending.missingBaseline().equals(List.of(A)), "unknown baseline freezes chapter pending; A not dropped");
            check(a.landPlan("unknown", 5).isEmpty() && a.landEarnedUnits(A) == 0 && a.landEarnedUnits(B) == 0,
                    "pending chapter not booked and not estimated");
            check(a.landMissingBaselines("unknown", 5).orElseThrow().equals(List.of(A)), "missing baseline query");
            check(a.landReceiptStatus("unknown",5,A).equals("PENDING_VERIFICATION")
                    && a.landReceiptStatus("unknown",5,B).equals("NONE"), "pending status, no one else awarded prematurely");
            var repeat = core.reserveChapter(5);
            check(!repeat.planned() && repeat.missingBaseline().equals(List.of(A))
                    && a.landMissingBaselines("unknown",5).orElseThrow().equals(List.of(A)), "repeat pending idempotent");
            check(core.refreshOnline(A).status().equals("NOT_ONLINE"), "offline cannot fake baseline or getClaimLimit");
            // Mainline and other entitlements are not blocked by this chapter's land wait.
            openNext(s, 6, true); finish(s, 6, solo(B));
            check(s.isChapterCompleted(6), "mainline chapter six proceeds independently");
            a.grantFromVerifiedReceipt("other-entitlement", B, Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 1L));
            check(a.balance(B, EntitlementKind.TPA_COOLDOWN_COUPON) == 1, "other rewards unaffected");
            reject(() -> core.reserveChapter(6), "later land waits in continuous chapter order");
            check(a.landPlan("unknown", 6).isEmpty(), "no later land plan before pending chapter resolves");
            // A finally logs in at total 24: baseline fills the frozen pending request only (no grant on login).
            port.acct(A).online = true; port.seed(A, 9, 24, 0);
            var observed = core.refreshOnline(A);
            check(observed.status().equals("NO_EARNED") && a.landPlan("unknown", 5).isEmpty()
                    && a.landEarnedUnits(A) == 0, "baseline recording alone never authorizes a grant");
            check(a.landMissingBaselines("unknown", 5).orElseThrow().isEmpty(), "all baselines now present");
            // Settlement retry allocates the whole chapter once with actual baselines: A capped to 1,
            // capped surplus follows the confirmed forward rule to B (2 total), C 1. No login-order recompute.
            var settled = core.reserveChapter(5);
            check(settled.planned() && settled.plan().units().equals(Map.of(A,1,B,2,C,1))
                    && settled.plan().unallocated() == 0, "whole-chapter plan uses actual baselines and 41 forward rule");
            check(a.landEarnedUnits(A) == 1 && a.landEarnedUnits(B) == 2 && a.landEarnedUnits(C) == 1,
                    "earned booked atomically once for all participants");
            check(a.landReceiptStatus("unknown",5,A).equals("AWARDED"), "pending clears to awarded");
            var out = core.refreshOnline(A);
            check(out.projected() && out.effectiveTotal() == 25 && out.node() == 25, "late verified baseline projects earned one");
            var plan6 = planOf(core, 6);
            check(plan6.units().get(B) == 2 && a.landEarnedUnits(B) == 4, "later chapter books against cumulative earned");
            check(core.refreshOnline(A).effectiveTotal() == 25 && a.landEarnedUnits(A) == 1, "repeat no re-award");
            reject(() -> core.reserveChapter(5), "already finalized chapter cannot be re-reserved");
        }
    }

    private static void failuresAndRollback(Path dir) throws Exception {
        Files.createDirectories(dir);
        FakePort port = new FakePort(); port.seed(A, 9, 0, 0);
        try (var s = buildSeason(dir.resolve("s"), "fail", 5, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("a"))) {
            var core = new LandRewardCoordinator(s, a, port);
            core.refreshOnline(A); reserveThrough(core, 5);
            check(core.refreshOnline(A).effectiveTotal() == 11 && port.acct(A).ownNode == 11, "initial projection");
            // Untrusted read: old own node restored, ledger earned retained.
            port.acct(A).untrusted = true;
            var untrusted = core.refreshOnline(A);
            check(untrusted.status().equals("UNTRUSTED") && port.acct(A).ownNode == 11 && a.landEarnedUnits(A) == 2
                    && port.nativeTotal(A) == 11, "untrusted read restores old own node, not zero");
            port.acct(A).untrusted = false;
            // Verification failure (including possible new-node cleanup): restore old own node, no fake success.
            port.acct(A).applyFault = true;
            var failed = core.refreshOnline(A);
            check(failed.status().equals("PROJECTION_FAILED") && !failed.projected() && port.acct(A).ownNode == 11
                    && a.landEarnedUnits(A) == 2 && port.nativeTotal(A) == 11, "failed apply rollback, ledger kept");
            port.acct(A).applyFault = false;
            port.acct(A).applyThrows = true;
            check(core.refreshOnline(A).status().equals("PROJECTION_FAILED") && port.acct(A).ownNode == 11,
                    "exception during apply also rolls back");
            port.acct(A).applyThrows = false;
            // Concurrent external change detected at dual-read verification: rollback old, next refresh recomputes.
            port.acct(A).applyRace = true;
            var race = core.refreshOnline(A);
            check(race.status().equals("PROJECTION_FAILED") && port.acct(A).ownNode == 11 && a.landEarnedUnits(A) == 2,
                    "external race not acknowledged as success; old own node restored");
            port.acct(A).applyRace = false;
            var recovered = core.refreshOnline(A);
            check(recovered.projected() && recovered.effectiveTotal() == 12 && port.nativeTotal(A) == 12,
                    "fresh unprojected baseline includes raced bonus once");
            // Gate off / offline: no native mutation and no snapshot write.
            port.acct(A).online = false;
            check(core.refreshOnline(A).status().equals("NOT_ONLINE"), "offline no online getClaimLimit");
            port.acct(A).online = true; port.enabled = false;
            check(core.refreshOnline(A).status().equals("GATE_OFF") && port.acct(A).ownNode == 11, "gate default/off safe");
            port.enabled = true;
            // Admin change: never detaches/attaches or records admin MAX as baseline/earned.
            port.acct(A).admin = true;
            check(core.refreshOnline(A).status().equals("ADMIN") && port.acct(A).ownNode == 11, "admin keeps old own node, no new");
            port.acct(A).admin = false;
            // Quit cleanup clears only our own attachment; ledger earned survives.
            core.clearOwn(A);
            check(port.acct(A).ownNode == 0 && a.landEarnedUnits(A) == 2, "quit clears own attachment only");
            check(core.refreshOnline(A).projected() && port.acct(A).ownNode == 11, "relogin rebuilds from ledger");
        }
    }

    private static void diskFaults(Path dir) throws Exception {
        Files.createDirectories(dir);
        // Reserve commit fault: zero native effect, sticky fault, reopen recovers plan exactly once.
        FakePort port = new FakePort(); port.seed(A, 9, 0, 0);
        Path sp = dir.resolve("reserve-s"), ap = dir.resolve("reserve-a");
        try (var s = buildSeason(sp, "disk", 5, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(ap)) {
            var core = new LandRewardCoordinator(s, a, port);
            core.refreshOnline(A); reserveThrough(core, 4);
            a.setFaultHook((pt, p) -> { if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE)
                throw new IOException("reserve fault"); });
            reject(() -> core.reserveChapter(5), "reserve disk failure");
            check(port.applies == 0 && a.fault().isPresent() && a.landPlan("disk", 5).isEmpty(), "no native effect on failed plan");
            reject(() -> core.reserveChapter(5), "sticky ledger fault blocks further writes");
        }
        try (var s = SeasonLedger.openExisting(sp, "disk");
             var a = AccountEntitlementLedger.openExisting(ap)) {
            var core = new LandRewardCoordinator(s, a, port);
            check(a.landPlan("disk", 5).isEmpty() && a.landEarnedUnits(A) == 0, "failed plan not half-recorded");
            var plan = planOf(core, 5);
            check(plan.units().get(A) == 2 && a.landEarnedUnits(A) == 2, "clean reopen reserves once");
            // Baseline update fault during projection restores old attachment, keeps old baseline/earned.
            check(core.refreshOnline(A).effectiveTotal() == 11 && port.acct(A).ownNode == 11, "projected before fault");
            port.acct(A).configBase = 10;
            a.setFaultHook((pt, p) -> { if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE)
                throw new IOException("snapshot fault"); });
            var failed = core.refreshOnline(A);
            check(failed.status().equals("LEDGER_FAILED") && port.acct(A).ownNode == 11 && a.landEarnedUnits(A) == 2,
                    "ledger fault restores old own node and keeps earned");
            check(a.landBaseline(A).orElseThrow().total() == 9, "unpersisted baseline update not claimed");
        }
    }

    private static void corruption(Path dir) throws Exception {
        Files.createDirectories(dir);
        FakePort port = new FakePort(); port.seed(A, 9, 0, 0);
        try (var s = buildSeason(dir.resolve("s"), "corrupt", 5, ch -> solo(A), true);
             var a = AccountEntitlementLedger.createNew(dir.resolve("a"))) {
            var core = new LandRewardCoordinator(s, a, port);
            core.refreshOnline(A); reserveThrough(core, 5);
        }
        var original = CanonicalKV.decode(AccountEntitlementLedger.HEADER,
                DurableCanonicalStore.readBodyReadOnly(dir.resolve("a")));
        String earnedKey = "land.earned." + A;
        String planKey = "land.plan.corrupt:c5";
        for (int i = 0; i < 6; i++) {
            var changed = new TreeMap<>(original);
            if (i == 0) changed.remove(earnedKey);
            if (i == 1) changed.put(earnedKey, "3");
            if (i == 2) changed.put("land.evil", "1");
            if (i == 3) changed.remove("land.request.corrupt:c5");
            if (i == 4) changed.put("land.snapshot." + A, A + ",9,9,0,10");
            if (i == 5) {
                var p = LandRewardState.decodePlan(original.get(planKey));
                var forgedUnits = new LinkedHashMap<UUID,Integer>(); forgedUnits.put(A, 3);
                var forged = new LandRewardState.Plan(p.season(), p.chapter(), p.binding(), p.source(),
                        p.sequence(), p.candidates(), forgedUnits, 0);
                changed.put(planKey, LandRewardState.encode(forged));
                changed.put(earnedKey, "3");
            }
            Path file = dir.resolve("bad" + i);
            Files.write(file, DurableCanonicalStore.frameCanonicalBody(
                    CanonicalKV.encode(AccountEntitlementLedger.HEADER, changed)));
            boolean rejected = false;
            try (var ignored = AccountEntitlementLedger.openExisting(file)) {
                // No success permitted even with recomputed framing checksum.
            } catch (DurableCanonicalStore.StoreException ex) {
                rejected = ex.reason() == DurableCanonicalStore.Reason.CORRUPT;
            }
            check(rejected, "semantic corruption rejected " + i);
        }
    }
}
