package dev.offering;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CourseOfferingServiceTest {

    @Test
    void configValidatesInputsAndDefaultsToSkipAndRemove() {
        OfferingConfig defaultConfig = new OfferingConfig("  CS201-F26  ", 2, "  CS101  ");
        assertEquals("CS201-F26", defaultConfig.offeringId());
        assertEquals(2, defaultConfig.capacity());
        assertEquals("CS101", defaultConfig.requiredPrerequisiteId());
        assertEquals(WaitlistPromotionPolicy.SKIP_AND_REMOVE, defaultConfig.waitlistPromotionPolicy());

        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig(null, 1, "CS101"));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("", 1, "CS101"));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("   \t", 1, "CS101"));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", 0, "CS101"));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", -3, "CS101"));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", 1, null));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", 1, "   \t"));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", 1, "CS101", null));
    }

    @ParameterizedTest
    @EnumSource(WaitlistPromotionPolicy.class)
    void enrollWaitlistAndDuplicatePrecedence(WaitlistPromotionPolicy policy) {
        OfferingConfig config = new OfferingConfig("CS201", 2, "CS101", policy);
        Set<String> eligible = new HashSet<>(Set.of("e1", "e2", "w1", "w2"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        assertEquals(new EnrollResult(EnrollStatus.ENROLLED, "e1", null, null), service.enroll("e1"));
        assertEquals(new EnrollResult(EnrollStatus.ENROLLED, "e2", null, null), service.enroll("e2"));
        assertEquals(new EnrollResult(EnrollStatus.WAITLISTED, "w1", 1, null), service.enroll("w1"));
        assertEquals(new EnrollResult(EnrollStatus.WAITLISTED, "w2", 2, null), service.enroll("w2"));

        assertEquals(
                new EnrollResult(EnrollStatus.PREREQUISITE_MISSING, "u9", null, "CS101"),
                service.enroll("u9")
        );

        // Duplicate status wins even if prerequisite was revoked after joining.
        eligible.remove("e1");
        eligible.remove("w2");
        assertEquals(new EnrollResult(EnrollStatus.ALREADY_ENROLLED, "e1", null, null), service.enroll("e1"));
        assertEquals(new EnrollResult(EnrollStatus.ALREADY_WAITLISTED, "w1", 1, null), service.enroll("w1"));
        assertEquals(new EnrollResult(EnrollStatus.ALREADY_WAITLISTED, "w2", 2, null), service.enroll("w2"));
        assertEquals(List.of("w1", "w2"), service.snapshot().waitlist());

        assertInvariants(service.snapshot(), config);
    }

    @ParameterizedTest
    @EnumSource(WaitlistPromotionPolicy.class)
    void prerequisiteFailureRejectedWhenOpenAndWhenFull(WaitlistPromotionPolicy policy) {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", policy);
        Set<String> eligible = Set.of("e1", "w1");
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        // Open seat: must reject without enrolling.
        OfferingSnapshot emptyBefore = service.snapshot();
        assertEquals(
                new EnrollResult(EnrollStatus.PREREQUISITE_MISSING, "u1", null, "CS101"),
                service.enroll("u1")
        );
        assertEquals(emptyBefore, service.snapshot());

        // Full offering with waitlist: must reject without waitlisting.
        service.enroll("e1");
        service.enroll("w1");
        OfferingSnapshot fullBefore = service.snapshot();
        assertEquals(
                new EnrollResult(EnrollStatus.PREREQUISITE_MISSING, "u2", null, "CS101"),
                service.enroll("u2")
        );
        assertEquals(fullBefore, service.snapshot());
        assertInvariants(service.snapshot(), config);
    }

    @ParameterizedTest
    @EnumSource(WaitlistPromotionPolicy.class)
    void droppingEnrolledLearnersPromotesWaitlistStrictlyInFifoOrder(WaitlistPromotionPolicy policy) {
        OfferingConfig config = new OfferingConfig("CS201", 2, "CS101", policy);
        Set<String> eligible = Set.of("e1", "e2", "w1", "w2", "w3");
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("e2");
        service.enroll("w1");
        service.enroll("w2");
        service.enroll("w3");

        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of("w1"), List.of()), service.drop("e1"));
        assertEquals(List.of("w2", "w3"), service.getWaitlist());

        assertEquals(new DropResult(DropStatus.DROPPED, "e2", List.of("w2"), List.of()), service.drop("e2"));
        assertEquals(List.of("w3"), service.getWaitlist());

        assertEquals(new DropResult(DropStatus.DROPPED, "w1", List.of("w3"), List.of()), service.drop("w1"));
        assertEquals(List.of(), service.getWaitlist());
        assertEquals(Set.of("w2", "w3"), service.getEnrolled());

        assertEquals(new DropResult(DropStatus.DROPPED, "w2", List.of(), List.of()), service.drop("w2"));
        assertEquals(Set.of("w3"), service.getEnrolled());
        assertEquals(1, service.snapshot().availableSeats());
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void droppingUnknownOrAlreadyDroppedLearnerReturnsNotEnrolledWithoutMutatingState() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101");
        Set<String> eligible = Set.of("e1", "e2");
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        OfferingSnapshot beforeUnknown = service.snapshot();
        assertEquals(new DropResult(DropStatus.NOT_ENROLLED, "unknown", List.of(), List.of()), service.drop("unknown"));
        assertEquals(beforeUnknown, service.snapshot());

        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of(), List.of()), service.drop("e1"));
        OfferingSnapshot afterFirstDrop = service.snapshot();
        assertEquals(new DropResult(DropStatus.NOT_ENROLLED, "e1", List.of(), List.of()), service.drop("e1"));
        assertEquals(afterFirstDrop, service.snapshot());

        // Dropping again after another learner takes the seat leaves the new occupant intact.
        service.enroll("e2");
        OfferingSnapshot withE2 = service.snapshot();
        assertEquals(new DropResult(DropStatus.NOT_ENROLLED, "e1", List.of(), List.of()), service.drop("e1"));
        assertEquals(withE2, service.snapshot());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n", "\u2003"})
    void invalidLearnerIdsReturnInvalidInputWithoutMutatingState(String badId) {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101");
        Set<String> eligible = Set.of("e1");
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);
        service.enroll("e1");

        OfferingSnapshot before = service.snapshot();
        assertEquals(new EnrollResult(EnrollStatus.INVALID_INPUT, null, null, null), service.enroll(badId));
        assertEquals(new DropResult(DropStatus.INVALID_INPUT, null, List.of(), List.of()), service.drop(badId));
        assertEquals(before, service.snapshot());
    }

    @Test
    void learnerIdsAreStrippedAndCaseSensitive() {
        List<String> predicateCalls = new ArrayList<>();
        Set<String> eligible = Set.of("u1", "U1");
        OfferingConfig config = new OfferingConfig("CS201", 2, "  CS101  ");
        CourseOfferingService service = new CourseOfferingService(config, id -> {
            predicateCalls.add(id);
            return eligible.contains(id);
        });

        assertEquals(new EnrollResult(EnrollStatus.ENROLLED, "u1", null, null), service.enroll("  u1  "));
        assertEquals(new EnrollResult(EnrollStatus.ALREADY_ENROLLED, "u1", null, null), service.enroll("u1"));
        assertEquals(new EnrollResult(EnrollStatus.ENROLLED, "U1", null, null), service.enroll(" U1 "));
        assertEquals(List.of("u1", "U1"), predicateCalls);

        assertEquals(new DropResult(DropStatus.DROPPED, "u1", List.of(), List.of()), service.drop("\tu1\n"));
        assertEquals(new DropResult(DropStatus.NOT_ENROLLED, "u1", List.of(), List.of()), service.drop("u1"));
        assertEquals(Set.of("U1"), service.snapshot().enrolled());
    }

    @ParameterizedTest
    @EnumSource(WaitlistPromotionPolicy.class)
    void dropWaitlistedReturnsDistinctStatusWithoutPromoting(WaitlistPromotionPolicy policy) {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", policy);
        Set<String> eligible = new HashSet<>(Set.of("e1", "w1", "w2", "w3"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("w1");
        service.enroll("w2");
        service.enroll("w3");

        DropResult removed = service.drop("w2");
        assertEquals(new DropResult(DropStatus.REMOVED_FROM_WAITLIST, "w2", List.of(), List.of()), removed);
        assertEquals(Set.of("e1"), service.snapshot().enrolled());
        assertEquals(List.of("w1", "w3"), service.snapshot().waitlist());
        assertEquals(2, service.enroll("w3").waitlistPosition());
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void removeFromWaitlistDoesNotPromoteEvenWhenOpenSeatExistsUnderSkipAndRetain() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", WaitlistPromotionPolicy.SKIP_AND_RETAIN);
        Set<String> eligible = new HashSet<>(Set.of("e1", "a", "b"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("a");
        service.enroll("b");

        eligible.remove("a");
        eligible.remove("b");
        DropResult firstDrop = service.drop("e1");
        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of(), List.of("a", "b")), firstDrop);
        assertEquals(1, service.snapshot().availableSeats());

        // Even after a re-earns the prerequisite, withdrawing b must not trigger promotion.
        eligible.add("a");
        DropResult withdrawn = service.drop("b");
        assertEquals(new DropResult(DropStatus.REMOVED_FROM_WAITLIST, "b", List.of(), List.of()), withdrawn);
        assertEquals(Set.of(), service.snapshot().enrolled());
        assertEquals(List.of("a"), service.snapshot().waitlist());
        assertEquals(1, service.snapshot().availableSeats());
    }

    @Test
    void skipAndRemoveEvictsIneligiblePrefixAndSendsReapplicantToBack() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", WaitlistPromotionPolicy.SKIP_AND_REMOVE);
        Set<String> eligible = new HashSet<>(Set.of("e1", "a", "b", "c"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("a");
        service.enroll("b");
        service.enroll("c");

        eligible.remove("a");
        eligible.remove("b");

        DropResult drop = service.drop("e1");
        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of("c"), List.of("a", "b")), drop);
        assertEquals(Set.of("c"), service.snapshot().enrolled());
        assertEquals(List.of(), service.snapshot().waitlist());

        // Re-earning after eviction puts a at the back behind anyone already waiting.
        eligible.add("a");
        service.enroll("e1");
        assertEquals(new EnrollResult(EnrollStatus.WAITLISTED, "a", 2, null), service.enroll("a"));
        assertEquals(List.of("e1", "a"), service.snapshot().waitlist());
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void skipAndRemoveLeavesSeatOpenWhenAllWaitlistedAreIneligible() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", WaitlistPromotionPolicy.SKIP_AND_REMOVE);
        Set<String> eligible = new HashSet<>(Set.of("e1", "a", "b"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("a");
        service.enroll("b");

        eligible.remove("a");
        eligible.remove("b");
        DropResult drop = service.drop("e1");

        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of(), List.of("a", "b")), drop);
        assertEquals(Set.of(), service.snapshot().enrolled());
        assertEquals(List.of(), service.snapshot().waitlist());
        assertEquals(1, service.snapshot().availableSeats());
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void skipAndRetainKeepsSkippedLearnerAndPromotesOnceReEarned() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", WaitlistPromotionPolicy.SKIP_AND_RETAIN);
        Set<String> eligible = new HashSet<>(Set.of("e1", "a", "b", "c"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("a");
        service.enroll("b");
        service.enroll("c");

        // Revoke a externally; first drop skips and retains a, promoting b.
        eligible.remove("a");
        DropResult firstDrop = service.drop("e1");
        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of("b"), List.of("a")), firstDrop);
        assertEquals(Set.of("b"), service.snapshot().enrolled());
        assertEquals(List.of("a", "c"), service.snapshot().waitlist());

        // Restore a externally; next drop promotes a from its retained front slot.
        eligible.add("a");
        DropResult secondDrop = service.drop("b");
        assertEquals(new DropResult(DropStatus.DROPPED, "b", List.of("a"), List.of()), secondDrop);
        assertEquals(Set.of("a"), service.snapshot().enrolled());
        assertEquals(List.of("c"), service.snapshot().waitlist());
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void skipAndRetainAllowsEligibleNewcomerToTakeOpenSeat() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", WaitlistPromotionPolicy.SKIP_AND_RETAIN);
        Set<String> eligible = new HashSet<>(Set.of("e1", "a"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("a");
        eligible.remove("a");

        DropResult drop = service.drop("e1");
        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of(), List.of("a")), drop);

        eligible.add("c");
        assertEquals(new EnrollResult(EnrollStatus.ENROLLED, "c", null, null), service.enroll("c"));
        assertEquals(Set.of("c"), service.snapshot().enrolled());
        assertEquals(List.of("a"), service.snapshot().waitlist());
    }

    @Test
    void droppedEnrolledLearnerReEnrollingWhileFullJoinsBackOfWaitlist() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101");
        Set<String> eligible = Set.of("e1", "w1", "w2");
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("w1");
        service.enroll("w2");

        DropResult drop = service.drop("e1");
        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of("w1"), List.of()), drop);

        EnrollResult reEnroll = service.enroll("e1");
        assertEquals(new EnrollResult(EnrollStatus.WAITLISTED, "e1", 2, null), reEnroll);
        assertEquals(Set.of("w1"), service.snapshot().enrolled());
        assertEquals(List.of("w2", "e1"), service.snapshot().waitlist());
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void immediateDropAndReEnrollWhenWaitlistEmptySeatsLearnerDirectly() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101");
        CourseOfferingService service = new CourseOfferingService(config, id -> true);

        service.enroll("e1");
        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of(), List.of()), service.drop("e1"));
        assertEquals(new EnrollResult(EnrollStatus.ENROLLED, "e1", null, null), service.enroll("e1"));
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void snapshotsAndSkippedListsAreImmutableAndIsolated() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101");
        Set<String> eligible = new HashSet<>(Set.of("e1", "a", "b"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("a");
        service.enroll("b");
        OfferingSnapshot captured = service.snapshot();

        assertThrows(UnsupportedOperationException.class, () -> captured.enrolled().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> captured.waitlist().add("x"));

        eligible.remove("a");
        DropResult drop = service.drop("e1");
        assertThrows(UnsupportedOperationException.class, () -> drop.promotedLearnerIds().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> drop.skippedLearnerIds().add("x"));
        assertEquals(Set.of("e1"), captured.enrolled());
        assertEquals(List.of("a", "b"), captured.waitlist());
        assertTrue(service.drop("unknown").promotedLearnerIds().isEmpty());
    }

    @Test
    void getEnrolledAndGetWaitlistReturnIsolatedUnmodifiableCopies() {
        OfferingConfig config = new OfferingConfig("CS201", 2, "CS101");
        Set<String> eligible = Set.of("e1", "e2", "w1", "w2");
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("e2");
        service.enroll("w1");
        service.enroll("w2");

        Set<String> enrolledCopy = service.getEnrolled();
        List<String> waitlistCopy = service.getWaitlist();

        assertThrows(UnsupportedOperationException.class, () -> enrolledCopy.add("x"));
        assertThrows(UnsupportedOperationException.class, () -> waitlistCopy.add("x"));
        assertEquals(List.of("e1", "e2"), List.copyOf(enrolledCopy));
        assertEquals(List.of("w1", "w2"), waitlistCopy);

        service.drop("e1");
        assertEquals(List.of("e1", "e2"), List.copyOf(enrolledCopy));
        assertEquals(List.of("w1", "w2"), waitlistCopy);
        assertEquals(List.of("e2", "w1"), List.copyOf(service.getEnrolled()));
        assertEquals(List.of("w2"), service.getWaitlist());
    }

    @Test
    void dropFillsAllOpenSeatsUnderSkipAndRetainWhenMultipleLearnersRegainEligibility() {
        OfferingConfig config = new OfferingConfig("CS201", 2, "CS101", WaitlistPromotionPolicy.SKIP_AND_RETAIN);
        Set<String> eligible = new HashSet<>(Set.of("e1", "e2", "w1", "w2", "w3"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("e2");
        service.enroll("w1");
        service.enroll("w2");
        service.enroll("w3");

        eligible.removeAll(Set.of("w1", "w2", "w3"));
        assertEquals(
                new DropResult(DropStatus.DROPPED, "e1", List.of(), List.of("w1", "w2", "w3")),
                service.drop("e1")
        );
        assertEquals(1, service.snapshot().availableSeats());

        // Now two seats open when e2 drops; both w1 and w2 must be promoted in FIFO order.
        eligible.addAll(Set.of("w1", "w2", "w3"));
        assertEquals(
                new DropResult(DropStatus.DROPPED, "e2", List.of("w1", "w2"), List.of()),
                service.drop("e2")
        );
        assertEquals(List.of("w1", "w2"), List.copyOf(service.getEnrolled()));
        assertEquals(List.of("w3"), service.getWaitlist());
        assertEquals(0, service.snapshot().availableSeats());
        assertInvariants(service.snapshot(), config);
    }

    @ParameterizedTest
    @EnumSource(WaitlistPromotionPolicy.class)
    void predicateExceptionDuringDropLeavesStateUnchanged(WaitlistPromotionPolicy policy) {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", policy);
        Set<String> eligible = new HashSet<>(Set.of("e1", "w1", "w2"));
        AtomicBoolean failOnW2 = new AtomicBoolean(false);
        CourseOfferingService service = new CourseOfferingService(config, id -> {
            if (failOnW2.get() && id.equals("w2")) {
                throw new IllegalStateException("transcript lookup failed");
            }
            return eligible.contains(id);
        });

        service.enroll("e1");
        service.enroll("w1");
        service.enroll("w2");
        eligible.remove("w1");
        OfferingSnapshot before = service.snapshot();

        failOnW2.set(true);
        assertThrows(IllegalStateException.class, () -> service.drop("e1"));
        assertEquals(before, service.snapshot());
        assertInvariants(service.snapshot(), config);
    }

    @Test
    void reentrantCallsFromPredicateFailFastWithoutCorruptingState() {
        AtomicReference<CourseOfferingService> ref = new AtomicReference<>();
        AtomicBoolean throwReentrant = new AtomicBoolean(false);
        CourseOfferingService uncaughtService = new CourseOfferingService(
                new OfferingConfig("CS201", 1, "CS101"),
                id -> {
                    if (throwReentrant.get()) {
                        ref.get().enroll("c");
                    }
                    return true;
                }
        );
        ref.set(uncaughtService);
        uncaughtService.enroll("e1");
        uncaughtService.enroll("w1");
        OfferingSnapshot before = uncaughtService.snapshot();

        throwReentrant.set(true);
        assertThrows(IllegalStateException.class, () -> uncaughtService.drop("e1"));
        assertThrows(IllegalStateException.class, () -> uncaughtService.enroll("c"));
        assertEquals(before, uncaughtService.snapshot());

        // Guard resets in finally so normal operations work afterward.
        throwReentrant.set(false);
        assertEquals(
                new DropResult(DropStatus.DROPPED, "e1", List.of("w1"), List.of()),
                uncaughtService.drop("e1")
        );

        // Even if the predicate swallows IllegalStateException, state remains valid and bounded.
        AtomicBoolean caught = new AtomicBoolean(false);
        AtomicReference<CourseOfferingService> caughtRef = new AtomicReference<>();
        AtomicBoolean attemptReentry = new AtomicBoolean(false);
        CourseOfferingService caughtService = new CourseOfferingService(
                new OfferingConfig("CS201", 1, "CS101"),
                id -> {
                    if (attemptReentry.get() && id.equals("w1")) {
                        try {
                            caughtRef.get().enroll("c");
                        } catch (IllegalStateException ex) {
                            caught.set(true);
                        }
                    }
                    return true;
                }
        );
        caughtRef.set(caughtService);
        caughtService.enroll("e1");
        caughtService.enroll("w1");

        attemptReentry.set(true);
        assertEquals(
                new DropResult(DropStatus.DROPPED, "e1", List.of("w1"), List.of()),
                caughtService.drop("e1")
        );
        assertTrue(caught.get());
        assertInvariants(caughtService.snapshot(), new OfferingConfig("CS201", 1, "CS101"));
    }

    @Test
    void retainedEligibleLearnerClaimsOpenSeatAndBlocksQueueJumping() {
        OfferingConfig config = new OfferingConfig("CS201", 1, "CS101", WaitlistPromotionPolicy.SKIP_AND_RETAIN);
        Set<String> eligible = new HashSet<>(Set.of("e1", "a", "b"));
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        service.enroll("e1");
        service.enroll("a");
        service.enroll("b");
        eligible.removeAll(Set.of("a", "b"));
        assertEquals(new DropResult(DropStatus.DROPPED, "e1", List.of(), List.of("a", "b")), service.drop("e1"));

        // When both regain eligibility, b calling enroll promotes a first and keeps b at position 1.
        eligible.addAll(Set.of("a", "b"));
        assertEquals(new EnrollResult(EnrollStatus.ALREADY_WAITLISTED, "b", 1, null), service.enroll("b"));
        assertEquals(Set.of("a"), service.getEnrolled());
        assertEquals(List.of("b"), service.getWaitlist());

        // Reset to an open seat with retained b only; rejected newcomer does not mutate state,
        // and eligible newcomer promotes retained b instead of jumping ahead.
        eligible.remove("b");
        assertEquals(new DropResult(DropStatus.DROPPED, "a", List.of(), List.of("b")), service.drop("a"));
        eligible.add("b");
        OfferingSnapshot beforeRejectedNewcomer = service.snapshot();
        assertEquals(new EnrollResult(EnrollStatus.PREREQUISITE_MISSING, "x", null, "CS101"), service.enroll("x"));
        assertEquals(beforeRejectedNewcomer, service.snapshot());

        eligible.add("c");
        assertEquals(new EnrollResult(EnrollStatus.WAITLISTED, "c", 1, null), service.enroll("c"));
        assertEquals(Set.of("b"), service.getEnrolled());
        assertEquals(List.of("c"), service.getWaitlist());

        // Waitlisted eligible learner directly claims an open seat when calling enroll.
        eligible.remove("c");
        assertEquals(new DropResult(DropStatus.DROPPED, "b", List.of(), List.of("c")), service.drop("b"));
        eligible.add("c");
        assertEquals(new EnrollResult(EnrollStatus.ENROLLED, "c", null, null), service.enroll("c"));
        assertEquals(Set.of("c"), service.getEnrolled());
        assertEquals(List.of(), service.getWaitlist());
    }

    @Test
    void concurrentEnrollAndDropPreserveInvariants() throws Exception {
        OfferingConfig config = new OfferingConfig("CS201", 3, "CS101", WaitlistPromotionPolicy.SKIP_AND_REMOVE);
        Set<String> eligible = ConcurrentHashMap.newKeySet();
        for (int i = 0; i < 40; i++) {
            eligible.add("u" + i);
        }
        CourseOfferingService service = new CourseOfferingService(config, eligible::contains);

        int writerThreads = 8;
        int readerThreads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(writerThreads + readerThreads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean writersDone = new AtomicBoolean(false);
        List<Future<?>> writerFutures = new ArrayList<>();
        List<Future<?>> readerFutures = new ArrayList<>();
        try {
            for (int t = 0; t < writerThreads; t++) {
                int worker = t;
                writerFutures.add(pool.submit(() -> {
                    start.await();
                    for (int round = 0; round < 200; round++) {
                        String id = "u" + ((worker * 7 + round) % 40);
                        if (round % 3 == 0) {
                            service.drop(id);
                        } else {
                            service.enroll(id);
                        }
                        assertInvariants(service.snapshot(), config);
                    }
                    return null;
                }));
            }
            for (int r = 0; r < readerThreads; r++) {
                readerFutures.add(pool.submit(() -> {
                    start.await();
                    while (!writersDone.get()) {
                        assertConcurrentReadViews(service, config);
                    }
                    assertConcurrentReadViews(service, config);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : writerFutures) {
                future.get(10, TimeUnit.SECONDS);
            }
            writersDone.set(true);
            for (Future<?> future : readerFutures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            writersDone.set(true);
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        OfferingSnapshot finalSnapshot = service.snapshot();
        assertInvariants(finalSnapshot, config);
        assertEquals(List.copyOf(finalSnapshot.enrolled()), List.copyOf(service.getEnrolled()));
        assertEquals(finalSnapshot.waitlist(), service.getWaitlist());
    }

    private static void assertConcurrentReadViews(CourseOfferingService service, OfferingConfig config) {
        Set<String> enrolledCopy = service.getEnrolled();
        assertThrows(UnsupportedOperationException.class, () -> enrolledCopy.add("x"));
        // Full traversal catches ConcurrentModificationException, nulls, or size drift from a leaked live view.
        List<String> enrolledElements = List.copyOf(enrolledCopy);
        assertEquals(enrolledCopy.size(), enrolledElements.size());
        assertTrue(enrolledElements.size() <= config.capacity());
        assertEquals(enrolledElements.size(), Set.copyOf(enrolledElements).size());

        List<String> waitlistCopy = service.getWaitlist();
        assertThrows(UnsupportedOperationException.class, () -> waitlistCopy.add("x"));
        Set<String> waitlistElements = Set.copyOf(waitlistCopy);
        assertEquals(waitlistCopy.size(), waitlistElements.size());

        OfferingSnapshot snap = service.snapshot();
        assertThrows(UnsupportedOperationException.class, () -> snap.enrolled().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> snap.waitlist().add("x"));
        assertInvariants(snap, config);
    }

    private static void assertInvariants(OfferingSnapshot snapshot, OfferingConfig config) {
        assertEquals(config.capacity(), snapshot.capacity());
        assertTrue(snapshot.enrolled().size() <= config.capacity());
        assertEquals(config.capacity() - snapshot.enrolled().size(), snapshot.availableSeats());
        assertEquals(snapshot.waitlist().size(), Set.copyOf(snapshot.waitlist()).size());
        assertTrue(snapshot.enrolled().stream().noneMatch(snapshot.waitlist()::contains));
        if (config.waitlistPromotionPolicy() == WaitlistPromotionPolicy.SKIP_AND_REMOVE
                && !snapshot.waitlist().isEmpty()) {
            assertEquals(config.capacity(), snapshot.enrolled().size());
        }
    }
}
