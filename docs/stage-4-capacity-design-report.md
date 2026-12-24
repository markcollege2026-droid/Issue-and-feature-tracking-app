# Stage 4 capacity design report (read-only — no implementation)

> **NOTICE — Stage 4 supersession.** The controlling source of truth for Stage 4 scope,
> behavior, invariants, compatibility, capacity, and acceptance criteria is
> [`docs/stage-4-decisions-and-implementation-record.md`](stage-4-decisions-and-implementation-record.md).
> Where this document conflicts with that record (for example, schema-1/2 compatibility, a
> schema-2 fallback, or a legacy export), the conflicting Stage 4 content is superseded and
> must not be treated as permission to restore it. This notice does not change Stage 5 or
> later-stage requirements.

**Status:** design-only document prepared alongside the 2026-12-23 defect-correction round
(owner ledger, defect C / capacity item). Nothing in this file is implemented; the shipped
behaviour remains: safe refusal with an honest error, no pruning, no raised limits, no
compaction, no legacy escape hatch.

## Measured facts (unchanged evidence)

From the CI test-report artifact `17534351090` of the run that tested
`1e74bb6f6d8cd30a70b4ab4959fe5f6450f5cc37` (Actions run
[51027262732](https://github.com/markcollege2026-droid/Issue-and-feature-tracking-app/actions/runs/51027262732)):

| Measurement | Value |
|---|---|
| Frontier comparison over a 10,000-event graph | **4 ms** |
| A 1,000-record package | **1,046,608 bytes** |
| A synthetic 10,000-event export | **9,142,445 bytes** (within the 16 MiB limit) |
| Over-limit export | failed safely, no partial write |

Enforced limits: **10,000 events, 50,000 edges/reviewed heads, 16 MiB per package**,
plus 10,000 external references and 64 nesting levels. Refusal is exact and honest:
*"No export was created. Nothing was changed. This version ships no smaller export format."*

## Why refusal is the shipped policy

The event graph is the provenance of every merge decision (invariants I9–I15): ancestry is
proven by parent edges, conflicts are keyed by reviewed head events, and joins require equal
payload **and** equal deleted state. Any technique that discards events or edges to fit a
limit weakens exactly those guarantees, so the owner policy is fail-not-prune.

## Design options for a future decision (not implemented here)

| Option | Idea | Correctness impact | Operational impact |
|---|---|---|---|
| A. Raise the limits | Raise byte/event/edge caps | None per package; receiver cost grows linearly with graph size (frontier compare is 4 ms @ 10k, so ~linear → tens of ms @ 100k is plausible but unmeasured) | 16 MiB → larger files through the manual file-transfer UX; memory pressure on old devices unmeasured |
| B. History compaction / summary checkpoints | Replace deep ancestry with periodic summary events | **High risk:** discards proven parent edges; fast-forward/stale decisions would rest on summaries rather than proven descent (violates I9/I10 as written); identical-state joins and delayed-version tests depend on retained chains | Requires an owner re-definition of the invariants plus a migration story for existing workspaces |
| C. Chunked / resumable transport | Split one logical package across multiple files or sessions | None to semantics if chunks reassemble into the same canonical bytes; the 16 MiB single-file limit becomes a transport limit, not a data limit | New UX (multi-part export/import), ordering and atomicity rules; rejected for Stage 4 as out of scope (D4-5) |
| D. Read-side pruning at import | Import only the frontier-reachable subset of an over-limit file | Changes what "the same history" means across devices; two devices could hold different event sets for one record, complicating later joins | Sender still cannot produce the file — does not help the failing export case |

## Recommendation

No change in Stage 4/5. If ordinary workspaces approach the limits, the cheapest safe next
step is **A (measure then raise)** because it preserves every invariant; **B must never be
adopted silently** — it redefines provenance and needs an explicit owner decision with
updated invariants and acceptance tests. **C** is the right answer to genuine transport
pressure and belongs to the transport redesign discussion, not to the wire codec.
