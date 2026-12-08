# Room schema exports

Room's Gradle plugin writes generated schema JSON here. Versions 6 and 7 are compiler-generated from `TrackerDatabase`. Versions 1–5 were not previously exported; no historical JSON is fabricated. Migration tests use reconstructed fixtures, not archived production databases. See `docs/sync-event-persistence.md`.
