# Repo Ledger device-testing protocol

All rows start **Not Tested — not independently verified on a device**. Change each to **Pass**, **Fail**, or **Not Tested** and record what actually happened. Automated checks are separate: CI exercises JVM/Robolectric tests, lint, manifest checks, and APK signatures; none substitute for these device scenarios.

**Record:** APK version/commit and artifact job, device/model and Android version, screen/font size, network, sample or test account, test date. On failure, record the first divergent step, observed output, and whether reopening reproduces it. Redact tokens, device codes, and private repository data from reports. Screenshots of the app are intentionally blocked.

**Gate:** `E` = essential before a release decision. `S` = secondary usability/coverage. For conditional GitHub tests, note the prerequisite if not available. Failure severity in each row is the expected starting classification: `Critical` risks data or makes the app unusable, `High` breaks a major operation, `Medium` has a workaround, `Low` is cosmetic. Do not uninstall, clear storage, or overwrite an installation containing irreplaceable data. Use a spare phone/emulator/profile and a disposable GitHub repository for destructive and publishing tests. Use `app-release.apk` unless otherwise indicated. Compare known sample records and uniquely named test records, not just aggregate counts.

## 1. Installation and updates

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| INST-01 / E | Extract the primary artifact; on a clean test device install `app-release.apk`; launch, deny any unrelated permission prompt, then choose **Open sample workspace**. | Launch and initialization finish; repository list opens; no crash, unexplained permission, or stuck spinner. | — | Not Tested | Critical |
| INST-02 / E | Create a bug, feature, and removal named `Update A`; record their fields. Install the independent runner’s release APK over the first without uninstalling (or `adb install -r app-release.apk`). Open it. | Android accepts the install with no signature conflict. App opens and all three records are intact. | — | Not Tested | Critical |
| INST-03 / E | When the next higher-version stable-key APK is available, install it over the previous stable-key build without clearing data, reopen, and compare the sentinel records. | Normal update succeeds and retains data. Note a version downgrade or signer mismatch separately; never resolve by deleting real data. | — | Not Tested | Critical |
| INST-04 / S | On a disposable device with an old one-off-key APK, attempt the new APK update, then reopen the old app. | Android rejects the signer mismatch; the old dataset remains intact. | — | Not Tested | High |

## 2. Basic functionality

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| BASIC-01 / E | Open Timer App, visit **Bugs**, **Features**, **Removals**, and return to Repositories; open and dismiss Workspace settings and each editor. | Navigation and back behavior are predictable; labels agree across tabs, headings, menus, and buttons. | — | Not Tested | High |
| BASIC-02 / E | In each editor save a uniquely titled entry, tap it again, change its notes, save, reopen, then make a second change. Dismiss via close button, outside tap, swipe, and Back across repeated attempts; choose Cancel once and Discard once. | Saved fields persist. Each dirty dismissal asks first; Cancel keeps the draft and Discard retains the last saved record. | — | Not Tested | High |
| BASIC-03 / E | Archive one bug, feature, and removal using their menus. Toggle **Archived** and restore each; permanently delete only a disposable feature and archived removal, canceling the confirmation once first. | Only selected entries move or disappear, restores work, confirmation cancel leaves data intact. | — | Not Tested | Critical |
| BASIC-04 / S | Read each screen, modal, menu, error, and empty state while navigating. | Section is **Bugs**, instructions are functional, and no stray text or contradictory controls appear. | — | Not Tested | Low |

## 3. Bugs and severity

For BUG-01–04: open **Bugs → New bug**, enter the name below and a description, select the specified severity, save, switch to Features and back, and open the record. Edit to the second severity; close and reopen the app. Select each severity in the list filter and verify inclusion/exclusion. Also ensure changing status does not change severity.

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| BUG-01 / E | Run the sequence for `Severity Critical`: Critical → High; set Closed. | Both severities are displayed at the right times; final High and Closed survive reopening. | — | Not Tested | High |
| BUG-02 / E | Run the sequence for `Severity High`: High → Medium; set Closed. | The filter moves the record from High to Medium; title, description, and Closed status survive. | — | Not Tested | High |
| BUG-03 / E | Run the sequence for `Severity Medium`: save without changing the default, then edit Medium → Low. | New default is Medium; Low persists on reopening. | — | Not Tested | High |
| BUG-04 / E | Run the sequence for `Severity Low`: Low → Critical; archive and restore afterward. | Low and Critical are legible without relying on color; restore retains Critical. | — | Not Tested | High |
| BUG-05 / E | With a separately provisioned v1 fixture APK signed with the current test key, create High and Critical records with notes/status, then install v2-schema APK in place. | Existing valid severity, status, archive state, and fields survive; invalid legacy values (fixture if available) become Medium. Leave Not Tested if a compatible fixture is unavailable; never uninstall your data to force this. | — | Not Tested | Critical |

## 4. Feature planning

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| FEAT-01 / E | Create a Simple feature with just a title; edit description, notes, priority, and category. Try saving a Hard feature with missing planning fields; fill the indicated fields and save. Reopen. | Defaults allow a simple save. Hard validation is inline; valid fields and both features persist. | — | Not Tested | High |
| FEAT-02 / E | Create categories A/B, put features in both, reorder B above A, rename A, then merge A into B. Use category filters before and after. | Feature IDs/data survive, order and names update, collapsed/empty groups remain manageable, removed filter does not hide all items. | — | Not Tested | Critical |
| FEAT-03 / E | Select two features via item menus and bulk-move, change status, archive, then restore. Confirm an unrelated feature is unchanged. | Exactly the selected entries change, with no title or notes overwritten. | — | Not Tested | High |
| FEAT-04 / S | Add an empty category; collapse and expand it, use its add action, enter a long multiline description and link, save, then reboot and inspect. | The add action selects the category; preview can truncate but the editor retains the complete text and link. | — | Not Tested | Medium |

## 5. Removal backlog

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| REM-01 / E | Create `Retire test setting` with reason, affected area, risk and replacement. Change status to Approved, reopen and verify. | All fields persist, and the record appears only in Removals. | — | Not Tested | High |
| REM-02 / E | Check the active removal menu; archive it, open Archived, cancel permanent deletion, then confirm for this disposable record. Inspect unrelated records. | No permanent delete for active removals; cancel retains item, confirm deletes only it. | — | Not Tested | Critical |

## 6. Database and data survival

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| DATA-01 / E | Save a bug, feature, removal and category; navigate away, Force Stop via Android Settings, relaunch, restart the phone, and relaunch. Compare each record and its fields. | Committed data survives all steps. Missing, reset, cross-account or duplicated records fail. | — | Not Tested | Critical |
| DATA-02 / E | Type an unsaved draft; rotate. On a test device, put the app in background, use `adb shell am kill dev.repositorytracker`, then return to the retained task from Recents (do not Force Stop for this check). | Retained task restores its editor, draft, and relevant navigation. A normal Force Stop need not restore an unsaved draft; committed data must survive. | — | Not Tested | High |
| DATA-03 / E | Compare sentinel records from INST-02/03 after an in-place update. If an equivalent stable-signed schema-1 fixture is available, perform BUG-05 as well. | All committed records and relationships survive. If no compatible v1 APK exists, record that limitation separately. | — | Not Tested | Critical |

## 7. GitHub authentication

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| AUTH-01 / E | Set up a read-only Device Flow GitHub App with two permitted repos, one private. Tap Connect, enter its public Client ID, authorize the one-time code in the browser, and return. | Correct account and both permitted repos appear; private visibility is correct. No token, password, or client secret requested. | — | Not Tested | High |
| AUTH-02 / E | Try a numeric ID, an invalid GitHub App ID, an app with Device Flow off, and a declined or expired device code. Reconnect with the valid setup. | Validation or recovery messages are actionable; no crash, permanent spinner, or local data loss. | — | Not Tested | High |
| AUTH-03 / E | With local data saved, revoke Repo Ledger’s test GitHub App authorization on GitHub, refresh, then reconnect as the same account. | Reconnect prompt appears; cached data remains available and resumes sync after authorization. | — | Not Tested | Critical |
| AUTH-04 / E | Create a distinct record under account A. Connect as account B in the browser and inspect its workspace; switch back to A. | A’s private repositories and records never appear for B. A’s data returns on reconnect. | — | Not Tested | Critical |

## 8. Issue import and synchronization

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| SYNC-01 / E | Use a repository with >100 issues and locate an older issue known to be beyond page 1. Open Bugs → GitHub issues, sync, search it, track it, set severity and notes, sync twice. | Older issue imports; no duplicate; local fields survive. The GitHub open count can include pull requests, so compare like-for-like. | — | Not Tested | High |
| SYNC-02 / E | Load a snapshot online. Turn on airplane mode and try sync. Reconnect and interrupt a large refresh mid-pagination by shutting off all network access. Restore connectivity and refresh again. | Saved issues remain available during failure; successful reconnect shows complete updated data without erasing notes. If interruption timing is uncertain, record that part as Not Tested. | — | Not Tested | Critical |
| SYNC-03 / S | Filter by state, label, assignee and milestone. Toggle **Include pull requests** and check a known PR. If a controlled test environment can return a rate limit, trigger one without exhausting GitHub’s public limits. | Filters match, PR visibility follows settings, and rate limiting leaves the cache intact with recovery guidance. | — | Not Tested | Medium |

## 9. Issue publishing

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| PUB-01 / E | Use a disposable repo. Verify Publish is absent with read-only auth; authorize a separate write GitHub App under the same account. Open Create GitHub issue and cancel. Then confirm once. | No issue on cancel. Exactly one issue is created with the entered title and content, and the local bug links to its issue number. | — | Not Tested | Critical |
| PUB-02 / E | Check the linked bug menu. Disable or revoke write authorization, then try a different local bug when allowed. | Linked item cannot post again. Revoked write access does not erase local data or authorize a post. | — | Not Tested | High |
| PUB-03 / E | In a controlled disposable repo, interrupt the connection after confirming a post. If the response is ambiguous, reopen app; check GitHub before retry, then sync. | An ambiguous response blocks another POST. If GitHub accepted the post and retained the marker, sync links it. If it did not, an explicit warning and confirmation are required before allowing a retry. If the response can’t safely be interrupted, leave this Not Tested. | — | Not Tested | Critical |

## 10. Offline and recovery

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| OFF-01 / E | With data cached, enable airplane mode; force-close and reopen. Browse repos and Bugs, edit notes/severity, add a feature and removal, then relaunch offline. | Offline label appears; cached data and new edits remain readable and intact. | — | Not Tested | Critical |
| OFF-02 / E | Restore internet, refresh repositories and issues, then open the records edited offline. | Sync finishes or provides an actionable error; local edits are neither uploaded unexpectedly nor lost. | — | Not Tested | Critical |

## 11. Background behavior

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| BG-01 / E | Enable background refresh and open a repo once. Change a disposable issue remotely, background the app, and wait for an eligible WorkManager run. Return and check the imported issue and local notes. | Remote changes are imported when Android schedules eligible work; notes persist. Do not treat an exact hourly interval as guaranteed. | — | Not Tested | High |
| BG-02 / S | Start sync and background the app. Lose network, return, then reconnect; try force-stopping and reopening. Repeat with Battery Saver enabled. | No crash or lost records. Network and OS delays are respected; reopening allows manual recovery. | — | Not Tested | Medium |

## 12. UI quality and accessibility

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| UI-01 / S | Use a small screen and large font; try a long repo/title/description in each tab. Open dialogs, bring up the keyboard, scroll to Save, and rotate. | Essential labels and actions remain reachable without overlap or clipped critical information. | — | Not Tested | Medium |
| UI-02 / S | Use TalkBack and a hardware keyboard if available. Traverse settings, tabs, filter chips, severity field, item menus, and dialog buttons in both themes. | Controls have meaningful labels, focus order is usable, and active status/severity is not conveyed by color alone. | — | Not Tested | Medium |
| UI-03 / S | In a repo with no records open all tabs, then search for a nonexistent string; disconnect and trigger a recoverable error. | Empty, no-match, offline, and failure states are distinct, concise, and actionable without redundant filler. | — | Not Tested | Medium |

## 13. Stability

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| STAB-01 / E | Spend at least 30 minutes alternating edits, searches, tab switching, relaunches, and sync in two repos. Keep a short list of expected counts and sentinels. | No crash, freeze, permanent spinner, duplicate, lost edit, incorrect count, or unexpected account/navigation change. | — | Not Tested | High |
| STAB-02 / S | Repeat small batches of save/archive/restore while a large test issue import runs, then close and reopen. | Records and counts converge consistently; no actions silently revert edits. | — | Not Tested | High |

## Configured browser OAuth (additional essential cases)

Run only against an operator-provisioned test broker and disposable GitHub Apps/repos. If the APK was built without a broker, leave these rows Not Tested and use AUTH-01 through AUTH-04 for Device Flow.

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| WEB-01 / E | On a configured build, tap Connect GitHub; verify the page is on `github.com`, authorize in the Custom Tab, then tap **Return to Repo Ledger**. | Android returns to Repo Ledger without a code-entry prompt; the correct read account and its installed repositories appear. | — | Not Tested | High |
| WEB-02 / E | Start sign-in, dismiss it, then try returning from the previous browser page. Repeat after Android kills the background task. | The stale return cannot change the account. Starting a new session works and existing Room data remains. | — | Not Tested | Critical |
| WEB-03 / E | On a configured write broker, authorize publishing first with a different GitHub user, then with the active read user. Test one post in a disposable repo. | The first attempt is rejected without affecting reading; only the second enables explicit publication. | — | Not Tested | Critical |
| WEB-04 / E | Interrupt internet immediately before tapping the App Link; then reconnect and use a new attempt or **Use Device Flow**. If the link opens a web page, inspect **Open supported links** and verify the TLS host's `assetlinks.json`. | Failure gives a recovery path without displaying credentials, hanging indefinitely, or replacing the active account. | — | Not Tested | High |

## Authentication lifecycle and PAT checks

Keep these **Not Tested** until performed on a real device and a disposable GitHub account/repository:

- **Device Flow return:** start reconnecting from a repository with an unsaved bug editor; copy the code, authorize in an external browser, and return via Recent apps. Verify that the same repository/editor/draft remains. Repeat by killing the background process before returning (do not clear application data); verify the pending session resumes before its deadline. Cancel and confirm the old attempt is not resumed.
- **Browser App Link:** use a private-signed build and disposable HTTPS domain/App. Compare the packaged callback host and APK SHA-256 certificate against the live host's `/.well-known/assetlinks.json`. Run `adb shell pm verify-app-links --re-verify dev.repositorytracker` then `adb shell pm get-app-links dev.repositorytracker`; require `verified` for the host. Finish the GitHub flow and tap **Return to Repo Ledger**. Repeat after killing the background process without clearing data. Verify state rejection, expiry, and cleanup on cancellation. Public test signers are unsuitable for a production App Link.
- **Rotation:** for each App flow, authorize an expiring GitHub App, sync near or after access-token expiry, and verify no repeated authorization prompt, then test a temporary network outage and a revoked grant. Confirm a broken write connection does not disable reading or cause a duplicate issue. Do not capture credentials in device or proxy logs.
- **PAT:** connect with a repository-restricted read-only fine-grained token; confirm the identity, browse and sync, then opt in to publication and observe GitHub reject a write. Replace it with an Issues read/write token and publish only in a disposable repository. Confirm removing the local token keeps Room data and does not revoke the token remotely. Verify switching to a second verified account does not mix local data.

## 14. Device sync (manual file transfer between two physical devices)

Automated JVM/Robolectric tests (`DeviceSyncTest`, `SyncPackageTest`) simulate two devices with independent Room databases and cover export/import round trips, idempotency, one-sided updates, concurrent-edit and delete-versus-edit conflicts, tombstone propagation, category merge safety, GitHub-issue reconciliation, immutable user/repository identity, authentication-method independence, credential-free packages, corrupt/future/malformed rejection, missing dependencies, transactional rollback, the v2-to-v4 migrations, and the hardening scenarios: an undelivered export must not make independent edits overwrite each other (both directions), a deletion after an unsynchronized edit keeps the genuine common base and conflicts with an independently edited peer, preview is proven read-only by full before/after snapshots (including a failed preview), confirmation re-plans against current state instead of trusting a stale preview, a delayed older package cannot overwrite a newer version, and derived link rows are rebuilt identically on import in both directions. **None of that is evidence that the physical workflow works.** Perform the rows below on two real Android devices before relying on device sync, and record device models, Android versions, APK versions/commits and the transfer method used. Use a disposable GitHub account/repository and uniquely named records; never use a real token in a test report (packages must not contain tokens — check with a text search before sharing a failing package).

Prerequisites for every row: the same GitHub account connected on both devices (any sign-in method), one shared repository visible on both, and Device sync status showing a stable device ID per device.

| ID / gate | Exact steps | Expected / failure signal | Actual result | Status | Failure severity |
|---|---|---|---|---|---|
| DSW-01 / E | On Device A create a category, a feature linked to a simple feature, and a bug linked to that feature. Export a package (save via the file picker), transfer it (share/USB/drive), and on Device B import it and confirm the preview. | Preview counts match (new records), IDs and links are preserved on B, no relationship is broken. | — | Not Tested | Critical |
| DSW-02 / E | Repeat DSW-01 in reverse: edit the feature on B, export on B, import on A. Then re-import the first package on B again. | B's edit reaches A; re-importing the old package changes nothing and reports already-imported. | — | Not Tested | Critical |
| DSW-03 / E | With the record synced to both, edit the same feature's notes differently on each device without syncing. Exchange A→B. | B keeps its own text, an unresolved conflict appears in Device sync with both versions visible, and nothing is silently overwritten. Resolve with each button on two conflicts. | — | Not Tested | Critical |
| DSW-04 / E | Sync a feature to both. Delete it on A and edit it on B. Exchange A→B, then (fresh synced record) delete on B and edit on A, exchange B→A. | Delete-versus-edit conflicts preserve the edited data on the receiving device; resolving "accept imported deletion" removes it and resolution propagates on the next exchange. | — | Not Tested | Critical |
| DSW-05 / E | On A merge a category into another and export to B. Separately, keep a B-only feature in a category A merges away, then exchange A→B. | Merged features land in the destination category on B; the B-only feature's category is not deleted under it — a conflict is shown instead. | — | Not Tested | High |
| DSW-06 / E | Sign in on A with the GitHub App flow and on B with a PAT (or vice versa), sync a workspace A→B, then replace the token/method on one device with the other method for the same account and sync again. | Both exchanges succeed with no duplicate categories/features/bugs and no re-import prompt; repository identity survives a GitHub-side rename of the test repository. | — | Not Tested | Critical |
| DSW-07 / E | Try to import A's package while B is signed into a different GitHub account; then try a truncated/corrupted copy of the package. | Both are rejected with a readable reason in Device sync status; B's workspace is byte-for-byte the records it had before (spot-check titles). | — | Not Tested | Critical |
| DSW-08 / S | Export via **Share package** through at least one other app, and import a package received from another app via the file picker (for example from Downloads or a chat attachment saved to files). | Sharing offers real targets without broad permissions; the received file can be picked, previewed and imported. | — | Not Tested | Medium |
| DSW-09 / S | Kill the app mid-preview, rotate during preview/conflict review, and run the exchange with large-font/small-screen settings. | No partial import, no lost preview state that duplicates records, and conflict actions remain reachable. | — | Not Tested | Medium |
