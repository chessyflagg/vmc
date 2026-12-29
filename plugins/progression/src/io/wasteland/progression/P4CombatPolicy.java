package io.wasteland.progression;

/** Pure deterministic math for the two approved narrow combat enhancements. */
final class P4CombatPolicy {
    private P4CombatPolicy() {}

    /**
     * Vampire blade direct hostile PvE hit: +bonus of the event's base damage, flat extra capped at maxFlat.
     * Non-positive / non-finite input is returned unchanged.
     */
    static double vampireBladeDamage(double baseDamage, double bonus, double maxFlat) {
        if (!(baseDamage > 0.0) || !Double.isFinite(baseDamage) || !(bonus > 0.0) || !Double.isFinite(bonus) || !(maxFlat > 0.0) || !Double.isFinite(maxFlat)) return baseDamage;
        double extra = Math.min(baseDamage * bonus, maxFlat);
        double out = baseDamage + extra;
        return Double.isFinite(out) && out > baseDamage ? out : baseDamage;
    }

    /**
     * Slime steel armor: each matching worn piece reduces direct zombie damage by perPiece, at most maxPieces.
     * The multiplier is clamped to [0.5, 1.0] as a defensive bound; 4 * 3% = 0.88 in the approved data.
     */
    static double slimeSteelMultiplier(int matchingPieces, double perPiece, int maxPieces) {
        if (!(perPiece > 0.0) || !Double.isFinite(perPiece)) return 1.0;
        int pieces = Math.max(0, Math.min(Math.max(0, maxPieces), matchingPieces));
        double multiplier = 1.0 - pieces * perPiece;
        if (!Double.isFinite(multiplier)) return 1.0;
        return Math.max(0.5, Math.min(1.0, multiplier));
    }
}
