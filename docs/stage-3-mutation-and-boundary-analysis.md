# Stage 3 mutation inventory and boundary analysis

Status at `af07cb2332115969b6c256f2e2f90cc51417b9cb`: **historical inventory, not an implemented recorder**. Production sync remains schema 1/2; no production event recording, event merge, or schema-3 import/export exists. `StoredWireEventCodec` supplies only the versioned, lossless v7 event representation described in `sync-event-storage-contract.md`.

## Production mutation inventory

The event wire model covers categories, features, and bugs, scoped to positive GitHub user and repository IDs. Repositories, cached GitHub issues, users, and derived link rows are not themselves wire-event record types; their writes still matter where they also change a tracked record. Sample workspace mutations use negative IDs and are intentionally excluded from synchronization. All paths below currently bypass the event DAO. Most store paths additionally call the *legacy* `SyncRecorder`, which updates schema-2 metadata, not event rows.

| Entry point | Room writes and scope | Transaction / classification |
| --- | --- | --- |
| `TrackerStore.createCategory` / `category` | Category insert, scoped account/repository; also invoked while creating or saving a feature | User-originated; enclosing store transaction. `category` can be called from sample initialization. |
| `rename` | Scoped category upsert | User-originated; transaction. |
| `merge` | Create/select destination; move every affected feature, tombstone and delete source category | User-originated multi-record transaction; do not omit moved features or newly created destination. |
| `reorderCategories`, `reorderFeatures` | Scoped ordering changes for each row in the returned list | User-originated multi-record transaction. No-op or repeated order writes need explicit semantics. |
| `save` / `persist`, `bulk` | Category creation where required; feature upsert, including move/archive/unarchive, and derived links | User-originated transaction; `persist` is shared with sample initialization. |
| `delete` | Feature tombstones/deletes, scoped dependent feature and bug unlinking, link deletion | User-originated multi-record transaction; linked records must also be accounted for. |
| `mark`, `saveBug`, `archiveBug` | Bug insertion/edit/archive/unarchive and derived links | User-originated transaction. Archive/unarchive is not necessarily a sync tombstone/restore. |
| `publish` guard and definitive rejection; `resetUnconfirmedPublish` | Bug publish-state updates and legacy touch | User/remote publication workflow; currently separate DAO calls without an encompassing transaction. The network request must remain outside any Room transaction. |
| `publish` acknowledgement / `linkPublishedIssue` | Cached issue insert, bug issue attachment and link creation | Remote acknowledgement inside a transaction; acknowledgement retries and zero-row attachment need explicit idempotency handling. |
| `refreshIssues` | Replace cached issue rows; possibly attach a recovered issue to an unconfirmed bug and add a link | Network first; transaction after response. Bug attachment is a tracked-record change, even though issue cache refresh itself is outside event scope. |
| `refreshRepos`, `syncRepos`, `watchIssues` | Repository metadata/availability/watch state | Repository-specific state, not a category/feature/bug wire event; refresh has a transaction, watch is one DAO update. `Platform` authentication also writes user metadata. |
| `DeviceSyncService.importPackage` / `applyPlanLocked` | Create repository references; temporary category name keys; category/feature/bug additions and updates, deletions, tombstones, conflicts, derived links and legacy receipts/metadata | Legacy remote application; confirmation replans and applies inside one transaction. Exact duplicate and blocked plans return without application. Temporary staging rows are not independently meaningful events. |
| `applyTombstoneLocked` / `deleteRecordLocked` / `moveDependentsToUncategorized` | Deletes plus potential dependent unlink/move and destination category creation | Called inside import/conflict-resolution transactions; indirect tracked-record changes must follow the same boundary policy. Some helpers call legacy `SyncRecorder`. |
| `resolveConflict` | Depending on choice, upserts/deletes the record or leaves workspace content unchanged while changing schema-2 metadata/tombstone and marking the decision resolved | Legacy decision inside one transaction. Both choices need an explicit policy; a keep-local decision must not manufacture remote event parents. |
| `repairMetasLocked` | Schema-2 metadata only, during export, import and conflict resolution | Inside the caller transaction; it is not an event or proof of a workspace mutation. `preview` synthesizes metadata without writing it. |
| Database migrations | Historical schema upgrades and v1 severity normalization | Room migration transaction; pre-existing state must later be treated conservatively, not assigned invented ancestry. |
| `sample` | Users, repositories, categories, features, bugs and issue cache | Transaction; sample account is excluded from synchronization. |

There is no separate local bug-delete entry point in the inspected `TrackerStore`; schema-2 import/conflict paths can delete bugs. Restores can arise from legacy import/conflict application; UI archive/unarchive changes a live row's archive field rather than restoring a sync tombstone. Direct DAO access remains possible internally; integration must audit every production caller, not merely add a wrapper to the obvious UI paths.

## Checkpoints and unknown history

The approved plan treats each legacy checkpoint as an immutable installation-specific observation, not as a mutable frontier pointer. The checkpoint retains the scoped source snapshot, has no parent, and explicitly marks ancestry unknown. Equal content on another installation does not make the two checkpoints the same event. The v7 key includes scope, source, kind and installation; existing keys must never be repurposed as cursor records.

A later local event may explicitly parent its installation's validated checkpoint or a genuinely recorded local successor. A schema-1/2 package does not prove event ancestry; unknown relationships must be preserved for review rather than inferred from hashes, timestamps or revisions. Existing terminal heads must not be discarded merely to make a graph linear. A legacy import that changes a record after local event recording requires careful integration with those rules; this inventory does not establish that the current schema-2 importer provides it.

The earlier mutable frontier-pointer idea was an **unapproved, unverified hypothesis**, not a requirement or an architectural decision. It is withdrawn. No structural deficiency requiring Room v8 has been established. The v7 event tables and versioned event envelope are storage primitives; they do not by themselves validate scope or provide atomic recording.

## Work remaining

- Implement and test atomic local event recording using `StoredWireEventCodec`, explicit parents, immutable ID collision checks, scope and projection validation, and unknown-ancestry checkpoints.
- Integrate all applicable store, legacy import/conflict and publish-related paths without holding a database transaction over a network request or changing schema-2 merge behavior opportunistically.
- Test rollback, reopen, installation isolation and the unchanged regression tests. Neither the inventory nor storage-only tests establish production recording coverage.
