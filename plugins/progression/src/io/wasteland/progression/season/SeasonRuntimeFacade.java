package io.wasteland.progression.season;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Production-safe season runtime facade with strict fail-closed gates:
 * 1. If active-season.pointer does NOT exist AND zero migration/season traces exist -> LEGACY_DEFAULT
 *    (creates ZERO new files, mutates ZERO legacy files).
 * 2. If active-season.pointer does NOT exist BUT migration/freeze/season/overlay traces exist -> FAIL_CLOSED
 *    (NEVER silently falls back to writable LEGACY_DEFAULT; requires console recovery or controlled rollback).
 * 3. If active-season.pointer exists but allowSeasonMode==false -> FAIL_CLOSED (never auto-switches).
 * 4. On RESUMED bootstrap, MUST open existing LegacyClaimOverlay via openExisting() with full identity binding
 *    (missing or deleted overlay fails closed; NEVER recreates an empty overlay).
 * 5. Active regions-v1.properties is NOT hash-locked after RESUME so normal region gameplay continues freely.
 */
public final class SeasonRuntimeFacade implements AutoCloseable {
    private final SeasonMode mode;
    private final String faultReason;
    private final String activeSeasonId;
    private final SeasonLedger seasonLedger;
    private final CompensationLedger compensationLedger;
    private final LegacyClaimOverlay legacyClaimOverlay;
    private final SeasonActorPolicy actorPolicy;
    // Optional independent compensation batches, opened only after the approved revision chain passes.
    private final TreeMap<String,CompensationLedger> revisionCompensations=new TreeMap<>();

    private SeasonRuntimeFacade(SeasonMode mode, String faultReason, String activeSeasonId,
                                SeasonLedger seasonLedger, CompensationLedger compensationLedger,
                                LegacyClaimOverlay legacyClaimOverlay, SeasonActorPolicy actorPolicy) {
        this.mode = mode;
        this.faultReason = faultReason;
        this.activeSeasonId = activeSeasonId;
        this.seasonLedger = seasonLedger;
        this.compensationLedger = compensationLedger;
        this.legacyClaimOverlay = legacyClaimOverlay;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
    }

    /** Existing QA-compatible bootstrap: always uses the strict QA actor policy. */
    public static SeasonRuntimeFacade bootstrap(Path dataDir, Path legacyCampaignFile, Path legacyP2aFile,
                                                boolean allowSeasonMode) {
        return bootstrap(dataDir, legacyCampaignFile, legacyP2aFile, allowSeasonMode, SeasonActorPolicy.qaOnly());
    }

    /**
     * P3-103 bootstrap with an explicit actor policy. The policy only affects shared-contribution identity
     * checks on the season ledger (write and cold-read restore); it never widens any QA gate.
     */
    public static SeasonRuntimeFacade bootstrap(Path dataDir, Path legacyCampaignFile, Path legacyP2aFile,
                                                boolean allowSeasonMode, SeasonActorPolicy actorPolicy) {
        Objects.requireNonNull(dataDir, "dataDir");
        SeasonActorPolicy policy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        Path pointerPath = dataDir.resolve("active-season.pointer");
        if (!Files.exists(pointerPath)) {
            try {
                List<String> traces = detectMigrationOrSeasonTraces(dataDir);
                if (!traces.isEmpty()) {
                    return failClosed("missing active-season.pointer but migration/season traces exist " + traces
                            + "; refusing writable LEGACY_DEFAULT (console recovery or controlled rollback required)");
                }
            } catch (IOException ex) {
                return failClosed("cannot inspect dataDir for migration traces: " + ex.getMessage());
            }
            return new SeasonRuntimeFacade(SeasonMode.LEGACY_DEFAULT, null, "legacy", null, null, null, policy);
        }
        if (!allowSeasonMode) {
            return failClosed("active-season.pointer present but season mode is not explicitly authorized");
        }

        SeasonLedger sl = null;
        CompensationLedger cl = null;
        LegacyClaimOverlay ov = null;
        try {
            String body = DurableCanonicalStore.readBodyReadOnly(pointerPath);
            TreeMap<String, String> ptr = CanonicalKV.decode(SeasonMigrationService.POINTER_HEADER, body);
            if (!"RESUMED".equals(ptr.get("status"))) {
                return failClosed("pointer status is not RESUMED: " + ptr.get("status"));
            }
            String seasonId = ptr.get("seasonId");
            String migrationId = ptr.get("migrationId");
            String expectedCampSha = ptr.get("legacy.campaign.sha256");
            String expectedP2aSha = ptr.get("legacy.p2a.sha256");
            String expectedCompSha = ptr.get("compensation.entries.sha256");
            if (seasonId == null || !seasonId.matches("[A-Za-z0-9_-]{1,64}")
                    || migrationId == null || !migrationId.matches("[A-Za-z0-9_-]{1,64}")
                    || expectedCampSha == null || expectedP2aSha == null || expectedCompSha == null) {
                return failClosed("pointer missing or invalid identity/hash fields");
            }
            Path normDir = dataDir.toAbsolutePath().normalize();
            Path seasonFile = normDir.resolve("season-" + seasonId + "-v1.ledger").normalize();
            Path compFile = normDir.resolve("compensation-" + migrationId + ".ledger").normalize();
            Path overlayFile = normDir.resolve("legacy-claim-overlay-v1.ledger").normalize();
            if (!seasonFile.getParent().equals(normDir) || !compFile.getParent().equals(normDir) || !overlayFile.getParent().equals(normDir)) {
                return failClosed("resolved season artifact path escapes dataDir");
            }

            if (!Files.isRegularFile(legacyCampaignFile)
                    || !DurableCanonicalStore.sha256File(legacyCampaignFile).equals(expectedCampSha)) {
                return failClosed("legacy campaign-v3.properties hash drift or missing");
            }
            String p2aNow = (legacyP2aFile != null && Files.exists(legacyP2aFile))
                    ? DurableCanonicalStore.sha256File(legacyP2aFile) : "ABSENT";
            if (!p2aNow.equals(expectedP2aSha)) {
                return failClosed("legacy p2a-rewards.ledger hash drift");
            }

            sl = SeasonLedger.openExisting(dataDir.resolve("season-" + seasonId + "-v1.ledger"), seasonId, policy);
            cl = CompensationLedger.openExisting(dataDir.resolve("compensation-" + migrationId + ".ledger"));
            if (!migrationId.equals(cl.migrationId())
                    || !expectedCampSha.equals(cl.sourceCampaignSha256())
                    || !expectedCompSha.equals(cl.entriesSha256())) {
                closeQuietly(sl, cl, null);
                return failClosed("compensation identity or hash mismatch");
            }
            // MUST openExisting (NEVER createOrOpen) to prevent empty overlay recreation & double legacy claims!
            ov = LegacyClaimOverlay.openExisting(
                    dataDir.resolve("legacy-claim-overlay-v1.ledger"),
                    migrationId, seasonId, expectedCampSha, expectedP2aSha);
            return new SeasonRuntimeFacade(SeasonMode.SEASON_ACTIVE, null, seasonId, sl, cl, ov, policy);
        } catch (Exception ex) {
            closeQuietly(sl, cl, ov);
            return failClosed("season bootstrap failed: " + ex.getMessage());
        }
    }

    /** Detects any P3 freeze/migration/compensation/season/overlay traces in dataDir (single-level scan). */
    public static List<String> detectMigrationOrSeasonTraces(Path dataDir) throws IOException {
        if (!Files.isDirectory(dataDir)) return List.of();
        List<String> found = new ArrayList<>();
        try (var stream = Files.list(dataDir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if ((name.startsWith("migration-") && name.endsWith(".manifest"))
                        || (name.startsWith("compensation-") && name.endsWith(".ledger"))
                        || (name.startsWith("season-") && name.endsWith(".ledger"))
                        || name.equals("legacy-claim-overlay-v1.ledger")
                        || name.equals(SeasonPluginGate.PRODUCTION_RELEASE_FILE)) {
                    found.add(name);
                }
            });
        }
        Collections.sort(found);
        return List.copyOf(found);
    }

    private static SeasonRuntimeFacade failClosed(String reason) {
        return new SeasonRuntimeFacade(SeasonMode.FAIL_CLOSED, reason, null, null, null, null, SeasonActorPolicy.qaOnly());
    }

    private static void closeQuietly(AutoCloseable... closeables) {
        for (AutoCloseable c : closeables) {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
    }

    public SeasonMode mode() { return mode; }
    public Optional<String> faultReason() { return Optional.ofNullable(faultReason); }
    public Optional<String> activeSeasonId() { return Optional.ofNullable(activeSeasonId); }
    public Optional<SeasonCompletionSource> completionSource() { return Optional.ofNullable(seasonLedger); }
    public Optional<SeasonLedger> seasonLedger() { return Optional.ofNullable(seasonLedger); }
    public Optional<CompensationLedger> compensationLedger() { return Optional.ofNullable(compensationLedger); }
    public Optional<LegacyClaimOverlay> legacyClaimOverlay() { return Optional.ofNullable(legacyClaimOverlay); }
    public SeasonActorPolicy actorPolicy() { return actorPolicy; }
    synchronized void attachRewardRevision(ApprovedRewardRevision.Chain chain) throws Exception {
        if(mode!=SeasonMode.SEASON_ACTIVE||!revisionCompensations.isEmpty())throw new IllegalStateException("revision already attached/not active");
        var opened=new TreeMap<String,CompensationLedger>();
        try{
            for(var rev:chain.revisions())if(rev.hasCompensation())
                opened.put(rev.id(),ApprovedRewardRevision.openCompensation(rev));
            if(!chain.revisions().isEmpty())seasonLedger.bindRewardRevisionId(chain.revisions().getLast().id());
            revisionCompensations.putAll(opened);
        }catch(Exception ex){for(var cl:opened.values())closeQuietly(cl);throw ex;}
    }
    public synchronized java.util.Map<String,CompensationLedger> revisionCompensations(){
        return Collections.unmodifiableMap(new TreeMap<>(revisionCompensations));
    }
    public synchronized CompensationLedger revisionCompensationLedger(String receiptId,java.util.UUID player){
        String id=ApprovedRewardRevision.revisionIdFromReceipt(receiptId,player);
        var cl=revisionCompensations.get(id);
        if(cl==null||cl.entry(player).filter(e->receiptId.equals(e.receiptId())).isEmpty())
            throw new IllegalArgumentException("revision receipt not found");
        return cl;
    }

    @Override
    public void close() {
        for(var cl:revisionCompensations.values())closeQuietly(cl);
        revisionCompensations.clear();
        closeQuietly(seasonLedger, compensationLedger, legacyClaimOverlay);
    }
}
