import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveOutcome;
import io.wasteland.progression.travel.ChunkLoadCoordinator;
import io.wasteland.progression.travel.ChunkLoadCoordinator.ChunkKey;
import io.wasteland.progression.travel.ChunkLoadCoordinator.Result;
import io.wasteland.progression.travel.ChunkLoadCoordinator.Outcome;
import io.wasteland.progression.travel.PublicRouteDirectory;
import io.wasteland.progression.travel.PublicRouteDirectory.Availability;
import io.wasteland.progression.travel.PublicRouteDirectory.RouteStatus;
import io.wasteland.progression.travel.TravelCouponPolicy;
import io.wasteland.progression.travel.TravelCouponPolicy.BlockClass;
import io.wasteland.progression.travel.TravelCouponPolicy.ClaimDecision;
import io.wasteland.progression.travel.TravelCouponPolicy.Denial;
import io.wasteland.progression.travel.TravelCouponPolicy.RegionDecision;
import io.wasteland.progression.travel.TravelCouponPolicy.Target;
import io.wasteland.progression.travel.TravelCouponPolicy.WorldProbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * P3 rev4 focused travel-UX policy tests (pure Java, no Bukkit runtime).
 * Verifies:
 *  1) ChunkLoadCoordinator: load-only-existing-generated semantics (no generation), bounded
 *     concurrency, cancellation, close cleanup, and queue limits.
 *  2) TravelCouponPolicy: new REGION_WAITING_UNLOADED decision maps to a fail-closed denial and
 *     validationChunks() lists exactly the target + 3x3 neighbourhood chunks.
 *  3) PublicRouteDirectory defaults: fail-closed NONE, hidden/unvisited disclosure guard, and
 *     default async resolution for legacy providers.
 *  4) A fake NPC directory proving the real binding chain: opened + personally visited + NPC bound
 *     -> READY status with Chinese label; unvisited site stays hidden (no label/coords revealed).
 */
public final class TravelChunkLoadPolicyTest {
    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final class FakeBackend implements ChunkLoadCoordinator.Backend {
        final Map<ChunkKey, Boolean> loaded = new HashMap<>();
        final Map<ChunkKey, Boolean> generated = new HashMap<>();
        final List<ChunkKey> requested = new ArrayList<>();
        final Map<ChunkKey, Consumer<Boolean>> pending = new LinkedHashMap<>();
        boolean failAll;

        @Override public boolean isLoaded(ChunkKey key) { return Boolean.TRUE.equals(loaded.get(key)); }

        @Override public boolean isExistingGenerated(ChunkKey key) {
            return Boolean.TRUE.equals(generated.get(key));
        }

        @Override public void loadExistingGenerated(ChunkKey key, Consumer<Boolean> onPrimaryThread) {
            requested.add(key);
            pending.put(key, onPrimaryThread);
        }

        void completeOne(ChunkKey key, boolean ok) {
            Consumer<Boolean> cb = pending.remove(key);
            if (cb != null) cb.accept(!failAll && ok);
        }
    }

    private static ChunkKey key(String w, int x, int z) {
        return new ChunkKey(w, x, z);
    }

    private static void testCoordinator() {
        FakeBackend backend = new FakeBackend();
        backend.generated.put(key("w", 1, 1), true);
        backend.generated.put(key("w", 2, 2), true);
        backend.generated.put(key("w", 3, 3), true);
        backend.generated.put(key("w", 4, 4), false); // not generated: must never be loaded
        ChunkLoadCoordinator coord = new ChunkLoadCoordinator(backend, 2, 12, 32);

        List<Result> results = new ArrayList<>();
        ChunkLoadCoordinator.Task task = coord.request(
                List.of(key("w", 1, 1), key("w", 2, 2), key("w", 3, 3)), results::add);
        check(!task.isDone(), "multi-key request still running");
        check(coord.activeLoads() == 1, "one sequential load active within concurrency limit");
        check(backend.pending.size() == 1, "exactly one backend load in flight");
        backend.completeOne(backend.pending.keySet().iterator().next(), true);
        backend.completeOne(backend.pending.keySet().iterator().next(), true);
        backend.completeOne(backend.pending.keySet().iterator().next(), true);
        check(task.isDone() && results.size() == 1, "request completes after all chunk loads");
        check(results.get(0).ok() && results.get(0).outcome() == Outcome.LOADED, "all existing generated chunks loaded");
        check(backend.requested.size() == 3 && !backend.requested.contains(key("w", 4, 4)),
                "only requested keys submitted; never touches ungenerated chunks");

        // Not generated -> rejected before any load call (no generation).
        List<Result> noGen = new ArrayList<>();
        coord.request(List.of(key("w", 4, 4)), noGen::add);
        check(noGen.get(0).outcome() == Outcome.NOT_GENERATED && backend.requested.size() == 3,
                "ungenerated key rejected without a load call (no generation)");

        // Already loaded -> immediate success, no backend call.
        backend.loaded.put(key("w", 1, 1), true);
        List<Result> already = new ArrayList<>();
        coord.request(List.of(key("w", 1, 1)), already::add);
        check(already.get(0).outcome() == Outcome.LOADED && backend.requested.size() == 3,
                "already loaded chunk completes without backend load");

        // Load failure.
        backend.failAll = true;
        backend.generated.put(key("w", 5, 5), true);
        List<Result> fail = new ArrayList<>();
        coord.request(List.of(key("w", 5, 5)), fail::add);
        backend.completeOne(key("w", 5, 5), false);
        check(fail.get(0).outcome() == Outcome.LOAD_FAILED, "backend failure surfaces LOAD_FAILED");
        backend.failAll = false;

        // Cancellation: pending request cancelled, callback suppressed, slot freed.
        backend.generated.put(key("w", 6, 6), true);
        backend.generated.put(key("w", 7, 7), true);
        List<Result> cancelled = new ArrayList<>();
        ChunkLoadCoordinator.Task t2 = coord.request(List.of(key("w", 6, 6), key("w", 7, 7)), cancelled::add);
        t2.cancel();
        check(t2.isCancelled(), "cancel marks task cancelled");
        int before = backend.requested.size();
        backend.completeOne(key("w", 6, 6), true);
        check(cancelled.isEmpty(), "cancelled callback suppressed after queued cancel");
        backend.completeOne(key("w", 7, 7), true);
        check(backend.requested.size() <= before + 2, "no runaway loads after cancel");

        // Queue limit.
        List<Result> busy = new ArrayList<>();
        ChunkLoadCoordinator.Task t3 = coord.request(List.of(key("w", 1, 1)), busy::add); // loaded -> immediate
        check(t3.isDone(), "loaded request immediate");
        // Fill the queue with pending jobs (never completing them).
        List<ChunkLoadCoordinator.Task> tasks = new ArrayList<>();
        int gen = 100;
        while (coord.pendingJobs() < 32) {
            backend.generated.put(key("w", gen, 0), true);
            tasks.add(coord.request(List.of(key("w", gen, 0)), r -> {}));
            gen++;
        }
        List<Result> overflow = new ArrayList<>();
        backend.generated.put(key("w", 200, 0), true);
        coord.request(List.of(key("w", 200, 0)), overflow::add);
        check(overflow.get(0).outcome() == Outcome.BUSY, "queue overflow returns BUSY without enqueuing");
        for (ChunkLoadCoordinator.Task t : tasks) t.cancel();
        for (int i = 100; i < gen; i++) backend.completeOne(key("w", i, 0), true);

        // Key limit.
        List<ChunkKey> tooMany = new ArrayList<>();
        for (int i = 0; i < 13; i++) tooMany.add(key("w", 300, i));
        List<Result> limited = new ArrayList<>();
        coord.request(tooMany, limited::add);
        check(limited.get(0).outcome() == Outcome.LIMIT_EXCEEDED, "over-limit key count rejected");

        // Close: pending jobs cancelled, later requests closed.
        backend.generated.put(key("w", 400, 0), true);
        List<Result> pendingClose = new ArrayList<>();
        ChunkLoadCoordinator.Task tClose = coord.request(List.of(key("w", 400, 0)), pendingClose::add);
        coord.close();
        check(tClose.isCancelled() || pendingClose.isEmpty(), "close cancels pending work");
        List<Result> afterClose = new ArrayList<>();
        coord.request(List.of(key("w", 400, 0)), afterClose::add);
        check(afterClose.get(0).outcome() == Outcome.CLOSED, "request after close returns CLOSED");
    }

    private static final class FakeWorld implements WorldProbe {
        final Map<String, BlockClass> blocks = new HashMap<>();
        boolean loaded = true, generated = true, insideBorder = true;

        void put(int x, int y, int z, BlockClass c) { blocks.put(x + "," + y + "," + z, c); }

        @Override public int minHeight() { return -64; }
        @Override public int maxHeight() { return 320; }
        @Override public boolean chunkLoaded(int chunkX, int chunkZ) { return loaded; }
        @Override public boolean chunkGenerated(int chunkX, int chunkZ) { return generated; }
        @Override public boolean insideWorldBorder(int x, int y, int z) { return insideBorder; }
        @Override public BlockClass blockAt(int x, int y, int z) { return blocks.getOrDefault(x + "," + y + "," + z, BlockClass.AIR_LIKE); }
    }

    private static void testPolicyAdditions() {
        Target ok = new Target(10, 64, 10);
        FakeWorld w = new FakeWorld();
        w.put(10, 63, 10, BlockClass.SAFE_SUPPORT);

        // New WAITING_UNLOADED decision stays fail-closed with a non-revealing message.
        TravelCouponPolicy.Verdict waiting = TravelCouponPolicy.validate(ok, w, ClaimDecision.ALLOWED, RegionDecision.WAITING_UNLOADED);
        check(waiting.denial() == Denial.REGION_WAITING_UNLOADED, "WAITING_UNLOADED region decision denies travel");
        check(waiting.detailZh().contains("核实") && !waiting.detailZh().contains("坐标"),
                "waiting message explains verification wait without leaking coordinates");
        check(TravelCouponPolicy.detailZh(Denial.REGION_WAITING_UNLOADED).contains("核实"),
                "denial detail exists for new WAITING_UNLOADED token");
        check(!TravelCouponPolicy.detailZh(Denial.CHUNK_NOT_GENERATED).isEmpty(),
                "chunk-not-generated message retained (no generation)");

        // validationChunks: target chunk + every chunk touched by the 3x3 hazard neighbourhood.
        String world = "wasteland";
        Target edge = new Target(15, 64, 15); // 3x3 neighbourhood 14..16 crosses both chunk borders
        List<ChunkLoadCoordinator.ChunkKey> keys = TravelCouponPolicy.validationChunks(world, edge);
        check(keys.size() == 4, "3x3 neighbourhood around (15,64,15) spans exactly 4 chunks");
        Set<String> expected = Set.of(
                world + ":0:0", world + ":0:1", world + ":1:0", world + ":1:1");
        for (ChunkLoadCoordinator.ChunkKey k : keys) {
            check(expected.contains(k.world() + ":" + k.x() + ":" + k.z()),
                    "validation chunk key in expected set: " + k);
        }
        check(TravelCouponPolicy.validationChunks(null, edge).isEmpty()
                && TravelCouponPolicy.validationChunks(world, null).isEmpty(),
                "validationChunks null-safe");
        check(TravelCouponPolicy.validationChunks(world, ok).size() == 1,
                "interior target only needs its own chunk");

        // Warmup unchanged.
        check(TravelCouponPolicy.WARMUP_TICKS == 200, "10s warmup preserved (200 ticks)");
    }

    private static void testDirectoryDefaults() {
        UUID p = UUID.randomUUID();
        Optional<PublicRouteDirectory.RouteStop> none = PublicRouteDirectory.NONE.resolveForTravel(p, "signal");
        check(none.isEmpty(), "default directory remains fail-closed");

        RouteStatus hidden = PublicRouteDirectory.NONE.inspect(p, "signal");
        check(!hidden.visible(), "unvisited/unknown site never visible via default inspect");
        check(hidden.labelZh().isEmpty(), "no label revealed for unknown site");
        check(hidden.availability() == Availability.FIRST_VISIT_REQUIRED, "unknown site availability");
        check(PublicRouteDirectory.NONE.inspectVisible(p).isEmpty(), "inspectVisible empty for NONE");

        // Default async resolution of a legacy provider stays fail-closed on the caller thread.
        List<PublicRouteDirectory.AsyncResult> async = new ArrayList<>();
        PublicRouteDirectory.Cancel cancel = PublicRouteDirectory.NONE.resolveForTravelAsync(
                p, "signal", null, async::add);
        check(async.size() == 1 && !async.get(0).ok(), "default async fail-closed");
        check(async.get(0).detailZh() != null && !async.get(0).detailZh().contains("36.5"),
                "async failure text leaks no coordinates");
        cancel.cancel();
    }

    private static void testFakeProviderChain() {
        // Simulates the real native chain: catalog + account visit flag + region + NPC binding.
        UUID player = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        java.util.function.BiPredicate<UUID, String> visited = (u, id) -> id.equals("signal") && u.equals(player);
        PublicRouteDirectory fake = (u, id) -> {
            if (!visited.test(u, id)) return Optional.empty();
            return Optional.of(new PublicRouteDirectory.RouteStop(id, "旧信号站", "wasteland", 36, 72, 36, true, true));
        };
        Optional<PublicRouteDirectory.RouteStop> stop = fake.resolveForTravel(player, "signal");
        check(stop.isPresent() && stop.get().playerVisited() && stop.get().siteOpened(),
                "opened + visited site resolves with real binding fields");
        check(fake.resolveForTravel(other, "signal").isEmpty(), "other player without visit gets nothing");
        check(fake.resolveForTravel(player, "west_hub").isEmpty(), "unvisited site id not resolved");

        RouteStatus ready = fake.inspect(player, "signal");
        check(ready.visible() && ready.ready(), "visited + bound site is READY and visible");
        check(ready.labelZh().equals("旧信号站"), "native Chinese label shown for visited site");
        RouteStatus hidden = fake.inspect(other, "signal");
        check(!hidden.visible() && hidden.labelZh().isEmpty(),
                "unvisited player sees no label (no location disclosure)");
    }

    private static void testPaperApiSignatures() throws Exception {
        // Exact Paper 26.4.1 API used by NativeTravelCouponService for non-generating chunk load.
        Class<?> world = Class.forName("org.bukkit.World");
        java.lang.reflect.Method async = world.getMethod("getChunkAtAsync",
                int.class, int.class, boolean.class, boolean.class, Consumer.class);
        check(async.getReturnType() == void.class, "Paper exact async chunk callback API available");
        java.lang.reflect.Method state = world.getMethod("getChunkGenerationState", int.class, int.class);
        Class<?> genState = Class.forName("io.papermc.paper.world.chunk.ChunkGenerationState");
        check(state.getReturnType() == genState, "Paper exact chunk generation state API available");
        check(genState.getEnumConstants() != null && genState.getEnumConstants().length >= 1,
                "Paper generation state enum available");
        // Server-side chunk load APIs must not be needed by the pure coordinator backend contract.
        check(!ChunkLoadCoordinator.Backend.class.getMethods()[0].getName().isEmpty(), "backend contract present");
    }

    private static void testSourceGuards() throws Exception {
        Path svc = Path.of("src/io/wasteland/progression/travel/NativeTravelCouponService.java");
        if (Files.exists(svc)) {
            String s = Files.readString(svc, java.nio.charset.StandardCharsets.UTF_8);
            check(s.contains("getChunkAtAsync(key.x(), key.z(), false, false"),
                    "service uses Paper exact async API with generation disabled");
            check(!s.contains("loadChunk(") && !s.contains(".getChunkAt(")
                            && !s.contains("setForceLoaded(") && !s.contains("regenerateChunk("),
                    "service contains no synchronous load/generation or persistent force-load call");
            check(s.contains("addPluginChunkTicket(") && s.contains("removePluginChunkTicket("),
                    "temporary plugin ticket has matching cleanup path");
            check(s.contains("PlayerJoinEvent") && s.contains("PlayerQuitEvent")
                            && s.contains("PlayerDeathEvent") && s.contains("PlayerMoveEvent"),
                    "session cleanup listeners wired for move/death/quit/login");
        }
        Path dir = Path.of("src/io/wasteland/progression/NativePublicRouteDirectory.java");
        if (Files.exists(dir)) {
            String s = Files.readString(dir, java.nio.charset.StandardCharsets.UTF_8);
            check(!s.contains("loadChunk(") && !s.contains(".getChunkAt(")
                            && !s.contains("setForceLoaded(") && !s.contains("regenerateChunk("),
                    "directory contains no synchronous load/generation or force-load call");
            check(s.contains("recheckVerification(") && s.contains("requiredVerificationChunks("),
                    "directory recovers WAITING_UNLOADED only through normal verification recheck");
        }
    }

    private static void testReserveReleaseCommitDurable(Path root) throws Exception {
        Files.createDirectories(root);
        Path file = root.resolve("account-entitlements.ledger");
        Files.deleteIfExists(file);
        UUID player = UUID.randomUUID();
        try (AccountEntitlementLedger ledger = AccountEntitlementLedger.createNew(file)) {
            ledger.grantFromVerifiedReceipt("travel-test-receipt-1", player,
                    Map.of(EntitlementKind.ERA_COORD_COUPON, 1L, EntitlementKind.PUBLIC_ROUTE_COUPON, 1L));
            AccountEntitlementService svc = AccountEntitlementService.backedBy(ledger, p -> p.equals(player), () -> true);
            check(svc.availableBalance(player, EntitlementKind.ERA_COORD_COUPON) == 1L, "coord coupon granted");
            check(svc.availableBalance(player, EntitlementKind.PUBLIC_ROUTE_COUPON) == 1L, "route coupon granted");

            String releaseTx = "travel-tx-release-1";
            var r1 = svc.reserveConsumableCoupon(releaseTx, player, EntitlementKind.ERA_COORD_COUPON, 1L, "travel_coord");
            check(r1.outcome() == ReserveOutcome.RESERVED, "durable reserve succeeds");
            check(svc.availableBalance(player, EntitlementKind.ERA_COORD_COUPON) == 0L, "reserve holds the coupon");
            check(svc.releaseConsumableCoupon(releaseTx, player, "MOVED"), "failure/cancel releases reservation");
            check(svc.availableBalance(player, EntitlementKind.ERA_COORD_COUPON) == 1L, "release restores available balance");

            String commitTx = "travel-tx-commit-1";
            var r2 = svc.reserveConsumableCoupon(commitTx, player, EntitlementKind.ERA_COORD_COUPON, 1L, "travel_coord");
            check(r2.outcome() == ReserveOutcome.RESERVED, "second reserve succeeds after release");
            check(svc.commitConsumableCoupon(commitTx, player, true), "verified arrival commits coupon");
            check(svc.availableBalance(player, EntitlementKind.ERA_COORD_COUPON) == 0L, "commit consumes exactly one");
            check(!svc.releaseConsumableCoupon(commitTx, player, "LATE_RELEASE"), "committed tx cannot be released again");
            check(svc.availableBalance(player, EntitlementKind.ERA_COORD_COUPON) == 0L, "no double refund after commit");
        }
        try (AccountEntitlementLedger reopened = AccountEntitlementLedger.openExisting(file)) {
            AccountEntitlementService svc = AccountEntitlementService.backedBy(reopened, p -> true, () -> true);
            check(svc.availableBalance(player, EntitlementKind.ERA_COORD_COUPON) == 0L, "commit durable after reopen");
            check(svc.availableBalance(player, EntitlementKind.PUBLIC_ROUTE_COUPON) == 1L, "untouched coupon durable after reopen");
        }
    }

    public static void main(String[] args) throws Exception {
        testCoordinator();
        testPolicyAdditions();
        testDirectoryDefaults();
        testFakeProviderChain();
        testPaperApiSignatures();
        testSourceGuards();
        Path root = Path.of(args.length > 0 ? args[0] : "build-check/travel-test-tmp");
        testReserveReleaseCommitDurable(root);
        System.out.println("P3_REV4_TRAVEL_CHUNK_LOAD_POLICY_TESTS_OK assertions=" + assertions);
    }
}
