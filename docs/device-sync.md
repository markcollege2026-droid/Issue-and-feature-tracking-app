# Device sync: manual workspace transfer between Android devices

Repo Ledger can exchange locally maintained workspace data between two Android devices without a
server, an account service or Firebase. You export a signed-by-content sync package on one device,
move the file however you like (share sheet, USB, cloud drive folder you control, messaging app),
and import it on the other device. Repeat in the opposite direction to exchange changes the other
way. Neither device is permanently authoritative.

This is synchronization, not backup-and-restore: records keep stable IDs, every change carries a
revision, deletions propagate as tombstones, and simultaneous edits on both devices become
conflicts that preserve both versions for your review.

## Quick workflow

1. On Device A, open **Workspace settings → Device sync → Export package** (or **Share package**)
   and save/share the JSON file. A sensible filename such as
   `repo-ledger-sync-2026-12-06-ab12cd34.json` is suggested.
2. Transfer the file to Device B using Android sharing, a cable, or any file store you trust.
3. On Device B, open **Workspace settings → Device sync → Import sync package**, pick the file,
   review the preview, and confirm **Import and merge**.
4. Later, do the same in reverse: export on B, import on A.

Re-importing the same package is safe: it is recognised by its package ID and changes nothing.

## What synchronizes

For the signed-in GitHub user, across all locally stored repositories:

- Categories (including order).
- Features and removals, including status, difficulty, planning fields, archive state, links to
  other features (`linkedSimpleId`), and their category.
- Bugs, including severity, status, notes, archive state, linked feature, and the GitHub issue
  they track (issue ID/number/URL).
- Deletions of the above, as tombstones.
- Minimal repository identity metadata (immutable repository ID, owner, name, URL) so records can
  be associated correctly and renames are recognised.

## What never leaves the device

- GitHub credentials of any kind: access tokens, refresh tokens, personal access tokens, GitHub
  App client secrets (the app has none), encrypted credential storage, and pending sign-in state.
  Packages containing credential-shaped material are rejected on import.
- The authentication method used on either device (GitHub App/Device Flow, browser, PAT, …).
- Local UI preferences, DataStore settings, WorkManager schedules.
- Sample workspace data (the sample account cannot be exported).
- Cached GitHub issue snapshots (`remote_issues`); refresh those from GitHub as usual.
- Link rows are rebuilt locally from synced feature/bug fields rather than transferred.

## Identity: GitHub IDs, not sign-in sessions

Synchronization identity is deliberately independent of authentication:

- **Account** = the immutable numeric GitHub user ID returned by GitHub when a credential is
  verified. It is the same no matter whether Device A used a GitHub App and Device B used a
  personal access token.
- **Repository** = the immutable numeric GitHub repository ID. Renaming a repository or moving it
  to another owner keeps the same identity; display names in packages are advisory metadata.

Changing sign-in method (for example replacing a PAT with GitHub App authorization for the same
account) therefore does not create a new sync identity, duplicate repositories, orphan records, or
invalidate revision history. A package for a different GitHub user is rejected even if a repository
name happens to match.

Record identity is the existing local UUID for categories, features and bugs. Two natural
identities are reconciled on import because two devices can create them independently:

- Categories also match by `(user, repository, nameKey)` — creating “Timers” on both devices merges
  into one category (the receiving device's ID wins; features are remapped to it).
- Bugs also match by `(user, repository, GitHub issue ID)` — tracking the same issue on both
  devices reconciles to a single bug instead of violating the uniqueness constraint.

## Package format (schema version 1)

UTF-8 JSON, currently limited to 16 MB and 100,000 envelopes:

```json
{
  "format": "repo-ledger-sync",
  "packageId": "3f9c…",
  "schemaVersion": 1,
  "createdAt": 1767225600000,
  "sourceDeviceId": "8b1e…",
  "gitHubUserId": 1234567,
  "repositories": [
    { "repoId": 7654321, "owner": "team", "name": "app", "url": "https://github.com/team/app" }
  ],
  "records": [
    {
      "schemaVersion": 1,
      "recordType": "feature",
      "recordId": "9d2f…",
      "gitHubUserId": 1234567,
      "gitHubRepositoryId": 7654321,
      "revision": 4,
      "baseRevision": 2,
      "baseHash": "sha256…",
      "contentHash": "sha256…",
      "modifiedAt": 1767220000000,
      "originDeviceId": "8b1e…",
      "deleted": false,
      "payload": { "id": "9d2f…", "userId": 1234567, "repoId": 7654321, "title": "…", "categoryId": "…", "…": "…" }
    }
  ],
  "tombstones": [ "same envelope shape with deleted=true and the last known payload" ]
}
```

- `revision` increases on every local change to that record on its origin device lineage;
  `baseRevision`/`baseHash` identify the last version known to be common with another device
  (advanced only by successful import or conflict resolution — never by export).
- `previousHash`/`previousRevision` identify the immediate predecessor version on the origin
  device, letting receivers recognize descendants and stale ancestors even when bases differ.
  Older schema-1 packages without these fields still import (null/0 ancestry).
- `contentHash` is SHA-256 of the canonical payload JSON and is verified on import. It is a
  corruption checksum, not a sender signature (see Limitations).
- `payload` is typed by `recordType` (`category`, `feature`, `bug`) and contains only
  user-maintained fields.
- Future format changes bump `schemaVersion`; packages from a newer version are rejected with an
  explanation instead of being partially applied.

## Merge and conflict rules

Import never wholesale-replaces the receiving workspace. For each record the planner compares
content hashes and recorded bases (never timestamps alone):

| Situation | Result |
|---|---|
| Record unknown locally | Added with its original ID and relationships |
| Identical content | Skipped (idempotent) |
| One side's current version is the other side's recorded predecessor | That side is a descendant: fast-forward applied (covers delayed/out-of-order packages whose bases differ) |
| Only one side changed since the common version | That change is applied |
| Both sides changed since the common version | Conflict; both versions preserved, nothing overwritten |
| One side deleted, the other edited | Delete-versus-edit conflict; the edited data is preserved |
| One side deleted, the other unchanged | Deletion applied; tombstone stored |

Rules and safeguards:

- Categories are applied before features, and features before bugs; deletions run in reverse
  (bugs, features, categories). A feature whose category is unavailable, or a bug/feature whose
  linked record is unavailable, is reported as a dependency problem and skipped rather than
  creating a broken relationship.
- A category deletion that would strand locally kept features becomes a conflict instead.
- Deleting a feature unlinks dependent features/bugs locally (mirroring the existing delete
  behaviour) and records those unlinks as new revisions.
- Every physical deletion on either device writes a tombstone carrying the last known payload.
  Tombstones are exported with every package and are **retained indefinitely** in this version —
  they are only ever replaced by a newer tombstone for the same record. A future cleanup may drop
  a tombstone only after all known devices have acknowledged it.
- Conflicts are stored with both payloads, revisions, timestamps and origin devices. Resolve them
  in **Workspace settings → Device sync** with **Keep this device's** or **Use imported**. The
  losing version stays in the resolved conflict row. Resolution creates a fresh revision based on
  the other version, so the decision propagates on the next exchange instead of re-conflicting.
- Each envelope also carries the hash/revision of its immediate predecessor (`previousHash`).
  Exporting — including saving, sharing, cancelling or abandoning a package — never advances a
  record's common base, because creating a file proves nothing about receipt. Bases advance only
  when a version is successfully imported or a conflict is resolved, so an undelivered export can
  never make two independent edits look one-sided; they surface as a conflict with both versions
  preserved. The predecessor hash additionally lets the planner recognize descendants when bases
  legitimately differ (delayed or out-of-order packages, multi-device exchanges).
- Tombstones carry the last genuinely common version as their base, not the version that was
  deleted. If the deleter had unsynchronized edits, those edits are part of the deleted payload
  and the predecessor hash; a peer that edited independently therefore conflicts
  (delete-versus-edit) instead of being silently deleted, while an unchanged peer still accepts
  the deletion. An older package arriving after a deletion cannot resurrect the record: versions
  equal to the tombstone's base, predecessor or deleted payload are recognized as ancestors and
  skipped.
- Preview is strictly read-only. It writes nothing — no metadata repair, tombstones, conflicts or
  import history; missing metadata is synthesized in memory with the same rules the import uses.
  Confirming always re-validates and re-plans against the current database inside the import
  transaction, so a stale preview cannot authorize an unsafe import.
- Imports are atomic: validation, preview, then one Room transaction. A failure (corrupt file,
  account mismatch, constraint error) leaves the workspace unchanged and is not recorded as a
  successful import; the reason is shown in Device sync status.
- Successfully applied package IDs are recorded; re-importing the same package is a no-op.

All local mutation paths (create/edit/archive/restore/reorder/merge/delete for categories,
features and bugs, plus bug publish-state changes) update sync metadata. Records created before
device sync existed receive metadata lazily on first export or edit; no data is rewritten by the
migration itself.

## Database

Schema version 3 (`MIGRATION_2_3`) only adds tables; `MIGRATION_1_2` and all existing tables are
untouched and no destructive migration is used. Schema version 4 (`MIGRATION_3_4`) only adds
nullable/defaulted ancestry columns (`previousHash`/`previousRevision` on records and tombstones,
and the remote base/predecessor on conflicts); existing rows keep working with null/0 ancestry.

- `sync_meta` — per-record revision, base revision/hash, content hash, predecessor hash/revision,
  modified time, origin device.
- `sync_tombstones` — deletion revision, genuine common-base revision/hash, predecessor
  hash/revision, origin device, last known payload.
- `sync_conflicts` — both versions plus the remote version's base and predecessor ancestry,
  resolution status/outcome.
- `sync_imports` — applied package IDs with source device, schema version and result summary.
- `sync_device` — this installation's stable random device ID (generated once).
- `sync_state` — last export/import times and last rejection, shown in the UI.

## Architecture and future Firebase transport

Responsibilities are separated so transport can change without touching the data model:

- `SyncPayload.kt` — package/envelope/payload types, canonical encoding, hashing, defensive
  validation (`SyncPackageCodec`). No Android dependencies.
- `SyncMerge.kt` — the pure merge planner (`SyncMergePlanner`). No Android, Room or Firebase
  dependencies; accepts validated packages and produces a deterministic plan.
- `DeviceSync.kt` — Room persistence: metadata recording (`SyncRecorder`), export, transactional
  apply, conflict resolution, exchange status.
- `TrackerStore.kt` — existing mutation paths; records sync metadata as it writes.
- `SyncUi.kt` / `LedgerViewModel.kt` — Storage Access Framework pickers, share intent, preview
  and conflict UI. File IO never enters the merge engine.

No Firebase dependency, configuration or network code was added. When Firebase transport is
introduced later, the intended mapping is: upload each envelope (records and tombstones) keyed by
`(gitHubUserId, gitHubRepositoryId, recordType, recordId)` with its revision/hash fields, download
changed envelopes for the user's scope into a `SyncPackage`, and pass them through the same
validation and `SyncMergePlanner`. Room entities and merge rules contain no Firebase assumptions.

## Limitations

- Manual file transfer only; there is no background or automatic synchronization.
- Tombstones are retained indefinitely (safe, but storage grows with deletions over years).
- Bugs cannot be permanently deleted from the current UI (archive/restore only); tombstone
  handling for bugs is implemented for imported deletions and future paths.
- A package is only as trustworthy as its file: the SHA-256 content hashes are an integrity
  checksum — they detect accidental corruption and payload/envelope inconsistency, but they are
  **not** a signature and do not authenticate the sender (anyone can recompute them), and anyone
  holding the file can read the workspace data in it. Transfer it only through channels you trust;
  do not post packages publicly.
- “Open in another app” is supported by picking the received file through Android's file picker;
  there is no deep-link/view-intent registration for sync files.
- Repository-specific export is not offered yet; the format already scopes every envelope by
  repository ID so it can be added without a format change.
- Automated tests simulate two devices with independent databases. They are not a substitute for
  the physical two-device checklist in `docs/device-testing.md`.

## Recovery

- **Rejected package:** nothing was applied. Read the reason in Device sync status, export a fresh
  package from the other device, and import that instead.
- **Wrong account:** import is refused when the package's GitHub user ID differs from the active
  account. Switch to the matching account first; do not rename repositories to force a match.
- **Newer-version package:** update Repo Ledger on this device, then import again.
- **Conflicts you do not recognize:** both versions are shown in Device sync. Resolving either way
  keeps the other version in conflict history; records are never silently discarded.
- **Interrupted import:** imports are transactional, so a partial import cannot be observed.
  Simply import again (the same package ID remains unrecorded until an import succeeds).

## Hardening review: evaluating the other agent's architecture (read-only)

Before the hardening changes below, Agent A's implementation (`arena/9c9fe8df-…`) was inspected
read-only for two specific ideas. No code was copied and B's merge engine was not replaced.

- **Previous-revision ancestry (adopted, adapted).** A stores the immediately previous payload
  with each journal record and never advances it on export, which is the correct instinct: export
  proves nothing about receipt. B adopts the same principle in hash form — envelopes and metadata
  now carry `previousHash`/`previousRevision` alongside the last genuinely common base, and export
  advances nothing. Full previous payloads are unnecessary because the planner only needs equality
  checks against local hashes.
- **Explicit Link records (rejected).** A syncs `Link` rows as records. In B, every `Link` row is
  derived at save time from synced fields (`Feature.githubUrl`, `Feature.linkedSimpleId`,
  `Bug.issueUrl`, `Bug.linkedItemId`, plus the publish link from `Bug.issueUrl`); there is no
  user interface that creates a free-standing link, and the `links()` helper deletes and recreates
  rows with fresh UUIDs on every edit, so Link IDs are not stable user data. B therefore rebuilds
  links deterministically on import from the synced fields (covered by tests comparing derived
  link sets in both directions) instead of transferring redundant, churn-prone rows.
- **A's `resolvedConflictId` propagation** was not adopted: B's resolution already propagates by
  recording the rejected version as the new base, which the hash ancestry checks can verify.
