package io.wasteland.progression.season;

import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.season.SeasonModels.ChapterContentBinding;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import java.util.*;

/**
 * Single immutable reward overlay, separate from the gameplay content fingerprint.
 * Only the approved all-season compiler/release migration may choose the payload.
 * The ledger stores the exact canonical bytes and verifies them on cold read.
 */
public final class ChapterRewardOverlay {
    public static final String MANIFEST = "p3-reward-overlay-v1";
    public static final String FORMAT = "reward-overlay/json";
    private final ChapterContentBinding binding;
    private final String seasonId;
    private final int chapterId;
    private final String gameplayHash;
    private final Map<String,Integer> sharedPool;
    private final Map<String,Integer> personalFloor;
    private final Map<String,Integer> scoreWeights;

    private ChapterRewardOverlay(ChapterContentBinding binding, FrozenChapterRules rules) {
        var parsed = FullSeasonJson.parseObject(binding.canonicalPayloadUtf8(), "reward overlay");
        if (!FullSeasonJson.canonicalize(parsed).equals(binding.canonicalPayloadUtf8()))
            throw new IllegalArgumentException("noncanonical reward overlay");
        if (!parsed.keySet().equals(Set.of("schema","seasonId","chapterId","gameplayBindingHash",
                "sharedVanilla","personalFloor","rewardDefinition")))
            throw new IllegalArgumentException("reward overlay keys");
        if (!MANIFEST.equals(parsed.get("schema"))) throw new IllegalArgumentException("overlay schema");
        seasonId = string(parsed.get("seasonId"));
        chapterId = integer(parsed.get("chapterId"));
        gameplayHash = string(parsed.get("gameplayBindingHash"));
        this.binding = binding;
        requireMatches(rules.seasonId(), rules.chapterId(), rules.gameplayBindingHash());
        sharedPool = pool(parsed.get("sharedVanilla"), "shared");
        personalFloor = pool(parsed.get("personalFloor"), "floor");
        if (sharedPool.isEmpty() || personalFloor.isEmpty())
            throw new IllegalArgumentException("both reward pools required");
        if (!(parsed.get("rewardDefinition") instanceof Map<?,?> rd))
            throw new IllegalArgumentException("rewardDefinition required");
        var weights = new TreeMap<String,Integer>();
        if (rd.containsKey("scoreWeights")) {
            if (!(rd.get("scoreWeights") instanceof Map<?,?> w)) throw new IllegalArgumentException("score weights must be object");
            for (var e:w.entrySet()) {
                String id=string(e.getKey());int weight=integer(e.getValue());
                if (weight<1||weight>100) throw new IllegalArgumentException("score weight range");
                weights.put(id,weight);
            }
            var mandatory=new TreeSet<String>();for(var g:rules.goals())if(g.mandatory())mandatory.add(g.goalId());
            if(!weights.keySet().equals(mandatory)||weights.values().stream().mapToInt(Integer::intValue).sum()!=100)
                throw new IllegalArgumentException("score weights do not match mandatory goals");
        }
        scoreWeights=Collections.unmodifiableMap(weights);
        var spec = TypedChapterRewardModels.parseFrozenRewardSpec(binding.canonicalPayloadUtf8()).orElseThrow();
        if (spec.tier10Choices().size() != 3 || spec.tier35Choices().size() != 4
                || !spec.oneTierChoiceOnly() || spec.guaranteedMementoId() == null
                || spec.guaranteedMementoId().isBlank())
            throw new IllegalArgumentException("reward choice/memento policy");
        var ids = new HashSet<String>();
        var choices = new ArrayList<>(spec.tier10Choices());
        choices.addAll(spec.tier35Choices());
        for (var choice:choices) {
            if (!ids.add(choice.choiceId()) || choice.rewards().containsKey("TPA_COOLDOWN_COUPON")
                    || choice.rewards().containsKey("EXTRA_LAND_CHUNK"))
                throw new IllegalArgumentException("choice identity or reserved reward key");
        }
        if (!LandRewardState.VERSION.equals(rd.get("landSharedPolicy")))
            throw new IllegalArgumentException("land policy required");
        var attached=TypedChapterRewardModels.parseAttachedEntitlements(binding.canonicalPayloadUtf8());
        var tpa=AccountEntitlementLedger.EntitlementKind.fromKey("TPA_COOLDOWN_COUPON").orElseThrow();
        var route=AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON;
        if (!attached.tier10().equals(scoreWeights.isEmpty()?Map.of(tpa,9L):Map.of(tpa,9L,route,9L))
                || !attached.tier35().equals(scoreWeights.isEmpty()?Map.of(tpa,18L):Map.of(tpa,18L,route,18L)))
            throw new IllegalArgumentException("fixed attached TPA policy required");
    }

    public static ChapterRewardOverlay bind(FrozenChapterRules rules, String canonicalJson) {
        if (!rules.hasContentBinding() || rules.rewardOverlay()!=null)
            throw new IllegalArgumentException("overlay requires original content binding");
        return new ChapterRewardOverlay(ChapterContentBinding.bindUtf8(
                rules.gameplayBindingHash(), MANIFEST, FORMAT, canonicalJson), rules);
    }
    public static ChapterRewardOverlay restore(FrozenChapterRules rules, String payloadB64,
            String sha256, String bindingHash) {
        if (!rules.hasContentBinding() || rules.rewardOverlay()!=null)
            throw new IllegalArgumentException("overlay requires original content binding");
        return new ChapterRewardOverlay(ChapterContentBinding.decodeAndVerify(
                rules.gameplayBindingHash(), MANIFEST, FORMAT, payloadB64, sha256, bindingHash), rules);
    }
    void requireMatches(String season, int chapter, String baseHash) {
        if (!seasonId.equals(season) || chapterId!=chapter || !gameplayHash.equals(baseHash)
                || !binding.combinedBindingHash().equals(ChapterContentBinding.bind(
                baseHash, MANIFEST, FORMAT, binding.canonicalPayloadBytes()).combinedBindingHash()))
            throw new IllegalArgumentException("reward overlay gameplay binding mismatch");
    }
    private static int integer(Object v) {
        if (!(v instanceof FullSeasonJson.Num n) || !n.isInteger())
            throw new IllegalArgumentException("strict integer required");
        return n.value().intValueExact();
    }
    private static String string(Object v) {
        if (!(v instanceof String s) || s.isBlank()) throw new IllegalArgumentException("string required");
        return s;
    }
    private static Map<String,Integer> pool(Object v, String label) {
        if (!(v instanceof Map<?,?> m) || m.size()>100) throw new IllegalArgumentException("invalid "+label);
        var result=new TreeMap<String,Integer>();
        for (var e:m.entrySet()) {
            String key=string(e.getKey()); int n=integer(e.getValue());
            if (!key.matches("[A-Z0-9_]{1,64}") || n<1 || n>4096)
                throw new IllegalArgumentException("invalid pool entry "+key);
            result.put(key,n);
        }
        var cls=TypedChapterRewardModels.classifyRewardMap(result);
        if (cls.hasAccountEntitlements() || cls.hasUnresolvedStubs() || cls.hasDisplayMementos())
            throw new IllegalArgumentException("non-vanilla reward in "+label);
        return Collections.unmodifiableMap(result);
    }
    public ChapterContentBinding binding() {return binding;}
    public Map<String,Integer> sharedPool(){return sharedPool;}
    public Map<String,Integer> personalFloor(){return personalFloor;}
    public int scoreWeight(SeasonModels.GoalSpec goal){return scoreWeights.getOrDefault(goal.goalId(),goal.weightPct());}
    @Override public boolean equals(Object other) {
        return other instanceof ChapterRewardOverlay o && binding.equals(o.binding);
    }
    @Override public int hashCode(){return binding.hashCode();}
}
