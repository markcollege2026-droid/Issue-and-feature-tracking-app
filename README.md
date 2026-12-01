# Issue Tracker - Agent B

**Experimental Variant:** `agentb`  
**Application ID:** `io.github.markcollege2026droid.issuetracker.agentb`  
**Launcher Name:** `Issue Tracker - Agent B`

## Purpose

A native, offline-first Android application for tracking what you want to **fix**, **add**, or **remove** in your GitHub repositories. Designed to be installed simultaneously alongside the existing app and other experimental variants via a unique Application ID, launcher label, Room database, DataStore preferences, Keystore alias, and OAuth callback URI scheme (`issuetracker-agentb://oauth/callback`).

## Main Functionality

- **GitHub Authentication:**
  - GitHub OAuth 2.0 via **Android Custom Tabs + PKCE** (no embedded WebView, no client secret in APK).
  - Direct **Personal Access Token** sign-in validated against `GET /user`.
  - Tokens encrypted at rest with **Android Keystore (AES-256-GCM)**.
  - Multi-account switching, sign-out, and expired/revoked token handling.
- **Home Screen (Repositories):**
  - Paginated `GET /user/repos` sync with local Room caching.
  - Shows name, owner, description, language, public/private visibility, open GitHub issue count, local feature count, local removal count, heavy-bug count, and last updated date.
  - Search, owner/language/visibility/tracked-item filters, sorting (name, updated, issues, tracked items), pull-to-refresh, and responsive phone/tablet grid layout.
- **Repository Screen (3 Sections):**
  1. **Heavy Bugs / Issues:** Paginated `GET /repos/{owner}/{repo}/issues` (excluding PRs by default), mark imported issues as Heavy Bugs, severity/impact/repro steps, summary metrics (Total, Critical, Open, 7d Updated), local heavy-bug creation, and optional explicitly-enabled GitHub issue publishing with duplicate prevention.
  2. **Features to Add:** Separate **Simple** and **Hard** features (visually distinguished with icons + labels, not color alone), collapsible per-repo **Category** groups (empty categories stay visible with Add action), category create/rename/reorder/merge/safe-delete (never silently deleting features), inline category creation, duplicate/archive/delete, search/filter, and bulk actions.
  3. **Things to Remove:** Dedicated removal-management list with reason, risk, status, affected component, replacement behavior, linked issue/PR, search/filter, archive, and confirmed deletion.
  - Preserves unsaved drafts when switching sections.

## Technology Stack & Architecture

- **Language & UI:** Kotlin, Jetpack Compose, Material 3 (Light, Dark, System/Dynamic themes), adaptive phone (`NavigationBar`) & tablet (`NavigationRail` + adaptive grid) layouts.
- **Architecture:** MVVM with `ViewModel` + `StateFlow`, Hilt DI, offline-first Repository pattern.
- **Persistence:** Room (`issue_tracker_agentb.db`) as single source of truth, DataStore Preferences (`issue_tracker_agentb_prefs`), Android Keystore AES-256-GCM token storage.
- **Networking & Background Sync:** Retrofit + OkHttp + Kotlinx Serialization, `Link` header pagination, retry/backoff, rate-limit handling, optional periodic WorkManager sync.

## GitHub Authentication Setup

### Option 1: GitHub OAuth (Custom Tabs + PKCE)
1. In GitHub Settings -> Developer settings -> OAuth Apps, create an OAuth App (or GitHub App with OAuth).
2. Set the **Authorization callback URL** to:
   ```
   issuetracker-agentb://oauth/callback
   ```
3. Copy the **Client ID** (do **not** use or store a Client Secret in the app) and paste it into the app's sign-in screen or Settings.

### Option 2: Personal Access Token
1. Create a fine-grained or classic GitHub Personal Access Token with repository and issue read access (and issue write access only if you plan to enable optional GitHub issue publishing).
2. Paste it in the **Personal Access Token** card on the sign-in screen.

## Offline Behavior

- All local planning records (Features, Categories, Removal Items, Heavy Bugs) and cached repositories/issues are stored in Room.
- Creating, editing, archiving, reordering, searching, and filtering work fully offline.
- Remote sync never overwrites local heavy-bug metadata or pending local edits.
- Local features and removal items are never automatically published to GitHub.

## Signing Approach & Limitations

- A dedicated, stable PKCS12 keystore is committed at `signing/debug-release.keystore` (alias `agentb-release`) for personal installation and testing (not Google Play distribution).
- Release builds have `isDebuggable = false` and are signed with this key so subsequent builds can update earlier installations of `agentb` without uninstalling.

## Build, Download & Installation

### Build locally
```bash
gradle wrapper --gradle-version 8.11.1
./gradlew :app:lintRelease
./gradlew :app:testReleaseUnitTest
./gradlew :app:assembleRelease
```
The signed APK is generated at `app/build/outputs/apk/release/app-release.apk`.

### Download from GitHub Actions
1. Open the **Actions** tab in GitHub and select the latest **Android Release Build (Agent B)** workflow run.
2. Download the artifact named **`github-tracker-agentb-release-apk`**.
3. Extract `app-release.apk` and install it on your Android device (Android 8.0 / API 26+).

## Known Limitations

- GitHub OAuth Apps historically require a client secret on GitHub's `/login/oauth/access_token` endpoint unless configured as a GitHub App with PKCE enabled; Personal Access Token sign-in is provided alongside OAuth PKCE so real GitHub authentication works immediately without a backend proxy.
- Instrumented on-device UI tests are not executed in the headless CI runner; JVM + Robolectric unit tests cover Room database operations, offline persistence, GitHub API pagination/error/rate-limit/retry handling, and filtering/sorting logic.
