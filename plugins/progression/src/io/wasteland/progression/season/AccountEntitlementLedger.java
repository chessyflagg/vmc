package io.wasteland.progression.season;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Permanent cross-season account-bound entitlement ledger (P3-C1).
 *
 * Design & architectural rationale:
 * - Stored as a single small, bounded, versioned canonical file (`account-entitlements-v1.ledger`)
 *   reusing the existing DurableCanonicalStore (atomic temp+fsync+rename, SHA-256 tail, file lock,
 *   Copy-on-Write commit, sticky fault). Zero second database and zero long-running daemon.
 * - Independent of per-season `season-<seasonId>-v1.ledger` so earned coupons and permanent
 *   entitlement units survive season resets intact, while deduplicating source receipt IDs
 *   across restarts and across seasons.
 *
 * Hard invariants:
 * - TPA_COOLDOWN_COUPON has NO holding cap (checked long arithmetic only; never capped, never NBT).
 * - Account-bound by player UUID; never encoded as item NBT; never auto-consumed.
 * - Distinguishes CONSUMABLE_COUPON vs PERMANENT_UNIT vs UNRESOLVED_STUB (stubs cannot be granted
 *   as numeric balances and are never flattened into Bukkit Materials).
 * - Grants are idempotent by unique `sourceReceiptId` across restarts/seasons: if the source
 *   receipt was left IN_FLIGHT after a crash while the account grant already persisted, readback
 *   confirms ALREADY_APPLIED_IDEMPOTENT so the source can reconcile to DONE without double-granting.
 * - Consumption uses durable two-phase reserveConsume -> commitConsume / releaseConsume:
 *   duplicate txId never double-spends; cancel/failed arrival releases reservation (0 consumed);
 *   verified arrival decrements balance by exact amount; unclear crash stays PENDING until
 *   explicit reconciliation (no blind auto-retry).
 */
public final class AccountEntitlementLedger implements AutoCloseable {
    public static final String HEADER = "P3-ACCOUNT-ENTITLEMENTS|1";
    public static final String DEFAULT_FILENAME = "account-entitlements-v1.ledger";
    /** Passive high-watermark monitoring threshold (75% of DurableCanonicalStore's 32 MiB ceiling). */
    public static final int HIGH_WATERMARK_BYTES = (DurableCanonicalStore.MAX_FILE_BYTES / 4) * 3;

    private static final String SAFE_TOKEN_RE = "[A-Za-z0-9_.:-]{1,128}";
    private static final String SAFE_PURPOSE_RE = "[A-Za-z0-9_.:-]{1,64}";
    private static final Set<String> TX_FIELDS = Set.of("player", "kind", "amount", "purpose", "state");
    private static final Set<String> GRANT_FIELDS = Set.of("player", "items");

    public enum EntitlementCategory {
        CONSUMABLE_COUPON,
        PERMANENT_UNIT,
        UNRESOLVED_STUB
    }

    public enum EntitlementKind {
        TPA_COOLDOWN_COUPON(EntitlementCategory.CONSUMABLE_COUPON, true, "TPA免冷却券"),
        MOUNT_RESCUE_COUPON(EntitlementCategory.CONSUMABLE_COUPON, true, "坐骑救援券"),
        CAMP_RESET_COUPON(EntitlementCategory.CONSUMABLE_COUPON, true, "重设营地抵扣券"),
        PUBLIC_ROUTE_COUPON(EntitlementCategory.CONSUMABLE_COUPON, true, "公共航线券"),
        ERA_COORD_COUPON(EntitlementCategory.CONSUMABLE_COUPON, true, "时代坐标券"),
        EXTRA_LAND_CHUNK(EntitlementCategory.PERMANENT_UNIT, false, "额外领地区块额度"),
        EXTRA_WARP_SLOT(EntitlementCategory.PERMANENT_UNIT, false, "额外传送点槽位额度"),
        MEMENTO_STUB(EntitlementCategory.UNRESOLVED_STUB, false, "纪念藏品（待原生实现）"),
        PET_STUB(EntitlementCategory.UNRESOLVED_STUB, false, "装饰伙伴（待原生实现）"),
        TECH_BOX_STUB(EntitlementCategory.UNRESOLVED_STUB, false, "科技盲盒（待原生实现）");

        private final EntitlementCategory category;
        private final boolean noHoldingCap;
        private final String displayNameZh;

        EntitlementKind(EntitlementCategory category, boolean noHoldingCap, String displayNameZh) {
            this.category = category;
            this.noHoldingCap = noHoldingCap;
            this.displayNameZh = displayNameZh;
        }

        public EntitlementCategory category() { return category; }
        public boolean hasNoHoldingCap() { return noHoldingCap; }
        public boolean isGrantableNumeric() { return category != EntitlementCategory.UNRESOLVED_STUB; }
        public boolean isConsumable() { return category == EntitlementCategory.CONSUMABLE_COUPON; }
        public String displayNameZh() { return displayNameZh; }

        public static Optional<EntitlementKind> fromKey(String key) {
            if (key == null) return Optional.empty();
            try {
                return Optional.of(EntitlementKind.valueOf(key));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
        }
    }

    public enum GrantOutcome {
        APPLIED,
        ALREADY_APPLIED_IDEMPOTENT
    }

    public record GrantResult(GrantOutcome outcome, String sourceReceiptId, UUID player, Map<EntitlementKind, Long> granted) {}

    /** Own-account read-only history record; never cross-account. */
    public record AppliedGrant(String sourceReceiptId, UUID player, Map<EntitlementKind, Long> granted) {}

    public enum ConsumeTxState { PENDING, COMMITTED, RELEASED }

    public record ConsumeTx(String txId, UUID player, EntitlementKind kind, long amount, String purpose, ConsumeTxState state) {}

    public enum ReserveOutcome {
        RESERVED,
        DUPLICATE_TX,
        INSUFFICIENT_BALANCE,
        NOT_CONSUMABLE
    }

    public record ReserveResult(ReserveOutcome outcome, ConsumeTx tx, long availableAfter) {}

    public record PlayerAccountView(
            UUID player,
            Map<EntitlementKind, Long> totalBalances,
            Map<EntitlementKind, Long> reservedBalances,
            Map<EntitlementKind, Long> availableBalances,
            List<ConsumeTx> pendingTransactions) {}

    private final DurableCanonicalStore store;
    private TreeMap<String, String> state;

    private AccountEntitlementLedger(DurableCanonicalStore store, TreeMap<String, String> state) {
        this.store = store;
        this.state = state;
    }

    public static AccountEntitlementLedger createNew(Path path) throws DurableCanonicalStore.StoreException {
        TreeMap<String, String> kv = new TreeMap<>();
        kv.put("schema", "1");
        DurableCanonicalStore s = DurableCanonicalStore.createNew(path, CanonicalKV.encode(HEADER, kv));
        return new AccountEntitlementLedger(s, kv);
    }

    public static AccountEntitlementLedger openExisting(Path path) throws DurableCanonicalStore.StoreException {
        DurableCanonicalStore s = DurableCanonicalStore.openExisting(path);
        boolean ok = false;
        try {
            TreeMap<String, String> kv = CanonicalKV.decode(HEADER, s.currentBody());
            if (!"1".equals(kv.get("schema"))) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "unsupported account entitlement schema: " + kv.get("schema"));
            }
            validateCanonicalState(kv);
            ok = true;
            return new AccountEntitlementLedger(s, kv);
        } catch (DurableCanonicalStore.StoreException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "corrupt account entitlement ledger: " + ex.getMessage(), ex);
        } finally {
            if (!ok) s.close();
        }
    }

    public static AccountEntitlementLedger openOrCreate(Path path) throws DurableCanonicalStore.StoreException {
        return Files.exists(path) ? openExisting(path) : createNew(path);
    }

    private static String requireCanonicalUuid(String raw, String context) throws DurableCanonicalStore.StoreException {
        if (raw == null) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "null UUID in " + context);
        }
        UUID parsed;
        try {
            parsed = UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid UUID in " + context + ": " + raw, ex);
        }
        if (!parsed.toString().equals(raw)) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "non-canonical UUID in " + context + ": " + raw);
        }
        return raw;
    }

    /**
     * Full strict schema & double-entry accounting verification on openExisting (fail-closed):
     * 1. Legal key whitelist: ONLY schema, bal.<uuid>.<kind>, res.<uuid>.<kind>, grant.<id>.{player,items}, tx.<id>.{player,kind,amount,purpose,state}.
     * 2. Group completeness: zero orphan fields in any grant.* or tx.* group.
     * 3. Canonical lowercase UUIDs, safe token/purpose patterns, positive quantities, grantable/consumable kinds.
     * 4. Bidirectional res.* <-> PENDING tx equivalence (missing res.* or extra res.* both rejected).
     * 5. Double-entry balance recomputation: every bal.<uuid>.<kind> MUST equal sum(grants) - sum(COMMITTED consumes),
     *    checked for overflow/underflow, and reserved <= balance.
     */
    private static void validateCanonicalState(TreeMap<String, String> kv) throws DurableCanonicalStore.StoreException {
        Map<String, Long> storedBal = new HashMap<>();
        Map<String, Long> storedRes = new HashMap<>();
        Map<String, Set<String>> grantGroups = new HashMap<>();
        Map<String, Set<String>> txGroups = new HashMap<>();

        // Pass 1: Strict key whitelist & per-field syntactic validation
        for (var e : kv.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if ("schema".equals(k)) {
                if (!"1".equals(v)) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "unsupported schema: " + v);
                }
            } else if (k.startsWith("bal.")) {
                String[] parts = k.split("\\.", -1);
                if (parts.length != 3) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "malformed bal key: " + k);
                }
                requireCanonicalUuid(parts[1], k);
                EntitlementKind kind = EntitlementKind.valueOf(parts[2]);
                if (!kind.isGrantableNumeric()) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "non-grantable stub kind in bal: " + k);
                }
                long qty = Long.parseLong(v);
                if (qty < 0L) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "negative balance: " + k);
                }
                storedBal.put(parts[1] + "." + kind.name(), qty);
            } else if (k.startsWith("res.")) {
                String[] parts = k.split("\\.", -1);
                if (parts.length != 3) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "malformed res key: " + k);
                }
                requireCanonicalUuid(parts[1], k);
                EntitlementKind kind = EntitlementKind.valueOf(parts[2]);
                if (!kind.isConsumable()) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "non-consumable kind in res: " + k);
                }
                long qty = Long.parseLong(v);
                if (qty <= 0L) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "non-positive reserved entry: " + k);
                }
                storedRes.put(parts[1] + "." + kind.name(), qty);
            } else if (k.startsWith("grant.")) {
                int lastDot = k.lastIndexOf('.');
                if (lastDot <= "grant.".length()) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "malformed grant key: " + k);
                }
                String gid = k.substring("grant.".length(), lastDot);
                String field = k.substring(lastDot + 1);
                if (!gid.matches(SAFE_TOKEN_RE) || !GRANT_FIELDS.contains(field)) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "illegal grant key/field: " + k);
                }
                grantGroups.computeIfAbsent(gid, x -> new HashSet<>()).add(field);
            } else if (k.startsWith("tx.")) {
                int lastDot = k.lastIndexOf('.');
                if (lastDot <= "tx.".length()) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "malformed tx key: " + k);
                }
                String txId = k.substring("tx.".length(), lastDot);
                String field = k.substring(lastDot + 1);
                if (!txId.matches(SAFE_TOKEN_RE) || !TX_FIELDS.contains(field)) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "illegal tx key/field: " + k);
                }
                txGroups.computeIfAbsent(txId, x -> new HashSet<>()).add(field);
            } else if (k.startsWith("route.")) {
                String[] parts=k.split("\\.",-1);
                if(parts.length!=4||!parts[1].matches("[A-Za-z0-9_-]{1,64}")||!parts[2].matches("[a-z0-9_]{1,48}")||!"VISITED".equals(v))
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,"invalid public route visit");
                requireCanonicalUuid(parts[3], "route player");
            } else if (k.startsWith("land.")) {
                // Optional v1 extension, strictly validated below; no numeric coupon changes.
            } else {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "unknown key in account ledger: " + k);
            }
        }
        LandRewardState.validate(kv);

        // Pass 2: Validate grant groups & accumulate expected balances
        Map<String, Long> expectedBal = new HashMap<>();
        for (var gEntry : grantGroups.entrySet()) {
            String gid = gEntry.getKey();
            if (!gEntry.getValue().equals(GRANT_FIELDS)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "incomplete/orphan grant group: " + gid);
            }
            String uStr = requireCanonicalUuid(kv.get("grant." + gid + ".player"), "grant." + gid + ".player");
            Map<EntitlementKind, Long> items = decodeEntitlements(kv.get("grant." + gid + ".items"));
            if (items.isEmpty()) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "empty grant items: " + gid);
            }
            for (var ie : items.entrySet()) {
                if (!ie.getKey().isGrantableNumeric()) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "unresolved stub kind in grant " + gid + ": " + ie.getKey());
                }
                String bk = uStr + "." + ie.getKey().name();
                expectedBal.merge(bk, ie.getValue(), Math::addExact);
            }
        }

        // Pass 3: Validate tx groups, subtract COMMITTED consumes from expectedBal, accumulate PENDING into recomputedRes
        Map<String, Long> recomputedRes = new HashMap<>();
        for (var tEntry : txGroups.entrySet()) {
            String txId = tEntry.getKey();
            if (!tEntry.getValue().equals(TX_FIELDS)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "incomplete/orphan tx group: " + txId);
            }
            ConsumeTx tx = parseConsumeTxStrict(kv, txId);
            String pk = tx.player() + "." + tx.kind().name();
            if (tx.state() == ConsumeTxState.PENDING) {
                recomputedRes.merge(pk, tx.amount(), Math::addExact);
            } else if (tx.state() == ConsumeTxState.COMMITTED) {
                long cur = expectedBal.getOrDefault(pk, 0L);
                long after = Math.subtractExact(cur, tx.amount());
                if (after < 0L) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "committed consumes exceed total grants for " + pk);
                }
                expectedBal.put(pk, after);
            }
        }

        // Pass 4: Bidirectional res.* <-> PENDING tx equivalence
        if (!storedRes.equals(recomputedRes)) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "reserved map mismatch with PENDING txs: stored=" + storedRes + " recomputed=" + recomputedRes);
        }

        // Pass 5: Exact double-entry balance equality & reserved <= balance
        Set<String> allBalKeys = new HashSet<>(storedBal.keySet());
        allBalKeys.addAll(expectedBal.keySet());
        allBalKeys.addAll(recomputedRes.keySet());
        for (String pk : allBalKeys) {
            long stored = storedBal.getOrDefault(pk, 0L);
            long expected = expectedBal.getOrDefault(pk, 0L);
            if (stored != expected) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "balance mismatch for " + pk + ": stored=" + stored + " expected(grants-committed)=" + expected);
            }
            long res = recomputedRes.getOrDefault(pk, 0L);
            if (res > expected) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "reserved exceeds balance for " + pk + ": reserved=" + res + " balance=" + expected);
            }
        }
    }

    private static ConsumeTx parseConsumeTxStrict(TreeMap<String, String> kv, String txId)
            throws DurableCanonicalStore.StoreException {
        if (txId == null || !txId.matches(SAFE_TOKEN_RE)) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid txId: " + txId);
        }
        String p = "tx." + txId + ".";
        String uStr = requireCanonicalUuid(kv.get(p + "player"), p + "player");
        EntitlementKind kind = EntitlementKind.valueOf(Objects.requireNonNull(kv.get(p + "kind"), "missing tx kind"));
        if (!kind.isConsumable()) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "non-consumable kind in tx " + txId + ": " + kind);
        }
        long amount = Long.parseLong(Objects.requireNonNull(kv.get(p + "amount"), "missing tx amount"));
        if (amount <= 0L) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "non-positive amount in tx " + txId + ": " + amount);
        }
        String purpose = Objects.requireNonNull(kv.get(p + "purpose"), "missing tx purpose");
        if (!purpose.matches(SAFE_PURPOSE_RE)) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "invalid purpose in tx " + txId + ": " + purpose);
        }
        ConsumeTxState st = ConsumeTxState.valueOf(Objects.requireNonNull(kv.get(p + "state"), "missing tx state"));
        return new ConsumeTx(txId, UUID.fromString(uStr), kind, amount, purpose, st);
    }

    private static ConsumeTx parseConsumeTx(TreeMap<String, String> kv, String txId) {
        String p = "tx." + txId + ".";
        return new ConsumeTx(
                txId,
                UUID.fromString(Objects.requireNonNull(kv.get(p + "player"), "missing tx player")),
                EntitlementKind.valueOf(Objects.requireNonNull(kv.get(p + "kind"), "missing tx kind")),
                Long.parseLong(Objects.requireNonNull(kv.get(p + "amount"), "missing tx amount")),
                Objects.requireNonNull(kv.get(p + "purpose"), "missing tx purpose"),
                ConsumeTxState.valueOf(Objects.requireNonNull(kv.get(p + "state"), "missing tx state")));
    }

    /** Passive size & high-watermark monitoring (no daemon, no auto-deletion of tombstones, no coupon holding cap). */
    public synchronized int currentCanonicalByteSize() {
        return CanonicalKV.encode(HEADER, state).length();
    }

    public synchronized boolean isHighWatermarkReached() {
        return currentCanonicalByteSize() >= HIGH_WATERMARK_BYTES;
    }

    public synchronized void setFaultHook(DurableCanonicalStore.FaultHook hook) { store.setFaultHook(hook); }
    public synchronized Optional<String> fault() { return store.fault(); }

    public synchronized long balance(UUID player, EntitlementKind kind) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(kind, "kind");
        return Long.parseLong(state.getOrDefault("bal." + player + "." + kind.name(), "0"));
    }

    public synchronized long reserved(UUID player, EntitlementKind kind) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(kind, "kind");
        return Long.parseLong(state.getOrDefault("res." + player + "." + kind.name(), "0"));
    }

    public synchronized long available(UUID player, EntitlementKind kind) {
        return Math.subtractExact(balance(player, kind), reserved(player, kind));
    }

    public synchronized boolean hasAppliedGrant(String sourceReceiptId, UUID expectedPlayer, Map<EntitlementKind, Long> expectedGrants) {
        if (sourceReceiptId == null || expectedPlayer == null || expectedGrants == null) return false;
        String storedPlayer = state.get("grant." + sourceReceiptId + ".player");
        String storedItems = state.get("grant." + sourceReceiptId + ".items");
        if (storedPlayer == null || storedItems == null) return false;
        return expectedPlayer.toString().equals(storedPlayer)
                && encodeEntitlements(expectedGrants).equals(storedItems);
    }

    /**
     * Read-only own-account grant history (receipts already persisted in this ledger, across seasons).
     * Returns ONLY grants whose owner equals ownPlayer; other accounts are never exposed.
     */
    private static String routeKey(String seasonId,String routeId,UUID player){
        if(seasonId==null||!seasonId.matches("[A-Za-z0-9_-]{1,64}")||routeId==null||!routeId.matches("[a-z0-9_]{1,48}")||player==null)
            throw new IllegalArgumentException("invalid route visit key");
        return "route."+seasonId+"."+routeId+"."+player;
    }
    /** Internal native observer writes once per known public station; no currency or score grant. */
    public synchronized boolean recordVerifiedPublicRouteVisit(String seasonId,String routeId,UUID player){
        if(fault().isPresent())return false;
        String key=routeKey(seasonId,routeId,player);
        if(state.containsKey(key))return true;
        if(isHighWatermarkReached())return false;
        TreeMap<String,String> next=new TreeMap<>(state);next.put(key,"VISITED");
        store.persistBody(CanonicalKV.encode(HEADER,next));state=next;return true;
    }
    public synchronized boolean personallyVisitedPublicRoute(String seasonId,String routeId,UUID player){
        return fault().isEmpty()&&"VISITED".equals(state.get(routeKey(seasonId,routeId,player)));
    }
    public synchronized List<AppliedGrant> ownAppliedGrants(UUID ownPlayer) {
        Objects.requireNonNull(ownPlayer, "ownPlayer");
        String expected = ownPlayer.toString();
        List<AppliedGrant> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            String k = e.getKey();
            if (!k.startsWith("grant.") || !k.endsWith(".player")) continue;
            if (!expected.equals(e.getValue())) continue;
            String gid = k.substring("grant.".length(), k.length() - ".player".length());
            String items = state.get("grant." + gid + ".items");
            if (items == null) continue; // strict open validation guarantees completeness
            Map<EntitlementKind, Long> decoded = decodeEntitlements(items);
            out.add(new AppliedGrant(gid, ownPlayer, Collections.unmodifiableMap(new LinkedHashMap<>(decoded))));
        }
        out.sort(Comparator.comparing(AppliedGrant::sourceReceiptId));
        return List.copyOf(out);
    }

    /**
     * Source-verified durable idempotent grant (survives restarts & season switches).
     * - TPA_COOLDOWN_COUPON has NO holding cap (checked long arithmetic only).
     * - Duplicate `sourceReceiptId` with identical player+grants returns ALREADY_APPLIED_IDEMPOTENT.
     * - Duplicate `sourceReceiptId` with conflicting player/grants throws IllegalStateException (fail-closed).
     * - Rejects UNRESOLVED_STUB kinds or non-positive amounts.
     */
    public synchronized GrantResult grantFromVerifiedReceipt(
            String sourceReceiptId, UUID player, Map<EntitlementKind, Long> grants) {
        if (sourceReceiptId == null || !sourceReceiptId.matches(SAFE_TOKEN_RE)) {
            throw new IllegalArgumentException("invalid sourceReceiptId: " + sourceReceiptId);
        }
        Objects.requireNonNull(player, "player");
        if (grants == null || grants.isEmpty()) {
            throw new IllegalArgumentException("grants must be non-empty");
        }
        EnumMap<EntitlementKind, Long> validated = new EnumMap<>(EntitlementKind.class);
        for (var e : grants.entrySet()) {
            EntitlementKind k = Objects.requireNonNull(e.getKey(), "null EntitlementKind");
            if (!k.isGrantableNumeric()) {
                throw new IllegalArgumentException("cannot numerically grant unresolved stub kind: " + k);
            }
            Long qty = e.getValue();
            if (qty == null || qty <= 0L) {
                throw new IllegalArgumentException("grant quantity must be > 0 for " + k + ", got " + qty);
            }
            validated.put(k, qty);
        }

        String gpKey = "grant." + sourceReceiptId + ".player";
        String giKey = "grant." + sourceReceiptId + ".items";
        String encoded = encodeEntitlements(validated);
        if (state.containsKey(gpKey)) {
            if (player.toString().equals(state.get(gpKey)) && encoded.equals(state.get(giKey))) {
                return new GrantResult(GrantOutcome.ALREADY_APPLIED_IDEMPOTENT, sourceReceiptId, player,
                        Collections.unmodifiableMap(validated));
            }
            throw new IllegalStateException("GRANT_CONFLICT: sourceReceiptId already applied with different player/grants: " + sourceReceiptId);
        }

        TreeMap<String, String> next = new TreeMap<>(state);
        for (var e : validated.entrySet()) {
            String bk = "bal." + player + "." + e.getKey().name();
            long cur = Long.parseLong(next.getOrDefault(bk, "0"));
            long updated = Math.addExact(cur, e.getValue()); // checked long arithmetic, NO holding cap on TPA coupon!
            next.put(bk, Long.toString(updated));
        }
        next.put(gpKey, player.toString());
        next.put(giKey, encoded);

        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return new GrantResult(GrantOutcome.APPLIED, sourceReceiptId, player, Collections.unmodifiableMap(validated));
    }

    /**
     * Phase 1 of account-bound coupon consumption: durably reserves `amount` for `purpose` under unique `txId`.
     * Does NOT decrement balance until commitConsume(txId, true).
     */
    public synchronized ReserveResult reserveConsume(
            String txId, UUID player, EntitlementKind kind, long amount, String purpose) {
        if (txId == null || !txId.matches(SAFE_TOKEN_RE)) throw new IllegalArgumentException("invalid txId");
        if (purpose == null || !purpose.matches(SAFE_PURPOSE_RE)) throw new IllegalArgumentException("invalid purpose");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(kind, "kind");
        if (amount <= 0L) throw new IllegalArgumentException("amount must be > 0");
        if (!kind.isConsumable()) {
            return new ReserveResult(ReserveOutcome.NOT_CONSUMABLE, null, available(player, kind));
        }
        if (state.containsKey("tx." + txId + ".state")) {
            return new ReserveResult(ReserveOutcome.DUPLICATE_TX, parseConsumeTx(state, txId), available(player, kind));
        }
        long avail = available(player, kind);
        if (avail < amount) {
            return new ReserveResult(ReserveOutcome.INSUFFICIENT_BALANCE, null, avail);
        }

        TreeMap<String, String> next = new TreeMap<>(state);
        String rk = "res." + player + "." + kind.name();
        long newRes = Math.addExact(reserved(player, kind), amount);
        next.put(rk, Long.toString(newRes));
        String p = "tx." + txId + ".";
        next.put(p + "player", player.toString());
        next.put(p + "kind", kind.name());
        next.put(p + "amount", Long.toString(amount));
        next.put(p + "purpose", purpose);
        next.put(p + "state", ConsumeTxState.PENDING.name());

        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return new ReserveResult(ReserveOutcome.RESERVED, parseConsumeTx(state, txId), available(player, kind));
    }

    /**
     * Phase 2a: Verified successful arrival/action -> atomically decrements balance and reservation by exact amount.
     */
    public synchronized boolean commitConsume(String txId, boolean verifiedSuccess) {
        if (!verifiedSuccess || txId == null || !state.containsKey("tx." + txId + ".state")) return false;
        ConsumeTx tx = parseConsumeTx(state, txId);
        if (tx.state() != ConsumeTxState.PENDING) return false;

        TreeMap<String, String> next = new TreeMap<>(state);
        String bk = "bal." + tx.player() + "." + tx.kind().name();
        String rk = "res." + tx.player() + "." + tx.kind().name();
        long newBal = Math.subtractExact(Long.parseLong(next.getOrDefault(bk, "0")), tx.amount());
        long newRes = Math.subtractExact(Long.parseLong(next.getOrDefault(rk, "0")), tx.amount());
        if (newBal < 0 || newRes < 0 || newRes > newBal) {
            throw new IllegalStateException("consume commit invariant violation for " + txId);
        }
        next.put(bk, Long.toString(newBal));
        if (newRes == 0L) next.remove(rk); else next.put(rk, Long.toString(newRes));
        next.put("tx." + txId + ".state", ConsumeTxState.COMMITTED.name());

        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    /**
     * Phase 2b: Cancelled or failed arrival -> releases reservation WITHOUT decrementing balance (0 consumed).
     */
    public synchronized boolean releaseConsume(String txId, String reason) {
        if (txId == null || !state.containsKey("tx." + txId + ".state")) return false;
        ConsumeTx tx = parseConsumeTx(state, txId);
        if (tx.state() != ConsumeTxState.PENDING) return false;

        TreeMap<String, String> next = new TreeMap<>(state);
        String rk = "res." + tx.player() + "." + tx.kind().name();
        long newRes = Math.subtractExact(Long.parseLong(next.getOrDefault(rk, "0")), tx.amount());
        if (newRes < 0) throw new IllegalStateException("consume release invariant violation for " + txId);
        if (newRes == 0L) next.remove(rk); else next.put(rk, Long.toString(newRes));
        next.put("tx." + txId + ".state", ConsumeTxState.RELEASED.name());

        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    public synchronized Optional<ConsumeTx> consumeTx(String txId) {
        if (txId == null || !state.containsKey("tx." + txId + ".state")) return Optional.empty();
        return Optional.of(parseConsumeTx(state, txId));
    }

    public synchronized List<ConsumeTx> listPendingConsumeTxs() {
        List<ConsumeTx> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            if (e.getKey().startsWith("tx.") && e.getKey().endsWith(".state")
                    && ConsumeTxState.PENDING.name().equals(e.getValue())) {
                String txId = e.getKey().substring("tx.".length(), e.getKey().length() - ".state".length());
                out.add(parseConsumeTx(state, txId));
            }
        }
        return List.copyOf(out);
    }

    /** Strictly scoped own-player read-only view (zero cross-account leakage). */
    public synchronized PlayerAccountView playerView(UUID ownPlayer) {
        Objects.requireNonNull(ownPlayer, "ownPlayer");
        EnumMap<EntitlementKind, Long> total = new EnumMap<>(EntitlementKind.class);
        EnumMap<EntitlementKind, Long> res = new EnumMap<>(EntitlementKind.class);
        EnumMap<EntitlementKind, Long> avail = new EnumMap<>(EntitlementKind.class);
        for (EntitlementKind k : EntitlementKind.values()) {
            if (!k.isGrantableNumeric()) continue;
            long b = balance(ownPlayer, k);
            long r = reserved(ownPlayer, k);
            if (b > 0 || r > 0) {
                total.put(k, b);
                res.put(k, r);
                avail.put(k, Math.subtractExact(b, r));
            }
        }
        List<ConsumeTx> ownPending = listPendingConsumeTxs().stream()
                .filter(tx -> ownPlayer.equals(tx.player()))
                .toList();
        return new PlayerAccountView(
                ownPlayer,
                Collections.unmodifiableMap(total),
                Collections.unmodifiableMap(res),
                Collections.unmodifiableMap(avail),
                ownPending);
    }

    public static String encodeEntitlements(Map<EntitlementKind, Long> map) {
        if (map == null || map.isEmpty()) return "-";
        TreeMap<String, Long> sorted = new TreeMap<>();
        for (var e : map.entrySet()) sorted.put(e.getKey().name(), e.getValue());
        StringBuilder sb = new StringBuilder();
        for (var e : sorted.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    public static Map<EntitlementKind, Long> decodeEntitlements(String raw) {
        if (raw == null || raw.isEmpty() || "-".equals(raw)) return Map.of();
        EnumMap<EntitlementKind, Long> out = new EnumMap<>(EntitlementKind.class);
        for (String pair : raw.split(",", -1)) {
            String[] kv = pair.split(":", -1);
            if (kv.length != 2) throw new IllegalArgumentException("bad entitlement entry: " + pair);
            EntitlementKind k = EntitlementKind.valueOf(kv[0]);
            long q = Long.parseLong(kv[1]);
            if (q <= 0L) throw new IllegalArgumentException("non-positive entitlement qty: " + pair);
            if (out.putIfAbsent(k, q) != null) throw new IllegalArgumentException("duplicate entitlement kind: " + k);
        }
        return Collections.unmodifiableMap(out);
    }

    /** Read-only immutable plan; never accepted as an input authorization. */
    public record LandPlanView(String season, int chapter, String bindingHash, String settlementHash,
                               Map<UUID, Integer> units, int unallocated) {
        public LandPlanView { units = Collections.unmodifiableMap(new LinkedHashMap<>(units)); }
    }
    public record LandReserveOutcome(Status status, LandPlanView plan, List<UUID> missingBaseline) {
        public enum Status { PLANNED, PENDING_BASELINE }
        public LandReserveOutcome { missingBaseline = List.copyOf(missingBaseline); }
        public boolean planned() { return status == Status.PLANNED; }
    }

    public synchronized Optional<LandPlanView> landPlan(String season, int chapter) {
        String raw = state.get(LandRewardState.planKey(season, chapter));
        if (raw == null) return Optional.empty();
        var p = LandRewardState.decodePlan(raw);
        return Optional.of(new LandPlanView(p.season(), p.chapter(), p.binding(), p.source(),
                p.units(), p.unallocated()));
    }

    /** Durable cumulative permanent land units earned by this account (all seasons). */
    public synchronized long landEarnedUnits(UUID player) {
        Objects.requireNonNull(player);
        return LandRewardState.earned(state, player);
    }

    /** Missing first baselines for a pending chapter; empty Optional when no request exists. */
    public synchronized Optional<List<UUID>> landMissingBaselines(String season, int chapter) {
        var r = LandRewardState.request(state, season, chapter);
        return r == null ? Optional.empty() : Optional.of(LandRewardState.missing(r));
    }

    public synchronized String landReceiptStatus(String season, int chapter, UUID player) {
        String raw = state.get(LandRewardState.planKey(season, chapter));
        if (raw == null) {
            var r = LandRewardState.request(state, season, chapter);
            return r != null && LandRewardState.missing(r).contains(player) ? "PENDING_VERIFICATION" : "NONE";
        }
        var p = LandRewardState.decodePlan(raw);
        return p.units().containsKey(player) ? "AWARDED" : "NONE";
    }

    /** Last snapshot verified on the primary thread with our own attachment removed. */
    public synchronized Optional<NativeLandEntitlementPort.Snapshot> landBaseline(UUID player) {
        String raw = state.get("land.snapshot." + Objects.requireNonNull(player));
        return raw == null ? Optional.empty() : Optional.of(LandRewardState.snapshot(raw));
    }

    private void commitLand(TreeMap<String, String> next) {
        LandRewardState.validate(next);
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
    }

    private static long nextLandSequence(Map<String, String> current) {
        return LandRewardState.plans(current).size() + 1L;
    }

    private static LandRewardState.Plan buildPlan(LandRewardState.Request r, long sequence, Map<String, String> current) {
        List<LandRewardAllocator.Candidate> candidates = new ArrayList<>();
        {
            for (UUID u : LandRewardState.eligibleOrdered(r)) {
                var snap = r.baselines().get(u);
                if (snap == null || !u.equals(snap.player())) throw new IllegalStateException("LAND_BASELINE_MISSING");
                candidates.add(new LandRewardAllocator.Candidate(u, r.source().scores().get(u),
                        r.source().prior().getOrDefault(u, 0), snap.total(), LandRewardState.earned(current, u)));
            }
        }
        var allocation = LandRewardAllocator.compute((r.chapter() - 1) / 4, candidates);
        return new LandRewardState.Plan(r.season(), r.chapter(), r.source().binding(), r.source().digest(),
                sequence, candidates, allocation.units(), allocation.unallocated());
    }

    private static void bookPlan(TreeMap<String, String> next, LandRewardState.Plan plan) {
        next.put(LandRewardState.planKey(plan.season(), plan.chapter()), LandRewardState.encode(plan));
        for (var e : plan.units().entrySet()) {
            long updated = Math.addExact(LandRewardState.earned(next, e.getKey()), e.getValue());
            if (updated > LandRewardAllocator.CAP) throw new IllegalStateException("LAND_CAP_INVARIANT");
            next.put("land.earned." + e.getKey(), Long.toString(updated));
        }
    }

    /** Recheck actual frozen settlement evidence before authorizing any projection/new chapter. */
    synchronized void verifyLandSources(SeasonLedger season) {
        if (season.fault().isPresent()) throw new IllegalStateException("SEASON_FAULT");
        for (var r : LandRewardState.requests(state)) {
            // Historical season facts remain durable and count in cumulative earned; they are not reissued.
            if (!r.season().equals(season.activeSeasonId())) continue;
            if (!r.source().equals(LandRewardState.source(season, r.chapter())))
                throw new IllegalStateException("LAND_SETTLEMENT_BINDING_MISMATCH");
        }
    }

    /**
     * Atomic whole-chapter booking, or a frozen pending request when any eligible baseline is missing.
     * Only ledger chapter identity is accepted; no arbitrary UUID/amount input and no native calls here.
     */
    synchronized LandReserveOutcome reserveLand(SeasonLedger season, int chapter) {
        if (fault().isPresent()) throw new IllegalStateException("ACCOUNT_FAULT");
        var source = LandRewardState.source(season, chapter);
        String sid = season.activeSeasonId();
        String key = LandRewardState.planKey(sid, chapter);
        if (state.containsKey(key)) throw new IllegalStateException("LAND_CHAPTER_ALREADY_RESERVED");
        for (int c = 1; c < chapter; c++) if (!state.containsKey(LandRewardState.planKey(sid, c)))
            throw new IllegalStateException("LAND_PREVIOUS_CHAPTER_NOT_PLANNED");
        {
            var probe = new LandRewardState.Request(sid, chapter, source, Map.of());
            for (UUID u : LandRewardState.eligibleOrdered(probe))
                if (balance(u, EntitlementKind.EXTRA_LAND_CHUNK) != 0)
                    throw new IllegalStateException("LEGACY_LAND_MAPPING_UNKNOWN");
        }
        var existing = LandRewardState.request(state, sid, chapter);
        if (existing != null) {
            if (!existing.source().equals(source)) throw new IllegalStateException("LAND_SETTLEMENT_BINDING_MISMATCH");
            // Before a chapter is finally planned, use each candidate's LAST verified snapshot (latest rights).
            Map<UUID, NativeLandEntitlementPort.Snapshot> refreshed = new LinkedHashMap<>(existing.baselines());
            boolean changed = false;
            for (UUID u : LandRewardState.eligibleOrdered(existing)) {
                String raw = state.get("land.snapshot." + u);
                if (raw == null) continue;
                var snap = LandRewardState.snapshot(raw);
                if (!u.equals(snap.player())) throw new IllegalStateException("LAND_SNAPSHOT_OWNER");
                if (!snap.equals(refreshed.put(u, snap))) changed = true;
            }
            var current = changed
                    ? new LandRewardState.Request(sid, chapter, existing.source(), refreshed) : existing;
            List<UUID> miss = LandRewardState.missing(current);
            TreeMap<String, String> next = new TreeMap<>(state);
            if (changed) next.put(LandRewardState.requestKey(sid, chapter), LandRewardState.encode(current));
            if (!miss.isEmpty()) {
                if (changed) commitLand(next);
                return new LandReserveOutcome(LandReserveOutcome.Status.PENDING_BASELINE, null, miss);
            }
            bookPlan(next, buildPlan(current, nextLandSequence(next), next));
            commitLand(next);
            return new LandReserveOutcome(LandReserveOutcome.Status.PLANNED, landPlan(sid, chapter).orElseThrow(), List.of());
        }
        Map<UUID, NativeLandEntitlementPort.Snapshot> baselines = new LinkedHashMap<>();
        {
            for (UUID u : LandRewardState.eligibleOrdered(new LandRewardState.Request(sid, chapter, source, Map.of()))) {
                String raw = state.get("land.snapshot." + u);
                if (raw == null) continue;
                var snap = LandRewardState.snapshot(raw);
                if (!u.equals(snap.player())) throw new IllegalStateException("LAND_SNAPSHOT_OWNER");
                baselines.put(u, snap);
            }
        }
        var request = new LandRewardState.Request(sid, chapter, source, baselines);
        List<UUID> miss = LandRewardState.missing(request);
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(LandRewardState.requestKey(sid, chapter), LandRewardState.encode(request));
        if (!miss.isEmpty()) {
            commitLand(next);
            return new LandReserveOutcome(LandReserveOutcome.Status.PENDING_BASELINE, null, miss);
        }
        bookPlan(next, buildPlan(request, nextLandSequence(next), next));
        commitLand(next);
        return new LandReserveOutcome(LandReserveOutcome.Status.PLANNED, landPlan(sid, chapter).orElseThrow(), List.of());
    }

    /**
     * Persists a trusted online baseline (formula already checked by adapter) and fills matching
     * pending chapter requests; it never grants by itself (reserveChapter must recheck evidence).
     * Identical observations without pending work perform zero file writes. Never called for admin/
     * offline/untrusted reads.
     */
    synchronized void recordLandSnapshot(NativeLandEntitlementPort.Snapshot snap) {
        Objects.requireNonNull(snap);
        if (fault().isPresent()) throw new IllegalStateException("ACCOUNT_FAULT");
        String u = snap.player().toString();
        String encoded = LandRewardState.snapshot(snap);
        boolean awaiting = false;
        for (var r : LandRewardState.requests(state))
            if (LandRewardState.missing(r).contains(snap.player())) { awaiting = true; break; }
        if (encoded.equals(state.get("land.snapshot." + u)) && !awaiting) return;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("land.snapshot." + u, encoded);
        for (var r : LandRewardState.requests(state)) {
            if (!LandRewardState.missing(r).contains(snap.player())) continue;
            Map<UUID, NativeLandEntitlementPort.Snapshot> updated = new LinkedHashMap<>(r.baselines());
            updated.put(snap.player(), snap);
            next.put(LandRewardState.requestKey(r.season(), r.chapter()),
                    LandRewardState.encode(new LandRewardState.Request(r.season(), r.chapter(), r.source(), updated)));
        }
        // Recording a baseline never authorizes a grant. Retry reserveChapter with the actual SeasonLedger.
        commitLand(next);
    }

    @Override
    public void close() { store.close(); }
}
