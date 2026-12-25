package dev.offering;

import java.util.Objects;

/**
 * Structured outcome of an {@code enroll} request.
 *
 * @param status                outcome classification
 * @param learnerId             normalized learner ID, or {@code null} for {@code INVALID_INPUT}
 * @param waitlistPosition      1-based FIFO position for {@code WAITLISTED} or {@code ALREADY_WAITLISTED}; else {@code null}
 * @param missingPrerequisiteId required prerequisite ID for {@code PREREQUISITE_MISSING}; else {@code null}
 */
public record EnrollResult(
        EnrollStatus status,
        String learnerId,
        Integer waitlistPosition,
        String missingPrerequisiteId
) {
    public EnrollResult {
        Objects.requireNonNull(status, "status must not be null");
    }
}
