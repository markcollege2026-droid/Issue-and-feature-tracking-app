# Step 8 — System hardening, automated verification, and release gate

**Status:** planned; starts only after [Step 7](step-07.md) is accepted.  
**Shared decisions:** [00-audit-and-decisions.md](00-audit-and-decisions.md).  
**Program context:** [01-main-plan.md](01-main-plan.md).  
**Owner-dependent release inputs:** [99-open-questions.md](99-open-questions.md).

## 1. Goal and the outcome that defines “done”

Demonstrate that the complete offline synchronization system—not only individual planners—preserves user data and converges under delayed, duplicated, interrupted, long-offline, and adversarial inputs, then make an evidence-based release/no-release decision.

Step 8 is done only when:

1. Steps 5–7 reports are complete and all their required evidence is present at the candidate ancestry.
2. The three unchanged acceptance regressions, expanded graph/identity/receipt/recovery suites, deterministic property/permutation tests, migration/rollback/schema checks, non-sync regressions, host lint, and Android instrumentation pass without filters or required-test skips.
3. The **Android local test APK** workflow runs at the exact candidate SHA on the designated current `arena` branch, its push trigger actually targets that branch, and all required jobs pass. No “permitted baseline failure” remains.
4. Both APK variants and checked-in Room schemas are verified; automated update/data-preservation and non-sync GitHub/AppLock journeys are covered.
5. Simulated two-/three-device synchronization, persisted-state/reopen, migration, fault-injection, retry, Robolectric, and emulator evidence is complete at the candidate SHA. Manual physical-device checks are optional post-completion supplements and are not required for acceptance or release readiness.
6. Documentation accurately distinguishes current behavior from historical records, reconstructed migrations from authentic archives, checksums from authentication, share/upload from delivery, and sync from backup. The future cloud boundary describes schema-3 graphs and `SyncRemoteTransport`, not the obsolete `SyncMergePlanner` route.
7. The final report gives an explicit **GO** or **NO-GO**. Missing, unrun, mismatched-SHA, or red required automated evidence means NO-GO; missing optional physical-device evidence never affects the verdict.

No Firebase/backend implementation is part of completion. A production public release additionally requires the owner decisions in [99-open-questions.md](99-open-questions.md); the default deliverable is a verified test candidate, not a production publication.

## 2. Inputs and dependencies

### Must be finished first

- Step 5: portable category decisions, projections, continuations, three-device identity convergence, and unchanged regression evidence.
- Step 6: canonical account-scoped receipts, idempotent retries, strict legacy ambiguity handling, and transport contract tests.
- Step 7: complete review/deletion UI, causal recovery, accessibility, and truthful save/share behavior.
- Steps 1–4 locked behavior remains intact: Room v8 additive migrations, schema-3-only exchange, immutable events/parents, bounded graphs, atomic imports, full-history/fail-safe capacity, no production hash-planner route.

### Candidate discipline

- Work only on the owner-designated current `arena` branch; verify its live HEAD and preserve later work/untracked files. Never reset to the audit SHA or modify `main`.
- Freeze one exact candidate SHA for the final evidence set. Any later code/test/schema/workflow change creates a new candidate and requires rerunning the affected gates plus the full final host/CI gate.
- Do not blanket-stage, delete, clean, stash, or overwrite unrelated user work. Do not weaken a test to obtain GO.
- Distinguish worker-executed automated results, CI results, optional owner/physical observations, and planner/overseer reading results in every report. Only the first two categories and required automated evidence control the release verdict.

## 3. Locked decisions the worker must not change without flagging them

1. **Acceptance tests:** the three methods in `PD-17` remain unchanged and unskipped. No test filter excludes a known failure.
2. **Offline first:** every product flow works without connectivity; transport is optional and explicit. No Firebase code/config is added.
3. **Identity/causality:** source/logical/projection distinction, immutable event IDs/parents, unknown-history conservatism, and no timestamp/revision/device/backend-order tie-break remain locked.
4. **Compatibility/capacity:** schema 3 only, no legacy export, no silent downgrade, full history, existing limits, no multipart/compaction/pruning unless separately owner-approved.
5. **Database:** Room v8 with no destructive fallback. A newly discovered structural flaw requires a flagged owner decision, not an incidental migration in the hardening step.
6. **Atomicity/receipts:** no applied receipt for failed/blocked/review-only work; no partial workspace import; duplicate processing is idempotent.
7. **Security/trust:** no credentials in packages, no checksum-as-signature claim, no production meaning for the public test key, no exactly-once GitHub publication claim.
8. **Evidence:** no authentic-fixture, physical-device, delivery, or test-pass claim without corresponding evidence. The overseer cannot execute or observe the system. Physical-device observations are optional and non-blocking; their absence is not a failed criterion.
9. **Existing app:** preserve Repo Ledger UI/navigation, GitHub auth/refresh/publication behavior, AppLock marker, signing separation, and planner/service boundaries.
10. **README:** do not rewrite existing content. If the proposed plans block is added, add only the block in [audit §8](00-audit-and-decisions.md#8-proposed-readme-addition-only).

## 4. Required verification matrix

### 4.1 Source and architecture audit

Before final tests, verify and cite source paths in the report:

- `TrackerDatabase` is version 8, all migrations through v8 are registered, no destructive fallback exists, and generated schema JSON matches the checked-in files.
- `SyncPackageV3Codec`/`SyncPackageCodec` reject schema 1/2 on every file/JSON/in-memory path; `exportLegacyPackage` and schema-2 encoding fallbacks are absent.
- Production preview/import use `SyncEventMerge`; `SyncMergePlanner` has no production call sites. The internal test-only `applyPlan` is not a production bypass.
- `fromEventGraph` derives envelopes per full `WireSource`, preserves distinct sources sharing logical IDs, and retains all graph heads/history; grouped planning cannot create duplicate local projections or bypass natural-key validation.
- `SyncIdentityResolver` is pure; `SyncIdentityService` writes only in transactions; no active mapping is based solely on raw source membership or category name.
- `SyncRemoteTransport` has no Android/Room/Firebase/auth/backend types; `InMemorySyncRemoteTransport` exists only in test source. Existing SAF/file transfer remains outside that interface on the same codec/import path, and there is no `FileSyncRemoteTransport`, scheduler, or remote auto-apply.
- Canonical DAO write allowlists include every new store with a written reason, and `sync_write_journal` is empty after covered entry points.
- Events/decisions/members are not updated/deleted to repair a plan; recovery creates new events. Tombstones/history are not dropped for capacity.
- Credentials and cached issue snapshots are excluded from packages; repository metadata cannot redirect GitHub publication.

### 4.2 Deterministic graph property and malformed-input tests

Create `SyncEventGraphPropertyTest.kt` using seeded Kotlin `Random` (record every seed; no unseeded fuzz claim). Generate bounded valid and invalid graphs for:

- equal event ID/same bytes idempotency and same ID/different bytes rejection;
- equal payloads with distinct event IDs, including repeated `X → Y → X` sequences;
- duplicate/out-of-order event and parent delivery; parents arriving in later packages;
- multiple heads, multi-parent resolutions, and identical-state joins;
- deletion/restore/resolution chains and delayed ancestors;
- missing parents, explicit external boundaries, cycles, cross-scope edges, invalid operation/state transitions;
- reconciliation source crossings, competing decisions, continuation authorization, same-source multi-head conversion, and distinct sources sharing a logical identity without graph/envelope loss;
- depth/event/edge/review traversal budgets, over-budget failure without writes;
- malformed UTF-8/JSON, duplicate keys, unknown fields, trailing/oversized data, unpaired surrogates, credential-shaped heuristic behavior without claiming complete secret detection.

Properties to assert:

- no proven ancestor ever overwrites a descendant;
- unknown never becomes fast-forward;
- no concurrent head is selected by clock/revision/device/logical-ID ordering;
- applying the same validated package twice gives the same persisted snapshot as applying once;
- any rejected package leaves a byte-for-byte logical test snapshot unchanged after reopen;
- all accepted exported graphs pass strict decode/validate after arbitrary delivery ordering permitted by the format.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.SyncEventGraphPropertyTest'
```

### 4.3 Two-/three-device delivery permutation tests

Create `SyncDeliveryPermutationTest.kt` with independent Room databases and real services. Use deterministic package captures and exhaustive permutations where small (for example, all six orders of three selected packages) plus seeded larger schedules.

Required scenarios:

1. A→B and B→A offline edits, then reverse convergence and duplicate replay.
2. Concurrent edits in both directions with both conflict choices and later edits/deletions.
3. Delete/edit keep-live and keep-delete, explicit restore, and delayed tombstones.
4. `X → Y → X`, delayed intermediate package, and identical payloads under different event IDs.
5. Category same-name proposal, reconcile/keep-separate with suffixed local edit, rename before/after decision, third-device arrival, independent third source, and competing decisions.
6. Feature/category references through projections, rename swaps/cycles, replacement plus tombstone, and dependent deletion blocking.
7. Identity review-only retry, dependency retry, receipt replay/digest mismatch/cross-account package ID, and interrupted import.
8. Recovery after later edits, delayed pre-recovery packages, and propagation to all devices.
9. App/database close/reopen between every major delivery stage; compare workspace rows, tombstones, derived links, events/parents, active heads/seals, decisions/members/projections, proposals/conflicts, and canonical receipts.
10. Long-offline schedules with stale cursors/files and different package creation orders; transport order never supplies causality.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.SyncDeliveryPermutationTest'
```

### 4.4 Fault injection and capacity boundaries

Extend `DeviceSyncTest`, identity/receipt/recovery suites, or create `SyncFaultInjectionTest.kt` to fail before/after each important write:

- event and parent ingest;
- proposal/conflict/decision/member/projection writes;
- workspace upsert/delete/tombstone and derived-link rebuild;
- head delete/insert and seal update;
- receipt and compatibility audit writes;
- recovery event/audit and `sync_state` update.

Assert complete rollback and successful retry after reopen. Include storage-full/cancelled stream behavior at the I/O boundary where deterministic fakes exist.

Retain exact-limit, limit+1, short/zero reads, UTF-8 boundaries, valid-prefix/trailing data, cancellation, storage exhaustion, 10,000-event/50,000-edge/16-MiB behavior, and honest over-limit export. No new target is inferred from old synthetic measurements. Record measured actual workspace evidence separately if supplied by the owner; do not enable capacity redesign.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest \
  --tests 'dev.repositorytracker.SyncFaultInjectionTest' \
  --tests 'dev.repositorytracker.SyncIoTest' \
  --tests 'dev.repositorytracker.SyncCapacityMeasurementTest' \
  --tests 'dev.repositorytracker.SyncPackageTest' \
  --tests 'dev.repositorytracker.SyncPackageV3Test'
```

### 4.5 Migration, schema, and update evidence

Run all reconstructed migration tests, including empty/populated/rollback/reopen and v1/v2/v5/v6/v7→v8 paths currently represented. Preserve workspace records, tombstones, open/resolved conflicts, imports/receipts, device ID, events/heads/seals, decisions/proposals, and physical IDs.

Explicitly label fixtures:

- **Reconstructed:** built by dropping/altering current tables/version headers or reduced SQL fixtures.
- **Compiler-generated:** checked-in Room v6/v7/v8 schema JSON.
- **Authentic archived historical installation:** none unless the owner supplies one with provenance. Do not invent v1–v5 JSON or claim production-proven upgrades.

Commands:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest \
  --tests 'dev.repositorytracker.SyncEventDatabaseTest' \
  --tests 'dev.repositorytracker.WorkspacePersistenceTest'

./gradlew --no-daemon :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.repositorytracker.SyncMigrationInstrumentationTest

git ls-files --error-unmatch \
  app/schemas/dev.repositorytracker.TrackerDatabase/6.json \
  app/schemas/dev.repositorytracker.TrackerDatabase/7.json \
  app/schemas/dev.repositorytracker.TrackerDatabase/8.json

git diff --exit-code -- app/schemas/dev.repositorytracker.TrackerDatabase/
```

For required signed-update evidence, run the automated same-signer update/data-preservation checks in the supported emulator/test harness with representative data, then verify data/version/reopen behavior without uninstalling. A different signer must not be treated as an update path. A manual install on physical hardware may supplement this evidence but is not required and must not replace the automated check.

### 4.6 Non-sync regression gate

Run the full existing host/instrumentation suites and inspect coverage for:

- GitHub account isolation, sign-out/switch, PAT and GitHub App permissions/lifecycle;
- repository refresh preserving the last complete snapshot after failure;
- immutable repository-ID publication targeting and advisory imported metadata;
- explicit issue-creation confirmation, unconfirmed-publish guard, ambiguous-POST marker reconciliation, and retry behavior;
- existing issue links and derived-link rebuilding;
- sample workspace exclusion from sync;
- Repo Ledger editor/list/navigation journeys and offline local use;
- AppLock exemption in source, merged manifest, and packaged APK as a compiled Boolean;
- application ID, minSdk 26/targetSdk 35, release non-debuggability, version metadata, and test certificate digest;
- OAuth broker contracts and callback wiring, without claiming domain association was tested when it was not.

Commands:

```sh
./gradlew --no-daemon --continue :app:testReleaseUnitTest :app:lintRelease
./gradlew --no-daemon :app:connectedDebugAndroidTest
python3 -m unittest discover -s oauth-broker -p 'test*.py' -v
```

If the broker suite’s checked-in workflow uses a more specific discovery directory, use that exact workflow command too and quote it in the report.

### 4.7 Automated UI/accessibility gate and optional physical recommendations

**Required:** run `DeviceSyncUiTest` and `DeviceJourneysTest` on the emulator and retain all simulated two-/three-device, Robolectric, persisted-state, migration, fault-injection, retry, and exact-SHA CI gates above.

**Optional, non-blocking post-completion recommendation:** if physical hardware is available, the following manual checks can supplement the automated evidence. They are not required for any step handoff, completion claim, or release-readiness verdict. Do not defer completion when they are unavailable.

When optional checks are performed, record device model, Android version, installation source/update path, APK SHA-256, signer digest, app version, candidate SHA, package filenames/digests where helpful, actual observation, and tester/date. Do not include tokens or private note contents.

1. Same-signer install/update preserves existing workspace and sync history; restart preserves it again.
2. Fresh A→B and B→A manual file exchange while offline; sample data and credentials are absent from the package.
3. Concurrent edits produce a readable conflict; both choices converge after reverse exchange.
4. Delete/edit keep-live and keep-delete converge; explicit restore and delayed tombstone behave correctly.
5. Repeated content plus delayed intermediate package does not undo current state.
6. Same-name category creates proposal; keep-separate creates the chosen suffix without merging identities; explicit reconciliation retains each device’s physical ID.
7. Rename before and after reconciliation converges; delayed pre-decision package does not create a duplicate.
8. Features remain attached to the retained category; dependent deletion is explained and blocked/recoverable as designed.
9. Resolved history survives restart; recovery preview/confirmation propagates and delayed old packages cannot undo it.
10. Dependency-blocked and identity-review packages can be retried without duplicates; successful/duplicate/unverifiable receipt messages are truthful.
11. Save cancellation/failure records nothing; successful save reports saved; share reports initiated and never delivered.
12. Long offline editing, app process death/restart, and delayed old package exchange preserve data and convergence.
13. Large font, long notes/names, screen reader labels, error/busy states, and navigation remain usable.
14. When online, existing GitHub sign-in/refresh/link/publication journeys still work; an ambiguous publication fixture is reconciled without an unintended second issue where the existing harness supports it.
15. AppLock marker and installed manifest behavior remain as documented; no claim that the marker is a security boundary.

Emulator success must not be described as a physical observation. Optional manual rows that were not performed are simply “not performed (optional)” and have no effect on GO/NO-GO.

## 5. CI workflow correction and exact-SHA gate

At the audited HEAD, the workflow push trigger names `arena/4dfcb29a-issue-and-feature-tracking-app`, not the selected working branch. Correct it as one scoped Step 8 task:

1. Set `on.push.branches` to the owner-designated current working branch (`arena/3768305e-issue-and-feature-tracking-app` at this plan’s baseline), after verifying that it is still the designated branch. Do not add unrelated branches or `main` push triggers.
2. Keep `pull_request` and `workflow_dispatch` behavior. Add an early validation that a nonblank `lint_ref` is a full 40-character commit SHA, and print the resolved checkout SHA in each relevant job.
3. Do not change signing, test filters, artifact assertions, or required job semantics to obtain green. If version metadata changes for an owner-approved release, update every assertion/artifact name in the same explicit commit and record it; do not silently reuse a distributed versionCode.
4. Push the exact candidate and confirm a push-triggered run exists for that SHA. If dispatch is also needed, pass the full SHA. Verify run `head_sha`, not merely branch name or display title.
5. Require success for primary and independent Test APK jobs, standalone lint, emulator instrumentation, OAuth broker, schema consistency, signatures/manifests, and required artifact generation. Test totals must show zero failures/errors and no required skips.

Signed build command used by the workflow:

```sh
./gradlew --no-daemon --no-build-cache -PrepoLedgerTestSigning=true \
  :app:assembleRelease :app:assembleDebug
```

Record the run URL, run ID, SHA, per-job conclusions, JVM counts, instrumentation counts, lint result, and artifact names/IDs. A green older SHA is not evidence for the candidate.

## 6. Ordered worker tasks

1. **Prerequisite review and candidate baseline.** Read Steps 5–7 reports, verify their commits are ancestors, record live HEAD, run the focused acceptance set, and list all known limitations before changing code.
2. **Architecture/source audit.** Complete §4.1 with source citations; fix only actual regressions in separately explained changes. Do not remove production-unreachable legacy planner code as an unrelated cleanup.
3. **Add deterministic graph/property coverage.** Implement `SyncEventGraphPropertyTest` with recorded seeds and malformed-input matrices.
4. **Add delivery permutations.** Implement `SyncDeliveryPermutationTest` with independent persisted devices and reopen snapshot comparisons.
5. **Complete fault/capacity/migration coverage.** Add missing fault points and authentic-evidence labels; retain all approved capacity limits.
6. **Run non-sync and UI regressions.** Fix only demonstrated Step 5–7 regressions, preserving existing product behavior and collecting all failures.
7. **Correct CI trigger and full-SHA guard.** Make the designated branch’s push CI real; keep all required assertions.
8. **Reconcile documentation.** Apply §7 exactly, including the obsolete future-transport section and current receipt/identity/recovery behavior.
9. **Build and inspect signed artifacts.** Run schema/signature/manifest/version checks and automated same-signer update/data-preservation tests.
10. **Run final full gates at the frozen SHA.** Host, lint, all instrumentation, broker, signed build, simulated multi-device suites, and exact-SHA Actions. Any subsequent change reopens the candidate.
11. **Write final GO/NO-GO report.** Create `docs/plans/reports/step-08-report.md` with the complete automated checklist and cloud-readiness audit. Do not declare completion if any required automated evidence is absent.
12. **Optionally record manual hardware observations.** If performed, append them as clearly optional, non-blocking supplements; their absence does not delay the report or verdict.

## 7. Documentation reconciliation tasks

- `docs/device-sync.md`: replace the future Firebase section’s schema-2 envelope/`SyncMergePlanner` instructions with schema-3 canonical packages, `SyncEventMerge`, `SyncRemoteTransport`, explicit preview, and auth-outside-sync. Update identity decisions, projections, receipts, recovery, and export outcome text to match shipped code.
- `docs/sync-event-storage-contract.md`: clearly label the body as the historical v7-gate storage contract and point to current Stage 3/4 behavior; do not leave “application still imports/exports schema 1/2” appearing as current truth.
- `docs/sync-event-persistence.md`: preserve migration history while making current Stage 4–6 import/receipt/identity status unambiguous; retain raw-DAO and reconstructed-fixture limitations.
- `docs/sync-package-v3.md`: verify reconciliation/frontier/capacity prose against final code and measurements; no unsupported real-workspace estimates.
- `docs/device-testing.md`: add the final identity/receipt/recovery and per-source conversion rows to automated coverage; label any physical observations as optional, non-blocking supplements.
- `README.md`: no rewrite. Add only the proposed plans/agent block if the owner applies it; preserve all existing content.
- `SyncPackageV3.kt`, `SyncEventModels.kt`, and other touched KDoc: remove stale “not wired”/“all service semantics future” wording where it is now false, without erasing still-valid identity limitations.
- Final report: list known limitations—readable unauthenticated packages, no complete backup, no automatic remote sync, indefinite history/tombstone growth, no exactly-once cross-device GitHub publication, and any unverified authentic migration fixtures.

## 8. Files, modules, and interfaces

### New tests

- `app/src/test/java/dev/repositorytracker/SyncEventGraphPropertyTest.kt`
- `app/src/test/java/dev/repositorytracker/SyncDeliveryPermutationTest.kt`
- `app/src/test/java/dev/repositorytracker/SyncFaultInjectionTest.kt` if not all fault cases fit existing focused suites

### Existing production/workflow files

- `.github/workflows/android-local-test-apk.yml`: designated-branch push trigger and full-SHA input guard only, plus explicitly recorded version assertions if owner changes version metadata.
- Production fixes only for demonstrated failures; every fix names the failing test/invariant in the report. No generic refactor or Firebase file.
- `app/build.gradle.kts` and release workflow only if an owner-approved version/signing change requires synchronized updates; not a default task.

### Documentation/report

- `docs/device-sync.md`, `docs/device-testing.md`, `docs/sync-event-storage-contract.md`, `docs/sync-event-persistence.md`, `docs/sync-package-v3.md`
- `docs/plans/reports/step-08-report.md`
- Optional README addition exactly as proposed in the audit; no other README edits.

## 9. Data and schema changes

**Default:** none. Room remains v8 and package schema remains 3. Schema JSON must not drift.

If a test exposes a genuine persistence representation flaw, stop the release candidate and document: affected rows, why v8 cannot represent it, data-preservation options, owner authorization required, and new migration/test plan. Do not hide a migration in hardening or use destructive fallback. A new candidate and complete validation are required after any authorized schema change.

No test fixture may delete user history to make export fit, synthesize authentic old databases, or rewrite physical IDs/decisions to simplify comparison.

## 10. Edge cases and failure-mode exit criteria

The final report must map each of these to named required automated evidence. Optional physical observations may supplement a row but can never substitute for its automated coverage:

- offline for a long time and stale package/cursor delivery;
- interrupted export/save/share/download/import/receipt/recovery transactions;
- duplicate packages/events/proposals/decisions/conflicts and same-ID/different-bytes attacks;
- repeated content, out-of-order parents, unknown boundaries, cycles, deep/broad graphs, and budget exhaustion;
- concurrent heads, delete/edit/restore, keep-live/keep-delete, stale choices, and later recovery;
- category reconciliation before/after rename, third devices, competing decisions, cross-scope/physical-ID collisions;
- missing dependencies, final rename swaps/cycles, replacements plus tombstones, and apply-time divergence;
- legacy null digests, same package ID across accounts, and malformed canonical receipt details;
- storage full, cancellation, exact byte/graph limits, malformed UTF-8/JSON, and credential-shaped false positives/limits;
- migration rollback/reopen and same-signer app update;
- transport offline/corrupt data without conflating transport failure with merge conflict;
- GitHub ambiguous publication, imported repository metadata, and account switching.

Any case with no evidence is listed as unverified and prevents the relevant reliability claim; it is not silently marked pass.

## 11. Tests and commands: final required sequence

After focused suites above, run and record:

```sh
./gradlew --no-daemon --continue :app:testReleaseUnitTest :app:lintRelease
```

```sh
./gradlew --no-daemon :app:connectedDebugAndroidTest
```

```sh
python3 -m unittest discover -s oauth-broker -p 'test*.py' -v
```

```sh
./gradlew --no-daemon --no-build-cache -PrepoLedgerTestSigning=true \
  :app:assembleRelease :app:assembleDebug
```

```sh
git diff --exit-code -- app/schemas/dev.repositorytracker.TrackerDatabase/
```

Then verify the exact-SHA GitHub Actions run. In the report, name each test class/method added, what it proves, its actual result, and output location. Focused commands supplement but never replace the full sequence. Optional manual hardware observations are outside this required sequence.

## 12. Acceptance criteria for the overseer

Mark each `pass`, `fail`, or `cannot verify by reading`; do not run or observe anything.

1. Steps 5–7 reports exist, contain the required evidence, and their commits are identified as candidate ancestors.
2. The source audit cites current paths proving Room v8/no destructive fallback, schema-3-only gates, no legacy export/fallback, and no production `SyncMergePlanner` route.
3. Identity, transport, receipt, recovery, and auth boundaries match the locked decisions; no Firebase, remote auto-apply, `FileSyncRemoteTransport`, or alternate merge/import path appears.
4. `SyncEventGraphPropertyTest` exists with recorded deterministic seeds and the graph/malformed-input properties in §4.2.
5. `SyncDeliveryPermutationTest` exists with independent Room devices, named delivery permutations, reopen snapshots, and two-/three-device identity scenarios.
6. Fault-injection tests cover every write category in §4.4 and assert rollback plus safe retry, not just thrown exceptions.
7. Migration tests and report accurately label reconstructed, compiler-generated, and any authentic fixtures; no unsupported production-upgrade claim appears.
8. All three acceptance methods remain unchanged/unfiltered, and the report shows them passing with actual output.
9. Full host and instrumentation reports show zero failures/errors and no required-test skips, with counts and commands.
10. Existing GitHub auth/refresh/publication/marker, offline UI, account isolation, and AppLock journeys are represented by test files and actual results.
11. The workflow push trigger names the designated current working branch and a full-40-character `lint_ref` guard exists.
12. The Actions URL resolves in the report to the exact candidate SHA; per-job results, test totals, schema checks, and artifact IDs are listed.
13. No “permitted failure” remains and no test filter/renamed test/deleted assertion was used to obtain green.
14. Signed build/schema/signature/manifest/version evidence is present, including automated same-signer update/data-preservation results and no cross-signer update claim.
15. Simulated two-/three-device, Robolectric/emulator, persisted-state/reopen, migration, fault-injection, and retry evidence exists at the exact candidate SHA and is not replaced by manual observations.
16. Any included physical observations are labelled optional and non-blocking; their absence is not marked fail or unverified-required and does not affect the verdict.
17. `docs/device-sync.md` no longer instructs a future backend to use schema-2 envelopes or `SyncMergePlanner`; it names schema-3 graphs and `SyncRemoteTransport`.
18. Current identity/receipt/recovery/export/capacity/security docs match code, and historical storage docs are labelled as historical.
19. Existing README content was not rewritten; at most the proposed plan block was added.
20. Capacity code still uses the approved limits/full-history refusal, with no multipart/compaction/pruning or unsupported real-workspace estimate.
21. No code/report claims package authentication, share/upload delivery, complete backup, production test-key identity, or exactly-once GitHub publication.
22. The final report contains a cloud-readiness checklist covering adapter boundary, stable IDs, event/outbox/tombstones/idempotency, backend-neutral conflicts, auth separation, and no LAN assumptions.
23. Every unrun/unavailable required automated item is marked unverified and the final GO/NO-GO follows the rule that missing required evidence means NO-GO; optional physical checks are outside this requirement set.
24. Step 5’s same-source multi-head and multi-source/shared-logical regressions, and Step 6’s file-versus-fake-remote parity test, are present with actual results at the candidate SHA.
25. `docs/plans/reports/step-08-report.md` contains changed files, commands/output, required automated/CI evidence, known limitations, and the future-backend handoff; optional physical evidence is not required.

## 13. Worker completion report checklist

Create `docs/plans/reports/step-08-report.md` with:

- [ ] Final candidate branch/SHA, ancestor SHAs for Steps 5–7, changed files, and confirmation that no later unvalidated commit is included.
- [ ] Architecture/source audit citations and any demonstrated fixes with their failing test.
- [ ] Property/fuzz seeds, permutation list, fault-injection points, and what each proves.
- [ ] Migration fixture provenance table and schema-diff result.
- [ ] Every exact command, exit status, test totals/failures/errors/skips, and output/artifact location.
- [ ] Individual unchanged acceptance results and Step 5/6/7 suite results.
- [ ] Non-sync GitHub/AppLock/navigation/offline results.
- [ ] Workflow diff, push-run URL/ID/head SHA, every job conclusion, test totals, and artifact names/IDs.
- [ ] APK SHA-256/signatures/application ID/version/SDK/debuggability/AppLock checks and same-signer update result.
- [ ] Optional, if performed: physical-observation table with device/APK/candidate identity and actual results, clearly labelled non-blocking; no entry is required when not performed.
- [ ] Documentation corrections and remaining known limitations.
- [ ] Cloud-readiness audit and explicit statement that no Firebase code was added.
- [ ] Open-question dispositions/defaults and any owner answers received.
- [ ] Final **GO** or **NO-GO**, with every reason and the exact evidence supporting it.

## 14. Risks and open questions

- **Evidence inflation:** historical Stage 4 green/device claims can be copied onto a new SHA incorrectly. Mitigation: exact candidate identity in every table.
- **Property-test blind spots:** seeded tests are not proofs for all graphs. Mitigation: named invariants, deterministic seeds, exhaustive small permutations, and no “formally proven” claim.
- **Migration provenance:** reconstructed fixtures are useful but not authentic old installs. Owner-supplied archives are an open evidence question, not something to fabricate.
- **Optional hardware observations:** physical checks may add confidence after completion but are not a release gate. No hardware availability question or NO-GO default is attached to them.
- **Capacity:** real user workspace sizes are unknown; fail-safe remains the default and any redesign is post-plan owner work.
- **Production release:** signing/distribution identity is separate from a verified public test APK. See [99-open-questions.md](99-open-questions.md).

## 15. Cloud-readiness note

The release audit must prove the architecture can change transport without changing correctness: Room/local projections remain offline authority; schema-3 events/decisions/tombstones and receipts are portable; `SyncEventMerge`/`SyncIdentityResolver` are backend-neutral; `SyncRemoteTransport` carries canonical packages and opaque cursors; existing SAF/file delivery remains unchanged outside that interface on the same codec/import path; auth is outside sync; no server/LAN clock or ordering is used. The test fake demonstrates the seam, not a deployed cloud service. Authenticated transport, backend authorization/security rules, device retirement, history compaction, multipart/resumable transfer, and background scheduling remain separately designed future work.

## 16. Hand-off beyond the eight-step plan

A future cloud-transport planning step can expect from Step 8:

- an accepted offline schema-3 protocol and persisted convergence evidence;
- canonical package digest/receipt rules and an idempotent transport contract with a fake implementation;
- stable source/logical/event IDs, parent history, decisions, tombstones, and recovery semantics;
- explicit preview/confirmation and auth-independent sync scopes;
- an exact list of security, capacity, device-membership, and other documented limitations; optional physical observations are not a handoff dependency.

That future step must first design principal-to-scope authorization, backend security rules, adapter cursor/acknowledgement behavior, and privacy/authentication requirements. It must reuse the same codec/merge/import path and must not introduce server-timestamp last-write-wins, a second outbox, a second identity model, or automatic conflict resolution. No Firebase code is authorized by this plan.
