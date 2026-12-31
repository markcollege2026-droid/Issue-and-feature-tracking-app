# Open questions requiring owner input

This file is intentionally short. Routine engineering choices are already settled in [00-audit-and-decisions.md](00-audit-and-decisions.md). Schema-1/2 compatibility, same-name category consent, event causality, Room v8, and full-history/fail-safe capacity are **not** open questions.

Work proceeds using the defaults below. An owner answer changes the named scope only through a recorded amendment; it does not permit silent changes elsewhere.

## Q1 — Should local feature deletion continue unlinking dependents automatically?

**Why owner input is needed:** this is a product data-loss/recovery policy, not a synchronization algorithm choice. Imported feature deletion is already blocked when surviving local dependents would be silently unlinked; local `TrackerStore` deletion has historically had different behavior.  
**Blocks:** [Step 7](step-07.md) only if the desired answer is to change local deletion UI/behavior. It does not block the planned imported-deletion impact preview.  
**Default:** preserve existing local deletion behavior and document the distinction. Step 7 changes no local-delete policy; imported deletion remains explicit/blocked/conflicted with every dependent shown.  
**If the answer is “make local deletion explicit too”:** add a separately scoped local-delete preview/recovery task and mutation-path tests before changing `TrackerStore`.

## Q2 — Do real workspaces approach the schema-3 event/edge/byte limits?

**Why owner input is needed:** only real workspace measurements can justify product capacity work. Existing synthetic measurements do not establish user growth or acceptable file sizes.  
**Blocks:** [Step 8](step-08.md) release if a representative real workspace cannot export; otherwise it blocks only a future post-Step-8 multipart/compaction/limit proposal. It does not block Steps 5–7.  
**Default:** retain 10,000 events, 50,000 edges/reviewed heads, 10,000 external references, 16 MiB, full history, and honest safe refusal. Implement no multipart, compaction, pruning, or limit increase. Record any owner-supplied anonymized measurements separately.  
**If limits are reached:** plan a new owner-approved capacity step addressing event/edge/traversal budgets as well as bytes, causal frontiers, open conflicts/decisions, device membership/retirement, and atomic complete-set validation.

## Q3 — What signing identity and distribution channel constitute the production release?

**Why owner input is needed:** production publisher identity, secrets, and distribution are business/security decisions. The checked-in public test key cannot establish a trusted production publisher and cannot update installations signed by unrelated keys without a data transition.  
**Blocks:** [Step 8](step-08.md) production publication only; it does not block building and verifying a test candidate.  
**Default:** deliver a verified test APK and a GO/NO-GO engineering report, but make no production release or production-identity claim. Keep the private signing workflow opt-in and do not use the public test flag with production credentials.  
**If production release is requested:** owner designates the protected signing identity/channel and the update/data-transition policy; version metadata and every workflow/artifact assertion are then changed together and revalidated at a new candidate SHA.

## Q4 — Can authentic archived v1–v5 installation databases be supplied for migration verification?

**Why owner input is needed:** the repository contains reconstructed fixtures, not authentic historical installation databases. Authentic fixtures and their provenance cannot be inferred or manufactured.  
**Blocks:** [Step 8](step-08.md) claim that every historical production upgrade path is proven. It does not block testing the reconstructed paths or describing their actual results.  
**Default:** report reconstructed, compiler-generated, and automated update/data-preservation evidence separately; explicitly state that authentic v1–v5 archives were unavailable. Do not invent schema JSON or claim universal production-migration proof.  
**If supplied:** record source/provenance without sensitive user content, add read-only migration/reopen tests, and rerun the full candidate gate.

## Optional post-completion physical checks

Physical-device observations are not open questions and not acceptance dependencies. If hardware is available, the recommendations in [Step 8 §4.7](step-08.md#47-automated-uiaccessibility-gate-and-optional-physical-recommendations) may be performed after the automated work is complete. They are optional, non-blocking supplements; no owner answer or manual two-device run is required for implementation handoffs, completion, or release readiness.

## Working order while answers are unavailable

1. Implement Step 5 with explicit category consent and no schema change.
2. Implement Step 6 receipts/transport with existing capacity and no partial import.
3. Implement Step 7 with preserved local-delete policy, causal recovery, and truthful export states.
4. Perform every automated Step 8 gate and documentation correction.
5. Hold only the affected claims: production publication, authentic-archive proof, and capacity redesign where evidence is absent. Automated completion does not depend on optional physical-device observations.
