package io.wasteland.progression.season.slimefun;

import io.wasteland.progression.season.UnifiedRewardCatalog;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Immutable, pure-Java frozen evidence for a PERSONAL tier-choice receipt that contains Slimefun items.
 *
 * <p>This class is deliberately only a model + codec + validation helper. It never opens/writes a
 * ledger, never touches Bukkit inventory, never grants anything, and never issues a claim token.
 * The only intended attachment point is an optional field ({@code sfEvidence}) inside the existing
 * {@code choice.c<ch>.<uuid>} receipt group, written atomically with the existing
 * {@code AVAILABLE -> IN_FLIGHT} reservation and locked choice. The existing receipt ID
 * ({@code <seasonId>:c<ch>:<uuid>:choice}) and existing command token ({@code sc-c<ch>}) stay
 * unchanged.</p>
 *
 * <p>Security properties:</p>
 * <ul>
 *   <li>Exact Slimefun item IDs and quantities are stored with an explicit kind; there is no
 *       Material field and no Material-based flattening.</li>
 *   <li>The evidence binds catalog SHA-256, approval ID + approval SHA-256, native Slimefun
 *       version ("4.1.86"), frozen settlement era, season/chapter/player, existing receipt ID,
 *       and the frozen choice ID.</li>
 *   <li>No player eligibility verdict, preview result, token, nonce, grant amount or random roll
 *       is stored. The caller must re-run the existing live resolver against the current player
 *       and real Slimefun template at claim/sign-off time.</li>
 *   <li>Absence ("-"/null) is the backward-compatible old-receipt format. A present value must be
 *       complete and canonical; unknown or malformed values fail closed.</li>
 * </ul>
 *
 * <p>Scope boundary: shared-pool typed lots (including their opening-time frozen vanilla fallback)
 * and future TECH_BOX wiring are NOT authorized by this class. They have different receipt
 * lifecycles and no existing typed receipt fields, so this class must not be used for them.</p>
 */
public final class SlimefunFrozenChoiceEvidence {
    /** Canonical codec schema tag; bumping it requires a new explicit migration/reader. */
    public static final String SCHEMA = "p3-sf-choice-evidence/v1";
    /** Optional suffix inside the existing choice receipt group: choice.c<ch>.<uuid>.sfEvidence. */
    public static final String ATTACHED_FIELD = "sfEvidence";
    public static final String VERIFIED_SLIMEFUN_VERSION = SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION;

    private static final String SEASON_ID_PATTERN = "[A-Za-z0-9_-]{1,64}";
    private static final String CHOICE_ID_PATTERN = "[A-Za-z0-9_-]{1,48}";
    private static final String HEX64_PATTERN = "[0-9a-f]{64}";
    private static final String BASE64URL_PATTERN = "[A-Za-z0-9_-]*";
    private static final int MAX_LINES = SlimefunRewardEligibility.MAX_GROUP_LINES;
    private static final int MAX_QUANTITY = SlimefunRewardEligibility.MAX_QUANTITY;
    private static final int MAX_ENCODED_CHARS = 4096;
    private static final Set<String> FIELDS = Set.of(
            "v", "season", "ch", "player", "receipt", "choice", "era", "sfv", "cat", "aid", "adig", "lines");

    /**
     * One frozen delivery line. Only explicit Slimefun or vanilla-material kinds are accepted;
     * generic typed/stub entries (ENTITLEMENT, MEMENTO, TECH_BOX, OTHER_TYPED, ...) fail closed.
     */
    public record EvidenceLine(LineKind kind, String id, int quantity) {
        public EvidenceLine {
            if (kind != LineKind.SLIMEFUN_ITEM && kind != LineKind.VANILLA_MATERIAL) {
                throw new IllegalArgumentException("unsupported evidence line kind: " + kind);
            }
            if (kind == LineKind.SLIMEFUN_ITEM) {
                if (!SlimefunFrozenRewardCatalog.validId(id)) {
                    throw new IllegalArgumentException("invalid Slimefun item id: " + id);
                }
            } else if (!UnifiedRewardCatalog.defaultPureItemKeyCheck(id)) {
                throw new IllegalArgumentException("invalid vanilla material id: " + id);
            }
            if (quantity < SlimefunRewardEligibility.MIN_QUANTITY || quantity > MAX_QUANTITY) {
                throw new IllegalArgumentException("invalid line quantity for " + id + ": " + quantity);
            }
        }
    }

    private final String seasonId;
    private final int chapterId;
    private final UUID player;
    private final String receiptId;
    private final String choiceId;
    private final int settlementEra;
    private final String slimefunVersion;
    private final String catalogDigestSha256;
    private final String approvalId;
    private final String approvalDigestSha256;
    private final List<EvidenceLine> lines;

    private SlimefunFrozenChoiceEvidence(
            String seasonId,
            int chapterId,
            UUID player,
            String receiptId,
            String choiceId,
            int settlementEra,
            String slimefunVersion,
            String catalogDigestSha256,
            String approvalId,
            String approvalDigestSha256,
            List<EvidenceLine> lines) {
        if (seasonId == null || !seasonId.matches(SEASON_ID_PATTERN)) {
            throw new IllegalArgumentException("invalid seasonId");
        }
        if (chapterId < 1 || chapterId > 16) {
            throw new IllegalArgumentException("chapterId must be 1..16");
        }
        if (player == null) {
            throw new IllegalArgumentException("player UUID required");
        }
        if (settlementEra < SlimefunRewardEligibility.MIN_ERA || settlementEra > SlimefunRewardEligibility.MAX_ERA) {
            throw new IllegalArgumentException("invalid settlement era: " + settlementEra);
        }
        int expectedEra = (chapterId - 1) / 4;
        if (settlementEra != expectedEra) {
            throw new IllegalArgumentException("ERA_MISMATCH: chapter " + chapterId + " expects era " + expectedEra
                    + ", got " + settlementEra);
        }
        if (!VERIFIED_SLIMEFUN_VERSION.equals(slimefunVersion)) {
            throw new IllegalArgumentException("VERSION_MISMATCH: only native metadata version "
                    + VERIFIED_SLIMEFUN_VERSION + " is verified, got " + slimefunVersion);
        }
        if (catalogDigestSha256 == null || !catalogDigestSha256.matches(HEX64_PATTERN)) {
            throw new IllegalArgumentException("invalid catalog digest");
        }
        if (approvalDigestSha256 == null || !approvalDigestSha256.matches(HEX64_PATTERN)) {
            throw new IllegalArgumentException("invalid approval digest");
        }
        if (approvalId == null || approvalId.isBlank() || approvalId.length() > 128) {
            throw new IllegalArgumentException("invalid approvalId");
        }
        if (choiceId == null || !choiceId.matches(CHOICE_ID_PATTERN)) {
            throw new IllegalArgumentException("invalid choiceId: " + choiceId);
        }
        String expectedReceiptId = seasonId + ":c" + chapterId + ":" + player + ":choice";
        if (!expectedReceiptId.equals(receiptId)) {
            throw new IllegalArgumentException("receiptId does not match existing personal choice receipt: expected "
                    + expectedReceiptId + ", got " + receiptId);
        }
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("evidence lines must be non-empty");
        }
        if (lines.size() > MAX_LINES) {
            throw new IllegalArgumentException("too many evidence lines: " + lines.size());
        }

        TreeMap<String, EvidenceLine> byRawId = new TreeMap<>();
        List<EvidenceLine> sorted = new ArrayList<>(lines.size());
        int sfCount = 0;
        for (EvidenceLine line : lines) {
            if (line == null) throw new IllegalArgumentException("null evidence line");
            EvidenceLine prior = byRawId.putIfAbsent(line.id(), line);
            if (prior != null) {
                // The legacy options map is keyed by raw id only. Two kinds sharing one raw id
                // cannot be represented without ambiguity, so fail closed instead of folding.
                throw new IllegalArgumentException("duplicate/ambiguous raw item id across evidence lines: " + line.id());
            }
            if (line.kind() == LineKind.SLIMEFUN_ITEM) sfCount++;
            sorted.add(line);
        }
        if (sfCount == 0) {
            throw new IllegalArgumentException("personal choice SF evidence requires at least one Slimefun line");
        }
        // Canonical order: explicit SF lines first, then vanilla lines, each by exact raw id.
        sorted.sort((a, b) -> {
            int byKind = Integer.compare(a.kind().ordinal(), b.kind().ordinal());
            return byKind != 0 ? byKind : a.id().compareTo(b.id());
        });

        this.seasonId = seasonId;
        this.chapterId = chapterId;
        this.player = player;
        this.receiptId = receiptId;
        this.choiceId = choiceId;
        this.settlementEra = settlementEra;
        this.slimefunVersion = slimefunVersion;
        this.catalogDigestSha256 = catalogDigestSha256;
        this.approvalId = approvalId;
        this.approvalDigestSha256 = approvalDigestSha256;
        this.lines = List.copyOf(sorted);
    }

    /**
     * Freezes evidence for one personal choice option after verifying the supplied frozen catalog,
     * approval and settlement context agree with each other. This method does NOT evaluate player
     * eligibility and does NOT write anything; callers must have already run the live resolver for
     * the claiming player and must persist the result atomically with the existing claim lock.
     */
    public static SlimefunFrozenChoiceEvidence freezeForPersonalChoice(
            FrozenCatalog catalog,
            FrozenApproval approval,
            SettlementContext settlement,
            String seasonId,
            int chapterId,
            UUID player,
            String receiptId,
            String choiceId,
            List<RewardLine> rewardLines) {
        if (catalog == null) throw new IllegalArgumentException("CATALOG_MISSING");
        if (approval == null) throw new IllegalArgumentException("APPROVAL_MISSING");
        if (settlement == null) throw new IllegalArgumentException("SETTLEMENT_MISSING");
        List<EvidenceLine> converted = new ArrayList<>();
        if (rewardLines != null) {
            for (RewardLine line : rewardLines) {
                if (line == null) {
                    converted.add(null);
                    continue;
                }
                converted.add(new EvidenceLine(line.kind(), line.id(), line.quantity()));
            }
        }
        SlimefunFrozenChoiceEvidence evidence = new SlimefunFrozenChoiceEvidence(
                seasonId, chapterId, player, receiptId, choiceId,
                settlement.frozenEra(), settlement.slimefunVersion(),
                catalog.digestSha256(), approval.approvalId(), approvalDigestSha256(approval),
                converted);
        evidence.requireFrozenContext(catalog, approval, settlement);
        return evidence;
    }

    public String seasonId() { return seasonId; }
    public int chapterId() { return chapterId; }
    public UUID player() { return player; }
    public String receiptId() { return receiptId; }
    public String choiceId() { return choiceId; }
    public int settlementEra() { return settlementEra; }
    public String slimefunVersion() { return slimefunVersion; }
    public String catalogDigestSha256() { return catalogDigestSha256; }
    public String approvalId() { return approvalId; }
    public String approvalDigestSha256() { return approvalDigestSha256; }
    public List<EvidenceLine> lines() { return lines; }

    public List<EvidenceLine> slimefunLines() {
        return lines.stream().filter(l -> l.kind() == LineKind.SLIMEFUN_ITEM).toList();
    }

    /**
     * Deterministic SHA-256 of the complete frozen approval snapshot (ID, version, catalog digest,
     * and every per-id safety/research decision). The canonical bytes are length-safe for arbitrary
     * approval IDs/research keys because every field value is base64url encoded before hashing.
     */
    public static String approvalDigestSha256(FrozenApproval approval) {
        if (approval == null) throw new IllegalArgumentException("APPROVAL_MISSING");
        StringBuilder canonical = new StringBuilder(512);
        canonical.append("p3-sf-approval-digest/v1\n");
        appendDigestField(canonical, "approvalId", approval.approvalId());
        appendDigestField(canonical, "slimefunVersion", approval.slimefunVersion());
        appendDigestField(canonical, "catalogDigestSha256", approval.catalogDigestSha256());
        TreeMap<String, ApprovalEntry> sorted = new TreeMap<>(approval.entries());
        for (ApprovalEntry entry : sorted.values()) {
            if (entry == null) throw new IllegalArgumentException("null approval entry");
            appendDigestField(canonical, "entry.id", entry.slimefunId());
            appendDigestField(canonical, "entry.safetyApproved", Boolean.toString(entry.safetyApproved()));
            appendDigestField(canonical, "entry.researchMappingVerified", Boolean.toString(entry.researchMappingVerified()));
            appendDigestField(canonical, "entry.researchKind", entry.researchClaim().kind().name());
            appendDigestField(canonical, "entry.researchKey",
                    entry.researchClaim().researchKey() == null ? "" : entry.researchClaim().researchKey());
            appendDigestField(canonical, "entry.researchId",
                    entry.researchClaim().researchId() == null ? "" : Long.toString(entry.researchClaim().researchId()));
            appendDigestField(canonical, "entry.noResearchApproved", Boolean.toString(entry.noResearchApproved()));
        }
        return sha256Hex(canonical.toString());
    }

    /**
     * Canonical ASCII encoding safe for CanonicalKV values (printable ASCII, no '|', no whitespace).
     * Field order and line order are fixed; decode rejects any non-canonical spelling.
     */
    /** Value equality for an immutable, canonically encoded receipt evidence. */
    @Override public boolean equals(Object other) {
        if (this == other) return true;
        return other instanceof SlimefunFrozenChoiceEvidence e
                && chapterId == e.chapterId && settlementEra == e.settlementEra
                && seasonId.equals(e.seasonId) && player.equals(e.player)
                && receiptId.equals(e.receiptId) && choiceId.equals(e.choiceId)
                && slimefunVersion.equals(e.slimefunVersion)
                && catalogDigestSha256.equals(e.catalogDigestSha256)
                && approvalId.equals(e.approvalId)
                && approvalDigestSha256.equals(e.approvalDigestSha256) && lines.equals(e.lines);
    }
    @Override public int hashCode() {
        return Objects.hash(seasonId, chapterId, player, receiptId, choiceId, settlementEra,
                slimefunVersion, catalogDigestSha256, approvalId, approvalDigestSha256, lines);
    }

    public String encode() {
        StringBuilder sb = new StringBuilder(320);
        sb.append("v=").append(SCHEMA)
                .append(";season=").append(seasonId)
                .append(";ch=").append(chapterId)
                .append(";player=").append(player)
                .append(";receipt=").append(receiptId)
                .append(";choice=").append(choiceId)
                .append(";era=").append(settlementEra)
                .append(";sfv=").append(slimefunVersion)
                .append(";cat=").append(catalogDigestSha256)
                .append(";aid=").append(base64UrlEncode(approvalId))
                .append(";adig=").append(approvalDigestSha256)
                .append(";lines=");
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) sb.append(',');
            EvidenceLine line = lines.get(i);
            sb.append(line.kind() == LineKind.SLIMEFUN_ITEM ? 'S' : 'V')
                    .append(':').append(line.id()).append(':').append(line.quantity());
        }
        return sb.toString();
    }

    /** Strict canonical decoder. Use {@link #decodeOptional(String)} for the old-receipt absence case. */
    public static SlimefunFrozenChoiceEvidence decode(String raw) {
        if (raw == null || raw.isEmpty()) throw new IllegalArgumentException("empty evidence");
        if (raw.length() > MAX_ENCODED_CHARS) throw new IllegalArgumentException("oversized evidence");
        String[] parts = raw.split(";", -1);
        if (parts.length != FIELDS.size()) throw new IllegalArgumentException("unexpected evidence field count");
        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0 || eq == part.length() - 1) throw new IllegalArgumentException("malformed evidence field");
            String key = part.substring(0, eq);
            String value = part.substring(eq + 1);
            if (fields.putIfAbsent(key, value) != null) throw new IllegalArgumentException("duplicate evidence field: " + key);
        }
        if (!fields.keySet().equals(FIELDS)) throw new IllegalArgumentException("unknown/missing evidence field");
        if (!SCHEMA.equals(fields.get("v"))) throw new IllegalArgumentException("unsupported evidence schema");

        int chapterId = parseStrictInt(fields.get("ch"), "ch");
        UUID player = parseCanonicalUuid(fields.get("player"));
        int settlementEra = parseStrictInt(fields.get("era"), "era");
        String approvalId;
        try {
            approvalId = base64UrlDecodeStrict(fields.get("aid"));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("invalid encoded approvalId", ex);
        }

        String rawLines = fields.get("lines");
        if (rawLines == null || rawLines.isEmpty()) throw new IllegalArgumentException("empty evidence lines");
        String[] lineTokens = rawLines.split(",", -1);
        if (lineTokens.length == 0 || lineTokens.length > MAX_LINES) {
            throw new IllegalArgumentException("invalid evidence line count");
        }
        List<EvidenceLine> lines = new ArrayList<>(lineTokens.length);
        for (String token : lineTokens) {
            String[] lf = token.split(":", -1);
            if (lf.length != 3) throw new IllegalArgumentException("malformed evidence line");
            LineKind kind = switch (lf[0]) {
                case "S" -> LineKind.SLIMEFUN_ITEM;
                case "V" -> LineKind.VANILLA_MATERIAL;
                default -> throw new IllegalArgumentException("unknown evidence line kind token: " + lf[0]);
            };
            lines.add(new EvidenceLine(kind, lf[1], parseStrictInt(lf[2], "line quantity")));
        }

        SlimefunFrozenChoiceEvidence decoded = new SlimefunFrozenChoiceEvidence(
                fields.get("season"), chapterId, player, fields.get("receipt"), fields.get("choice"),
                settlementEra, fields.get("sfv"), fields.get("cat"), approvalId, fields.get("adig"), lines);
        if (!decoded.encode().equals(raw)) {
            throw new IllegalArgumentException("non-canonical evidence encoding");
        }
        return decoded;
    }

    /** Old receipts have no field; null/empty/"-" are the only accepted backward-compatible absence. */
    public static Optional<SlimefunFrozenChoiceEvidence> decodeOptional(String raw) {
        if (raw == null || raw.isEmpty() || "-".equals(raw)) return Optional.empty();
        return Optional.of(decode(raw));
    }

    /**
     * Verifies that the frozen catalog, approval snapshot and settlement context still agree with
     * this evidence. This is the mandatory pre-check before re-running the live resolver. It does
     * NOT check the player's research or the live item template.
     */
    public void requireFrozenContext(FrozenCatalog catalog, FrozenApproval approval, SettlementContext settlement) {
        if (catalog == null) throw new IllegalArgumentException("CATALOG_MISSING");
        if (approval == null) throw new IllegalArgumentException("APPROVAL_MISSING");
        if (settlement == null) throw new IllegalArgumentException("SETTLEMENT_MISSING");
        if (!catalog.digestSha256().equals(catalogDigestSha256)) {
            throw new IllegalArgumentException("CATALOG_DIGEST_MISMATCH");
        }
        if (!approval.catalogDigestSha256().equals(catalogDigestSha256)) {
            throw new IllegalArgumentException("APPROVAL_STALE");
        }
        if (!approval.approvalId().equals(approvalId)) {
            throw new IllegalArgumentException("APPROVAL_ID_MISMATCH");
        }
        if (!VERIFIED_SLIMEFUN_VERSION.equals(approval.slimefunVersion())) {
            throw new IllegalArgumentException("VERSION_MISMATCH");
        }
        if (!approvalDigestSha256(approval).equals(approvalDigestSha256)) {
            throw new IllegalArgumentException("APPROVAL_DIGEST_MISMATCH");
        }
        if (!slimefunVersion.equals(settlement.slimefunVersion())) {
            throw new IllegalArgumentException("VERSION_MISMATCH");
        }
        if (settlementEra != settlement.frozenEra()) {
            throw new IllegalArgumentException("ERA_MISMATCH");
        }
    }

    /**
     * Verifies frozen context and returns the existing pure resolver for an immediate live group
     * evaluation. The returned resolver is not a token or cached authority.
     */
    public SlimefunRewardEligibilityResolver requireAndCreateLiveResolver(
            FrozenCatalog catalog, FrozenApproval approval, SettlementContext settlement) {
        requireFrozenContext(catalog, approval, settlement);
        return new SlimefunRewardEligibilityResolver(catalog, approval, settlement);
    }

    /** Converts this evidence to the existing resolver request without adding or dropping lines. */
    public GroupRequest toGroupRequest() {
        List<RewardLine> rewardLines = lines.stream()
                .map(l -> new RewardLine(l.kind(), l.id(), l.quantity()))
                .toList();
        return new GroupRequest(choiceId, rewardLines);
    }

    /**
     * Accepts only the existing resolver's complete, all-SF-lines-eligible verdict for this exact
     * frozen line list. Any missing/extra/reordered SF verdict, pending state or block is rejected.
     */
    public boolean acceptsGroupVerdict(GroupVerdict verdict) {
        if (verdict == null || !verdict.applicable() || !verdict.selectable()
                || verdict.displayState() != DisplayState.ELIGIBLE
                || !verdict.failures().isEmpty() || verdict.primaryFailure() != null) {
            return false;
        }
        List<EvidenceLine> sfLines = slimefunLines();
        if (verdict.slimefunLineCount() != sfLines.size()
                || verdict.slimefunVerdicts().size() != sfLines.size()) {
            return false;
        }
        for (int i = 0; i < sfLines.size(); i++) {
            EvidenceLine expected = sfLines.get(i);
            CandidateVerdict actual = verdict.slimefunVerdicts().get(i);
            if (actual == null || !actual.selectable() || actual.displayState() != DisplayState.ELIGIBLE
                    || !actual.failures().isEmpty() || actual.primaryFailure() != null
                    || !expected.id().equals(actual.slimefunId())
                    || expected.quantity() != actual.quantity()
                    || actual.minEra() < 0 || actual.minEra() > settlementEra) {
                return false;
            }
        }
        return true;
    }

    /**
     * Exact equality with the existing frozen choice option map. The legacy receipt stores raw
     * id->qty only, so this also proves the explicit typed lines did not silently lose or add any
     * vanilla/SF component.
     */
    public boolean matchesFrozenOption(Map<String, Integer> frozenOption) {
        if (frozenOption == null) return false;
        TreeMap<String, Integer> expected = new TreeMap<>();
        for (EvidenceLine line : lines) expected.put(line.id(), line.quantity());
        try {
            return expected.equals(new TreeMap<>(frozenOption));
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * Verifies the evidence belongs to the exact existing personal-choice receipt currently being
     * claimed. The unique receipt ID and locked choice are the only claim authority.
     */
    public void requireSameExistingChoiceReceipt(
            String expectedSeasonId, int expectedChapterId, UUID expectedPlayer,
            String expectedReceiptId, String lockedChoiceId) {
        if (!Objects.equals(seasonId, expectedSeasonId)
                || chapterId != expectedChapterId
                || !Objects.equals(player, expectedPlayer)
                || !Objects.equals(receiptId, expectedReceiptId)
                || !Objects.equals(choiceId, lockedChoiceId)) {
            throw new IllegalArgumentException("RECEIPT_BINDING_MISMATCH");
        }
    }

    private static int parseStrictInt(String raw, String field) {
        if (raw == null || !raw.matches("[0-9]{1,9}")) throw new IllegalArgumentException("invalid integer field: " + field);
        try {
            int value = Integer.parseInt(raw);
            if (!Integer.toString(value).equals(raw)) throw new IllegalArgumentException("non-canonical integer field: " + field);
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid integer field: " + field, ex);
        }
    }

    private static UUID parseCanonicalUuid(String raw) {
        if (raw == null) throw new IllegalArgumentException("player UUID required");
        try {
            UUID parsed = UUID.fromString(raw);
            if (!parsed.toString().equals(raw)) throw new IllegalArgumentException("non-canonical player UUID");
            return parsed;
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("invalid player UUID", ex);
        }
    }

    private static void appendDigestField(StringBuilder canonical, String name, String value) {
        if (value == null) throw new IllegalArgumentException("null approval digest field: " + name);
        canonical.append(name).append('=').append(base64UrlEncode(value)).append('\n');
    }

    private static String base64UrlEncode(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String base64UrlDecodeStrict(String encoded) {
        if (encoded == null || !encoded.matches(BASE64URL_PATTERN)) {
            throw new IllegalArgumentException("invalid base64url text");
        }
        byte[] bytes = Base64.getUrlDecoder().decode(encoded);
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        if (!base64UrlEncode(decoded).equals(encoded)) {
            throw new IllegalArgumentException("non-canonical base64url text");
        }
        return decoded;
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
