package dev.offering;

import java.util.List;
import java.util.Objects;

/**
 * Structured outcome of a {@code drop} request.
 *
 * @param status             outcome classification
 * @param learnerId          normalized learner ID, or {@code null} for {@code INVALID_INPUT}
 * @param promotedLearnerIds learners promoted from the waitlist on this call, in FIFO order
 * @param skippedLearnerIds  ineligible learners encountered during this promotion pass, in FIFO order
 */
public record DropResult(
        DropStatus status,
        String learnerId,
        List<String> promotedLearnerIds,
        List<String> skippedLearnerIds
) {
    public DropResult {
        Objects.requireNonNull(status, "status must not be null");
        promotedLearnerIds = List.copyOf(Objects.requireNonNull(promotedLearnerIds, "promotedLearnerIds must not be null"));
        skippedLearnerIds = List.copyOf(Objects.requireNonNull(skippedLearnerIds, "skippedLearnerIds must not be null"));
    }
}
