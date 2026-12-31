# Step 7 — Review, recoverable history, and truthful exchange UX

**Status:** planned; starts only after [Step 6](step-06.md) is accepted.  
**Shared decisions:** [00-audit-and-decisions.md](00-audit-and-decisions.md), especially `PD-14`–`PD-17`.  
**Program context:** [01-main-plan.md](01-main-plan.md).  
**Product defaults:** [99-open-questions.md](99-open-questions.md).

## 1. Goal and the outcome that defines “done”

Make every synchronization decision understandable, explicitly confirmed, and recoverable without changing causal, identity, receipt, or offline rules.

Step 7 is done when:

1. Open conflicts and identity proposals show the exact changed user fields, full long text on demand, live/deleted state, each side’s own origin device and timestamp, and a clear statement that timestamps are diagnostic rather than causal order.
2. Identity review explicitly distinguishes reconciliation from ordinary version choice and offers a real “Keep separate” outcome. Competing/stale decisions remain visible and cannot be resolved by an arbitrary UI default.
3. Import preview lists deletion/dependency effects and every affected dependent, with no hidden unlinking or silent apply-time skip.
4. Resolved conflicts are inspectable after restart. A user can preview and confirm recovery of either preserved side; recovery creates a new causal event against the current frontier and propagates to peers while leaving the original resolution unchanged.
5. Package creation, successful save, share initiation, cancellation, and failure have separate truthful behavior. The app never claims share delivery.
6. Compose review/history/recovery flows have semantics, large-text/long-content behavior, busy/error/cancellation states, and instrumentation coverage.
7. Step 5 identity behavior, Step 6 receipts/transport, offline use, existing GitHub functions, and all acceptance regressions remain intact. No Room or wire schema change is introduced.

## 2. Inputs and dependencies

### Must be finished first

- Step 5 supplies durable identity proposals/decisions, `MergePlan.identity`, retained local projections, and the authorized continuation path.
- Step 6 supplies canonical receipt inspection, truthful applied/review/duplicate outcomes, exact preview binding, and transport-independent remote previews.
- Existing import/resolution transactions, final dependency validation, event recording, and full-history export are green in the Step 6 report.

### Existing behavior to preserve and complete

- `SyncUi.kt` already renders basic field differences, each side’s timestamp, and open conflicts.
- `LedgerViewModel.kt` already serializes busy import/resolution actions and handles `SyncPreviewChangedException`.
- `DeviceSyncService.recordExport` is separate from package construction; `SyncUi.kt` writes through SAF and launches a share chooser.
- `SyncConflict` rows retain resolved status/outcome and both snapshots. No new history table is needed.
- Local feature deletion currently has a distinct policy from imported deletion. The default in [open questions](99-open-questions.md) is to preserve that behavior and document it, not change it accidentally in this UI step.

### Worker baseline duties

Read the Step 6 report and current code after that step, record live HEAD, run acceptance/identity/receipt/transport suites before editing, and preserve all existing UI/navigation/GitHub journeys. Do not implement Firebase or background sync.

## 3. Locked decisions the worker must not change without flagging them

1. **UI is not merge logic:** Compose and `LedgerViewModel` display values and invoke services; they do not compare ancestry, authorize aliases, select winners, or write DAO rows.
2. **Explicit identity consent:** same-name category reconciliation is never implied by opening a preview. Identity buttons say that they reconcile identities; “Keep separate” creates no reconcile decision, but does create a local suffixed edit event on the imported source’s independent lineage.
3. **Both sides preserved:** ordinary conflict and recovery history retain local/imported snapshots and deleted states. No notes/payloads are logged.
4. **Independent metadata:** local and imported origin/timestamp are displayed separately; missing values say “unknown.” No `maxOf` timestamp or device attribution substitution.
5. **Exact confirmation:** import and recovery revalidate their material preview/frontier in the transaction. A changed state refreshes/rejects the preview rather than applying it.
6. **Recovery is new history:** `recoverResolvedConflict` creates a new `resolve`, or an authorized `reconcile` continuation for an already reconciled category. It never reopens/mutates the old resolution or directly overwrites the workspace (`PD-15`).
7. **No new identity through recovery:** recovery cannot join a previously unreconciled source. That requires the Step 5 proposal/consent path.
8. **No silent deletion:** imported deletion with surviving dependents stays blocked/conflicted and every dependent is shown. Apply-time divergence rolls back.
9. **Receipt integrity:** recovery is a local mutation, not a package import; it writes no import receipt. Import UI uses Step 6 canonical outcomes and never marks review-only work applied.
10. **Export truth:** creation ≠ saved; chooser launch = share initiated; delivery is unknown (`PD-16`). Cancellation/failure records nothing.
11. **Offline and schema:** all features work without a network; Room remains v8 and wire schema remains 3. No automatic remote apply or backend-specific UI state.
12. **Existing product scope:** preserve local GitHub publication confirmation/marker reconciliation and the default local-delete policy unless the owner answers the related open question differently.

## 4. Presentation and interaction design

### 4.1 Pure `SyncConflictPresenter`

Create `SyncConflictPresenter.kt` with typed presenters over `CategoryPayload`, `FeaturePayload`, `BugPayload`, `SyncConflict`, identity proposals, and deletion impacts. It has no Android/Room/network imports.

Required values:

- `ConflictFieldDiff(fieldKey, label, localValue, importedValue, isLongText)`;
- `ConflictSideMetadata(originDeviceId, modifiedAt, deleted)` with formatting left to UI;
- `ConflictReviewModel` containing title, identity-review flag, deletion state, field diffs, origin/time values, and available actions;
- `IdentityReviewModel` containing both scoped source IDs, reviewed head IDs, proposal status/details, and whether a new decision may be offered;
- `DeletionImpactModel` containing the deletion target and an ordered list of every dependent `(recordType, recordId, displayName, effect)`;
- `RecoveryPreviewModel` containing original conflict ID, selected side, expected current seal/frontier tokens, current/recovered diffs, and dependency/identity mode.

Presenter rules:

- Iterate the actual serializer fields for the record type and label every user-maintained changed field, including notes, descriptions, status, archive state, difficulty/planning fields, category/link changes, and issue-tracking changes as applicable.
- Scope IDs, physical/logical IDs, hashes, revisions, and head IDs are diagnostic identity metadata, not misleading “content edits.” Show them only in the identity/technical detail area.
- Preserve exact text for comparison. The collapsed UI may limit visible lines, but an expand action must expose the complete value in scrollable/selectable text; no presenter truncation that makes values look equal.
- Deleted/missing snapshots get explicit states, never a fabricated empty record.
- Origin device IDs may be shortened visually only with a full-value content description/detail action. Timestamps use their own side; zero/missing is “time unknown.”
- Sort fields and dependents deterministically for testable previews. Do not log values or include them in analytics/errors.

### 4.2 Open review and identity proposals

Update `DeviceSyncSection` and ViewModel state:

- Keep `deviceConflicts` for open ordinary/event conflicts and add `deviceIdentityProposals` plus `deviceConflictHistory` (resolved/history rows), all refreshed after import/resolution/recovery/rejection and account changes.
- Ordinary actions remain “Keep this device’s” / “Use imported,” with the resulting event behavior explained.
- Identity actions read “Reconcile and keep this device’s content” and “Reconcile and use imported content.” The explanatory text states that the categories become one logical item while this device keeps its physical ID.
- “Keep separate” calls `keepCategoriesSeparate`; it explains the assigned suffix (for example `Timers (imported)`), that no portable reconcile decision is created, and that the original review-only package must be retried to apply any remaining records. The imported category gets a causal local edit on its independent lineage.
- Accepted/separate/superseded/stale/competing proposals are not shown with an enabled default action. Show the recorded outcome or why fresh review is needed and preserve the evidence.
- Busy disables duplicate actions; errors appear next to the relevant review and remain readable after process recreation where existing ViewModel state supports it.

### 4.3 Deletion and dependency preview

Add `PlannedDeletionImpact` and `MergePlan.deletionImpacts` (empty defaults) filled by the service/planner from the final graph. Include it in exact plan comparison.

For each imported deletion/tombstone:

- list every surviving local feature/bug/category dependent that would block, conflict, move, or be unlinked by the planned operation;
- identify the effect explicitly. Current imported-deletion safeguards must remain `blocked` or `conflict`; do not present an unlink action that the service does not implement;
- show all dependents in an expandable full list, not only the first ten. Existing dependency problems may still have a short summary, but no affected item is omitted from the detailed view;
- recompute impacts inside the confirmation transaction. A changed dependent set changes `MergePlan` and requires re-confirmation;
- if an apply-time invariant diverges despite planning, roll back and show an actionable fresh-preview error rather than silently skipping the deletion.

The default local-delete behavior is not altered by this sync preview work; any owner-directed change would be a separately scoped task.

### 4.4 Resolved history and recovery

`DeviceSyncService` exposes read-only resolved/history queries and:

- `previewConflictRecovery(conflictId, side): RecoveryPreviewModel` — read-only consistent snapshot;
- `recoverResolvedConflict(preview): RecoverySummary` — transactional, exact-preview-bound recovery.

`ConflictSide` is `LOCAL` or `IMPORTED`; `RecoverySummary` records the new event ID, recovered side, whether it was `resolve` or authorized `reconcile`, and any no-op/stale outcome.

Recovery preview requires a resolved conflict with the selected snapshot and current record/projection/frontier. It captures current row/tombstone state, current seal and complete head set, and the selected original reviewed head. It shows current versus recovered content and all dependency impacts before confirmation.

Recovery transaction:

1. Reload the original conflict and require it remains resolved with unchanged snapshots. Reload the current projection, row/tombstone, seal, and full frontier and require exact equality with the preview.
2. If the selected recovered head/state is already the sole current state, return an explicit no-op without manufacturing an event. Otherwise require at least two distinct parent heads for a new `resolve`/`reconcile` event.
3. For an ordinary same-logical conflict, create `resolve` with parents consisting of every current head plus the selected original reviewed head, sorted deterministically. This joins current state and the recovered evidence; delayed earlier heads become stale.
4. For an already reconciled category, delegate to Step 5’s authorized continuation logic with the current authorized head and recovered reviewed head. If no prior accepted decision authorizes the cross-source edge, refuse and open/require identity review instead of creating an alias.
5. Project recovered content onto the current local physical ID only. Revalidate account/repository/type ownership, category uniqueness, feature/category/soft-link dependencies, tracked issue uniqueness, deletion dependents, and final graph.
6. Persist event/parents, frontier/seal, projected workspace/tombstone, and a new resolved audit `SyncConflict` whose `conflictKey = recovery:<newEventId>` and whose resolution references the original conflict ID. Leave the original resolved row unchanged. Write no import receipt.
7. Verify persisted row/frontier/seal before commit. Any failure rolls back everything; reusing the old preview after a successful recovery is stale and rejected rather than duplicating an event.

UI places recovery behind a confirmation dialog naming the side, current frontier impact, and propagation behavior. Resolved history itself remains read-only; there is no “delete history” or direct “restore database value” button.

### 4.5 Export/save/share states

Use `ExportOutcome { SAVED, SHARE_INITIATED }`; there is deliberately no `DELIVERED`.

- `createDeviceExport` only builds bytes. It does not call `recordExport` and displays no “saved” message.
- Save: write all UTF-8 bytes and successfully close the SAF output stream, then call `recordDeviceExport(packageId, SAVED)`. Only then show “Sync package saved.” Cancellation, open/write/close failure, or null stream records nothing.
- Share: after the share chooser intent launches successfully, call `recordDeviceExport(packageId, SHARE_INITIATED)` and show “Share initiated; delivery is not confirmed.” A launch exception records nothing.
- `DeviceSyncService.recordExport` accepts the outcome for call-site correctness and tests. Persist only the existing timestamp/package ID; persistent status remains the honest combined “Last saved or share initiated,” so no Room field is needed.
- Keep `lastRejectedAt` separate from export outcome. Do not encode outcome in package ID or rejection text.

### 4.6 Accessibility and resilient interaction

- Use Compose headings and explicit content descriptions for icon-only/shortened identity controls; do not encode state by color alone.
- Error, busy, success, blocked, review-only, duplicate, stale, and unverifiable states have readable text and semantics. Dynamic status messages use appropriate live-region semantics without repeatedly reading long notes.
- Long text and dependent lists scroll without nesting an unbounded dialog; expanded values remain selectable.
- Test large font/long category names/empty and malformed snapshots. Malformed content shows “contents unavailable” while preserving the row; it does not crash the whole Device sync section.
- Cancellation leaves current workspace/history unchanged. Account switching clears account-specific previews and recovery state.

## 5. Ordered worker tasks

1. **Baseline.** Record HEAD, review Step 6 evidence, run acceptance/identity/receipt/transport tests, and inventory current Compose semantics and export call sites.
2. **Extract the pure presenter.** Create `SyncConflictPresenter.kt` and typed models; move existing diff logic without losing any currently displayed field. Add exhaustive typed/long-text/deletion/origin tests.
3. **Add history/proposal flows.** Add DAO read queries and ViewModel state for open identity proposals and resolved conflict history. Ensure account changes and every mutation refresh the correct account only.
4. **Implement explicit identity review UI.** Wire the two reconciliation choices and “Keep separate” to Step 5 services, with stale/competing states disabled and explained.
5. **Add deletion impacts.** Extend the material plan with `PlannedDeletionImpact`, populate every dependent from the final graph, include impacts in preview equality, and render the full list.
6. **Implement recovery preview.** Add read-only `previewConflictRecovery`, expected seal/frontier capture, current-versus-recovered diffs, and dependency/identity validation planning.
7. **Implement transactional recovery.** Add `recoverResolvedConflict`, ordinary multi-parent resolution and Step 5 delegated continuation, new resolved audit row, and rollback/idempotency/stale-preview tests. Do not mutate original history.
8. **Build history/recovery UI.** Render resolved history and the two-step recovery confirmation with complete field/deletion details and busy/error/no-op outcomes.
9. **Correct export outcomes.** Add `ExportOutcome`, update save/share call sites and messages, and test stream close/cancel/failure/chooser behavior without claiming delivery.
10. **Accessibility and device tests.** Add semantics, large/long content handling, account-switch cleanup, and `DeviceSyncUiTest.kt` instrumentation using existing test dependencies.
11. **Documentation.** Update the user conflict/recovery/export sections in `docs/device-sync.md` and the automated coverage rows in `docs/device-testing.md`. Do not rewrite README, claim physical tests from emulator results, or make optional manual checks an acceptance dependency.
12. **Full verification and report.** Run all focused/full/CI gates, collect failures, and create `docs/plans/reports/step-07-report.md` with the evidence in §12.

## 6. Files, modules, and interfaces

### New production files

- `app/src/main/java/dev/repositorytracker/SyncConflictPresenter.kt`
  - `ConflictFieldDiff`, `ConflictSideMetadata`, `ConflictReviewModel`, `IdentityReviewModel`, `DeletionImpactModel`, `RecoveryPreviewModel`, `ConflictSide`, and pure presenter functions.

### Existing production files

- `SyncMerge.kt` / `SyncEventMerge.kt`: `PlannedDeletionImpact` and `MergePlan.deletionImpacts`; no causal rule changes.
- `SyncModels.kt` / `SyncEventModels.kt`: read-only history/proposal queries and proposal status access only; no entity change.
- `DeviceSync.kt`: history queries, recovery preview/apply, deletion impact snapshots, `ExportOutcome` and outcome-aware `recordExport`.
- `SyncIdentityService.kt`: expose the existing authorized continuation operation for recovery; no new identity authorization shortcut.
- `SyncReceiptLedger.kt`: no authority change; only read models if needed for status text.
- `LedgerViewModel.kt`: proposal/history/recovery flows, action serialization, account cleanup, outcome messages.
- `SyncUi.kt`: review/history/recovery/deletion/semantics/export UI.
- `TrackerStore.kt`: no planned change; preserve local mutation and GitHub publication behavior.

### New tests

- `app/src/test/java/dev/repositorytracker/SyncConflictPresenterTest.kt`
- `app/src/test/java/dev/repositorytracker/DeviceSyncRecoveryTest.kt`
- `app/src/androidTest/java/dev/repositorytracker/DeviceSyncUiTest.kt`

### Existing tests to extend

`SyncIoTest.kt`, `DeviceSyncTest.kt`, `DeviceSyncIdentityTest.kt`, `SyncReceiptLedgerTest.kt`, `DeviceJourneysTest.kt`, `WorkspacePersistenceTest.kt`, and `MainSourceScanTest.kt` only if a new canonical write location requires a documented allowlist reason. Acceptance methods remain unchanged.

### Documentation/report

`docs/device-sync.md`, `docs/device-testing.md`, `docs/plans/reports/step-07-report.md`.

## 7. Data and schema changes

**Room:** no schema change; version remains 8. Existing `SyncConflict`, proposal, event, head/seal, projection, and state rows are sufficient.

**History:** original resolved conflict rows are never rewritten by recovery. Recovery adds a new resolved audit row keyed by its new event and references the original ID in the existing resolution field.

**Preview:** deletion impacts and recovery expected seal/frontier tokens are material values, not persisted schema. They participate in exact confirmation checks.

**Export:** `ExportOutcome` is ephemeral call-site/UI evidence. Existing `sync_state` timestamp/package ID remain the persistent combined last-export indicator; no delivery state is stored or implied.

**Wire:** no change. Recovery emits ordinary schema-3 events/decisions through existing export. No UI metadata, cursor, auth, or backend state enters the package.

## 8. Edge cases and failure modes

| Case | Required behavior |
|---|---|
| Notes-only or long-text edit | Visible field diff; complete text available, not hidden by truncation. |
| One/both timestamps or origins missing | Independent “unknown” labels; no substituted `maxOf` time/device. |
| Delete versus edit | Deleted state and surviving payload shown; recovery can create a propagated restore/delete choice with dependency checks. |
| Same-name identity proposal | Explicit reconcile labels and keep-separate; no ordinary-looking silent alias. |
| Competing/stale proposal | Actions disabled or fresh review required; no arbitrary default. |
| Large deletion impact | Every dependent accessible; changed list invalidates preview. |
| Apply-time dependent appears | Transaction rolls back; no silent deletion skip or successful receipt. |
| Resolved app restart | History and snapshots reloaded from Room; recovery still available. |
| Recovery after later local edit/delete/restore | Preview binds latest current frontier when created; old preview becomes stale. |
| Recovery target already current sole state | Explicit no-op; no unnecessary one-parent invalid event. |
| Repeated recovery confirmation | First commits; reused preview is stale and cannot duplicate the event. |
| Recovery across reconciled sources | Only Step 5 authorized continuation; otherwise identity review required. |
| Recovery would violate category/link/issue/dependency rule | Reject without writes and explain repair/review. |
| Recovery transaction interrupted | Original history/workspace/frontier unchanged; no partial new audit row. |
| Delayed package after recovery | Recovery descent makes delayed heads stale; no undo. |
| Save cancelled or stream close fails | No last-export update and no saved message. |
| Share chooser launches | “Share initiated; delivery is not confirmed,” never delivered. |
| Share/remote transport unavailable | Offline workspace/history remains usable; no automatic retry claim. |
| Malformed old conflict payload | History remains readable with unavailable-content label; no crash or guessed recovery. |
| Account switch during preview | Account-specific preview/recovery discarded; no cross-account apply. |

## 9. Tests to write and run

### 9.1 `SyncConflictPresenterTest`

1. `allChangedUserFieldsArePresentIncludingNotesAndLongText` — typed category/feature/bug fixtures and exact full values.
2. `unchangedFieldsAndInternalHashesDoNotAppearAsContentEdits`.
3. `deletionStateOriginAndTimestampArePresentedIndependently` — missing values remain unknown.
4. `identityProposalUsesExplicitReconciliationAndKeepSeparateActions`.
5. `staleOrCompetingProposalHasNoEnabledDefaultResolution`.
6. `deletionImpactListsEveryDependentInDeterministicOrder`.
7. `malformedSnapshotProducesUnavailableContentWithoutThrowing`.
8. `recoveryPreviewContainsCurrentAndRecoveredDiffsAndFrontierTokens`.
9. `keepSeparateCopyExplainsAssignedSuffixIndependentLineageAndPackageRetry`.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.SyncConflictPresenterTest'
```

### 9.2 `DeviceSyncRecoveryTest`

1. `resolvedConflictHistoryAndBothSnapshotsSurviveReopen`.
2. `recoveryPreviewIsReadOnlyAndBindsCurrentSealAndFrontier`.
3. `recoverLosingEditCreatesResolveWithCurrentAndLosingParents`.
4. `recoveryAfterLaterEditUsesLatestCurrentHeadNotSupersededResolutionHead`.
5. `recoverDeletionAndRecoverLiveVersionConvergeOnBothDevices` — both directions and reopen.
6. `delayedPackagesCannotUndoRecovery`.
7. `reusedRecoveryPreviewIsRejectedWithoutDuplicateEvent`.
8. `originalResolvedConflictIsUnchangedAndRecoveryAuditReferencesIt`.
9. `reconciledCategoryRecoveryUsesAuthorizedContinuationAndRetainsProjection`.
10. `recoveryCannotJoinPreviouslyUnreconciledIdentity`.
11. `changedCategoryFeatureBugOrIssueDependencyRejectsRecoveryWithoutWrites`.
12. `recoveryFaultInjectionRollsBackEventWorkspaceHeadsSealAndAudit`.
13. `recoveryWritesNoImportReceiptOrLastImportStatus`.
14. `alreadyCurrentRecoveryReturnsNoOpWithoutInvalidOneParentEvent`.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest --tests 'dev.repositorytracker.DeviceSyncRecoveryTest'
```

### 9.3 Export, plan, and regression suites

Add to `SyncIoTest.kt`:

- `saveIsRecordedOnlyAfterOutputStreamClosesSuccessfully`;
- `saveCancellationAndWriteFailureRecordNothing`;
- `shareLaunchRecordsShareInitiatedNotDelivery`;
- `shareLaunchFailureAndExportCreationRecordNothing`.

Add to `DeviceSyncTest.kt`:

- `changedDeletionImpactRequiresFreshConfirmation`;
- `identityProposalAndResolvedHistoryRemainAccountScoped`;
- `applyTimeDeletionImpactDivergenceRollsBackWithoutAppliedReceipt`.

Run:

```sh
./gradlew --no-daemon :app:testReleaseUnitTest \
  --tests 'dev.repositorytracker.SyncIoTest' \
  --tests 'dev.repositorytracker.DeviceSyncTest' \
  --tests 'dev.repositorytracker.DeviceSyncIdentityTest' \
  --tests 'dev.repositorytracker.SyncReceiptLedgerTest' \
  --tests 'dev.repositorytracker.DeviceSyncRegressionTest' \
  --tests 'dev.repositorytracker.WorkspacePersistenceTest'
```

### 9.4 `DeviceSyncUiTest` and existing journeys

Instrumentation tests:

1. `conflictReviewShowsBothOriginsTimesDeletionStateAndExpandableLongText`.
2. `identityReviewRequiresExplicitReconcileOrKeepSeparateChoiceAndShowsSuffixRetry`.
3. `importPreviewExposesCompleteDeletionDependentList`.
4. `resolvedHistoryRecoveryRequiresConfirmationAndReportsCompletion`.
5. `staleAndErrorStatesHaveReadableSemanticsAndDoNotSubmitTwice`.
6. `largeFontLongNamesAndEmptyHistoryRemainNavigable`.
7. `saveShareMessagesDoNotClaimDelivery` where intent/SAF fakes support deterministic instrumentation.

Run with a supported emulator/device:

```sh
./gradlew --no-daemon :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.repositorytracker.DeviceSyncUiTest

./gradlew --no-daemon :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.repositorytracker.DeviceJourneysTest
```

### 9.5 Full host and Actions

```sh
./gradlew --no-daemon --continue :app:testReleaseUnitTest :app:lintRelease
```

Run **Android local test APK** at the exact pushed full candidate SHA and record all jobs. Emulator instrumentation is required automated evidence; optional manual hardware observations are not part of Step 7 or Step 8 acceptance.

## 10. Acceptance criteria for the overseer

Mark each `pass`, `fail`, or `cannot verify by reading`; do not run anything.

1. `SyncConflictPresenter.kt` is pure and covers every changed user-maintained field for category/feature/bug, including complete notes/long text.
2. UI shows each side’s own origin/timestamp/deleted state independently and labels timestamps diagnostic rather than causal.
3. Identity proposals have explicit reconcile/keep-separate actions; keep-separate copy explains the assigned suffix, independent local edit, and package retry, and no name-only/default merge control exists.
4. Accepted, separate, stale, superseded, and competing proposals cannot be silently resolved by an enabled default action.
5. `MergePlan.deletionImpacts` contains every affected dependent and participates in exact preview comparison.
6. Import preview exposes the complete dependent list, and apply-time divergence rolls back rather than silently skipping.
7. Resolved conflict history is loaded from Room and survives reopen; original resolved rows are not mutated by recovery.
8. `previewConflictRecovery` is read-only and captures the current seal/full frontier and selected reviewed evidence.
9. Ordinary recovery writes a multi-parent `resolve` joining current heads and recovered evidence; no direct workspace-only recovery path exists.
10. Reconciled-category recovery delegates to Step 5 authorization; an unreconciled source cannot be joined through recovery.
11. Recovery adds a new resolved audit row referencing the original and writes no import receipt or last-import status.
12. Reused/stale recovery previews and dependency-invalid recovery have no-write tests; reused preview cannot duplicate events.
13. Delayed-package and two-device recovery tests prove causal convergence after reopen.
14. `ExportOutcome` contains only `SAVED` and `SHARE_INITIATED`; save/share messages and call sites match actual stream/chooser outcomes.
15. Package creation, cancellation, write/close failure, and share-launch failure have tests proving no export bookkeeping update.
16. No UI string or persistent status claims share delivery, authenticated packages, background sync, or full backup.
17. Compose semantics/accessibility, large text, long content, busy/error/stale states, and account-switch cleanup have instrumentation coverage.
18. Room remains v8 and wire schema remains 3; no local-delete policy, GitHub publication, receipt authority, or causal merge rule was changed accidentally.
19. The three acceptance methods remain unchanged and the report shows them plus Step 5/6 suites passing with actual output.
20. Full host and exact-SHA Actions results are recorded; emulator results are not mislabeled as physical-device evidence.
21. `docs/plans/reports/step-07-report.md` contains changed files, commands/results, unrun items, UI evidence, remaining risks, and Step 8 readiness.

## 11. Worker completion report checklist

Create `docs/plans/reports/step-07-report.md` with:

- [ ] Starting/final SHA, branch, Step 6 report reviewed, and changed files grouped by presenter/service/UI/tests/docs.
- [ ] `Room = 8`, `wire = 3`, `migration = none`, `remote auto-apply = none`.
- [ ] Field inventory covered by the presenter for each record type and how full long text is exposed.
- [ ] Identity action labels and the exact service method each action calls.
- [ ] One deletion-impact example proving every dependent is included in preview equality and UI model.
- [ ] One recovery example with original conflict ID, current heads, recovered head, new event operation/parents, new audit key, and unchanged original status.
- [ ] Recovery rollback/reopen/delayed-package results and proof no import receipt was written.
- [ ] Save/share call-site timeline and actual messages; explicit statement that delivery is unknown.
- [ ] Instrumentation test names/results, emulator/device model/API, accessibility coverage, and anything not run.
- [ ] All exact host commands, exit statuses, test counts/failures/errors/skips, and unchanged acceptance results.
- [ ] Actions URL/SHA and per-job results; optional physical observations, if any, are labelled separately and are not required for completion.
- [ ] Modified existing tests and rationale; no weakened/skipped acceptance assertion.
- [ ] Remaining UX/product risks and explicit Step 8 readiness.

## 12. Risks and open questions

- **Recovery complexity:** current heads may have moved far beyond the original resolution. Mitigation: bind the current frontier, include it as a parent, and test later edits/deletes/restores.
- **Identity confusion:** recovering content must not create new identity equivalence. Mitigation: only Step 5 authorized continuation can cross sources.
- **UI completeness:** a generic JSON diff can expose internal fields while omitting meaningful typed labels. Mitigation: serializer-field inventory tests and a pure presenter.
- **Deletion policy confusion:** imported and local delete behavior differ. Default: preserve and explain; owner input is isolated in [99-open-questions.md](99-open-questions.md).
- **False delivery/accessibility claims:** chooser launch and emulator snapshots prove neither delivery nor every physical accessibility scenario. Keep exact wording; optional manual accessibility checks may supplement but never gate completion.

## 13. Cloud-readiness note

All review and recovery actions produce the same portable events and identity decisions whether the original package arrived by file or `SyncRemoteTransport`. UI state contains no backend document paths, server timestamps, auth sessions, or conflict policy. A later remote backend therefore changes only how review data arrives, not how recovery propagates. Save/share truthfulness remains separate from any future backend acknowledgement; a future upload acknowledgement must also avoid claiming another device applied the package.

## 14. Hand-off to Step 8

Step 8 can assume:

- open/resolved/identity review and recovery have persisted-state and instrumentation tests;
- recovery emits causal events and delayed-package regressions exist;
- deletion impacts are material preview data;
- export/save/share states are truthful and tested;
- Step 5/6 identity, receipt, transport, and acceptance suites are required regression inputs;
- full automated permutation/fuzz, migration-authenticity, CI-trigger, documentation, and release checks remain Step 8 work; physical-device checks are optional and non-blocking.

Step 8 must verify the complete system rather than infer reliability from these individual suites.
