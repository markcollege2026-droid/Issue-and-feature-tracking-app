package dev.repositorytracker

import kotlinx.serialization.encodeToString

/**
 * Test-only fixture serializer: writes a schema-1/2 carrier exactly as the pre-correction
 * codec did, so rejection tests can still build legacy documents by hand. The production
 * codec ([SyncPackageCodec.encode], Stage 4 targeted corrections) refuses to encode
 * anything but a usable schema-3 package — no public export path can produce schema-2
 * bytes — so tests that need a legacy text use this helper instead.
 */
internal fun legacyPackageText(pkg: SyncPackage): String = syncJson.encodeToString(pkg)
