# Room schema exports

Room's Gradle plugin writes generated schema JSON here. The version 6 file is compiler-generated from `TrackerDatabase` and is tracked as the baseline for future migrations. Versions 1–5 were not previously exported; no historical JSON is fabricated. The 5→6 tests use explicitly documented reconstructed fixtures, not archived production databases. See `docs/sync-event-persistence.md`.
