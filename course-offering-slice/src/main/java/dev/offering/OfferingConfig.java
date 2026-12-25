package dev.offering;

/**
 * Immutable startup configuration for a single course offering.
 *
 * <p>Normalizes {@code offeringId} and {@code requiredPrerequisiteId} with {@link String#strip()}
 * and fails fast with {@link IllegalArgumentException} on invalid configuration.
 */
public record OfferingConfig(
        String offeringId,
        int capacity,
        String requiredPrerequisiteId,
        WaitlistPromotionPolicy waitlistPromotionPolicy
) {
    public OfferingConfig {
        if (offeringId == null || offeringId.isBlank()) {
            throw new IllegalArgumentException("offeringId must not be null or blank");
        }
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be greater than 0, got: " + capacity);
        }
        if (requiredPrerequisiteId == null || requiredPrerequisiteId.isBlank()) {
            throw new IllegalArgumentException("requiredPrerequisiteId must not be null or blank");
        }
        if (waitlistPromotionPolicy == null) {
            throw new IllegalArgumentException("waitlistPromotionPolicy must not be null");
        }
        offeringId = offeringId.strip();
        requiredPrerequisiteId = requiredPrerequisiteId.strip();
    }

    /** Creates a config defaulting {@code waitlistPromotionPolicy} to {@link WaitlistPromotionPolicy#SKIP_AND_REMOVE}. */
    public OfferingConfig(String offeringId, int capacity, String requiredPrerequisiteId) {
        this(offeringId, capacity, requiredPrerequisiteId, WaitlistPromotionPolicy.SKIP_AND_REMOVE);
    }
}
