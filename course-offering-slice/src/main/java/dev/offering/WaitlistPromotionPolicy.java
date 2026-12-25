package dev.offering;

/**
 * Policy applied when an ineligible learner is encountered during FIFO waitlist promotion.
 */
public enum WaitlistPromotionPolicy {
    /** Evict ineligible learners encountered while searching for a promotable candidate. */
    SKIP_AND_REMOVE,
    /** Retain ineligible learners in their original FIFO positions and check the next candidate. */
    SKIP_AND_RETAIN
}
