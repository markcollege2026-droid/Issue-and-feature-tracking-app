# Event-sync persistence foundation (Room v6–v8)

> **NOTICE — Stage 4 supersession.** The controlling source of truth for Stage 4 scope,
> behavior, invariants, compatibility, capacity, and acceptance criteria is
> [`docs/stage-4-decisions-and-implementation-record.md`](stage-4-decisions-and-implementation-record.md).
> Where this document conflicts with that record (for example, schema-1/2 compatibility, a
> schema-2 fallback, or a legacy export), the conflicting Stage 4 content is superseded and
> must not be treated as permission to restore it. This notice does not change Stage 5 or
> later-stage requirements.

This document tracks the event-sync persistence foundation across its stages. Stages 1–2 were storage only; Stage 3 shipped the recording coordinator and Stage 4 shipped the schema-3 event-graph exchange (import, merge and conflict resolution) on top of these tables. The schema-2 exchange path was removed during Stage 4 (owner decision 2026-12-23): schema 3
is the only supported package format and schema-1/2 files and packages are rejected with no writes.

## Identity and scope

* A **source identity** is `(GitHub user ID, GitHub repository ID, record type, original record ID)`. The original ID belongs to the record's originating lineage; neither its name nor its payload identifies it. The same textual ID in a different scope is a different source identity.
* A **logical identity** is a separately generated, globally unique ID scoped by account, repository and record type. A reconciliation decision creates or selects a logical ID and associates two or more source identities with it. A logical ID is not a local category/feature/bug ID.
* A **projection ID** is the physical ID in this installation's existing category, feature or bug table. Each installation stores its own `(scope, logical ID) → local ID` projection. A decision does not require the receiver to adopt the sender's physical ID. Existing physical IDs and their relationships are not migrated.
* Source identity rows associate each original identity with logical IDs, including a newly created single-source record before any reconciliation. These associations can retain competing claims; they are not authorization by themselves. Membership evidence rows retain decision ID and reviewed event head for each source identity. Multiple rows/decisions can coexist, including competing claims for the same source identity. The decision's selected logical ID is portable; its local projection is not. A future schema-3 transport must send the immutable decision and its member/baseline evidence, not the receiver's projection. It must validate all members' scopes and types before accepting it.
* Concurrent incompatible decisions (e.g. a source claimed by different logical IDs, or different decisions over the same reviewed heads) remain representable. A future planner must detect and surface them; membership is not a unique source-to-logical shortcut and cannot by itself authorize automatic merging. Category name collisions never create membership.

## Graph and review

Events have globally unique random IDs independent of content, revision and time. Event rows retain scoped source ID, operation, payload/snapshot and digest, origin device, timestamp and explicit unknown-ancestry/legacy flags. Parent edges are separate and unique per event/parent pair; parent IDs need not yet exist locally, allowing out-of-order delivery and explicit boundaries. Multiple heads per logical ID and multiple parents are supported. Review proposals store both source IDs, reviewed head IDs and snapshots, independently from decisions and import receipts. A future blocked import can persist a proposal without applying workspace records or writing a successful receipt.

Database constraints enforce event ID and edge uniqueness, scoped logical/head/projection keys and one local projection ID per scope. Insert-only DAO operations use SQLite's abort-on-conflict; this is not a database-level immutability guarantee against arbitrary SQL. No foreign keys to events are imposed on edges, members, proposals or heads because missing history is representable. Future services MUST validate IDs, digest/canonical bytes, operation transitions, matching event/edge/member scope and type, all required parents and graph acyclicity; a missing parent is unknown, not proof of ancestry. Services must enforce append-only event/decision semantics and atomically record events, heads, projections and workspace changes. The DAO is a persistence primitive, not authorization or causal validation.

## Legacy and receipts

Migration creates empty new tables only; it does not rewrite old rows or synthesize history. Existing live records, `sync_meta`, `sync_tombstones`, conflicts and `sync_imports` remain authoritative for schema 2. The Stage 3 recorder (shipped) transactionally creates one installation-specific random legacy checkpoint for each relevant live record/tombstone, retaining its scoped old payload and marking ancestry unknown. It never derives a parent chain from bounded content hashes, and persists the checkpoint and its first child atomically so interruption/restart cannot create an ambiguous lineage. A checkpoint key covers scope, source, live/deleted kind and installation, with a unique event ID, so retries look up the existing checkpoint rather than manufacture another. Checkpoint creation is lazy at recording time; migration itself generates none.

New receipts use `(userId, packageId)` as their primary key and independently store digest and explicit status. `userId` is the immutable numeric GitHub account ID, as in `User.id` and the package account field. The atomic DAO `recordReceipt` returns inserted, already recorded, digest mismatch, or unverifiable; it never replaces an existing row or changes its status. It requires a positive account and nonblank caller-verified digest. It checks receipt identity only: the caller must inspect status and must calculate/validate the digest and bind it to the actual package. A raw insert aborts on a key collision; status transitions/deletion and production importer integration are not implemented. The old import table is preserved as-is. The existing schema-2 importer still uses the global-keyed old table, rejecting a cross-account ID and treating an old digestless row as duplicate; this limitation is intentionally unchanged. A future importer must consult both tables, scoped to the target account and treat an old row for another account as irrelevant: a legacy package ID lacking a verified digest is ambiguous, not proof of byte equality. A proposal is not a successful receipt.

## Migration verification limits

`MIGRATION_5_6` adds tables and indexes only, inside Room's normal upgrade transaction, with no destructive fallback. Tests construct a full v5-shaped database from the unchanged v5 workspace and sync tables, populate it, remove only the v6 tables in the test fixture and set the version header to 5 before reopening through Room. This is a reconstructed fixture, not an archived production database or an exported v5 schema. Robolectric tests exercise populated and empty 5→6 upgrades, interruption rollback, and data/constraint preservation. The Android instrumentation test exercises a reconstructed populated 5→7 upgrade on Android SQLite. Existing tests additionally exercise a reconstructed 2→7 chain (by dropping sync tables and changing the version header), a reconstructed 1→7 chain (by changing the version header), and a reduced 4→5 SQL fixture. Those are not authentic archived historical databases and do not establish all historical upgrade paths. There is no trustworthy archived fixture for versions 1–5 in this checkout. No v1–v5 schema JSON has been invented. The generated v6 JSON is produced by Room's compiler and is the baseline for future migrations.

## Step 2.1 integrity audit and version 7

Room v6 receipt identity was `packageId` alone and its lookup did not filter by `userId`. No production code used this new DAO; all uses were test code. Existing schema-2 import uses `sync_imports`, separately checks account and new digests, and continues to reject a package ID belonging to another account. Thus its global-key limitation is not fixed by the new ledger and cannot be described as account-isolated. Production v7 receipt integration remains future work.

Although v6 was unreleased, signed test APKs were produced and could have been installed. Replacing v6 in place would make an existing v6 Room identity hash invalid without an upgrade path. Version 7 therefore retains the actual compiler-generated v6 schema and registers 6→7. Within Room's migration transaction it copies all v6 receipt columns, including nullable digests, into the composite-key table and leaves every other table unchanged. No destructive fallback is used. Populated and empty reconstructed 5→7, plus reconstructed populated and empty 6→7 and failed 6→7 rollback, are tested in Robolectric; Android instrumentation also exercises reconstructed 6→7; the v6 fixture uses the checked-in compiler-generated v6 identity hash but is not an archived production database.

Event IDs and parent keys are global; rows carry scope, and edges deliberately allow missing parents and edges between different source identities after a valid reconciliation. No FK or SQL constraint validates parent/child scope, permitted cross-source lineage, logical membership, reconciliation authorization, cycles, event immutability or digest correctness. Member and decision scopes and checkpoint/event source/installation/legacy flags can disagree; this flexibility permits incomplete and concurrently arriving history but is **not** permission to accept it. The shipped recording coordinator and the schema-3 importer validate these references inside one Room transaction: scope and account checks, digest and canonical-byte verification, strict stored-envelope re-encoding, parent-index consistency, and event-identity collision rejection (a reused event ID with different bytes is refused; identical bytes are an idempotent no-op). Identity-reconciliation authorisation and competing-claim resolution are deliberately not automated and remain Stage 5 work. Projections are local-only and scoped; source and decision membership rows permit conflicting claims intentionally, not automatic merges. Existing event/parent/head/source/member/projection indexes support lookup, but raw DAO inserts are not a validated persistence service. Event identity collisions with different bytes must be rejected. Schema-2 workspace primary keys are still global within record types; a validator must check actual ownership when projecting.

## Stage 3: Room v8 and the recording coordinator (shipped)

`MIGRATION_7_8` adds exactly two tables and rewrites nothing:

* **`sync_write_journal`** — composite PK `(userId, repoId, recordType, recordId)`. AFTER
  insert/update/delete triggers on `categories`, `features`, `heavy_bugs` and `sync_tombstones`
  (only when `userId > 0 AND repoId > 0`) add the written key. Triggers journal; they never build
  events. `INSERT … SELECT … WHERE NOT EXISTS` is used because `INSERT OR IGNORE` inside a trigger
  is overridden by the outer statement.
* **`sync_record_alignment`** — the *seal* per `(userId, repoId, recordType, recordId)`:
  `logicalId`, `eventId` (nullable), `expectedHeads` (sorted JSON array, not a claim of ancestry)
  and `reason` (an `unrecordable: …` explanation when validation failed and no event was stored).

The **transaction-scoped coordinator** (`SyncEventRecorder.local` / `legacy`) owns the Room
transaction: (1) install triggers, (2) settle every pending journal key — ordinary child of the
seal when heads match, gap boundary when they do not, `unrecordable:` seal when the payload fails
validation — (3) baseline each unsealed live record and tombstone of the passed accounts (one
installation-specific checkpoint, ancestry unknown), (4) run the caller's block, (5) record one
event per journaled key (create/edit/delete/restore or a legacy boundary) and clear the journal.
Nested calls join the active coordinator through a coroutine-context marker, so an explicit test
wrapper around a store method records once. A rolled-back transaction leaves no event, no head,
no seal change and no journal entry.

Boundaries: legacy imports and conflict accepts write **parentless** checkpoints (zero parents,
`ancestryUnknown`, previous heads kept as co-heads — plan PE6). Gap boundaries record what an
unwired DAO write changed while preserving ancestry honesty. Event IDs are generated at step 5,
validated, stored in the strict envelope and never regenerated; a rolled-back ID was never
visible.

**Unrecordable state:** only validation failures are caught (not database errors). The seal keeps
`reason = "unrecordable: …"` with no `eventId`; the operation still commits, earlier heads remain,
and a later valid edit seals the record normally and clears the reason.

**No-downgrade rule:** v8 is additive and has no destructive fallback, but a v7 build cannot open
a v8 database and fails rather than losing data. Export a sync package before installing the first
v8 build. The wire format is unchanged (schema 2); Stage 3 records local history and never vetoes
merge decisions. Version code is 6 (artifact `8.json` identity hash
`2e6b662010af63457b4d5e330bde4996`).

## Stage 4: event-graph merge and conflict resolution (shipped)

Schema-3 packages carry the event graph, so the importer reasons about proven ancestry instead of
content-hash guesses:

* **Ingest** stores incoming events verbatim in the strict stored envelope (the stored bytes
  re-encode exactly), with their parent edges, inside the import transaction. A repeated event ID
  with identical bytes is an idempotent skip; the same ID with different bytes rejects the import
  before anything is applied. The import record binds the package ID to its content digest and
  refuses reuse with different contents.
* **Frontiers and seals.** A record's frontier is its full head set (several concurrent heads are
  legitimate); the seal (`sync_record_alignment`) records the logical ID, the shown event and the
  exact expected head set. Incoming history that is a proven ancestor of the local frontier is a
  no-op (stale), and an equal head set with identical content is a no-op (already imported).
* **Equal-state join (D4-3).** When both sides hold the same canonical payload **and** the same
  deleted flag for concurrent versions, the histories join without a conflict. Equal payload with
  differing deleted flags is a conflict, never a join. A device's own baseline checkpoints are
  anchors of local history and never trigger automatic joins.
* **Conflicts.** Unknown or concurrent ancestry with any content difference becomes an event
  conflict keyed `event:<localHeadId>:<incomingHeadId>`; both versions stay stored, and no
  timestamp, revision or device ID ever breaks a tie. Delete/edit conflicts keep the edited
  version. Resolution is an explicit user choice (keep this device's / use imported) and writes a
  **resolve event whose parents are exactly the reviewed heads**; the chosen state becomes the
  record's new single head and propagates by ordinary fast-forward on the next exchange.
* **Atomicity.** Ingest, conflict creation, frontier moves, seals, workspace rows and the import
  record commit in one Room transaction; any failure rolls every part back (fault-injection tests
  cover each write boundary). Re-delivering a package is always a no-op.
* **Bounded traversal.** Graph queries run under explicit budgets; the codec also caps packages at
  10,000 events, 50,000 edges/reviewed heads, 10,000 external references, 64 nesting levels and
  16 MiB. Over-limit exports are rejected, never truncated, and the error states that no export
  was created and nothing was changed — no legacy export exists (D4-5 as revised 2026-12-23).

Category-name identity reconciliation (independently created same-named categories) is never
merged automatically and is intentionally deferred to Stage 5.
