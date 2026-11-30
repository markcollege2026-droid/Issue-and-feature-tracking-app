# Repo Ledger

Repo Ledger is a native Android workspace for triaging heavy bugs, planning features, and tracking removals across GitHub repositories. It uses Kotlin, Jetpack Compose, Material 3, Room, Hilt, Retrofit, Coil, DataStore and WorkManager. Android 8.0 (API 26) or later is required.

## Install a local test APK (no signing secrets required)

In **Actions → Android local test APK**, download `github-tracker-release-apk-debug-key-1.1.0-2` from a successful run. Extract and install `app-release.apk`. This is a non-debuggable `release` build signed with a temporary debug key generated for that run. The key is never uploaded. A new run uses a different key, so you cannot install it over a copy signed by an earlier run. Uninstalling that copy first deletes its local tracking data; use a stable key (below) to test in-place upgrades.

## Build a release APK with a stable test key

1. In the repository, open **Settings → Secrets and variables → Actions → Secrets**. Add these four repository secrets using the values from a local Android debug signing key. Use the same key on later releases if you want updates to install over existing copies.

   | Secret name | What to add |
   | --- | --- |
   | `ANDROID_KEYSTORE_BASE64` | Base64 encoding of the entire debug keystore file |
   | `ANDROID_KEYSTORE_PASSWORD` | The keystore’s password |
   | `ANDROID_KEY_ALIAS` | The signing key’s alias |
   | `ANDROID_KEY_PASSWORD` | The signing key’s password |

   Do not paste credentials into an issue, commit, or workflow. If you use a debug key, treat the resulting APK as a local-testing artifact only. The workflow decodes the file in the runner’s temporary directory, withholds signing-task logs, and removes the temporary material after packaging. Fork PRs do not receive these secrets. Run the workflow only for code trusted to access the signing key.
2. No CI variables are required for GitHub sign-in. You can optionally preconfigure the public client IDs described below.
3. Open **Actions → Android release** to view the push-triggered run for the implementation branch. After adding secrets or variables, push another commit to the branch or use **Re-run all jobs** on a trusted branch run. Manual **Run workflow** becomes available after the workflow file exists on the default branch. Download **github-tracker-release-apk-1.1.0-2**, extract `app-release.apk`, and install it on a phone or emulator. The workflow publishes only a signature-verified `release` APK. A missing secret or failed quality check prevents APK publication. Lint and unit-test reports are uploaded separately when available.

## Configure GitHub sign-in

1. In Repo Ledger, tap **Connect GitHub**, then **Open GitHub App registration**. GitHub preselects read-only Issues access and disables webhooks. Choose a unique app name, **enable Device Flow**, and create the GitHub App. Do not generate a client secret or private key for Repo Ledger.
2. In the GitHub App settings, select **Install App** and choose the repositories to track. End users can see only repositories accessible to both their GitHub account and the installation. Organization or SSO approval may be required. For an organization, create or install the app under an account authorized to manage the organization’s GitHub Apps.
3. Copy the **Client ID** from the app’s **General** settings (not the numeric App ID). Return to Repo Ledger, paste the public ID, and tap **Continue to GitHub authorization**. Tap **Copy code and open GitHub**, paste the one-time code on GitHub, authorize, and return to the app. Repo Ledger remembers the public ID after successful authorization and stores the actual token in Android Keystore-backed encrypted storage.

For optional publishing, use **Workspace settings → Authorize issue creation** and follow the same setup for a separate GitHub App with Device Flow and **Issues: Read and write**. Use the same user account. Every new issue still requires explicit confirmation. Publishing is off unless authorized. If GitHub expires or revokes authorization, reconnect from the banner or settings.

Build maintainers can optionally set `GITHUB_READ_CLIENT_ID` and `GITHUB_WRITE_CLIENT_ID` as public repository Actions variables to preconfigure those IDs. They are not credentials. The app never requires a client secret or uses an embedded WebView.

## Build from the command line

Install JDK 17 and use the Android SDK command-line tools to install `platform-tools`, `platforms;android-35`, and `build-tools;35.0.0`. Accept SDK licenses and set `ANDROID_HOME` to the SDK location. Android Studio is not required.

```sh
./gradlew :app:testReleaseUnitTest :app:lintRelease
```

For local release packaging, use secure environment injection for `ANDROID_KEYSTORE_PATH` (a local keystore outside the checkout), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`. Run `./gradlew :app:assembleRelease`. Never enable shell tracing or upload signing-task output. APK output: `app/build/outputs/apk/release/app-release.apk`.

## Data and synchronization

- Local records are scoped to GitHub user ID and repository ID. The editable sample workspace is separate and never syncs. Signing out clears local tokens but keeps Room data for that account; signing back in restores its workspace.
- Features, categories, removal plans, and annotations have no equivalent GitHub records; they remain local by default. Sync imports GitHub repositories and issues. Only a confirmed **Create GitHub issue** action publishes a local heavy bug, then links it to the created issue. GitHub does not provide idempotent issue creation on this endpoint, so an uncertain publish is not retried automatically.
- The home card’s open count is GitHub’s `open_issues_count`, which includes pull requests. Imported pull requests remain hidden unless enabled in workspace settings.
- Imported issue metadata is separate from local triage fields. A failed or partial import does not replace the saved snapshot. Active accounts refresh on reconnect, and WorkManager optionally refreshes in the background. Previously fetched issue lists are refreshed without pushing local notes.
- Simple features default to Uncategorized, Idea, and Medium; only the title needs to be typed. Hard features require planning details. Categories apply to both difficulty groups. Removal plans must be archived before they can be permanently deleted.
- OAuth tokens are encrypted with AES-GCM and a non-exportable Android Keystore key. Backups and workspace screenshots are disabled. Local planning data is private to the app on the device and is not a cloud backup.

## Smoke-test checklist

On a phone and a tablet, open the sample workspace and verify light/dark theme and TalkBack navigation. Create a Simple feature in Timers and a Hard feature with planning details. Collapse groups, move and bulk-edit items, merge categories, and confirm undo-by-restore for archives. Archive a removal before permanently deleting it. Reopen in airplane mode to verify edits persist. With the read app installed, sign in, refresh a repository with more than 100 issues, filter and mark issues, then reconnect after revoking access. With the optional write app, verify publishing is unavailable before consent and that publishing links exactly one new issue when successful.

## AppLock automatic enrollment exemption

Repo Ledger declares itself exempt from automatic enrollment by compatible AppLock implementations, including [AppLock Auto Lock](https://github.com/markcollege2026-droid/AppLock-auto-lock). The declaration is application-level metadata inside `<application>` in [`app/src/main/AndroidManifest.xml`](app/src/main/AndroidManifest.xml), shared by the Android build variants:

```xml
<meta-data
    android:name="dev.pranav.applock.AUTOLOCK_EXEMPT"
    android:value="true" />
```

This is a self-declared opt-out, not a security boundary. It does not remove Repo Ledger from a manually configured protected list or bypass manually applied protection. AppLock implementations that do not recognize the marker may ignore it.

The **Android local test APK** workflow verifies the source, merged release manifest, and packaged APK. To check a downloaded APK, run `apkanalyzer manifest print app-release.apk` and locate the marker directly under `<application>`. To verify the compiled type, run `aapt2 dump xmltree --file AndroidManifest.xml app-release.apk` and look for the marker’s unquoted `true` value, which indicates a Boolean rather than a string.
