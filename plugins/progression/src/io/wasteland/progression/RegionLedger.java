package io.wasteland.progression;

import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionState;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Single-writer durable transactional ledger for permanent Region restoration (regions-v1.properties).
 * Modeled after CampaignLedger with:
 * - Exclusive FileChannel.tryLock() (.lock file)
 * - Atomic persist: temp file + FileDescriptor.sync() + ATOMIC_MOVE + parent dir force
 * - Schema versioning (schema=1), explicit migration from legacy schema=0 (with backup), fail-closed on unknown/corrupt schema
 * - Per-region structural fingerprint drift check (ordinary prose edits never invalidate state;
 *   structural edits to coordinates/anchors/checkpoints/prereqs/rewards fail closed)
 * - Per-region fault & pending-transaction isolation
 * - Strict monotonic state machine (UNDISCOVERED -> INVESTIGATING -> REPAIRING -> RESTORED) + operational ACTIVE/PAUSED/FAULT_PAUSED
 * - Distinct tracking of historical player contribution vs current sfplace facility readiness
 *   (breaking a machine drops readiness & blocks RESTORED while preserving historical contribution)
 * - Two-phase donation, 3-state reward receipts (AVAILABLE -> IN_FLIGHT -> DONE),
 *   crash-safe daily supply stamps (IN_FLIGHT -> DONE per Beijing day) with settled-record pruning
 *   that NEVER removes pending tx, IN_FLIGHT records, valid receipts, or permanent player contributions.
 */
final class RegionLedger implements AutoCloseable {
    static final int SCHEMA_VERSION = 1;
    static final String RECEIPT_INVESTIGATING = "stage_investigating";
    static final String RECEIPT_REPAIRING = "stage_repairing";
    static final String RECEIPT_DISTINGUISHED = "distinguished";

    record PendingDonation(String txId, String regionId, String playerUuid, String playerName, String goalKey, int amount) {}
    record Credit(String regionId, String playerUuid, String playerName, String goalKey, String eventId, int amount) {}
    record ContributorRank(String playerUuid, String playerName, double totalScore, double investigatingScore, double repairingScore, int contributedGoals, boolean distinguished) {}
    record MachinePlacementResult(boolean activated, int historicalCredited, int readyCount, int target, String reason) {}
    record LedgerRollbackPreflight(
            boolean ok,
            String reason,
            RegionState currentState,
            String transition,
            Optional<RegionState> transitionTarget,
            Map<String, String> degradedAnchors,
            boolean unstartedCleanInitial) {}

    final RegionPlan plan;
    private final Path path;
    private final FileChannel channel;
    private final FileLock lock;
    private Properties state;
    private boolean closed;
    private boolean storageFault;

    RegionLedger(Path path, RegionPlan plan) throws IOException {
        this.path = path.toAbsolutePath();
        this.plan = Objects.requireNonNull(plan, "plan");
        Files.createDirectories(this.path.getParent());
        this.channel = FileChannel.open(this.path.resolveSibling(this.path.getFileName() + ".lock"), CREATE, WRITE);
        FileLock acquired;
        try {
            acquired = channel.tryLock();
            if (acquired == null) throw new IOException("region ledger already open");
        } catch (Exception e) {
            channel.close();
            throw new IOException("region ledger lock failed", e);
        }
        this.lock = acquired;
        try {
            if (Files.exists(this.path)) {
                Properties loaded = new Properties();
                try (var in = Files.newInputStream(this.path)) {
                    loaded.load(in);
                }
                boolean mutated = migrateIfNeeded(loaded);
                mutated |= initializeNewRegions(loaded);
                mutated |= recoverInterruptedAppliesOnStartup(loaded);
                validate(loaded);
                this.state = loaded;
                if (mutated) {
                    persist(loaded);
                }
            } else {
                Properties fresh = new Properties();
                fresh.setProperty("schema", Integer.toString(SCHEMA_VERSION));
                fresh.setProperty("global.paused", "false");
                initializeNewRegions(fresh);
                persist(fresh);
                this.state = fresh;
            }
        } catch (Exception e) {
            close();
            throw new IOException("refusing to reset invalid region ledger: " + e.getMessage(), e);
        }
    }

    private boolean migrateIfNeeded(Properties p) throws IOException {
        String rawSchema = p.getProperty("schema");
        if (rawSchema == null) throw new IllegalStateException("missing schema");
        if (Integer.toString(SCHEMA_VERSION).equals(rawSchema)) return false;
        if ("0".equals(rawSchema)) {
            Path backup = path.resolveSibling(path.getFileName() + ".schema0.bak");
            if (!Files.exists(backup)) {
                Files.copy(path, backup, REPLACE_EXISTING);
            }
            p.setProperty("schema", Integer.toString(SCHEMA_VERSION));
            if (!p.containsKey("global.paused")) p.setProperty("global.paused", "false");
            for (RegionDef r : plan.regions) {
                String b = base(r.id());
                if (p.containsKey(b + "state") && !p.containsKey(b + "operational")) {
                    boolean oldPaused = Boolean.parseBoolean(p.getProperty(b + "paused", "false"));
                    boolean oldFault = Boolean.parseBoolean(p.getProperty(b + "fault", "false"));
                    p.setProperty(b + "operational", oldFault ? RegionOperationalState.FAULT_PAUSED.name()
                            : oldPaused ? RegionOperationalState.PAUSED.name() : RegionOperationalState.ACTIVE.name());
                    p.remove(b + "paused");
                    p.remove(b + "fault");
                }
                if (p.containsKey(b + "state") && !p.containsKey(b + "transition")) {
                    p.setProperty(b + "transition", "NONE");
                }
                if (p.containsKey(b + "state") && !p.containsKey(b + "fingerprint")) {
                    p.setProperty(b + "fingerprint", r.fingerprint());
                }
            }
            return true;
        }
        throw new IllegalStateException("unsupported region ledger schema=" + rawSchema + " (expected " + SCHEMA_VERSION + ")");
    }

    private boolean initializeNewRegions(Properties p) {
        boolean changed = false;
        for (RegionDef r : plan.regions) {
            String b = base(r.id());
            if (!p.containsKey(b + "state")) {
                p.setProperty(b + "state", RegionState.UNDISCOVERED.name());
                p.setProperty(b + "operational", RegionOperationalState.ACTIVE.name());
                p.setProperty(b + "transition", "NONE");
                p.setProperty(b + "fingerprint", r.fingerprint());
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Restart crash isolation: if a region crashed mid-APPLYING, immediately isolate THAT single region
     * into FAULT_PAUSED so console admin / consistency check can inspect and recover without affecting others.
     */
    private boolean recoverInterruptedAppliesOnStartup(Properties p) {
        boolean changed = false;
        for (RegionDef r : plan.regions) {
            String b = base(r.id());
            if ("APPLYING".equals(p.getProperty(b + "transition", "NONE"))) {
                if (!RegionOperationalState.FAULT_PAUSED.name().equals(p.getProperty(b + "operational"))) {
                    p.setProperty(b + "operational", RegionOperationalState.FAULT_PAUSED.name());
                    p.setProperty(b + "fault_reason", "INTERRUPTED_APPLYING_ON_RESTART");
                    changed = true;
                }
            }
        }
        return changed;
    }

    static String uuid(String u) { return UUID.fromString(u).toString(); }
    static String token(String s) {
        if (s == null || !s.matches("[A-Za-z0-9_.:-]{1,128}")) throw new IllegalArgumentException("invalid token: " + s);
        return s;
    }
    static String playerName(String s) {
        if (s == null || !s.matches("[\\p{L}\\p{N}_-]{1,32}")) throw new IllegalArgumentException("invalid player name");
        return s;
    }
    static String dayKey(String s) {
        if (s == null || !s.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw new IllegalArgumentException("invalid day key");
        LocalDate.parse(s);
        return s;
    }

    private static String base(String regionId) { return "region." + regionId + "."; }
    private static int n(Properties p, String k) { return Integer.parseInt(p.getProperty(k, "0")); }

    private RegionDef reqRegion(String regionId) {
        return plan.region(regionId).orElseThrow(() -> new IllegalArgumentException("unknown region: " + regionId));
    }

    synchronized boolean storageFault() { return storageFault || closed; }
    synchronized boolean globalPaused() { return Boolean.parseBoolean(state.getProperty("global.paused", "false")); }

    synchronized RegionState state(String regionId) {
        reqRegion(regionId);
        return RegionState.valueOf(state.getProperty(base(regionId) + "state", RegionState.UNDISCOVERED.name()));
    }

    synchronized RegionOperationalState operationalState(String regionId) {
        reqRegion(regionId);
        return RegionOperationalState.valueOf(state.getProperty(base(regionId) + "operational", RegionOperationalState.ACTIVE.name()));
    }

    synchronized String faultReason(String regionId) {
        reqRegion(regionId);
        return state.getProperty(base(regionId) + "fault_reason", "");
    }

    synchronized String transition(String regionId) {
        reqRegion(regionId);
        return state.getProperty(base(regionId) + "transition", "NONE");
    }

    synchronized Optional<RegionState> transitionTarget(String regionId) {
        reqRegion(regionId);
        String t = state.getProperty(base(regionId) + "transition_target");
        return (t == null || t.isBlank()) ? Optional.empty() : Optional.of(RegionState.valueOf(t));
    }

    synchronized String discoveredAt(String regionId) { return state.getProperty(base(regionId) + "discovered_at", ""); }
    synchronized String investigatedAt(String regionId) { return state.getProperty(base(regionId) + "investigated_at", ""); }
    synchronized String restoredAt(String regionId) { return state.getProperty(base(regionId) + "restored_at", ""); }

    /** Historical credited contribution total for a goal (always equals sum of player contrib.*). */
    synchronized int count(String regionId, String goalKey) {
        reqRegion(regionId);
        return n(state, base(regionId) + "count." + goalKey);
    }

    /**
     * Current live facility readiness for a goal:
     * - For `sfplace`: number of currently ACTIVE valid machines (clamped to target for display; drops on break!).
     * - For all other goal kinds: equals historical count(regionId, goalKey).
     */
    synchronized int readyCount(String regionId, String goalKey) {
        RegionDef r = reqRegion(regionId);
        RegionGoal g = r.findGoal(goalKey).orElseThrow(() -> new IllegalArgumentException("unknown goal: " + goalKey));
        return readyCount(state, r, g);
    }

    private int readyCount(Properties p, RegionDef r, RegionGoal g) {
        if (!"sfplace".equals(g.kind())) {
            return n(p, base(r.id()) + "count." + g.key());
        }
        return Math.min(g.target(), countActiveMachinesForGoal(p, r, g));
    }

    synchronized List<String> activeMachineCoords(String regionId, String goalKey) {
        RegionDef r = reqRegion(regionId);
        RegionGoal g = r.findGoal(goalKey).orElseThrow(() -> new IllegalArgumentException("unknown goal: " + goalKey));
        return activeMachineCoords(state, r, g);
    }

    private List<String> activeMachineCoords(Properties p, RegionDef r, RegionGoal g) {
        String prefix = base(r.id()) + "machine." + g.key() + ".";
        List<String> out = new ArrayList<>();
        for (String k : p.stringPropertyNames()) {
            if (k.startsWith(prefix) && p.getProperty(k, "").startsWith("ACTIVE:")) {
                String coord = k.substring(prefix.length());
                if (!g.hasInstallSlots() || g.matchesInstallSlotKey(coord)) {
                    out.add(coord);
                }
            }
        }
        Collections.sort(out);
        return List.copyOf(out);
    }

    private int countActiveMachinesForGoal(Properties p, RegionDef r, RegionGoal g) {
        return activeMachineCoords(p, r, g).size();
    }

    synchronized boolean isGoalComplete(String regionId, String goalKey) {
        RegionDef r = reqRegion(regionId);
        RegionGoal g = r.findGoal(goalKey).orElseThrow(() -> new IllegalArgumentException("unknown goal: " + goalKey));
        return isGoalComplete(state, r, g);
    }

    private boolean isGoalComplete(Properties p, RegionDef r, RegionGoal g) {
        int hist = n(p, base(r.id()) + "count." + g.key());
        if (hist < g.target()) return false;
        if ("sfplace".equals(g.kind())) {
            return countActiveMachinesForGoal(p, r, g) >= g.target();
        }
        return true;
    }

    synchronized int contribution(String regionId, String goalKey, String playerUuid) {
        reqRegion(regionId);
        return n(state, base(regionId) + "contrib." + goalKey + "." + uuid(playerUuid));
    }

    synchronized String cachedPlayerName(String playerUuid) {
        return state.getProperty("name." + uuid(playerUuid), "unknown");
    }

    synchronized boolean hasEvent(String regionId, String eventId) {
        reqRegion(regionId);
        return state.containsKey(base(regionId) + "event." + token(eventId));
    }

    synchronized Optional<PendingDonation> pendingDonation(String regionId) {
        reqRegion(regionId);
        return pendingDonation(state, regionId);
    }

    private Optional<PendingDonation> pendingDonation(Properties p, String regionId) {
        String b = base(regionId);
        String tx = p.getProperty(b + "tx.id");
        if (tx == null) return Optional.empty();
        return Optional.of(new PendingDonation(
                token(tx), regionId, uuid(p.getProperty(b + "tx.player")),
                playerName(p.getProperty(b + "tx.name")),
                token(p.getProperty(b + "tx.goal")),
                n(p, b + "tx.amount")
        ));
    }

    synchronized boolean isBlocked(String regionId) {
        return storageFault || closed || globalPaused()
                || operationalState(regionId).isBlocked()
                || !transition(regionId).equals("NONE")
                || pendingDonation(regionId).isPresent();
    }

    synchronized boolean prerequisitesMet(Prerequisites prereqs, int currentEra, IntPredicate chapterDone) {
        return prerequisitesMet(state, prereqs, currentEra, chapterDone);
    }

    private boolean prerequisitesMet(Properties p, Prerequisites prereqs, int currentEra, IntPredicate chapterDone) {
        if (prereqs == null) return true;
        if (currentEra < prereqs.minEra()) return false;
        for (int ch : prereqs.requiredChapters()) {
            if (chapterDone == null || !chapterDone.test(ch)) return false;
        }
        for (String reqRegion : prereqs.requiredRegions()) {
            if (!RegionState.RESTORED.name().equals(p.getProperty(base(reqRegion) + "state"))) return false;
        }
        return true;
    }

    private boolean stageGoalsComplete(Properties p, RegionDef r, RegionState stage) {
        StageSpec spec = r.stageSpec(stage);
        if (spec == null) return false;
        return spec.goals().stream().allMatch(g -> isGoalComplete(p, r, g));
    }

    synchronized boolean stageComplete(String regionId, RegionState stage) {
        return stageGoalsComplete(state, reqRegion(regionId), stage);
    }

    synchronized boolean canDiscover(String regionId, int currentEra, IntPredicate chapterDone) {
        RegionDef r = reqRegion(regionId);
        if (isBlocked(regionId)) return false;
        if (state(regionId) != RegionState.UNDISCOVERED) return false;
        return prerequisitesMet(r.prerequisites(), currentEra, chapterDone)
                && prerequisitesMet(r.investigating().prerequisites(), currentEra, chapterDone);
    }

    synchronized boolean goalOpen(String regionId, String goalKey, int currentEra, IntPredicate chapterDone) {
        RegionDef r = reqRegion(regionId);
        if (isBlocked(regionId)) return false;
        return goalOpen(state, r, goalKey, currentEra, chapterDone);
    }

    private boolean goalOpen(Properties p, RegionDef r, String goalKey, int currentEra, IntPredicate chapterDone) {
        RegionState st = RegionState.valueOf(p.getProperty(base(r.id()) + "state"));
        StageSpec spec = r.stageSpec(st);
        if (spec == null) return false;
        RegionGoal g = spec.goalsByKey().get(goalKey);
        if (g == null) return false;
        if (!prerequisitesMet(p, r.prerequisites(), currentEra, chapterDone)) return false;
        if (!prerequisitesMet(p, spec.prerequisites(), currentEra, chapterDone)) return false;
        return !isGoalComplete(p, r, g);
    }

    synchronized boolean readyToAdvanceTo(String regionId, RegionState target, int currentEra, IntPredicate chapterDone) {
        RegionDef r = reqRegion(regionId);
        if (isBlocked(regionId)) return false;
        RegionState current = state(regionId);
        if (!current.canAdvanceDirectlyTo(target)) return false;
        if (!prerequisitesMet(r.prerequisites(), currentEra, chapterDone)) return false;
        return switch (target) {
            case INVESTIGATING -> prerequisitesMet(r.investigating().prerequisites(), currentEra, chapterDone);
            case REPAIRING -> stageGoalsComplete(state, r, RegionState.INVESTIGATING)
                    && prerequisitesMet(r.repairing().prerequisites(), currentEra, chapterDone);
            case RESTORED -> stageGoalsComplete(state, r, RegionState.INVESTIGATING)
                    && stageGoalsComplete(state, r, RegionState.REPAIRING)
                    && prerequisitesMet(r.repairing().prerequisites(), currentEra, chapterDone);
            case UNDISCOVERED -> false;
        };
    }

    // ==================== Contribution & Honors ====================

    private Set<String> stageParticipants(Properties p, RegionDef r, RegionState stage) {
        StageSpec spec = r.stageSpec(stage);
        if (spec == null) return Set.of();
        Set<String> ids = new TreeSet<>();
        for (RegionGoal g : spec.goals()) {
            String prefix = base(r.id()) + "contrib." + g.key() + ".";
            for (String k : p.stringPropertyNames()) {
                if (k.startsWith(prefix) && n(p, k) > 0) ids.add(uuid(k.substring(prefix.length())));
            }
        }
        return ids;
    }

    private double stageScore(Properties p, RegionDef r, RegionState stage, String playerUuid) {
        StageSpec spec = r.stageSpec(stage);
        if (spec == null) return 0.0;
        String u = uuid(playerUuid);
        double total = 0.0;
        for (RegionGoal g : spec.goals()) {
            int contributed = n(p, base(r.id()) + "contrib." + g.key() + "." + u);
            if (contributed > 0) total += contributed * g.weight();
        }
        return total;
    }

    synchronized double stageScore(String regionId, RegionState stage, String playerUuid) {
        return stageScore(state, reqRegion(regionId), stage, playerUuid);
    }

    synchronized double totalScore(String regionId, String playerUuid) {
        RegionDef r = reqRegion(regionId);
        return stageScore(state, r, RegionState.INVESTIGATING, playerUuid)
                + stageScore(state, r, RegionState.REPAIRING, playerUuid);
    }

    private int contributedGoalsCount(Properties p, RegionDef r, String playerUuid) {
        String u = uuid(playerUuid);
        int cnt = 0;
        for (RegionGoal g : r.investigating().goals()) {
            if (n(p, base(r.id()) + "contrib." + g.key() + "." + u) > 0) cnt++;
        }
        for (RegionGoal g : r.repairing().goals()) {
            if (n(p, base(r.id()) + "contrib." + g.key() + "." + u) > 0) cnt++;
        }
        return cnt;
    }

    synchronized List<ContributorRank> rankings(String regionId) {
        return rankings(state, reqRegion(regionId));
    }

    private List<ContributorRank> rankings(Properties p, RegionDef r) {
        Set<String> all = new TreeSet<>();
        all.addAll(stageParticipants(p, r, RegionState.INVESTIGATING));
        all.addAll(stageParticipants(p, r, RegionState.REPAIRING));
        List<ContributorRank> list = new ArrayList<>();
        String b = base(r.id());
        for (String id : all) {
            double inv = stageScore(p, r, RegionState.INVESTIGATING, id);
            double rep = stageScore(p, r, RegionState.REPAIRING, id);
            int goals = contributedGoalsCount(p, r, id);
            boolean dist = p.containsKey(b + "distinguished." + id);
            list.add(new ContributorRank(id, p.getProperty("name." + id, "unknown"), inv + rep, inv, rep, goals, dist));
        }
        list.sort(Comparator.comparingDouble(ContributorRank::totalScore).reversed()
                .thenComparing(ContributorRank::playerName)
                .thenComparing(ContributorRank::playerUuid));
        return List.copyOf(list);
    }

    synchronized boolean isDistinguished(String regionId, String playerUuid) {
        reqRegion(regionId);
        return state.containsKey(base(regionId) + "distinguished." + uuid(playerUuid));
    }

    // ==================== Discovery & State Transitions ====================

    synchronized boolean discover(String regionId, String playerUuid, String playerName, int currentEra, IntPredicate chapterDone) throws IOException {
        reqRegion(regionId);
        String u = uuid(playerUuid);
        String pn = playerName(playerName);
        if (!canDiscover(regionId, currentEra, chapterDone)) return false;
        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "state", RegionState.INVESTIGATING.name());
            p.setProperty(b + "discovered_at", Instant.now().toString());
            p.setProperty(b + "discovered_by", u);
            p.setProperty("name." + u, pn);
        });
        return true;
    }

    synchronized boolean requestTransition(String regionId, RegionState target, int currentEra, IntPredicate chapterDone) throws IOException {
        if (!readyToAdvanceTo(regionId, target, currentEra, chapterDone)) return false;
        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "transition", "REQUESTED");
            p.setProperty(b + "transition_target", target.name());
        });
        return true;
    }

    /** Cancels a REQUESTED transition safely back to NONE (e.g. if a required machine broke before dawn). */
    synchronized boolean cancelRequestedTransition(String regionId) throws IOException {
        reqRegion(regionId);
        if (!"REQUESTED".equals(transition(regionId))) return false;
        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "transition", "NONE");
            p.remove(b + "transition_target");
        });
        return true;
    }

    synchronized boolean beginApply(String regionId, RegionState expectedTarget) throws IOException {
        RegionDef r = reqRegion(regionId);
        if (storageFault || closed || globalPaused() || operationalState(regionId).isBlocked() || pendingDonation(regionId).isPresent()) {
            return false;
        }
        if (!"REQUESTED".equals(transition(regionId))) return false;
        if (!transitionTarget(regionId).map(t -> t == expectedTarget).orElse(false)) return false;
        if (expectedTarget == RegionState.RESTORED && !stageGoalsComplete(state, r, RegionState.REPAIRING)) {
            return false;
        }
        commit(p -> p.setProperty(base(regionId) + "transition", "APPLYING"));
        return true;
    }

    synchronized boolean confirmApply(String regionId, RegionState expectedTarget, boolean criticalVerified, Map<String, String> degradedDecoratives) throws IOException {
        return confirmApply(regionId, expectedTarget, criticalVerified, true, degradedDecoratives);
    }

    /**
     * Commits target state strictly AFTER all CRITICAL facilities (and for RESTORED, all required
     * sfplace machines) are live-verified. Never fakes success when verified == false.
     */
    synchronized boolean confirmApply(
            String regionId,
            RegionState expectedTarget,
            boolean criticalVerified,
            boolean machinesVerified,
            Map<String, String> degradedDecoratives) throws IOException {
        RegionDef r = reqRegion(regionId);
        if (!criticalVerified) return false;
        if (expectedTarget == RegionState.RESTORED && (!machinesVerified || !stageGoalsComplete(state, r, RegionState.REPAIRING))) {
            return false;
        }
        if (!"APPLYING".equals(transition(regionId))) return false;
        if (!transitionTarget(regionId).map(t -> t == expectedTarget).orElse(false)) return false;
        RegionState current = state(regionId);
        if (!current.canAdvanceDirectlyTo(expectedTarget)) return false;

        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "state", expectedTarget.name());
            p.setProperty(b + "transition", "NONE");
            p.remove(b + "transition_target");
            p.setProperty(b + "operational", RegionOperationalState.ACTIVE.name());
            p.remove(b + "fault_reason");
            String nowIso = Instant.now().toString();
            if (expectedTarget == RegionState.INVESTIGATING && !p.containsKey(b + "discovered_at")) {
                p.setProperty(b + "discovered_at", nowIso);
            } else if (expectedTarget == RegionState.REPAIRING) {
                p.setProperty(b + "investigated_at", nowIso);
            } else if (expectedTarget == RegionState.RESTORED) {
                p.setProperty(b + "restored_at", nowIso);
                awardDistinguished(p, r);
            }
            p.keySet().removeIf(k -> k.toString().startsWith(b + "degraded."));
            if (degradedDecoratives != null) {
                for (var e : degradedDecoratives.entrySet()) {
                    p.setProperty(b + "degraded." + token(e.getKey()), e.getValue());
                }
            }
        });
        return true;
    }

    synchronized void markFaultPaused(String regionId, String reason) throws IOException {
        reqRegion(regionId);
        String safeReason = (reason == null || reason.isBlank()) ? "UNSPECIFIED_FAULT" : reason.substring(0, Math.min(200, reason.length()));
        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "operational", RegionOperationalState.FAULT_PAUSED.name());
            p.setProperty(b + "fault_reason", safeReason);
        });
    }

    /** Clears FAULT_PAUSED on a settled state (transition=NONE) strictly AFTER world consistency/reapply verification passes. */
    synchronized boolean clearReconciledFault(String regionId, boolean worldVerified) throws IOException {
        reqRegion(regionId);
        if (!worldVerified) return false;
        if (operationalState(regionId) != RegionOperationalState.FAULT_PAUSED) return false;
        if (!"NONE".equals(transition(regionId))) return false;
        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "operational", RegionOperationalState.ACTIVE.name());
            p.remove(b + "fault_reason");
        });
        return true;
    }

    synchronized boolean pauseRegion(String regionId) throws IOException {
        reqRegion(regionId);
        if (operationalState(regionId) == RegionOperationalState.FAULT_PAUSED) return false;
        commit(p -> p.setProperty(base(regionId) + "operational", RegionOperationalState.PAUSED.name()));
        return true;
    }

    synchronized boolean resumeRegion(String regionId) throws IOException {
        reqRegion(regionId);
        if (operationalState(regionId) != RegionOperationalState.PAUSED) return false;
        commit(p -> p.setProperty(base(regionId) + "operational", RegionOperationalState.ACTIVE.name()));
        return true;
    }

    synchronized void pauseGlobal(boolean paused) throws IOException {
        commit(p -> p.setProperty("global.paused", Boolean.toString(paused)));
    }

    synchronized boolean recover(String regionId, boolean keepNew, boolean worldVerified) throws IOException {
        return recover(regionId, keepNew, worldVerified, true);
    }

    /**
     * Console recovery from FAULT_PAUSED / interrupted APPLYING:
     * - keepNew=false: aborts APPLYING/REQUESTED back to NONE in current state (requires verified rollback).
     * - keepNew=true: commits transitionTarget (requires verified critical anchors AND for RESTORED verified machines).
     */
    synchronized boolean recover(String regionId, boolean keepNew, boolean worldVerified, boolean machinesVerified) throws IOException {
        RegionDef r = reqRegion(regionId);
        if (!worldVerified) return false;
        RegionOperationalState op = operationalState(regionId);
        String tr = transition(regionId);
        if (op != RegionOperationalState.FAULT_PAUSED && !"APPLYING".equals(tr)) return false;

        if (keepNew) {
            Optional<RegionState> targetOpt = transitionTarget(regionId);
            if (targetOpt.isEmpty() || !state(regionId).canAdvanceDirectlyTo(targetOpt.get())) return false;
            RegionState target = targetOpt.get();
            if (target == RegionState.RESTORED && (!machinesVerified || !stageGoalsComplete(state, r, RegionState.REPAIRING))) {
                return false;
            }
            commit(p -> {
                String b = base(regionId);
                p.setProperty(b + "state", target.name());
                p.setProperty(b + "transition", "NONE");
                p.remove(b + "transition_target");
                p.setProperty(b + "operational", RegionOperationalState.ACTIVE.name());
                p.remove(b + "fault_reason");
                String nowIso = Instant.now().toString();
                if (target == RegionState.REPAIRING) p.setProperty(b + "investigated_at", nowIso);
                if (target == RegionState.RESTORED) {
                    p.setProperty(b + "restored_at", nowIso);
                    awardDistinguished(p, r);
                }
            });
            return true;
        } else {
            commit(p -> {
                String b = base(regionId);
                p.setProperty(b + "transition", "NONE");
                p.remove(b + "transition_target");
                p.setProperty(b + "operational", RegionOperationalState.ACTIVE.name());
                p.remove(b + "fault_reason");
            });
            return true;
        }
    }

    /**
     * Read-only ledger preflight validator executed STRICTLY BEFORE any rollback snapshot or world write.
     * Verifies:
     * 1. Ledger is open and not storage-faulted.
     * 2. In-memory ledger satisfies all schema=1 invariants (schema, fingerprint, transitions, contrib sums, pending tx).
     * 3. On-disk ledger file exists, parses cleanly, satisfies schema=1 invariants, and matches in-memory state/transition/op.
     * 4. Target rollback state and current transition/pending-donation state are consistent and legal.
     */
    synchronized boolean hasAnyLifecycleProgress(String regionId) {
        reqRegion(regionId);
        return !isTrulyUnstarted(state, regionId);
    }

    private static boolean isTrulyUnstarted(Properties p, String regionId) {
        String b = base(regionId);
        if (!RegionState.UNDISCOVERED.name().equals(p.getProperty(b + "state", RegionState.UNDISCOVERED.name()))) {
            return false;
        }
        if (!"NONE".equals(p.getProperty(b + "transition", "NONE"))) {
            return false;
        }
        for (String metaKey : List.of("transition_target", "discovered_at", "discovered_by",
                "investigated_at", "restored_at", "tx.id")) {
            String v = p.getProperty(b + metaKey);
            if (v != null && !v.isBlank()) return false;
        }
        for (String k : p.stringPropertyNames()) {
            if (!k.startsWith(b)) continue;
            String tail = k.substring(b.length());
            if (tail.startsWith("count.")) {
                if (!"0".equals(p.getProperty(k, "0").trim())) return false;
            } else if (tail.startsWith("contrib.") || tail.startsWith("event.")
                    || tail.startsWith("machine.") || tail.startsWith("receipt.")
                    || tail.startsWith("ration.") || tail.startsWith("degraded.")
                    || tail.startsWith("replay.")) {
                return false;
            }
        }
        return true;
    }

    synchronized LedgerRollbackPreflight validateRollbackPreflight(String regionId, RegionState targetState, boolean forRecoverOld) {
        if (closed || storageFault) {
            return new LedgerRollbackPreflight(false, "LEDGER_UNAVAILABLE_OR_FAULT", null, "UNKNOWN", Optional.empty(), Map.of(), false);
        }
        if (regionId == null || !plan.regionsById.containsKey(regionId)) {
            return new LedgerRollbackPreflight(false, "UNKNOWN_REGION:" + regionId, null, "UNKNOWN", Optional.empty(), Map.of(), false);
        }
        if (targetState == null) {
            return new LedgerRollbackPreflight(false, "INVALID_TARGET_STATE", null, "UNKNOWN", Optional.empty(), Map.of(), false);
        }
        try {
            validate(state);
        } catch (RuntimeException ex) {
            return new LedgerRollbackPreflight(false, "LEDGER_INVALID_IN_MEMORY:" + ex.getMessage(), null, "UNKNOWN", Optional.empty(), Map.of(), false);
        }

        // Cross-check on-disk ledger file (catches external deletion, corruption, schema change, or conflict)
        if (!Files.isRegularFile(path)) {
            return new LedgerRollbackPreflight(false, "LEDGER_FILE_MISSING", null, "UNKNOWN", Optional.empty(), Map.of(), false);
        }
        Properties onDisk = new Properties();
        try (var in = Files.newInputStream(path)) {
            onDisk.load(in);
            validate(onDisk);
        } catch (Exception ex) {
            return new LedgerRollbackPreflight(false, "LEDGER_INVALID_ON_DISK:" + ex.getMessage(), null, "UNKNOWN", Optional.empty(), Map.of(), false);
        }
        String b = base(regionId);
        if (!Objects.equals(onDisk.getProperty("schema"), Integer.toString(SCHEMA_VERSION))) {
            return new LedgerRollbackPreflight(false, "LEDGER_SCHEMA_MISMATCH:" + onDisk.getProperty("schema"), null, "UNKNOWN", Optional.empty(), Map.of(), false);
        }
        for (String key : List.of("state", "operational", "transition", "transition_target", "fingerprint")) {
            if (!Objects.equals(onDisk.getProperty(b + key), state.getProperty(b + key))) {
                return new LedgerRollbackPreflight(false, "LEDGER_DISK_MEMORY_CONFLICT:" + key, null, "UNKNOWN", Optional.empty(), Map.of(), false);
            }
        }

        RegionState current = state(regionId);
        RegionOperationalState op = operationalState(regionId);
        String tr = transition(regionId);
        Optional<RegionState> tt = transitionTarget(regionId);
        boolean unstartedClean = isTrulyUnstarted(state, regionId) && isTrulyUnstarted(onDisk, regionId);

        if (pendingDonation(regionId).isPresent()) {
            return new LedgerRollbackPreflight(false, "PENDING_DONATION_ACTIVE", current, tr, tt, Map.of(), false);
        }

        if (forRecoverOld) {
            if (op != RegionOperationalState.FAULT_PAUSED && !"APPLYING".equals(tr)) {
                return new LedgerRollbackPreflight(false, "NOT_IN_RECOVERABLE_STATE:op=" + op + ",tr=" + tr, current, tr, tt, Map.of(), false);
            }
            if (targetState != current) {
                return new LedgerRollbackPreflight(false, "RECOVER_OLD_TARGET_MISMATCH:expected=" + current + ",got=" + targetState, current, tr, tt, Map.of(), false);
            }
            if (!"NONE".equals(tr) && (tt.isEmpty() || !current.canAdvanceDirectlyTo(tt.get()))) {
                return new LedgerRollbackPreflight(false, "INVALID_TRANSITION_TARGET:" + tr + "->" + tt, current, tr, tt, Map.of(), false);
            }
        } else {
            if ("APPLYING".equals(tr)) {
                return new LedgerRollbackPreflight(false, "TRANSITION_APPLYING_USE_RECOVER_OLD", current, tr, tt, Map.of(), false);
            }
            if (targetState.order() > current.order()) {
                return new LedgerRollbackPreflight(false, "TARGET_STATE_AHEAD_OF_CURRENT:" + targetState + ">" + current, current, tr, tt, Map.of(), false);
            }
        }

        return new LedgerRollbackPreflight(true, "OK", current, tr, tt, degradedAnchors(regionId), unstartedClean);
    }

    synchronized boolean rollbackState(String regionId, RegionState targetState, boolean snapshotRestored) throws IOException {
        reqRegion(regionId);
        if (!snapshotRestored || targetState == null) return false;
        RegionState current = state(regionId);
        if (targetState.order() > current.order()) return false;
        if (pendingDonation(regionId).isPresent()) return false;
        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "state", targetState.name());
            p.setProperty(b + "transition", "NONE");
            p.remove(b + "transition_target");
            p.setProperty(b + "operational", RegionOperationalState.PAUSED.name());
            p.remove(b + "fault_reason");
            if (targetState.order() < RegionState.RESTORED.order()) {
                p.remove(b + "restored_at");
                p.keySet().removeIf(k -> k.toString().startsWith(b + "degraded."));
            }
            if (targetState == RegionState.UNDISCOVERED) {
                p.remove(b + "discovered_at");
                p.remove(b + "discovered_by");
                p.remove(b + "investigated_at");
                p.keySet().removeIf(k -> {
                    String s = k.toString();
                    return s.startsWith(b + "count.") || s.startsWith(b + "contrib.")
                            || s.startsWith(b + "event.") || s.startsWith(b + "machine.");
                });
            } else if (targetState == RegionState.INVESTIGATING) {
                p.remove(b + "investigated_at");
                RegionDef r = reqRegion(regionId);
                for (RegionGoal g : r.repairing().goals()) {
                    p.remove(b + "count." + g.key());
                    p.keySet().removeIf(k -> k.toString().startsWith(b + "contrib." + g.key() + ".")
                            || k.toString().startsWith(b + "machine." + g.key() + "."));
                }
            }
        });
        return true;
    }

    // ==================== Two-Phase Donations & Idempotent Event Credits ====================

    synchronized Optional<PendingDonation> reserveDonation(
            String regionId, String txId, String playerUuid, String playerName,
            String goalKey, int offered, int currentEra, IntPredicate chapterDone) throws IOException {
        RegionDef r = reqRegion(regionId);
        token(txId);
        String u = uuid(playerUuid);
        String pn = playerName(playerName);
        if (isBlocked(regionId) || offered < 1) return Optional.empty();
        if (hasEvent(regionId, txId)) return Optional.empty();
        if (!goalOpen(state, r, goalKey, currentEra, chapterDone)) return Optional.empty();
        RegionGoal g = r.findGoal(goalKey).orElse(null);
        if (g == null || !g.isDonation()) return Optional.empty();
        int remaining = g.target() - count(regionId, goalKey);
        if (remaining < 1) return Optional.empty();
        int amount = Math.min(offered, remaining);
        PendingDonation d = new PendingDonation(txId, regionId, u, pn, goalKey, amount);
        commit(p -> {
            String b = base(regionId);
            p.setProperty(b + "tx.id", txId);
            p.setProperty(b + "tx.player", u);
            p.setProperty(b + "tx.name", pn);
            p.setProperty(b + "tx.goal", goalKey);
            p.setProperty(b + "tx.amount", Integer.toString(amount));
        });
        return Optional.of(d);
    }

    synchronized boolean resolveDonation(String regionId, String txId, boolean debited) throws IOException {
        RegionDef r = reqRegion(regionId);
        Optional<PendingDonation> opt = pendingDonation(regionId);
        if (opt.isEmpty() || !opt.get().txId().equals(txId)) return false;
        PendingDonation d = opt.get();
        RegionGoal g = r.findGoal(d.goalKey()).orElseThrow();
        RegionState stage = r.stageOfGoal(d.goalKey()).orElseThrow();
        commit(p -> {
            String b = base(regionId);
            if (debited) {
                applyCredit(p, r, stage, g, d.playerUuid(), d.playerName(), d.txId(), d.amount());
            }
            for (String k : List.of("id", "player", "name", "goal", "amount")) {
                p.remove(b + "tx." + k);
            }
        });
        return true;
    }

    synchronized int credit(Credit credit, int currentEra, IntPredicate chapterDone) throws IOException {
        return creditBatch(List.of(credit), currentEra, chapterDone);
    }

    synchronized int creditBatch(List<Credit> credits, int currentEra, IntPredicate chapterDone) throws IOException {
        if (storageFault || closed || globalPaused() || credits == null || credits.isEmpty()) return 0;

        boolean anyEligible = false;
        for (Credit c : credits) {
            RegionDef r = plan.regionsById.get(c.regionId());
            if (r == null || isBlocked(c.regionId()) || c.amount() < 1) continue;
            RegionGoal g = r.findGoal(c.goalKey()).orElse(null);
            if (g == null || g.isDonation() || "sfplace".equals(g.kind())) continue;
            if (!goalOpen(state, r, g.key(), currentEra, chapterDone)) continue;
            if (hasEvent(c.regionId(), c.eventId())) continue;
            anyEligible = true;
            break;
        }
        if (!anyEligible) return 0;

        int[] total = {0};
        commit(p -> {
            for (Credit c : credits) {
                RegionDef r = plan.regionsById.get(c.regionId());
                if (r == null || c.amount() < 1) continue;
                String b = base(r.id());
                if (RegionOperationalState.valueOf(p.getProperty(b + "operational")).isBlocked()) continue;
                if (!"NONE".equals(p.getProperty(b + "transition", "NONE"))) continue;
                if (p.containsKey(b + "tx.id")) continue;
                RegionGoal g = r.findGoal(c.goalKey()).orElse(null);
                if (g == null || g.isDonation() || "sfplace".equals(g.kind())) continue;
                if (!goalOpen(p, r, g.key(), currentEra, chapterDone)) continue;
                String ek = b + "event." + token(c.eventId());
                if (p.containsKey(ek)) continue;
                int rem = g.target() - n(p, b + "count." + g.key());
                if (rem < 1) continue;
                int add = Math.min(c.amount(), rem);
                RegionState stage = r.stageOfGoal(g.key()).orElseThrow();
                applyCredit(p, r, stage, g, uuid(c.playerUuid()), playerName(c.playerName()), c.eventId(), add);
                total[0] += add;
            }
        });
        return total[0];
    }

    // ==================== sfplace Machine Slot & Readiness Tracking ====================

    synchronized int recordMachinePlacement(
            String regionId, String goalKey, String playerUuid, String playerName,
            String coordKey, int currentEra, IntPredicate chapterDone) throws IOException {
        return recordMachinePlacementDetailed(regionId, goalKey, playerUuid, playerName, coordKey, "", currentEra, chapterDone)
                .historicalCredited();
    }

    /**
     * Records a verified Slimefun machine placement for an sfplace goal.
     * - Enforces designated `install_slots` when configured on the goal.
     * - Distinguishes historical contribution (contrib/count) from current facility readiness (readyCount):
     *   - Re-installing at a previously BROKEN slot restores facility readiness (`activated=true`)
     *     so the goal can genuinely reach readyCount==target again!
     *   - Anti-farm: historical contribution is ONLY granted if total historical count < target,
     *     this coordinate has never been credited before, AND this player's active intact machines
     *     after activation exceed their existing historical contribution!
     */
    synchronized MachinePlacementResult recordMachinePlacementDetailed(
            String regionId, String goalKey, String playerUuid, String playerName,
            String coordKey, String sfItemId, int currentEra, IntPredicate chapterDone) throws IOException {
        RegionDef r = reqRegion(regionId);
        String u = uuid(playerUuid);
        String pn = playerName(playerName);
        String cleanCoord = token(coordKey);
        RegionGoal g = r.findGoal(goalKey).orElse(null);
        if (g == null || !"sfplace".equals(g.kind())) {
            return new MachinePlacementResult(false, 0, 0, 0, "NOT_SFPLACE");
        }
        int curReady = readyCount(state, r, g);
        if (isBlocked(regionId) || !goalOpen(state, r, goalKey, currentEra, chapterDone)) {
            return new MachinePlacementResult(false, 0, curReady, g.target(), "GOAL_CLOSED_OR_BLOCKED");
        }
        if (g.hasInstallSlots() && !g.matchesInstallSlotKey(cleanCoord)) {
            return new MachinePlacementResult(false, 0, curReady, g.target(), "OUTSIDE_INSTALL_SLOTS");
        }
        if (sfItemId != null && !sfItemId.isBlank() && !g.allowedMachineIds().contains(sfItemId.trim())) {
            return new MachinePlacementResult(false, 0, curReady, g.target(), "WRONG_MACHINE_ID");
        }

        String b = base(regionId);
        String machineKey = b + "machine." + goalKey + "." + cleanCoord;
        String currentVal = state.getProperty(machineKey, "");
        if (currentVal.startsWith("ACTIVE:")) {
            return new MachinePlacementResult(false, 0, curReady, g.target(), "ALREADY_ACTIVE");
        }

        String eventId = "sfplace-" + goalKey + "-" + cleanCoord;
        String cleanSf = (sfItemId == null || sfItemId.isBlank()) ? "" : ":" + token(sfItemId.trim());
        int existingContrib = contribution(regionId, goalKey, u);
        int activeByPlayerBefore = countActiveMachinesByPlayer(state, r, g, u);
        int activeByPlayerAfter = activeByPlayerBefore + 1;
        boolean eligibleForNewCredit = !state.containsKey(b + "event." + eventId)
                && n(state, b + "count." + goalKey) < g.target()
                && activeByPlayerAfter > existingContrib;

        int[] credited = {0};
        commit(p -> {
            p.setProperty(machineKey, "ACTIVE:" + u + cleanSf);
            RegionState stage = r.stageOfGoal(goalKey).orElseThrow();
            if (eligibleForNewCredit) {
                int rem = g.target() - n(p, b + "count." + goalKey);
                if (rem >= 1) {
                    applyCredit(p, r, stage, g, u, pn, eventId, 1);
                    credited[0] = 1;
                    return;
                }
            }
            // Even without extra historical credit (re-install after break), check if readiness now completes stage!
            maybeIssueStageReceipts(p, r, stage);
        });

        int newReady = readyCount(state, r, g);
        String reason = credited[0] > 0 ? "CREDITED_AND_ACTIVATED" : "REACTIVATED_NO_EXTRA_CREDIT";
        return new MachinePlacementResult(true, credited[0], newReady, g.target(), reason);
    }

    /** Marks a tracked sfplace machine coordinate as BROKEN across all goals in regionId. */
    synchronized boolean markMachineBroken(String regionId, String coordKey) throws IOException {
        return markMachineBroken(regionId, null, coordKey);
    }

    /**
     * Marks a tracked sfplace machine coordinate as BROKEN.
     * Preserves historical player contribution (`contrib.*` and `count.*`), drops current facility
     * readiness (`readyCount`), and cancels any pending `REQUESTED` transition whose stage is no longer ready!
     */
    synchronized boolean markMachineBroken(String regionId, String goalKeyOrNull, String coordKey) throws IOException {
        if (!plan.regionsById.containsKey(regionId) || storageFault || closed) return false;
        RegionDef r = reqRegion(regionId);
        String cleanCoord = token(coordKey);
        String b = base(regionId);
        List<String> matches = new ArrayList<>();
        for (String k : state.stringPropertyNames()) {
            if (!k.startsWith(b + "machine.")) continue;
            if (!k.endsWith("." + cleanCoord)) continue;
            if (goalKeyOrNull != null && !goalKeyOrNull.isBlank() && !k.equals(b + "machine." + goalKeyOrNull + "." + cleanCoord)) {
                continue;
            }
            if (state.getProperty(k, "").startsWith("ACTIVE:")) {
                matches.add(k);
            }
        }
        if (matches.isEmpty()) return false;
        commit(p -> {
            for (String k : matches) {
                String val = p.getProperty(k, "");
                p.setProperty(k, "BROKEN:" + val.substring("ACTIVE:".length()));
            }
            // If a REQUESTED transition depended on stage readiness that just dropped, cancel REQUESTED -> NONE!
            if ("REQUESTED".equals(p.getProperty(b + "transition", "NONE"))) {
                String tt = p.getProperty(b + "transition_target", "");
                RegionState curState = RegionState.valueOf(p.getProperty(b + "state"));
                if ((RegionState.RESTORED.name().equals(tt) && !stageGoalsComplete(p, r, RegionState.REPAIRING))
                        || (RegionState.REPAIRING.name().equals(tt) && !stageGoalsComplete(p, r, RegionState.INVESTIGATING))
                        || (curState == RegionState.REPAIRING && RegionState.RESTORED.name().equals(tt) && !stageGoalsComplete(p, r, RegionState.REPAIRING))) {
                    p.setProperty(b + "transition", "NONE");
                    p.remove(b + "transition_target");
                }
            }
        });
        return true;
    }

    private int countActiveMachinesByPlayer(Properties p, RegionDef r, RegionGoal g, String playerUuid) {
        String prefix = base(r.id()) + "machine." + g.key() + ".";
        String exactOld = "ACTIVE:" + playerUuid;
        String withIdPrefix = "ACTIVE:" + playerUuid + ":";
        int c = 0;
        for (String k : p.stringPropertyNames()) {
            if (!k.startsWith(prefix)) continue;
            String coord = k.substring(prefix.length());
            if (g.hasInstallSlots() && !g.matchesInstallSlotKey(coord)) continue;
            String val = p.getProperty(k, "");
            if (exactOld.equals(val) || val.startsWith(withIdPrefix)) c++;
        }
        return c;
    }

    private void applyCredit(Properties p, RegionDef r, RegionState stage, RegionGoal g, String u, String pn, String eventId, int amount) {
        String b = base(r.id());
        String cntKey = b + "count." + g.key();
        String conKey = b + "contrib." + g.key() + "." + u;
        p.setProperty(cntKey, Integer.toString(n(p, cntKey) + amount));
        p.setProperty(conKey, Integer.toString(n(p, conKey) + amount));
        p.setProperty("name." + u, pn);
        p.setProperty(b + "event." + token(eventId), "1");
        maybeIssueStageReceipts(p, r, stage);
    }

    private void maybeIssueStageReceipts(Properties p, RegionDef r, RegionState stage) {
        if (stageGoalsComplete(p, r, stage)) {
            String b = base(r.id());
            StageSpec spec = r.stageSpec(stage);
            String receiptKey = stage == RegionState.INVESTIGATING ? RECEIPT_INVESTIGATING : RECEIPT_REPAIRING;
            if (spec.milestoneReward().hasDeliverableItems()) {
                for (String pid : stageParticipants(p, r, stage)) {
                    if (stageScore(p, r, stage, pid) >= spec.minScore() - 1e-8) {
                        String rk = b + "receipt." + receiptKey + "." + pid;
                        if (!p.containsKey(rk)) {
                            p.setProperty(rk, "AVAILABLE");
                        }
                    }
                }
            }
        }
    }

    private void awardDistinguished(Properties p, RegionDef r) {
        String b = base(r.id());
        HonorSpec h = r.honors();
        List<ContributorRank> ranks = rankings(p, r);
        List<ContributorRank> eligible = ranks.stream()
                .filter(c -> c.totalScore() >= h.distinguishedMinScore() - 1e-8
                        && c.contributedGoals() >= h.distinguishedMinGoals())
                .toList();
        if (eligible.isEmpty()) return;
        double cutoff = eligible.size() > h.distinguishedMaxCount()
                ? eligible.get(h.distinguishedMaxCount() - 1).totalScore()
                : -1.0;
        for (ContributorRank c : eligible) {
            if (c.totalScore() >= cutoff - 1e-8) {
                p.setProperty(b + "distinguished." + c.playerUuid(), "1");
                if (h.distinguishedReward().hasDeliverableItems()) {
                    String rk = b + "receipt." + RECEIPT_DISTINGUISHED + "." + c.playerUuid();
                    if (!p.containsKey(rk)) {
                        p.setProperty(rk, "AVAILABLE");
                    }
                }
            }
        }
    }

    // ==================== Independent Reward Receipts ====================

    synchronized String receipt(String regionId, String receiptKey, String playerUuid) {
        reqRegion(regionId);
        return state.getProperty(base(regionId) + "receipt." + token(receiptKey) + "." + uuid(playerUuid), "NONE");
    }

    synchronized List<String> availableReceipts(String regionId, String playerUuid) {
        reqRegion(regionId);
        String u = uuid(playerUuid);
        String prefix = base(regionId) + "receipt.";
        String suffix = "." + u;
        List<String> out = new ArrayList<>();
        for (String k : state.stringPropertyNames()) {
            if (k.startsWith(prefix) && k.endsWith(suffix) && "AVAILABLE".equals(state.getProperty(k))) {
                out.add(k.substring(prefix.length(), k.length() - suffix.length()));
            }
        }
        Collections.sort(out);
        return List.copyOf(out);
    }

    synchronized boolean beginClaim(String regionId, String receiptKey, String playerUuid) throws IOException {
        RegionDef r = reqRegion(regionId);
        if (storageFault || closed || globalPaused() || operationalState(regionId).isBlocked()) {
            return false;
        }
        String u = uuid(playerUuid);
        String rk = token(receiptKey);
        if (!"AVAILABLE".equals(receipt(regionId, rk, u))) return false;
        // Prevent place->break->claim exploit before RESTORED when required sfplace facilities are no longer ready
        if (RECEIPT_REPAIRING.equals(rk) && state(regionId) == RegionState.REPAIRING
                && !stageGoalsComplete(state, r, RegionState.REPAIRING)) {
            return false;
        }
        commit(p -> p.setProperty(base(regionId) + "receipt." + rk + "." + u, "IN_FLIGHT"));
        return true;
    }

    synchronized boolean resolveClaim(String regionId, String receiptKey, String playerUuid, boolean delivered) throws IOException {
        reqRegion(regionId);
        String u = uuid(playerUuid);
        String rk = token(receiptKey);
        if (!"IN_FLIGHT".equals(receipt(regionId, rk, u))) return false;
        commit(p -> p.setProperty(base(regionId) + "receipt." + rk + "." + u, delivered ? "DONE" : "AVAILABLE"));
        return true;
    }

    // ==================== Crash-Safe Daily Public Supply + Historical Pruning ====================

    synchronized String dailySupplyStatus(String regionId, String dayKey, String playerUuid) {
        reqRegion(regionId);
        return state.getProperty(base(regionId) + "ration." + dayKey(dayKey) + "." + uuid(playerUuid), "NONE");
    }

    synchronized boolean beginDailySupply(String regionId, String dayKey, String playerUuid) throws IOException {
        RegionDef r = reqRegion(regionId);
        if (!r.restoredFeatures().dailySupply().enabled()) return false;
        if (storageFault || closed || globalPaused() || operationalState(regionId).isBlocked()) return false;
        if (state(regionId) != RegionState.RESTORED) return false;
        String d = dayKey(dayKey);
        String u = uuid(playerUuid);
        String key = base(regionId) + "ration." + d + "." + u;
        if (state.containsKey(key)) return false;
        commit(p -> p.setProperty(key, "IN_FLIGHT"));
        return true;
    }

    synchronized boolean resolveDailySupply(String regionId, String dayKey, String playerUuid, boolean delivered) throws IOException {
        reqRegion(regionId);
        String d = dayKey(dayKey);
        String u = uuid(playerUuid);
        String key = base(regionId) + "ration." + d + "." + u;
        if (!"IN_FLIGHT".equals(state.getProperty(key))) return false;
        commit(p -> {
            if (delivered) p.setProperty(key, "DONE");
            else p.remove(key);
        });
        return true;
    }

    /**
     * Prunes ONLY historical SETTLED (`DONE`) daily supply records older than `retentionDays`
     * relative to `currentBeijingDate`.
     *
     * STRICT GUARANTEES:
     * - NEVER prunes `IN_FLIGHT` daily supply stamps (unresolved transactions).
     * - NEVER prunes current-day or within-retention-window records.
     * - NEVER prunes pending donation transactions (`tx.*`), reward receipts (`receipt.*`),
     *   permanent player contributions (`contrib.*`, `count.*`, `name.*`, `distinguished.*`),
     *   story replay stamps (`replay.*`), idempotency events (`event.*`), or machine trackers (`machine.*`).
     * - Performs zero disk writes when nothing is eligible for pruning.
     */
    synchronized int pruneSettledDailySupply(LocalDate currentBeijingDate, int retentionDays) throws IOException {
        Objects.requireNonNull(currentBeijingDate, "currentBeijingDate");
        if (retentionDays < 1) throw new IllegalArgumentException("retentionDays must be >= 1");
        if (storageFault || closed) return 0;

        LocalDate cutoff = currentBeijingDate.minusDays(retentionDays);
        List<String> toRemove = new ArrayList<>();
        for (String k : state.stringPropertyNames()) {
            int marker = k.indexOf(".ration.");
            if (!k.startsWith("region.") || marker < 0) continue;
            if (!"DONE".equals(state.getProperty(k))) continue; // STRICT: NEVER remove IN_FLIGHT!
            String tail = k.substring(marker + ".ration.".length());
            int dot = tail.indexOf('.');
            if (dot <= 0) continue;
            String dayStr = tail.substring(0, dot);
            try {
                LocalDate recordDay = LocalDate.parse(dayStr);
                if (recordDay.isBefore(cutoff)) {
                    toRemove.add(k);
                }
            } catch (RuntimeException ignored) {
                // Malformed keys are caught by validate(); never blindly delete
            }
        }
        if (toRemove.isEmpty()) return 0;
        commit(p -> {
            for (String k : toRemove) p.remove(k);
        });
        return toRemove.size();
    }

    // ==================== Latecomer Personal Story Replay (Zero Shared Reward Duplication) ====================

    synchronized boolean hasReplayedStory(String regionId, String playerUuid) {
        reqRegion(regionId);
        return "DONE".equals(state.getProperty(base(regionId) + "replay." + uuid(playerUuid)));
    }

    synchronized boolean recordStoryReplay(String regionId, String playerUuid, String playerName) throws IOException {
        RegionDef r = reqRegion(regionId);
        if (!r.storyReplay().enabled()) return false;
        if (storageFault || closed || globalPaused() || operationalState(regionId).isBlocked()) return false;
        if (state(regionId) == RegionState.UNDISCOVERED) return false;
        String u = uuid(playerUuid);
        String pn = playerName(playerName);
        String key = base(regionId) + "replay." + u;
        if ("DONE".equals(state.getProperty(key))) return false;
        commit(p -> {
            p.setProperty(key, "DONE");
            p.setProperty("name." + u, pn);
        });
        return true;
    }

    synchronized Map<String, String> degradedAnchors(String regionId) {
        reqRegion(regionId);
        String prefix = base(regionId) + "degraded.";
        Map<String, String> out = new LinkedHashMap<>();
        for (String k : state.stringPropertyNames()) {
            if (k.startsWith(prefix)) out.put(k.substring(prefix.length()), state.getProperty(k));
        }
        return Collections.unmodifiableMap(out);
    }

    // ==================== Invariant Validation & Durable Atomic Commit ====================

    private void validate(Properties p) {
        if (!Integer.toString(SCHEMA_VERSION).equals(p.getProperty("schema"))) {
            throw new IllegalStateException("schema mismatch: " + p.getProperty("schema"));
        }
        if (!Set.of("true", "false").contains(p.getProperty("global.paused", "false"))) {
            throw new IllegalStateException("invalid global.paused");
        }

        for (RegionDef r : plan.regions) {
            String b = base(r.id());
            String rawState = p.getProperty(b + "state");
            if (rawState == null) throw new IllegalStateException("missing state for region " + r.id());
            RegionState st = RegionState.valueOf(rawState);

            String rawOp = p.getProperty(b + "operational");
            if (rawOp == null) throw new IllegalStateException("missing operational state for region " + r.id());
            RegionOperationalState.valueOf(rawOp);

            String tr = p.getProperty(b + "transition", "NONE");
            if (!Set.of("NONE", "REQUESTED", "APPLYING").contains(tr)) {
                throw new IllegalStateException("invalid transition " + tr + " for region " + r.id());
            }
            RegionState ttState = null;
            if (!"NONE".equals(tr)) {
                String tt = p.getProperty(b + "transition_target");
                if (tt == null || !st.canAdvanceDirectlyTo(RegionState.valueOf(tt))) {
                    throw new IllegalStateException("invalid transition_target " + tt + " from " + st + " for region " + r.id());
                }
                ttState = RegionState.valueOf(tt);
            }

            // Per-region extended structural fingerprint drift check (fail-closed!)
            String fp = p.getProperty(b + "fingerprint");
            if (!r.fingerprint().equals(fp)) {
                throw new IllegalStateException("region definition fingerprint drift for " + r.id()
                        + " (stored=" + fp + ", config=" + r.fingerprint() + ")");
            }

            Map<String, Integer> sums = new HashMap<>();
            String contribPrefix = b + "contrib.";
            String rationPrefix = b + "ration.";
            for (String k : p.stringPropertyNames()) {
                if (k.startsWith(contribPrefix)) {
                    String tail = k.substring(contribPrefix.length());
                    int dot = tail.indexOf('.');
                    if (dot < 0) throw new IllegalStateException("malformed contrib key " + k);
                    String gk = tail.substring(0, dot);
                    if (r.findGoal(gk).isEmpty()) throw new IllegalStateException("unknown goal in contrib " + k);
                    uuid(tail.substring(dot + 1));
                    int q = n(p, k);
                    if (q < 1) throw new IllegalStateException("non-positive contrib " + k);
                    sums.merge(gk, q, Math::addExact);
                } else if (k.startsWith(b + "receipt.")) {
                    String v = p.getProperty(k);
                    if (!Set.of("AVAILABLE", "IN_FLIGHT", "DONE").contains(v)) {
                        throw new IllegalStateException("invalid receipt status " + k + "=" + v);
                    }
                } else if (k.startsWith(rationPrefix)) {
                    String tail = k.substring(rationPrefix.length());
                    int dot = tail.indexOf('.');
                    if (dot <= 0) throw new IllegalStateException("malformed ration key " + k);
                    dayKey(tail.substring(0, dot));
                    uuid(tail.substring(dot + 1));
                    String v = p.getProperty(k);
                    if (!Set.of("IN_FLIGHT", "DONE").contains(v)) {
                        throw new IllegalStateException("invalid ration status " + k + "=" + v);
                    }
                }
            }

            for (RegionGoal g : r.investigating().goals()) {
                int x = n(p, b + "count." + g.key());
                if (x < 0 || x > g.target()) throw new IllegalStateException("out of bounds count " + r.id() + "." + g.key());
                if (x != sums.getOrDefault(g.key(), 0)) throw new IllegalStateException("contrib sum mismatch " + r.id() + "." + g.key());
                if (st == RegionState.UNDISCOVERED && x != 0) throw new IllegalStateException("undiscovered region has progress " + r.id());
                if (st.order() >= RegionState.REPAIRING.order() && x != g.target()) {
                    throw new IllegalStateException("stage investigating incomplete in state " + st + " for " + r.id());
                }
            }
            for (RegionGoal g : r.repairing().goals()) {
                int x = n(p, b + "count." + g.key());
                if (x < 0 || x > g.target()) throw new IllegalStateException("out of bounds count " + r.id() + "." + g.key());
                if (x != sums.getOrDefault(g.key(), 0)) throw new IllegalStateException("contrib sum mismatch " + r.id() + "." + g.key());
                if (st.order() < RegionState.REPAIRING.order() && x != 0) {
                    throw new IllegalStateException("locked repairing goal has progress in state " + st + " for " + r.id());
                }
                if (st == RegionState.RESTORED && x != g.target()) {
                    throw new IllegalStateException("stage repairing incomplete in RESTORED for " + r.id());
                }
            }

            // A REQUESTED transition to RESTORED MUST have all repairing sfplace facilities ready
            if ("REQUESTED".equals(tr) && ttState == RegionState.RESTORED && !stageGoalsComplete(p, r, RegionState.REPAIRING)) {
                throw new IllegalStateException("REQUESTED->RESTORED with unready repairing facilities in " + r.id());
            }

            pendingDonation(p, r.id()).ifPresent(d -> {
                RegionGoal g = r.findGoal(d.goalKey()).orElse(null);
                RegionState gStage = r.stageOfGoal(d.goalKey()).orElse(null);
                if (g == null || !g.isDonation() || gStage != st || !"NONE".equals(tr)
                        || d.amount() < 1 || d.amount() > g.target() - n(p, b + "count." + g.key())) {
                    throw new IllegalStateException("invalid pending donation in region " + r.id());
                }
            });
        }
    }

    private void persist(Properties p) throws IOException {
        validate(p);
        Path tmp = Files.createTempFile(path.getParent(), path.getFileName() + ".", ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
                p.store(out, "Wasteland regions ledger v1");
                out.getFD().sync();
            }
            Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING);
            try (FileChannel dir = FileChannel.open(path.getParent(), READ)) {
                dir.force(true);
            } catch (AccessDeniedException | UnsupportedOperationException ignored) {
                // Windows directories do not support FileChannel.open(..., READ)
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void commit(Consumer<Properties> action) throws IOException {
        if (closed || storageFault) throw new IllegalStateException("region ledger unavailable");
        Properties next = new Properties();
        next.putAll(state);
        action.accept(next);
        try {
            persist(next);
        } catch (IOException e) {
            storageFault = true;
            throw e;
        }
        state = next;
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            try {
                lock.release();
            } finally {
                channel.close();
            }
        }
    }
}
