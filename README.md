# Repo Ledger

Repo Ledger tracks **Bugs**, **Features**, and **Removals** per GitHub repository on Android 8.0 or later. Bugs have an independent severity and status. Features are grouped into repository categories; removal plans must be archived before permanent deletion. The sample workspace works without an account.

## Install a test APK

On this branch, pushes run **Android local test APK**. Download the `github-tracker-test-apks-…-primary` artifact from a successful run and extract `release/app-release.apk`. The non-debuggable release build is recommended for device testing. The independent job produces a second build for signature and update checks; `debug/app-debug.apk` is for development. Pull requests to `main` also run the test workflow. Branch CI does not require manual dispatch.

**Protect existing data:** This key cannot update earlier APKs signed with one-off keys. Android will reject that installation; it does not migrate data between signers. Do not uninstall an older copy with data you need. Use a spare device or a separate Android profile that can install the test APK independently (separate devices are safest if the OS refuses different signers across profiles). Future builds signed with this key can update each other without clearing app data, subject to Android version-code rules.

## Signing and builds

**Public testing only:** `signing/repo-ledger-test.p12`, alias `repo-ledger-test`, store and key password `repo-ledger-public-test`. Anyone can read and use this key. A matching signature identifies the test key, not a trusted publisher. Do not use this APK with sensitive production data on an untrusted device; anyone with the key can sign a replacement. This key must never be used for Play Store distribution or a production identity.

Certificate SHA-256: `1c46a7a44ad627ea0d868ce1ca574f6f42c0d6719fdb89bc74f92aed0fc7fd83`. CI checks both debug and test-signed release outputs against [`signing/test-cert.sha256`](signing/test-cert.sha256) on independent runners. Verify a downloaded APK with `apksigner verify --print-certs app-release.apk` and compare its first signer certificate digest to the value above.

With JDK 17, Android platform 35, and Build Tools 35.0.0 installed:

```sh
./gradlew --no-daemon --continue :app:testReleaseUnitTest :app:lintRelease
./gradlew --no-daemon --no-build-cache -PrepoLedgerTestSigning=true :app:assembleRelease :app:assembleDebug
```

Debug always uses the public key. Release uses it only when `repoLedgerTestSigning=true`. For production, generate and protect a different identity, use a trusted release workflow/environment, and configure `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` as Actions secrets. The existing private-signing workflow is opt-in; never pass the public test flag to it. For local private signing, supply `ANDROID_KEYSTORE_PATH` instead of the Base64 secret and keep credentials and keystores outside source control. Plan an explicit data transition or a separate application ID before adopting another signing identity; Android cannot update public-test installations with an unrelated signer.

## GitHub connection and sync

- **Connect GitHub** uses a GitHub App. The stock APK copies a one-time Device Flow code and opens your external browser. Return through Android’s recent apps; Repo Ledger keeps the authorization pending. Register and install an App with **Issues: Read-only**, enable Device Flow, and enter its public **Client ID**. Build maintainers can prefill it using `GITHUB_READ_CLIENT_ID`. A build configured for a trusted broker instead offers Custom Tabs and a verified App Link; see [the broker guide](docs/oauth.md).
- **Connect using personal access token** is available on the welcome screen and in Workspace settings. Use a [fine-grained GitHub token](https://github.com/settings/personal-access-tokens) limited to selected repositories, with **Metadata: Read-only** and **Issues: Read-only**. For explicit publication, grant **Issues: Read and write** and opt in in the app. The app verifies the GitHub account and asks you to confirm before saving. GitHub checks effective permissions for each repository; a successful identity check does not prove write access. Replace or remove the token under Workspace settings; revoke it separately on GitHub if desired. A PAT goes only to `api.github.com` and cannot refresh automatically.
- Room stores local records and the last complete repository/issue snapshots by account and repository. A failed refresh preserves the previous snapshot. Local plans, notes, and severity are not uploaded by sync. Reconnect or enable background refresh to update remote metadata. GitHub’s repository open count can include pull requests; the imported list hides them by default.
- GitHub App user tokens (`ghu_`), refresh tokens (`ghr_`), and fine-grained PATs are encrypted with Android Keystore-backed AES-GCM. GitHub App credentials refresh when GitHub issued a refresh token; previously stored access-only credentials may need one reconnect. Sign-out and switching clear the previous account’s stored tokens, not its Room data. App data is not backed up to GitHub, and Android application backup is disabled.
- **Authorize issue creation** in GitHub App mode requires a separate GitHub App with **Issues: Read and write** and the same account (`GITHUB_WRITE_CLIENT_ID` can prefill its public ID). Publishing is explicit. If GitHub’s response is inconclusive, sync can recover the issue link using an opaque marker included in the issue body. Another POST is blocked until the issue is linked or you deliberately enable a retry after checking GitHub.

Database schema v3 retains `MIGRATION_1_2` and adds forward-only `MIGRATION_2_3` tables for device identity, record revisions, tombstones, conflicts, and import history. Existing workspace rows are not reset or discarded.

### Manual Device Sync

Workspace settings include **Device Sync** for manual JSON package exchange:

1. On Device A, open Workspace settings → **Export package**, choose a save location, then share the saved JSON through Android’s share sheet (or transfer it with any file provider).
2. On Device B, connect the **same GitHub account**, choose **Import package** or open the received JSON with Repo Ledger, inspect the preview, then explicitly confirm the merge.
3. Export from Device B and import on Device A to complete the reverse exchange. Repeat after either device makes changes.

Categories, features, bugs, relationships, archived state and necessary GitHub issue identity are eligible. Remote issue snapshots, authentication credentials/session data, preferences and the sample workspace are excluded. The package uses GitHub’s immutable numeric user ID and repository IDs; it never uses a token or authentication provider as identity. Export is account-wide across locally stored repositories. Import rejects a different GitHub user even if a repository has the same name.

Packages have schema version 1, a package/device ID, account and repository identities, record envelopes, revision/base metadata, tombstones and a SHA-256 corruption check. Import is previewed and applied in a Room transaction. One-sided changes propagate; divergent concurrent edits and delete-versus-edit are retained as unresolved conflicts until a person chooses a version. Tombstones are retained (there is no unsafe automatic cleanup). Broken dependencies block confirmation without partially applying records. See [Device Sync and manual exchange](docs/device-testing.md#device-sync-and-manual-exchange) for package details, recovery guidance, limitations and the physical-device checklist.

This is manual file transport only. No Firebase SDK, cloud sync, background workspace synchronization, or repository-scoped export is included. The package/record envelope and merge service are kept separate from Android file handling so a future transport can deliver the same envelopes to the same validation and merge path.

## Testing

Branch pushes and PRs to `main` run host JVM tests, Robolectric/Room and mocked GitHub integration tests, release lint, a broker contract suite, independent signed APK builds, and Android emulator instrumentation. CI checks application ID, minimum/target SDK, version, release debuggability, signatures and the AppLock marker. The private-signing workflow is deliberately separate and opt-in. Manual dispatch is only available when GitHub enables it for the workflow on the default branch; push checks work on the implementation branch now.

See the [manual device-testing protocol](docs/device-testing.md) for update, data survival, GitHub, offline, accessibility, and stability checks. Automated test results are available on the test workflow run and are not evidence of a real-device pass.

## AppLock automatic enrollment exemption

Repo Ledger declares itself exempt from automatic enrollment by compatible AppLock implementations, including [AppLock Auto Lock](https://github.com/markcollege2026-droid/AppLock-auto-lock). The declaration is application-level metadata inside `<application>` in [`app/src/main/AndroidManifest.xml`](app/src/main/AndroidManifest.xml), shared by the Android build variants:

```xml
<meta-data
    android:name="dev.pranav.applock.AUTOLOCK_EXEMPT"
    android:value="true" />
```

This is a self-declared opt-out, not a security boundary. It does not remove Repo Ledger from a manually configured protected list or bypass manually applied protection. AppLock implementations that do not recognize the marker may ignore it.

The **Android local test APK** workflow verifies the source, merged release manifest, and packaged APK. To check a downloaded APK, run `apkanalyzer manifest print app-release.apk` and locate the marker directly under `<application>`. To verify the compiled type, run `aapt2 dump xmltree --file AndroidManifest.xml app-release.apk` and look for the marker’s unquoted `true` value, which indicates a Boolean rather than a string.
