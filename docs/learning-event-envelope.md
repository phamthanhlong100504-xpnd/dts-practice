# Theory exam learning event

Schema version 2 candidate for the dedicated learning event topic. The existing
learning-progress topic keeps its current contract. The producer is disabled
until both sides have agreed on the new topic and payload.

## Identity and timing

The source is dts-practice. A completed or timed-out theory exam uses
resultKey=theory-exam:{examId}, sourceSessionId=examId and sourceType=THEORY_EXAM.
The stored event UUID is deterministic from the fixed source namespace and
resultKey. An item key appends :question:{practiceQuestionId} to resultKey.
An initial finalization is FINALIZE with UPSERT items at sourceRevision 1.
The completion timestamp comes from the exam. Delivery retries reuse the
same stored event ID and payload bytes read from the JSONB outbox row.

The envelope contains occurredAt, userId, domain THEORY, licenseClass,
bankVersion, resultKey, sourceType, sourceSessionId and eventType
RESULT_FINALIZED. Items contain Content Builder UUID, Practice ID, source
question number, source revision, finalizedAt, source content hash, content
version, outcome and independence. UNKNOWN independence does not assert an
independent learning attempt.

## Manifest and checksums

Items follow the original exam question order. The manifest contains
expectedCount, items and checksum. Each manifest entry contains
sourceOutcomeKey, sourceRevision and the SHA-256 of that item's JSON.
The manifest checksum covers the object with only expectedCount and items.
Canonical bytes use UTF-8, sorted object keys, ordered arrays, compact JSON,
and UTC ISO-8601 timestamps. Persisted JSONB may reorder object properties.

Source content hash schema PRACTICE_QUESTION_SNAPSHOT_V1 covers the immutable
question ID and revision, bank, text, options, correct answer, applicable and
critical licenses, and stored Media ID. This Practice snapshot hash has a
different field set from the AI Catalog candidate hash. A receiver must verify
the source contract before treating a snapshot as compatible with an AI mapping.

CORRECT and INCORRECT require a finalized correctness value. A question present
in the full finalized exam with no selected answer is UNANSWERED. If the item
set, snapshot identity, or eligibility cannot be verified, no v2 event is
published. The original result flow continues and the rejection reason is logged.

Correction, other theory activities and simulation have separate source facts.
This contract currently implements the theory exam FINALIZE path.
