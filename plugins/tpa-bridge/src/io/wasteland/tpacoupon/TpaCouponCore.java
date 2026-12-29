package io.wasteland.tpacoupon;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hardened pure-Java core for the TPHandler 2.2.0 /tpa cooldown coupon wrapper (v0.1.1-qa).
 * Zero Bukkit/Paper/TPHandler dependencies for full offline unit testing.
 */
public final class TpaCouponCore {
    public static final String TOKEN_PREFIX = "--wq-coupon=";
    public static final long MAX_NONCE_TTL_MILLIS = 30_000L;
    public static final long PROMPT_RATE_LIMIT_MILLIS = 3_000L;
    public static final Set<String> ALLOWED_QA_NAMES = Set.of("QA_P3_Warp1", "QA_P3_Warp2");

    public static final String REQUIRED_MARKER_FILE = ".P3-QA-ONLY";
    public static final String REQUIRED_MARKER_CONTENT = "P3-QA-ONLY";
    public static final String REQUIRED_LOOPBACK_IP = "127.0.0.1";
    public static final int REQUIRED_QA_PORT = 25579;
    public static final String REQUIRED_TPHANDLER_VERSION = "2.2.0";
    public static final String EXPECTED_TPA_EXECUTOR_CLASS = "pt.henrique.tphandler.command.TpaCommand";

    private static final SecureRandom RNG = new SecureRandom();

    public record NonceEntry(
            String token,
            UUID requesterUuid,
            UUID targetUuid,
            String targetName,
            long createdAtMillis,
            long expiresAtMillis, boolean explicitFast
    ) {public NonceEntry(String token,UUID requesterUuid,UUID targetUuid,String targetName,long createdAtMillis,long expiresAtMillis){this(token,requesterUuid,targetUuid,targetName,createdAtMillis,expiresAtMillis,false);}}

    public enum TrackState {
        REQUESTED,
        SESSION_ACTIVE,
        TELEPORT_SEEN,
        COMMITTED,
        RELEASED,
        PENDING_AMBIGUOUS
    }

    public enum NativeSessionState {
        PENDING,
        ACCEPT_COUNTDOWN,
        WARMUP,
        TELEPORTING,
        CANCELLED,
        COMPLETED
    }

    public static final class ActiveTrack {
        public final String txId;
        public final UUID requesterUuid;
        public final UUID targetUuid;
        public final Object capturedRequestRef;
        public final long requestCreatedAt;
        public final long requestExpiresAt;
        public Object capturedSessionRef;
        public TrackState state = TrackState.REQUESTED;
        public int missingRequestGraceTicks = 0;
        public String destWorld;
        public double destX;
        public double destY;
        public double destZ;

        public ActiveTrack(String txId, UUID requesterUuid, UUID targetUuid, Object capturedRequestRef, long requestCreatedAt, long requestExpiresAt) {
            this.txId = txId;
            this.requesterUuid = requesterUuid;
            this.targetUuid = targetUuid;
            this.capturedRequestRef = capturedRequestRef;
            this.requestCreatedAt = requestCreatedAt;
            this.requestExpiresAt = requestExpiresAt;
        }
    }

    public enum TokenConsumeStatus {
        PROCEED_USE_COUPON,
        USE_NORMAL_NO_CHARGE,
        REJECT_INVALID_TOKEN,
        REJECT_EXPIRED_TOKEN,
        REJECT_WRONG_OWNER_OR_TARGET,
        REJECT_NO_PERMISSION,
        REJECT_PERMANENT_BYPASS,
        REJECT_BYPASS_DISABLED,
        REJECT_INSUFFICIENT_COUPON,
        REJECT_ALREADY_TRACKING
    }

    public record ConsumeDecision(TokenConsumeStatus status, String txId, String safeMessage) {}

    public record RequestIdentity(
            Object requestRef,
            UUID senderUuid,
            UUID targetUuid,
            long createdAt,
            long expiresAt,
            boolean expired
    ) {}

    public enum DispatchOutcome {
        REQUEST_VERIFIED_TRACKING,
        RELEASED_NO_REQUEST,
        AMBIGUOUS_PENDING
    }

    public record FinalizeResult(TrackState state, String txId, String detail) {}

    /** Exactly ONE active nonce per requester to prevent unbounded map growth. */
    private final Map<UUID, NonceEntry> nonceByRequester = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastPromptAtMillis = new ConcurrentHashMap<>();
    private final Map<UUID, ActiveTrack> activeByRequester = new ConcurrentHashMap<>();
    private final TpaCouponEntitlementPort ledger;

    public TpaCouponCore(TpaCouponEntitlementPort ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    public static UUID offlineUuidForName(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    public static boolean isAllowedQaIdentity(String name, UUID uuid) {
        return name != null && uuid != null
                && ALLOWED_QA_NAMES.contains(name)
                && offlineUuidForName(name).equals(uuid);
    }

    public static boolean isEnvAllowed(
            boolean markerRegularNoFollow,
            boolean markerIsSymlink,
            String markerContent,
            String ip,
            int port,
            String tpHandlerVersion,
            String executorClassName
    ) {
        return markerRegularNoFollow
                && !markerIsSymlink
                && markerContent != null
                && REQUIRED_MARKER_CONTENT.equals(markerContent.trim())
                && REQUIRED_LOOPBACK_IP.equals(ip == null ? "" : ip.trim())
                && port == REQUIRED_QA_PORT
                && REQUIRED_TPHANDLER_VERSION.equals(tpHandlerVersion)
                && EXPECTED_TPA_EXECUTOR_CLASS.equals(executorClassName);
    }

    public static String extractCouponToken(String[] args) {
        if (args == null || args.length != 2) return null;
        if (args[1] != null && args[1].startsWith(TOKEN_PREFIX) && args[1].length() > TOKEN_PREFIX.length()) {
            return args[1].substring(TOKEN_PREFIX.length());
        }
        return null;
    }

    public static boolean hasMalformedCouponArg(String[] args) {
        if (args == null) return false;
        for (String a : args) {
            if (a != null && a.startsWith(TOKEN_PREFIX)) {
                return args.length != 2 || a.length() <= TOKEN_PREFIX.length();
            }
        }
        return false;
    }

    public int activeTrackCount() {
        return activeByRequester.size();
    }

    public boolean hasActiveTracks() {
        return !activeByRequester.isEmpty();
    }

    public int nonceCount() {
        return nonceByRequester.size();
    }

    public void pruneExpiredNonces(long nowMillis) {
        nonceByRequester.entrySet().removeIf(e -> nowMillis > e.getValue().expiresAtMillis());
    }

    /**
     * Issues at most ONE single-use opaque random nonce per requester (overwriting any previous one).
     */
    public NonceEntry maybeIssuePromptNonce(
            UUID requesterUuid,
            UUID targetUuid,
            String targetName,
            int remainingCooldownSeconds,
            boolean hasTpaPerm,
            boolean hasAnyPermanentBypass,
            boolean bypassEnabled,
            long nowMillis
    ) {return issue(requesterUuid,targetUuid,targetName,remainingCooldownSeconds,hasTpaPerm,hasAnyPermanentBypass,bypassEnabled,nowMillis,false);}
    public NonceEntry issueFastNonce(UUID requesterUuid,UUID targetUuid,String targetName,boolean hasTpaPerm,boolean hasAnyPermanentBypass,boolean bypassEnabled,long nowMillis){return issue(requesterUuid,targetUuid,targetName,30,hasTpaPerm,hasAnyPermanentBypass,bypassEnabled,nowMillis,true);}
    private NonceEntry issue(UUID requesterUuid,UUID targetUuid,String targetName,int remainingCooldownSeconds,boolean hasTpaPerm,boolean hasAnyPermanentBypass,boolean bypassEnabled,long nowMillis,boolean explicitFast){
        pruneExpiredNonces(nowMillis);
        if (!hasTpaPerm || hasAnyPermanentBypass || !bypassEnabled || remainingCooldownSeconds <= 0) return null;
        if (requesterUuid.equals(targetUuid)) return null;
        if (ledger.getAvailableBalance(requesterUuid) < 1) return null;
        if (activeByRequester.containsKey(requesterUuid)) return null;

        Long last = lastPromptAtMillis.get(requesterUuid);
        if (last != null && (nowMillis - last) < PROMPT_RATE_LIMIT_MILLIS) return null;
        lastPromptAtMillis.put(requesterUuid, nowMillis);

        long ttl = Math.min(MAX_NONCE_TTL_MILLIS, Math.max(5_000L, remainingCooldownSeconds * 1_000L));
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        NonceEntry entry = new NonceEntry(token, requesterUuid, targetUuid, targetName, nowMillis, nowMillis + ttl,explicitFast);
        nonceByRequester.put(requesterUuid, entry); // strictly 1 active nonce per requester
        return entry;
    }

    /**
     * Validates and atomically consumes the requester's single nonce, then durably reserves one coupon.
     * Never logs or returns the raw token.
     */
    public ConsumeDecision consumeAndReserve(
            String rawToken,
            UUID requesterUuid,
            UUID targetUuid,
            boolean hasTpaPerm,
            boolean hasAnyPermanentBypass,
            boolean bypassEnabled,
            boolean isOnCooldown,
            long nowMillis
    ) {
        pruneExpiredNonces(nowMillis);
        if (rawToken == null || rawToken.isBlank()) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_INVALID_TOKEN, null, "invalid coupon request");
        }
        NonceEntry entry = nonceByRequester.get(requesterUuid);
        if (entry == null || !constantTimeEquals(entry.token(), rawToken)) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_INVALID_TOKEN, null, "coupon token invalid or already used");
        }
        // Single-use atomic consume only after matching requester entry
        if (!nonceByRequester.remove(requesterUuid, entry)) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_INVALID_TOKEN, null, "coupon token already consumed");
        }
        if (nowMillis > entry.expiresAtMillis()) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_EXPIRED_TOKEN, null, "coupon prompt expired");
        }
        if (!entry.requesterUuid().equals(requesterUuid) || !entry.targetUuid().equals(targetUuid)) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_WRONG_OWNER_OR_TARGET, null, "coupon token does not match requester/target");
        }
        if (!hasTpaPerm) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_NO_PERMISSION, null, "missing tphandler.tpa permission");
        }
        if (hasAnyPermanentBypass) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_PERMANENT_BYPASS, null, "permanent bypass permission present; coupon refused");
        }
        if (!isOnCooldown&&!entry.explicitFast()) {
            return new ConsumeDecision(TokenConsumeStatus.USE_NORMAL_NO_CHARGE, null, "cooldown already ended; using normal /tpa without spending coupon");
        }
        if (!bypassEnabled) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_BYPASS_DISABLED, null, "native bypass.enabled is false; coupon unavailable");
        }
        if (activeByRequester.containsKey(requesterUuid)) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_ALREADY_TRACKING, null, "existing active coupon TPA pending");
        }

        String txId = "tpa-" + requesterUuid.toString().substring(0, 8) + "-" + nowMillis + "-" + (RNG.nextInt(9000) + 1000);
        try {
            var res = ledger.reserve(txId, requesterUuid, TpaCouponEntitlementPort.COUPON_TYPE, 1, "tpa_coupon:" + txId);
            if (res == null || res.status() != TpaCouponEntitlementPort.OpStatus.OK) {
                return new ConsumeDecision(TokenConsumeStatus.REJECT_INSUFFICIENT_COUPON, txId,
                        "reserve failed: " + (res == null ? "null" : res.status()));
            }
        } catch (RuntimeException ex) {
            return new ConsumeDecision(TokenConsumeStatus.REJECT_INSUFFICIENT_COUPON, txId, "reserve exception: " + ex.getClass().getSimpleName());
        }
        return new ConsumeDecision(TokenConsumeStatus.PROCEED_USE_COUPON, txId, "reserved");
    }

    /**
     * Strict post-execution request verification:
     * - Rejects any pre-existing request object reference.
     * - Requires createdAt >= callStartMillis (no backward grace window!), expiresAt > createdAt, !expired.
     * - Releases ONLY when observedRequest == null AND !executorThrew AND !hasOutgoingOrSession.
     * - Any ambiguity or exception marks PENDING_AMBIGUOUS (never blind release/retry).
     */
    public DispatchOutcome afterNativeExecute(
            String txId,
            UUID requesterUuid,
            UUID targetUuid,
            Object preExistingRequestRef,
            long callStartMillis,
            boolean executorThrew,
            boolean hasOutgoingOrSession,
            RequestIdentity observedRequest
    ) {
        if (executorThrew) {
            safeMarkAmbiguous(txId, requesterUuid, "native executor threw exception");
            return DispatchOutcome.AMBIGUOUS_PENDING;
        }
        if (observedRequest == null) {
            if (!hasOutgoingOrSession) {
                var fin = safeRelease(txId, requesterUuid, "request_not_created");
                return fin.state() == TrackState.RELEASED ? DispatchOutcome.RELEASED_NO_REQUEST : DispatchOutcome.AMBIGUOUS_PENDING;
            }
            safeMarkAmbiguous(txId, requesterUuid, "no target request found but outgoing/session active");
            return DispatchOutcome.AMBIGUOUS_PENDING;
        }
        boolean isNewObj = observedRequest.requestRef() != null && observedRequest.requestRef() != preExistingRequestRef;
        boolean identityOk = requesterUuid.equals(observedRequest.senderUuid())
                && targetUuid.equals(observedRequest.targetUuid())
                && observedRequest.createdAt() >= callStartMillis
                && observedRequest.expiresAt() > observedRequest.createdAt()
                && !observedRequest.expired();
        if (!isNewObj || !identityOk) {
            safeMarkAmbiguous(txId, requesterUuid, "observed request failed strict identity/time verification");
            return DispatchOutcome.AMBIGUOUS_PENDING;
        }
        activeByRequester.put(requesterUuid, new ActiveTrack(
                txId, requesterUuid, targetUuid, observedRequest.requestRef(),
                observedRequest.createdAt(), observedRequest.expiresAt()
        ));
        return DispatchOutcome.REQUEST_VERIFIED_TRACKING;
    }

    public ActiveTrack getActiveTrack(UUID requesterUuid) {
        return activeByRequester.get(requesterUuid);
    }

    public ActiveTrack findByTarget(UUID targetUuid) {
        for (ActiveTrack t : activeByRequester.values()) {
            if (targetUuid.equals(t.targetUuid)) return t;
        }
        return null;
    }

    /**
     * Captures exact matching TpaSession object on transition or sweep.
     * Refuses to replace an already-captured session with a different instance.
     */
    public boolean bindSession(UUID requesterUuid, Object sessionRef, UUID sessionRequester, UUID sessionTarget) {
        ActiveTrack t = activeByRequester.get(requesterUuid);
        if (t == null || sessionRef == null) return false;
        if (!t.requesterUuid.equals(sessionRequester) || !t.targetUuid.equals(sessionTarget)) return false;
        if (t.capturedSessionRef != null) {
            return t.capturedSessionRef == sessionRef;
        }
        t.capturedSessionRef = sessionRef;
        if (t.state == TrackState.REQUESTED) {
            t.state = TrackState.SESSION_ACTIVE;
        }
        return true;
    }

    /**
     * Called on bounded active-only sweep (e.g. 1 Hz when activeByRequester is non-empty).
     * Safely releases cancelled/denied/expired/Guard-rejected requests even when no TeleportEvent fires.
     */
    public FinalizeResult sweepTrack(
            UUID requesterUuid,
            Object currentRequestRef,
            Object currentSessionRef,
            UUID currentSessionRequester,
            UUID currentSessionTarget,
            NativeSessionState currentSessionState,
            long nowMillis
    ) {
        ActiveTrack t = activeByRequester.get(requesterUuid);
        if (t == null || t.state == TrackState.TELEPORT_SEEN) return null;

        // If matching session is present, bind exact object reference
        if (currentSessionRef != null && requesterUuid.equals(currentSessionRequester) && t.targetUuid.equals(currentSessionTarget)) {
            if (t.capturedSessionRef == null) {
                bindSession(requesterUuid, currentSessionRef, currentSessionRequester, currentSessionTarget);
            }
            if (t.capturedSessionRef == currentSessionRef) {
                if (currentSessionState == NativeSessionState.CANCELLED) {
                    activeByRequester.remove(requesterUuid, t);
                    return safeRelease(t.txId, requesterUuid, "session_cancelled_before_teleport");
                }
                return null;
            }
            // Different session object replaced the tracked session -> fall through to PENDING_AMBIGUOUS
        }

        // If a DIFFERENT session exists for this requester, do NOT touch it and hold original ambiguous
        if (currentSessionRef != null && t.capturedSessionRef != null && currentSessionRef != t.capturedSessionRef) {
            activeByRequester.remove(requesterUuid, t);
            t.state = TrackState.PENDING_AMBIGUOUS;
            safeMarkAmbiguous(t.txId, requesterUuid, "different session replaced tracked session");
            return new FinalizeResult(TrackState.PENDING_AMBIGUOUS, t.txId, "session replaced");
        }

        // If exact request is still present and not expired, keep waiting
        if (currentRequestRef != null && currentRequestRef == t.capturedRequestRef) {
            t.missingRequestGraceTicks = 0;
            if (nowMillis > t.requestExpiresAt + 5_000L) {
                activeByRequester.remove(requesterUuid, t);
                return safeRelease(t.txId, requesterUuid, "request_expired");
            }
            return null;
        }

        // If captured session was already removed (without TeleportEvent seen) -> wait 1 grace tick then release
        t.missingRequestGraceTicks++;
        if (t.missingRequestGraceTicks >= 2) {
            activeByRequester.remove(requesterUuid, t);
            if (t.capturedSessionRef != null && currentSessionState == NativeSessionState.COMPLETED) {
                t.state = TrackState.PENDING_AMBIGUOUS;
                safeMarkAmbiguous(t.txId, requesterUuid, "session completed without observed teleport event");
                return new FinalizeResult(TrackState.PENDING_AMBIGUOUS, t.txId, "completed without teleport event");
            }
            return safeRelease(t.txId, requesterUuid, "request_or_session_ended_no_teleport");
        }
        return null;
    }

    public FinalizeResult releaseIfBeforeTeleport(UUID requesterUuid, String reason) {
        ActiveTrack t = activeByRequester.get(requesterUuid);
        if (t == null || (t.state != TrackState.REQUESTED && t.state != TrackState.SESSION_ACTIVE)) return null;
        if (activeByRequester.remove(requesterUuid, t)) {
            return safeRelease(t.txId, requesterUuid, reason);
        }
        return null;
    }

    /**
     * Captures exact matching TpaSession + target instant location on uncancelled MONITOR PLUGIN teleport.
     */
    public boolean markTeleportSeen(
            UUID requesterUuid,
            Object sessionRef,
            UUID sessionRequester,
            UUID sessionTarget,
            boolean sessionIsTeleporting,
            boolean isPluginCause,
            String fromWorld,
            String toWorld,
            String targetWorld,
            double targetX,
            double targetY,
            double targetZ,
            double toX,
            double toY,
            double toZ
    ) {
        ActiveTrack t = activeByRequester.get(requesterUuid);
        if (t == null || (t.state != TrackState.REQUESTED && t.state != TrackState.SESSION_ACTIVE)) return false;
        if (!isPluginCause || !sessionIsTeleporting || sessionRef == null) return false;
        if (!t.requesterUuid.equals(sessionRequester) || !t.targetUuid.equals(sessionTarget)) return false;
        if (t.capturedSessionRef != null && t.capturedSessionRef != sessionRef) return false;
        if (fromWorld == null || !fromWorld.equals(toWorld)) return false;
        if (targetWorld == null || !targetWorld.equals(toWorld)) return false;
        // Verify teleport destination matches target player's actual instant location (not arbitrary event.to)
        double dxT = toX - targetX;
        double dyT = toY - targetY;
        double dzT = toZ - targetZ;
        if ((dxT * dxT + dyT * dyT + dzT * dzT) > 2.25) return false; // within 1.5 blocks of target

        t.capturedSessionRef = sessionRef;
        t.state = TrackState.TELEPORT_SEEN;
        t.destWorld = targetWorld;
        t.destX = targetX;
        t.destY = targetY;
        t.destZ = targetZ;
        return true;
    }

    /**
     * Next-tick arrival confirmation checking BOTH exact captured session state AND physical arrival.
     */
    public FinalizeResult confirmArrivalNextTick(
            UUID requesterUuid,
            NativeSessionState capturedSessionState,
            boolean online,
            String currentWorld,
            double x,
            double y,
            double z
    ) {
        ActiveTrack t = activeByRequester.remove(requesterUuid);
        if (t == null) return null;
        if (t.state != TrackState.TELEPORT_SEEN) {
            return new FinalizeResult(t.state, t.txId, "not in TELEPORT_SEEN");
        }
        boolean nearDest = online && t.destWorld != null && t.destWorld.equals(currentWorld)
                && distanceSq(x, y, z, t.destX, t.destY, t.destZ) <= 9.0; // within 3 blocks

        if (capturedSessionState == NativeSessionState.COMPLETED && nearDest) {
            return safeCommit(t.txId, requesterUuid);
        }
        if (capturedSessionState == NativeSessionState.CANCELLED && !nearDest) {
            return safeRelease(t.txId, requesterUuid, "session_cancelled_not_arrived");
        }
        t.state = TrackState.PENDING_AMBIGUOUS;
        safeMarkAmbiguous(t.txId, requesterUuid, "ambiguous next-tick session=" + capturedSessionState + " nearDest=" + nearDest);
        return new FinalizeResult(TrackState.PENDING_AMBIGUOUS, t.txId, "ambiguous arrival");
    }

    public void cleanupPlayer(UUID playerId) {
        lastPromptAtMillis.remove(playerId);
        nonceByRequester.remove(playerId);
        nonceByRequester.entrySet().removeIf(e -> playerId.equals(e.getValue().targetUuid()));
    }

    public void markAllActiveAmbiguousOnShutdown() {
        for (ActiveTrack t : activeByRequester.values()) {
            t.state = TrackState.PENDING_AMBIGUOUS;
            safeMarkAmbiguous(t.txId, t.requesterUuid, "plugin_disable_in_flight");
        }
        activeByRequester.clear();
        nonceByRequester.clear();
        lastPromptAtMillis.clear();
    }

    private FinalizeResult safeCommit(String txId, UUID requesterUuid) {
        try {
            var res = ledger.commit(txId, requesterUuid);
            if (res != null && res.status() == TpaCouponEntitlementPort.OpStatus.OK) {
                return new FinalizeResult(TrackState.COMMITTED, txId, "committed");
            }
            safeMarkAmbiguous(txId, requesterUuid, "commit_non_ok:" + (res == null ? "null" : res.status()));
            return new FinalizeResult(TrackState.PENDING_AMBIGUOUS, txId, "commit non-OK: " + (res == null ? "null" : res.status()));
        } catch (RuntimeException ex) {
            safeMarkAmbiguous(txId, requesterUuid, "commit_exception:" + ex.getClass().getSimpleName());
            return new FinalizeResult(TrackState.PENDING_AMBIGUOUS, txId, "commit exception");
        }
    }

    private FinalizeResult safeRelease(String txId, UUID requesterUuid, String reason) {
        try {
            var res = ledger.release(txId, requesterUuid, reason);
            if (res != null && res.status() == TpaCouponEntitlementPort.OpStatus.OK) {
                return new FinalizeResult(TrackState.RELEASED, txId, "released:" + reason);
            }
            safeMarkAmbiguous(txId, requesterUuid, "release_non_ok:" + (res == null ? "null" : res.status()));
            return new FinalizeResult(TrackState.PENDING_AMBIGUOUS, txId, "release non-OK: " + (res == null ? "null" : res.status()));
        } catch (RuntimeException ex) {
            safeMarkAmbiguous(txId, requesterUuid, "release_exception:" + ex.getClass().getSimpleName());
            return new FinalizeResult(TrackState.PENDING_AMBIGUOUS, txId, "release exception");
        }
    }

    private void safeMarkAmbiguous(String txId, UUID requesterUuid, String reason) {
        try {
            ledger.markAmbiguous(txId, requesterUuid, reason);
        } catch (RuntimeException ignored) {}
    }

    private static double distanceSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2;
        double dy = y1 - y2;
        double dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }
}
