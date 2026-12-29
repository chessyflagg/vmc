package io.wasteland.progression.season;

import io.wasteland.progression.season.CompensationLedger.CompensationEntry;
import io.wasteland.progression.season.LegacyFormatReader.*;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Four-phase fail-closed migration service + read-only dry-run preview.
 * Key invariants:
 * - dryRunPreview() is 100% read-only (writes ZERO files, mutates ZERO legacy data, sends ZERO rewards)
 * - Unresolved incomplete-chapter airdrop contributions (>0) explicitly flag decisionRequired and REFUSE guessing
 * - Legacy campaign-v3.properties and p2a-rewards.ledger are permanently read-only with continuous SHA-256 verification
 * - RegionLedger (regions-v1.properties) is checked clean at FREEZE and its freeze-snapshot hash is archived,
 *   but it remains an ACTIVE writable ledger after RESUME so legitimate region gameplay continues uninterrupted!
 */
public final class SeasonMigrationService {
    public static final String MANIFEST_HEADER = "P3-MIGRATION-MANIFEST|1";
    public static final String POINTER_HEADER = "P3-ACTIVE-SEASON-POINTER|1";

    public enum MigrationPhase { NOT_STARTED, FROZEN, SETTLED, COMMITTED, RESUMED }

    public enum CrashPoint {
        NONE,
        AFTER_FREEZE,
        AFTER_SETTLE,
        AFTER_OVERLAY_CREATED,
        BEFORE_POINTER_SWAP,
        AFTER_POINTER_SWAP_BEFORE_RESUME
    }

    public record CompensationPolicy(
            String policyVersion,
            Map<String, Integer> completedChapterMemorialItems,
            Map<String, Integer> nonMaterialUnitXpBottle) {}

    public record DryRunReport(
            boolean readyToFreeze,
            boolean airdropDecisionRequired,
            List<String> blockers,
            Map<String, Integer> ambiguousAirdropGoals,
            String legacyCampaignSha256,
            String legacyP2aSha256,
            String regionFreezeSnapshotSha256,
            Set<Integer> completedChapters,
            Set<Integer> incompleteChapters,
            List<CompensationEntry> plannedCompensations,
            Map<String, Integer> totalPlannedItems) {}

    private final Path workDir;
    private final Path campaignTsvFile;
    private final Path legacyCampaignFile;
    private final Path legacyP2aFile;
    private final Path regionLedgerFile;
    private final String migrationId;
    private final String targetSeasonId;

    public SeasonMigrationService(Path workDir, Path campaignTsvFile, Path legacyCampaignFile,
                                  Path legacyP2aFile, Path regionLedgerFile,
                                  String migrationId, String targetSeasonId) {
        this.workDir = Objects.requireNonNull(workDir).toAbsolutePath().normalize();
        this.campaignTsvFile = Objects.requireNonNull(campaignTsvFile);
        this.legacyCampaignFile = Objects.requireNonNull(legacyCampaignFile);
        this.legacyP2aFile = legacyP2aFile;
        this.regionLedgerFile = regionLedgerFile;
        if (migrationId == null || !migrationId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("invalid migrationId");
        }
        if (targetSeasonId == null || !targetSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("invalid targetSeasonId");
        }
        this.migrationId = migrationId;
        this.targetSeasonId = targetSeasonId;
    }

    private Path safeWorkFile(String name) {
        Path p = workDir.resolve(name).toAbsolutePath().normalize();
        if (!p.getParent().equals(workDir)) {
            throw new IllegalArgumentException("path escapes workDir: " + name);
        }
        return p;
    }

    public Path manifestPath() { return safeWorkFile("migration-" + migrationId + ".manifest"); }
    public Path compensationPath() { return safeWorkFile("compensation-" + migrationId + ".ledger"); }
    public Path overlayPath() { return safeWorkFile("legacy-claim-overlay-v1.ledger"); }
    public Path newSeasonPath() { return safeWorkFile("season-" + targetSeasonId + "-v1.ledger"); }
    public Path activePointerPath() { return safeWorkFile("active-season.pointer"); }

    public MigrationPhase currentPhase() throws IOException {
        if (Files.exists(activePointerPath())) {
            try (DurableCanonicalStore s = DurableCanonicalStore.openExisting(activePointerPath())) {
                TreeMap<String, String> ptr = CanonicalKV.decode(POINTER_HEADER, s.currentBody());
                if ("RESUMED".equals(ptr.get("status")) && targetSeasonId.equals(ptr.get("seasonId"))) {
                    return MigrationPhase.RESUMED;
                }
                if ("COMMITTED".equals(ptr.get("status")) && targetSeasonId.equals(ptr.get("seasonId"))) {
                    return MigrationPhase.COMMITTED;
                }
            }
        }
        if (Files.exists(compensationPath()) && Files.exists(manifestPath())) return MigrationPhase.SETTLED;
        if (Files.exists(manifestPath())) return MigrationPhase.FROZEN;
        return MigrationPhase.NOT_STARTED;
    }

    /**
     * Pure read-only dry-run preview against real P2 file formats.
     * Writes ZERO files, modifies ZERO legacy data, sends ZERO rewards.
     */
    public DryRunReport dryRunPreview(CompensationPolicy policy) throws IOException {
        LegacyCampaignPlan plan = LegacyFormatReader.readCampaignPlan(campaignTsvFile);
        LegacyCampaignSnapshot camp = LegacyFormatReader.readCampaignLedger(legacyCampaignFile, plan);
        LegacyP2aSnapshot p2a = LegacyFormatReader.readP2aReceiptLedger(legacyP2aFile);
        LegacyRegionSnapshot reg = LegacyFormatReader.readRegionLedger(regionLedgerFile);

        List<String> blockers = collectFreezeBlockers(camp, p2a, reg);
        boolean airdropAmbiguous = !camp.incompleteAirdropCounts().isEmpty();
        List<CompensationEntry> entries = airdropAmbiguous ? List.of() : computeCompensationEntries(plan, camp, policy);
        TreeMap<String, Integer> totals = new TreeMap<>();
        for (CompensationEntry e : entries) {
            for (var item : e.items().entrySet()) totals.merge(item.getKey(), item.getValue(), Integer::sum);
        }

        return new DryRunReport(
                blockers.isEmpty() && !airdropAmbiguous,
                airdropAmbiguous,
                List.copyOf(blockers),
                camp.incompleteAirdropCounts(),
                camp.sha256(),
                p2a.sha256(),
                reg.sha256(),
                camp.completedChapters(),
                camp.incompleteChapters(),
                entries,
                Collections.unmodifiableMap(totals));
    }

    public void freeze(CrashPoint crash) throws IOException { freezeInternal(crash,null); }
    public void freeze(CrashPoint crash, ApprovedSeasonRewardCatalog catalog) throws IOException {
        Objects.requireNonNull(catalog,"catalog");
        if(!targetSeasonId.equals(catalog.seasonId()))throw new IllegalArgumentException("catalog season mismatch");
        freezeInternal(crash,catalog);
    }
    private void freezeInternal(CrashPoint crash, ApprovedSeasonRewardCatalog catalog) throws IOException {
        String rewardSha=catalog==null?null:catalog.catalogSha256();
        LegacyCampaignPlan plan = LegacyFormatReader.readCampaignPlan(campaignTsvFile);
        LegacyCampaignSnapshot camp = LegacyFormatReader.readCampaignLedger(legacyCampaignFile, plan);
        LegacyP2aSnapshot p2a = LegacyFormatReader.readP2aReceiptLedger(legacyP2aFile);
        LegacyRegionSnapshot reg = LegacyFormatReader.readRegionLedger(regionLedgerFile);

        List<String> blockers = collectFreezeBlockers(camp, p2a, reg);
        if (!blockers.isEmpty()) {
            throw new IllegalStateException("FREEZE_BLOCKED: " + String.join("; ", blockers));
        }

        if (Files.exists(manifestPath())) {
            try (DurableCanonicalStore s = DurableCanonicalStore.openExisting(manifestPath())) {
                TreeMap<String, String> existing = CanonicalKV.decode(MANIFEST_HEADER, s.currentBody());
                if (!camp.sha256().equals(existing.get("legacy.campaign.sha256"))
                        || !p2a.sha256().equals(existing.get("legacy.p2a.sha256"))
                        || !Objects.equals(rewardSha,existing.get("reward.catalog.sha256"))) {
                    throw new IllegalStateException("FREEZE_DRIFT: frozen legacy archive modified");
                }
            }
        } else {
            TreeMap<String, String> m = new TreeMap<>();
            m.put("migrationId", migrationId);
            m.put("targetSeasonId", targetSeasonId);
            m.put("legacy.campaign.sha256", camp.sha256());
            m.put("legacy.p2a.sha256", p2a.sha256());
            // Archived for audit/backup only; active regions-v1.properties remains writable after RESUME
            m.put("legacy.region.freeze_snapshot.sha256", reg.sha256());
            m.put("legacy.fingerprint", camp.fingerprint());
            if(rewardSha!=null){m.put("reward.catalog.sha256",rewardSha);m.put("reward.catalog.seasonId",targetSeasonId);}
            try (DurableCanonicalStore s = DurableCanonicalStore.createNew(manifestPath(), CanonicalKV.encode(MANIFEST_HEADER, m))) {
                // atomically flushed
            }
        }
        if (crash == CrashPoint.AFTER_FREEZE) throw new IOException("SIMULATED_CRASH:AFTER_FREEZE");
    }

    public String settle(CompensationPolicy policy, CrashPoint crash) throws IOException {
        TreeMap<String, String> manifest;
        try (DurableCanonicalStore s = DurableCanonicalStore.openExisting(manifestPath())) {
            manifest = CanonicalKV.decode(MANIFEST_HEADER, s.currentBody());
        }
        verifyImmutableLegacyArchives(manifest);

        LegacyCampaignPlan plan = LegacyFormatReader.readCampaignPlan(campaignTsvFile);
        LegacyCampaignSnapshot camp = LegacyFormatReader.readCampaignLedger(legacyCampaignFile, plan);
        if (!camp.incompleteAirdropCounts().isEmpty()) {
            throw new IllegalStateException("DECISION_REQUIRED:AIRDROP_SOURCE_AMBIGUOUS:" + camp.incompleteAirdropCounts());
        }

        List<CompensationEntry> entries = computeCompensationEntries(plan, camp, policy);
        String canonicalBody = CompensationLedger.buildCanonicalBody(
                migrationId, policy.policyVersion(), manifest.get("legacy.campaign.sha256"), entries);

        if (Files.exists(compensationPath())) {
            try (DurableCanonicalStore existing = DurableCanonicalStore.openExisting(compensationPath())) {
                if (!existing.currentBody().equals(canonicalBody)) {
                    throw new IllegalStateException("SETTLE_CONFLICT: existing compensation differs");
                }
            }
        } else {
            try (DurableCanonicalStore created = DurableCanonicalStore.createNew(compensationPath(), canonicalBody)) {
                // atomically persisted
            }
        }
        if (crash == CrashPoint.AFTER_SETTLE) throw new IOException("SIMULATED_CRASH:AFTER_SETTLE");
        return DurableCanonicalStore.sha256File(compensationPath());
    }

    public void commit(FrozenChapterRules c1Rules, CrashPoint crash) throws IOException {commitInternal(c1Rules,crash,null);}
    public void commit(FrozenChapterRules c1Rules,CrashPoint crash,ApprovedSeasonRewardCatalog catalog)throws IOException{
        Objects.requireNonNull(catalog,"catalog");
        if(!targetSeasonId.equals(catalog.seasonId()))throw new IllegalArgumentException("catalog season mismatch");
        if(c1Rules.rewardOverlay()==null){
            var e=catalog.chapter(1);
            if(!c1Rules.gameplayBindingHash().equals(e.gameplayBindingHash()))throw new IllegalArgumentException("C1 binding mismatch");
            c1Rules=c1Rules.withRewardOverlay(ChapterRewardOverlay.bind(c1Rules,e.canonicalOverlayJson()));
        }
        catalog.verifyFrozenChapter(c1Rules);
        commitInternal(c1Rules,crash,catalog);
    }
    private void commitInternal(FrozenChapterRules c1Rules,CrashPoint crash,ApprovedSeasonRewardCatalog catalog)throws IOException{
        String rewardSha=catalog==null?null:catalog.catalogSha256();
        if (!targetSeasonId.equals(c1Rules.seasonId())) {
            throw new IllegalStateException("COMMIT_BLOCKED: c1Rules seasonId mismatch");
        }
        TreeMap<String, String> manifest;
        try (DurableCanonicalStore s = DurableCanonicalStore.openExisting(manifestPath())) {
            manifest = CanonicalKV.decode(MANIFEST_HEADER, s.currentBody());
        }
        if (!migrationId.equals(manifest.get("migrationId")) || !targetSeasonId.equals(manifest.get("targetSeasonId"))) {
            throw new IllegalStateException("COMMIT_BLOCKED: manifest identity mismatch");
        }
        if(!Objects.equals(rewardSha,manifest.get("reward.catalog.sha256")))throw new IllegalStateException("COMMIT_BLOCKED: reward catalog hash mismatch");
        verifyImmutableLegacyArchives(manifest);
        if (!Files.exists(compensationPath())) throw new IllegalStateException("COMMIT_BLOCKED: compensation missing");

        String campSha = manifest.get("legacy.campaign.sha256");
        String p2aSha = manifest.get("legacy.p2a.sha256");
        String compEntriesSha;
        try (CompensationLedger cl = CompensationLedger.openExisting(compensationPath())) {
            if (!migrationId.equals(cl.migrationId()) || !campSha.equals(cl.sourceCampaignSha256())) {
                throw new IllegalStateException("COMMIT_BLOCKED: compensation identity/source hash mismatch");
            }
            compEntriesSha = cl.entriesSha256();
        }

        // If active-season.pointer ALREADY exists, NEVER create/recreate any missing artifact (strict verify only!)
        if (Files.exists(activePointerPath())) {
            try (DurableCanonicalStore ps = DurableCanonicalStore.openExisting(activePointerPath())) {
                TreeMap<String, String> ptr = CanonicalKV.decode(POINTER_HEADER, ps.currentBody());
                if (!migrationId.equals(ptr.get("migrationId")) || !targetSeasonId.equals(ptr.get("seasonId"))
                        || !campSha.equals(ptr.get("legacy.campaign.sha256"))
                        || !p2aSha.equals(ptr.get("legacy.p2a.sha256"))
                        || !compEntriesSha.equals(ptr.get("compensation.entries.sha256"))
                        || !Objects.equals(rewardSha,ptr.get("reward.catalog.sha256"))) {
                    throw new IllegalStateException("COMMIT_CONFLICT: existing active-season.pointer identity/hash mismatch");
                }
            }
            // Must already exist and match identity (missing overlay or season fails closed!)
            try (LegacyClaimOverlay ov = LegacyClaimOverlay.openExisting(overlayPath(), migrationId, targetSeasonId, campSha, p2aSha)) {
                // verified existing overlay
            }
            try (SeasonLedger sl = SeasonLedger.openExisting(newSeasonPath(), targetSeasonId)) {
                if (!sl.frozenRules(c1Rules.chapterId()).orElseThrow().effectiveBindingHash().equals(c1Rules.effectiveBindingHash())) {
                    throw new IllegalStateException("COMMIT_CONFLICT: existing C1 effectiveBindingHash differs");
                }
            }
            if (crash == CrashPoint.AFTER_POINTER_SWAP_BEFORE_RESUME) {
                throw new IOException("SIMULATED_CRASH:AFTER_POINTER_SWAP_BEFORE_RESUME");
            }
            return;
        }

        // Uncommitted path: first-time creation of overlay (or verify if created before prior crash)
        if (Files.exists(overlayPath())) {
            try (LegacyClaimOverlay ov = LegacyClaimOverlay.openExisting(overlayPath(), migrationId, targetSeasonId, campSha, p2aSha)) {
                // verified existing overlay from interrupted prior commit
            }
        } else {
            try (LegacyClaimOverlay ov = LegacyClaimOverlay.createNew(overlayPath(), migrationId, targetSeasonId, campSha, p2aSha)) {
                // created once
            }
        }
        if (crash == CrashPoint.AFTER_OVERLAY_CREATED) throw new IOException("SIMULATED_CRASH:AFTER_OVERLAY_CREATED");

        if (Files.exists(newSeasonPath())) {
            try (SeasonLedger sl = SeasonLedger.openExisting(newSeasonPath(), targetSeasonId)) {
                if (!sl.frozenRules(c1Rules.chapterId()).orElseThrow().effectiveBindingHash().equals(c1Rules.effectiveBindingHash())) {
                    throw new IllegalStateException("COMMIT_CONFLICT: existing C1 effectiveBindingHash differs");
                }
            }
        } else {
            try (SeasonLedger sl = SeasonLedger.createNew(newSeasonPath(), targetSeasonId, c1Rules)) {
                // created with full persisted frozen C1
            }
        }
        if (crash == CrashPoint.BEFORE_POINTER_SWAP) throw new IOException("SIMULATED_CRASH:BEFORE_POINTER_SWAP");

        TreeMap<String, String> ptr = new TreeMap<>();
        ptr.put("seasonId", targetSeasonId);
        ptr.put("migrationId", migrationId);
        ptr.put("status", "COMMITTED");
        ptr.put("legacy.campaign.sha256", campSha);
        ptr.put("legacy.p2a.sha256", p2aSha);
        ptr.put("legacy.region.freeze_snapshot.sha256", manifest.get("legacy.region.freeze_snapshot.sha256"));
        ptr.put("compensation.entries.sha256", compEntriesSha);
        if(rewardSha!=null){ptr.put("reward.catalog.sha256",rewardSha);ptr.put("reward.catalog.seasonId",targetSeasonId);}
        try (DurableCanonicalStore ps = DurableCanonicalStore.createNew(activePointerPath(), CanonicalKV.encode(POINTER_HEADER, ptr))) {
            // atomic pointer committed
        }
        if (crash == CrashPoint.AFTER_POINTER_SWAP_BEFORE_RESUME) {
            throw new IOException("SIMULATED_CRASH:AFTER_POINTER_SWAP_BEFORE_RESUME");
        }
    }

    public void resume(boolean era0DifficultyAligned) throws IOException {
        if (!era0DifficultyAligned) {
            throw new IllegalStateException("RESUME_BLOCKED: Era 0 difficulty not aligned");
        }
        try (DurableCanonicalStore ps = DurableCanonicalStore.openExisting(activePointerPath())) {
            TreeMap<String, String> ptr = CanonicalKV.decode(POINTER_HEADER, ps.currentBody());
            if (!targetSeasonId.equals(ptr.get("seasonId")) || !migrationId.equals(ptr.get("migrationId"))) {
                throw new IllegalStateException("RESUME_BLOCKED: pointer seasonId/migrationId mismatch");
            }
            verifyImmutableLegacyArchives(ptr);
            String campSha = ptr.get("legacy.campaign.sha256");
            String p2aSha = ptr.get("legacy.p2a.sha256");

            // Strict verification of ALL artifacts (overlay MUST exist; never recreated!)
            try (CompensationLedger cl = CompensationLedger.openExisting(compensationPath())) {
                if (!migrationId.equals(cl.migrationId())
                        || !campSha.equals(cl.sourceCampaignSha256())
                        || !cl.entriesSha256().equals(ptr.get("compensation.entries.sha256"))) {
                    throw new IllegalStateException("RESUME_BLOCKED: compensation identity/hash mismatch");
                }
            }
            try (LegacyClaimOverlay ov = LegacyClaimOverlay.openExisting(overlayPath(), migrationId, targetSeasonId, campSha, p2aSha)) {
                // verified existing overlay
            }
            try (SeasonLedger sl = SeasonLedger.openExisting(newSeasonPath(), targetSeasonId)) {
                if (!sl.isChapterOpen(1) && !sl.isChapterCompleted(1)) {
                    throw new IllegalStateException("RESUME_BLOCKED: C1 missing or invalid state");
                }
            }
            if ("RESUMED".equals(ptr.get("status"))) return; // idempotent after full verification
            TreeMap<String, String> nextPtr = new TreeMap<>(ptr);
            nextPtr.put("status", "RESUMED");
            ps.persistBody(CanonicalKV.encode(POINTER_HEADER, nextPtr));
        }
    }

    private static List<String> collectFreezeBlockers(LegacyCampaignSnapshot camp, LegacyP2aSnapshot p2a, LegacyRegionSnapshot reg) {
        List<String> blockers = new ArrayList<>();
        if (!"NONE".equals(camp.transition())) blockers.add("legacy.transition=" + camp.transition());
        if (camp.hasPendingDonation()) blockers.add("legacy.donation.tx=" + camp.pendingDonationTx());
        for (String r : camp.inFlightReceipts()) blockers.add("legacy.receipt.IN_FLIGHT=" + r);
        for (var r : p2a.inFlightReceipts()) blockers.add("p2a.receipt.IN_FLIGHT=c" + r.chapter() + ":" + r.player());
        for (String t : reg.activeTransitions()) blockers.add("region.transition=" + t);
        for (String d : reg.pendingDonations()) blockers.add("region.tx=" + d);
        for (String f : reg.inFlightRecords()) blockers.add("region.IN_FLIGHT=" + f);
        return blockers;
    }

    private List<CompensationEntry> computeCompensationEntries(LegacyCampaignPlan plan, LegacyCampaignSnapshot camp,
                                                               CompensationPolicy policy) {
        Map<UUID, TreeMap<String, Integer>> playerItems = new TreeMap<>(Comparator.comparing(UUID::toString));
        Map<UUID, List<String>> playerNotes = new TreeMap<>(Comparator.comparing(UUID::toString));
        Set<UUID> completedParticipants = new TreeSet<>(Comparator.comparing(UUID::toString));

        for (LegacyGoal g : plan.goalsByKey().values()) {
            Map<UUID, Integer> contribs = camp.contribByGoal().getOrDefault(g.key(), Map.of());
            boolean done = camp.completedChapters().contains(g.chapter());
            for (var e : contribs.entrySet()) {
                UUID u = e.getKey();
                int qty = e.getValue();
                if (qty <= 0) continue;
                if (done) {
                    completedParticipants.add(u);
                } else if (g.isUnambiguousMaterialRefund()) {
                    String itemKey = "sf".equals(g.kind()) ? "SF_" + g.arg()
                            : "medicine".equals(g.kind()) ? "MED_" + g.arg() : g.arg();
                    playerItems.computeIfAbsent(u, x -> new TreeMap<>()).merge(itemKey, qty, Integer::sum);
                    playerNotes.computeIfAbsent(u, x -> new ArrayList<>()).add("refund:" + g.key() + "=" + itemKey + "x" + qty);
                } else {
                    int perUnit = policy.nonMaterialUnitXpBottle().getOrDefault(g.kind(), 1);
                    int bottles = Math.max(1, (qty * perUnit + 3) / 4);
                    playerItems.computeIfAbsent(u, x -> new TreeMap<>()).merge("EXPERIENCE_BOTTLE", bottles, Integer::sum);
                    playerNotes.computeIfAbsent(u, x -> new ArrayList<>()).add("convert:" + g.key() + ":" + qty + "->EXPx" + bottles);
                }
            }
        }
        for (UUID u : completedParticipants) {
            for (var mem : policy.completedChapterMemorialItems().entrySet()) {
                playerItems.computeIfAbsent(u, x -> new TreeMap<>()).merge(mem.getKey(), mem.getValue(), Integer::sum);
            }
            playerNotes.computeIfAbsent(u, x -> new ArrayList<>()).add("memorial:completed_legacy_chapter");
        }

        List<CompensationEntry> out = new ArrayList<>();
        for (var e : playerItems.entrySet()) {
            List<String> notes = new ArrayList<>(playerNotes.getOrDefault(e.getKey(), List.of()));
            Collections.sort(notes);
            out.add(new CompensationEntry("comp:" + migrationId + ":" + e.getKey(),
                    e.getKey(), Collections.unmodifiableMap(e.getValue()), String.join(";", notes)));
        }
        return List.copyOf(out);
    }

    /** Only immutable legacy archives (campaign-v3 + p2a-rewards) are hash-locked; active RegionLedger stays writable. */
    private void verifyImmutableLegacyArchives(Map<String, String> expected) throws IOException {
        if (!DurableCanonicalStore.sha256File(legacyCampaignFile).equals(expected.get("legacy.campaign.sha256"))) {
            throw new IllegalStateException("LEGACY_HASH_DRIFT: campaign-v3.properties modified!");
        }
        String p2aNow = (legacyP2aFile != null && Files.exists(legacyP2aFile))
                ? DurableCanonicalStore.sha256File(legacyP2aFile) : "ABSENT";
        if (!p2aNow.equals(expected.get("legacy.p2a.sha256"))) {
            throw new IllegalStateException("LEGACY_HASH_DRIFT: p2a-rewards.ledger modified!");
        }
    }
}
