package io.wasteland.progression.season;

/**
 * P3-103 activation origin. QA and PRODUCTION are mutually exclusive hard gates.
 * NONE is used by LEGACY_DEFAULT / FAIL_CLOSED decisions.
 */
public enum SeasonActivationOrigin {
    NONE,
    QA,
    PRODUCTION
}
