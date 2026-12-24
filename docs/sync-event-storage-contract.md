# Versioned wire-event storage contract (v7 gate)

> **NOTICE — Stage 4 supersession.** The controlling source of truth for Stage 4 scope,
> behavior, invariants, compatibility, capacity, and acceptance criteria is
> [`docs/stage-4-decisions-and-implementation-record.md`](stage-4-decisions-and-implementation-record.md).
> Where this document conflicts with that record (for example, schema-1/2 compatibility, a
> schema-2 fallback, or a legacy export), the conflicting Stage 4 content is superseded and
> must not be treated as permission to restore it. This notice does not change Stage 5 or
> later-stage requirements.

`StoredWireEventCodec` defines a lossless representation only. It does **not** write events, authorize identities, perform graph validation, record local edits, or integrate schema-3 sync into the application. The application still imports and exports schema 1/2. No migration is needed for this encoding.

A new-format `sync_events.payloadJson` is a strict JSON envelope with `format = repo-ledger-stored-wire-event`, `version = 1`, and the complete `WireEvent`. Its payload object is recursively canonicalized with `SyncPackageV3Codec.canonicalPayload` before storage. Object key order is not semantic; array and parent order, primitive spelling, all wire metadata, logical ID, explicit deleted state, source, operation, unknown-ancestry flag, timestamp, device ID, and original payload digest are retained. The digest is checked against the **inner canonical payload**, never against the envelope or a local projection. Parent IDs also have edge rows; the envelope preserves their order because the edge table does not. On reload the edge set and scope must exactly agree with the envelope. The other event-row columns repeat the wire metadata and are checked for exact agreement. The local `legacyOrigin` flag remains a separate row field; it is not a wire field.

The strict decoder accepts only the exact deterministic representation produced by the encoder, with supported format/version and matching digest, repeated columns and edge set. This rejects malformed, duplicate-key, ambiguous, altered, partial and unsupported envelopes. Existing v6/v7 rows that were not written in this format must not be silently reinterpreted; they fail closed and require an explicit future compatibility decision. This representation is not itself proof of event authenticity, parent existence, scope authorization, acyclicity, or identity reconciliation. Those require a transactional recording/import service. It never derives a deleted state from the workspace or ancestry from content hashes.

The contract leaves multiple competing source/logical claims representable because each event carries its own logical ID; no alias is inferred. It stores live or deleted resolution and checkpoint states independently of subsequent workspace changes. Existing v7 columns can represent these facts using the versioned envelope, without overloading an operation name or changing the hash definition. Stage 3 recording must additionally validate parent relationships and manage heads and workspace changes in one transaction; it is not implemented by this codec.
