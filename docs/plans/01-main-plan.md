# Revised eight-step synchronization plan

**Read first:** [00-audit-and-decisions.md](00-audit-and-decisions.md), especially the baseline, authority rules, locked README decisions, and `PD-*` planner decisions.  
**Current implementation boundary:** Steps 1–4 are delivered at the audited baseline; Step 5 is next. Steps 6–8 are planned but not authorized to weaken completed behavior.

## 1. Outcome for the whole program

Repo Ledger must remain fully useful offline while synchronizing categories, features/removals, bugs, deletions, identity decisions, conflicts, and resolutions between current installations. Content equality, timestamps, revisions, device IDs, file order, and backend order must never substitute for event causality. A later remote backend must be able to carry the same canonical schema-3 packages through an adapter without changing Room workspace semantics or merge rules.

Completion is not a claim based solely on a green helper test. It requires the unchanged acceptance regressions, persisted-state/reopen coverage, simulated multi-device delivery, full CI at the exact candidate SHA, and honest migration evidence. Manual physical-device checks are optional, non-blocking supplements, never an acceptance or release gate. Manual sync remains unauthenticated, readable JSON and is not a full backup.

## 2. Old and new outline side by side

The “old” column is a reconstruction from checked-in stage names/handoffs and the supplied historical ledger. The original main plan and external Step 5 file were not tracked in the audited repository; this table is not presented as a verbatim quotation. See [audit §1](00-audit-and-decisions.md#1-required-reading-and-authority).

| Step | Old outline (reconstructed) | Revised outline | Reason for change |
|---|---|---|---|
| 1 | Validate/harden Room v6/v7 event persistence | **Persistence, strict stored events, and Room v8 journal/alignment foundation** | Live code includes v7 receipt scoping and v8 write journal/seals. Audit the actual baseline, not only v6/v7. Status: delivered. |
| 2 | Specify schema-3 event protocol and codec | **Schema-3 canonical package, graph validation, limits, and schema-3-only compatibility policy** | Codec and reconciliation wire models already exist. Owner later removed schema-1/2 import and legacy export; record that boundary. Status: delivered. |
| 3 | Atomic local event recording and legacy checkpoints | **Atomic recording coordinator, write journal, deterministic source/logical identity, checkpoints, and seals** | Name the shipped v8 mechanisms and `SyncEventRecorder.local`/`legacy`/`eventImport` rather than a generic recorder. Status: delivered. |
| 4 | Event-graph merge and deletion/conflict convergence | **Complete schema-3 export/ingest/merge/import/resolution with full-history fail-safe behavior** | Export and hardened no-fallback gates are part of the delivered correctness boundary. Stage 4 also fixed atomic import and two regressions. Status: delivered; category reconciliation remains Step 5. |
| 5 | Portable identity reconciliation and category rename convergence | **Per-source envelope conversion plus projection-aware category reconciliation, durable review, portable decisions, and post-review rename convergence** | Remove already-built codec/storage work. Address the verified `seenLogical` conversion loss with one envelope per full source while retaining every graph head, then add reviewed-baseline continuation. Keep existing conflict confirmation as consent and Room v8. |
| 6 | Import receipts, retry, preview, and capacity | **Canonical account-scoped receipts, idempotent retry/preview, and a backend-neutral remote transport port** | Dependency retry, preview binding, capacity measurement, and safe refusal already exist. Remove multipart/compaction/limit redesign; add the cheap future-remote seam while leaving the existing SAF/file workflow unchanged on the same codec/import path. |
| 7 | Conflict UX, recovery, and export bookkeeping | **Identity/conflict review UX, event-based recovery, deletion impact, accessibility, and truthful save/share states** | Include Step 5 proposals and competing decisions. Recovery must create new causal events. Existing field diffs/timestamps/save separation mean this is completion work, not a new UI from scratch. |
| 8 | Hardening, device verification, and release | **Full automated regression/migration/fault/simulated-device verification, CI-trigger correction, documentation reconciliation, and cloud-readiness gate** | Make the exact-SHA/no-skipped-tests release gate explicit, address the stale workflow branch and docs, and distinguish reconstructed migration fixtures and public test signing from production proof. Manual physical-device checks are optional and non-blocking. |

## 3. Dependency-ordered step contracts

### Step 1 — Persistence and strict stored events (complete)

**Outcome:** Room v1→v8 additive migrations; immutable-event-shaped storage, parent/head/source/logical/projection/decision/proposal/receipt tables; strict `StoredWireEventCodec`; no destructive fallback.  
**Do not revisit:** adding these tables again, calling the raw DAO an authorization service, or claiming authentic historical fixtures that do not exist.  
**Handoff:** Step 2 can serialize validated events without coupling storage bytes to transport bytes.

### Step 2 — Schema-3 package and validation (complete)

**Outcome:** `SyncPackageV3Codec` and `SyncPackageCodec` exchange only schema 3; immutable event/source/logical IDs, parents, deletion snapshots, external boundaries, heads and reconciliation decisions have a deterministic bounded wire format.  
**Do not revisit:** schema-1/2 import, legacy export, content hashes as event identity, unbounded decoding, or a second event model.  
**Handoff:** Step 3 records wire-valid events locally and transactionally.

### Step 3 — Atomic recording and checkpoints (complete)

**Outcome:** every wired workspace mutation produces or verifies event/head/seal state in the same Room transaction; bypasses are journaled and settled conservatively; old state gets installation-specific unknown-ancestry checkpoints.  
**Do not revisit:** parent selection from hashes/clocks, migration-time fabricated ancestry, or non-atomic event recording.  
**Handoff:** Step 4 exports complete recorded histories and ingests them idempotently.

### Step 4 — Event exchange and convergence (complete)

**Outcome:** complete export or safe refusal, strict event-path consistency, bounded `SyncEventGraph` comparison, `SyncEventMerge` production planning, final dependency graph checks, conflict/join/resolution events, and atomic import. The two Stage 4 regressions are reported passing unchanged in the Stage 4 CI record.  
**Do not revisit:** production routing through `SyncMergePlanner`, timestamp/revision/device tie-breaks, partial packages, or over-limit pruning.  
**Handoff:** Step 5 receives event identities, multi-parent operations, `WireReconciliation`, durable identity tables, and one known category-rename regression.

### Step 5 — Portable category identity reconciliation (next)

**Outcome:** same-name independent categories remain separate without consent; durable review-only proposals survive restart; explicit resolution creates a fresh decision-owned logical identity and retains local physical IDs; dual-baseline three-way carry-forward makes safe later renames converge on two and three devices. `fromEventGraph` derives one envelope per represented full source without dropping heads/history, and grouped planning does not duplicate local projections. Explicit keep-separate materializes a uniquely suffixed imported category through a causal local edit. The unchanged reconciliation regression passes with supplementary proposal/decision proof.

Read [step-05.md](step-05.md). It owns `SyncIdentityResolver.kt`, `SyncIdentityService.kt`, logical-frontier planning, and projection-aware export. It does not own production receipts, generic feature/bug aliases, capacity changes, or the full review UI.

### Step 6 — Receipts, retry, and transport seam

**Outcome:** `sync_import_receipts` is canonical for new schema-3 completion/dedup, legacy digestless observations are unverifiable, same-ID/different-digest is rejected, review/dependency retries are idempotent, and exact material plans still require re-confirmation. `SyncRemoteTransport` has an in-memory contract-tested implementation and feeds the same preview path without auth or automatic apply. Existing SAF/file export/import remains unchanged and does not implement the remote interface; both delivery styles share codec, preview, confirmation, merge, and receipt services.

Read [step-06.md](step-06.md). Capacity remains full-history/fail-safe; this step must not silently become a multipart or compaction project.

### Step 7 — Review, recovery, and truthful exchange UX

**Outcome:** users can inspect field-level differences, origin/timestamps/deletion state, identity proposals and competing decisions; see deletion impacts; inspect resolved history; create propagated recovery events; and distinguish created, saved, and share-initiated packages. Offline use and existing navigation remain intact.

Read [step-07.md](step-07.md). Recovery never rewrites old events or reopens history by mutating a row.

### Step 8 — Verification and release gate

**Outcome:** all acceptance and expanded tests pass without filters/skips, migration/rollback/schema evidence is accurate, simulated two-/three-device permutations and fault injection pass, CI runs at the exact candidate SHA on the designated branch, non-sync GitHub/AppLock behavior remains intact, and docs describe shipped behavior and cloud boundaries honestly. Optional physical-device observations may supplement but are never required for acceptance.

Read [step-08.md](step-08.md). A red required automated test or missing required worker/CI evidence means **NO-GO**, not an inferred pass. Missing optional physical-device checks never blocks completion.

## 4. Shared interface and naming registry

Workers must use these names consistently. A necessary rename requires a note in the worker report and an amendment to [00-audit-and-decisions.md](00-audit-and-decisions.md), not silent divergence between files.

| Name | Kind | Step | Meaning |
|---|---|---|---|
| `RecordKey`, `logicalIdFor` | existing identity primitives | 3/5 | Scoped source key and its initial deterministic logical identity |
| `WireEvent`, `WireReconciliation`, `WireReviewedHead` | existing wire models | 2/5 | Portable immutable event and explicit identity decision evidence |
| `SyncEventGraph`, `FrontierRelation`, `Budget` | existing pure graph API | 4/5 | Bounded causal comparison; unknown is never fast-forward |
| `envelopeMatchingFrontier` | new pure helper | 5 | Match each full source’s one derived envelope to its designated shown head while retaining all logical-frontier heads |
| `SyncIdentityResolver.kt` / `SyncIdentityResolver` | new pure module | 5 | Union-find, causal supersession, ambiguity, identity planning, and reference mapping; no Room/Android/network/auth |
| `LocalIdentityView` | new read snapshot | 5 | Scoped source claims, decisions/members, projections, proposals, and event lookup |
| `IdentityPlan` | new material-plan value | 5 | `proposals`, `decisions`, `continuations`, and `reviewOnly`; embedded in `MergePlan.identity` |
| `PlannedIdentityProposal` | new plan value | 5 | Deterministic `identity:<proposalId>` review plus original source/head/payload snapshots |
| `PlannedIdentityDecision` | new plan value | 5 | Validated incoming decision and local projection effects |
| `PlannedIdentityContinuation` | new plan value | 5 | Authorized dual-baseline three-way carry-forward and projected state |
| `CategoryThreeWayMerge` | new pure value | 5 | memberBase/groupBase/theirs/ours and merged result or conflicting fields |
| `identityProposalId` | new deterministic function | 5 | SHA-256-based local review ID over scope and the unordered source/head pair |
| `IdentityProposalStatus` | new constants | 5 | `OPEN`, `ACCEPTED`, `SEPARATE`, `SUPERSEDED` stored as stable lowercase strings |
| `SyncIdentityService.kt` / `SyncIdentityService` | new Room-bound module | 5 | Proposal/decision/member/projection/frontier writes inside caller transactions |
| `keepCategoriesSeparate` | new service action | 5 | Materializes a unique suffix through an imported-source local edit, without reconciliation |
| `MergePlan.identity` | new field | 5 | Material identity effects included in preview equality |
| `ImportSummary.identityProposals` / `identityDecisions` | new counts | 5 | Truthful user/report outcome counts; no hidden review apply |
| `SyncReceiptLedger.kt` / `SyncReceiptLedger` | new transactional service | 6 | Canonical digest/account receipt checks and versioned details |
| `ReceiptStatus.APPLIED` | new stable status | 6 | Successful complete package outcome only; blocked/rejected/review-only is not applied |
| `ReceiptDetailsV1` | new serializable value | 6 | Source device, schema, summary, and legacy-audit disposition in `details` JSON |
| `SyncRemoteTransport.kt` / `SyncRemoteTransport` | new backend-neutral future-remote port | 6 | `push`/`pull` of canonical bytes with opaque cursors; the existing SAF/file workflow does not implement this interface |
| `RemoteSyncPackage`, `RemoteSyncPage` | new transport values | 6 | Package ID/digest/bytes and bounded page/next cursor; no backend types |
| `InMemorySyncRemoteTransport` | new test fake | 6 | Idempotent, failure-injectable contract implementation; not a production sync service |
| `SyncConflictPresenter.kt` | new pure UI presenter | 7 | Typed field diffs, deletion/origin/time labels, and recovery display models |
| `recoverResolvedConflict` | new service action | 7 | Creates a new resolution/authorized continuation against the current frontier |
| `ExportOutcome` | new enum | 7 | `SAVED`, `SHARE_INITIATED`; there is no `DELIVERED` |

## 5. Shared test and evidence rules

1. Do not weaken, rename, filter out, or skip existing regressions. The three acceptance tests named in `PD-17` remain unchanged.
2. Pure planner tests prove decisions; Room/Robolectric tests must additionally prove persisted rows, frontiers/seals, proposals/decisions/receipts, and reopen behavior.
3. Every worker writes `docs/plans/reports/step-NN-report.md` before asking for review. It records live branch/HEAD, changed files, migrations (normally none), exact commands, actual counts and failures, Actions URL/SHA, unrun items, and residual risks.
4. The overseer does not execute anything. It reads code/tests/report and marks each acceptance criterion `pass`, `fail`, or `cannot verify by reading`. A claim without command output or a CI URL is not evidence of a pass.
5. Use `./gradlew --no-daemon --continue :app:testReleaseUnitTest :app:lintRelease` for the full host gate. Focused commands in each step supplement, never replace, this gate.
6. Until the Step 8 workflow-trigger correction lands, `workflow_dispatch` must use the full 40-character candidate SHA. Do not cite another SHA’s green run.

## 6. Cloud-readiness policy for all remaining steps

- Room remains authoritative offline; no feature requires connectivity.
- `SyncEventGraph`, `SyncEventMerge`, and `SyncIdentityResolver` contain no Android transport, backend, credential, or server-clock dependency.
- A remote adapter carries complete canonical packages and opaque cursors only. The same codec, preview, explicit confirmation, merge, receipt, and recovery path applies. Existing SAF/file transfer stays a separate manual delivery mechanism and converges on that same service seam without a `FileSyncRemoteTransport` or second merge/import path.
- Event/source/logical IDs and parent edges are stable across backends. Payload hashes and package digests are integrity/idempotency checks, not sender authentication or causal order.
- Deletions/restorations/resolutions/reconciliations are events; no backend-specific delete flag or last-write-wins rule is introduced.
- No Firebase code, configuration, security rules, or emulator setup is part of Steps 5–8. A future adapter can be designed after offline convergence is demonstrated.

Open owner inputs are isolated in [99-open-questions.md](99-open-questions.md).
