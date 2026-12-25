# Design — `course-offering-slice`

## Service Boundary

Single in-memory course offering in package `dev.offering` (Java 17, Maven, JUnit 5).

- **Implements:** `OfferingConfig` validation, `enroll(String)`, `drop(String)`, FIFO waitlist ordering, prerequisite checks via `Predicate<String>`, and unmodifiable snapshots (`snapshot()`, `getEnrolled()`, `getWaitlist()`).
- **Excludes:** Persistence, Spring/HTTP/CLI, multi-offering coordination, notifications, audit logs, and distributed locking.

## API and Data Design

| Type | Kind | Verbatim Signature / Values |
| :--- | :--- | :--- |
| `WaitlistPromotionPolicy` | enum | `SKIP_AND_REMOVE`, `SKIP_AND_RETAIN` |
| `OfferingConfig` | record | `(String offeringId, int capacity, String requiredPrerequisiteId, WaitlistPromotionPolicy waitlistPromotionPolicy)`<br>Overload: `(String offeringId, int capacity, String requiredPrerequisiteId)` — defaults to `SKIP_AND_REMOVE`. |
| `EnrollStatus` | enum | `ENROLLED`, `WAITLISTED`, `ALREADY_ENROLLED`, `ALREADY_WAITLISTED`, `PREREQUISITE_MISSING`, `INVALID_INPUT` |
| `DropStatus` | enum | `DROPPED`, `REMOVED_FROM_WAITLIST`, `NOT_ENROLLED`, `INVALID_INPUT` |
| `EnrollResult` | record | `(EnrollStatus status, String learnerId, Integer waitlistPosition, String missingPrerequisiteId)` |
| `DropResult` | record | `(DropStatus status, String learnerId, List<String> promotedLearnerIds, List<String> skippedLearnerIds)` |
| `OfferingSnapshot` | record | `(Set<String> enrolled, List<String> waitlist, int capacity, int availableSeats)` |
| `CourseOfferingService` | class | Constructor: `(OfferingConfig config, Predicate<String> hasPrerequisite)`<br>Methods: `EnrollResult enroll(String rawLearnerId)`, `DropResult drop(String rawLearnerId)`, `OfferingSnapshot snapshot()`, `Set<String> getEnrolled()`, `List<String> getWaitlist()` |

- **`OfferingConfig` validation:** Rejects `offeringId == null || offeringId.isBlank()`, `capacity <= 0`, `requiredPrerequisiteId == null || requiredPrerequisiteId.isBlank()`, or `waitlistPromotionPolicy == null` with `IllegalArgumentException`; strips `offeringId` and `requiredPrerequisiteId` via `String#strip()`.
- **Collections:** `enrolled` and `waitlist` are `LinkedHashSet<String>` for $O(1)$ lookup/removal and deterministic FIFO/insertion order. `waitlistPositionOf(String)` scans linearly only when returning `ALREADY_WAITLISTED`.
- **Snapshots:** `snapshot()`, `getEnrolled()`, and `getWaitlist()` copy collections while holding `lock`; `DropResult` copies `promotedLearnerIds` and `skippedLearnerIds` via `List.copyOf`.

### `enroll(String rawLearnerId)` Precedence

1. `INVALID_INPUT` — `rawLearnerId == null || rawLearnerId.isBlank()` (`learnerId = null`).
2. `ALREADY_ENROLLED` — returns immediately even if eligibility lapsed.
3. `ALREADY_WAITLISTED` — if `enrolled.size() < config.capacity()` and `checkPrerequisite(learnerId)` is `true`, runs `stagePromotions(config.capacity() - enrolled.size(), learnerId)` and `applyPromotionPlan(plan)`. Returns `ENROLLED` if promoted; otherwise `ALREADY_WAITLISTED` with 1-based `waitlistPosition`.
4. `PREREQUISITE_MISSING` — returns `config.requiredPrerequisiteId()` with no mutation (open or full).
5. Capacity check — if open and `waitlist` is non-empty, promotes eligible waitlisted learners first; seats the caller as `ENROLLED` only if a seat remains, else appends as `WAITLISTED`.

### `drop(String rawLearnerId)` Behavior

- `INVALID_INPUT` — null/blank ID; no mutation.
- `DROPPED` — enrolled learner removed after staging promotions for `seatsToFill = config.capacity() - (enrolled.size() - 1)`.
- `REMOVED_FROM_WAITLIST` — waitlisted learner removed with no promotion triggered.
- `NOT_ENROLLED` — absent/already-dropped learner; no mutation.

## Invariants

1. **Capacity bound:** $0 \le \text{enrolled.size()} \le \text{config.capacity()}$.
2. **Mutual exclusion:** `enrolled` and `waitlist` are disjoint; no tombstones are kept.
3. **Canonical uniqueness:** IDs are stripped with `String#strip()` (case-sensitive); no nulls, blanks, duplicates, or surrounding whitespace are stored.
4. **FIFO preservation:** Skipping ineligible learners never reorders remaining entries; dropped/evicted learners who re-enroll join at the back.
5. **Work-conservation:**
   - `SKIP_AND_REMOVE`: non-empty `waitlist` implies `enrolled.size() == config.capacity()`.
   - `SKIP_AND_RETAIN`: every seat-freeing `drop(String)` and eligible `enroll(String)` fills open seats in FIFO order before seating a newcomer. An open seat coexists with a non-empty `waitlist` only while waiting learners are ineligible (or regained eligibility since the last triggering call).
6. **Pull-based promotion:** Only `drop(String)` of an enrolled learner or an eligible `enroll(String)` while seats are open triggers promotion.
7. **Encapsulation:** `snapshot()`, `getEnrolled()`, `getWaitlist()`, `DropResult.promotedLearnerIds()`, and `DropResult.skippedLearnerIds()` are unmodifiable defensive copies.

## Prerequisite & Promotion Policy

`hasPrerequisite` is checked at both `enroll(String)` and promotion. `stagePromotions(int seatsToFill, String knownEligibleId)` evaluates candidates into local lists before mutating `enrolled` or `waitlist`, so a predicate exception leaves state intact and multiple open seats fill in one `drop(String)`.

| Dimension | `SKIP_AND_REMOVE` (Default) | `SKIP_AND_RETAIN` |
| :--- | :--- | :--- |
| Ineligible candidate | Recorded in `skippedLearnerIds` and removed from `waitlist`. | Recorded in `skippedLearnerIds` and retained in FIFO position. |
| Eligibility regained later | Must re-call `enroll(String)` and join at the back. | Keeps FIFO spot for the next seat-freeing `drop(String)` or eligible `enroll(String)`. |
| Scan cost | Amortized $O(1)$ per evicted entry. | Repeated `drop(String)` calls re-scan past permanently ineligible head entries ($O(n)$) unless paired with a future expiry/revalidation job. |
| Work-conservation | Strict. | Weakened between triggering calls. |

## Concurrency

- **Monitor:** A single `private final Object lock = new Object()` guards all reads/writes to `enrolled` and `waitlist` plus `hasPrerequisite` calls.
- **Re-entry guard:** `boolean evaluatingPrerequisite` checked in `rejectIfReentering()` (reset in `finally`) throws `IllegalStateException` on same-thread re-entrant `enroll(String)` / `drop(String)` calls from `hasPrerequisite`.
- **Predicate contract:** Must be fast, non-blocking, free of same-thread re-entry, and must not block on another thread calling this service.

## Assumptions & Tradeoffs

- `String#isBlank()` / `String#strip()` are case-sensitive (`"u1"` $\neq$ `"U1"`); `\u00A0`, `\u200B`, and NFC/NFD normalization are omitted.
- `OfferingConfig` does not reject `offeringId.equals(requiredPrerequisiteId)`.
- `OfferingSnapshot` and `EnrollResult` do not validate cross-field consistency if constructed directly outside `CourseOfferingService`.
- External eligibility sources can still change immediately after `hasPrerequisite.test(String)` returns.