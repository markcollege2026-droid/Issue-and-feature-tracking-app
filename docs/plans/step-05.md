# Step 5 — Portable category identity reconciliation and rename convergence

**Status:** revised implementation plan incorporating the owner-supplied Stage 5 plan dated 2026-12-18 and the later Stage 4 implementation record.  
**Shared decisions and amendments:** [00-audit-and-decisions.md](00-audit-and-decisions.md), especially `PD-03`–`PD-10`, `PD-17`–`PD-18`, and the naming amendment.  
**Program context:** [01-main-plan.md](01-main-plan.md).  
**Owner inputs:** [99-open-questions.md](99-open-questions.md); none blocks this step’s defaults.

## 1. Goal and the outcome that defines “done”

Make a same-name collision between independently created categories a durable, explicit user decision that propagates to every device and survives later renames, delayed packages, competing decisions, restart, and a third device. Never merge by name alone.

Step 5 is done when:

1. The unchanged `DeviceSyncRegressionTest.reconciledCategoryIdentitySurvivesRenameOnOtherDevice` passes because a real proposal, reconcile event, decision, member evidence, and projection were persisted—not because validation was relaxed.
2. Same-name/different-source categories produce `identity:<proposalId>` review state and no automatic merge. Every unresolved identity package is review-only: history/review evidence may persist, but workspace rows and successful import history do not.
3. Each installation retains its physical category ID and existing feature relationships. Original event IDs, sources, payloads, parents, and digests are immutable.
4. An original user decision creates a fresh decision-owned shared logical ID. Valid decisions compose transitively; competing maximal decisions remain ambiguous and reviewable.
5. Post-baseline member edits use a conservative dual-baseline three-way merge. Safe name/sortOrder changes carry forward automatically; conflicting/type/unknown changes create fresh review.
6. “Keep separate” creates a uniquely suffixed imported category through a causal local edit, not a direct insert or a second parentless create.
7. Two and three devices converge with different physical IDs, including cross-source shown seals and later local edits. Duplicate/delayed delivery and database reopen preserve all invariants.
8. `fromEventGraph` derives one envelope per represented full `WireSource`, preserves distinct sources sharing a logical ID, and retains every graph head/event/edge/decision. Decode/re-encode and the real event-based import/export path are covered for same-source multi-head and multi-source/shared-logical cases.
9. The other two acceptance regressions remain unchanged and passing. Room stays v8, package schema stays 3, and no pre-existing test assertion is weakened or removed.

## 2. Reconciliation with the supplied Stage 5 plan

The supplied plan was reviewed in full. It is valuable owner-decision and test-matrix input, but it predates the shipped Stage 4 record. This revision makes the following explicit dispositions.

| Supplied item | Disposition in this plan |
|---|---|
| I17–I23 | Adopted verbatim in substance and made locked in §4. |
| D5-1: `resolveConflict(..., keepLocal)` is identity consent | Adopted. Dispatch is explicit through `identity:<proposalId>`; identity conflicts never fall through to ordinary resolution. |
| D5-2: keep separate adds a suffixed local category | Adopted, with a required one-parent local `edit` on the imported source lineage. A raw insert or new parentless create is rejected because it would make later ancestry ambiguous. |
| D5-3: automatically carry forward safe member edits | Adopted and strengthened with separate `memberBase` and `groupBase`. The supplied single-base comparison is insufficient when chosen group content differs from a member baseline. |
| D5-4: categories only | Adopted. Features use projected category references; bugs keep scoped issue-ID behavior. |
| D5-5: Room stays v8 | Adopted. A demonstrated schema need is stop-and-report, not an incidental migration. |
| New random logical ID owned by each original decision | Adopted. Carry-forward reuses the current group target; later user decisions can supersede it causally. |
| Union-find effective identity | Adopted with event-graph supersession. The unique maximal decision determines a group target; multiple incompatible maximal targets are ambiguous. Arrival order and lexical IDs are not ordering rules. |
| `SyncIdentityResolver.kt` and `SyncIdentityService.kt` | Adopted as the canonical pure and transactional module names. They replace the earlier draft names everywhere. |
| Conditional “applied with conflict” for a collision without dependants | **Adjusted.** Every unresolved identity collision is review-only. This preserves the existing `differentCategoryIdsWithSameNameAreNotSilentlyMerged` expectations (`blocked`, no import record) and gives one truthful retry/completion policy. |
| Schema-2 path keeps current collision behavior | **Removed as obsolete.** Stage 4’s later owner decision rejects schema 1/2 on every production path. Do not alter the production-unreachable `SyncMergePlanner` merely to simulate a supported schema-2 route. |
| Receiver with no member materializes nothing | **Clarified.** Decision-only history creates no row. If the package also has the active material envelope for that group, a new device materializes one projection; otherwise full-workspace sync to a new device would be incomplete. |
| Two carry-forwards always have identical payloads | **Adjusted.** Different local physical IDs can make raw payloads differ. Compare projection-normalized payloads; equal projected state may join, unequal state requires review. |
| Carry-forward “reason” stored | **Implemented without schema change.** Its kind is structurally derivable: target logical equals the current group head’s logical and all members were already authorized. Original decisions have a fresh target. UI uses that classification, not a new wire/Room field. |
| D5-0 branch and “Stage 4 does not exist yet” | Historical only. Use the owner-designated newest live `arena` branch and the delivered Stage 4 baseline; never reset to the supplied old SHAs/branches. |

Already-existing codec tables, wire types, deterministic initial logical IDs, graph merge, Stage 4 convergence, and capacity behavior are prerequisites, not work to repeat. Receipts remain Step 6, full UX/recovery Step 7, and release hardening Step 8.

## 3. Inputs and dependencies

### Gate: satisfied at the audited baseline, rechecked by the worker

The supplied G1–G3 gate is now historically satisfiable rather than a reason to stop:

- Stage 4’s checked-in record identifies its final implementation/CI evidence and states that the two Stage 4 acceptance regressions pass unchanged.
- Its only permitted remaining JVM failure is `reconciledCategoryIdentitySurvivesRenameOnOtherDevice`, the subject of this step.
- Deterministic initial logical IDs, event ingest, bounded frontier comparison, event conflicts, resolve events, seals, and schema-3 export exist.

Before editing, the worker must verify the current live designated `arena` HEAD, read any intervening commits/reports, rerun the focused baseline, and record the actual current failure. If Stage 4 behavior has regressed or another prerequisite is missing, stop Step 5 implementation and report that prerequisite failure; do not repair it by weakening Stage 4 rules.

### Required source reading

- `SyncEventModels.kt`: v8 identity rows, unique projection index, raw DAO operations.
- `SyncPackageV3.kt`: reconcile operation, distinct sources, reviewed heads exactly equal to parents, acyclicity, scope, and traversal budgets.
- `SyncEventGraph.kt`: `FrontierRelation`, `Budget`, envelope/head matching, unknown boundaries.
- `SyncEventMerge.kt`, `SyncMerge.kt`: material plan values, normalization, final dependency graph, existing conflict construction.
- `DeviceSync.kt`, `SyncPayload.kt`: export closure/material envelopes, preview/import, review records, conflict resolution, import proofs, frontier/seal movement.
- `SyncEventRecorder.kt`: source/seal/no-op/parent checks for subsequent local edits.
- `SyncUi.kt`, `LedgerViewModel.kt`: existing two-choice conflict API and button rendering.
- `DeviceSyncRegressionTest.kt`: unchanged acceptance scenarios and the existing blocked same-name test.

### Verification environment

Use the repository’s Android/GitHub Actions environment. At the audited baseline the push workflow names another `arena` branch; Step 5 uses full-40-character-SHA `workflow_dispatch` and reports that limitation. Step 8 owns the trigger correction.

## 4. Locked decisions and invariants

The worker must not change these without flagging the exact conflict and obtaining the required owner amendment.

### Supplied identity invariants, retained

| ID | Locked invariant |
|---|---|
| I17 | Names never establish equivalence. Only a validated explicit decision joins independently created categories. |
| I18 | A decision names every member source and reviewed head; its event parents are exactly those heads. |
| I19 | Each installation retains its physical category ID. Immutable event bytes never change; references are rewritten only in local materialized payloads. |
| I20 | Effective identity comes from valid decisions only. Competing/ambiguous decisions are surfaced, never resolved by arrival, time, revision, or ID. |
| I21 | A member edit after its reviewed baseline is concurrent with the decision. Carry it forward only through a provably safe three-way merge; otherwise create review. |
| I22 | Account, repository, and record type must match on every member, parent, decision, and projection. Cross-scope claims reject before writes. |
| I23 | A recorded decision is idempotent. Same decision ID with different canonical event/decision/member bytes rejects the package. |

### Additional locked behavior

1. **Review-only collision:** every unresolved identity collision sets `IdentityPlan.reviewOnly = true`. Persist only immutable ingest and idempotent review evidence; no workspace projection or successful import/receipt (`PD-05`).
2. **Identity key:** `conflictKey = identity:<proposalId>`, where `identityProposalId` hashes scope and the sorted source/head pair. Closed/stale identity conflicts never use ordinary resolution.
3. **Original decision:** fresh opaque target logical ID; `decisionId == decisionEventId == event.eventId`; operation `reconcile`; source is the retained local member; payload is chosen content projected to the retained local physical ID.
4. **Carry-forward:** reuse the current group target. One parent is the current authorized group head; another is the incoming member head. No new source is admitted automatically.
5. **Three-way fields:** only `name` and `sortOrder` merge independently; `nameKey` is derived. Type/identity/createdAt/other semantic differences are review. Final name uniqueness/dependencies are revalidated.
6. **Keep separate:** explicit only; suffix is unique within account/repository/type; imported source/logical remains independent; one local `edit` child records the suffix.
7. **Projection:** local-only. No event normalization before ingest. Raw source/membership claims alone never authorize a merge.
8. **Multi-source seals:** cross-source shown parents and no-op comparisons require accepted decision/member proof (`PD-18`). Unreconciled source checks remain strict.
9. **Material export:** when shown source differs from local physical ID, export the shown event’s portable source/payload and prove it projects to local state. Do not manufacture projection events or rewrite digests.
10. **Atomicity:** review, decision, keep-separate, continuation, projection, heads/seals, workspace, and conflict outcome each commit completely or roll back completely.
11. **Envelope conversion:** per represented full `WireSource`, not per logical ID or per head. Distinct sources stay distinct in the legacy view; all heads remain in the graph; grouped planning still creates at most one local projection and cannot bypass natural-key validation (`PD-08`).
12. **Compatibility/capacity:** schema 3 only, no legacy path/fallback, no partial apply, pruning, multipart, limit change, authentication claim, or Firebase code.
13. **Tests:** all three acceptance tests remain unchanged. No pre-existing test is renamed, filtered, skipped, or weakened to reach GO.

## 5. Target model and algorithms

### 5.1 Pure `SyncIdentityResolver`

Create `SyncIdentityResolver.kt` with no Android, Room, file, network, credential, or backend imports.

Required public-to-the-app internal models:

- `LocalIdentityView`: raw source claims, decision/member records, projections, open/separate proposals, event/state lookup, and bounded `GraphView`.
- `IdentityPlan`: `proposals`, `decisions`, `continuations`, `reviewOnly`, empty by default; embedded as `MergePlan.identity`.
- `PlannedIdentityProposal`: deterministic ID, `identity:<proposalId>` conflict key, both original sources/heads/payloads, scope, details.
- `PlannedIdentityDecision`: validated incoming decision, target, member evidence, optional local projection/material effect.
- `PlannedIdentityContinuation`: prior authorized evidence, current group head, incoming member head, dual baselines, merged projected payload, and target.
- `IdentityProposalStatus`: `OPEN`, `ACCEPTED`, `SEPARATE`, `SUPERSEDED`, stored as stable lowercase strings.
- `CategoryThreeWayMerge`: memberBase/groupBase/theirs/ours plus merged result or precise conflict fields.
- `identityProposalId`: lowercase SHA-256 over unambiguous canonical scope plus the sorted `(sourceId, reviewedHeadId)` pair.

Resolver responsibilities:

1. Validate decisions before using them. Build union-find over member `WireSource`s separately within each `(userId, repoId, category)` scope.
2. An original decision has a fresh target different from its reviewed parent logical IDs. A carry-forward has the current group target and a parent group head with that target. This structural distinction is independent of arrival order.
3. Decision D2 supersedes D1 only through proven event ancestry (normally D1/current group head is a parent of D2). Listing the same source alone is not supersession.
4. For each union group, find maximal original decisions under proven supersession. Exactly one compatible maximal target yields an effective group target. Multiple incompatible maximal targets, unknown required ancestry, or contradictory member evidence yields `AMBIGUOUS`/`UNKNOWN`, never a winner.
5. Concurrent carry-forwards with the same target do not create a new identity. Their projected states must be joined by the rule in §5.6 or reviewed.
6. Raw claims, category names, decision list order, createdAt, device ID, revision, and target lexical order never influence the result.
7. Resolve `source → effective group → installation projection` for category references. Unknown/ambiguous mappings remain dependency/review outcomes, not guesses.

### 5.2 Detection, proposal, and review-only import

For a live incoming category and live local category with the same `(userId, repoId, nameKey)`:

1. If their effective group is already the same and unambiguous, use ordinary group-level Stage 4 comparison.
2. Otherwise, if sources differ and no valid decision joins them, create `PlannedIdentityProposal` and `PlannedConflict(conflictKey = identity:<proposalId>)`. Preserve both original physical payload IDs and both reviewed heads. `PlannedConflict.recordId` is the retained local physical ID for existing UI lookup.
3. Do not add, rename, repoint, or delete either category. Set `IdentityPlan.reviewOnly = true` regardless of whether the package has dependants.
4. In the dedicated review transaction, ingest immutable events/edges idempotently and persist only new open conflict/proposal evidence plus existing status diagnostics. No other workspace record is partially applied, no frontier/seal moves, and no successful import/receipt is written.
5. Return `ImportSummary(blocked = true, identityProposals = …)` with zero misleading dependency count for the identity collision itself. A genuine independent dependency problem remains a dependency problem.
6. Re-import with the same source/head pair finds the proposal by ID and does not duplicate it or its conflict. New heads create new review. A `SEPARATE` proposal suppresses only that exact pair; later causal states may review again.
7. If either side was renamed before planning so the nameKey no longer collides, no identity proposal is required; ordinary independent-record rules apply.

### 5.3 Original decision creation

`DeviceSyncService.resolveConflict(conflictId, keepLocal)` dispatches solely on the validated `identity:` association. Open proposals delegate to `SyncIdentityService.resolveProposalLocked`; accepted/separate/superseded/stale proposals reject the closed action or return the recorded outcome without ordinary fallback.

Inside one transaction:

1. Reload conflict/proposal and require `OPEN`, exact scope/source/head pair, current local state/frontier matching the local review, and no known newer remote child that supersedes the remote review. Each source’s active frontier relevant to this pairwise proposal must be exactly its one reviewed head; an additional co-head means the pair was not fully reviewed and resolution remains disabled pending fresh/ordinary conflict review. A local edit/delete/restore or newly arrived remote head invalidates the choice without writes.
2. Strictly load both reviewed events and validate canonical bytes, distinct sources, category scope, live reviewed states, and absence of contradictory effective identity.
3. Retain the receiving installation’s local source and physical category ID. `keepLocal = true` chooses local mutable content; `false` chooses imported mutable content. Physical ID remains local in either case.
4. Generate a fresh opaque target logical ID and insert `SyncLogicalIdentityRow`. Generate a separate fresh event ID; use it as decisionId/decisionEventId.
5. Create `WireEvent(operation = reconcile, ancestryUnknown = false)` with the retained local source, fresh target, parents exactly the two reviewed heads in deterministic proposal orientation, chosen payload projected to the retained local ID, payload digest, current origin device, and informational timestamp.
6. Validate the complete multi-parent event plus `WireReconciliation` through `SyncPackageV3Codec`; persist through a generalized validated ingest helper. Do not call the existing single-parent recorder helper unmodified.
7. Insert `SyncIdentityDecisionRow` and one `SyncIdentityMemberRow` per member with target, original source, reviewed head, and original reviewed payload snapshot. Same decision ID/same bytes is idempotent; different bytes rejects.
8. Add target source-identity claims while retaining old claims. Repoint only the local projection through `SyncIdentityService`; preserve the unique localRecordId index and existing feature rows/references.
9. Replace only the reviewed active heads covered by this decision with the new target head. Keep old events/edges/decisions/members. If an unreviewed local concurrent head exists, refuse instead of claiming a complete join.
10. Update the local category only if chosen projected content differs, move its seal/frontier, mark proposal `ACCEPTED` and conflict resolved with both snapshots retained, verify persisted state, and commit.

### 5.4 `keepCategoriesSeparate`

`DeviceSyncService.keepCategoriesSeparate(conflictId)` delegates to `SyncIdentityService.keepCategoriesSeparateLocked`:

1. Apply the same open/stale/scope/ownership checks as a decision. The proposal concerns two live independent sources.
2. Leave the existing local category and its lineage/projection untouched.
3. Choose the imported source ID as the imported category’s local physical ID after global ownership checks. Its initial logical ID remains independent; create its own logical/source-identity/projection rows when absent, without adding any claim to the other category’s group. No union/reconcile/member decision is created.
4. Start with `<imported name> (imported)`. If occupied in the same account/repository/type, use `(imported 2)`, `(imported 3)`, etc., with a bounded deterministic scan and a clear failure if no safe name can be generated. Recompute nameKey using existing category rules.
5. Create a one-parent local `edit` event on the imported source’s own logical lineage, with the imported shown head as parent and the suffixed payload. It records the user-requested local rename; it is not a create, resolve, or reconcile.
6. Materialize the imported category under that source/projection, move its imported-source frontier/seal to the edit, and mark proposal `SEPARATE` plus the conflict resolved as separate. Write no import receipt.
7. Return the assigned name/event ID for UI and report evidence. Because the original package was review-only, the UI instructs the user to retry it to apply any remaining records/features. On retry, the old imported head is stale relative to the suffix edit; features resolve to the independent imported projection.

A later remote rename concurrent with the suffix edit follows ordinary Stage 4 same-source conflict rules. It must not silently erase the user’s keep-separate choice.

### 5.5 Propagation and materialization

For every incoming decision:

1. Codec-validate, then resolver-validate scope, member sources, reviewed baselines, target, acyclicity, supersession, and same-ID/different-bytes rules before workspace writes.
2. If the receiver holds a member whose current head is exactly the reviewed member head (or a proven ancestor covered by the decision), repoint its projection to the effective target and add claims while preserving its physical ID. Move only causally covered heads/seals. If that member advanced after the reviewed baseline, do not overwrite/repoint blindly: evaluate the dual-baseline carry-forward in §5.6 and preserve review when the merge is unsafe or unknown.
3. If the receiver holds no member and the package has no active material envelope for that group, store identity/history only.
4. If at least one active material envelope is present, resolve the group state first, then materialize exactly one local projection using the resolved shown source ID after ownership checks, or use the existing projection. Multiple source envelopes never create one row per source, and file order does not choose the material state.
5. If the receiver holds an unrelated same-name source C, do not add it automatically. Create a new proposal between C and the group’s current head/representative source.
6. A later user decision may add C. It reviews the current group head and C’s head, creates another fresh target, and causally supersedes the earlier target; union-find then joins all members and projections repoint transactionally.

A valid original decision in a trusted package propagates as the original user’s explicit choice; this is semantic authorization, not sender authentication. The readable/unauthenticated package warning remains mandatory.

### 5.6 Dual-baseline three-way carry-forward

For an incoming member event that advances from its last reviewed member head, first require one unambiguous current authorized group head and one unambiguous effective target. Multiple current group heads or an ambiguous target require ordinary conflict/identity review before any three-way attempt.

- `memberBase`: canonical reviewed payload stored for that source in the latest applicable member evidence.
- `theirs`: incoming member event payload.
- `groupBase`: current authorized group head payload.
- `ours`: current local group payload projected for comparison.

For each merge-eligible field (`name`, `sortOrder`):

1. If theirs equals memberBase, the member did not change it; keep ours.
2. Otherwise, if ours equals groupBase, there is no competing group change; take theirs.
3. Otherwise, if the projected theirs and ours values are equal, take that equal value.
4. Otherwise report that field as conflicting and create fresh review; change nothing.

Type must match across base/theirs/ours. ID/userId/repoId are scope/projection data, not merge fields. createdAt is retained according to the current group/decision provenance and is not edited by carry-forward. Any additional semantic category difference is review. Recompute nameKey from merged type/name and validate against the final graph; a collision with a third category creates a new proposal.

If safe:

1. Apply the merged fields only to the local materialized row.
2. Create a carry-forward `reconcile` under the current group target with parents `[currentGroupHead, memberHead]`, retained local source, merged projected payload, and new event/decision/member evidence. The member evidence advances the reviewed baselines for the next merge.
3. Its carry-forward kind is derived from target/current-group-parent equivalence, not inferred from a name or stored as a fake user decision. UI does not present it as a new consent request.

If two devices create concurrent carry-forwards:

- require the same authorized group/target and compatible parent evidence;
- compare payloads after replacing only the local physical projection ID with the group identity (all other semantic fields remain significant);
- if projected payloads and deleted states match, join with an ordinary same-logical `resolve` or validated equivalent join, preserving both parent events;
- if they differ or ancestry is unknown, create review. Never assume raw byte equality merely because the displayed category matches.

The acceptance example is safe: memberBase/groupBase/ours name is `Timers`, theirs is `Schedules`, and no competing group field changed. B keeps physical ID b1, applies `Schedules`, and writes carry-forward.

### 5.7 Event-graph envelopes, logical frontiers, local references, seals, and export

These requirements prevent a decision from working only until the next decode/edit/export. They directly address the current `fromEventGraph` implementation’s `seenLogical` deduplication.

**Legacy-view conversion contract (`SyncPayload.kt`):**

- Resolve every declared `WireHead` to its event, then group heads by the event’s **full `WireSource`** `(userId, repoId, recordType, sourceId)`. Do not group or deduplicate by `logicalId`, and do not key only by `sourceId`.
- Preserve the exporter’s declared per-source ordering: the first head declared for a full source is its designated shown head. `fromEventGraph` produces exactly one legacy envelope for that source from that head, placing it in `records` or `tombstones` by the event’s deleted state. Other heads for that same source produce no additional envelope.
- Distinct full sources each produce their own envelope when they have declared frontier heads, even if all heads share one `logicalId`. A source represented only by historical events and no active declared head does not manufacture an envelope.
- Do not drop or rewrite any graph data during conversion. `eventGraph` must retain the complete original head list, events, parent edges, external boundaries, and reconciliations; the envelope list is only a derived planning view.
- `envelopeMatchingFrontier` and `eventPathUsable` use the same per-source contract: envelope source sets and declared-head source sets agree, and each envelope matches its own source’s designated shown head. Matching an arbitrary later head or using a set/hash iteration winner is not sufficient.
- Decode → legacy-view conversion → encode must be byte-stable for a valid canonical schema-3 package and must leave `eventPathUsable` true. Preview/import must use every graph head for causal comparison rather than treating the single envelope per source as the complete frontier.

**Planning and natural-key safety:**

- Causal/material planning still groups authorized sources by effective logical identity. Multiple per-source envelopes for one group are alternative source views, not independent additions. They produce at most one local projection after conflicts/continuations are resolved; file order never chooses the material winner.
- `SyncPackageCodec.validate` currently rejects duplicate live category nameKeys across envelopes. Step 5 must distinguish independent duplicate-name records from per-source envelopes belonging to one structurally validated reconciled group. Only the latter may proceed to `SyncIdentityResolver`/final-graph validation. Merely sharing a logical ID without valid reconciliation evidence must not waive duplicate-category rejection, and no unauthorized group may bypass scope, ownership, natural-key, or dependency checks.
- Map incoming effective logical identity to local projection before record lookup. Normalize `PlannedRecord.payloadJson` only for local writes, including category `id` and feature `categoryId`. Never alter stored/wire event payloads.
- `eventImportProofs`, `moveFrontiersLocked`, and `verifyEventImportApplied` use canonical local projection IDs and projection-aware payload comparisons.

**Recording and export:**

- A seal may name another authorized source’s event. `SyncEventRecorder` relaxes source equality only with accepted decision/member proof. No-op detection uses projected canonical equality; the next real local child uses retained local source, group target, and the shown cross-source parent.
- Export traverses cross-source/logical history only through valid reconcile evidence. Include all required `WireReconciliation` entries and explicit boundaries; never export local projections as portable identity. Declare each represented source’s shown head first, followed by its other active heads, so decode reconstructs the same per-source view.
- When shown source differs from local physical ID, build that source’s material envelope from the shown event’s portable source and immutable payload, then prove it projects exactly to the relevant local state (`PD-18`). Do not create projection-only events or rewrite event bytes.
- Missing event/member evidence, drifted seal/frontier, ambiguous effective identity, projected-state disagreement, envelope/head-source mismatch, or over-limit history fails export without output or workspace mutation.

### 5.8 Competing decisions, deletion, and restore

- Opposite/incompatible original decisions with no proven supersession leave the group ambiguous: no automatic projection repoint, both decisions/members visible, review required.
- A later decision supersedes only through event ancestry and a reviewed current group head; it does not win because it is newer by clock.
- Delete/restore of any member operates on group state through group-level frontier comparison. Delete/edit becomes the existing Stage 4 conflict; no special name/tombstone alias is allowed.
- `TrackerStore.merge` continues to produce category deletion plus feature edits locally. Stage 5 tests its interaction with group deletion/edit on peers without changing local product policy.

## 6. Ordered worker tasks and commit groups

Each phase is reviewable. Run focused tests per phase and the complete gate at the end; collect failures together rather than hiding early failures.

1. **P0 — Baseline, no functional commit.** Record branch/HEAD, Stage 4 evidence, current Actions, exact reconcile failure, and current same-name blocked-test behavior. Do not edit acceptance tests.
2. **P1 — Pure resolver.** Create `SyncIdentityResolver.kt`, union-find, causal supersession, ambiguity, reference mapping, proposal IDs, and dual-baseline three-way merge. Add resolver tests; nothing production-wired.
3. **P2 — Transactional identity service.** Create `SyncIdentityService.kt` and narrow DAO queries for proposals/decisions/members/projections. Implement scope/idempotency validation, repoint, validated multi-parent persistence, and rollback tests. No entity/version change.
4. **P3 — Detection and review-only imports.** Add `MergePlan.identity`, summary counts, `identity:<proposalId>` conflicts, idempotent review persistence, exact preview inclusion, and retry behavior. The reconcile acceptance test may still fail at this phase; record the reason without changing it.
5. **P4 — Decision and keep-separate actions.** Implement original decisions, `resolveConflict` identity dispatch, `keepCategoriesSeparate`, suffixed local edit events, and minimal identity-specific UI labels/actions.
6. **P5 — Propagation, three-way carry-forward, and references.** Implement R6–R9, group materialization, dual-baseline merges, feature reference projection, and carry-forward. The unchanged reconcile acceptance must pass here with supplementary persisted decision proof.
7. **P6 — Per-source conversion, multi-source export/seals, competing decisions, and third devices.** Replace `seenLogical` conversion with the full-source contract, complete `envelopeMatchingFrontier`, shown-source envelopes, cross-source recorder checks, union/supersession/ambiguity, transitive joins, and restart/delivery-order coverage.
8. **P7 — Hardening and report.** Run permutations/fault injection/reopen/full suites/CI; update `docs/device-sync.md`, `docs/sync-event-persistence.md`, and `docs/sync-package-v3.md`; write the report. Do not rewrite README or pull Step 6–8 work forward.

## 7. Files, modules, and interfaces

### New production files

- `app/src/main/java/dev/repositorytracker/SyncIdentityResolver.kt`
  - `SyncIdentityResolver`, `LocalIdentityView`, `IdentityPlan`, planned proposal/decision/continuation values, `CategoryThreeWayMerge`, `identityProposalId`, `IdentityProposalStatus`.
  - Pure union-find, causal supersession, ambiguity, projection mapping, and category three-way logic.
- `app/src/main/java/dev/repositorytracker/SyncIdentityService.kt`
  - `SyncIdentityService` with `persistReviewLocked`, `resolveProposalLocked`, `keepCategoriesSeparateLocked`, `applyDecisionLocked`, `applyContinuationLocked`.
  - Room writes only inside caller-owned transactions; no UI, network, auth, or merge winner selection.

### Existing production files

- `SyncEventModels.kt`: narrow scoped DAO reads/repoint/status updates only; no entity/migration changes.
- `SyncEventGraph.kt`: `envelopeMatchingFrontier`, logical-frontier and bounded reconciliation support.
- `SyncEventMerge.kt`: invoke `SyncIdentityResolver`; group planning, review-only outcomes, local projection normalization.
- `SyncMerge.kt`: `MergePlan.identity` and shared plan values only; preserve final dependency validation and the direct legacy planner’s tests.
- `SyncPayload.kt`: replace `seenLogical` conversion with per-full-`WireSource` envelope reconstruction, designated shown heads, and lossless graph retention for reconciled graphs.
- `SyncPackageV3.kt`: correct stale “not wired” comment; change validation only when a new fixture proves a precise need, never by weakening scope/graph rules.
- `DeviceSync.kt`: review-only branch, decision/keep-separate/continuation application, export closure, identity dispatch, import proofs, logical frontier/seal movement.
- `SyncEventRecorder.kt`: accepted-decision-gated cross-source shown parent and projected no-op comparisons; ordinary behavior unchanged.
- `LedgerViewModel.kt`, `SyncUi.kt`: identity-specific button text, `keepCategoriesSeparate`, proposal/decision counts and retry explanation.

### New tests

- `app/src/test/java/dev/repositorytracker/SyncIdentityResolverTest.kt`
- `app/src/test/java/dev/repositorytracker/SyncIdentityServiceTest.kt`
- `app/src/test/java/dev/repositorytracker/DeviceSyncIdentityTest.kt`

### Existing tests/docs

Extend `DeviceSyncTest.kt`, `SyncEventGraphTest.kt`, `SyncEventExportTest.kt`, `SyncPackageV3Test.kt`, `SyncEventRecorderTest.kt`, `WorkspacePersistenceTest.kt`, and `MainSourceScanTest.kt` without weakening assertions. The three acceptance methods remain unchanged. Update `docs/device-sync.md`, `docs/sync-event-persistence.md`, `docs/sync-package-v3.md`, and create `docs/plans/reports/step-05-report.md`.

## 8. Data and schema changes

**Room:** none. Version remains 8 and checked-in schema JSON remains unchanged. A perceived need for a table/column/migration is stop-and-report.

**Wire:** schema remains 3. Reuse `WireEvent`/`WireReconciliation`; no projection IDs, proposal status, UI reason, credentials, or backend fields are added.

**Rows:**

- Proposal: `OPEN`, then `ACCEPTED`, `SEPARATE`, or `SUPERSEDED` as defined. Stable lowercase storage strings.
- Original decision: fresh target logical row plus immutable event/decision/member evidence. Carry-forward reuses target and advances reviewed baselines.
- Source claims: additive evidence only; never effective authorization by themselves.
- Projection: mutable local mapping changed only by the identity service under the unique localRecordId index.
- Heads/seals: transactionally maintained pointers; old events/edges/decisions/members remain.
- Keep separate: imported source’s own logical/projection plus ordinary local edit; no cross-source decision/member rows.

## 9. State transitions

| ID | Transition | Required persisted result |
|---|---|---|
| R1 | Collision detected | One deterministic proposal/conflict; review-only; no workspace or successful import change. |
| R2 | Collision with dependants | Same review-only policy; dependants remain unchanged and retryable after user action. |
| R3 | Same category, keep local | Fresh-target reconcile, decision/members/claims/projection/frontier/seal; local content and physical ID. |
| R4 | Same category, adopt imported | As R3 with imported mutable content projected to local physical ID. |
| R5 | Keep separate | Unique suffix, imported source’s own one-parent edit/projection, proposal `SEPARATE`; retry remaining package. |
| R6 | Decision arrives, member held | Validate, claims/projection/frontier update; local physical ID unchanged. |
| R7 | Decision arrives, no member | History only if no active material envelope; otherwise exactly one new projection/material row. |
| R8 | Safe member edit | Dual-baseline merged fields plus carry-forward under current target. |
| R9 | Unsafe/unknown member edit | Fresh review, no workspace/projection change. |
| R10 | Competing decisions | Ambiguous group, both decisions visible, no automatic repoint/winner. |
| R11 | Invalid decision | Whole package rejects before writes for scope/member/graph/ID/digest violations. |
| R12 | New same-name source versus group | New proposal between source and current group; no automatic third member. |
| R13 | Decision replay | Same bytes no-op; same decision ID/different bytes rejects. |
| R14 | Group delete/restore | Existing Stage 4 group-frontier delete/edit/restore semantics; no name-based suppression. |

## 10. Edge cases and failure modes

| Case | Required behavior |
|---|---|
| Same name, different type/repository/account | Not an identity collision; ordinary scoped validation. |
| Collision replay/different package ID | Same source/head proposal is idempotent; no duplicate conflict or import receipt. |
| Rename removes collision before review | No decision required; independent records follow normal graph rules. |
| Local or remote head advances after proposal | Stale choice refused; fresh review required. |
| Chosen content differs between devices | Decision payload is local projection only; original reviewed payloads remain unchanged. |
| Name-only/sortOrder-only/both safe changes | Carry forward using dual baselines and final nameKey validation. |
| Conflicting name/sortOrder or type difference | Review; no winner. |
| Merged name collides with third category | New proposal; do not overwrite/third-party merge. |
| Two carry-forwards with different local IDs | Projection-normalized equality decides join eligibility, not raw event bytes. |
| Opposite decisions on two devices | Ambiguous group; both remain reviewable. |
| Later decision adding third source | Must review current group head + new source and causally supersede prior target. |
| Decision-only package on empty device | Store identity/history, no empty category row. |
| Active group material on empty device | Materialize one projection, not one per source. |
| Third independent same-name source | New explicit proposal; no automatic union. |
| Keep-separate suffix already occupied | Deterministically increment suffix and recompute nameKey; never overwrite. |
| Later edit after keep separate | Ordinary same-source graph conflict/fast-forward; preserve explicit suffix choice. |
| Cross-source shown seal after incoming decision | Accepted evidence permits projected no-op/next child; otherwise integrity failure remains. |
| Missing parents/external boundary | Unknown, never fast-forward or proof of independence. |
| Same event/decision ID, different bytes | Reject whole package before writes. |
| Cross-scope parent/member/projection or physical-ID ownership collision | Reject before and at apply; no overwrite. |
| Delete versus edit of group | Existing conflict/resolution; no name/tombstone aliasing. |
| Interruption at any write | Full rollback and safe retry after reopen. |
| Long offline/delayed graph | Bounded conservative graph behavior; no clocks/expiry. |
| Over-limit export | Existing honest refusal; no pruning/fallback. |

## 11. Tests to write and run

All integration tests use real entry points and independent Room databases. They assert categories/features, projections, events/edges, heads/seals, proposals/decisions/members, conflicts, and import history, then close/reopen and assert again. Pure tests supplement rather than replace them.

### 11.1 `SyncIdentityResolverTest` — resolver and three-way merge

1. `sameNamesRemainDistinctWithoutDecision`.
2. `originalDecisionJoinsSourcesUnderFreshTarget`.
3. `transitiveLaterDecisionJoinsThreeSourcesAndSupersedesTarget`.
4. `competingMaximalDecisionsAreAmbiguousRegardlessOfArrivalOrder`.
5. `supersededDecisionDoesNotDetermineEffectiveTarget`.
6. `crossAccountRepositoryAndTypeDecisionsAreRejected`.
7. `reviewedHeadDescendingFromAnotherReviewedHeadIsRejected`.
8. `sameDecisionIdSameBytesIsIdempotentAndDifferentBytesRejected`.
9. `unknownBoundaryCannotEstablishSupersession`.
10. `referenceMappingUsesEffectiveGroupAndLocalProjection`.
11. `threeWayMergeCarriesNameOnlyAndSortOrderOnlyAndBoth`.
12. `threeWayMergeRejectsConflictingNameSortOrderAndTypeChanges`.
13. `threeWayMergeUsesGroupBaseWhenChosenContentDiffersFromMemberBase`.
14. `projectionNormalizedCarryForwardEqualityIgnoresOnlyPhysicalId`.
15. `mergedNameCollisionProducesReviewRatherThanOverwrite`.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.SyncIdentityResolverTest'
```

### 11.2 `SyncIdentityServiceTest` — persistence and atomicity

1. `proposalPersistsOncePerSourceHeadPairAcrossReopen`.
2. `decisionPersistsExactMembersClaimsTargetAndProjection`.
3. `sameDecisionIdDifferentMemberBytesIsRejectedWithoutOverwrite`.
4. `projectionRepointRespectsUniqueLocalRecordIndex`.
5. `keepSeparateCreatesSuffixedEditNotCreateOrReconcile`.
6. `keepSeparateSuffixIncrementsWithoutReplacingExistingCategory`.
7. `closedIdentityProposalCannotFallThroughToOrdinaryResolution`.
8. `decisionTransactionFailureRollsBackEventParentsDecisionMembersClaimsProjectionHeadSealWorkspaceAndConflict` — parameterize each write point and reopen.
9. `keepSeparateAndContinuationFailuresRollBackEveryWrite`.
10. `crossScopeAndPhysicalOwnershipWritesAreRejected`.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.SyncIdentityServiceTest'
```

### 11.3 `DeviceSyncIdentityTest` — real import/export journeys

1. `collisionCreatesReviewOnlyProposalWithoutWorkspaceOrSuccessfulImport`.
2. `sameProposalReplayDoesNotDuplicateConflictProposalOrImportHistory`.
3. `renamingAwayCollisionBeforeReviewAllowsIndependentOrdinaryImport`.
4. `keepLocalAndAdoptImportedConvergeInBothDirections`.
5. `unchangedReconcileRegressionAlsoPersistsProposalDecisionMembersAndEvent` — supplementary proof for the unchanged acceptance scenario.
6. `keepSeparateMaterializesSuffixAndRetryProjectsFeaturesWithoutDecision`.
7. `decisionRoundTripUsesOneMaterialEnvelopeAndAllRequiredHistory`.
8. `twoDevicesRetainDifferentPhysicalIdsForOneLogicalCategory`.
9. `renameBeforeDecisionArrivalCarriesForwardAndConvergesBackToSender`.
10. `renameAfterDecisionArrivalUsesOrdinaryDescendant`.
11. `sortOrderAndCombinedSafeChangesCarryForward`.
12. `twoSidedUnsafeChangesCreateFreshReviewWithoutWinner`.
13. `carryForwardCreatedOnTwoDevicesConvergesByProjectionEquality`.
14. `decisionPropagatesToThirdDeviceWithoutDuplicateCategory`.
15. `thirdIndependentSameNameSourceRequiresNewConsentAndCanJoinTransitively`.
16. `competingImportedDecisionsDoNotOverwriteProjection`.
17. `decisionOnlyHistoryDoesNotMaterializeButActiveMaterialDoes`.
18. `featuresFollowCategoryThroughDifferentLocalIdsAndIndependentAdditionsConverge`.
19. `groupDeleteEditAndRestoreConvergeThroughStageFourRules`.
20. `delayedPreDecisionIntermediateAndDuplicatePackagesCannotUndoContinuation`.
21. `crossSourceShownSealSupportsNoOpAndNextLocalChild`.
22. `changedIdentityPreviewRequiresFreshConfirmation`.
23. `overLimitOrMissingDecisionHistoryFailsExportWithoutMutation`.
24. `twoAndThreeDeviceDeliveryOrdersConvergeAfterReopen`.
25. `sameSourceConcurrentHeadsUseOneDesignatedEnvelopeButRetainAllHeadsForMerge` — proves one legacy envelope for that full source, a non-envelope head still affects causal planning, and no history is discarded.
26. `reconciledMultiSourceDecodePreviewImportExportRemainsUsableAndKeepsOneProjection` — distinct full sources sharing a logical ID each have an envelope when actively headed, decode/re-encode is stable, event-based preview/import/export remains usable, and the receiver still has one local projection after resolution.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.DeviceSyncIdentityTest'
```

### 11.4 Existing regression/codec/graph/source-scan suites

Add focused fixtures for logical-frontier matching, projection-aware export, reconciled round-trips, recorder behavior, and canonical write allowlisting. Keep every acceptance/pre-existing assertion intact.

Required conversion regressions:

- `SyncPackageTest.fromEventGraphCreatesOneEnvelopeForMultipleHeadsOfOneFullSource` — two different concurrent heads for one source yield one envelope from the declared shown head while `eventGraph.heads` and all events/parents remain intact.
- `SyncPackageTest.fromEventGraphKeepsDistinctSourcesSeparateWithinSharedLogicalIdentity` — two active full sources sharing a logical ID yield two correctly scoped envelopes, not one `seenLogical` survivor; `DeviceSyncIdentityTest` separately proves they do not become two local materializations.
- `SyncPackageTest.fromEventGraphUsesAccountRepositoryRecordTypeAndSourceIdAsSourceIdentity` — same textual source IDs in different valid repository/type scopes remain distinct, and cross-account source claims are still rejected by the codec.
- `SyncPackageTest.decodeReencodeRetainsEveryHeadEventParentBoundaryAndReconciliation` — assert canonical byte equality and exact graph collections, not only envelope counts; `eventPathUsable(decoded)` is true.
- `SyncPackageTest.unauthorizedSharedLogicalCannotBypassDuplicateCategoryValidation` — structurally unsupported identity sharing cannot turn the per-source conversion change into a natural-key validation bypass.
- `SyncEventGraphTest.envelopeMatchingFrontierUsesDesignatedHeadForTheSameFullSource` — an envelope matching only a later/non-shown head is rejected.

```sh
./gradlew --no-daemon :app:testReleaseUnitTest \
  --tests 'dev.repositorytracker.DeviceSyncRegressionTest' \
  --tests 'dev.repositorytracker.DeviceSyncTest' \
  --tests 'dev.repositorytracker.SyncEventGraphTest' \
  --tests 'dev.repositorytracker.SyncEventExportTest' \
  --tests 'dev.repositorytracker.SyncPackageTest' \
  --tests 'dev.repositorytracker.SyncPackageV3Test' \
  --tests 'dev.repositorytracker.SyncEventRecorderTest' \
  --tests 'dev.repositorytracker.WorkspacePersistenceTest' \
  --tests 'dev.repositorytracker.MainSourceScanTest'
```

The report separately names the unchanged results for:

- `choosingLiveVersionOfDeleteEditConflictConvergesOnBothDevices`;
- `delayedIntermediateVersionMustNotUndoRepeatedContent`;
- `reconciledCategoryIdentitySurvivesRenameOnOtherDevice`.

### 11.5 Full host, instrumentation, and Actions

```sh
./gradlew --no-daemon --continue :app:testReleaseUnitTest :app:lintRelease
```

With the supported emulator/device environment:

```sh
./gradlew --no-daemon :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.repositorytracker.SyncMigrationInstrumentationTest
```

Run **Android local test APK** at the exact pushed full candidate SHA. Record both JVM runners and counts, instrumentation, lint, OAuth broker, schema check, and artifacts. A different SHA or an infrastructure failure is not a pass.

## 12. Acceptance criteria for the overseer

Mark each `pass`, `fail`, or `cannot verify by reading`; do not execute anything.

1. `SyncIdentityResolver.kt` contains pure union-find, causal supersession, ambiguity, projection mapping, and dual-baseline three-way logic with no Room/Android/network/auth imports.
2. `SyncIdentityService.kt` owns validated identity writes inside Room transactions; rollback tests cover every write category.
3. Room remains v8, no migration/entity/column is added, and schema JSON is unchanged.
4. Same-name independent sources create `identity:<proposalId>` and deterministic proposal evidence; no name-only merge path exists.
5. Every unresolved identity collision is review-only with no workspace/successful import changes, including the no-dependants case; the existing blocked same-name test remains intact.
6. Identity dispatch cannot fall through to ordinary resolution for open, accepted, separate, superseded, or stale proposals.
7. Original decisions create a fresh decision-owned target logical ID, exact reviewed parents, and `decisionId == decisionEventId`.
8. Decision members retain original source/head/payload snapshots; same-ID/different-bytes handling is explicit and tested.
9. Each device retains its physical ID and projection uniqueness; feature references change only in local materialized payloads.
10. `keepCategoriesSeparate` chooses a collision-free suffix and writes a one-parent `edit` on the imported source lineage, with no reconcile/cross-source claims or direct parentless create.
11. Effective identity uses valid decisions and causal supersession only; competing maximal targets and unknown history remain ambiguous/reviewable.
12. Three-way code uses both memberBase and groupBase, merges only name/sortOrder, derives nameKey, and rejects conflicting/type/other semantic changes.
13. Concurrent carry-forward comparison is projection-normalized rather than assuming raw payload equality across physical IDs.
14. Decision-only versus active-material behavior on an empty receiver is explicit and tested; no duplicate row per source appears.
15. `fromEventGraph` groups by full `WireSource`, emits one envelope per represented source from its designated shown head, preserves distinct sources sharing a logical ID, and leaves every graph head/event/parent/boundary/reconciliation attached.
16. `envelopeMatchingFrontier`/`eventPathUsable` use that same per-source designated-head contract, while causal planning groups authorized sources by effective logical identity and produces at most one local projection without bypassing duplicate-category/final-graph validation.
17. Shown-source material envelopes preserve exact event/payload agreement and are proven to project to local state before export.
18. Third-device, transitive-join, competing-decision, keep-separate, delete/restore, delayed/duplicate, and reopen tests named in §11 exist with actual results in the report.
19. The three acceptance methods are unchanged and shown passing, with supplementary proof of proposal/decision/members/reconcile persistence.
20. No pre-existing test assertion was weakened, skipped, filtered, renamed, or deleted; the existing blocked same-name expectations remain satisfied.
21. Schema-3-only, atomicity, bounded traversal, full-history/fail-safe, and no-production-hash-planner rules remain intact.
22. The report contains complete host output/counts and exact-SHA Actions per-job results, or marks missing evidence unverified rather than passing it.
23. Same-source multi-head and multi-source/shared-logical tests prove exact graph preservation, canonical decode/re-encode correctness, `eventPathUsable`, and continued preview/import/export usability; unauthorized shared logical IDs cannot bypass natural-key checks.
24. `docs/plans/reports/step-05-report.md` records all changes, test output, no-migration status, residual risks, and Step 6 readiness.

## 13. Worker completion report checklist

Create `docs/plans/reports/step-05-report.md` with:

- [ ] Repository, designated branch, starting/final SHA, Stage 4 evidence, and baseline failure text.
- [ ] Changed files grouped by resolver/service/planner/codec/export/recorder/UI/tests/docs and each commit group.
- [ ] `Room = 8`, `wire = 3`, `migration = none`, `schema-2 behavior change = none`, `pre-existing assertion change = none`.
- [ ] Final signatures for `SyncIdentityResolver`, `IdentityPlan`, `CategoryThreeWayMerge`, `SyncIdentityService`, `envelopeMatchingFrontier`, and `keepCategoriesSeparate`.
- [ ] One persisted original-decision example: source IDs, reviewed heads, fresh target logical ID, two local projection IDs, decision ID/event parents, and unchanged parent digests.
- [ ] One dual-baseline merge example and one competing/ambiguous example showing why no winner was selected.
- [ ] One keep-separate example with assigned suffix, imported source/logical, edit parent, and absence of reconcile/member decision rows.
- [ ] One cross-source seal/export example proving no-op comparison, next local child, shown-source envelope, and no projection-only event.
- [ ] Conversion evidence for one source with multiple heads and two sources sharing a logical ID: exact envelope/head/event counts and identities, canonical decode/re-encode result, `eventPathUsable`, and one-projection import result.
- [ ] Every exact command, exit status, counts/failures/errors/skips, and relevant output, including phase failures and final results.
- [ ] Separate unchanged acceptance results and supplementary decision-persistence result.
- [ ] Fault-injection points, rollback/reopen evidence, and delivery permutations executed.
- [ ] Actions URL/SHA, per-job results/counts, schema/artifacts, and unrun items.
- [ ] Remaining risks/open questions and explicit GO/NO-GO against every acceptance criterion plus Step 6 readiness.

## 14. Risks and open questions

- **Resolver soundness:** union-find without causal supersession could hide competing decisions. Mitigation: maximal-target/unknown tests under arrival permutations.
- **Three-way false safety:** one baseline is insufficient after content choice or later carry-forward. Mitigation: dual baselines and advancing member evidence on each continuation.
- **Projection equality:** raw bytes differ by physical ID. Mitigation: normalize only the projection ID; every other semantic field remains significant.
- **Keep-separate history:** a direct insert would produce ambiguous lineage. Mitigation: mandatory one-parent local edit and tests for later remote edits.
- **Cross-source seals/export:** Stage 4 assumptions otherwise fail on the next edit/export. Mitigation: accepted-evidence-gated recorder changes and shown-source envelopes.
- **Existing-test compatibility:** conditional applied-with-conflict behavior would contradict the current blocked test. Uniform review-only avoids weakening it.
- No additional owner answer is needed for these defaults; unrelated product questions remain in [99-open-questions.md](99-open-questions.md).

## 15. Cloud-readiness note

Decision-owned logical IDs, scoped source identities, immutable reconciliation/carry-forward events, reviewed baselines, and local projections are all backend-neutral data. A later remote adapter can transport the same decisions without knowing physical IDs or resolving ambiguity. Three-way merge uses event evidence rather than server timestamps, transaction order, or backend identity. No Firebase/network/auth work is added, and the existing event log remains the offline change/outbox history.

## 16. Hand-off to Step 6

Step 6 can assume:

- `MergePlan.identity` covers proposals/original decisions/carry-forwards and exact preview comparison.
- Every unresolved identity package is review-only with durable proposal/conflict evidence but no successful import/APPLIED receipt; retry after reconcile or keep-separate is idempotent.
- Original decisions, supersession, projections, carry-forward baselines, and shown-source material envelopes are durable/exported.
- `fromEventGraph` exposes one derived envelope per represented full source without discarding graph heads/history; per-source envelopes do not imply multiple local projections. Step 6 transports the canonical graph bytes and must not introduce a second conversion path.
- `keepCategoriesSeparate` is a local edit outcome, not an applied package receipt or identity decision.
- `SyncIdentityService` is the only identity write path; receipt code does not create a parallel identity/projection model.
- The three acceptance regressions and Step 5 resolver/service/journey suites are required inputs to Step 6.

Step 6 must supply canonical account-scoped receipts, legacy ambiguity handling, receipt-inclusive retry/atomicity tests, and the transport port without changing these rules.
