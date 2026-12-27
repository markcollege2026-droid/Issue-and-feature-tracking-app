# Stage 4 decisions and implementation record

> **STATUS — CONTROLLING SOURCE OF TRUTH.** This is the final, authoritative decision and
> implementation record for **Stage 4 (event-graph merge, deletion and conflict convergence)**.
> For Stage 4 scope, behavior, invariants, compatibility, capacity, and acceptance criteria it
> **supersedes conflicting earlier planning documents**, including
> `STAGE_4_EVENT_GRAPH_MERGE_PLAN.md`, the earlier sync source-of-truth plan
> (`REPO_LEDGER_SYNC_SOURCE_OF_TRUTH`), the Stage 4 audit, and any Stage 4 handoff or
> implementation instructions derived from them. See §1 for the full precedence rule and §8 for
> the document-by-document audit. Any future change to a decision recorded here requires
> explicit owner authorization and a documented amendment to this file.

---

## 1. Authority and document precedence

1. **This document is the final, authoritative Stage 4 decision record.** It records the owner's
   final Stage 4 decisions, the behavior actually implemented and verified for them, the
   deliberate exclusions, the acceptance evidence, and the handoff boundary to Stage 5.
2. **For Stage 4 scope, behavior, invariants, compatibility, capacity, and acceptance criteria,
   this document supersedes conflicting content in earlier planning documents**, including
   `STAGE_4_EVENT_GRAPH_MERGE_PLAN.md`, the earlier sync source-of-truth plan, the Stage 4
   audit and correction ledger, and any Stage 4 handoff or implementation instructions derived
   from them (the inventory is in §8).
3. **Earlier documents remain historical design records.** They are preserved for reasoning and
   provenance. They must not be treated as permission to restore a superseded decision. Where
   an earlier document still contains a Stage 4 statement that conflicts with this record, that
   content is superseded — it has not been deleted from history, but it has no authority.
4. **This authority applies to Stage 4 decisions only.** It does not silently rewrite Stage 5 or
   later-stage requirements. Where a later stage depends on a Stage 4 decision, this record
   controls the Stage 4 side of that boundary (see §7).
5. **Any future change to these decisions requires explicit owner authorization and a documented
   amendment to this file.** An implementation agent must not reinterpret, relax, or reverse
   them independently — including by "restoring compatibility", "temporarily" adding a fallback,
   or treating a superseded document as current.

---

## 2. Final Stage 4 product and protocol decisions

### 2.1 Schema policy (owner decision, dated 2026-12-23)

**Decisions**

- **Schema 3 is the only supported sync-package format for the current product baseline.**
- **Schema 1 and schema 2 packages are rejected.** No compatibility import path remains, on any
  entry point: file decoding (`SyncPackageV3Codec.decodeAny`, `SyncPackageCodec.decode`,
  `SyncPackageCodec.decodeBytes`), the JSON convenience APIs (`previewJson`, `importJson`), and
  the in-memory APIs (`preview`, `importPackage`, and the internal test-only `applyPlan` helper;
  see §9.3). The in-memory gate
  (`requireSchemaThree`) rejects any package without an attached event graph or without the
  schema-3 carrier version **before any transaction, plan, or write**.
- **Default export must produce a valid schema-3 package or fail safely.** `exportPackage`
  either returns a complete, validated schema-3 package or throws a clear, actionable error.
- **Never silently downgrade, fall back to schema 2, or produce a partial package.** The former
  silent fallback (any record without a usable seal → schema-2 export) is removed.
- **The explicit legacy-export path has been removed.** `exportLegacyPackage()` and the
  `buildExportLocked(withGraph = false)` branch no longer exist, and no UI or message points at
  them. Do not restore them.

**Rationale**

- The Stage 4 audit found that the default export silently fell back to schema 2 whenever any
  record lacked a usable seal (audit finding 4) and that over-limit errors instructed users to
  export a legacy package that had no UI (finding 5). Both were symptoms of keeping two merge
  semantics alive at once.
- Schema-1/2 content-hash merging has known irreducible ambiguities (repeated content
  X → Y → X, remapped histories, deletion/restoration across remapped IDs). Keeping an import
  path for it means every future correctness claim must be qualified. The owner chose a **new
  starting version**: no import or sync from previous versions.
- Keeping a legacy export would perpetuate a second, weaker wire format and pressure future
  agents to "just use it" when limits bite (see §4).

**Practical consequences**

- **Device-upgrade implication (mixed fleets are impossible):** older application versions that
  only understand schema 1/2 **cannot participate in this sync protocol**. They reject
  schema-3 files as a newer format, and this version rejects schema-1/2 files and objects with
  the message *"This sync package uses an older format (schema-1 or schema-2) that this version
  of Repo Ledger no longer supports. Nothing was changed."* Both devices must run the current
  baseline; upgrade the sending and/or receiving installation. There is no downgrade path and
  no migration from previous wire versions.
- Rejection is **before any write**: no workspace rows, event tables, heads, seals, conflicts,
  or import receipts are created by a rejected import, and no partial file or DB state results
  from a refused export. This is pinned by tests (§6).
- Wire-format correction **without a version bump**: repository metadata (§2.2) was added to the
  schema-3 wire model without bumping `schemaVersion`, because no previous-version compatibility
  exists — schema-3 files produced by the pre-fix build are simply rejected as malformed
  prior-version artifacts under the same no-previous-version policy. No owner approval for a
  version bump was required because no supported file's meaning changed.

### 2.2 Repository identity and metadata (audit finding 2, defect A)

**Decisions and implemented behavior**

- **Repository ID is the stable identity.** Within a GitHub account, `(userId, repoId)` is the
  stable scoped identity. Schema-3 packages carry a repository reference with structurally required
  wire fields `WireRepoRef(repoId, owner, name, url)` — no omitted fields. A document that omits
  any field is malformed and rejected. Owner, name and URL are descriptive metadata, not identity:
  their values may be empty when local repository metadata is unavailable. The in-memory
  `SyncRepoRef` likewise defaults those descriptive values to empty strings.
- **Validation** (`SyncPackageV3Codec.validate`): repository ID must be positive; IDs must be
  unique; the list must be in strictly ascending ID order (canonical form, byte-stable
  round-trips); owner/name/url must each fit `SYNC_MAX_TEXT` (500,000). Validation bounds these
  strings but does not require them to be nonblank. Rejections are explicit:
  *"invalid repository identifier"*, *"lists the same repository twice"*, *"lists repositories
  out of order"*, *"oversized repository metadata"*. A pre-scan rejects a `repositories` key
  that fails structural decoding before typed decoding.
- **Canonicalization:** the repository list is serialized in ascending-ID order, so equivalent
  packages encode identically (deterministic encoding).
- **Decode and import:** decoding reconstructs the file's values exactly, including empty strings.
  If a repository is absent locally, import creates a placeholder keyed by `(userId, repoId)` with
  the file's owner/name/url values; those values can be blank, so the placeholder is not necessarily
  fully populated. Export can therefore carry blank descriptive metadata when no local row supplies
  them.
- **Existing local metadata is not overwritten by an imported placeholder:** the import guard only
  saves a repo row when none exists (`if (existing == null)`). An existing local row keeps its
  metadata; imported names/URLs are untrusted hints. This is separate from any later GitHub refresh.

**Consequence / disposition:** missing local descriptive metadata cannot change repository-ID-based
identity or import targeting. It can produce blank owner/name/url fields and a blank placeholder on a
fresh device. This is a deferred display-quality limitation, not an identity or import-targeting
defect, provided the implementation continues to enforce repository-ID-based targeting (see §9.5).

### 2.3 Identity and causal semantics

**Decisions and implemented behavior**

- **Deterministic logical record identity (D4-2):** each scoped source record
  `(userId, repoId, recordType, sourceId)` maps to a deterministic logical ID
  (`logicalIdFor(RecordKey)`). **Logical record identity and event identity are different
  things:** the logical ID identifies *which record* lineage is being discussed; event IDs
  identify *individual history events*. Event IDs are globally unique opaque identifiers —
  not hashes, revisions, or clocks.
- **Causal history is established only by event IDs and parent relationships.** Synthetic
  revisions, timestamps, device IDs, and payload-based comparisons are **never** used to break
  ties or to prove that one version is newer. Unknown or concurrent history is never treated as
  proof of recency; it is a conflict or an honest boundary (invariants I9–I11).
- **Proven ancestors cannot overwrite descendants:** a state change from an incoming event is
  applied only when the local frontier is a proven ancestor of it, or the user decides a
  conflict (I9); an incoming event that is a proven ancestor of, or equal to, a local head
  never changes the workspace (I10).
- **Idempotent ingestion:** ingesting the same event ID with identical bytes is a no-op; the
  same ID with **different bytes is rejected and nothing from that package is applied** (I12).
- **Bounded traversal:** graph traversal and reconciliation review are bounded (depth ≤ 64,
  review traversal ≤ 2,000,000 node/edge visits); over-budget input is rejected **before any
  write** (I15).
- **Atomicity:** ingestion, plan application, frontier/seal movement, workspace changes,
  conflict rows, and the import record commit together in one Room transaction or not at all
  (I13).
- **Scope and payload checks are not weakened:** cross-account/repository/type parents, cycles,
  duplicate IDs, malformed decisions, and envelope/graph disagreement are rejected.

**Rationale:** timestamps differ between devices, revisions restart per lineage, and equal
payloads do not prove equal versions (X → Y → X). Only parent-edge provenance makes
fast-forward/stale/conflict decisions sound; the Stage 4 synthetic-field trace confirmed that
no event-path decision reads synthetic revision/hash fields for ancestry.

### 2.4 Identical-state fork exception (D4-3 join)

**Decision**

- Two forks of the same logical record may **join automatically without a conflict only when
  the canonical payload is identical AND the deleted state is identical** (both, not either).
- The join is represented by a **resolve event whose parents are exactly the two reviewed
  heads** (`listOf(localHead, incomingHead)`), carrying origin and reason.
- **This is a narrow exception, not a general conflict tie-breaker.** It must never be
  generalized to differing payloads, differing deleted states, or any timestamp/revision/
  device-ID/payload-only criterion (I11, I14).

### 2.5 Fresh-start baselines (audit finding 1, D4-3 analysis)

**Finding:** could two clean-start devices create unrelated parentless baseline heads for the
same logical record, producing a false conflict after a shared join?

**Answer (no code change to D4-3):** not in any supported lifecycle —

1. every supported creation goes through the recording coordinator, which seals a create event
   with an empty parent set at creation (no unsealed row ever needs a baseline for a created
   record), and
2. a second device can only obtain the same source ID by **import**, which fast-forwards onto
   the **same head** rather than creating a second parentless baseline.

**Test added:** `DeviceSyncTest.cleanStartDevicesShareAncestryForOneRecordAndNeverDivergeIntoUnrelatedBaselines`
pins: sealed create with no parents and known ancestry; distinct source IDs for independent
clean starts; import shares the same head; a one-sided edit parents onto the shared head; the
reverse import fast-forwards with `conflictsCreated == 0`.

**Honest conflict behavior is preserved:** the only way to construct unrelated parentless
baselines for one record is a raw DAO write (test-only; `exportPackage` refuses such
workspaces). In that case the baseline-exclusion rules keep the honest outcome — a boundary or
conflict, never invented ancestry and never a tie-break. The pre-existing baseline-exclusion
tests remain untouched. **No timestamp, revision, device-ID, or payload-only tie-break exists
anywhere in this design.**

---

## 3. Database decision (D4-4)

- **Room remains version 8** (`@Database(..., version = 8)` in `Models.kt`).
- **No Room migration or version bump was approved or introduced for Stage 4.** Package schema
  versions are independent of Room versions.
- **Future agents must not infer permission for a migration from this work.** Any required
  database-version change needs explicit owner approval. There is no downgrade path: an older
  build fails to open a newer database rather than losing data.

---

## 4. Capacity and history-retention decision (D4-5 as revised 2026-12-23)

> **This is an explicit owner decision, not an open engineering choice.**
> **Decision: retain full history and fail safely when export exceeds limits.**

- **No automatic history pruning, compaction, deletion, depth truncation, or dropping of parent
  edges.** History compaction does not exist in this version.
- **No multipart packages are approved or implemented.**
- **No capacity-limit increase is approved.**
- **No Stage 6 capacity/receipt work is pulled into Stage 4.**
- If a complete schema-3 package cannot be produced within the existing limits, **export fails
  clearly and safely, without partial output and without workspace/database mutation.** The
  over-limit error states: *"…exceeds the safe package limits (…). No export was created.
  Nothing was changed. This version ships no smaller export format."* Other export failure
  classes (missing/faulted seal, malformed or drifted frontier, missing event, envelope/graph
  disagreement) end with *"…so a schema-3 export cannot be created. No export was created.
  Nothing was changed."* There is no escape-hatch instruction and no legacy export to point at.

**Configured bounds — verified against the implementation (not guessed):**

| Constant | Value | Location |
|---|---|---|
| `SYNC_V3_MAX_EVENTS` | 10,000 events | `SyncPackageV3.kt:16` |
| `SYNC_V3_MAX_EDGES` | 50,000 edges/reviewed heads | `SyncPackageV3.kt:17` |
| `SYNC_V3_MAX_REFERENCES` | 10,000 external references | `SyncPackageV3.kt:18` |
| `SYNC_V3_MAX_DEPTH` | 64 nesting levels | `SyncPackageV3.kt:19` |
| `SYNC_V3_MAX_REVIEW_TRAVERSAL` | 2,000,000 node/edge visits | `SyncPackageV3.kt:21` |
| `SYNC_MAX_PACKAGE_BYTES` | 16 MiB (16 × 1024 × 1024) | `SyncPayload.kt:32` |
| `SYNC_MAX_RECORDS` | 100,000 envelopes | `SyncPayload.kt:33` |
| `SYNC_MAX_ANCESTORS_PER_RECORD` | 128 ancestor hashes | `SyncPayload.kt:34` |
| `SYNC_MAX_ANCESTOR_ENTRIES` | 20,000 total ancestry entries | `SyncPayload.kt:35` |

**Measurement interpretation (important):**

- The recorded synthetic-CI figures — frontier comparison **4 ms** over a 10,000-event graph;
  a 1,000-record package of **1,046,608 bytes**; a synthetic 10,000-event export of
  **9,142,445 bytes** — are **measurements of those test workloads only**. They are not claims
  about real-world workspace sizes or growth rates. They come from the CI test-report artifact
  `17534351090` of run `51027262732` (owner-cited; artifact retrieval is no longer available —
  see §6 for evidence labeling).
- **Actual user-workspace capacity remains unknown.** Nothing in this record estimates it.
- **Multipart or compaction may be reconsidered only through a future explicit owner decision
  supported by measured real-workspace evidence.** A future multipart design must address
  event/edge/traversal limits as well as file bytes — merely splitting a file does not solve
  graph-capacity limits.
- **Any future compaction proposal must account for causal proof, retained references, open
  conflicts, checkpoints/frontiers, and device retirement. It is not authorized by this
  record.**

Design options and their correctness impacts are written up in
[`docs/stage-4-capacity-design-report.md`](stage-4-capacity-design-report.md) (read-only; no
option is approved there).

---

## 5. Explicitly rejected or deferred scope

Stage 4 did **not** authorize any of the following. Deferred work is **not implicitly
approved**; each item requires its own explicit owner decision and plan.

| # | Not authorized in Stage 4 |
|---|---|
| 1 | Schema 1/2 compatibility of any kind, or restoration of the legacy export |
| 2 | Multipart / chunked / resumable transfer |
| 3 | History compaction, pruning, truncation, or limit increases |
| 4 | Room schema migration or version bump (stays v8) |
| 5 | Stage 5 portable identity reconciliation and category rename convergence |
| 6 | Stage 6 import receipts / retry / capacity redesign |
| 7 | Stage 7 conflict UI redesign |
| 8 | Authenticated packages, signatures, or a backend transport |

---

## 6. Acceptance state and evidence

### 6.1 Verified state (checked in this repository/session)

- **Branch:** `arena/3768305e-issue-and-feature-tracking-app`
- **Stage 4 final implementation SHA:** `87a1e9eefb4f3fc2cecfd96679044f418862d335`
  (verified: local HEAD = remote HEAD = the expected baseline; working tree clean at the time
  of this record's verification. Do not assume the branch has not advanced since — re-check
  `git ls-remote` before relying on this SHA.)
- **Actions run:** [`51450860408`](https://github.com/markcollege2026-droid/Issue-and-feature-tracking-app/actions/runs/51450860408)
  — head SHA `87a1e9eefb4f3fc2cecfd96679044f418862d335`, completed.
- **JVM unit tests (both runners, read from the run's job annotations):**
  - `Test APK (primary)`: `tests=290, failures=1, errors=0, skipped=0`
  - `Test APK (independent)`: `tests=290, failures=1, errors=0, skipped=0`
  - **The one failure is the explicitly permitted remaining baseline failure:**
    `DeviceSyncRegressionTest.reconciledCategoryIdentitySurvivesRenameOnOtherDevice` —
    `java.lang.AssertionError: expected:<1> but was:<2>`.
    This failure concerns **category-identity reconciliation after rename — Stage 5 work**. It
    is **not** evidence that Stage 4's two convergence acceptance tests failed (see §6.3).
    Because this permitted failure fails the Gradle test task, both Test APK jobs and the run
    overall report `conclusion: failure`; this is the same accepted pattern as the prior
    baseline runs (e.g. `51286393338`, `51448668675`). No test filters were used.
- **Instrumentation job:** `success`.
- **Lint job:** `success` (no new errors; notice-level items only).
- **OAuth broker contract job:** `success`.
- **Artifacts of run `51450860408`:** `android-test-reports` (17712038301),
  `android-instrumentation-reports` (17712962964), `standalone-lint-report` (17712711651),
  `generated-room-schema` (17712688603), `github-tracker-test-apks-1.4.0-6-primary`
  (17711803691), `github-tracker-test-apks-1.4.0-6-independent` (17713455538).
- **Room version:** 8 (verified in `Models.kt`).
- **Protocol limits:** verified against code (table in §4).
- **Schema-1/2 rejection on every path / no silent default-export downgrade / repository
  metadata round-trip / no compaction or limit increase:** implemented and covered by the
  tests listed in §6.2; user-facing docs contain no legacy-export instruction (verified by
  repository search during this record's preparation).
- **Targeted correctness corrections (encode hardening, unusable-event-path rejection,
  repo-metadata assessment):** see §9 — implemented after this record's §1–§8 state, with
  their own test and CI evidence (run `51628960568`).

### 6.2 Tests added or changed for the Stage 4 corrections (names; all in the run above)

- Repository metadata: `ex10Schema3FileCarriesRepositoryMetadataIntoAFreshDevice`,
  `ex11Schema3FileCarriesEveryDeclaredRepository`,
  `ex12FileMissingRepositoryMetadataIsRejectedWithoutWrites`.
- Export failure classes (each asserts a clear error and an unchanged DB):
  `ex13FaultedSealRefusesExportWithClearError`, `ex14MalformedFrontierRefusesExportWithClearError`,
  `ex15FrontierDriftRefusesExportWithClearError`, `ex16MissingEventRefusesExportWithClearError`,
  `ex17EnvelopeGraphDisagreementRefusesExportWithClearError`,
  `ex7OverLimitExportFailsSafelyAndChangesNothing`, `ex6EmptyWorkspaceExportsAndRoundTrips`.
- Schema-3-only rejection with no writes:
  `schemaOneAndTwoFilesAreRejectedOnEveryPathWithoutWrites`,
  `schemaOneAndTwoPackagesAreRejectedByInMemoryApisWithoutWrites`,
  `legacySchemaOneAndTwoFilesAreRejectedByEveryDecoder` (plus reworked
  `descendantsExchangeAcrossThreeDevicesAndLegacyPackagesRemainSafe`, which now asserts the
  schema-1-shaped package is rejected and writes no import record).
- D4-3 analysis: `cleanStartDevicesShareAncestryForOneRecordAndNeverDivergeIntoUnrelatedBaselines`.
- Reworked onto schema-3 carriers / default export (no behavior assertions weakened):
  `missingDependency…`, `baselineBetweenPreview…`, `transactionFailure…`,
  `importedTombstone…`, `importedFeatureDeletion…`, `cv3Resolve…`, and the
  `SyncPackageTest` / `SyncPackageV3Test` codec suites (content rules remain enforced through
  `validate`; files are rejected).

### 6.3 Stage 4 acceptance tests — unchanged and passing

Both acceptance tests are **byte-for-byte unchanged** (MD5-compared against their pre-correction
state at `a620505`) and **passed** in run `51450860408` (the run's only failure is the Stage 5
baseline named in §6.1):

- `choosingLiveVersionOfDeleteEditConflictConvergesOnBothDevices`
- `delayedIntermediateVersionMustNotUndoRepeatedContent`

### 6.4 Owner-confirmed physical-device evidence (not CI)

The owner's ledger records that **all physical-device requirements DSW-01–09 PASS**. This is
**owner-confirmed evidence, clearly distinguished from automated CI evidence**: it was not
produced or re-verifiable by GitHub Actions in this round, and no further physical-device
testing is requested.

### 6.5 Evidence labeling

- **Independently verified in this session:** branch/SHA/remote/tree state; run `51450860408`
  job conclusions and JVM counts; failure names/messages; artifact list; acceptance-test MD5
  equality; Room version; limit constants; rejection/absence checks in docs and UI.
- **Previously reported (owner-cited artifact; not re-extracted):** the capacity measurement
  values in §4 (artifact `17534351090`, run `51027262732`) — artifact/log retrieval is no
  longer available, so these remain as previously reported.
- **Owner-confirmed (non-CI):** physical-device DSW-01–09 results (§6.4).

### 6.6 What Stage 4 completion does not mean

**Stage 4 completion does not mean Stage 5 category reconciliation is complete.** The
permitted baseline failure is precisely the Stage 5 rename-convergence gap. GO for Stage 4 is
not GO for Stage 5.

---

## 7. Stage 5 handoff

- **Stage 4 supplies the event-graph merge and convergence foundation:** provenance-based
  fast-forward/stale/conflict decisions, the identical-state join, tombstone propagation,
  conflict rows keyed by reviewed head events, resolve events parenting exactly the reviewed
  heads, atomic import, and the schema-3-only wire format with repository metadata.
- **Stage 5 owns portable identity reconciliation and category rename convergence** (including
  the known `reconciledCategoryIdentitySurvivesRenameOnOtherDevice` regression).
- **Stage 5 must follow its own plan** (`STAGE_5_PORTABLE_IDENTITY_RECONCILIATION_PLAN.md`),
  **but must treat the final Stage 4 decisions in this record as fixed prerequisites.**
- **The known Stage 5 regression must not be "fixed" by weakening Stage 4 causal rules or
  reintroducing compatibility behavior.** No tie-breaker, no schema-1/2 path, no legacy export,
  no silent downgrade may be introduced to make a Stage 5 test pass. If Stage 5 appears to
  require such a change, stop and obtain explicit owner authorization (§1.5).

---

## 8. Superseded-document audit

### 8.1 Tracked repository documents amended by this change

| Document | Conflicting Stage 4 statement(s) found | Action taken |
|---|---|---|
| `docs/stage-3-mutation-and-boundary-analysis.md` | "Production sync remains wire schema 2; no schema-3 import/export exists." and other pre-Stage-4 current-state claims | Top notice added; content preserved as historical Stage 3 record; current import/test-helper distinction added |
| `docs/sync-event-storage-contract.md` | "The application still imports and exports schema 1/2." | Top notice added; content preserved |
| `docs/sync-event-persistence.md` | "The schema-2 exchange path remains available and unchanged as the legacy compatibility format."; "the error points at the schema-2 legacy export (D4-5), which remains available." | Top notice added; both current-state sentences corrected to the final behavior |
| `docs/device-sync.md` | Residual legacy-path framing ("hash-based rules … describe the legacy schema-2 path"; "Schema-1 packages remain accepted…"; "Older schema-2 installations reject such files…"; "for schema-1/2 packages it compares content hashes") and an incorrect assumption that every imported placeholder is populated | Top notice added; those sentences corrected to the final behavior; repository metadata wording reconciled with §2.2/§9.5; historical envelope-shape reference retained with its existing annotation |
| `docs/device-testing.md` | Automated-coverage claim listing "schema-1 compatibility" | Corrected to the schema-1/2-rejection coverage |
| `README.md` | (Already corrected in the correction round; no conflict found) | Pointer to this record added |
| `docs/sync-package-v3.md` | Repository metadata wording incorrectly implied a populated placeholder | Pointer to this record added; structural wire fields distinguished from potentially empty descriptive values |
| `docs/stage-4-capacity-design-report.md` | (Consistent with final decisions) | Subordination pointer to this record added |

No executable production code, tests, Room schema, protocol limits, or workflows were changed by
this documentation task; source changes are limited to comments/KDoc.

### 8.2 External (untracked) planning documents — not in the repository

The following uploaded planning documents are **external files, not tracked in this
repository** (they live in the session's upload area, not in the git tree). They cannot be
encountered by a future agent that only clones the repository; this record is their
replacement for Stage 4 authority. A top notice pointing here has been added to each external
file in place, but **the repository itself does not contain or amend them**:

- `STAGE_4_EVENT_GRAPH_MERGE_PLAN.md` — the original Stage 4 plan. Conflicts: D4-1's explicit
  schema-2 legacy export; D4-5's "point to the legacy export"; I16 ("schema-2 import behaviour
  … unchanged"); §5.9 mixed-fleet bullets assuming accepted schema-1/2 imports; §11(9) "the
  legacy export remains available"; §12 handoff legacy-export wording. (It already carries a
  dated 2026-12-23 amendment block; a top notice now points here as controlling.)
- `REPO_LEDGER_SYNC_SOURCE_OF_TRUTH(1) (1).md` — the earlier sync source-of-truth plan;
  superseded for Stage 4 scope where it conflicts.
- `stage 4 audit.md` — the auditor's NO-GO findings; retained as historical evidence; the
  findings' dispositions are recorded in §2 and §6.
- `stage 4 final 0.md` — the owner correction-round ledger; retained as the historical record
  of owner instructions; this record consolidates the resulting final decisions.
- `Repo Ledger Stage 3 plan (1).md` — Stage 3-era plan; any Stage 4 statements in it are
  superseded.
- `STAGE_5_PORTABLE_IDENTITY_RECONCILIATION_PLAN.md` — **Stage 5 requirements unchanged**; only
  a dependency notice was added (Stage 4 prerequisites are fixed by this record).

### 8.3 Open questions that this record has decided (no longer open)

- Legacy/schema-2 export: **removed** (was: explicit method + UI in Stage 7).
- Over-limit behavior: **honest fail-safe refusal** (was: point users at the legacy export).
- Schema-1/2 imports: **rejected on every path** (was: accepted as unknown-ancestry boundaries).
- Mixed fleets with older app versions: **not supported — upgrade the installation** (was:
  legacy export keeps older devices readable).
- Defect-A wire fix without version bump: **yes, no bump needed** under the no-previous-version
  policy (was: open question whether a bump required owner approval).
- D4-3 false-conflict finding: **impossible in the supported lifecycle; analysis test added;
  no change to D4-3** (was: open whether a join/tie-break fix was needed).
- History compaction / multipart / limit increases: **not authorized; owner-decision-only,
  evidence-gated** (was: open engineering options).
- Hash-planner routing for event-path-inconsistent packages: **removed — such packages are
  rejected before any transaction** (was: the in-memory consistency fallback, §9.2).

---

## 9. Amendment — targeted correctness corrections (owner-authorized)

> This §9 is a documented amendment under §1: the owner authorized a targeted correction round
> over the state recorded in §1–§8. It does not change any Stage 4 causal/atomicity/ancestry/
> conflict/idempotency rule, capacity, limit, Room schema, or the two acceptance tests.

### 9.1 Scope and SHAs

- **Starting SHA:** `1d1e5eee0f5a313c27129831471eb28a5b299d25` (the documentation round's commit;
  local checkout had to be re-synchronized to it first — same byte-identity recovery procedure
  as prior rounds, no history rewrite).
- **Commits (this branch, in order):**
  - `85b3652` — enforcement: encode hardening + pre-transaction unusable-path gates.
  - `23a7ea4` — tests: export-funnel proof, rejection rework, legacy carrier fixture.
  - `d400710` — correction-test fixes found in run `51623286083` (+ `docs/device-sync.md`).
  - `20af7f1`, `077973f` — ex18 reflection-filter refinements (runs `51627662603`, `51628960568`).
- **Final code SHA:** `077973f82ca1155095acadb981375f2eedf159a0` — the CI-verified head of all
  code/test changes; this record's amendment commit follows it (re-verify with
  `git ls-remote` before relying on any SHA).

### 9.2 Finding A — silent schema-2 export paths removed (implemented)

`SyncPackageCodec.encode` had two silent fallbacks: (a) a package with no `eventGraph`
returned the schema-2 carrier serialization; (b) a package whose records and graph disagree
(`!eventPathUsable`) also returned the schema-2 carrier ("keep the records and drop the
graph"). Both are removed: `encode` now throws `SyncRejectException` in each case, so the
codec's only output is a usable schema-3 document. Public export funnels are exactly
`DeviceSyncService.exportPackage` and `DeviceSyncService.createExport` (asserted by the new
`ex18PublicExportPathsCannotSerializeSchemaTwo`, which enumerates the service's public
non-synthetic `*xport*` methods); both funnel into the hardened codec, and export failures
still surface as the existing user-facing `UserError` ("No export was created…"). No legacy
export path exists anywhere.

### 9.3 Finding B — unusable event paths rejected; no production legacy merge routing (implemented)

- `preview`, `importPackage` and the internal test helper `applyPlan` now call a new
  `requireEventPathUsable` gate **after** `requireSchemaThree` and **before any transaction**: a
  schema-3 package whose records and event graph disagree (filtered/reshaped carriers, dropped
  heads) is rejected with *"…records and event history disagree; it cannot be imported safely.
  Nothing was changed."* — no `withTransaction` is entered, no partial write is possible.
- The legacy `SyncMergePlanner.plan(...)` routing in `preview`/`importPackage` and the legacy
  `eventRecorder.legacy` import branch in production `importPackage` were removed. Production
  `importPackage` computes its plan with `SyncEventMerge.plan` and applies it through
  `applyPlanLocked` inside `eventRecorder.eventImport`; it does not call `applyPlan`.
  `SyncMergePlanner` has no production call sites (its references are its definition, comments,
  and unit tests).
- **Entry-point audit:** `DeviceSyncService.applyPlan` is an `internal` helper with no production
  callers. Source search finds its definition and two test calls: `DeviceSyncTest`
  `schemaOneAndTwoPackagesAreRejectedByInMemoryApisWithoutWrites` (schema-1/2 rejection) and
  `transactionFailureRollsBackAllChanges` (forced transaction rollback). It is retained only for
  those tests, accepts a caller-supplied `MergePlan`, and still uses `eventRecorder.legacy`; it is
  not the production import path and must not be used to bypass causal planning. The remaining
  production `eventRecorder.legacy` call is `resolveConflict`, whose established conflict behavior
  is unchanged. Reaching the pre-transaction rejection instead of a `MergePlan` in
  `preview`/`importPackage` proves the legacy planner was not invoked on those production paths;
  it is not a claim that every legacy recorder occurrence was removed.
- **Synthetic revision/hash audit (no decision-logic change):** re-read `SyncEventMerge.plan`
  end-to-end. Merge relations come only from `SyncEventGraph.compare` over head event IDs,
  parent edges, canonical payload bytes (`contentEqual` is a payload digest comparison —
  derivable content, not synthetic lineage) and `headStateOf`. `revision`, `baseHash`,
  `previousHash` and `ancestorHashes` appear only in `SyncConflict` row construction and skip
  metadata — storage of established conflict rules, never inputs to a schema-3 decision.
  Nothing was changed here.

### 9.4 Tests added or changed (all in run `51628960568`)

- **New:** `ex18PublicExportPathsCannotSerializeSchemaTwo` — export funnels enumerated and
  pinned; `createExport`/`exportPackage` proven schema-3; `encode` proven to reject a
  null-graph carrier, a hand-built schema-1/2 carrier, and a records/graph-disagreeing
  package (the removed fallback).
- **Reworked:** `packageWhoseGraphDisagreesWithItsRecordsFallsBackToSchemaTwo` →
  `packageWhoseGraphDisagreesWithItsRecordsIsRejectedWithoutWrites` — preview and
  importPackage both throw the same pre-transaction rejection (never a plan), workspace
  snapshot unchanged, no import record, no legacy boundary, still nothing after reopen.
- **Reworked:** `skippedRecordCanBeRetriedAfterItsDependencyArrives` — partial packages now
  carry their own source's graph heads and events (a records-only filter is exactly the
  rejected disagreement); the dependency-blocked → retry → apply behavior itself is
  unchanged and still asserted.
- **Fixture:** new test-only `legacyPackageText()` replaces 22 in-test `SyncPackageCodec.encode`
  carrier call sites (`SyncPackageTest` ×18, `SyncPackageV3Test` ×2, `DeviceSyncTest` ×1,
  plus the ex18 carrier) — the production codec can no longer produce those bytes.
- **Comment-only fixes:** stale "schema-2 fallback/planner" attributions in
  `DeviceSyncTest` and `SyncEventExportTest` corrected.
- **Unchanged:** both acceptance tests byte-for-byte untouched and passing; no test filters.

### 9.5 Finding C — repository metadata: assessed, no identity impact, deferred

**Question:** when a referenced repository has no local `Repo` row at export time, the export
emits `SyncRepoRef(repoId, "", "", "")` (empty owner/name/url), and import materialises
`Repo(userId, repoId, "", "", …, available=false)` placeholder rows. The owner/name/url wire
fields remain structurally required; their values are the part that can be empty.

**Assessment (verified in code):**
- **Stable repository identity cannot be affected.** The `repos` table's primary key is
  `(userId, id)` (`Models.kt`); `id` is the immutable GitHub repository ID. Within an account,
  `(userId, repoId)` is the stable scoped identity. Owner, name and URL are mutable display
  metadata (they even change on rename/transfer) and are not part of any identity or uniqueness
  constraint anywhere in sync.
- **Import targeting cannot be affected.** Every sync path keys by repository ID only:
  envelope scopes (`gitHubRepositoryId`), event sources, `validateEventGraphScope`
  (`repoId !in repoIds`), dependency ownership checks (`userId to repoId` pairs), and the
  placeholder lookup (`dao.repo(userId, ref.repoId)`). No name/owner-based matching exists in
  any sync path (verified by repository search).
- **Metadata alone cannot redirect application while targeting remains repository-ID-based.**
  An incoming empty owner/name does not overwrite an existing `Repo` row (import only creates the
  placeholder when no row exists); records still land strictly by `(userId, repoId)`. Any later
  GitHub metadata refresh is separate from placeholder creation.

**Disposition — deferred with no code change (as instructed):** this is a display/placeholder
quality limitation, not an identity or targeting defect. **Limitation:** a repository that is
referenced by records but was never listed locally exports blank owner/name/url, and a fresh
device imports a blank-name placeholder (`available=false`) until the next GitHub repository
refresh repopulates it. **Affected paths:** export `buildExportLocked` repository assembly;
import placeholder creation. **Risk:** LOW — no data-routing, identity, or merge impact;
worst case is a blank repository name in UI until refresh. **Recommended cleanup (not done
here):** export-side annotation or omission of refs with no local row, and/or an explicit
"metadata pending refresh" UI hint — owner/backlog decision, suited to Stage 5/6 polish.

### 9.6 CI evidence (run `51628960568`)

- URL: <https://github.com/markcollege2026-droid/Issue-and-feature-tracking-app/actions/runs/51628960568>
  — head SHA `077973f82ca1155095acadb981375f2eedf159a0`, dispatched with the **full** SHA as
  `lint_ref` (short-SHA `lint_ref` values make `actions/checkout` fail — diagnosed below).
- `Test APK (primary)`: `tests=291, failures=1, errors=0, skipped=0`.
- `Test APK (independent)`: `tests=291, failures=1, errors=0, skipped=0`.
- **The one failure on both runners is the permitted Stage 5 baseline:** `DeviceSyncRegressionTest.reconciledCategoryIdentitySurvivesRenameOnOtherDevice` — `expected:<1> but was:<2>`. Both Stage 4 acceptance tests passed (they are among the 290 previously counted tests; no other failure exists).
- `Standalone Android release lint`: **success**. `Android emulator instrumentation`:
  **success**. `OAuth broker contract tests`: **success**.
- The run overall reports `conclusion: failure` solely because the permitted baseline failure
  fails the Gradle test task — the same accepted pattern as runs `51286393338`,
  `51448668675`, `51450860408`, `51559281018`. No test filters were used.
- **Intermediate runs (transparent record, all diagnosed and fixed):** `51623286083` (`23a7ea4`,
  291-ish/4): ex18 non-void return (`InvalidTestClassError`), rejection test reading
  `deviceId` from a closed DB (`JobCancellationException`), records-only partial package
  correctly rejected by the new gate — all fixed in `d400710`; `51626150529` (`d400710`,
  291/2 + lint checkout failure): ex18 reflection over-matched synthetic bridges; independent
  runner hit the known Robolectric-fetch flake (217 download failures); lint checkout failed
  because `lint_ref` was a short SHA; `51627662603` (`20af7f1`, 291/2, **lint success** —
  full-SHA fix confirmed): suspend methods erase return types to `Object`, so the return-type
  filter matched nothing — fixed in `077973f` → green pattern above.

### 9.7 Remaining issues and assigned stage

1. **`reconciledCategoryIdentitySurvivesRenameOnOtherDevice` (`expected:<1> but was:<2>`):**
   the sole permitted failure — Stage 5 category-identity reconciliation (unchanged handoff).
2. **`SyncMergePlanner` is now production-unreachable** but retained as a unit-tested library
   (`SyncPackageTest` planner sections, `SyncPlannerRegressionTest`). Removing it and those
   tests is an owner-visible cleanup decision — **backlog, post-Stage-5**; not done in this
   round (no unrelated refactors).
3. **Blank repository metadata placeholder** (§9.5): deferred display-quality cleanup —
   Stage 5/6 backlog.
4. **Stage 5 pre-note (audit observation, not a defect today):** `fromEventGraph` deduplicates
   envelopes by `logicalId`; a future reconciliation-produced package in which one logical
   carries heads from two different sources could decode to a package whose envelope sources
   disagree with its head sources, which the new gate would then reject. Stage 4 never
   produces such packages. **Stage 5 must verify this interaction** when identity
   reconciliation lands.
5. **Lint `lint_ref` input requires a full 40-character SHA** (short SHAs fail
   `actions/checkout`); worth a workflow-guard note for future dispatches.

---

*This record documents decisions and verified state only. It does not grant permission for any
work in §5, and it does not begin Stage 5.*
