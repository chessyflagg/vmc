package io.wasteland.progression.season;

import io.wasteland.progression.season.LegacyFormatReader.LegacyCampaignPlan;
import io.wasteland.progression.season.LegacyFormatReader.LegacyCampaignSnapshot;
import io.wasteland.progression.season.LegacyFormatReader.LegacyFormatException;
import io.wasteland.progression.season.LegacyFormatReader.LegacyP2aPlayerReceipt;
import io.wasteland.progression.season.LegacyFormatReader.LegacyP2aSnapshot;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SeasonModels.RewardSourceKind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;

/**
 * Typed unified read-only reward catalog for P3-A batch 4.
 * Aggregates persisted entitlements across:
 * 1. SEASON_CHAPTER (persisted SeasonLedger frozen-rule settlements)
 * 2. MIGRATION_COMPENSATION (persisted CompensationLedger one-time migration receipts)
 * 3. LEGACY_CAMPAIGN (immutable campaign-v3.properties + LegacyClaimOverlay)
 * 4. LEGACY_P2A (immutable p2a-rewards.ledger + LegacyClaimOverlay)
 *
 * Security & fail-closed invariants:
 * - Zero mutations to any ledger or legacy file.
 * - Original DONE is NEVER payable.
 * - Unknown legacy file format / corrupt checksum / duplicate player rows fail closed (throws CatalogException).
 * - Locked legacy P2A / overlay choice & delivery are immutable and strictly verified against P2A native convention.
 * - Unsupported/custom/XP keys are never silently converted; marked UNRESOLVED_NATIVE_MAPPING (disabled, no loss).
 * - Zero cross-account leakage: player queries strictly filter by own UUID; console queries return redacted counts only.
 * - Future TPA coupons (P3-C): account-bound (NO NBT encoding), NO holding cap.
 */
public final class UnifiedRewardCatalog {
    public static final String[] LEGACY_ERAS = {"失联·火种", "重建·工坊", "工业·远征", "反攻·黎明"};
    public static final String[] LEGACY_TITLES = {"废土先行者", "火种守护者", "钢铁奠基者", "黎明开拓者"};

    /** Known non-item / custom keys that must NEVER be silently converted to vanilla ItemStacks. */
    private static final Set<String> NON_VANILLA_CUSTOM_KEYS = Set.of(
            "XP", "EXPERIENCE", "TPA_COUPON", "ROUTE_COUPON", "COORD_COUPON", "CAMP_COUPON", ApprovedRewardRevision.RESEARCH_BOTTLE);

    public static final class CatalogException extends Exception {
        public CatalogException(String message) { super(message); }
        public CatalogException(String message, Throwable cause) { super(message, cause); }
    }

    public enum EntryResolution {
        RESOLVED_EXACT,
        RESOLVED_WITH_CHOICE,
        UNRESOLVED_NATIVE_MAPPING,
        UNRESOLVED_UNKNOWN_FORMAT,
        UNRESOLVED_MISSING_GOODS
    }

    public record UnifiedRewardEntry(
            RewardSourceKind sourceKind,
            String receiptId,
            UUID player,
            String displayTitle,
            ReceiptStatus originalStatus,
            ReceiptStatus effectiveStatus,
            EntryResolution resolution,
            Map<String, Integer> exactItems,
            Map<String, Map<String, Integer>> selectableChoices,
            String lockedChoice,
            String resolutionDetail,
            boolean payable,
            Map<String, Integer> baseItems,
            Map<String, Map<String, Integer>> allChoiceOptions,
            Map<String, String> choiceNames) {

        public UnifiedRewardEntry(
                RewardSourceKind sourceKind, String receiptId, UUID player, String displayTitle,
                ReceiptStatus originalStatus, ReceiptStatus effectiveStatus, EntryResolution resolution,
                Map<String, Integer> exactItems, Map<String, Map<String, Integer>> selectableChoices,
                String lockedChoice, String resolutionDetail, boolean payable) {
            this(sourceKind, receiptId, player, displayTitle, originalStatus, effectiveStatus, resolution,
                    exactItems, selectableChoices, lockedChoice, resolutionDetail, payable,
                    exactItems, selectableChoices, Map.of());
        }

        /** Concise opaque short token safe for player chat UI (no UUIDs or long migration IDs). */
        public String shortToken() {
            return computeShortToken(sourceKind, receiptId);
        }
    }

    public record AggregateSummary(
            int totalEntries,
            int availableCount,
            int inFlightCount,
            int doneCount,
            int unresolvedCount,
            Map<RewardSourceKind, Integer> availableBySource) {}

    public record LegacyRewardSpec(
            String displayTitle,
            EntryResolution resolution,
            Map<String, Integer> exactItems,
            String detail) {}

    private final SeasonRuntimeFacade facade;
    private final LegacyCampaignSnapshot legacyCampaign;
    private final LegacyP2aSnapshot legacyP2a;
    private final Predicate<String> vanillaItemValidator;

    private UnifiedRewardCatalog(
            SeasonRuntimeFacade facade,
            LegacyCampaignSnapshot legacyCampaign,
            LegacyP2aSnapshot legacyP2a,
            Predicate<String> vanillaItemValidator) {
        this.facade = facade;
        this.legacyCampaign = legacyCampaign;
        this.legacyP2a = legacyP2a;
        this.vanillaItemValidator = vanillaItemValidator != null
                ? vanillaItemValidator
                : UnifiedRewardCatalog::defaultPureItemKeyCheck;
    }

    public static boolean defaultPureItemKeyCheck(String key) {
        if (key == null || !key.matches("[A-Z0-9_]{2,64}")) return false;
        if (NON_VANILLA_CUSTOM_KEYS.contains(key)) return false;
        return !key.startsWith("CUSTOM_") && !key.startsWith("SF_") && !key.startsWith("COUPON_");
    }

    public static String computeShortToken(RewardSourceKind kind, String receiptId) {
        return switch (kind) {
            case MIGRATION_COMPENSATION -> "comp";
            case REVISION_COMPENSATION -> ApprovedRewardRevision.shortToken(receiptId);
            case SEASON_CHAPTER -> "s-" + receiptId;
            case OPTIONAL_BOUNTY -> receiptId;
            case LEGACY_CAMPAIGN -> "lc-" + receiptId;
            case LEGACY_P2A -> receiptId.startsWith("p2a_") ? ("lp-" + receiptId.substring(4)) : ("lp-" + receiptId);
        };
    }

    public static String choiceLabelZh(String choiceId) {
        if (choiceId == null) return "";
        return switch (choiceId) {
            case "engineering" -> "工程补给";
            case "equipment" -> "行动装备";
            case "memorial" -> "纪念收藏";
            default -> choiceId;
        };
    }

    /** Loads and verifies immutable legacy snapshots once on startup (pure Java validator). */
    public static UnifiedRewardCatalog openReadOnly(
            SeasonRuntimeFacade facade,
            Path dataDir,
            Path legacyCampaignFile,
            Path legacyP2aFile) throws CatalogException {
        return openReadOnly(facade, dataDir, legacyCampaignFile, legacyP2aFile, null);
    }

    /**
     * Loads and verifies immutable legacy snapshots once on startup with an optional native Material validator.
     * Fail-closed on unknown format, corrupt checksum, or duplicate player rows.
     */
    public static UnifiedRewardCatalog openReadOnly(
            SeasonRuntimeFacade facade,
            Path dataDir,
            Path legacyCampaignFile,
            Path legacyP2aFile,
            Predicate<String> vanillaItemValidator) throws CatalogException {
        Objects.requireNonNull(facade, "facade");
        Objects.requireNonNull(dataDir, "dataDir");
        if (facade.mode() != SeasonMode.SEASON_ACTIVE
                || facade.seasonLedger().isEmpty()
                || facade.compensationLedger().isEmpty()
                || facade.legacyClaimOverlay().isEmpty()) {
            throw new CatalogException("UnifiedRewardCatalog requires an active SEASON_ACTIVE facade");
        }
        Path tsvPath = dataDir.resolve("campaign.tsv");
        if (!Files.isRegularFile(tsvPath)) {
            throw new CatalogException("missing campaign.tsv required to verify legacy campaign receipts");
        }
        try {
            LegacyCampaignPlan plan = LegacyFormatReader.readCampaignPlan(tsvPath);
            LegacyCampaignSnapshot campSnap = LegacyFormatReader.readCampaignLedger(legacyCampaignFile, plan);
            LegacyP2aSnapshot p2aSnap = LegacyFormatReader.readP2aReceiptLedger(legacyP2aFile);
            return new UnifiedRewardCatalog(facade, campSnap, p2aSnap, vanillaItemValidator);
        } catch (LegacyFormatException ex) {
            throw new CatalogException("legacy reward source fail-closed: " + ex.getMessage(), ex);
        }
    }

    /** Strictly returns ONLY the specified player's own unified reward entries (zero cross-account leakage). */
    public List<UnifiedRewardEntry> entriesForPlayer(UUID player) {
        Objects.requireNonNull(player, "player");
        List<UnifiedRewardEntry> out = new ArrayList<>();
        collectSeasonChapterEntries(out, player);
        collectOptionalBounties(out,player);
        collectCompensationEntries(out, player);
        collectRevisionCompensationEntries(out, player);
        collectLegacyCampaignEntries(out, player);
        collectLegacyP2aEntries(out, player);
        return List.copyOf(out);
    }

    /** Returns a single verified entry for (sourceKind, receiptId, player) if present. */
    public Optional<UnifiedRewardEntry> findEntry(RewardSourceKind sourceKind, String receiptId, UUID player) {
        Objects.requireNonNull(sourceKind, "sourceKind");
        Objects.requireNonNull(receiptId, "receiptId");
        Objects.requireNonNull(player, "player");
        for (UnifiedRewardEntry e : entriesForPlayer(player)) {
            if (e.sourceKind() == sourceKind && e.receiptId().equals(receiptId)) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /** Looks up a player's own entry by opaque short token (e.g. comp, lc-c1, lp-c1, s-c1) OR exact internal receiptId. */
    public Optional<UnifiedRewardEntry> findEntryByToken(String token, UUID player) {
        if (token == null || token.isBlank() || player == null) return Optional.empty();
        String trimmed = token.trim();
        for (UnifiedRewardEntry e : entriesForPlayer(player)) {
            if (e.shortToken().equalsIgnoreCase(trimmed) || e.receiptId().equals(trimmed)) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /** Console-audit snapshot of all currently IN_FLIGHT entries across all sources. */
    public List<UnifiedRewardEntry> allInFlightEntries() {
        List<UnifiedRewardEntry> all = new ArrayList<>();
        collectSeasonChapterEntries(all, null);
        collectOptionalBounties(all,null);
        collectCompensationEntries(all, null);
        collectRevisionCompensationEntries(all, null);
        collectLegacyCampaignEntries(all, null);
        collectLegacyP2aEntries(all, null);
        return all.stream().filter(e -> e.effectiveStatus() == ReceiptStatus.IN_FLIGHT).toList();
    }

    /** Redacted console-safe aggregate counts across all sources (ZERO UUIDs, ZERO player names). */
    public AggregateSummary aggregateSummary() {
        List<UnifiedRewardEntry> all = new ArrayList<>();
        collectSeasonChapterEntries(all, null);
        collectOptionalBounties(all,null);
        collectCompensationEntries(all, null);
        collectRevisionCompensationEntries(all, null);
        collectLegacyCampaignEntries(all, null);
        collectLegacyP2aEntries(all, null);

        int avail = 0, inflight = 0, done = 0, unresolved = 0;
        EnumMap<RewardSourceKind, Integer> bySource = new EnumMap<>(RewardSourceKind.class);
        for (RewardSourceKind k : RewardSourceKind.values()) bySource.put(k, 0);

        for (UnifiedRewardEntry e : all) {
            if (e.effectiveStatus() == ReceiptStatus.AVAILABLE) {
                avail++;
                if (e.payable()) {
                    bySource.merge(e.sourceKind(), 1, Integer::sum);
                }
            } else if (e.effectiveStatus() == ReceiptStatus.IN_FLIGHT) {
                inflight++;
            } else if (e.effectiveStatus() == ReceiptStatus.DONE) {
                done++;
            }
            if (e.resolution() != EntryResolution.RESOLVED_EXACT
                    && e.resolution() != EntryResolution.RESOLVED_WITH_CHOICE) {
                unresolved++;
            }
        }
        return new AggregateSummary(all.size(), avail, inflight, done, unresolved, Collections.unmodifiableMap(bySource));
    }

    /** Plain-text player read-only view (used in pure-Java tests and fallback). */
    public List<String> formatPlayerRewardsView(UUID player) {
        Objects.requireNonNull(player, "player");
        List<UnifiedRewardEntry> entries = entriesForPlayer(player);
        List<String> lines = new ArrayList<>();
        String seasonId = facade.activeSeasonId().orElse("unknown");
        lines.add("§6【统一奖励只读清单】§f 赛季=" + seasonId + " · 仅显示本人回执（共 " + entries.size() + " 条）");
        if (entries.isEmpty()) {
            lines.add("  §7当前无本人关联的新赛季、迁移补偿或历史待领回执。");
        } else {
            for (UnifiedRewardEntry e : entries) {
                String stText = switch (e.effectiveStatus()) {
                    case AVAILABLE -> e.payable() ? "§a可领（只读预览）" : "§c暂不可发（未映射/已禁用）";
                    case IN_FLIGHT -> "§e待人工核对(IN_FLIGHT)";
                    case DONE -> "§7已领取(DONE)";
                    case EMPTY -> "§7空";
                };
                String goods = formatGoodsSummary(e);
                lines.add("  §f[" + sourceLabel(e.sourceKind()) + "] " + e.displayTitle()
                        + " §8(" + e.shortToken() + ") §r" + stText);
                if (!goods.isEmpty()) {
                    lines.add("    §7内容：" + goods);
                }
                if (e.resolution() != EntryResolution.RESOLVED_EXACT
                        && e.resolution() != EntryResolution.RESOLVED_WITH_CHOICE
                        && !e.resolutionDetail().isEmpty()) {
                    lines.add("    §c说明：" + e.resolutionDetail());
                }
            }
        }
        lines.add("§7[隔离QA只读模式] 实际领奖/发物命令暂未开放，未执行任何背包或账本写入。");
        return List.copyOf(lines);
    }

    /** Console-only redacted aggregate view for `wq rewards` (ZERO UUIDs, ZERO player names). */
    public List<String> formatConsoleAggregateView() {
        return formatConsoleAggregateView(false);
    }

    public List<String> formatConsoleAggregateView(boolean qaMutationsEnabled) {
        AggregateSummary s = aggregateSummary();
        String seasonId = facade.activeSeasonId().orElse("unknown");
        List<String> lines = new ArrayList<>();
        lines.add("[P3-Rewards] " + (qaMutationsEnabled ? "RESTRICTED-QA AGGREGATE" : "READ-ONLY AGGREGATE")
                + " (season=" + seasonId + ", zero UUIDs)");
        lines.add("  totalEntries=" + s.totalEntries()
                + " available=" + s.availableCount()
                + " inFlight=" + s.inFlightCount()
                + " done=" + s.doneCount()
                + " unresolved=" + s.unresolvedCount());
        lines.add("  payableBySource: SEASON_CHAPTER=" + s.availableBySource().getOrDefault(RewardSourceKind.SEASON_CHAPTER, 0)
                + " MIGRATION_COMPENSATION=" + s.availableBySource().getOrDefault(RewardSourceKind.MIGRATION_COMPENSATION, 0)
                + " REVISION_COMPENSATION=" + s.availableBySource().getOrDefault(RewardSourceKind.REVISION_COMPENSATION, 0)
                + " LEGACY_CAMPAIGN=" + s.availableBySource().getOrDefault(RewardSourceKind.LEGACY_CAMPAIGN, 0)
                + " LEGACY_P2A=" + s.availableBySource().getOrDefault(RewardSourceKind.LEGACY_P2A, 0));
        lines.add("  qaRestrictedMutations=" + qaMutationsEnabled
                + (qaMutationsEnabled ? " (QA whitelist only; console payout disabled)" : " (read-only mode)"));
        return List.copyOf(lines);
    }

    // ---- Internal source collectors ----

    private boolean allItemsSupported(Map<String, Integer> items) {
        if (items == null) return false;
        for (var e : items.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0 || !vanillaItemValidator.test(e.getKey())) {
                return false;
            }
        }
        return true;
    }

    private void collectSeasonChapterEntries(List<UnifiedRewardEntry> out, UUID filterPlayer) {
        SeasonLedger sl = facade.seasonLedger().orElseThrow();
        for (var r : sl.allPersistedReceipts()) {
            if (filterPlayer != null && !filterPlayer.equals(r.player())) continue;
            String receiptId = "c" + r.chapterId();
            boolean hasItems = !r.items().isEmpty();
            EntryResolution res;
            String detail = "";
            if (r.status() == ReceiptStatus.AVAILABLE && !hasItems) {
                res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                detail = "persisted season receipt has empty items";
            } else if (hasItems && !allItemsSupported(r.items())) {
                res = EntryResolution.UNRESOLVED_NATIVE_MAPPING;
                detail = "contains unsupported/custom item key (disabled, no silent conversion)";
            } else {
                res = EntryResolution.RESOLVED_EXACT;
            }
            boolean payable = r.status() == ReceiptStatus.AVAILABLE && res == EntryResolution.RESOLVED_EXACT && hasItems;
            out.add(new UnifiedRewardEntry(
                    RewardSourceKind.SEASON_CHAPTER,
                    receiptId,
                    r.player(),
                    "新赛季 第 " + r.chapterId() + " 章结算",
                    r.status(),
                    r.status(),
                    res,
                    res == EntryResolution.RESOLVED_EXACT ? r.items() : Map.of(),
                    Map.of(),
                    null,
                    detail,
                    payable));
        }
    }

    private void collectOptionalBounties(List<UnifiedRewardEntry> out,UUID filter){
        var sl=facade.seasonLedger().orElse(null);if(sl==null)return;
        for(var r:sl.allOptionalBounties()){
            if(filter!=null&&!filter.equals(r.player()))continue;
            boolean supported=!r.items().isEmpty()&&r.items().entrySet().stream().allMatch(e->e.getValue()>0&&(ApprovedRewardRevision.RESEARCH_BOTTLE.equals(e.getKey())||vanillaItemValidator.test(e.getKey())));
            String title="第"+r.chapter()+"章 · "+OptionalBountyPolicy.spec(r.chapter()).orElseThrow().title();
            out.add(new UnifiedRewardEntry(RewardSourceKind.OPTIONAL_BOUNTY,r.id(),r.player(),title,r.status(),r.status(),
                supported?EntryResolution.RESOLVED_EXACT:EntryResolution.UNRESOLVED_NATIVE_MAPPING,supported?r.items():Map.of(),Map.of(),null,
                r.routeCoupons()>0?"另附航线券 ×"+r.routeCoupons()+"，材料领取后入账":"独立悬赏，不计主线贡献分",supported&&r.status()==ReceiptStatus.AVAILABLE));
        }
    }

    private void collectCompensationEntries(List<UnifiedRewardEntry> out, UUID filterPlayer) {
        CompensationLedger cl = facade.compensationLedger().orElseThrow();
        for (var e : cl.allEntries()) {
            if (filterPlayer != null && !filterPlayer.equals(e.player())) continue;
            boolean hasItems = !e.items().isEmpty();
            EntryResolution res;
            String detail = e.breakdown();
            if (e.status() == ReceiptStatus.AVAILABLE && !hasItems) {
                res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                detail = "compensation entry has empty items";
            } else if (hasItems && !allItemsSupported(e.items())) {
                res = EntryResolution.UNRESOLVED_NATIVE_MAPPING;
                detail = "compensation contains unsupported/custom key (disabled, no silent conversion)";
            } else {
                res = EntryResolution.RESOLVED_EXACT;
            }
            boolean payable = e.status() == ReceiptStatus.AVAILABLE && res == EntryResolution.RESOLVED_EXACT && hasItems;
            out.add(new UnifiedRewardEntry(
                    RewardSourceKind.MIGRATION_COMPENSATION,
                    e.receiptId(),
                    e.player(),
                    "迁移一次性补偿",
                    e.status(),
                    e.status(),
                    res,
                    res == EntryResolution.RESOLVED_EXACT ? e.items() : Map.of(),
                    Map.of(),
                    null,
                    detail,
                    payable));
        }
    }

    private void collectRevisionCompensationEntries(List<UnifiedRewardEntry> out, UUID filterPlayer) {
        for(var ledger:facade.revisionCompensations().values()){
            for(var e:ledger.allEntries()){
                if(filterPlayer!=null&&!filterPlayer.equals(e.player()))continue;
                boolean supported=!e.items().isEmpty()&&e.items().entrySet().stream().allMatch(x->
                        x.getValue()!=null&&x.getValue()>0&&(ApprovedRewardRevision.RESEARCH_BOTTLE.equals(x.getKey())||vanillaItemValidator.test(x.getKey())));
                var resolution=supported?EntryResolution.RESOLVED_EXACT:EntryResolution.UNRESOLVED_NATIVE_MAPPING;
                out.add(new UnifiedRewardEntry(RewardSourceKind.REVISION_COMPENSATION,e.receiptId(),e.player(),
                        "奖励调整差额补偿",e.status(),e.status(),resolution,
                        supported?e.items():Map.of(),Map.of(),null,e.breakdown(),
                        supported&&e.status()==ReceiptStatus.AVAILABLE));
            }
        }
    }
    private void collectLegacyCampaignEntries(List<UnifiedRewardEntry> out, UUID filterPlayer) {
        LegacyClaimOverlay ov = facade.legacyClaimOverlay().orElseThrow();
        for (var byId : legacyCampaign.receiptsById().entrySet()) {
            String receiptId = byId.getKey();
            for (var byPlayer : byId.getValue().entrySet()) {
                UUID u = byPlayer.getKey();
                if (filterPlayer != null && !filterPlayer.equals(u)) continue;
                ReceiptStatus orig = byPlayer.getValue();
                ReceiptStatus eff = ov.effectiveStatus(RewardSourceKind.LEGACY_CAMPAIGN, receiptId, u, orig);
                LegacyRewardSpec spec = resolveLegacyCampaignReward(receiptId);
                EntryResolution res = spec.resolution();
                Map<String, Integer> items = spec.exactItems();
                String detail = spec.detail();

                if (res == EntryResolution.RESOLVED_EXACT && !allItemsSupported(items)) {
                    res = EntryResolution.UNRESOLVED_NATIVE_MAPPING;
                    items = Map.of();
                    detail = "legacy campaign item unsupported in native runtime";
                }
                // Verify overlay locked delivery matches exact spec if overlay already locked it
                Optional<Map<String, Integer>> ovLocked = ov.lockedDelivery(RewardSourceKind.LEGACY_CAMPAIGN, receiptId, u);
                if (ovLocked.isPresent() && res == EntryResolution.RESOLVED_EXACT && !ovLocked.get().equals(items)) {
                    res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                    items = Map.of();
                    detail = "overlay locked delivery mismatch with legacy spec (fail-closed)";
                }

                boolean payable = orig != ReceiptStatus.DONE
                        && eff == ReceiptStatus.AVAILABLE
                        && res == EntryResolution.RESOLVED_EXACT
                        && !items.isEmpty();
                out.add(new UnifiedRewardEntry(
                        RewardSourceKind.LEGACY_CAMPAIGN,
                        receiptId,
                        u,
                        spec.displayTitle(),
                        orig,
                        eff,
                        res,
                        items,
                        Map.of(),
                        null,
                        detail,
                        payable));
            }
        }
    }

    private void collectLegacyP2aEntries(List<UnifiedRewardEntry> out, UUID filterPlayer) {
        if (!legacyP2a.present()) return;
        LegacyClaimOverlay ov = facade.legacyClaimOverlay().orElseThrow();
        for (LegacyP2aPlayerReceipt r : legacyP2a.receipts()) {
            if (filterPlayer != null && !filterPlayer.equals(r.player())) continue;
            String receiptId = "p2a_c" + r.chapter();
            ReceiptStatus orig = r.status();
            ReceiptStatus eff = ov.effectiveStatus(RewardSourceKind.LEGACY_P2A, receiptId, r.player(), orig);

            // Overlay may have locked choice/delivery from a prior beginClaim (immutable even if reconciled back to AVAILABLE)
            Optional<String> ovChoice = ov.lockedChoice(RewardSourceKind.LEGACY_P2A, receiptId, r.player());
            Optional<Map<String, Integer>> ovDelivery = ov.lockedDelivery(RewardSourceKind.LEGACY_P2A, receiptId, r.player());

            String effectiveLockedChoice = (r.lockedChoice() != null && !r.lockedChoice().isBlank())
                    ? r.lockedChoice()
                    : ovChoice.orElse(null);
            Map<String, Integer> effectiveDelivery = !r.delivery().isEmpty()
                    ? r.delivery()
                    : ovDelivery.orElse(Map.of());
            boolean locked = effectiveLockedChoice != null && !effectiveLockedChoice.isBlank();

            Map<String, Integer> exactItems;
            Map<String, Map<String, Integer>> choices;
            EntryResolution res;
            String detail;

            if (locked) {
                // Locked P2A receipt (either from original ledger or overlay): NEVER fall back to choices/base!
                if (effectiveDelivery.isEmpty()) {
                    exactItems = Map.of();
                    choices = Map.of();
                    res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                    detail = "locked P2A choice '" + effectiveLockedChoice + "' missing delivery map (fail-closed, no fallback)";
                } else if ("NONE".equals(r.tier()) || !r.choiceOptions().containsKey(effectiveLockedChoice)) {
                    exactItems = Map.of();
                    choices = Map.of();
                    res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                    detail = "locked P2A choice '" + effectiveLockedChoice + "' invalid for tier " + r.tier() + " (fail-closed)";
                } else if (ovDelivery.isPresent() && !r.delivery().isEmpty() && !ovDelivery.get().equals(r.delivery())) {
                    exactItems = Map.of();
                    choices = Map.of();
                    res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                    detail = "overlay delivery conflicts with original locked P2A delivery (fail-closed)";
                } else {
                    TreeMap<String, Integer> expectedDelivery = new TreeMap<>(r.baseMaterials());
                    for (var ce : r.choiceOptions().get(effectiveLockedChoice).entrySet()) {
                        expectedDelivery.merge(ce.getKey(), ce.getValue(), Math::addExact);
                    }
                    if (!effectiveDelivery.equals(expectedDelivery)) {
                        exactItems = Map.of();
                        choices = Map.of();
                        res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                        detail = "locked P2A delivery does not match baseMaterials + choice '" + effectiveLockedChoice + "' (fail-closed)";
                    } else if (!allItemsSupported(effectiveDelivery)) {
                        exactItems = Map.of();
                        choices = Map.of();
                        res = EntryResolution.UNRESOLVED_NATIVE_MAPPING;
                        detail = "locked P2A delivery contains unsupported/custom key (fail-closed)";
                    } else {
                        exactItems = effectiveDelivery;
                        choices = Map.of();
                        res = EntryResolution.RESOLVED_EXACT;
                        detail = "tier=" + r.tier() + " choice=" + effectiveLockedChoice;
                    }
                }
            } else if (!effectiveDelivery.isEmpty()) {
                if ("NONE".equals(r.tier()) && effectiveDelivery.equals(r.baseMaterials()) && allItemsSupported(effectiveDelivery)) {
                    exactItems = effectiveDelivery;
                    choices = Map.of();
                    res = EntryResolution.RESOLVED_EXACT;
                    detail = "tier=NONE";
                } else {
                    exactItems = Map.of();
                    choices = Map.of();
                    res = EntryResolution.UNRESOLVED_MISSING_GOODS;
                    detail = "unlocked P2A receipt has inconsistent delivery map for tier " + r.tier() + " (fail-closed)";
                }
            } else if (!r.choiceOptions().isEmpty()) {
                boolean baseOk = r.baseMaterials().isEmpty() || allItemsSupported(r.baseMaterials());
                boolean optsOk = r.choiceOptions().values().stream().allMatch(this::allItemsSupported);
                if (!baseOk || !optsOk) {
                    exactItems = Map.of();
                    choices = Map.of();
                    res = EntryResolution.UNRESOLVED_NATIVE_MAPPING;
                    detail = "P2A base or choice option contains unsupported/custom key (fail-closed)";
                } else {
                    exactItems = r.baseMaterials();
                    choices = r.choiceOptions();
                    res = EntryResolution.RESOLVED_WITH_CHOICE;
                    detail = "tier=" + r.tier() + " choices=" + String.join("/", r.choiceOptions().keySet());
                }
            } else if (!r.baseMaterials().isEmpty()) {
                if (!allItemsSupported(r.baseMaterials())) {
                    exactItems = Map.of();
                    choices = Map.of();
                    res = EntryResolution.UNRESOLVED_NATIVE_MAPPING;
                    detail = "P2A base materials contain unsupported/custom key (fail-closed)";
                } else {
                    exactItems = r.baseMaterials();
                    choices = Map.of();
                    res = EntryResolution.RESOLVED_EXACT;
                    detail = "tier=" + r.tier();
                }
            } else {
                exactItems = Map.of();
                choices = Map.of();
                res = (orig == ReceiptStatus.DONE || orig == ReceiptStatus.EMPTY)
                        ? EntryResolution.RESOLVED_EXACT
                        : EntryResolution.UNRESOLVED_MISSING_GOODS;
                detail = res == EntryResolution.UNRESOLVED_MISSING_GOODS
                        ? "missing exact persisted P2A goods"
                        : "tier=" + r.tier();
            }

            boolean payable = orig != ReceiptStatus.DONE
                    && eff == ReceiptStatus.AVAILABLE
                    && (res == EntryResolution.RESOLVED_EXACT || res == EntryResolution.RESOLVED_WITH_CHOICE)
                    && (!exactItems.isEmpty() || !choices.isEmpty());

            out.add(new UnifiedRewardEntry(
                    RewardSourceKind.LEGACY_P2A,
                    receiptId,
                    r.player(),
                    "旧贡献回馈 第 " + r.chapter() + " 章",
                    orig,
                    eff,
                    res,
                    exactItems,
                    choices,
                    effectiveLockedChoice,
                    detail,
                    payable,
                    r.baseMaterials(),
                    r.choiceOptions(),
                    r.choiceNames()));
        }
    }

    // ---- Exact P2 historical title & reward mapping (matches WastelandProgression.rewards / receiptName) ----

    public static LegacyRewardSpec resolveLegacyCampaignReward(String receiptId) {
        if (receiptId == null || !receiptId.matches("[cepd][0-9]{1,2}")) {
            return new LegacyRewardSpec(
                    "未知历史回执 " + receiptId,
                    EntryResolution.UNRESOLVED_UNKNOWN_FORMAT,
                    Map.of(),
                    "unknown legacy receipt id format (fail-closed, payout disabled)");
        }
        char t = receiptId.charAt(0);
        int n = Integer.parseInt(receiptId.substring(1));
        if (t == 'c') {
            if (n < 1 || n > 16) {
                return new LegacyRewardSpec("未知篇章回执 " + receiptId, EntryResolution.UNRESOLVED_UNKNOWN_FORMAT,
                        Map.of(), "chapter receipt out of range 1..16");
            }
            Map<String, Integer> items = new TreeMap<>();
            items.put("EXPERIENCE_BOTTLE", 2 + (n - 1) / 4 * 2);
            items.put("BAKED_POTATO", 4 + (n - 1) / 4 * 2);
            return new LegacyRewardSpec("旧主线 篇章 " + n + " 补给", EntryResolution.RESOLVED_EXACT,
                    Collections.unmodifiableMap(items), "");
        }
        if (n < 1 || n > 4) {
            return new LegacyRewardSpec("未知时代回执 " + receiptId, EntryResolution.UNRESOLVED_UNKNOWN_FORMAT,
                    Map.of(), "era receipt out of range 1..4");
        }
        if (t == 'e') {
            Map<String, Integer> items = new TreeMap<>();
            items.put(n == 1 ? "IRON_INGOT" : "DIAMOND", n == 1 ? 8 : n == 2 ? 2 : n == 3 ? 4 : 6);
            items.put("EXPERIENCE_BOTTLE", n == 1 ? 4 : n == 2 ? 8 : n == 3 ? 16 : 24);
            items.put(n == 1 ? "BREAD" : "GOLDEN_CARROT", n == 1 ? 4 : n == 2 ? 6 : n == 3 ? 8 : 16);
            return new LegacyRewardSpec("旧主线 时代 " + n + " 贡献奖励", EntryResolution.RESOLVED_EXACT,
                    Collections.unmodifiableMap(items), "");
        }
        if (t == 'p') {
            return new LegacyRewardSpec(
                    "旧主线 时代 " + n + " 推动者奖励（" + LEGACY_TITLES[n - 1] + "）",
                    EntryResolution.UNRESOLVED_NATIVE_MAPPING,
                    Map.of(),
                    "需原生旗帜元数据映射（" + LEGACY_TITLES[n - 1] + " + 附魔之瓶×" + (4 * n) + "），暂不平铺发放（不丢失）");
        }
        // t == 'd'
        return new LegacyRewardSpec(
                "旧主线 时代 " + n + " 杰出贡献奖励（卓越贡献 · " + LEGACY_ERAS[n - 1] + "）",
                EntryResolution.UNRESOLVED_NATIVE_MAPPING,
                Map.of(),
                "需原生旗帜元数据映射（卓越贡献 · " + LEGACY_ERAS[n - 1] + " + 金胡萝卜×" + (4 * n) + "），暂不平铺发放（不丢失）");
    }

    public static String sourceLabel(RewardSourceKind k) {
        return switch (k) {
            case SEASON_CHAPTER -> "新章结算";
            case OPTIONAL_BOUNTY -> "额外悬赏";
            case MIGRATION_COMPENSATION -> "迁移补偿";
            case REVISION_COMPENSATION -> "奖励差额补偿";
            case LEGACY_CAMPAIGN -> "旧主线";
            case LEGACY_P2A -> "旧贡献回馈";
        };
    }

    private static String formatGoodsSummary(UnifiedRewardEntry e) {
        StringBuilder sb = new StringBuilder();
        if (!e.exactItems().isEmpty()) {
            sb.append(SeasonModels.encodeItems(e.exactItems()));
        }
        if (!e.selectableChoices().isEmpty()) {
            if (sb.length() > 0) sb.append(" + 任选一档[");
            else sb.append("任选一档[");
            boolean first = true;
            for (var c : e.selectableChoices().entrySet()) {
                if (!first) sb.append(" | ");
                first = false;
                sb.append(choiceLabelZh(c.getKey())).append("=").append(SeasonModels.encodeItems(c.getValue()));
            }
            sb.append("]");
        }
        return sb.toString();
    }
}
