package dev.offering;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Bounded in-memory service managing enroll, drop, and FIFO waitlist promotion for one offering.
 *
 * <p>Core state invariants (maintained before and after every operation):
 * <ul>
 *   <li><b>Capacity bound:</b> {@code 0 <= enrolled.size() <= config.capacity()}.</li>
 *   <li><b>Mutual exclusion:</b> {@code enrolled} and {@code waitlist} are strictly disjoint; dropped
 *       or evicted learners leave no tombstones.</li>
 *   <li><b>Canonical uniqueness:</b> IDs are stripped via {@link String#strip()} (case-sensitive),
 *       with no nulls, blanks, duplicates, or surrounding whitespace stored.</li>
 *   <li><b>FIFO preservation:</b> skipping ineligible learners never reorders remaining waitlisted
 *       learners; any learner who drops or is evicted and later re-enrolls joins at the back.</li>
 *   <li><b>Work-conservation:</b> under {@link WaitlistPromotionPolicy#SKIP_AND_REMOVE}, a non-empty
 *       waitlist implies {@code enrolled.size() == config.capacity()}. Under
 *       {@link WaitlistPromotionPolicy#SKIP_AND_RETAIN}, every seat-freeing {@code drop} and every
 *       eligible {@code enroll} fills open seats with eligible waitlisted learners in FIFO order
 *       before seating a newcomer; an open seat may coexist with a non-empty waitlist only while
 *       waiting learners remain ineligible (or regain eligibility before the next seat-freeing
 *       {@code drop} or eligible {@code enroll}).</li>
 *   <li><b>Pull-based promotion:</b> only {@code drop} of an enrolled learner or an eligible
 *       {@code enroll} while seats are open triggers promotion; {@code REMOVED_FROM_WAITLIST} and
 *       rejected calls never mutate state or promote anyone.</li>
 * </ul>
 *
 * <p><b>Thread-safety:</b> all reads and writes to {@code enrolled} and {@code waitlist}, plus
 * {@code hasPrerequisite} checks, are serialized by a private monitor lock so check-then-act
 * transitions and snapshots are atomic. Prerequisite checks are staged before mutating state so
 * predicate exceptions leave state intact. The injected {@code hasPrerequisite} predicate must be
 * fast, non-blocking, must not call {@code enroll} or {@code drop} on the same thread (enforced
 * with {@link IllegalStateException}), and must not block waiting on another thread that calls
 * this service (deadlock risk).
 */
public final class CourseOfferingService {

    private final Object lock = new Object();
    private final OfferingConfig config;
    private final Predicate<String> hasPrerequisite;
    private final Set<String> enrolled = new LinkedHashSet<>();
    private final Set<String> waitlist = new LinkedHashSet<>();
    private boolean evaluatingPrerequisite;

    /**
     * @param config          offering configuration (non-null)
     * @param hasPrerequisite returns {@code true} if the normalized learner ID currently holds
     *                        {@code config.requiredPrerequisiteId()} (non-null)
     */
    public CourseOfferingService(OfferingConfig config, Predicate<String> hasPrerequisite) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.hasPrerequisite = Objects.requireNonNull(hasPrerequisite, "hasPrerequisite must not be null");
    }

    /**
     * Attempts to enroll a learner or append them to the waitlist if the offering is full.
     *
     * <p>Precedence: {@code INVALID_INPUT} -&gt; duplicate state ({@code ALREADY_ENROLLED} /
     * {@code ALREADY_WAITLISTED}) -&gt; {@code PREREQUISITE_MISSING} -&gt; {@code ENROLLED} / {@code WAITLISTED}.
     * Duplicate checks run before prerequisite checks so an already-active learner whose
     * eligibility later lapsed still receives their duplicate status.
     */
    public EnrollResult enroll(String rawLearnerId) {
        String learnerId = normalizeLearnerId(rawLearnerId);
        if (learnerId == null) {
            return new EnrollResult(EnrollStatus.INVALID_INPUT, null, null, null);
        }

        synchronized (lock) {
            rejectIfReentering();
            if (enrolled.contains(learnerId)) {
                return new EnrollResult(EnrollStatus.ALREADY_ENROLLED, learnerId, null, null);
            }
            if (waitlist.contains(learnerId)) {
                if (enrolled.size() < config.capacity() && checkPrerequisite(learnerId)) {
                    PromotionPlan plan = stagePromotions(config.capacity() - enrolled.size(), learnerId);
                    applyPromotionPlan(plan);
                    if (plan.promoted().contains(learnerId)) {
                        return new EnrollResult(EnrollStatus.ENROLLED, learnerId, null, null);
                    }
                }
                return new EnrollResult(EnrollStatus.ALREADY_WAITLISTED, learnerId, waitlistPositionOf(learnerId), null);
            }
            if (!checkPrerequisite(learnerId)) {
                return new EnrollResult(
                        EnrollStatus.PREREQUISITE_MISSING,
                        learnerId,
                        null,
                        config.requiredPrerequisiteId()
                );
            }
            if (enrolled.size() < config.capacity()) {
                if (!waitlist.isEmpty()) {
                    PromotionPlan plan = stagePromotions(config.capacity() - enrolled.size(), null);
                    applyPromotionPlan(plan);
                }
                if (enrolled.size() < config.capacity()) {
                    enrolled.add(learnerId);
                    return new EnrollResult(EnrollStatus.ENROLLED, learnerId, null, null);
                }
            }
            waitlist.add(learnerId);
            return new EnrollResult(EnrollStatus.WAITLISTED, learnerId, waitlist.size(), null);
        }
    }

    /**
     * Removes an enrolled learner (triggering FIFO waitlist promotion) or withdraws a waitlisted
     * learner (without triggering promotion).
     */
    public DropResult drop(String rawLearnerId) {
        String learnerId = normalizeLearnerId(rawLearnerId);
        if (learnerId == null) {
            return new DropResult(DropStatus.INVALID_INPUT, null, List.of(), List.of());
        }

        synchronized (lock) {
            rejectIfReentering();
            if (enrolled.contains(learnerId)) {
                return dropEnrolledWithPromotion(learnerId);
            }
            if (waitlist.remove(learnerId)) {
                return new DropResult(DropStatus.REMOVED_FROM_WAITLIST, learnerId, List.of(), List.of());
            }
            return new DropResult(DropStatus.NOT_ENROLLED, learnerId, List.of(), List.of());
        }
    }

    /** Returns an immutable, internally consistent snapshot of the current offering state. */
    public OfferingSnapshot snapshot() {
        synchronized (lock) {
            int availableSeats = config.capacity() - enrolled.size();
            return new OfferingSnapshot(enrolled, List.copyOf(waitlist), config.capacity(), availableSeats);
        }
    }

    /**
     * Returns an unmodifiable snapshot copy of currently enrolled learner IDs in deterministic
     * enrollment order. Copied while holding {@code lock} so no mutable reference escapes.
     */
    public Set<String> getEnrolled() {
        synchronized (lock) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(enrolled));
        }
    }

    /**
     * Returns an unmodifiable snapshot copy of currently waitlisted learner IDs in FIFO order.
     * Copied while holding {@code lock} so no mutable reference escapes.
     */
    public List<String> getWaitlist() {
        synchronized (lock) {
            return List.copyOf(waitlist);
        }
    }

    // Must be called while holding lock for a learner currently in enrolled.
    private DropResult dropEnrolledWithPromotion(String droppedLearnerId) {
        int seatsToFill = config.capacity() - (enrolled.size() - 1);
        PromotionPlan plan = stagePromotions(seatsToFill, null);

        enrolled.remove(droppedLearnerId);
        applyPromotionPlan(plan);
        return new DropResult(DropStatus.DROPPED, droppedLearnerId, plan.promoted(), plan.skipped());
    }

    // Must be called while holding lock; evaluates candidates without mutating offering state.
    private PromotionPlan stagePromotions(int seatsToFill, String knownEligibleId) {
        List<String> promoted = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> toEvict = new ArrayList<>();

        for (String candidate : waitlist) {
            if (promoted.size() >= seatsToFill) {
                break;
            }
            if (candidate.equals(knownEligibleId) || checkPrerequisite(candidate)) {
                promoted.add(candidate);
            } else {
                skipped.add(candidate);
                if (config.waitlistPromotionPolicy() == WaitlistPromotionPolicy.SKIP_AND_REMOVE) {
                    toEvict.add(candidate);
                }
            }
        }
        return new PromotionPlan(promoted, skipped, toEvict);
    }

    private void applyPromotionPlan(PromotionPlan plan) {
        for (String evicted : plan.toEvict()) {
            waitlist.remove(evicted);
        }
        for (String promoted : plan.promoted()) {
            waitlist.remove(promoted);
            enrolled.add(promoted);
        }
    }

    private void rejectIfReentering() {
        if (evaluatingPrerequisite) {
            throw new IllegalStateException("Re-entrant enroll/drop call from hasPrerequisite predicate is not allowed");
        }
    }

    private boolean checkPrerequisite(String learnerId) {
        evaluatingPrerequisite = true;
        try {
            return hasPrerequisite.test(learnerId);
        } finally {
            evaluatingPrerequisite = false;
        }
    }

    private record PromotionPlan(List<String> promoted, List<String> skipped, List<String> toEvict) {}

    // Must be called while holding lock for a learner already known to be in waitlist.
    private int waitlistPositionOf(String learnerId) {
        int position = 1;
        for (String candidate : waitlist) {
            if (candidate.equals(learnerId)) {
                return position;
            }
            position++;
        }
        throw new IllegalStateException("Waitlisted learner missing during position lookup: " + learnerId);
    }

    private static String normalizeLearnerId(String rawLearnerId) {
        if (rawLearnerId == null || rawLearnerId.isBlank()) {
            return null;
        }
        return rawLearnerId.strip();
    }
}
