package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonMigrationService.CompensationPolicy;
import io.wasteland.progression.season.SeasonMigrationService.DryRunReport;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

/**
 * Batch-2 plugin facade gate (pure Java, zero Bukkit dependency, standalone testable).
 * Enforces:
 * 1. LEGACY_DEFAULT: zero pointer and zero freeze/migration/season traces -> legacy runtime unchanged.
 * 2. SEASON_ACTIVE (isolated QA read-only): requires ALL FOUR hard gates simultaneously:
 *    - regular non-symlink `.P3-QA-ONLY` with strict UTF-8 trimmed content == "P3-QA-ONLY"
 *    - server port == 25579
 *    - explicit config `qa-season-active: true` (defaults to false)
 *    - valid RESUMED `active-season.pointer` + intact SeasonLedger, CompensationLedger,
 *      existing LegacyClaimOverlay, and byte-immutable legacy archives
 * 3. FAIL_CLOSED: any trace without pointer, missing/corrupt/unresumed/unauthorized pointer,
 *    or missing overlay -> refuses boot BEFORE opening legacy CampaignLedger.
 * 4. Read-only public status & console-only QA dry-run (zero UUID leakage, zero write commands).
 * 5. P3-103 PRODUCTION (default OFF, mutually exclusive with all QA gates): explicit production root + port
 *    25565 + season-production-active + approved canonical release pinning the migration manifest + valid
 *    RESUMED pointer with complete freeze/migration artifacts and zero unreconciled faults. Production opens
 *    the season ledger with the real-player actor policy; QA methods/permissions are never widened.
 */
public final class SeasonPluginGate {
    public static final String QA_MARKER_FILE = ".P3-QA-ONLY";
    public static final String QA_MARKER_CONTENT = "P3-QA-ONLY";
    public static final int ISOLATED_QA_PORT = 25579;
    public static final String CONFIG_QA_SEASON_ACTIVE = "qa-season-active";
    public static final String CONFIG_QA_SEASON_MUTATIONS = "qa-season-mutations";
    public static final String CONFIG_QA_TYPED_REWARDS_OPTIN = "qa-typed-rewards-enabled";
    public static final String CONFIG_QA_LAND_NATIVE = "qa-land-native-enabled";
    public static final String CONFIG_QA_LATER_NATIVE = "qa-era3-later-native";
    public static final Set<UUID> QA_MUTATION_WHITELIST = Set.of(
            QaSeasonFixtureBuilder.QA_P3_WARP1,
            QaSeasonFixtureBuilder.QA_P3_WARP2);
    public static final String DEFAULT_DRYRUN_MIGRATION_ID = "qa-dryrun";
    public static final String DEFAULT_DRYRUN_SEASON_ID = "season-2";

    public static final String CONFIG_QA_ERA1_C1_NATIVE = "qa-era1-c1-native";
    public static final String CONFIG_QA_ERA2_C5_NATIVE = "qa-era2-c5-native";
    public static final String CONFIG_QA_ERA2_C6_NATIVE = "qa-era2-c6-native";
    public static final String CONFIG_QA_ERA2_C7_NATIVE = "qa-era2-c7-native";
    public static final String CONFIG_QA_ERA2_C8_NATIVE = "qa-era2-c8-native";
    public static final String CONFIG_QA_SEASON_DEFENSE = "qa-season-defense-enabled";

    // P3-103 production new-season activation (independent from ALL qa-* flags; default closed).
    public static final int PRODUCTION_PORT = 25565;
    public static final String CONFIG_PRODUCTION_SEASON_ACTIVE = "season-production-active";
    public static final String PRODUCTION_RELEASE_FILE = "production-season.release";
    public static final String PRODUCTION_RELEASE_HEADER = "P3-PRODUCTION-SEASON-RELEASE|1";
    public static final String PRODUCTION_RELEASE_STATUS_APPROVED = "APPROVED";
    public static final String PRODUCTION_RELEASE_CONFIRMATION = "P3-PRODUCTION-SEASON-GO";

    /** Known QA/synthetic fixture identities; production eligibility never accepts them. */
    private static final Set<UUID> QA_SYNTHETIC_FIXTURE_IDENTITIES = Set.of(
            QaSeasonFixtureBuilder.QA_P3_WARP1,
            QaSeasonFixtureBuilder.QA_P3_WARP2,
            QaSeasonFixtureBuilder.SYNTH_ALICE,
            QaSeasonFixtureBuilder.SYNTH_BOB,
            QaSeasonFixtureBuilder.SYNTH_CAROL);

    private SeasonPluginGate() {}

    public record StartupDecision(SeasonMode mode, String detail, List<String> detectedTraces,
                                  SeasonActivationOrigin origin) {
        public StartupDecision(SeasonMode mode, String detail, List<String> detectedTraces) {
            this(mode, detail, detectedTraces, SeasonActivationOrigin.NONE);
        }
        public boolean allowLegacyBoot() { return mode == SeasonMode.LEGACY_DEFAULT; }
        public boolean isSeasonActive() { return mode == SeasonMode.SEASON_ACTIVE; }
        public boolean isQaSeasonActive() { return mode == SeasonMode.SEASON_ACTIVE && origin == SeasonActivationOrigin.QA; }
        public boolean isProductionSeasonActive() { return mode == SeasonMode.SEASON_ACTIVE && origin == SeasonActivationOrigin.PRODUCTION; }
    }

    public record BootResult(StartupDecision decision, SeasonRuntimeFacade activeFacade) implements AutoCloseable {
        @Override
        public void close() {
            if (activeFacade != null) activeFacade.close();
        }
    }

    public record CommandOutcome(boolean accepted, List<String> messages) {}

    /** Batch-1 compatible overload (qaSeasonActive=false -> never activates SEASON_ACTIVE). */
    public static StartupDecision evaluateStartup(Path dataDir, Path legacyCampaignFile, Path legacyP2aFile) {
        try (BootResult br = evaluateStartup(null, -1, false, dataDir, legacyCampaignFile, legacyP2aFile)) {
            return br.decision();
        }
    }

    /** Existing QA-compatible startup evaluator (production flag defaults false). */
    public static BootResult evaluateStartup(
            Path serverRootDir,
            int serverPort,
            boolean qaSeasonActiveFlag,
            Path dataDir,
            Path legacyCampaignFile,
            Path legacyP2aFile) {
        return evaluateStartup(serverRootDir, serverPort, qaSeasonActiveFlag, false,
                dataDir, legacyCampaignFile, legacyP2aFile);
    }

    /**
     * Batch-2 dual-mode startup evaluator + P3-103 exclusive production activation.
     * Caller owns and MUST close activeFacade on plugin disable when mode == SEASON_ACTIVE.
     * If the production flag is true, ONLY the production gate runs (QA flags/marker are a hard conflict).
     */
    public static BootResult evaluateStartup(
            Path serverRootDir,
            int serverPort,
            boolean qaSeasonActiveFlag,
            boolean productionSeasonActiveFlag,
            Path dataDir,
            Path legacyCampaignFile,
            Path legacyP2aFile) {
        Objects.requireNonNull(dataDir, "dataDir");
        if (productionSeasonActiveFlag) {
            return evaluateProductionStartup(serverRootDir, serverPort, true, qaSeasonActiveFlag,
                    dataDir, legacyCampaignFile, legacyP2aFile);
        }
        try {
            List<String> traces = Files.isDirectory(dataDir)
                    ? SeasonRuntimeFacade.detectMigrationOrSeasonTraces(dataDir)
                    : List.of();
            boolean qaEligible = isIsolatedQaEnvironment(serverRootDir, serverPort);
            boolean allowSeason = qaEligible && qaSeasonActiveFlag;

            // QA default keeps the historical strict QA actor policy.
            SeasonRuntimeFacade facade = SeasonRuntimeFacade.bootstrap(
                    dataDir, legacyCampaignFile, legacyP2aFile, allowSeason);
            if (facade.mode() == SeasonMode.LEGACY_DEFAULT) {
                facade.close();
                return new BootResult(new StartupDecision(
                        SeasonMode.LEGACY_DEFAULT, "clean legacy mode (no pointer or season traces)", List.of()), null);
            }
            if (facade.mode() == SeasonMode.SEASON_ACTIVE) {
                return new BootResult(new StartupDecision(
                        SeasonMode.SEASON_ACTIVE,
                        "isolated QA read-only season active: " + facade.activeSeasonId().orElse("unknown"),
                        traces, SeasonActivationOrigin.QA), facade);
            }
            String reason = facade.faultReason().orElse("season gate fail-closed");
            facade.close();
            if (!qaEligible && qaSeasonActiveFlag) {
                reason = "qa-season-active=true refused outside isolated QA (requires .P3-QA-ONLY + port 25579); " + reason;
            }
            return new BootResult(new StartupDecision(SeasonMode.FAIL_CLOSED, redactUuids(reason), traces), null);
        } catch (Exception ex) {
            return new BootResult(new StartupDecision(
                    SeasonMode.FAIL_CLOSED, "startup gate check error: " + ex.getClass().getSimpleName(), List.of()), null);
        }
    }

    /** True only for an explicit production root (existing dir containing dataDir) on the production port. */
    public static boolean isProductionEnvironment(Path serverRootDir, Path dataDir, int serverPort) {
        if (serverRootDir == null || dataDir == null || serverPort < 1024 || serverPort > 65535 || serverPort == ISOLATED_QA_PORT) return false;
        try {
            Path root = serverRootDir.toAbsolutePath().normalize();
            Path data = dataDir.toAbsolutePath().normalize();
            if (!Files.isDirectory(root) || !Files.isDirectory(data)) return false;
            // Legacy instances retain the original production port rule. Fresh instances use the
            // same strict approved release/manifest and real-player checks on their chosen port.
            if (serverPort != PRODUCTION_PORT && !isProvisionedFreshRoot(root)) return false;
            if (hasQaMarker(serverRootDir)) return false; // QA and production are mutually exclusive
            return !data.equals(root) && data.startsWith(root);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static boolean isProvisionedFreshRoot(Path root) {
        try {
            Path marker=root.resolve(".VMC-FRESH-ONLY"), ready=root.resolve("fresh-scene.ready");
            return Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(ready,LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(marker).strip().equals("VMC-FRESH-C1-STATIC")
                    && Files.readString(ready).strip().equals("VMC-FRESH-SCENE-READY");
        } catch(IOException | RuntimeException ex){ return false; }
    }

    private static boolean hasQaMarker(Path serverRootDir) {
        if (serverRootDir == null) return false;
        try {
            return Files.exists(serverRootDir.resolve(QA_MARKER_FILE), LinkOption.NOFOLLOW_LINKS);
        } catch (RuntimeException ex) {
            return true;
        }
    }

    private static boolean isHex64(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static BootResult prodFail(String reason, List<String> traces) {
        return new BootResult(new StartupDecision(SeasonMode.FAIL_CLOSED, redactUuids(reason), traces), null);
    }

    /**
     * P3-103 explicit, fail-closed production new-season activation gate. Requires ALL of:
     *  - season-production-active=true (default false) and no QA flag/marker (mutual exclusion)
     *  - production root that contains dataDir + server port 25565
     *  - canonical approved production release in dataDir (APPROVED + exact final confirmation + approver/time)
     *    pinning the migration manifest SHA-256
     *  - matching complete freeze manifest + RESUMED pointer with identical legacy/region freeze hashes
     *  - clean bootstrap of season ledger / compensation ledger / legacy claim overlay with the production
     *    actor policy (legitimate real UUIDs, not QA whitelist)
     *  - zero sticky faults, zero pending donations, zero APPLYING/RECONCILIATION_REQUIRED transition and
     *    zero IN_FLIGHT receipts across season/compensation/overlay/typed receipts
     * Any failure closes any partially opened facade and returns FAIL_CLOSED with a null activeFacade.
     */
    public static BootResult evaluateProductionStartup(
            Path serverRootDir, int serverPort, boolean productionSeasonActiveFlag, boolean qaSeasonActiveFlag,
            Path dataDir, Path legacyCampaignFile, Path legacyP2aFile) {
        Objects.requireNonNull(dataDir, "dataDir");
        List<String> traces = List.of();
        try {
            traces = Files.isDirectory(dataDir)
                    ? SeasonRuntimeFacade.detectMigrationOrSeasonTraces(dataDir)
                    : List.of();
            if (!productionSeasonActiveFlag) {
                return prodFail("production season activation not explicitly requested (season-production-active=false)", traces);
            }
            if (qaSeasonActiveFlag || isIsolatedQaEnvironment(serverRootDir, serverPort) || hasQaMarker(serverRootDir)) {
                return prodFail("production season activation refused: QA marker/flag present (QA and production are mutually exclusive)", traces);
            }
            if (!isProductionEnvironment(serverRootDir, dataDir, serverPort)) {
                return prodFail("production season activation requires explicit instance root and approved production or provisioned fresh port " + serverPort, traces);
            }
            Path normDir = dataDir.toAbsolutePath().normalize();
            Path releasePath = normDir.resolve(PRODUCTION_RELEASE_FILE).normalize();
            if (!releasePath.getParent().equals(normDir) || !Files.isRegularFile(releasePath, LinkOption.NOFOLLOW_LINKS)) {
                return prodFail("approved production release file missing: " + PRODUCTION_RELEASE_FILE, traces);
            }
            TreeMap<String, String> release = CanonicalKV.decode(PRODUCTION_RELEASE_HEADER,
                    DurableCanonicalStore.readBodyReadOnly(releasePath));
            if (!PRODUCTION_RELEASE_STATUS_APPROVED.equals(release.get("status"))) {
                return prodFail("production release is not APPROVED", traces);
            }
            if (!PRODUCTION_RELEASE_CONFIRMATION.equals(release.get("confirmation"))) {
                return prodFail("final production confirmation missing or invalid", traces);
            }
            String approvedBy = release.get("approvedBy");
            String approvedAt = release.get("approvedAt");
            if (approvedBy == null || approvedBy.isBlank() || approvedBy.length() > 80
                    || approvedAt == null || approvedAt.isBlank() || approvedAt.length() > 40) {
                return prodFail("final authorization fields (approvedBy/approvedAt) missing or invalid", traces);
            }
            String seasonId = release.get("seasonId");
            String migrationId = release.get("migrationId");
            if (seasonId == null || !seasonId.matches("[A-Za-z0-9_-]{1,64}")
                    || migrationId == null || !migrationId.matches("[A-Za-z0-9_-]{1,64}")) {
                return prodFail("production release seasonId/migrationId missing or invalid", traces);
            }
            String manifestSha = release.get("manifest.sha256");
            if (!isHex64(manifestSha)) {
                return prodFail("production release approved manifest.sha256 missing or invalid", traces);
            }
            Path manifestPath = normDir.resolve("migration-" + migrationId + ".manifest").normalize();
            if (!manifestPath.getParent().equals(normDir)
                    || !Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
                return prodFail("approved migration manifest missing", traces);
            }
            if (!DurableCanonicalStore.sha256File(manifestPath).equals(manifestSha)) {
                return prodFail("migration manifest hash mismatch with approved release", traces);
            }
            TreeMap<String, String> manifest = CanonicalKV.decode(SeasonMigrationService.MANIFEST_HEADER,
                    DurableCanonicalStore.readBodyReadOnly(manifestPath));
            if (!migrationId.equals(manifest.get("migrationId")) || !seasonId.equals(manifest.get("targetSeasonId"))) {
                return prodFail("migration manifest identity mismatch", traces);
            }
            String campSha = manifest.get("legacy.campaign.sha256");
            String p2aSha = manifest.get("legacy.p2a.sha256");
            String regionSha = manifest.get("legacy.region.freeze_snapshot.sha256");
            if (!isHex64(campSha) || !isHex64(p2aSha) || !isHex64(regionSha)) {
                return prodFail("migration manifest incomplete (freeze hashes missing/invalid)", traces);
            }
            String rewardSha=release.get("reward.catalog.sha256");
            if(!isHex64(rewardSha)||!rewardSha.equals(manifest.get("reward.catalog.sha256"))
                    ||!seasonId.equals(manifest.get("reward.catalog.seasonId")))
                return prodFail("approved reward catalog not pinned to release and migration manifest",traces);
            Path rewardPath=normDir.resolve("p3-season").resolve("approved-rewards.json").normalize();
            if(!Files.isRegularFile(rewardPath,LinkOption.NOFOLLOW_LINKS)||Files.size(rewardPath)>2_000_000L)
                return prodFail("approved reward file missing/oversized",traces);
            ApprovedSeasonRewardCatalog rewardCatalog=ApprovedSeasonRewardCatalog.loadPinned(rewardPath,rewardSha);
            if(!seasonId.equals(rewardCatalog.seasonId()))return prodFail("reward season mismatch",traces);
            Path pointerPath = normDir.resolve("active-season.pointer").normalize();
            if (!Files.isRegularFile(pointerPath, LinkOption.NOFOLLOW_LINKS)) {
                return prodFail("active-season.pointer missing", traces);
            }
            TreeMap<String, String> pointer = CanonicalKV.decode(SeasonMigrationService.POINTER_HEADER,
                    DurableCanonicalStore.readBodyReadOnly(pointerPath));
            if (!"RESUMED".equals(pointer.get("status"))) {
                return prodFail("active-season.pointer is not RESUMED", traces);
            }
            if (!seasonId.equals(pointer.get("seasonId")) || !migrationId.equals(pointer.get("migrationId"))) {
                return prodFail("active-season.pointer identity mismatch", traces);
            }
            if (!campSha.equals(pointer.get("legacy.campaign.sha256"))
                    || !p2aSha.equals(pointer.get("legacy.p2a.sha256"))
                    || !regionSha.equals(pointer.get("legacy.region.freeze_snapshot.sha256"))
                    || !rewardSha.equals(pointer.get("reward.catalog.sha256"))||!seasonId.equals(pointer.get("reward.catalog.seasonId"))) {
                return prodFail("active-season.pointer freeze hashes mismatch manifest", traces);
            }
            SeasonRuntimeFacade facade = null;
            try {
                // Production facade opens the season ledger with the real-player policy so cold-read shared
                // contributions from legitimate real UUIDs are never auto-classified CORRUPT.
                facade = SeasonRuntimeFacade.bootstrap(dataDir, legacyCampaignFile, legacyP2aFile, true,
                        SeasonActorPolicy.productionRealPlayers());
                if (facade.mode() != SeasonMode.SEASON_ACTIVE) {
                    String reason = facade.faultReason().orElse("season facade did not open");
                    facade.close();
                    return prodFail("freeze/migration incomplete: " + reason, traces);
                }
                SeasonLedger sl = facade.seasonLedger().orElseThrow();
                // Original catalog remains pinned by the migration/manifest/pointer checks above.
                // Only now resolve the explicitly released future-reward amendment, then attach ONCE.
                var revisionChain=ApprovedRewardRevision.load(normDir,release,rewardCatalog);
                sl.attachApprovedRewardCatalog(revisionChain.catalog());
                facade.attachRewardRevision(revisionChain);
                CompensationLedger cl = facade.compensationLedger().orElseThrow();
                LegacyClaimOverlay ov = facade.legacyClaimOverlay().orElseThrow();
                if (sl.fault().isPresent() || cl.fault().isPresent() || ov.fault().isPresent()) {
                    facade.close();
                    return prodFail("season ledger sticky fault present", traces);
                }
                if (sl.pendingDonationTx().isPresent() || sl.pendingHybridMedicalTx().isPresent()) {
                    facade.close();
                    return prodFail("unreconciled pending donation transaction present", traces);
                }
                if (sl.eraTransitionState() == SeasonModels.EraTransitionState.APPLYING
                        || sl.eraTransitionState() == SeasonModels.EraTransitionState.RECONCILIATION_REQUIRED) {
                    facade.close();
                    return prodFail("unreconciled era transition present", traces);
                }
                if (!sl.listInFlight().isEmpty() || !cl.listInFlight().isEmpty() || !ov.listInFlight().isEmpty()
                        || facade.revisionCompensations().values().stream().anyMatch(x->!x.listInFlight().isEmpty()||x.fault().isPresent())
                        || sl.allChoiceReceipts().stream().anyMatch(r -> r.status() == SeasonModels.ReceiptStatus.IN_FLIGHT)
                        || sl.allMementoReceipts().stream().anyMatch(r -> r.status() == SeasonModels.ReceiptStatus.IN_FLIGHT)
                        || sl.allBonusReceipts().stream().anyMatch(r -> r.status() == SeasonModels.ReceiptStatus.IN_FLIGHT)) {
                    facade.close();
                    return prodFail("unreconciled in-flight receipt present", traces);
                }
                return new BootResult(new StartupDecision(SeasonMode.SEASON_ACTIVE,
                        "production season active (approved release, port " + serverPort + "): " + seasonId,
                        traces, SeasonActivationOrigin.PRODUCTION), facade);
            } catch (Exception ex) {
                if (facade != null) try { facade.close(); } catch (Exception ignored) {}
                return prodFail("production season bootstrap failed: " + ex.getClass().getSimpleName() + ": " + ex.getMessage(), traces);
            }
        } catch (Exception ex) {
            return new BootResult(new StartupDecision(SeasonMode.FAIL_CLOSED,
                    "production gate check error: " + ex.getClass().getSimpleName(), traces), null);
        }
    }

    /** Public read-only status lines safe for both console and non-OP players (ZERO personal/UUID data). */
    public static List<String> formatPublicReadOnlyStatus(SeasonCompletionSource source) {
        Objects.requireNonNull(source, "source");
        List<String> lines = new ArrayList<>();
        String eraLabel = source.currentEra() >= 4
                ? "终章完成（4/4，难度上限 3）"
                : ("时代 " + (source.currentEra() + 1) + "/4（难度 " + source.currentDifficulty()
                + " · 章节警戒 " + source.chapterPressureStep() + "/3）");
        lines.add("§6【新赛季只读状态】§f 赛季=" + source.activeSeasonId() + " · " + eraLabel);
        if (source.eraTransitionState() != SeasonModels.EraTransitionState.NONE) {
            lines.add("  §e时代推进事务状态：" + source.eraTransitionState());
        }
        if (source.isPaused()) {
            lines.add("  §c当前进度写入已暂停");
        }
        for (int ch : source.trackedChapters()) {
            boolean done = source.isChapterCompleted(ch);
            boolean open = source.isChapterOpen(ch);
            int stage = source.currentActiveStage(ch);
            String stateText = done ? "§a已完成" : open ? ("§e进行中（当前阶段 " + stage + "）") : "§7未开放";
            lines.add("  §f第 " + ch + " 章：" + stateText);
        }
        lines.add("§7可用查询：/wq status、/wq rewards；快捷入口 /menu，指令用法 /cmd。");
        return List.copyOf(lines);
    }

    /**
     * Batch-2 compatible overload (without UnifiedRewardCatalog -> `/wq rewards` refused).
     */
    public static CommandOutcome handleSeasonActiveWorldQuestCommand(
            boolean isConsole,
            Path serverRootDir,
            int serverPort,
            Path dataDir,
            StartupDecision startupDecision,
            SeasonCompletionSource source,
            String[] args) {
        return handleSeasonActiveWorldQuestCommand(
                isConsole, null, serverRootDir, serverPort, dataDir, startupDecision, source, null, args);
    }

    /**
     * Handles `/worldquest` commands while in SEASON_ACTIVE (batch-3 read-only mode).
     * Supports public `/wq status` and own-UUID `/wq rewards` (console receives redacted aggregate counts only).
     * Never writes to legacy ledgers, never mutates inventory, never exposes cross-account personal data.
     */
    public static CommandOutcome handleSeasonActiveWorldQuestCommand(
            boolean isConsole,
            UUID requesterUuid,
            Path serverRootDir,
            int serverPort,
            Path dataDir,
            StartupDecision startupDecision,
            SeasonCompletionSource source,
            UnifiedRewardCatalog rewardCatalog,
            String[] args) {
        String op = (args == null || args.length == 0) ? "status" : args[0].toLowerCase(Locale.ROOT);
        if ("status".equals(op)) {
            return new CommandOutcome(true, formatPublicReadOnlyStatus(source));
        }
        if ("rewards".equals(op)) {
            if (rewardCatalog == null) {
                return new CommandOutcome(false, List.of(
                        "§e当前处于新赛季隔离只读模式，指令 /wq rewards 暂未开放，未执行任何写入、扣物或发奖操作。",
                        "§7可用只读查询：/wq status"));
            }
            if (isConsole) {
                if (args != null && args.length > 1) {
                    return new CommandOutcome(false, List.of(
                            "[P3-Rewards] 控制台仅支持脱敏汇总只读查看：wq rewards（不支持领取或查询个人明细）。"));
                }
                return new CommandOutcome(true, rewardCatalog.formatConsoleAggregateView());
            }
            if (args != null && args.length > 1) {
                return new CommandOutcome(false, List.of(
                        "§c仅允许查看本人待领回执（/wq rewards），禁止跨账号查询或执行领取操作。"));
            }
            if (requesterUuid == null) {
                return new CommandOutcome(false, List.of("§c无法识别玩家身份，已拒绝查询。"));
            }
            return new CommandOutcome(true, rewardCatalog.formatPlayerRewardsView(requesterUuid));
        }
        if ("season".equals(op)) {
            if (args.length >= 2 && "status".equalsIgnoreCase(args[1]) && !isConsole) {
                return new CommandOutcome(true, formatPublicReadOnlyStatus(source));
            }
            return handleConsoleCommand(isConsole, serverRootDir, serverPort, dataDir, startupDecision, args);
        }
        return new CommandOutcome(false, List.of(
                "§e当前处于新赛季隔离只读模式，指令 /wq " + op + " 暂未开放，未执行任何写入、扣物或发奖操作。",
                "§7可用只读查询：/wq status、/wq rewards"));
    }

    /**
     * Console-only handler for `/worldquest season status|dry-run`.
     * Never exposes personal UUIDs or player names; never writes files; never executes migration writes.
     */
    public static CommandOutcome handleConsoleCommand(
            boolean isConsole,
            Path serverRootDir,
            int serverPort,
            Path dataDir,
            StartupDecision startupDecision,
            String[] args) {
        if (!isConsole) {
            return new CommandOutcome(false, List.of("§c该命令仅限服务器控制台执行。"));
        }
        String sub = (args == null || args.length < 2) ? "status" : args[1].toLowerCase(Locale.ROOT);
        if ("status".equals(sub)) {
            boolean qaEligible = isIsolatedQaEnvironment(serverRootDir, serverPort);
            List<String> out = new ArrayList<>();
            out.add("[P3-Season] mode=" + startupDecision.mode()
                    + " qaDryRunGate=" + (qaEligible ? "OPEN(isolated-25579)" : "CLOSED")
                    + " traces=" + startupDecision.detectedTraces().size());
            out.add("[P3-Season] detail=" + redactUuids(startupDecision.detail()));
            return new CommandOutcome(true, List.copyOf(out));
        }
        if ("dry-run".equals(sub)) {
            if (!isIsolatedQaEnvironment(serverRootDir, serverPort)) {
                return new CommandOutcome(false, List.of(
                        "[P3-Season] dry-run 仅限隔离 QA 环境（需普通非符号链接 " + QA_MARKER_FILE
                                + " 内容为 " + QA_MARKER_CONTENT + " 且端口=" + ISOLATED_QA_PORT + "），当前环境已拒绝。"));
            }
            return runReadOnlyDryRun(dataDir);
        }
        return new CommandOutcome(false, List.of(
                "[P3-Season] 当前门面仅开放只读子命令: /wq season status | dry-run（迁移写命令未启用）。"));
    }

    /** Strict loopback bind check for QA-only mutation gate (rejects empty/wildcard/external IPs). */
    public static boolean isLoopbackBind(String serverIp) {
        if (serverIp == null) return false;
        String ip = serverIp.trim().toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(ip) || "::1".equals(ip) || "localhost".equals(ip);
    }

    /**
     * Separate explicit QA-only mutation gate (Batch 4):
     * Requires ALL FIVE conditions simultaneously:
     * 1. Regular non-symlink `.P3-QA-ONLY` with exact trimmed content `P3-QA-ONLY`
     * 2. Server port == 25579
     * 3. Server IP explicitly bound to loopback (`127.0.0.1`, `::1`, or `localhost`)
     * 4. `qa-season-active: true`
     * 5. `qa-season-mutations: true` (defaults to false; default SEASON_ACTIVE remains strictly read-only)
     */
    public static boolean isQaMutationsAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag) {
        return qaSeasonActiveFlag
                && qaSeasonMutationsFlag
                && isLoopbackBind(serverIp)
                && isIsolatedQaEnvironment(serverRootDir, serverPort);
    }

    /**
     * Separate explicit opt-in gate for P3-C3 QA-only typed rewards + AccountEntitlementLedger.
     * Requires ALL SIX conditions simultaneously (zero ledger file created otherwise!).
     */
    public static boolean isQaTypedRewardsAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaTypedRewardsOptInFlag) {
        return qaTypedRewardsOptInFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    public static boolean isQaLandNativeAuthorized(
            Path serverRootDir, int serverPort, String serverIp,
            boolean qaSeasonActiveFlag, boolean qaSeasonMutationsFlag,
            boolean qaTypedRewardsOptInFlag, boolean qaLandNativeFlag) {
        return qaLandNativeFlag && isQaTypedRewardsAuthorized(serverRootDir, serverPort, serverIp,
                qaSeasonActiveFlag, qaSeasonMutationsFlag, qaTypedRewardsOptInFlag);
    }

    public static boolean isQaEra1C1NativeAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaEra1C1NativeFlag) {
        return qaEra1C1NativeFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /**
     * Separate explicit QA-only opt-in for the Era II C5 native vertical slice. Defaults closed everywhere;
     * requires the explicit flag AND the full existing mutation gate (marker, port 25579, loopback bind,
     * qa-season-active, qa-season-mutations). Callers still must keep native Era I C1-C4 enabled because C5
     * consumes that verified service/ledger family.
     */
    public static boolean isQaEra2C5NativeAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaEra2C5NativeFlag) {
        return qaEra2C5NativeFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /**
     * Separate explicit QA-only opt-in for the Era II C6 native vertical slice. Defaults closed everywhere;
     * requires the explicit flag AND the full existing mutation gate (marker, port 25579, loopback bind,
     * qa-season-active, qa-season-mutations). Enabling it never auto-opens C6 and never writes a contribution;
     * C6 additionally requires C5 genuinely completed/frozen and the real native difficulty proof (era=1,
     * difficulty=1) from the existing C4 runtime support.
     */
    public static boolean isQaEra2C6NativeAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaEra2C6NativeFlag) {
        return qaEra2C6NativeFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /**
     * Separate explicit QA-only opt-in for the Era II C7 native bridge. Defaults closed everywhere;
     * requires the explicit flag AND the full existing mutation gate (regular QA marker, port 25579,
     * loopback bind, qa-season-active, qa-season-mutations). Enabling it never auto-opens C7 and never
     * writes a contribution: C7 additionally requires C6 genuinely completed/frozen, C3 completed for the
     * medical lane, and the real read-only native difficulty proof (era=1, difficulty=1) from the
     * existing C4 runtime support. Non-OP actors are limited to the existing QA whitelist; no C8 activation
     * or reward delivery is implied.
     */
    public static boolean isQaEra2C7NativeAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaEra2C7NativeFlag) {
        return qaEra2C7NativeFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /**
     * Separate explicit QA-only opt-in for the Era II C8 ("第一条补给航线") native support. Defaults
     * closed everywhere; requires the explicit C8 flag AND the full existing mutation gate (regular QA
     * marker, port 25579, loopback bind, qa-season-active, qa-season-mutations). Enabling it never
     * auto-opens C8, never writes progress and never opens C9. C8 additionally requires genuine C7
     * completion/frozen content, the real old_signal_station region, the live registered C4 terminal
     * NpcData.getId() canonical UUID, and real Era II native difficulty proof from the shared runtime.
     */
    public static boolean isQaEra2C8NativeAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaEra2C8NativeFlag) {
        return qaEra2C8NativeFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /**
     * Separate explicit QA-only opt-in for the later-chapter shared combat support (C11/C15/C16
     * controlled elite/miniboss and C13/C16 controlled defense). Defaults closed everywhere; requires
     * the explicit flag AND the full existing mutation gate (regular QA marker, port 25579, loopback
     * bind, qa-season-active, qa-season-mutations). Enabling it never opens any chapter, never writes
     * progress, never creates a second ledger/event framework and never opens extra daily pools.
     */
    public static boolean isQaLaterCombatNativeAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaLaterCombatNativeFlag) {
        return qaLaterCombatNativeFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /**
     * Separate explicit QA-only opt-in for the single shared C9-C16 runtime support. Defaults closed
     * everywhere; requires the explicit flag AND the full existing mutation gate (regular QA marker,
     * port 25579, loopback bind, qa-season-active, qa-season-mutations). Enabling it never opens any
     * chapter, never writes progress and never enables production activation.
     */
    public static boolean isQaLaterSeasonNativeAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaLaterSeasonNativeFlag) {
        return qaLaterSeasonNativeFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /**
     * Separate explicit QA-only opt-in for the season native controlled defense runtime.
     * Requires the defense flag AND the full existing mutation gate (regular QA marker, port
     * 25579, loopback bind, qa-season-active, qa-season-mutations). Defaults closed everywhere.
     */
    public static boolean isQaSeasonDefenseAuthorized(
            Path serverRootDir,
            int serverPort,
            String serverIp,
            boolean qaSeasonActiveFlag,
            boolean qaSeasonMutationsFlag,
            boolean qaSeasonDefenseFlag) {
        return qaSeasonDefenseFlag
                && isQaMutationsAuthorized(serverRootDir, serverPort, serverIp, qaSeasonActiveFlag, qaSeasonMutationsFlag);
    }

    /** Only synthetic QA whitelist identities (QA_P3_Warp1/2) may execute QA-only native claims. */
    public static boolean isQaMutationWhitelistedPlayer(UUID playerUuid) {
        return playerUuid != null && QA_MUTATION_WHITELIST.contains(playerUuid);
    }

    /**
     * Production real-player identity check (separate from the QA whitelist). Accepts any non-null player UUID
     * that is not one of the known QA/synthetic fixture identities. No OP, game-mode or world assumption is made
     * here: those are checked at the existing Bukkit entry points and by {@link SeasonActorPolicy}.
     */
    public static boolean isProductionPlayerIdentity(UUID playerUuid) {
        return playerUuid != null && !QA_SYNTHETIC_FIXTURE_IDENTITIES.contains(playerUuid);
    }

    /** Season defense additionally requires a non-OP synthetic whitelist identity. */
    public static boolean isQaSeasonDefensePlayerAllowed(UUID playerUuid, boolean isOp) {
        return !isOp && isQaMutationWhitelistedPlayer(playerUuid);
    }

    public static boolean isIsolatedQaEnvironment(Path serverRootDir, int serverPort) {
        if (serverRootDir == null || serverPort != ISOLATED_QA_PORT) return false;
        Path marker = serverRootDir.resolve(QA_MARKER_FILE);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            long sz = Files.size(marker);
            if (sz <= 0 || sz > 64) return false;
            byte[] raw = Files.readAllBytes(marker);
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
            return QA_MARKER_CONTENT.equals(text.trim());
        } catch (CharacterCodingException ex) {
            return false;
        } catch (IOException ex) {
            return false;
        }
    }

    private static CommandOutcome runReadOnlyDryRun(Path dataDir) {
        try {
            Path norm = dataDir.toAbsolutePath().normalize();
            Path tsv = norm.resolve("campaign.tsv");
            Path camp = norm.resolve("campaign-v3.properties");
            Path p2a = norm.resolve("p2a-rewards.ledger");
            Path reg = norm.resolve("regions-v1.properties");
            if (!Files.isRegularFile(tsv) || !Files.isRegularFile(camp)) {
                return new CommandOutcome(false, List.of(
                        "[P3-Season] dry-run 拒绝：缺少 campaign.tsv 或 campaign-v3.properties。"));
            }
            SeasonMigrationService svc = new SeasonMigrationService(
                    norm, tsv, camp, p2a, reg, DEFAULT_DRYRUN_MIGRATION_ID, DEFAULT_DRYRUN_SEASON_ID);
            CompensationPolicy previewPolicy = new CompensationPolicy(
                    "p3-dryrun-preview-v1",
                    Map.of("WHITE_BANNER", 1, "GOLDEN_CARROT", 8),
                    Map.of("kill", 1, "place", 2, "visit", 4, "harvest", 1, "voyage", 2, "sfplace", 4));
            DryRunReport r = svc.dryRunPreview(previewPolicy);

            List<String> out = new ArrayList<>();
            out.add("[P3-Season] DRY-RUN (READ-ONLY, ZERO FILES WRITTEN)");
            out.add("  readyToFreeze=" + r.readyToFreeze()
                    + " airdropDecisionRequired=" + r.airdropDecisionRequired()
                    + " blockerCount=" + r.blockers().size());
            out.add("  completedChapters=" + r.completedChapters()
                    + " incompleteChapters=" + r.incompleteChapters());
            out.add("  plannedRecipients=" + r.plannedCompensations().size()
                    + " totalPlannedItems=" + r.totalPlannedItems());
            out.add("  legacyCampaignSha256=" + r.legacyCampaignSha256());
            out.add("  legacyP2aSha256=" + r.legacyP2aSha256());
            out.add("  regionSnapshotSha256=" + r.regionFreezeSnapshotSha256());
            if (r.airdropDecisionRequired()) {
                out.add("  DECISION_REQUIRED: ambiguous incomplete airdrop goals=" + r.ambiguousAirdropGoals());
            }
            if (!r.blockers().isEmpty()) {
                List<String> sanitized = r.blockers().stream().map(SeasonPluginGate::redactUuids).toList();
                out.add("  blockers=" + sanitized);
            }
            return new CommandOutcome(true, List.copyOf(out));
        } catch (Exception ex) {
            return new CommandOutcome(false, List.of(
                    "[P3-Season] dry-run 失败（fail-closed，未写入任何文件）：" + redactUuids(String.valueOf(ex.getMessage()))));
        }
    }

    static String redactUuids(String text) {
        if (text == null) return "";
        return text.replaceAll("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "<redacted-uuid>");
    }
}
