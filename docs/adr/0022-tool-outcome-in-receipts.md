# 22. The tool's outcome in receipts: planned for 1.x, not part of 1.0

- Status: Accepted
- Date: 2027-01-02
- Settles: the tool outcome question left open by [ADR 0005](0005-decision-path-in-the-core.md)

## Context

A receipt is signed and stored before the tool runs (ADR 0005), so it records the *decision*, not what happened next.
If an allowed tool throws, its receipt still says `ALLOW`. If its result is withheld because it could not be redacted
(ADR 0015), only the log and the `countersign.audit.failures` metric say so. An auditor who asks "what did the agent
do?" cannot tell, from the receipts, a call that ran from one that failed.

This has to be settled before 1.0.0 (issue #40), because 1.0 fixes what a receipt promises. What is fixed already:

1. **No tool execution without a receipt** (ADR 0005). The receipt before the tool stays.
2. **Receipts are append-only.** The first receipt cannot be completed later.
3. **Released receipts keep verifying.** A field added after 0.1.0 is left out of the hashed JSON when it is empty
   (ADR 0015), so a new field can be added in a minor release.
4. **After 1.0.0, public API only grows** (ADR 0020), and SPIs keep one method that must be implemented.
5. **The tool has already run** when its outcome is known. Nothing that fails from then on can refuse the call.

## Options

### What to record

- **A. Nothing in receipts.** Metrics, traces and logs already show failures. But traces are often sampled, all
  three expire, and none is signed, so they are not evidence.
- **B. A second receipt, chained in the same stream after the tool runs (recommended).** It is signed, covered by
  checkpoints (ADR 0017) and stored by the same `AuditSink`, with no new port.
- **C. A new record type with its own sink.** Cleaner types, but every application needs a second sink and a second
  table, and the verifier has to check two chains against each other.

### When

- **In 1.0.0.** It adds a write to every tool call and a second row per call in every audit store, just before an API
  freeze, with nobody having used it.
- **In a 1.x minor release (recommended).** Constraint 3 makes it an addition, so waiting costs nothing in
  compatibility.

## Decision

**1.0.0 ships without outcomes.** A receipt in 1.0 says what was decided and who approved it. It does not say that the
tool finished, and the documentation must not suggest that it does.

**Option B is the planned shape for a 1.x minor release.** It is a direction, not a promise of a date. The release
that adds it confirms or amends the details below in its own ADR.

### The outcome receipt

- `Receipt` gains one nullable component, `outcome`: `COMPLETED`, `FAILED` or `RESULT_WITHHELD`. It is left out of the
  hashed JSON when `null`, and the previous constructor is kept, as `CLAUDE.md` requires for a public record that grows.
- A call that runs gets a second receipt with the same `invocationId`, the same decision fields and the `outcome`. Its
  `sequence` is simply the next one in the stream: other calls may come between the two, and `invocationId` links them.
- `FAILED` means that the tool threw. A tool that reports an error as an ordinary result counts as `COMPLETED`, because
  Countersign does not interpret results. `RESULT_WITHHELD` means that the tool ran and the model did not get its
  result.
- It holds no result, error message or exception type: they can carry the data that receipts leave out on purpose.
- Refused calls get no second receipt. They never ran, and the first receipt already says so.

### Opt-in

A property turns it on, and it is off by default. It doubles the writes for calls that run, and code that counts
receipts to count calls would count those calls twice.

### When recording the outcome fails

The failure is logged and counted in `countersign.audit.failures`, and the model still gets the tool's result, also with
`countersign.audit.strict=true`. Strict auditing exists to stop a call that cannot be recorded, and this one has already
run. Hiding its result would invite the model to try again and repeat the side effect.

So **a missing outcome means "unknown", never "failed"**: the instance may have crashed, the write may have failed, or
the tool may still be running.

### Storage and verification

- The JDBC table gains one nullable column, with its upgrade SQL in the CHANGELOG.
- Checkpoints do not change: they pin the head of the stream, whatever its last receipt is.
- `AuditSinkContract` checks that a sink stores and returns the field. A sink that drops it breaks verification
  (`HASH_MISMATCH`), which is one more reason to keep it opt-in.
- Auditors upgrade before the applications they audit: an older verifier does not know the field, so it reports
  `HASH_MISMATCH` for a receipt that has it. Receipts without it verify with any 1.x version.

### Not in this ADR

- How long the tool took. Tracing already measures it.
- A hash of the result. It would prove what the model received, but it needs a keyed hash, as arguments do (ADR 0004),
  and its own discussion.

## Consequences

- 1.0.0 is not delayed, and its receipt format is the one 0.3.0 writes.
- Until then, an auditor who needs to know whether a tool finished has to look at the tool's own system, or at the
  call's trace span, which carries the receipt's stream and sequence (`countersign.receipt`). The guide for auditors
  (issue #8) says so.
- The later release needs no major version: one nullable field, one nullable column and one property.
- An adapter that runs tools itself through `ToolCallGuard.check` will have to report the outcome, since the guard never
  sees the tool run. That needs a new method on the guard, which is an addition too.
