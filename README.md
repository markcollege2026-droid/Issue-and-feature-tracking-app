# Issue Tracker - Agent A (`agenta`)

**Experimental Variant:** `agenta`  
**Application ID:** `io.github.markcollege2026droid.issuetracker.agenta`  
**Launcher Name:** `Issue Tracker - Agent A`  
**Custom OAuth Scheme:** `issuetracker-agenta://oauth/callback`

---

## Purpose

A native Android application for tracking what you want to **fix**, **add**, or **remove** across your GitHub repositories. Selecting any repository opens three dedicated planning sections:

1. **Heavy Bugs / Issues** — Import GitHub issues (paginated, pull requests excluded by default), mark high-impact issues as Heavy Bugs, add severity/impact/reproduction notes, create local heavy bugs, and optionally publish them to GitHub when explicitly enabled.
2. **Features to Add** — Organize **Simple Features** (quick capture: Title + Category) and **Hard Features** (problem/goal, proposed approach, affected areas, dependencies, acceptance criteria, effort) inside per-repository collapsible categories.
3. **Things to Remove** — Track deprecated code, features, or components to remove with risk level, status, affected component, replacement behavior, and permanent-delete confirmation.

---

## Simultaneous Installation Compatibility

This variant is configured to install alongside the original application and any other experimental variant on the same Android device:

- Unique `applicationId`: `io.github.markcollege2026droid.issuetracker.agenta`
- Unique launcher label: `Issue Tracker - Agent A`
- Unique Room database: `issue_tracker_agenta.db`
- Unique DataStore preferences: `issue_tracker_agenta_prefs`
- Unique Android Keystore alias: `issue_tracker_agenta_master_key`
- Unique OAuth callback URI: `issuetracker-agenta://oauth/callback`
- Unique WorkManager job name: `issue_tracker_agenta_periodic_sync`

---

## Technology Stack & Architecture

- **Language & UI:** Kotlin, Jetpack Compose, Material 3, Light & Dark Themes, responsive Phone (`NavigationBar`) & Tablet (`NavigationRail` + adaptive `LazyVerticalGrid`) layouts
- **Architecture:** MVVM with `ViewModel` + `StateFlow` + unidirectional data flow
- **Dependency Injection:** Hilt (`@HiltAndroidApp`, `@HiltWorker`)
- **Persistence:** Room (offline-first source of truth, UUID local keys, GitHub ID deduplication, non-destructive migrations)
- **Networking:** Retrofit + OkHttp + Kotlinx Serialization
- **Security:** Android Keystore (`AES/GCM/NoPadding`) + DataStore Preferences for encrypted token storage
- **Background Sync:** WorkManager (optional periodic refresh)
- **OAuth:** Android Custom Tabs (`androidx.browser`) with PKCE (`S256`) — no embedded WebView, no client secret in APK

---

## GitHub Authentication Setup

### Option 1: GitHub OAuth (PKCE via Custom Tabs)
1. Create a GitHub OAuth App (or GitHub App) with callback URL:
   ```
   issuetracker-agenta://oauth/callback
   ```
2. Enter the **Client ID** in the app's Sign-In or Settings screen.
3. Tap **Sign in with GitHub OAuth** to authenticate via Android Custom Tabs.

### Option 2: Personal Access Token (PAT)
1. Generate a fine-grained or classic GitHub Personal Access Token with repository & issue read permissions (and issue write permission only if you want optional GitHub issue creation).
2. Paste the token in the Sign-In screen. It is validated against `GET /user` and encrypted immediately using Android Keystore.

---

## Offline-First Behavior

- Room is the single source of truth for all local planning data.
- Viewing cached repositories, cached issues, and creating/editing/archiving/reordering/searching/filtering features, categories, removal items, and heavy bugs all work fully offline.
- Remote syncs never silently overwrite local heavy-bug annotations or delete local planning items.
- Local features and removal items are **never** automatically turned into GitHub issues.

---

## Signing Strategy & Limitations

- A dedicated stable PKCS12 keystore is committed at `signing/debug-release.keystore` (alias `agenta-release-key`) for personal installation and testing (not Google Play distribution).
- Release builds have `isDebuggable = false` and are signed with this stable key so future builds of `agenta` update cleanly in place.

---

## Building & Downloading the APK

### GitHub Actions (Automated)
Every push to `arena/73152fbf-issue-and-feature-tracking-app` runs `.github/workflows/android-release.yml`, which executes:
- `./gradlew :app:lintRelease`
- `./gradlew :app:testReleaseUnitTest`
- `./gradlew :app:assembleRelease`
- `apksigner verify` & `aapt2 dump badging` checks

Download the signed APK from the workflow run's **Artifacts** section under:
- `github-tracker-agenta-release-apk`

### Local Build
```bash
./gradlew :app:assembleRelease
```
Output: `app/build/outputs/apk/release/app-release.apk`

### Installing on Android
```bash
adb install -r app-release.apk
```
Or download the artifact on your Android device and open it to install.

---

## Known Limitations

- OAuth PKCE requires configuring your own GitHub OAuth Client ID (no confidential client secret is embedded in the APK).
- Instrumented UI tests on an Android emulator are not executed in the Linux GitHub Actions runner; Robolectric + Room + MockWebServer JVM unit tests are executed on every build.
