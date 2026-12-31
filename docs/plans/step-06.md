# Step 6 — Canonical receipts, idempotent retry, and a backend-neutral transport port

**Status:** planned; starts only after [Step 5](step-05.md) is accepted.  
**Shared decisions:** [00-audit-and-decisions.md](00-audit-and-decisions.md), especially `PD-05`, `PD-11`–`PD-14`, and `PD-17`.  
**Program context:** [01-main-plan.md](01-main-plan.md).

## 1. Goal and the outcome that defines “done”

Make schema-3 package completion account-scoped, digest-bound, idempotent, and recoverable without introducing partial workspace application. Add a small remote transport interface and an in-memory implementation that proves a future backend can feed the existing codec/preview/import path without changing offline merge semantics.

Step 6 is done when:

1. `sync_import_receipts` is the canonical ledger for new successful schema-3 imports, keyed by `(userId, packageId)` and bound to the SHA-256 digest of the complete canonical package bytes.
2. Same account/package/digest replay is a no-op; same package ID with different digest is rejected; legacy digestless observations are explicitly `UNVERIFIABLE`, never treated as byte equality or overwritten.
3. Dependency- and identity-review retries do not duplicate events, decisions, proposals, conflicts, links, deletions, workspace rows, or receipts. No blocked/review-only/failed package is marked `APPLIED`.
4. Preview remains read-only and exact material-plan comparison includes identity effects, receipt duplicate state, tokens, and frontiers. Any material change returns `SyncPreviewChangedException` and requires fresh confirmation.
5. `SyncRemoteTransport` and `InMemorySyncRemoteTransport` pass contract tests for idempotent push, bounded opaque-cursor pull, digest integrity, and failure behavior. Remote packages use the same preview/import methods and are never auto-applied without confirmation.
6. Room stays v8, package schema stays 3, and Step 5 identity/reconciliation behavior and all acceptance regressions remain intact.
7. There is no Firebase code, production network sync, auth in the sync engine, partial workspace import, multipart, pruning, compaction, or capacity-limit change.
8. Existing SAF/file export/import remains supported and unchanged. It does not implement `SyncRemoteTransport`; file and future remote delivery converge on the same canonical codec, preview, confirmation, merge, and receipt path without competing transfer services.

## 2. Inputs and dependencies

### Must be finished first

- The Step 5 worker report shows the three acceptance regressions and identity suites passing, with proposal/decision/projection/reopen evidence.
- `MergePlan.identity` is part of exact preview comparison; review-only imports persist proposals without a successful import outcome.
- Export produces complete canonical schema-3 packages, including identity decisions and multi-source history, or fails safely.
- `SyncEventIngest`, conflict/proposal persistence, and import apply are idempotent and transactional.

### Existing behavior to reuse, not rebuild

- `SyncEventDao.recordReceipt` and `ReceiptRecordResult` already provide atomic `INSERTED`, `ALREADY_RECORDED`, `DIGEST_MISMATCH`, and `UNVERIFIABLE` identity checks. It never overwrites an existing receipt.
- `SyncPackageCodec.encode` produces the complete canonical schema-3 representation; production has no schema-2 fallback.
- `SyncPreviewChangedException`, preview tokens/frontiers, and `MergePlan` value equality already bind confirmation.
- Dependency-blocked packages are already retryable without workspace writes; Stage 4 `skippedRecordCanBeRetriedAfterItsDependencyArrives` must remain meaningful.
- `SyncCapacityMeasurementTest` and the full-history/fail-safe errors already cover approved capacity policy.

### Worker baseline duties

Record live branch/HEAD, read the Step 5 report, inspect `DeviceSync.kt` receipt/import call sites after Step 5, and reconcile any intervening commits. Do not reset to the audited SHA and do not start Step 7 UI work.

## 3. Locked decisions the worker must not change without flagging them

1. **Canonical ledger:** new schema-3 completion/dedup decisions use `sync_import_receipts`. `sync_imports` is legacy/derived audit data only (`PD-11`).
2. **Digest:** lowercase SHA-256 over the UTF-8 bytes of `SyncPackageCodec.encode(pkg)`, which includes the complete graph, repositories, records/tombstones, heads, boundaries, and reconciliations. A package ID alone is not content identity.
3. **Success only:** `ReceiptStatus.APPLIED` means every required package effect completed. Rejected, dependency-blocked, review-only, stale-preview, failed, and duplicate-with-unverifiable-legacy outcomes do not acquire an `APPLIED` receipt.
4. **No destructive receipt transition:** existing digestless/malformed receipts are preserved and reported `UNVERIFIABLE`; do not replace them with a new digest merely because a file arrived.
5. **Account isolation:** an old global `sync_imports` key belonging to another account does not block this account’s canonical receipt. It also must not be overwritten.
6. **Atomicity:** receipt, compatibility audit (when possible), workspace, events, identity, conflicts, frontiers/seals, and `sync_state` commit together for a new import. Duplicate preview/import remains read-only.
7. **No partial apply:** this step does not add per-record terminal/pending dispositions or partial package completion (`PD-12`).
8. **Preview:** retain exact `MergePlan` equality and `SyncPreviewChangedException`; do not replace it with a count or incomplete hash (`PD-14`).
9. **Transport:** adapters transport opaque canonical packages only. They do not merge, authenticate a GitHub principal, choose conflicts, or supply causal order.
10. **Explicit confirmation:** pulling or previewing remote data never applies it automatically. There is no scheduler/background sync in this step.
11. **Schema/capacity:** Room v8, wire schema 3, full-history limits and fail-safe refusal remain unchanged.
12. **Trust:** package/receipt digests are integrity/idempotency checks, not sender authentication or proof of delivery.

A demonstrated need to break one of these must be flagged with code references and alternatives in the worker report. Do not silently introduce Room v9, a pending-but-complete status, or backend-specific merge behavior.

## 4. Receipt design

### 4.1 `SyncReceiptLedger`

Create `SyncReceiptLedger.kt`, Room-bound but transport-agnostic, owned by `DeviceSyncService`.

Required API concepts:

- `packageDigest(pkg: SyncPackage): String` — pure canonical encoding + SHA-256 helper, callable without a transaction.
- `inspectLocked(pkg, targetUserId): ReceiptInspection` — read-only check inside preview/import’s consistent snapshot.
- `recordAppliedLocked(pkg, targetUserId, summary, at): ReceiptWriteResult` — writes the canonical receipt and allowed compatibility audit inside the import transaction.
- `receiptsForUser(userId)` / details decoding — account-scoped status and known-device support.
- `ReceiptInspection`: `NEW`, `DUPLICATE`, `DIGEST_MISMATCH`, or `UNVERIFIABLE`, with the observed digest/status/details for diagnostics.
- `ReceiptStatus.APPLIED` stored as stable lowercase `applied` in the existing `status` column. No `pending`, `partial`, or `complete-with-problems` status is added.

`ReceiptDetailsV1` is strict serializable JSON in the existing `details` column:

- `version = 1`;
- `sourceDeviceId`;
- `schemaVersion = 3`;
- the same material `ImportSummary` counts written by the apply path;
- `legacyAudit` = `written`, `already-present`, or `skipped-cross-account-key`;
- no credentials, payloads, notes, tokens, or backend-specific fields.

Reject malformed details when they are needed to establish receipt identity/status. UI known-device aggregation may omit an unreadable details row but must not turn it into a verified duplicate.

### 4.2 Inspection order

Within the same consistent transaction used for planning:

1. Compute the expected package digest.
2. Read canonical `(targetUserId, packageId)`:
   - `APPLIED` + same nonblank digest + valid applied details → `DUPLICATE`;
   - same key + different digest → `DIGEST_MISMATCH`;
   - null/blank digest, unknown status, or malformed required details → `UNVERIFIABLE`;
   - absent → continue.
3. Read legacy `sync_imports` by global package ID:
   - absent → `NEW`;
   - same account with one strict `digest=<64 lowercase hex>` marker in its summary: equal digest → `DUPLICATE`; different digest → `DIGEST_MISMATCH`;
   - same account without a verified digest → `UNVERIFIABLE`;
   - another account → irrelevant to this account’s canonical identity; continue as `NEW`, while remembering that no legacy audit row may be written for this account/package key.
4. `DIGEST_MISMATCH` and `UNVERIFIABLE` throw a clear `SyncRejectException` before planning/workspace writes. `DUPLICATE` produces the existing duplicate plan/summary with no writes, including no “helpful” receipt backfill during preview or duplicate import.

`LocalSyncState.importedPackageIds` supplied to `SyncEventMerge` must represent verified canonical and same-account legacy applied IDs for the target account only. Do not simply union every old global package ID across accounts.

### 4.3 Recording a new applied import

After every required import effect succeeds, but before committing the same transaction:

1. Determine `legacyAudit` disposition. If the old key is absent, write the existing `SyncImport` compatibility row with the digest marker. If a same-account identical audit row already exists, preserve it. If it belongs to another account, skip only that derived row and record `skipped-cross-account-key`; never overwrite it.
2. Build strict `ReceiptDetailsV1` and call `SyncEventDao.recordReceipt` with `(targetUserId, packageId)`, expected digest, `applied`, details, and timestamp.
3. Require `INSERTED`. `ALREADY_RECORDED` here indicates planning/apply divergence and must roll back rather than apply twice; `DIGEST_MISMATCH`/`UNVERIFIABLE` also roll back.
4. Update `sync_state` last-import fields in that transaction. Duplicate imports do not move last-import time.
5. `exchangeStatus.knownDeviceIds` is the union of same-account legacy source IDs and valid `ReceiptDetailsV1.sourceDeviceId` values, deduplicated. The canonical receipt determines package completion even when legacy audit was skipped.

This preserves current history/UI for ordinary package IDs while correctly allowing two accounts to apply different packages that happen to reuse a package ID. The old table is not a second authority.

### 4.4 Retry and preview integration

- Call `inspectLocked` from both preview and import before planning; preview writes nothing.
- Recompute inspection, plan, identity effects, tokens, and frontiers inside the confirmation transaction. Compare the complete `MergePlan` with `expectedPlan` before ingest/apply.
- A dependency-blocked plan returns `blocked = true` with no applied receipt/audit. After the dependency arrives, the same package is planned again; already ingested identical events are no-ops.
- A Step 5 review-only outcome retains proposals/conflicts but no applied receipt/audit. After rejection/rename or accepted reconciliation, a retry can complete once and record one receipt.
- A successful package with open ordinary conflicts is still `APPLIED`: preserving a conflict is its designed terminal effect. An unresolved identity/dependency `reviewOnly`/blocked package is not applied.
- Duplicate packages do not ingest again, create new conflict/proposal rows, advance seals, update last-import time, or write receipts.
- A new package ID carrying already known events is not a duplicate package, but ingest/merge effects remain idempotent and its final receipt reflects the actual no-op/skipped summary.

## 5. Remote transport port

### 5.1 Interface and models

Create `SyncRemoteTransport.kt` with no Android, Room, Firebase, auth, or third-party backend imports:

- `SyncRemoteScope(val gitHubUserId: Long)` — data scope only, not an authenticated principal.
- `RemoteSyncPackage` — `packageId`, `packageDigest`, and canonical bytes, with defensive copying or an immutable byte representation so value comparison cannot be fooled by mutable arrays.
- `RemoteSyncPage` — bounded `packages` list and opaque `nextCursor: String?`.
- `SyncRemoteTransport.push(scope, package)` and `pull(scope, cursor, limit)`.
- `SyncTransportException` for transport/cursor/digest contract failures; it is distinct from `SyncRejectException` merge/validation failures.

Contract:

- `push` is idempotent only for identical scope/package ID/digest/bytes. Same key with different digest or bytes is rejected, never overwritten.
- `pull` uses stable adapter-defined order and opaque cursors; no timestamp is interpreted by sync. Limit is bounded (default 50, maximum 100), invalid cursors/limits fail closed, and a page contains no duplicate package IDs.
- Transport does not decode, edit, compress lossily, split, or merge a package. Each package remains subject to the 16 MiB codec limit; page size is not a way around event/edge/graph budgets.
- No token, credential, base URL, LAN address, Firebase type, server timestamp, or backend document ID enters these models.

### 5.2 Relationship to existing file synchronization — no file adapter

The current repository already has a complete manual file workflow. Preserve it rather than wrapping it in a second abstraction:

- **Export:** `DeviceSyncService.createExport` produces `ExportedSyncPackage` with canonical JSON. `LedgerViewModel.createDeviceExport` returns it, and `SyncUi` writes those bytes through Android’s Storage Access Framework or shares them by intent.
- **Import:** `SyncUi.readLimited` obtains bytes from the user-selected document; `LedgerViewModel.prepareDeviceImport` calls `SyncPackageCodec.decodeBytes` and `DeviceSyncService.preview`; `confirmDeviceImport` calls `importPackage` with the exact expected plan. Step 6 receipts are integrated into that same import transaction.

`SyncRemoteTransport` is an **additive future-remote port**, not a replacement for or generalization of these Android UI operations. Do **not** create `FileSyncRemoteTransport`, adapt content URIs/SAF intents into remote cursors, or route local files through `push`/`pull`. That would add lifecycle mismatches and a second transfer path without improving correctness.

The shared seam is canonical bytes plus the existing services:

- File delivery: `createExport` → SAF/share; SAF bytes → `decodeBytes` → `preview` → explicit confirmation → `importPackage` → receipt.
- Future remote delivery: canonical bytes → `SyncRemoteTransport.push`; `pull` → remote metadata/digest verification → the same `decodeBytes` → `preview` → explicit confirmation → `importPackage` → receipt.

Only the delivery mechanism differs. Room remains authoritative, and no transport implements merge, identity reconciliation, or conflict resolution.

### 5.3 Existing-engine integration

Add transport-independent methods on `DeviceSyncService` (or a small `SyncRemoteExchange` delegate if keeping the service within its current size requires it; use one name consistently in the report):

- `previewRemotePackage(remote, targetUserId)`;
- `importRemotePackage(remote, targetUserId, expectedPlan)`.

Both methods:

1. verify remote account scope equals `targetUserId`;
2. recompute SHA-256 over remote bytes and require equality with `remote.packageDigest`;
3. decode through `SyncPackageCodec.decodeBytes`;
4. require decoded `packageId == remote.packageId` and the ledger’s canonical digest to match;
5. call the exact existing `preview`/`importPackage` path, including explicit expected-plan comparison.

There is no `syncNow`, automatic push, background worker, or production Hilt network binding. Manual file export/import remains unchanged and fully offline.

### 5.4 In-memory implementation

Create `InMemorySyncRemoteTransport` under `app/src/test/java/dev/repositorytracker/` with:

- isolated maps per `SyncRemoteScope`;
- defensive byte copies;
- insertion-sequence cursors opaque to callers;
- same-package idempotency and mutation rejection;
- deterministic bounded pagination;
- injectable failures for push, pull, invalid cursor, and corrupted returned bytes;
- no persistence claim, Android dependency, network, or production service registration.

Contract tests use real exported packages and independent Room databases to prove that transport delivery reaches the same preview/import/receipt behavior. The fake is a test adapter, not a claim that remote synchronization has shipped.

## 6. Ordered worker tasks

1. **Verify Step 5 handoff.** Record its report/commit and run the three acceptance tests plus `DeviceSyncIdentityTest` before editing. Capture current import/receipt call sites and baseline test totals.
2. **Add receipt models and digest helper.** Create `SyncReceiptLedger.kt`, `ReceiptDetailsV1`, `ReceiptInspection`, and `ReceiptStatus.APPLIED`; add scoped DAO receipt-list queries only. Do not alter entities/migrations.
3. **Implement read-only inspection.** Route preview/import through canonical-then-legacy inspection, including cross-account old keys and strict digest parsing. Supply verified account-scoped completed IDs to local planning state.
4. **Integrate applied receipt writes.** Move the current old-import bookkeeping out of a competing standalone path and into `recordAppliedLocked` at the end of the import transaction. Preserve old audit where allowed and `sync_state` semantics.
5. **Update status readers.** Make known-device/history readers understand canonical details plus legacy rows without declaring malformed details verified. Keep current UI text truthful when audit is skipped.
6. **Pin retry and atomicity.** Add dependency/identity retry, duplicate, same-ID/different-digest, null-digest, cross-account, and receipt fault-injection tests before any transport task.
7. **Confirm preview binding.** Ensure receipt duplicate state and all Step 5 identity material participate in exact plan comparison; add changed-identity/receipt preview tests. Do not add a second preview digest.
8. **Define the remote port without adapting files.** Add `SyncRemoteTransport.kt` and remote decode/preview/import digest verification. Leave the existing SAF/file flow in `SyncUi`/`LedgerViewModel` unchanged; add no `FileSyncRemoteTransport`, URI cursor, UI scheduler, Firebase, credentials, or automatic apply.
9. **Build the fake and parity tests.** Implement `InMemorySyncRemoteTransport`, pagination/failure injection, and real-package simulated two-device tests. Prove pull alone changes no Room state and that file-delivered bytes and fake-remote-delivered copies of the same bytes produce the same preview/import/receipt behavior.
10. **Update current receipt/transport documentation.** Revise the current sections of `docs/device-sync.md` and `docs/sync-event-persistence.md`; label the in-memory adapter as test-only and leave the obsolete Firebase narrative for the Step 8 consolidated correction unless a line touched here is directly misleading.
11. **Run all gates.** Execute focused suites, full host tests/lint, relevant instrumentation, and exact-SHA Actions. Collect every failure and do not filter the permitted Stage 5 test—there should no longer be a permitted failure.
12. **Write the report.** Create `docs/plans/reports/step-06-report.md` with the evidence in §12 and a clear Step 7 handoff.

## 7. Files, modules, and interfaces

### New production files

- `app/src/main/java/dev/repositorytracker/SyncReceiptLedger.kt`
  - `SyncReceiptLedger`, `ReceiptInspection`, `ReceiptWriteResult`, `ReceiptStatus`, `ReceiptDetailsV1`.
  - Uses `SyncEventDao`; no UI, network, credentials, or backend types.
- `app/src/main/java/dev/repositorytracker/SyncRemoteTransport.kt`
  - `SyncRemoteScope`, `RemoteSyncPackage`, `RemoteSyncPage`, `SyncRemoteTransport`, `SyncTransportException`.
  - Pure transport values/contracts only.

### Existing production files

- `SyncEventModels.kt`: scoped receipt list/details queries only; existing `recordReceipt` non-overwrite semantics retained.
- `DeviceSync.kt`: receipt inspection/write integration, duplicate/known-device behavior, remote package verification methods.
- `SyncEventMerge.kt` / `SyncMerge.kt`: only the completed-package input naming/loading needed for account-scoped duplicate planning; no causal rule changes.
- `LedgerViewModel.kt`: only if existing import summary/status text must distinguish unverifiable receipts or remote previews; no remote auto-sync UI.
- `SyncUi.kt`: no required redesign; any touched text remains honest about duplicates, saves, shares, and trust.

### New tests

- `app/src/test/java/dev/repositorytracker/SyncReceiptLedgerTest.kt`
- `app/src/test/java/dev/repositorytracker/SyncRemoteTransportContractTest.kt`
- `app/src/test/java/dev/repositorytracker/InMemorySyncRemoteTransport.kt`

### Existing tests to extend

`DeviceSyncTest.kt`, `DeviceSyncIdentityTest.kt`, `DeviceSyncRegressionTest.kt` only for new supplementary tests (the three acceptance methods remain unchanged), `SyncEventDatabaseTest.kt`, `SyncCapacityMeasurementTest.kt` only to retain approved limits, and `WorkspacePersistenceTest.kt` where import status affects reopen assertions.

### Documentation/report

`docs/device-sync.md`, `docs/sync-event-persistence.md`, `docs/plans/reports/step-06-report.md`.

## 8. Data and schema changes

**Room:** no schema change; version remains 8. Use existing receipt columns and DAO queries.

**Receipt rows:** new canonical rows have nonblank digest, `status = applied`, strict versioned details, and `(userId, packageId)` identity. Existing rows, including null digests, are never overwritten.

**Legacy imports:** retained unchanged. A new derived row is optional only in the allowed cases in §4.3; its absence for a cross-account key is recorded in canonical details and is not data loss.

**Remote data:** no Room entity. Remote pages/cursors are ephemeral transport values. Canonical package bytes remain the only synchronization payload.

**Wire:** package schema remains 3; no transport metadata is added to packages. Package/receipt digests do not become event IDs or causal versions.

## 9. Edge cases and failure modes

| Case | Required behavior |
|---|---|
| Same account/package/digest imported repeatedly | Duplicate no-op; no new receipt/audit/status/workspace/event/conflict/proposal writes. |
| Same package ID/different digest | Reject before workspace writes; preserve original receipt/audit. |
| Same package ID in two accounts | Independent canonical receipts; never overwrite the other account’s old audit row. |
| Existing canonical null digest or unknown status/details | `UNVERIFIABLE`; reject conservatively and preserve the row. |
| Existing legacy digestless row | `UNVERIFIABLE`; not proof of identical bytes and not silently upgraded. |
| Old row belongs to another account | Irrelevant to target canonical dedup; do not overwrite or copy its audit data. |
| Dependency missing, then supplied | Blocked first attempt has no applied receipt; retry applies once with no duplicate history/effects. |
| Identity proposal pending | Review evidence persists without applied receipt; reconcile/keep-separate retry follows Step 5 semantics. |
| Ordinary open conflicts after successful import | Package may be `APPLIED` because conflict persistence is complete; conflict count remains visible. |
| Preview changes before confirmation | Updated plan returned; original confirmation cannot apply; no receipt from failed confirmation. |
| Duplicate preview | Read-only; no backfill, timestamp, or status change. |
| New package ID, known events | Package may get its own receipt, but events/conflicts/decisions remain idempotent. |
| Crash before/after receipt write | Whole transaction rolls back or commits; no applied receipt with missing workspace effects or vice versa. |
| Legacy audit write impossible due other-account key | Canonical import can proceed with explicit `skipped-cross-account-key`; old row untouched. |
| Remote metadata digest does not match bytes/decoded package | Reject before preview/import writes. |
| Pull with no confirmation | No Room mutation whatsoever. |
| Interrupted remote page/download | No import; retry same page/cursor. Transport failure is not a merge conflict. |
| Remote same ID/different bytes | Adapter and service both fail closed; neither overwrites prior package/receipt. |
| Offline for a long time | Opaque cursor/order does not establish causality; graph merge handles delayed packages normally. |
| Page contains over-limit package | That package is rejected by codec; no truncation/splitting. Other packages are not auto-applied. |
| Storage full during receipt/workspace commit | Rollback and actionable error; retry remains possible. |

## 10. Tests to write and run

### 10.1 `SyncReceiptLedgerTest`

1. `canonicalReceiptIsBoundToCompleteSchemaThreeBytes` — changing repository metadata, an event parent, head, or reconciliation changes the digest.
2. `samePackageIdAndDigestIsDuplicateWithoutWrites` — preview and import reopen snapshots identical.
3. `samePackageIdDifferentDigestIsRejectedWithoutOverwritingReceipt`.
4. `twoAccountsCanApplySamePackageIdIndependently` — two canonical receipts and old audit preserved/skipped as specified.
5. `legacyDigestlessSameAccountImportIsUnverifiable` — no overwrite or workspace mutation.
6. `legacyDifferentAccountPackageIdDoesNotBlockCanonicalImport`.
7. `malformedCanonicalDetailsCannotProveDuplicate`.
8. `dependencyBlockedPackageHasNoAppliedReceiptAndRetryIsIdempotent`.
9. `identityReviewOnlyPackageHasNoAppliedReceiptUntilDecisionRetry`.
10. `receiptFaultInjectionRollsBackWorkspaceIdentityConflictsFrontiersAndState` — inject at canonical and compatibility writes.
11. `duplicateDoesNotAdvanceLastImportOrKnownDeviceHistory`.
12. `newPackageIdWithKnownEventsDoesNotDuplicateEventsOrConflicts`.
13. `identityKeepSeparateRetryHasOneAppliedReceiptAndNoReconcileDecision`.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.SyncReceiptLedgerTest'
```

### 10.2 `SyncRemoteTransportContractTest`

1. `pushIsIdempotentOnlyForIdenticalScopeIdDigestAndBytes`.
2. `pushRejectsSameIdWithDifferentDigestOrBytesWithoutOverwrite`.
3. `pullPaginatesWithOpaqueCursorAndNoDuplicates`.
4. `invalidCursorLimitAndInjectedTransportFailuresFailClosed`.
5. `remotePreviewUsesRealCodecAndDoesNotWriteRoom`.
6. `remoteDigestOrPackageIdMismatchIsRejectedBeforePreview`.
7. `remoteImportRequiresTheExactPreviewAndWritesOneCanonicalReceipt`.
8. `remoteChangedPreviewRequiresFreshConfirmation`.
9. `remoteIdentityDecisionRoundTripUsesExistingProjectionRules`.
10. `pullWithoutConfirmationChangesNothing`.
11. `fileAndInMemoryRemoteDeliveryUseTheSameCodecPreviewConfirmationAndReceiptPath` — deliver identical canonical bytes through the existing file-byte entry point and the fake remote entry point to independent databases, compare material previews and persisted import/receipt results, and assert that no file adapter or alternate merge path exists.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.SyncRemoteTransportContractTest'
```

### 10.3 Existing sync/reopen/acceptance suites

Extend `DeviceSyncTest.changedPreviewRequiresAnotherConfirmation` coverage to identity/receipt material without weakening it. Extend `SyncEventDatabaseTest` for canonical details/null-digest preservation, not a new migration. Keep `SyncCapacityMeasurementTest` at the existing limits.

```sh
./gradlew --no-daemon :app:testReleaseUnitTest \
  --tests 'dev.repositorytracker.DeviceSyncRegressionTest' \
  --tests 'dev.repositorytracker.DeviceSyncIdentityTest' \
  --tests 'dev.repositorytracker.DeviceSyncTest' \
  --tests 'dev.repositorytracker.SyncEventDatabaseTest' \
  --tests 'dev.repositorytracker.WorkspacePersistenceTest' \
  --tests 'dev.repositorytracker.SyncCapacityMeasurementTest'
```

### 10.4 Full host, instrumentation, and Actions

```sh
./gradlew --no-daemon --continue :app:testReleaseUnitTest :app:lintRelease
```

With the supported emulator/device environment:

```sh
./gradlew --no-daemon :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.repositorytracker.SyncMigrationInstrumentationTest
```

Run **Android local test APK** at the exact pushed full candidate SHA and record every job. There is no permitted red acceptance test in Step 6. If a test cannot run, report it as unrun and do not claim completion.

## 11. Acceptance criteria for the overseer

Mark each `pass`, `fail`, or `cannot verify by reading`; do not execute anything.

1. `SyncReceiptLedger.kt` exposes canonical digest, inspection, and applied-recording behavior and contains no network/auth/backend dependency.
2. Canonical package digest covers the complete schema-3 encoding, including identity decisions, not just record payloads or package ID.
3. New schema-3 completion/dedup uses `(userId, packageId)` in `sync_import_receipts`; no code treats old global `sync_imports` as an equally authoritative ledger.
4. Same-ID/same-digest, same-ID/different-digest, null-digest, malformed-details, and cross-account legacy branches are explicit and covered by named tests.
5. Existing null-digest or legacy rows are never overwritten to manufacture verifiability.
6. `ReceiptDetailsV1` is strict, versioned, contains no payloads/credentials, and records legacy-audit disposition.
7. Blocked, review-only, rejected, stale-preview, and failed paths contain no `APPLIED` receipt write.
8. Successful import writes receipt, allowed audit, workspace/event/identity/frontier effects, and `sync_state` in one transaction; fault tests cover both receipt-related write points.
9. Duplicate preview/import has no backfill or timestamp/status writes and is supported by reopen assertions.
10. Exact `MergePlan` comparison still covers identity effects, tokens/frontiers, and duplicate state; no second incomplete preview fingerprint was introduced.
11. Dependency and identity retry tests prove no duplicate events, proposals, decisions, conflicts, links, deletions, or receipts.
12. `SyncRemoteTransport.kt` has only backend-neutral package/page/cursor/scope types and no Android, Room, Firebase, token, URL, or server-clock dependency.
13. `InMemorySyncRemoteTransport` implements idempotency, mutation rejection, defensive bytes, bounded opaque-cursor pagination, and failure injection.
14. Remote preview/import recompute byte digest, decode with the production codec, verify package ID/canonical digest, and call the same existing preview/import path.
15. No code automatically applies a pulled package, schedules background sync, or registers a production remote service.
16. Room remains v8, wire schema remains 3, and no capacity/multipart/pruning/compaction/limit change appears in the diff.
17. The three acceptance methods remain unchanged and the report shows them passing, along with Step 5 identity tests.
18. All tests named in §10 exist and the report gives actual commands, counts, failures/errors/skips, and output.
19. The exact-SHA Actions report includes both test runners, lint, instrumentation, OAuth, schema/artifact results; missing jobs are marked unverified.
20. Existing SAF/file export/import remains on `createExport`/`decodeBytes`/`preview`/`importPackage`, no `FileSyncRemoteTransport` or URI-cursor adapter was added, and the file-versus-fake-remote parity test proves the same preview/confirmation/import/receipt path.
21. `docs/plans/reports/step-06-report.md` documents no-migration status, receipt authority, remote limitations, remaining risks, and Step 7 readiness.

## 12. Worker completion report checklist

Create `docs/plans/reports/step-06-report.md` with:

- [ ] Starting/final SHA, branch, Step 5 report commit reviewed, and all changed files.
- [ ] `Room = 8`, `wire = 3`, `migration = none`, `partial import = none`, `capacity change = none`.
- [ ] Exact digest definition and canonical-then-legacy inspection table as implemented.
- [ ] One two-account/same-package-ID test explanation showing both receipts and the untouched/skipped legacy audit behavior.
- [ ] One blocked/review-only retry timeline showing no applied receipt before completion and exactly one afterward.
- [ ] Final `SyncRemoteTransport` signatures and a statement that the only implementation is test-only/in-memory.
- [ ] Confirmation that the existing SAF/file workflow is unchanged and does not implement the remote interface, plus actual file-versus-fake-remote parity-test output.
- [ ] Proof that remote pull alone wrote nothing and remote import used the same expected-plan confirmation.
- [ ] Every exact command, exit status, counts, failures/errors/skips, and relevant output; list anything not run.
- [ ] Three unchanged acceptance test results and full Step 5 identity result.
- [ ] Fault-injection points and rollback/reopen evidence.
- [ ] Actions URL/SHA and per-job results, including schema/artifacts and no skipped required tests.
- [ ] Any modified existing tests with rationale and confirmation that no assertion was weakened.
- [ ] Remaining limitations: no auth/signatures, no production remote adapter, no delivery guarantee, no background sync, no capacity redesign.
- [ ] Step 7 readiness and handoff notes.

## 13. Risks and open questions

- **Two-table history:** compatibility audit can be mistaken for authority. Mitigation: canonical inspection order, explicit details disposition, and cross-account tests.
- **Legacy ambiguity:** old summary digest parsing must be strict. Mitigation: one versioned reader; unknown/malformed is unverifiable, never guessed.
- **Duplicate backfill temptation:** writing a receipt during duplicate preview would violate read-only preview and “nothing changed.” The plan forbids it.
- **Transport scope creep:** an interface can turn into premature background sync or an unnecessary SAF wrapper. Mitigation: no scheduler, production adapter, credentials, auto-apply, `FileSyncRemoteTransport`, or URI cursors; file and fake-remote parity is tested at the existing codec/service seam.
- **Capacity confusion:** paging does not solve graph limits. Existing fail-safe behavior remains; real-workspace capacity is an owner question in [99-open-questions.md](99-open-questions.md).
- No owner decision is needed for the default receipt/transport implementation.

## 14. Cloud-readiness note

This is the cheap cloud-boundary step. A future Firebase or other backend adapter can implement `SyncRemoteTransport` using backend-native storage and opaque cursors while the app retains the same canonical bytes, graph planner, explicit preview, conflict resolver, identity decisions, and receipt checks. Authentication/principal authorization must be performed outside this interface by the future application integration. Package IDs/digests make uploads and receipts idempotent; event IDs/parents—not backend order or timestamps—remain causal truth. No Firebase implementation or network availability assumption is introduced now.

## 15. Hand-off to Step 7

Step 7 can assume:

- canonical applied/duplicate/unverifiable outcomes are available through `SyncReceiptLedger`;
- review-only/proposal and ordinary conflict outcomes have truthful persisted status;
- remote and file packages share the same preview/confirmation path, with no automatic remote apply;
- identity proposals/decisions and material plans are stable inputs for review UI;
- no Room or wire migration is available for UX bookkeeping; use existing rows and honest text;
- full sync and acceptance suites must remain green while presentation changes.

Step 7 must not change receipt authority, introduce remote auto-apply, or use UI recovery to bypass event/projection/receipt transactions.
