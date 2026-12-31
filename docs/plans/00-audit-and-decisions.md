# Sync planning audit and decision register

**Status:** controlling planning supplement for Steps 5–8; it does not amend the README or the Stage 4 implementation record.  
**Repository audited:** `markcollege2026-droid/Issue-and-feature-tracking-app`  
**Branch selected:** `arena/3768305e-issue-and-feature-tracking-app`, the newest `arena` head by commit timestamp when the live branch list was inspected  
**Audited HEAD:** `a9a266cb8770935407058b0defbfbe8bbf7abf20`  
**HEAD commit:** `Reconcile Stage 4 metadata and applyPlan documentation`, 2026-12-27T14:50:29Z  
**Planning mode:** read-only repository inspection. The planner did not execute Android tests and does not claim a new test result.

Before starting a step, the worker must fetch the designated current `arena` branch, record its live HEAD, and reconcile this audit with intervening commits. A SHA here is evidence about the audited baseline, not a reason to reset or discard later work.

## 1. Required reading and authority

Read in this order:

1. [The revised main plan](01-main-plan.md).
2. The repository README and [the Stage 4 decision and implementation record](../stage-4-decisions-and-implementation-record.md). The README delegates Stage 4 authority to that record.
3. The relevant [Step 5](step-05.md), [Step 6](step-06.md), [Step 7](step-07.md), or [Step 8](step-08.md) file.
4. The source and tests named by that step.

Authority is deliberately layered:

- **README / owner decisions** remain locked. In particular, the 2026-12-23 schema-3-only and full-history/fail-safe policies are not planner choices.
- **Stage 4 record** controls completed Stage 4 behavior. It does not decide unresolved Stage 5–8 design.
- **This file** records new decisions, each marked **planner decision**, with reasons and rejected alternatives.
- **Step files** assign implementation and evidence. They do not independently change a locked decision.
- [Open questions](99-open-questions.md) contains only owner/business inputs that cannot be inferred; every item has a default so work can continue.

### Source-document provenance

The checked-in Stage 4 record says that `REPO_LEDGER_SYNC_SOURCE_OF_TRUTH(1) (1).md` (the earlier main/source-of-truth plan) and `STAGE_5_PORTABLE_IDENTITY_RECONCILIATION_PLAN.md` were external, untracked upload-area documents. Neither exists in the audited git tree. The repository has `docs/`, but no existing plan directory.

The full Stage 5 plan dated 2026-12-18 was subsequently supplied and has now been reviewed against the newer Stage 4 implementation and these plans. [step-05.md](step-05.md) records exactly what was adopted, adjusted, or rejected from it. The earlier main/source-of-truth plan was not supplied, so the old outline in [01-main-plan.md](01-main-plan.md) remains explicitly a **reconstruction from checked-in stage references**, not a claimed verbatim copy.

The new plans live in `docs/plans/` so a fresh clone now contains everything the worker and overseer need.

## 2. What Steps 1–4 actually delivered

The historical ledger supplied with the request describes Room v7, schema 2, and three failing regressions. That is no longer the live state. The audited branch has Room v8, schema-3-only exchange, two Stage 4 regressions reported passing, and one remaining Stage 5 regression.

### Step 1 — persistence and versioned event storage: delivered

Evidence in `Models.kt`, `SyncEventModels.kt`, `StoredWireEvent.kt`, `Platform.kt`, `SyncEventDatabaseTest.kt`, and `SyncMigrationInstrumentationTest.kt`:

- `TrackerDatabase` is **Room v8**, with migrations registered from v1 through v8 and no destructive fallback.
- v6 supplies events, parent edges, source/logical identities, heads, decisions, members, projections, proposals, checkpoints, and receipts.
- v7 makes receipt identity `(userId, packageId)` and preserves legacy null digests.
- v8 adds `sync_write_journal` and `sync_record_alignment`.
- `StoredWireEventCodec` is a strict, lossless stored-event envelope. It checks the inner payload digest, repeated columns, and edge agreement; it is not itself merge authorization.
- `SyncEventDao` exposes raw persistence plus scoped lookups and `recordReceipt`. Raw inserts are not a validated synchronization service.

**Remaining:** identity-decision authorization is not implemented. Production import still writes the old `sync_imports` audit/history row; the account-scoped receipt DAO is not the production receipt authority. Migration fixtures are reconstructed, not authentic archived v1–v5 installation databases.

### Step 2 — schema-3 wire model and codec: delivered, including reconciliation-shaped wire data

Evidence in `SyncPackageV3.kt`, `SyncPayload.kt`, `SyncPackageV3Test.kt`, and `docs/sync-package-v3.md`:

- `SyncPackageV3`, `WireEvent`, `WireSource`, `WireExternalEvent`, `WireHead`, `WireReviewedHead`, and `WireReconciliation` already exist. Step 5 does **not** need to invent a second event protocol.
- The codec supports `create`, `edit`, `delete`, `restore`, `resolve`, `reconcile`, and `checkpoint`; reconciliation decisions already bind a decision event, target logical ID, distinct sources, and reviewed heads.
- Canonical JSON, SHA-256 payload digests, strict unknown-field/duplicate-key/UTF-8 handling, cycle and scope checks, explicit external boundaries, and bounded traversal are implemented.
- Limits are 10,000 events, 50,000 edges/reviewed heads, 10,000 external references, depth 64, and 16 MiB, plus retained in-memory carrier limits.
- Schema 1/2 files and in-memory packages are rejected. There is no legacy export and no silent schema-2 fallback.

**Remaining:** the codec deliberately does not authorize equivalence or decide competing reconciliations. `SyncPackageV3.kt` still has a stale file-top comment saying schema 3 is not wired into device import/export; the production code and current docs show that it is wired.

### Step 3 — atomic local recording and checkpoints: delivered

Evidence in `SyncEventRecorder.kt`, `TrackerStore.kt`, `SyncEventRecorderTest.kt`, `WorkspacePersistenceTest.kt`, and `MainSourceScanTest.kt`:

- `SyncEventRecorder.local`, `legacy`, and `eventImport` own transaction-scoped recording.
- SQL triggers journal writes to categories, features, bugs, and tombstones. The coordinator settles gaps, baselines unsealed rows, executes the caller, then records journaled mutations and seals.
- `logicalIdFor(RecordKey)` deterministically maps a scoped source key to its initial logical identity. Event IDs remain opaque random IDs; timestamps/revisions are not causal authorities.
- Local creates/edits/deletes/restores, deletion snapshots, head/seal updates, rollback, unrecordable payloads, and legacy/gap boundaries have persisted-state coverage.
- `MainSourceScanTest` constrains canonical DAO write locations; `WorkspacePersistenceTest` exercises real store mutation paths and reopen behavior.

**Remaining:** a reconciled logical identity can contain multiple source identities. Export, event-path consistency, planning, and reference projection currently assume a predominantly one-source/one-logical relationship and must be extended without weakening Stage 4 rules.

### Step 4 — schema-3 export/import, event merge, deletion/conflict convergence: delivered

Evidence in `DeviceSync.kt`, `SyncEventIngest.kt`, `SyncEventGraph.kt`, `SyncEventMerge.kt`, `DeviceSyncRegressionTest.kt`, and the Stage 4 record:

- `DeviceSyncService.exportPackage` emits a complete schema-3 graph or fails safely. `createExport` encodes it; `recordExport` is separate from package construction.
- `SyncEventIngest` stores identical event IDs idempotently and rejects same-ID/different-bytes collisions.
- `SyncEventGraph.compare` implements `SAME`, `STALE`, `FAST_FORWARD`, `CONCURRENT`, and `UNKNOWN` with explicit budgets and unknown boundaries.
- Production `preview`/`importPackage` use `SyncEventMerge`, not the production-unreachable `SyncMergePlanner`. `applyPlan` is an internal test-only helper.
- Import binds preview tokens/frontiers, ingests events, applies the final graph, moves frontiers/seals, creates conflicts/joins, and commits atomically.
- Conflict keys use reviewed event heads; resolutions create multi-parent events. Equal payload **and** equal deleted state may join; no timestamp/revision/device tie-break is allowed.
- The Stage 4 record reports run `51628960568` at code SHA `077973f82ca1155095acadb981375f2eedf159a0`: 291 JVM tests with only `reconciledCategoryIdentitySurvivesRenameOnOtherDevice` failing on both runners; lint, instrumentation, and OAuth broker jobs successful. The two Stage 4 acceptance regressions are reported passing unchanged. This is historical CI evidence, not a new planner-run result.
- The audited HEAD is a later documentation/comment commit. No new run at `a9a266cb…` is claimed here. Owner-confirmed physical DSW-01–09 results are recorded in the Stage 4 document and are not independently verified by this audit.

**Remaining:** `reconciledCategoryIdentitySurvivesRenameOnOtherDevice` is the Stage 5 gap. Direct inspection of `SyncPackageCodec.fromEventGraph` confirms that it tracks `seenLogical` and converts only the first declared head for each `logicalId`. Consequently later heads from the same full `WireSource`, and heads from other sources sharing that logical ID, do not produce legacy envelopes. The graph itself remains attached, but the derived legacy view and the current `eventPathUsable` source-set check cannot represent those reconciled frontiers correctly. This is a Step 5 conversion/planning requirement, not a reason to reopen Stages 1–4 or move work to transport.

## 3. Current production boundaries

The names below are the baseline for all step files:

| Layer | Current owner | Locked responsibility |
|---|---|---|
| Local workspace | `TrackerStore.kt`, `Models.kt`, Room DAOs | User mutations, local physical IDs, relationships, offline operation |
| Recording/outbox | `SyncEventRecorder.kt`, `SyncEventIngest.kt`, event tables | Atomic immutable events, parents, heads/seals, deletion snapshots, idempotent ingest |
| Wire codec | `SyncPackageV3.kt`, `SyncPayload.kt`, `StoredWireEvent.kt` | Backend-neutral bytes, canonical payloads/digests, validation and limits |
| Causal planner | `SyncEventGraph.kt`, `SyncEventMerge.kt`, shared final-graph checks in `SyncMerge.kt` | Pure comparisons and material plans; no file, network, auth, Firebase, or Room writes |
| Transactional application | `DeviceSync.kt` and Step 5 `SyncIdentityService.kt` | Preview/import/resolution/projection/receipt transactions |
| Manual transport/UI | `SyncUi.kt`, `LedgerViewModel.kt` | SAF/share intents and explicit confirmation; no merge semantics |
| Future remote port | Step 6 `SyncRemoteTransport.kt` plus test fake | Opaque package transport only; no credentials or conflict rules |

The existing event log is the durable change/outbox history. A second parallel “sync outbox” must not be added. A remote uploader can later select canonical packages/events from this history without changing merge semantics.

## 4. README and owner decisions affecting later steps

These are **not planner decisions**.

| ID | Decision | Consequence for Steps 5–8 |
|---|---|---|
| R-1 | Offline manual file exchange works without a server or Firebase. | Every feature must work with no network. No background cloud dependency or Firebase code. |
| R-2 | Account identity is immutable numeric GitHub user ID; repository identity is immutable numeric GitHub repository ID; sign-in method and credentials are excluded. | Scope checks remain `(userId, repoId, recordType, …)`; auth is outside sync. Imported owner/name/URL are advisory and cannot redirect publication. |
| R-3 | Room is v8, migrations are additive, no destructive migration, no downgrade. | Steps 5–7 use existing v8 rows. A Room bump is not assumed; any genuinely necessary migration needs explicit owner authorization and a flagged amendment. |
| R-4 | Package schema 3 is the only accepted format; schema 1/2 are rejected; no legacy export or silent downgrade. | Do not “fix” reconciliation or capacity by restoring compatibility paths. All participating devices use the current baseline. |
| R-5 | Export must be a complete valid schema-3 package or fail without output/workspace mutation. | No pruning, partial graph, or hidden fallback. Preserve this in projection-aware export and remote transport. |
| R-6 | The Stage 4 decision record controls Stage 4 behavior. | Event IDs/parents, frontiers, equal-state join, conflict keys, atomicity, limits, and no-tie-break rules remain locked. |
| R-7 | Full history is retained; no automatic compaction, pruning, multipart, or limit increase is approved. | Step 6 is receipts/retry/transport, not a capacity redesign. Capacity work requires measured evidence and an owner decision. |
| R-8 | Publishing a GitHub issue is explicit; ambiguous POSTs use marker reconciliation. | Device sync never claims exactly-once GitHub publication and never includes credentials. |
| R-9 | Manual sync is not a complete backup; Android backup is disabled. | Plans must not call packages backups or promise credential/history-independent disaster recovery. |
| R-10 | Automated tests do not prove physical-device success; public test signing is not production identity. | Required acceptance uses automated host/Robolectric/emulator/CI and simulated multi-device evidence. Physical-device checks are optional, non-blocking supplements and must not be inferred from automation; a public test certificate still does not establish a trusted publisher. |
| R-11 | Existing Repo Ledger UI, GitHub behavior, Room architecture, and planner/service separation are preserved. | No wholesale rewrite, replacement merge engine, or unrelated UI redesign. |

## 5. Contradictions and documentation corrections

| Location | Contradiction at audited HEAD | Required disposition |
|---|---|---|
| Supplied historical ledger vs live tree | Ledger says Room v7, schema 2, Steps 3/4 incomplete, three failing regressions. Live tree is Room v8/schema 3 with Steps 1–4 delivered and one Stage 5 baseline failure reported. | Treat the ledger as historical design evidence only; use live source and Stage 4 record for current behavior. |
| `SyncPackageV3.kt` top comment | Says schema 3 is intentionally not wired into import/export. `DeviceSyncService` exports/imports it. | Correct the comment in Step 5 when touching the file; no behavior change. |
| `docs/sync-event-storage-contract.md` body | Says the application still imports/exports schema 1/2 and Stage 3 recording is absent, despite its supersession notice and shipped Stages 3/4. | Mark the body as a historical v7-gate record and add a concise current-state pointer in Step 8; do not present it as current protocol. |
| `docs/sync-event-persistence.md` Stage 3 section | Says wire format remains schema 2 and legacy imports/conflict accepts are parentless boundaries; current Stage 4 import/resolution uses event graphs and resolve events. | Keep the stage history but make the temporal wording unambiguous; the Stage 4 section remains authoritative for current behavior. |
| `docs/device-sync.md` future Firebase section | Describes uploading schema-2-shaped envelopes into `SyncPackage` and passing them to `SyncMergePlanner`. Production uses schema-3 graphs and `SyncEventMerge`; `SyncMergePlanner` has no production call sites. | Replace that section in Step 8 with the event-package/`SyncRemoteTransport` boundary from these plans. Do not implement Firebase. |
| `docs/sync-event-persistence.md` receipt paragraphs | Some paragraphs still describe the “existing schema-2 importer” and future receipt integration. Schema 2 is now rejected, while it is still true that v7 receipts are not integrated with schema-3 production import. | Step 6 updates the current receipt section; preserve historical v6/v7 migration reasoning. |
| README CI statement vs workflow | README says branch pushes run CI, but `.github/workflows/android-local-test-apk.yml` at audited HEAD triggers pushes only for `arena/4dfcb29a-issue-and-feature-tracking-app`, not the selected newest `arena/3768305e…` branch. Recent Stage 4 evidence used `workflow_dispatch`. | Keep the intended branch-CI decision; fix the trigger for the designated working branch in Step 8. Until then workers dispatch the full candidate SHA and must not claim a push run. |
| Main plan / Step 5 provenance | Requested source files are external and untracked according to the checked-in Stage 4 record. | The reconstructed old outline is labelled; these new files become the self-contained forward plan. |
| Migration evidence | Some older prose can be read as proving all historical migrations. Fixtures are reconstructed and no authentic v1–v5 archives are checked in. | Step 8 reports exactly which fixtures are reconstructed and never claims production-proven historical upgrades without authentic evidence. |

No README decision needs to be reversed. The CI statement should be made true by correcting the workflow, not by weakening the README. The future-transport explanation in `docs/device-sync.md` should change because it names an obsolete planner and wire shape.

## 6. Planner decisions

### PD-01 — Use the newest live `arena` head as the audit baseline

**Planner decision.** Audit `arena/3768305e-issue-and-feature-tracking-app` at `a9a266cb…`, while requiring each worker to recheck the live head.  
**Reason:** the user explicitly said to ignore branch names in the supplied ledger and use the most recent `arena` branch.  
**Rejected alternatives:** auditing the ledger’s older `arena/4dfcb29a…` baseline; treating an old SHA as a required checkout/reset target.

### PD-02 — Put the durable plans in `docs/plans/`

**Planner decision.** Use the seven files named in the request and worker reports under `docs/plans/reports/`.  
**Reason:** `docs/` exists, but the earlier main and Step 5 plans were not cloned with the repository.  
**Rejected alternatives:** adding plans to the README; placing them beside Kotlin source; depending on external uploads.

### PD-03 — Keep Room at v8 for Steps 5–7

**Planner decision.** Implement identity reconciliation, receipts, and UX with existing v8 tables and DAO queries only. No new entity/column/migration is planned.  
**Reason:** the existing decision/member/proposal/projection/receipt rows are sufficient, and Stage 4 explicitly requires owner approval for a database-version change.  
**Rejected alternatives:** Room v9 for proposal status/audit metadata; destructive alteration of workspace primary keys. A demonstrated representation impossibility must stop the affected task and be flagged, not silently trigger a migration.

### PD-04 — Existing conflict confirmation is explicit reconciliation consent; keep-separate is a causal rename

**Planner decision, amended after reviewing the supplied Stage 5 owner decisions.** A same-name/different-source category collision creates an open conflict with `conflictKey = identity:<proposalId>` and a deterministic `SyncIdentityProposalRow`. `DeviceSyncService.resolveConflict` delegates that identity conflict to `SyncIdentityService.resolveProposalLocked`; either choice is explicit user reconciliation. `keepCategoriesSeparate(conflictId)` instead materializes the imported category under a unique suffix such as `Timers (imported)`, using a one-parent local `edit` event on the imported source’s own logical lineage and marking the proposal `SEPARATE`. It creates no reconcile decision or cross-source claims. Any remaining records from a review-only package are applied by retrying that package.  
**Reason:** the unchanged acceptance regression already resolves category conflicts, while the supplied owner decision D5-2 requires a real suffixed keep-separate outcome. A local edit child preserves later causal comparison; merely inserting a row or manufacturing a second parentless create would corrupt history.  
**Rejected alternatives:** auto-merge by name; automatic suffixing without an explicit keep-separate choice; a decision-free direct workspace insert; a second parentless create for the imported source; treating an alias row inserted at import as consent.

### PD-05 — Every unresolved identity collision uses a review-only package commit

**Planner decision, narrowed after comparing the supplied Stage 5 plan with current tests.** For every unresolved same-name/different-source identity collision, `IdentityPlan.reviewOnly = true`: a dedicated transaction may persist ingested immutable events, the open identity conflict, and the proposal, but writes no workspace projection, no `APPLIED` receipt, and no successful legacy import row. `ImportSummary.blocked` is true with `identityProposals > 0`; this is not a `DependencyProblem`. After reconciliation or keep-separate, the original package can be retried without duplicating review history.  
**Reason:** proposals must survive restart and package completion must remain truthful. Unlike the supplied plan’s conditional “applied with conflict” option, uniform review-only handling preserves the existing `differentCategoryIdsWithSameNameAreNotSilentlyMerged` assertion that the import is blocked and has no import record, and avoids adding a second completion policy for dependent versus independent packages.  
**Rejected alternatives:** dropping proposals on a blocked import; partial workspace application; applying unrelated records while an identity decision is pending; marking the package fully imported while required records await review.

### PD-06 — A user reconciliation decision owns a fresh shared logical ID

**Planner decision, amended after reviewing supplied Stage 5 §4.1.** `decisionId == decisionEventId == WireEvent.eventId`; an original user reconciliation creates a fresh opaque random target logical ID owned by that decision, not either member’s initial source-derived logical ID. The event source is the receiving installation’s retained source, its parents are exactly the reviewed heads, and its payload is the chosen content projected onto the receiving installation’s retained physical category ID. A new `SyncLogicalIdentityRow` is inserted for the target. Carry-forward continuations are different: they reuse the current group target rather than minting another identity. Original parent payloads remain immutable.  
**Reason:** a decision-owned ID preserves the conceptual distinction between a source’s initial logical lineage and a shared group created by explicit reconciliation. Causal supersession, rather than ID choice, determines the active group target.  
**Rejected alternatives:** choosing the local/imported source logical ID (the earlier planner draft); minting unrelated logical IDs independently on different devices for the same decision; choosing by timestamp/name; rewriting historical event sources or payloads; forcing the sender’s physical ID onto receivers.

### PD-07 — Projection is local-only; immutable event bytes are never normalized

**Planner decision.** `SyncIdentityResolver` may construct projected payload JSON for the local workspace and `PlannedRecord.payloadJson`, but stored/wire `WireEvent.payload`, `source.sourceId`, `logicalId`, parents, and digest remain unchanged. Feature category references are remapped only in the local materialized projection.  
**Reason:** rewriting event payloads invalidates identity/digests and recreates the old remapped-hash defect.  
**Rejected alternatives:** normalizing all source IDs before ingest; carrying local projection IDs as portable identity.

### PD-08 — Legacy envelopes are per full source; causal planning remains per logical identity

**Planner decision, amended after direct `fromEventGraph` review.** `fromEventGraph` must group declared frontier heads by the full `WireSource` `(userId, repoId, recordType, sourceId)`, producing exactly one legacy envelope per represented source using that source’s designated first/shown head. Distinct sources remain distinct even when their heads share `logicalId`; additional heads for one source do not create additional envelopes. Every head, event, parent, boundary, and reconciliation remains in `eventGraph`. `envelopeMatchingFrontier` validates the envelope against that source’s designated shown head, and causal planning still groups authorized sources by effective logical identity so multiple source envelopes become at most one local projection, never duplicate workspace rows.  
**Reason:** the current `seenLogical` conversion discards source envelopes. One-envelope-per-logical would preserve only one source view and is therefore not an adequate fix. Per-source conversion also matches the existing `eventPathUsable` source-set model while leaving graph history authoritative.  
**Rejected alternatives:** one envelope per logical identity; one envelope per head; deduplicating only by sourceId without account/repository/type; dropping non-shown heads; treating per-source envelopes as independent local records; bypassing `eventPathUsable` or natural-key/final-graph validation.

### PD-09 — Post-review edits use a dual-baseline three-way merge

**Planner decision, expanded to adopt supplied owner decision D5-3 without its ambiguous cases.** A continuation `reconcile` event may join the current authorized group head and an incoming member descendant only when source equivalence was already authorized, the current group head is a parent, no new source identity is introduced, and a three-way merge proves the result safe. Compare `memberBase` (the incoming member’s last reviewed payload) with `theirs`, and `groupBase` (the current group head’s payload) with `ours`. Only category `name` and `sortOrder` are independently mutable; `nameKey` is recomputed, never merged as independent data. A type change or any other semantic difference requires review. Take an incoming field only when ours is unchanged from groupBase or both sides have the same value; conflicting changes require review. Validate the resulting nameKey against the final graph. Concurrent carry-forwards with projection-equivalent results may join under the existing group logical ID; differing results remain reviewable.  
**Reason:** the acceptance rename is safe, but comparing only memberBase to ours would misclassify edits when the user had chosen different group content or both sides changed. Dual baselines preserve the owner’s automatic safe carry-forward while handling those cases conservatively.  
**Rejected alternatives:** single-sided-only carry-forward (the earlier planner draft); last-writer-wins; merging all category fields including identity/type/createdAt; treating raw payloads with different local physical IDs as non-identical when their projected states are equal; accepting every descendant as nonconflicting.

### PD-10 — Step 5 is category identity reconciliation only

**Planner decision.** Support category source/logical/projection reconciliation and category-reference projection. Keep the existing scoped GitHub-issue behavior for bugs and stable source IDs for features/bugs; do not build a generic content-based alias engine.  
**Reason:** the remaining acceptance failure and owner-approved scope are category reconciliation.  
**Rejected alternatives:** name/title-based feature or bug merging; broad identity remapping unrelated to the demonstrated defect.

### PD-11 — Account-scoped receipts become canonical in Step 6; old imports become compatibility audit data

**Planner decision.** `sync_import_receipts` is the canonical new schema-3 completion/dedup ledger. `sync_imports` remains readable legacy history and may be written as a derived compatibility audit row when its global key does not belong to another account, but it never overrides a canonical receipt. Receipt `details` uses versioned JSON for source device/schema/summary.  
**Reason:** this uses v7’s account isolation without a Room migration and preserves existing UI/test history where possible.  
**Rejected alternatives:** two equally authoritative ledgers; treating the old global package ID as account-scoped; deleting legacy rows; using a null digest as proof of equal bytes.

### PD-12 — Keep all-or-nothing workspace application and fail-safe capacity

**Planner decision.** Step 6 does not introduce per-record partial application, multipart, pruning, compaction, or new limits. Retry means reprocessing the same complete package after review/dependency resolution without duplicating events, proposals, conflicts, or workspace effects.  
**Reason:** current atomic behavior is safer and owner policy explicitly defers capacity redesign.  
**Rejected alternatives:** adding a half-complete per-record ledger; dropping history to fit; splitting files without addressing event/edge/traversal budgets.

### PD-13 — Add a small backend-neutral remote port and test fake, not cloud sync

**Planner decision.** Step 6 adds `SyncRemoteTransport`, immutable remote package/page models, and `InMemorySyncRemoteTransport` contract tests. Remote pages are decoded and previewed through the same codec/service; there is no automatic apply, scheduler, credential, Firebase SDK, or production network implementation.  
**Reason:** this proves the transport seam cheaply while preserving manual offline behavior and explicit confirmation.  
**Rejected alternatives:** a Firebase-specific interface; auth tokens in the merge engine; an unused `FirebaseSyncService`; automatic remote conflict resolution.

### PD-14 — Existing structural `MergePlan` equality remains the preview binding

**Planner decision.** Extend the material plan with identity decisions/proposals/continuations and their preview tokens/frontiers, then retain exact `MergePlan` comparison and `SyncPreviewChangedException`; do not add a second hash-based preview protocol.  
**Reason:** the current value-object comparison already detects material differences and is tested. Another digest would add a second source of truth without improving safety.  
**Rejected alternatives:** comparing only counts; applying a changed plan after a warning; a hash that omits warnings, proposal payloads, or frontiers.

### PD-15 — Recovery creates new history; resolved rows remain immutable history

**Planner decision.** Step 7 recovery creates a new `resolve` event, or an authorized `reconcile` continuation for an already reconciled category, with the current frontier and recovered reviewed head as parents. It never reopens/deletes the old resolution and never joins a new identity without Step 5 consent.  
**Reason:** recovery must propagate and survive delayed packages.  
**Rejected alternatives:** directly overwriting the workspace; changing an old conflict to open; timestamp-based “restore latest.”

### PD-16 — Export delivery remains unknowable

**Planner decision.** Package creation records no save/share event; successful close of the output stream records a save; successful chooser launch records “share initiated”; the app never says “delivered.” No new Room field is needed because persistent UI wording remains the honest combined “saved or share initiated.”  
**Reason:** Android does not confirm recipient delivery.  
**Rejected alternatives:** treating file creation or chooser launch as delivery; overloading rejection fields to store export kind.

### PD-17 — Acceptance tests are constraints, not targets to edit

**Planner decision.** Keep `choosingLiveVersionOfDeleteEditConflictConvergesOnBothDevices`, `delayedIntermediateVersionMustNotUndoRepeatedContent`, and `reconciledCategoryIdentitySurvivesRenameOnOtherDevice` unchanged. Other tests may be updated only to use new receipt/projection APIs while preserving or strengthening assertions.  
**Reason:** these encode the product’s required convergence behavior.  
**Rejected alternatives:** renaming/filtering/skipping them, weakening counts, or accepting a local-only result without portable decision evidence.

### PD-18 — Material envelopes use shown-source events; cross-source seals require decision proof

**Planner decision.** When a reconciled installation’s shown event belongs to another authorized source, export builds the material envelope from that shown event’s portable source identity and immutable payload, not from the installation’s different physical projection ID. Local workspace equality, no-op detection, import proofs, and recorder parent checks compare through the authorized projection. `SyncEventRecorder` may accept a shown parent from another source only when accepted decision/member evidence binds the retained local source and shown event to the same target logical identity; ordinary unreconciled source checks remain strict.  
**Reason:** otherwise a receiver whose seal names the other source would fail its next local edit, and a local physical payload ID would disagree with the immutable shown event during `eventPathUsable` validation. Shown-source envelopes preserve exact event/payload agreement without rewriting history.  
**Rejected alternatives:** manufacturing a new projection event on every import (which can ping-pong between devices); rewriting the shown event payload/digest; sending the receiver’s physical projection ID as portable identity; allowing any cross-source parent merely because logical IDs match.

### Naming amendment after reviewing the supplied Stage 5 plan

**Planner decision.** Use the supplied plan’s clearer module/API names throughout every plan file: `SyncIdentityReconciliation.kt` → `SyncIdentityResolver.kt`; `SyncIdentityPlanner` → `SyncIdentityResolver`; `SyncIdentityStore.kt` / `SyncIdentityStore` → `SyncIdentityService.kt` / `SyncIdentityService`; `keepIdentityProposalSeparate` → `keepCategoriesSeparate`; proposal status `REJECTED` → `SEPARATE`; `rejectProposalLocked` → `keepCategoriesSeparateLocked`. Identity conflicts use `identity:<proposalId>` rather than the ordinary `event:<localHead>:<incomingHead>` key. No worker should implement the superseded names from an earlier copy of these plans.  
**Reason:** the names now distinguish pure union-find/merge resolution from transactional persistence and match the owner-supplied handoff. The explicit key prefix makes accidental ordinary conflict dispatch impossible.  
**Rejected alternatives:** retaining two naming schemes or dispatching identity conflicts through an implicit DAO association alone.

## 7. Cloud-move review

| Requirement | Current state | Planned action |
|---|---|---|
| Local store / engine / transport boundary | Local Room and pure graph planning are separate; manual UI still describes the future in obsolete schema-2 terms. | Keep `SyncIdentityResolver` pure and `SyncIdentityService` transactional; add Step 6 transport port; correct docs in Step 8. |
| Remote adapter with local/mock now | No explicit remote port. | `SyncRemoteTransport` and `InMemorySyncRemoteTransport` contract tests in Step 6; same preview/import path, no auto-apply. |
| Stable IDs and versioning | Scoped source IDs, deterministic initial logical IDs, opaque event IDs/parents, informational timestamps/revisions. | Preserve; reconciliation decisions are immutable events. No server row ID or timestamp becomes identity/order. |
| Change log/outbox, tombstones, idempotency | Event history, delete events/tombstones, idempotent ingest already exist. | Reuse the event log; do not create a parallel outbox. Receipts and remote `put` are digest-idempotent. |
| Backend-neutral conflicts | Graph relations, explicit review, multi-parent resolutions; unknown is not stale/newer. | Identity conflicts use the same rules; no Firebase server timestamp or last-write-wins. |
| Auth outside sync | Numeric scope IDs are data claims; credentials never enter packages/planners. | Transport methods accept no token/credential. A future app-level adapter maps the authenticated principal to authorized scope before calling sync. |
| No LAN/local-server assumptions | Canonical complete JSON packages, random IDs, explicit missing-history boundaries, manual arbitrary file transfer. | Remote cursors are opaque strings, package digests are SHA-256, and no socket/address/server clock enters the model. |
| Authentication/integrity limits | SHA-256 detects corruption, not sender authenticity. | Documentation and UI retain the warning. Remote transport must not be described as authenticated merely because a backend later authenticates a session. |

**Future notes, intentionally not implemented:** authenticated package signing, backend security rules, device membership/retirement, history compaction, multipart/resumable transfer, and automatic background synchronization. Each requires product/security decisions beyond the offline correctness work.

## 8. Proposed README addition only

Do not replace existing README text. Add this block after the Device sync section’s link paragraph:

```markdown
### Sync implementation plans and agent evidence

The durable sync audit and ordered plans are in [`docs/plans/`](docs/plans/): start with
[`00-audit-and-decisions.md`](docs/plans/00-audit-and-decisions.md) and
[`01-main-plan.md`](docs/plans/01-main-plan.md), then use
[`step-05.md`](docs/plans/step-05.md), [`step-06.md`](docs/plans/step-06.md),
[`step-07.md`](docs/plans/step-07.md), and [`step-08.md`](docs/plans/step-08.md).
Owner-only questions and their working defaults are in
[`99-open-questions.md`](docs/plans/99-open-questions.md).

The **worker** reads the decisions file and its current step file before editing, runs the
named tests, and writes `docs/plans/reports/step-NN-report.md` listing changed files,
commands, and actual pass/fail output (including Actions SHA/URL and anything not run).
The **overseer** reads the step, decisions, code/tests, and that report; it does not run
anything. It marks every acceptance criterion `pass`, `fail`, or `cannot verify by reading`
and treats a missing report or missing output as unverified, not as a pass.
```

Links: [main plan](01-main-plan.md) · [Step 5](step-05.md) · [Step 6](step-06.md) · [Step 7](step-07.md) · [Step 8](step-08.md) · [open questions](99-open-questions.md)
