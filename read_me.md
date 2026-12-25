# `course-offering-slice`

Single bounded course offering slice in plain Java 17 (in-memory, no Spring, no database) supporting `enroll(String)`, `drop(String)`, and FIFO waitlist promotion with `WaitlistPromotionPolicy.SKIP_AND_REMOVE` (default) or `WaitlistPromotionPolicy.SKIP_AND_RETAIN`.

> No starter repository or `Course-Registration-Rubric-Score.md` was provided, so this project uses the standalone in-memory Maven fallback.

## Prerequisites

- **JDK 17+** (`maven.compiler.release` is `17`)
- **Maven 3.x** (fetches `junit-jupiter` `5.10.2` and plugins on first run if not cached)

## Build & Test

```bash
mvn test
```

## Layout

```text
course-offering-slice/
├── pom.xml
└── src/
    ├── main/java/dev/offering/
    │   ├── CourseOfferingService.java
    │   ├── DropResult.java
    │   ├── DropStatus.java
    │   ├── EnrollResult.java
    │   ├── EnrollStatus.java
    │   ├── OfferingConfig.java
    │   ├── OfferingSnapshot.java
    │   └── WaitlistPromotionPolicy.java
    └── test/java/dev/offering/
        └── CourseOfferingServiceTest.java
```

## Limitations & Follow-Up Risks

- **In-memory volatility:** `enrolled` and `waitlist` live in `LinkedHashSet<String>`; process restarts lose all state.
- **Single-node lock:** `synchronized (lock)` coordinates threads in one JVM only. Multi-node deployments require database-level locking and an outbox pattern for downstream side effects.
- **Repeated head scans under `SKIP_AND_RETAIN`:** Permanently ineligible learners left at the head of `waitlist` are re-scanned on every seat-freeing `drop(String)` and eligible `enroll(String)` while seats are open ($O(n)$) unless paired with a future expiry/revalidation job.
- **No notifications or audit events:** `DropResult.promotedLearnerIds()` and `DropResult.skippedLearnerIds()` are returned only to the immediate caller.
- **Predicate contract & TOCTOU:** `hasPrerequisite` runs inside `synchronized (lock)`; it must be fast and non-blocking, and external eligibility sources may change immediately after evaluation.
- **Minimal ID normalization:** Uses `String#isBlank()` and `String#strip()` with case sensitivity; non-breaking/zero-width Unicode characters, NFC/NFD normalization, and case-folding are not implemented.
- **Scoped concurrency test:** `concurrentEnrollAndDropPreserveInvariants` exercises `SKIP_AND_REMOVE` with a static eligible set alongside concurrent `getEnrolled()`, `getWaitlist()`, and `snapshot()` readers; it does not concurrently toggle prerequisites under `SKIP_AND_RETAIN`.