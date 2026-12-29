package io.wasteland.progression.season.slimefun;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Frozen Root safety/research approval snapshot for Slimefun reward candidates.
 *
 * <p>This is the second half of the whitelist intersection:
 * {@code frozen candidate catalog ∩ frozen Root approval ∩ player's personal research}.
 * No approval object means APPROVAL_MISSING (fail closed).</p>
 *
 * <p>Per candidate the approval must explicitly record:
 * <ul>
 *   <li>{@code safetyApproved}: Root completed safety review;</li>
 *   <li>{@code researchMappingVerified}: Root verified the actual {@code getResearch()} mapping;</li>
 *   <li>either a concrete {@code HAS_RESEARCH} claim (key + numeric ID) or an explicit
 *       {@code NO_RESEARCH} claim with the independent {@code noResearchApproved} flag;</li>
 *   <li>items without Research are denied unless {@code noResearchApproved == true}.</li>
 * </ul>
 * The approval also binds the exact catalog digest and verified Slimefun version.
 * Constructing/persisting this artifact is Root's responsibility in the existing frozen
 * transaction; this class only models the already-frozen evidence.</p>
 */
public final class SlimefunRewardApproval {
    private SlimefunRewardApproval() {}

    /** The only Slimefun version whose API surface was verified by javap for this task. */
    public static final String VERIFIED_SLIMEFUN_VERSION = "4.1.86";

    public enum ResearchKind { HAS_RESEARCH, NO_RESEARCH }

    public record ResearchClaim(ResearchKind kind, String researchKey, Long researchId) {
        public ResearchClaim {
            if (kind == null) throw new IllegalArgumentException("research kind required");
            if (kind == ResearchKind.HAS_RESEARCH) {
                if (researchKey == null || researchKey.isBlank() || researchKey.length() > 160) {
                    throw new IllegalArgumentException("researchKey required for HAS_RESEARCH");
                }
                if (researchId == null || researchId < 0) {
                    throw new IllegalArgumentException("researchId required for HAS_RESEARCH");
                }
            } else {
                if (researchKey != null || researchId != null) {
                    throw new IllegalArgumentException("NO_RESEARCH claim must not carry key/id");
                }
            }
        }

        public static ResearchClaim hasResearch(String key, long id) {
            return new ResearchClaim(ResearchKind.HAS_RESEARCH, key, id);
        }

        public static ResearchClaim noResearch() {
            return new ResearchClaim(ResearchKind.NO_RESEARCH, null, null);
        }
    }

    public record ApprovalEntry(
            String slimefunId,
            boolean safetyApproved,
            boolean researchMappingVerified,
            ResearchClaim researchClaim,
            boolean noResearchApproved) {
        public ApprovalEntry {
            if (!SlimefunFrozenRewardCatalog.validId(slimefunId)) {
                throw new IllegalArgumentException("invalid approved slimefun id: " + slimefunId);
            }
            if (researchClaim == null) throw new IllegalArgumentException("researchClaim required");
            if (researchClaim.kind() == ResearchKind.HAS_RESEARCH && noResearchApproved) {
                throw new IllegalArgumentException("noResearchApproved only applies to NO_RESEARCH");
            }
        }

        public static ApprovalEntry hasResearch(String id, boolean safetyApproved,
                                                 boolean researchMappingVerified,
                                                 String researchKey, long researchId) {
            return new ApprovalEntry(id, safetyApproved, researchMappingVerified,
                    ResearchClaim.hasResearch(researchKey, researchId), false);
        }

        public static ApprovalEntry noResearch(String id, boolean safetyApproved,
                                                boolean researchMappingVerified,
                                                boolean noResearchApproved) {
            return new ApprovalEntry(id, safetyApproved, researchMappingVerified,
                    ResearchClaim.noResearch(), noResearchApproved);
        }
    }

    public record FrozenApproval(
            String approvalId,
            String slimefunVersion,
            String catalogDigestSha256,
            Map<String, ApprovalEntry> entries) {
        public FrozenApproval {
            if (approvalId == null || approvalId.isBlank() || approvalId.length() > 128) {
                throw new IllegalArgumentException("approvalId required");
            }
            if (slimefunVersion == null || slimefunVersion.isBlank()) {
                throw new IllegalArgumentException("slimefunVersion required");
            }
            if (catalogDigestSha256 == null || !catalogDigestSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("catalog digest required");
            }
            if (entries == null || entries.isEmpty()) {
                throw new IllegalArgumentException("approval entries must be non-empty");
            }
            TreeMap<String, ApprovalEntry> sorted = new TreeMap<>();
            for (Map.Entry<String, ApprovalEntry> e : entries.entrySet()) {
                ApprovalEntry entry = Objects.requireNonNull(e.getValue(), "approval entry");
                if (!entry.slimefunId().equals(e.getKey())) {
                    throw new IllegalArgumentException("approval key/id mismatch: " + e.getKey());
                }
                sorted.put(entry.slimefunId(), entry);
            }
            entries = Collections.unmodifiableMap(sorted);
        }

        public Optional<ApprovalEntry> lookup(String id) {
            return Optional.ofNullable(entries.get(id));
        }

        public boolean forVerifiedVersion() {
            return VERIFIED_SLIMEFUN_VERSION.equals(slimefunVersion);
        }
    }
}
