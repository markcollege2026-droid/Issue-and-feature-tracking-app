# Device sync: manual workspace transfer between Android devices

> **NOTICE — Stage 4 supersession.** The controlling source of truth for Stage 4 scope,
> behavior, invariants, compatibility, capacity, and acceptance criteria is
> [`docs/stage-4-decisions-and-implementation-record.md`](stage-4-decisions-and-implementation-record.md).
> Where this document conflicts with that record (for example, schema-1/2 compatibility, a
> schema-2 fallback, or a legacy export), the conflicting Stage 4 content is superseded and
> must not be treated as permission to restore it. This notice does not change Stage 5 or
> later-stage requirements.

> **Status (owner decision, 2026-12-23):** The only supported exchange is the schema-3 event
> package: both devices exchange the recorded event graph, so ancestry is proven, equal states
> join their histories, and concurrent or unknown versions become explicit conflicts instead of
> timestamp guesses. Schema-1/2 files and in-memory packages are rejected with a clear error and
> no writes, the explicit legacy export no longer exists, and the default export never silently
> downgrades to schema 2 — if a schema-3 package cannot be built safely (damaged seal, malformed
> or drifted frontier, missing event, envelope/graph disagreement, or over the safe limits) the
> export fails with an actionable error and no file is produced. There is no previous-version
> migration and no history compaction: an over-limit workspace simply cannot export until its
> history fits the safe limits. Do not rely on device sync as a backup. Keep independent copies of
> important data.

## Stage 3: local event history (shipped)

Since Room v8 every editor, list, publication and refresh action is recorded atomically on this
device: one event per changed record, parent edges chosen only from sealed history, and a journal
that detects writes which bypassed the coordinator. Imports and conflict accepts are recorded as
**parentless legacy boundaries** that keep the previous head visible instead of inventing
ancestry. Preview no longer blocks packages because a record has history; instead each record's
*preview token* (its sealed event ID) is re-checked at confirmation, and a token that changed
since preview refuses that confirmation with a clear message. A record whose payload cannot be
encoded is marked with an `unrecordable:` reason on its seal, still commits, and can be edited
later normally.

**Before installing this build:** export a sync package from your current install. v8 adds tables
only, but an older build cannot open a v8 database (no downgrade path) — it fails to open rather
than deleting data. The export keeps your records; it does not keep event history.

Physical-device verification of the upgrade, first edit, import and reopen is still required from
the owner; JVM/Robolectric and emulator runs do not substitute for it.

## Stage 4: event-graph exchange (shipped)

Schema-3 packages carry every record's event history (create/edit/delete/restore/resolve events
and their parent edges), so the receiving device compares **frontiers** (each record's full set of
heads) instead of guessing ancestry from content hashes:

- Incoming history that is a proven ancestor of what this device already has is a no-op; an
  already-seen head with identical content is a no-op. Re-importing a completed package never
  changes anything.
- When both devices hold the same canonical payload **and** the same live/deleted state for
  concurrent versions, the histories **join** without a conflict. The same payload with differing
  live/deleted state is a conflict, never a silent merge.
- Unknown or concurrent ancestry with any content difference becomes an **event conflict** keyed
  by the two reviewed head events (`event:<local>:<incoming>`). Timestamps, revisions and device
  IDs never break ties; both versions stay stored until the user decides.
- Resolving **Keep this device's** or **Use imported** writes a resolve event whose parents are
  exactly the two reviewed heads, so the decision itself becomes history and propagates by
  ordinary fast-forward on the next exchange. Delete-versus-edit conflicts resolve the same way.
- Each device's own pre-sync baseline checkpoints are anchors of local history only; they never
  cause automatic joins with incoming history.
- Every import and every resolution commits in one transaction: a failed import leaves the
  workspace exactly as it was.

Repeated content, deletion/restoration and remapped IDs are unambiguous on this path because
versions have unique event IDs. The hash-based rules below no longer sit on any import path:
schema-1/2 files are rejected (see the format section above), and schema-3 packages whose
records and event graph disagree are rejected by preview/import **before any transaction**
(Stage 4 targeted corrections) — the hash planner survives only as a directly unit-tested
library, never as a merge route.

Repo Ledger can exchange locally maintained workspace data between two Android devices without a
server, an account service or Firebase. You export a checksum-verified sync package on one device,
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

Re-importing a completed package is a no-op. New import records also bind the package ID to a
canonical content digest and reject reuse with different contents; older import records lack that
digest and retain their legacy duplicate behavior. A digest detects changes, not the sender's identity.

## What synchronizes

For the signed-in GitHub user, across all locally stored repositories:

- Categories (including order).
- Features and removals, including status, difficulty, planning fields, archive state, links to
  other features (`linkedSimpleId`), and their category.
- Bugs, including severity, status, notes, archive state, linked feature, and the GitHub issue
  they track (issue ID/number/URL).
- Deletions of the above, as tombstones.
- Repository identity and advisory metadata: the immutable numeric repository ID is stable;
  owner, name and URL are descriptive fields and may be empty when no local metadata is available.

## What never leaves the device

- GitHub credentials of any kind: access tokens, refresh tokens, personal access tokens, GitHub
  App client secrets (the app has none), encrypted credential storage, and pending sign-in state.
  Packages containing some credential-shaped material are rejected on export and import. This
  heuristic can reject harmless examples and cannot detect every secret; inspect notes before sharing.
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

Record identity is the existing local UUID for categories, features and bugs. Category names
are not identity: independently created categories with the same name are not silently merged.
Such a collision blocks the import and requires review. Tracked bugs may still reconcile by
scoped GitHub issue ID. A package may contain a new live record and an older tombstone with the
same natural key. Older application versions that only understand schema-1/2 cannot participate
in this exchange at all — both devices must run the current baseline (see the format section
above).

## Package formats: schema 3 only (schema-1/2 rejected since 2026-12-23)

The **only export** is schema 3: the record and tombstone envelopes shown below (as the in-memory
carrier) plus the full event graph (events with parents and payload hashes, declared heads, and
explicit external boundary references), with each declared repository's `WireRepoRef` fields
present in the file. Owner, name and URL values may be empty when local metadata is unavailable;
import can therefore create a placeholder with blank descriptive metadata, keyed by repository ID,
and an existing local repository row is not overwritten by that placeholder.
See `docs/sync-package-v3.md` for the codec contract and its limits. There is no legacy export:
`exportLegacyPackage` was removed with the 2026-12-23 compatibility policy. Imports accept
schema 3 only — a schema-1/2 file is rejected during decoding before any parse side effect, and a
schema-1/2 package object passed to `preview`/`importPackage` is rejected before any transaction;
both paths write nothing (no rows, events, heads, seals, conflicts or import receipts). A schema-3
file that cannot be decoded or validated is likewise rejected with no writes.

The schema-2 envelope shape (retained as the in-memory carrier and digest format; no file is
written in this shape anymore), UTF-8 JSON, currently limited to 16 MB and 100,000 envelopes:

```json
{
  "format": "repo-ledger-sync",
  "packageId": "3f9c…",
  "schemaVersion": 2,
  "createdAt": 1767225600000,
  "sourceDeviceId": "8b1e…",
  "gitHubUserId": 1234567,
  "repositories": [
    { "repoId": 7654321, "owner": "team", "name": "app", "url": "https://github.com/team/app" }
  ],
  "records": [
    {
      "schemaVersion": 2,
      "recordType": "feature",
      "recordId": "9d2f…",
      "gitHubUserId": 1234567,
      "gitHubRepositoryId": 7654321,
      "revision": 4,
      "baseRevision": 2,
      "baseHash": "sha256…",
      "contentHash": "sha256…",
      "previousHash": "sha256…",
      "previousRevision": 3,
      "ancestorHashes": ["sha256…", "sha256…"],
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
- `previousHash`/`previousRevision` retain the immediate predecessor metadata from earlier
  schema-1 packages. Schema 2 adds `ancestorHashes`, a bounded list of up to 128 distinct SHA-256
  payload hashes known to precede this version. It is ordered nearest-first when exported; hashes
  are content identities, not sender-authenticated claims. `baseHash` remains a separate field and
  may fall outside (and therefore be absent from) a full 128-hash history window. Its absence from
  `ancestorHashes` is not proof of ancestry: only exact base/predecessor matches or retained lineage
  establish a relationship; otherwise the planner uses its conservative conflict rules. Schema-1/2
  files are rejected outright (owner decision 2026-12-23); these fields survive only in the
  in-memory carrier and digest format, and no file carries a schema-1/2 root version anymore.
- `contentHash` is SHA-256 of the canonical payload JSON and is verified on import. It is a
  corruption checksum, not a sender signature (see Limitations).
- `payload` is typed by `recordType` (`category`, `feature`, `bug`) and contains only
  user-maintained fields.
- Future format changes bump `schemaVersion`; packages from a newer version are rejected with an
  explanation instead of being partially applied.

## Merge and conflict rules

Import never wholesale-replaces the receiving workspace. For schema-3 packages the planner
compares event frontiers and exact event bytes; a package that fails the event-path consistency
check is rejected before any transaction — no legacy merge path is routed for schema-3
(Stage 4 targeted corrections), and no schema-1/2 file reaches any planner. Timestamps alone
never decide anything:

| Situation | Result |
|---|---|
| Record unknown locally | Added with its original ID and relationships |
| Identical content | Skipped (idempotent) |
| Concurrent versions with the same payload and the same live/deleted state | The histories join without a conflict (schema 3; requires both to match — payload **and** deleted flag) |
| One side's content hash appears in retained ancestry | Not reachable from any import: schema-1/2 files are rejected (2026-12-23) and unusable-graph schema-3 packages are rejected pre-write (Stage 4 targeted corrections); no entry point routes the hash planner |
| A package's ancestry does not establish a relationship | It is not assumed to be older or newer; if both sides may have changed, both versions are preserved as a conflict |
| Only one side changed since the common version | That change is applied |
| Both sides changed since the common version | Conflict; both versions preserved, nothing overwritten |
| One side deleted, the other edited | Delete-versus-edit conflict; the edited data is preserved |
| One side deleted, the other unchanged | Deletion applied; tombstone stored |

Rules and safeguards:

- Categories are applied before features, and features before bugs; deletions run in reverse
  (bugs, features, categories). A feature whose category is unavailable, or a bug/feature whose
  linked record is unavailable, is reported as a dependency problem. The entire package is
  left unapplied so the same file can be retried when the dependency is available.
- A category deletion that would strand locally kept features becomes a conflict instead.
- A feature deletion with surviving linked local features/bugs blocks import until those
  relationships are explicitly removed or moved. Local deletion still unlinks as before.
- Every physical deletion on either device writes a tombstone carrying the last known payload.
  Tombstones are exported with every package and are **retained indefinitely** in this version —
  they are only ever replaced by a newer tombstone for the same record. A future cleanup may drop
  a tombstone only after all known devices have acknowledged it.
- Conflicts are stored with both payloads, revisions, timestamps and origin devices; schema-3
  event conflicts are keyed by the two reviewed head events (`event:<local>:<incoming>`), and no
  timestamp, revision or device ID ever breaks a tie. Resolve them in **Workspace settings →
  Device sync** with **Keep this device's** or **Use imported**. The losing version stays in the
  resolved conflict row. On the schema-3 path, resolution writes a resolve event whose parents are
  exactly the two reviewed heads and the chosen state becomes the record's new head, so the
  decision propagates by fast-forward on the next exchange; the hash-planner fallback sits on no
  reachable path anymore (unusable packages are rejected before planning, Stage 4 targeted
  corrections) and survives only in that planner's unit tests.
- The in-memory carrier's envelopes carry retained ancestor hashes for their record
  lineage, plus the existing immediate predecessor fields (no file carries them anymore).
  Records and tombstones retain at most 128 ancestor hashes
  (nearest known ancestors first); anything older than that horizon is treated as unknown and may
  require conflict review rather than being guessed. Packages are also bounded by the existing
  16 MiB limit, 100,000-record limit, and a 20,000-total-ancestry-entry budget (schema 3 adds
  the event-graph limits in `docs/sync-package-v3.md`: 10,000 events, 50,000 edges/reviewed
  heads, 10,000 external references, 64 nesting levels and 16 MiB, with bounded graph
  traversal). Exporting — including
  saving, sharing, cancelling or abandoning a package — never advances a record's common base,
  because creating a file proves nothing about receipt. Bases advance only when a version is
  successfully imported or a conflict is resolved. The hash-based planner can recognize some
  delayed distinct-content versions, but repeated content and remapped IDs are ambiguous there;
  these hashes must not be treated as a general proof of event identity or as a lossless
  synchronization guarantee — and since 2026-12-23 no supported import path reaches that planner
  for a file. Schema-3 exchange identifies versions by unique event IDs instead. History
  compaction does not exist in this version: an over the safe limit workspace (10,000 events,
  50,000 edges, 16 MiB) is refused an export with an honest error and no file, and raising the
  limits or compacting history is an owner decision that has not been taken.
- Tombstones carry the last genuinely common version as their base, not the version that was
  deleted, and retain the same bounded ancestor history as live records. If the deleter had
  unsynchronized edits, those edits are included in the deleted payload and known lineage; an
  independently edited peer whose hash is not on that lineage gets a delete-versus-edit conflict.
  A peer whose content matches retained history may accept a deletion or skip an old live record.
  These decisions have known limitations when content repeats or identities were remapped.
- Preview is strictly read-only. It writes nothing — no metadata repair, tombstones, conflicts or
  import history; missing metadata is synthesized in memory with the same rules the import uses.
  Confirming always re-validates and re-plans against the current database inside the import
  transaction, so a stale preview cannot authorize an unsafe import.
- Imports are atomic: validation, preview, then one Room transaction. A failure (corrupt file,
  account mismatch, constraint error) leaves the workspace unchanged and is not recorded as a
  successful import; the reason is shown in Device sync status. Event ingest, conflict rows,
  frontier moves, seals and workspace rows all roll back together.
- Successfully applied package IDs are recorded with a content digest; re-importing the same
  package is a no-op, and reusing a package ID with different contents is rejected. A repeated
  event ID with identical bytes is an idempotent skip; the same event ID with different bytes is
  rejected before anything is applied.

All local mutation paths (create/edit/archive/restore/reorder/merge/delete for categories,
features and bugs, plus bug publish-state changes) update sync metadata. Records created before
device sync existed receive metadata lazily on first export or edit; no data is rewritten by the
migration itself.

## Database

Schema version 3 (`MIGRATION_2_3`) only adds sync tables; `MIGRATION_1_2` and all existing
workspace tables are untouched. Schema version 4 (`MIGRATION_3_4`) adds nullable/defaulted
immediate-predecessor and remote-base columns. Schema version 5 (`MIGRATION_4_5`) adds retained
ancestry JSON columns to record metadata, tombstones and conflicts. Schema version 6
(`MIGRATION_5_6`) adds the event-graph tables (events, parent edges, source/logical identities,
heads, identity decision/member/proposal rows, legacy checkpoints and import receipts) without
rewriting old rows. Version 7 (`MIGRATION_6_7`) isolates import receipts per account, and version
8 (`MIGRATION_7_8`) adds the write journal and record-alignment seals used by the recording
coordinator. All migrations are additive; existing rows keep their base/immediate predecessor
metadata. No destructive migration is used, Room stays at version 8 (D4-4), and a downgrade is
refused rather than destructive: export a package before an older build opens a newer database.

- `sync_meta` — per-record revision, base revision/hash, content hash, predecessor hash/revision,
  bounded retained ancestor hashes, modified time, origin device.
- `sync_tombstones` — deletion revision, genuine common-base revision/hash, predecessor
  hash/revision, bounded retained ancestor hashes, origin device, last known payload.
- `sync_conflicts` — both versions plus the remote version's base, predecessor and retained ancestry,
  resolution status/outcome.
- `sync_imports` — applied package IDs with source device, schema version and result summary.
- `sync_device` — this installation's stable random device ID (generated once).
- `sync_state` — last export/import times and last rejection, shown in the UI.
- `sync_events`, `sync_event_parents`, `sync_event_heads` — the recorded event graph: immutable
  events with canonical payload bytes and digest, one row per parent edge, and each record's full
  head set.
- `sync_record_alignment` — the per-record seal: logical ID, shown event and exact expected heads.
- `sync_write_journal` — keys written outside the coordinator, settled at the next recording.
- `sync_legacy_checkpoints`, `sync_source_identities`, `sync_logical_identities` — baseline
  checkpoints and the identity rows behind the event graph.

## Architecture and future Firebase transport

Responsibilities are separated so transport can change without touching the data model:

- `SyncPayload.kt` — schema-1/schema-2 package and payload types, canonical encoding, hashing,
  defensive validation and size/history bounds (`SyncPackageCodec`). No Android dependencies.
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
- Independently created categories with the same name are never silently merged (see Identity
  above); automatically reconciling such identities is intentionally deferred to Stage 5.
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
