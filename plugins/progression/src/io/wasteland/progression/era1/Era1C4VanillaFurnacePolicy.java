package io.wasteland.progression.era1;

import java.util.*;

/**
 * C4 原版公共炉路线的纯策略层。没有 Bukkit 依赖，也没有任何发奖/扣物副作用。
 * Native bridge 只能把真实 Furnace 状态、FurnaceSmeltEvent、FurnaceExtractEvent 与不可信生命周期
 * 转成这里的不可变观察值；任何字段不能同时由真实事件和登记表证明时，结果就是拒绝或失效。
 *
 * <p>关键边界：</p>
 * <ul>
 *   <li>启动（arm）只认可授权生存成员在已登记炉打开/点击/拖动后的下一 tick 真实重读结果：输入槽必须是
 *       登记原料且数量不少于 8、结果槽为空、燃料槽是煤/木炭且至少 1 个，<b>或者</b>真实
 *       {@code Furnace.getBurnTime() > 0}（支持“1 煤已在点火时消耗、燃料槽已空”的合法订单）。
 *       已燃烧证据仍必须同时满足固定登记原料与完整 8 批产出配方，不能绕过配方/输出槽检查。</li>
 *   <li>只依真实未取消的 {@code FurnaceSmeltEvent(MONITOR)} 与真实 {@code FurnaceExtractEvent}
 *       的玩家、材料、数量累计；每个事件独立 token 去重。必须累计 8 批真实熔炼且实际取出合计正好 8 个
 *       合格产出，才生成一次 {@link VerifiedOrder}。没有任意延迟/输出槽猜测检查，因此不会误拒快速取出，
 *       部分取出按真实数量累计。</li>
 *   <li>活跃订单期间，授权成员继续添入<b>同一种登记原料</b>是允许的：不重置批次/取出计数、不重复 arm、
 *       新增原料本身不计为产出；但任何错误输入/额外输出混入（污染）、非成员/非生存操作、漏斗移动、
 *       破坏/放置/爆炸、卸载、退出或超时都会使临时证据失效，失效链永不产生 VerifiedOrder。</li>
 * </ul>
 */
public final class Era1C4VanillaFurnacePolicy {
    public static final String CANDIDATE_VERSION = Era1BalanceCandidate.VERSION;
    public static final String ROUTE_ID = "vanilla_public_furnace";
    public static final String SITE_ID_PREFIX = "era1_c4_public_furnace_";
    public static final int REQUIRED_BATCHES = 8;
    public static final int MAX_OUTPUT_AMOUNT = 8;
    public static final long EVIDENCE_TTL_MS = 30L * 60L * 1000L;
    public static final int MAX_AUTHORIZED_MEMBERS = 64;

    private static final Set<String> FUEL = Set.of("COAL", "CHARCOAL");

    private Era1C4VanillaFurnacePolicy() {}

    public record Recipe(String input, String output, int inputPerBatch, int outputPerBatch, int furnaceTicks) {
        public Recipe {
            input = normalizeMaterial(input);
            output = normalizeMaterial(output);
            if (input.isEmpty() || output.isEmpty() || inputPerBatch != 1 || outputPerBatch < 1
                    || outputPerBatch > 1 || furnaceTicks < 1) throw new IllegalArgumentException("recipe");
        }

        public int requiredInput() { return inputPerBatch * REQUIRED_BATCHES; }
        public int expectedOutput() { return outputPerBatch * REQUIRED_BATCHES; }
    }

    public static final List<Recipe> ALLOWED_RECIPES = List.of(
            new Recipe("RAW_IRON", "IRON_INGOT", 1, 1, 200),
            new Recipe("RAW_COPPER", "COPPER_INGOT", 1, 1, 200),
            new Recipe("IRON_ORE", "IRON_INGOT", 1, 1, 200),
            new Recipe("DEEPSLATE_IRON_ORE", "IRON_INGOT", 1, 1, 200),
            new Recipe("COPPER_ORE", "COPPER_INGOT", 1, 1, 200),
            new Recipe("DEEPSLATE_COPPER_ORE", "COPPER_INGOT", 1, 1, 200),
            new Recipe("COBBLESTONE", "STONE", 1, 1, 200)
    );

    public record RegisteredOrder(
            String candidateVersion,
            String siteId,
            String world,
            int furnaceX,
            int furnaceY,
            int furnaceZ,
            String teamId,
            UUID representative,
            Set<UUID> authorizedMembers,
            Recipe recipe,
            boolean publicSiteVerified) {
        public RegisteredOrder {
            candidateVersion = candidateVersion == null ? "" : candidateVersion.trim();
            siteId = siteId == null ? "" : siteId.trim();
            world = world == null ? "" : world.trim();
            teamId = teamId == null ? "" : teamId.trim();
            authorizedMembers = authorizedMembers == null ? Set.of() : Set.copyOf(authorizedMembers);
        }

        public String furnaceKey() { return world + ":" + furnaceX + ":" + furnaceY + ":" + furnaceZ; }
        public boolean isValid() {
            return CANDIDATE_VERSION.equals(candidateVersion)
                    && siteId.startsWith(SITE_ID_PREFIX) && siteId.length() <= 96
                    && world.matches("[A-Za-z0-9_.:-]{1,64}")
                    && teamId.matches("[A-Za-z0-9_.:-]{1,64}")
                    && representative != null
                    && authorizedMembers.size() >= 1 && authorizedMembers.size() <= MAX_AUTHORIZED_MEMBERS
                    && authorizedMembers.contains(representative)
                    && recipe != null && ALLOWED_RECIPES.contains(recipe)
                    && publicSiteVerified;
        }

        public boolean authorized(UUID player) {
            return player != null && authorizedMembers.contains(player);
        }
    }

    /**
     * 下一 tick 真实重读得到的 Furnace 观察值，也复用为活跃订单期间的输入/输出污染审查输入。
     *
     * <p>{@code activeBurnTicks} 必须来自真实 {@code Furnace#getBurnTime()}：&gt;0 表示燃料已经点火并
     * 在燃烧（例如 1 个煤已被消耗，燃料槽为空）；&lt;=0 不能作为已燃烧证据。{@code survivalMember}
     * 表示重读时操作者仍是在线生存模式登记成员。旧的 15 参数构造器保留，默认
     * {@code activeBurnTicks=0, survivalMember=true}，以兼容既有测试。</p>
     */
    public record ArmRequest(
            RegisteredOrder order,
            UUID actor,
            String actualWorld,
            int blockX,
            int blockY,
            int blockZ,
            String blockType,
            boolean chunkLoaded,
            String inputMaterial,
            int inputAmount,
            String outputMaterial,
            int outputAmount,
            String fuelMaterial,
            int fuelAmount,
            long observedEpochMs,
            int activeBurnTicks,
            boolean survivalMember) {

        public ArmRequest(
                RegisteredOrder order,
                UUID actor,
                String actualWorld,
                int blockX,
                int blockY,
                int blockZ,
                String blockType,
                boolean chunkLoaded,
                String inputMaterial,
                int inputAmount,
                String outputMaterial,
                int outputAmount,
                String fuelMaterial,
                int fuelAmount,
                long observedEpochMs) {
            this(order, actor, actualWorld, blockX, blockY, blockZ, blockType, chunkLoaded, inputMaterial,
                    inputAmount, outputMaterial, outputAmount, fuelMaterial, fuelAmount, observedEpochMs, 0, true);
        }

        /** True only when real Furnace#getBurnTime() returned a positive value. */
        public boolean activeBurn() { return activeBurnTicks > 0; }
    }

    public record SmeltObservation(
            String eventId,
            String world,
            int blockX,
            int blockY,
            int blockZ,
            String sourceMaterial,
            int sourceAmount,
            String resultMaterial,
            int resultAmount,
            long observedEpochMs) {}

    public record ExtractObservation(
            String eventId,
            UUID player,
            String world,
            int blockX,
            int blockY,
            int blockZ,
            String itemMaterial,
            int itemAmount,
            long observedEpochMs) {}

    public record VerifiedOrder(
            String candidateVersion,
            String routeId,
            String siteId,
            String furnaceKey,
            String world,
            int furnaceX,
            int furnaceY,
            int furnaceZ,
            String teamId,
            UUID representative,
            UUID extractor,
            String inputMaterial,
            String outputMaterial,
            int batches,
            int outputAmount,
            String eventId,
            long armedEpochMs,
            long completedEpochMs) {
        public String ledgerEventId() {
            return "c4:teamorder:" + ROUTE_ID + ":" + eventId;
        }
    }

    public enum Code {
        ARMED,
        PROGRESS,
        VERIFIED,
        INVALID_ORDER,
        WRONG_FURNACE,
        WRONG_WORLD,
        CHUNK_NOT_LOADED,
        UNAUTHORIZED_ACTOR,
        OUTPUT_NOT_EMPTY,
        INPUT_NOT_ENOUGH,
        FUEL_NOT_PROVEN,
        WRONG_RECIPE,
        INVALID_SMELT_EVENT,
        DUPLICATE_EVENT,
        TOO_MANY_BATCHES,
        WRONG_EXTRACTOR,
        WRONG_OUTPUT,
        OUTPUT_OVER_CAP,
        EXPIRED,
        INVALIDATION,
        NOT_SURVIVAL_MEMBER,
        FURNACE_POLLUTED
    }

    public record Decision(Code code, boolean accepted, Optional<VerifiedOrder> verified,
                           int observedBatches, int observedOutput, String detail) {
        public Decision {
            verified = verified == null ? Optional.empty() : verified;
        }
        static Decision reject(Code code, String detail, int batches, int output) {
            return new Decision(code, false, Optional.empty(), batches, output, detail);
        }
    }

    private static final class Session {
        final RegisteredOrder order;
        final UUID armedBy;
        final long armedAt;
        final Set<String> smeltEvents = new HashSet<>();
        final Set<String> extractEvents = new HashSet<>();
        final Set<UUID> participants = new HashSet<>();
        int batches;
        int output;
        int extracted;
        long lastEvidence;
        boolean invalid;

        Session(RegisteredOrder order, UUID armedBy, long armedAt) {
            this.order = order;
            this.armedBy = armedBy;
            this.armedAt = armedAt;
            this.lastEvidence = armedAt;
            this.participants.add(armedBy);
            this.participants.add(order.representative());
        }
    }

    /** In-memory temporary evidence. It intentionally does not persist incomplete proof across restart. */
    public static final class Tracker {
        private final Map<String, Session> sessions = new HashMap<>();

        /**
         * 旧版直接 arm 入口（保留给既有测试/调用）：启动时必须输出槽为空、输入足量、燃料合法或真实
         * activeBurnTicks&gt;0，并且操作者是登记的生存成员。已有未完成临时订单时仍拒绝重复 arm，不重置。
         */
        public Decision arm(ArmRequest request) {
            Decision invalid = validateCommon(request);
            if (invalid != null) return invalid;
            RegisteredOrder order = request.order();
            Recipe recipe = order.recipe();
            if (outputSlotNotEmpty(request.outputMaterial(), request.outputAmount())) {
                return Decision.reject(Code.OUTPUT_NOT_EMPTY, "启动时输出槽必须为空，避免把历史存粮当新产出", 0, 0);
            }
            if (!recipe.input().equals(normalizeMaterial(request.inputMaterial()))
                    || request.inputAmount() < recipe.requiredInput()) {
                return Decision.reject(Code.INPUT_NOT_ENOUGH, "启动时未放入足量登记原料", 0, 0);
            }
            boolean legalFuel = FUEL.contains(normalizeMaterial(request.fuelMaterial())) && request.fuelAmount() >= 1;
            boolean activeBurn = request.activeBurnTicks() > 0;
            if (!legalFuel && !activeBurn) {
                return Decision.reject(Code.FUEL_NOT_PROVEN,
                        "燃料槽没有合法煤/木炭且真实 Furnace.getBurnTime()<=0，未证明燃烧或合法燃料", 0, 0);
            }
            String key = order.furnaceKey();
            Session old = sessions.get(key);
            if (old != null && !old.invalid && request.observedEpochMs() - old.lastEvidence <= EVIDENCE_TTL_MS) {
                return Decision.reject(Code.INVALID_ORDER, "该登记炉已有未完成临时订单", old.batches, old.output);
            }
            sessions.put(key, new Session(order, request.actor(), request.observedEpochMs()));
            return new Decision(Code.ARMED, true, Optional.empty(), 0, 0,
                    activeBurn && !legalFuel
                            ? "真实 Furnace.getBurnTime()>0 已燃烧证据与完整登记配方通过（支持单煤已消耗）"
                            : "真实原料/合法燃料已在登记公共炉就位");
        }

        /**
         * 交互/打开/点击/拖动 MONITOR 未取消后的下一 tick 重读入口。
         * <ul>
         *   <li>没有活跃订单：按 {@link #arm(ArmRequest)} 的严格规则尝试启动（一煤已消耗时凭真实
         *       activeBurnTicks&gt;0 通过）。</li>
         *   <li>已有活跃订单：不重置任何进度，只审查输入/输出污染；合法成员继续添入同一种登记原料不算污染，
         *       不增加批次，也不重新 arm；错误输入、错误输出或超量输出立即失效。</li>
         * </ul>
         */
        public Decision recheckOrArm(ArmRequest request) {
            if (request == null || request.order() == null || !request.order().isValid()) {
                return Decision.reject(Code.INVALID_ORDER, "登记订单/版本/公共站点/成员集合未通过验证", 0, 0);
            }
            RegisteredOrder order = request.order();
            Session existing = sessionAt(order.world(), order.furnaceX(), order.furnaceY(), order.furnaceZ());
            if (existing == null) return arm(request);
            if (!existing.order.siteId().equals(order.siteId())
                    || !existing.order.teamId().equals(order.teamId())
                    || !existing.order.representative().equals(order.representative())
                    || !existing.order.recipe().equals(order.recipe())) {
                return invalidate(existing, Code.INVALID_ORDER, "重读订单登记身份与活跃订单不一致，临时证据失效");
            }
            if (!existing.order.authorized(request.actor())) {
                return invalidate(existing, Code.UNAUTHORIZED_ACTOR, "非登记成员操作已登记炉，临时证据失效");
            }
            if (!request.survivalMember()) {
                return invalidate(existing, Code.NOT_SURVIVAL_MEMBER, "非生存模式登记成员操作已登记炉，临时证据失效");
            }
            if (!order.world().equals(request.actualWorld()) || request.blockX() != order.furnaceX()
                    || request.blockY() != order.furnaceY() || request.blockZ() != order.furnaceZ()
                    || !"FURNACE".equals(normalizeMaterial(request.blockType()))) {
                return invalidate(existing, Code.WRONG_FURNACE, "重读方块不再是登记的公共普通炉，临时证据失效");
            }
            if (!request.chunkLoaded()) {
                return invalidate(existing, Code.CHUNK_NOT_LOADED, "重读时登记炉区块未加载，临时证据失效");
            }
            if (request.observedEpochMs() <= 0 || !fresh(existing, request.observedEpochMs())) {
                return invalidate(existing, Code.EXPIRED, "临时证据已过期或时钟倒退，未计分");
            }
            Recipe recipe = existing.order.recipe();
            String inputMaterial = normalizeMaterial(request.inputMaterial());
            if (request.inputAmount() > 0 && !recipe.input().equals(inputMaterial)) {
                return invalidate(existing, Code.FURNACE_POLLUTED, "输入槽混入了非登记原料，临时证据失效");
            }
            int remainingWitnessedOutput = existing.output - existing.extracted;
            String outputMaterial = normalizeMaterial(request.outputMaterial());
            int outputAmount = Math.max(0, request.outputAmount());
            if (!slotEmpty(outputMaterial, outputAmount)) {
                if (!recipe.output().equals(outputMaterial) || outputAmount > remainingWitnessedOutput) {
                    return invalidate(existing, Code.FURNACE_POLLUTED,
                            "输出槽出现非登记产出或超出已见证剩余产出，临时证据失效");
                }
            }
            existing.participants.add(request.actor());
            return new Decision(Code.PROGRESS, true, Optional.empty(), existing.batches, existing.output,
                    "交互后下一 tick 重读通过；未重置订单，未发现输入/输出污染");
        }

        public Decision observeSmelt(SmeltObservation observation) {
            if (observation == null || observation.eventId() == null || observation.eventId().isBlank()) {
                return Decision.reject(Code.INVALID_SMELT_EVENT, "熔炼事件独立 token 缺失", 0, 0);
            }
            Session session = sessionAt(observation.world(), observation.blockX(), observation.blockY(), observation.blockZ());
            if (session == null) return Decision.reject(Code.INVALIDATION, "没有仍然有效的登记订单", 0, 0);
            if (!fresh(session, observation.observedEpochMs())) return invalidate(session, Code.EXPIRED, "临时证据已过期或时钟倒退，未计分");
            if (!session.smeltEvents.add(observation.eventId())) {
                return Decision.reject(Code.DUPLICATE_EVENT, "同一熔炼事件 token 已观察", session.batches, session.output);
            }
            Recipe recipe = session.order.recipe();
            // Vanilla may expose the whole input stack or a single item as the event source; one real
            // FurnaceSmeltEvent always represents exactly one consumed batch, so require at least 1 input.
            if (!recipe.input().equals(normalizeMaterial(observation.sourceMaterial()))
                    || observation.sourceAmount() < recipe.inputPerBatch()
                    || !recipe.output().equals(normalizeMaterial(observation.resultMaterial()))
                    || observation.resultAmount() != recipe.outputPerBatch()
                    || observation.observedEpochMs() < session.armedAt) {
                return invalidate(session, Code.INVALID_SMELT_EVENT, "输入、结果、数量或时间不能与登记配方同时对应");
            }
            if (session.batches >= REQUIRED_BATCHES
                    || session.output + observation.resultAmount() > MAX_OUTPUT_AMOUNT) {
                return invalidate(session, Code.TOO_MANY_BATCHES, "超出 8 批/8 个输出上限，订单作废");
            }
            session.batches++;
            session.output += observation.resultAmount();
            session.lastEvidence = observation.observedEpochMs();
            return new Decision(Code.PROGRESS, true, Optional.empty(), session.batches, session.output, "真实 FurnaceSmeltEvent 已见证");
        }

        public Decision observeExtract(ExtractObservation observation) {
            if (observation == null || observation.eventId() == null || observation.eventId().isBlank()) {
                return Decision.reject(Code.INVALID_SMELT_EVENT, "取出事件独立 token 缺失", 0, 0);
            }
            Session session = sessionAt(observation.world(), observation.blockX(), observation.blockY(), observation.blockZ());
            if (session == null) return Decision.reject(Code.INVALIDATION, "没有仍然有效的登记订单", 0, 0);
            if (!fresh(session, observation.observedEpochMs())) return invalidate(session, Code.EXPIRED, "临时证据已过期或时钟倒退，未计分");
            if (!session.extractEvents.add(observation.eventId())) {
                return Decision.reject(Code.DUPLICATE_EVENT, "同一取出事件 token 已观察", session.batches, session.output);
            }
            if (!session.order.authorized(observation.player())) {
                return invalidate(session, Code.WRONG_EXTRACTOR, "取出者不是订单登记成员");
            }
            if (!session.order.recipe().output().equals(normalizeMaterial(observation.itemMaterial()))) {
                return invalidate(session, Code.WRONG_OUTPUT, "FurnaceExtractEvent 结果不是登记配方输出");
            }
            if (observation.itemAmount() < 1 || observation.itemAmount() > MAX_OUTPUT_AMOUNT
                    || session.extracted + observation.itemAmount() > session.output) {
                return invalidate(session, Code.OUTPUT_OVER_CAP, "取出数量不能超过已见证的新产出上限");
            }
            session.extracted += observation.itemAmount();
            session.participants.add(observation.player());
            session.lastEvidence = observation.observedEpochMs();
            if (session.batches != REQUIRED_BATCHES || session.output != session.order.recipe().expectedOutput()
                    || session.extracted != session.output) {
                return new Decision(Code.PROGRESS, true, Optional.empty(), session.batches, session.output,
                        "实际取出累计 " + session.extracted + "/" + session.order.recipe().expectedOutput()
                                + "，尚未达到完整 8 批与 8 实取，暂不计分");
            }
            VerifiedOrder verified = new VerifiedOrder(
                    CANDIDATE_VERSION, ROUTE_ID, session.order.siteId(), session.order.furnaceKey(), session.order.world(),
                    session.order.furnaceX(), session.order.furnaceY(), session.order.furnaceZ(), session.order.teamId(),
                    session.order.representative(), observation.player(), session.order.recipe().input(),
                    session.order.recipe().output(), session.batches, session.output, observation.eventId(),
                    session.armedAt, observation.observedEpochMs());
            sessions.remove(session.order.furnaceKey());
            return new Decision(Code.VERIFIED, true, Optional.of(verified), session.batches, session.output,
                    "8 批真实生产与 8 个实际取出已完整见证，可提交同一 C4 目标");
        }

        public void invalidateFurnace(String world, int x, int y, int z) {
            if (world == null) return;
            Session s = sessions.remove(world + ":" + x + ":" + y + ":" + z);
            if (s != null) s.invalid = true;
        }

        private Decision invalidate(Session s, Code code, String detail) {
            s.invalid = true;
            sessions.remove(s.order.furnaceKey());
            return Decision.reject(code, detail, s.batches, s.output);
        }

        public void invalidateChunk(String world, int chunkX, int chunkZ) {
            if (world == null) return;
            sessions.entrySet().removeIf(e -> {
                Session s = e.getValue();
                boolean match = s.order.world().equals(world)
                        && (s.order.furnaceX() >> 4) == chunkX
                        && (s.order.furnaceZ() >> 4) == chunkZ;
                if (match) s.invalid = true;
                return match;
            });
        }

        public void invalidatePlayer(UUID player) {
            if (player == null) return;
            sessions.entrySet().removeIf(e -> {
                Session s = e.getValue();
                boolean match = s.armedBy.equals(player)
                        || s.order.representative().equals(player)
                        || s.participants.contains(player);
                if (match) s.invalid = true;
                return match;
            });
        }

        public int expire(long nowEpochMs) {
            int removed = 0;
            Iterator<Map.Entry<String, Session>> it = sessions.entrySet().iterator();
            while (it.hasNext()) {
                Session s = it.next().getValue();
                if (nowEpochMs < s.lastEvidence || nowEpochMs - s.lastEvidence > EVIDENCE_TTL_MS) {
                    s.invalid = true;
                    it.remove();
                    removed++;
                }
            }
            return removed;
        }

        public int activeSessions() { return sessions.size(); }

        public boolean hasEvidenceAt(String world, int x, int y, int z) {
            return sessionAt(world, x, y, z) != null;
        }

        public void clear() {
            sessions.clear();
        }

        private Decision validateCommon(ArmRequest request) {
            if (request == null || request.order() == null || !request.order().isValid()) {
                return Decision.reject(Code.INVALID_ORDER, "登记订单/版本/公共站点/成员集合未通过验证", 0, 0);
            }
            RegisteredOrder order = request.order();
            if (!order.authorized(request.actor())) {
                return Decision.reject(Code.UNAUTHORIZED_ACTOR, "登记成员之外的玩家不能启动订单", 0, 0);
            }
            if (!request.survivalMember()) {
                return Decision.reject(Code.NOT_SURVIVAL_MEMBER, "只有真实在线生存模式登记成员才能启动订单", 0, 0);
            }
            if (!order.world().equals(request.actualWorld()) || request.blockX() != order.furnaceX()
                    || request.blockY() != order.furnaceY() || request.blockZ() != order.furnaceZ()
                    || !"FURNACE".equals(normalizeMaterial(request.blockType()))) {
                return Decision.reject(Code.WRONG_FURNACE, "方块不是登记的公共普通炉", 0, 0);
            }
            if (!request.chunkLoaded()) return Decision.reject(Code.CHUNK_NOT_LOADED, "登记炉所在区块未加载", 0, 0);
            if (request.observedEpochMs() <= 0) return Decision.reject(Code.INVALID_ORDER, "缺少有效主线程时间戳", 0, 0);
            return null;
        }

        private Session sessionAt(String world, int x, int y, int z) {
            if (world == null) return null;
            Session s = sessions.get(world + ":" + x + ":" + y + ":" + z);
            return s == null || s.invalid ? null : s;
        }

        private static boolean fresh(Session s, long now) {
            return now >= s.lastEvidence && now - s.lastEvidence <= EVIDENCE_TTL_MS;
        }
    }

    public static Recipe recipe(String input, String output) {
        String i = normalizeMaterial(input), o = normalizeMaterial(output);
        return ALLOWED_RECIPES.stream().filter(r -> r.input().equals(i) && r.output().equals(o)).findFirst().orElse(null);
    }

    public static String normalizeMaterial(String material) {
        if (material == null) return "";
        String v = material.trim().toUpperCase(Locale.ROOT);
        return v.matches("[A-Z0-9_]{1,64}") ? v : "";
    }

    private static boolean outputSlotNotEmpty(String material, int amount) {
        // Preserve legacy pure-rule semantics: only an actually empty material+amount is accepted at arm.
        return amount != 0 || !normalizeMaterial(material).isEmpty();
    }

    private static boolean slotEmpty(String normalizedMaterial, int amount) {
        return amount <= 0 && (normalizedMaterial.isEmpty() || Set.of("AIR", "CAVE_AIR", "VOID_AIR").contains(normalizedMaterial));
    }
}
