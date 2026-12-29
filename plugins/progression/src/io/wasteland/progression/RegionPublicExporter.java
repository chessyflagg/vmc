package io.wasteland.progression;

import com.google.gson.*;
import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.api.RegionVerificationState;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/**
 * Strictly sanitized public projection for existing web guide integration (guide/public/guide/world.json)
 * and plugin-exported atomic runtime status file (regions-public-status.json).
 *
 * Privacy, Anti-Spoiler & Fail-Closed Guarantees:
 * - Never emits player names, player UUIDs, contributions, receipts, pending transactions, or daily ration records.
 * - Never emits managed anchor coordinates, NPC scripts, fault internals, or quest/riddle answers.
 * - Undiscovered regions with hideUntilDiscovered=true emit anonymous placeholder metadata with null coords & empty goals.
 * - Absent verification_states map or missing region entry FAILS CLOSED to UNVERIFIED_STARTUP (never defaults to VERIFIED).
 * - Any non-NONE transition (e.g. APPLYING / REQUESTED) marks paused=true and suppresses active restored features.
 * - Disabled or faulted storage degrades independently as regions_state="disabled" / "unavailable".
 */
final class RegionPublicExporter {
    static final int EXPORT_SCHEMA = 1;
    static final int DEFAULT_MAX_AGE_SECONDS = 150;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    static JsonObject buildPublicPayload(RegionPlan plan, RegionLedger ledger, int worldEra, long checkedAtEpochSec) {
        return buildPublicPayload(plan, ledger, worldEra, checkedAtEpochSec, null);
    }

    static JsonObject buildPublicPayload(
            RegionPlan plan,
            RegionLedger ledger,
            int worldEra,
            long checkedAtEpochSec,
            Map<String, RegionVerificationState> verificationStates) {
        JsonObject root = new JsonObject();
        root.addProperty("schema", EXPORT_SCHEMA);
        root.addProperty("max_age_seconds", DEFAULT_MAX_AGE_SECONDS);
        root.addProperty("checked_at", checkedAtEpochSec);
        if (plan == null || !plan.enabled) {
            root.addProperty("regions_state", "disabled");
            root.add("regions", new JsonArray());
            return root;
        }
        if (ledger == null || ledger.storageFault()) {
            root.addProperty("regions_state", "unavailable");
            root.add("regions", new JsonArray());
            return root;
        }

        root.addProperty("regions_state", "ok");
        root.addProperty("global_paused", ledger.globalPaused());
        int totalPublic = 0, discovered = 0, restored = 0;
        JsonArray arr = new JsonArray();
        int hiddenCounter = 0;

        for (RegionDef r : plan.regions) {
            if (!r.publicVisible()) continue;
            totalPublic++;
            RegionState st = ledger.state(r.id());
            RegionOperationalState op = ledger.operationalState(r.id());
            String tr = ledger.transition(r.id());
            boolean transitionActive = !"NONE".equals(tr);
            // Fail closed: null map OR missing region entry ALWAYS resolves to UNVERIFIED_STARTUP
            RegionVerificationState vs = (verificationStates == null)
                    ? RegionVerificationState.UNVERIFIED_STARTUP
                    : verificationStates.getOrDefault(r.id(), RegionVerificationState.UNVERIFIED_STARTUP);
            boolean verifiedReady = vs.isReady();
            boolean paused = op.isBlocked() || ledger.globalPaused() || !verifiedReady || transitionActive;
            if (st != RegionState.UNDISCOVERED) discovered++;
            if (st == RegionState.RESTORED) restored++;

            JsonObject item = new JsonObject();
            if (st == RegionState.UNDISCOVERED && r.hideUntilDiscovered()) {
                hiddenCounter++;
                item.addProperty("id", "undiscovered_" + hiddenCounter);
                item.addProperty("title", "未知失联区域");
                item.addProperty("state", "undiscovered");
                item.addProperty("paused", paused);
                item.addProperty("verified", verifiedReady);
                item.addProperty("verification_state", vs.name().toLowerCase(Locale.ROOT));
                item.addProperty("transition", "none");
                item.add("coords", JsonNull.INSTANCE);
                item.addProperty("summary", "尚未探明，等待幸存者深入探索发现。");
                item.add("stage_goals", new JsonArray());
                arr.add(item);
                continue;
            }

            item.addProperty("id", r.id());
            item.addProperty("title", r.title());
            item.addProperty("state", st.name().toLowerCase(Locale.ROOT));
            item.addProperty("operational", op.name().toLowerCase(Locale.ROOT));
            item.addProperty("paused", paused);
            item.addProperty("verified", verifiedReady);
            item.addProperty("verification_state", vs.name().toLowerCase(Locale.ROOT));
            item.addProperty("transition", tr.toLowerCase(Locale.ROOT));
            item.addProperty("min_era", r.prerequisites().minEra() + 1);
            if (st != RegionState.UNDISCOVERED) {
                JsonArray coords = new JsonArray();
                coords.add(r.bounds().center().x());
                coords.add(r.bounds().center().y());
                coords.add(r.bounds().center().z());
                item.add("coords", coords);
            } else {
                item.add("coords", JsonNull.INSTANCE);
            }
            item.addProperty("summary", r.summaryFor(st));

            JsonArray goalsArr = new JsonArray();
            StageSpec activeStage = r.stageSpec(st);
            if (activeStage != null && worldEra >= activeStage.prerequisites().minEra()) {
                for (RegionGoal g : activeStage.goals()) {
                    JsonObject gObj = new JsonObject();
                    gObj.addProperty("id", g.key());
                    gObj.addProperty("title", g.title());
                    gObj.addProperty("kind", g.kind());
                    gObj.addProperty("count", ledger.count(r.id(), g.key()));
                    if ("sfplace".equals(g.kind())) {
                        gObj.addProperty("ready_count", ledger.readyCount(r.id(), g.key()));
                    }
                    gObj.addProperty("target", g.target());
                    goalsArr.add(gObj);
                }
            }
            item.add("stage_goals", goalsArr);

            if (st == RegionState.RESTORED) {
                boolean featuresActive = verifiedReady && !op.isBlocked() && !ledger.globalPaused() && !transitionActive;
                item.addProperty("restored_features_active", featuresActive);
                JsonArray features = new JsonArray();
                if (featuresActive) {
                    if (r.restoredFeatures().safeZoneSuppressNormalSpawns()) features.add("safe_zone");
                    if (r.restoredFeatures().dailySupply().enabled()) features.add("daily_supply");
                    if (r.restoredFeatures().airdropPad().enabled()) features.add("airdrop_pad");
                }
                item.add("restored_features", features);
            }
            arr.add(item);
        }

        JsonObject summary = new JsonObject();
        summary.addProperty("total", totalPublic);
        summary.addProperty("discovered", discovered);
        summary.addProperty("restored", restored);
        root.add("regions_summary", summary);
        root.add("regions", arr);
        return root;
    }

    static JsonObject buildUnavailablePayload(long checkedAtEpochSec) {
        JsonObject root = new JsonObject();
        root.addProperty("schema", EXPORT_SCHEMA);
        root.addProperty("max_age_seconds", DEFAULT_MAX_AGE_SECONDS);
        root.addProperty("checked_at", checkedAtEpochSec);
        root.addProperty("regions_state", "unavailable");
        root.add("regions", new JsonArray());
        return root;
    }

    static String toJson(RegionPlan plan, RegionLedger ledger, int worldEra, long checkedAtEpochSec) {
        return GSON.toJson(buildPublicPayload(plan, ledger, worldEra, checkedAtEpochSec, null));
    }

    static String toJson(
            RegionPlan plan,
            RegionLedger ledger,
            int worldEra,
            long checkedAtEpochSec,
            Map<String, RegionVerificationState> verificationStates) {
        return GSON.toJson(buildPublicPayload(plan, ledger, worldEra, checkedAtEpochSec, verificationStates));
    }

    static String toJsonString(JsonObject payload) {
        return GSON.toJson(payload);
    }

    /** Atomically writes sanitized public runtime status JSON (temp + fsync + ATOMIC_MOVE). */
    static void writeAtomic(Path target, JsonObject payload) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(payload, "payload");
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        byte[] bytes = (GSON.toJson(payload) + "\n").getBytes(StandardCharsets.UTF_8);
        Path tmp = Files.createTempFile(parent, target.getFileName().toString() + ".", ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
                out.write(bytes);
                out.getFD().sync();
            }
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private RegionPublicExporter() {}
}
