package dev.offering;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable point-in-time snapshot of offering state for queries and invariant checks.
 *
 * <p>Uses {@link LinkedHashSet} wrapped with {@link Collections#unmodifiableSet} rather than
 * {@link Set#copyOf} so iteration preserves deterministic enrollment order.
 */
public record OfferingSnapshot(
        Set<String> enrolled,
        List<String> waitlist,
        int capacity,
        int availableSeats
) {
    public OfferingSnapshot {
        Objects.requireNonNull(enrolled, "enrolled must not be null");
        Objects.requireNonNull(waitlist, "waitlist must not be null");
        enrolled = Collections.unmodifiableSet(new LinkedHashSet<>(enrolled));
        waitlist = List.copyOf(waitlist);
    }
}
