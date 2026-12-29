package io.wasteland.progression;

import java.math.BigInteger;
import java.util.Objects;

/**
 * One-time theme-choice tier. Only the choice tier is stepped; materials are always settled linearly.
 * NONE: score &lt; 10, STANDARD: 10 &lt;= score &lt; 35, MAJOR: score &gt;= 35 (exact rational comparison).
 */
public enum ChoiceTier {
    NONE,
    STANDARD,
    MAJOR;

    public static final int STANDARD_MIN_POINTS = 10;
    public static final int MAJOR_MIN_POINTS = 35;

    /** Classify the exact score numerator/denominator (denominator &gt; 0, numerator &gt;= 0). */
    public static ChoiceTier classify(BigInteger numerator, BigInteger denominator) {
        Objects.requireNonNull(numerator, "numerator");
        Objects.requireNonNull(denominator, "denominator");
        if (denominator.signum() <= 0 || numerator.signum() < 0) {
            throw new IllegalArgumentException("score must be a non-negative fraction with positive denominator");
        }
        if (numerator.compareTo(denominator.multiply(BigInteger.valueOf(MAJOR_MIN_POINTS))) >= 0) {
            return MAJOR;
        }
        if (numerator.compareTo(denominator.multiply(BigInteger.valueOf(STANDARD_MIN_POINTS))) >= 0) {
            return STANDARD;
        }
        return NONE;
    }
}
