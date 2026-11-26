# Phase 0 recon: IPTVnator fork

Date: 2026-11-26. Upstream commit read: `41dfa790f` (master).
Scope: read-only. No code was changed; this file is the only addition.

Sources read: `tv-shell/README.md`, `tv-shell/AGENTS.md`, the Gradle project in
`tv-shell/android/`, `.github/workflows/build-tv-shell-apk.yml`, the Angular
storage and import code in `libs/` and `apps/web/`, and `apps/tv/`.

## How the APK is put together (context for every answer below)

```text
APK (package org.tvshell.iptvnator)
├── Java: ShellApp → TvShellServer (NanoHTTPD on 127.0.0.1:43330)
│     ├── /            Angular PWA bundle from assets/www (built from apps/web)
│     ├── /tvshell/*   tv.js remote-control layer, injected before the bundle
│     └── /api/*       WebBackend: M3U parse, Xtream and Stalker proxy (no storage)
├── MainActivity: one full-screen WebView on that origin
└── window.TvShell.postMessage bridge (main frame, loopback origin only) → TvShellBridge.java
```

The Java side has no playlist storage at all. Every playlist lives in the
WebView's IndexedDB, owned by the Angular app.

## 1. Where playlist sources are stored and loaded

**Storage: IndexedDB inside the WebView, origin `http://127.0.0.1:43330`.**

| What | File |
| --- | --- |
| DB name `iptvnator`, single store `playlists`, key `_id` | `libs/shared/interfaces/src/lib/indexed-db.config.ts` |
| `Playlist` record (M3U `url`, Xtream `serverUrl`/`username`/`password`, Stalker `portalUrl`/`macAddress`, `epgUrls`, `position`) | `libs/shared/interfaces/src/lib/playlist.interface.ts` |
| Picks the store: `indexeddb` in the APK, `electron` on desktop, `server` when connected to a hosted IPTVnator | `libs/services/src/lib/playlist-storage-backend.ts` |
| CRUD: `getAllPlaylists`, `addPlaylist`, `addManyPlaylists`, `updatePlaylist`, `updateManyPlaylists`, `deletePlaylist`, `updatePlaylistPositions`, `removeAll` | `libs/services/src/lib/playlists.service.ts` |
| NgRx flow: `parsePlaylist$` → `addPlaylist$` → `PlaylistsService.addPlaylist` | `libs/m3u-state/src/lib/effects.ts` (lines ~387–445), `actions.ts` |
| Favourites, history, activity (separate IndexedDB helpers) | `libs/services/src/lib/{favorites-sync,history-sync,activity-sync}/` |
| Android-specific: the port is pinned once (`Prefs.KEY_SERVER_PORT`) because IndexedDB is bound to the origin | `tv-shell/android/app/src/main/java/org/tvshell/iptvnator/Prefs.java`, `server/TvShellServer.java` |

**Loading an M3U URL:** the PWA calls `POST /api/provider-targets` (registers
the URL, gets a `targetId`) then `GET /api/parse?targetId=…`. Xtream and
Stalker go through `GET /api/xtream` and `GET /api/stalker`. All routes are in
`tv-shell/android/backend/src/main/java/org/tvshell/iptvnator/backend/WebBackend.java`.
The backend also serves `/api/config.js`, which sets
`window.__IPTVNATOR_CONFIG__.BACKEND_URL`.

**Add-source UI** (what managed mode must hide):

- Dialog: `libs/playlist/import/feature/src/lib/add-playlist-dialog/add-playlist-dialog.component.ts`
- Its tabs: `url-upload/`, `xtream-code-import/`, `stalker-portal-import/`, `file-upload/`, `text-import/`, `auto-import/` (same folder)
- Opened from `apps/web/src/app/services/workspace-shell-actions.service.ts` (`openAddPlaylistDialog`)
- Callers of that action: `libs/workspace/shell/feature/src/lib/workspace-sources/workspace-sources.component.ts`,
  `workspace-shell/workspace-shell.component.html`, `services/workspace-shell.facade.ts`,
  `services/workspace-shell-header.service.ts`, `services/helpers/workspace-shell-command-builders.ts`,
  `workspace-sources-filters-panel/…component.ts`,
  `libs/workspace/dashboard/feature/src/lib/rails/workspace-dashboard-rails.component.ts`,
  `apps/web/src/app/global-collection-route.component.ts`,
  `libs/portal/downloads/feature/src/lib/downloads.component.ts`,
  `libs/portal/shared/util/src/lib/portal-shell-actions.ts`
- Edit and delete for an existing source also live in the workspace sources screens; managed rows need those locked too.
- Backup import (Settings → Backup) can also create playlists: `libs/services/src/lib/playlist-backup.service.ts`.

**Useful existing code for sync.** The PWA already knows how to mirror playlists
from a server: `libs/services/src/lib/source-sync/`. Its `SourceDefinition`
type (`libs/shared/interfaces/src/lib/source-sync.interface.ts`) has
`kind: 'm3u-url' | 'm3u-text' | 'xtream' | 'stalker'` plus `url`, `serverUrl`,
`username`, `password`, `portalUrl`, `macAddress`. This is almost the same as
the plugin's playlist row. `source-sync/source-materializer.ts`
(`materializeSource`) turns a definition into a stored `Playlist`, keeping
favourites and history when only the title changes. That full "server store"
mode expects an IPTVnator server (`/v1/sources`, instance IDs, pairing,
write-back), so we should reuse the mapping and materializer, not the whole mode.

## 2. Where to put device registration and server sync

**Recommendation: split it. Java owns identity, the token, the network call
and the status gate. Angular only applies the playlist list and hides the add-source UI.**

| Piece | Layer | Why |
| --- | --- | --- |
| MAC-style ID from `Settings.Secure.ANDROID_ID` | Java | Only native code can read it. |
| `POST /register`, `GET /config` to the plugin | Java (OkHttp is already a dependency) | Keeps the app token out of JavaScript and out of the WebView, where any XSS or a remote-debug session could read it. |
| Token storage | Java, Android Keystore | The shell already does this for paired-server credentials: `ui/PairedCredentialStore.java`. Same pattern. |
| Activation screen (MAC, key, website, status) | Java, a native Activity or layout | It must show even when the WebView is missing, too old, or the bundle fails to start (all real cases, see the error panel in `MainActivity`). The settings screen `ui/SettingsActivity.java` is the model. Shown before `MainActivity` loads the WebView when status is new, expired or blocked. |
| Offline grace (7 days) | Java, `Prefs` | Store the last `/config` answer and its time; decide trial/active/expired/blocked/offline before the web app runs. |
| Writing playlists into IndexedDB | Angular | IndexedDB belongs to the WebView origin. Java cannot write it. |
| Hiding Add/Edit/Delete source UI | Angular | The UI is Angular. A flag such as "managed" gates the callers listed in point 1. |

**How the two talk.** Java hands the last `/config` playlists to the page
through the existing `TvShell` bridge (`ui/TvShellBridge.java`; it already has
commands such as `onReady`, `openSettings`, `connectLibrary`). A small Angular
initializer (modelled on `provideSourceSync()` in
`apps/web/src/app/services/source-sync.providers.ts`) asks for them, maps them to
`SourceDefinition`, runs `materializeSource`, and upserts with
`PlaylistsService.addManyPlaylists` / `updateManyPlaylists`. It deletes managed
rows that are no longer on the server. Each row gets a marker (for example
`managed: true` on `Playlist`), so the app replaces only managed rows and keeps favourites and history.

**Do not add a new loopback HTTP route for this.** The README's security model
says any app on the device can call `127.0.0.1:43330`. A
`/api/managed-config` route would leak the customer's provider passwords to other
apps. The bridge only runs for the main frame of the loopback origin, so use it.

**Refresh button:** an Angular button sends a bridge command (for example
`syncManaged`). Java calls `/config`, then returns the new list the same way.

**Detecting the shell from Angular:** `window.__tvShell` / `window.TvShell` are
already used by `libs/services/src/lib/android-shell-controls.ts` and
`apps/web/src/app/services/runtime-config.ts` (`runtimeContext.tvShell`).

**Hosted library features to switch off in managed mode.** Native Settings has
"Connect to hosted library", QR pairing, NAS and Cloudflare Access (`ui/Hosted*.java`,
`ui/Pairing*.java`, `ui/NasLibrarySession.java`, `ui/LibraryQr*.java`). If they stay
on, a customer can switch the app to a different playlist source. Hide them in
Phase 3. They can be left in the code, just not reachable.

## 3. IPTVnator links, update checks and donate prompts to remove

**Update checks**

| Where | What it does |
| --- | --- |
| `apps/web/src/app/settings/settings-app-version.service.ts:66` | Calls `https://api.github.com/repos/4gray/iptvnator/releases`. It **does run in the APK**: `settings.component.ts:386` calls `checkAppVersion()` whenever the service worker is off, and `runtime-config.ts:57` turns it off inside the TV shell. It would tell your customers to update to upstream IPTVnator. |
| `apps/web/src/app/settings/settings-app-update.facade.ts` | Holds the result and drives the "update available" chip in About. |
| `apps/web/src/app/settings/settings-about-section.component.html` | Update chip, "Check for updates", release-notes and update-channel blocks. The PWA and desktop parts are hidden in the APK; the version note from the GitHub check still shows. |
| `apps/web/src/app/services/pwa-update.service.ts`, `app-update-notification-panel.component.ts`, `app-startup-recovery.component.ts` (`STARTUP.CHECK_UPDATES`) | PWA/desktop update UI. Inactive in the APK (no service worker), but worth stripping or gating during clean-up. |
| `.github/workflows/build-tv-shell-apk.yml` (release notes text) | The release title and notes say "IPTVnator Android TV". |

**Donate / sponsor**

- `apps/web/src/app/settings/settings-about-section.component.html`, lines ~423–455: support card with `https://github.com/sponsors/4gray` and `https://ko-fi.com/4gray`.
- `libs/workspace/shell/util/src/lib/settings-search/settings-search-entries.ts:391`: settings-search entry with keywords `donate`, `sponsor`, `support`.
- `libs/ui/components/src/lib/app-icons/app-icons.ts:23`: the `support` icon (only used by that card).
- i18n strings `SETTINGS.SUPPORT_*` in `apps/web/src/assets/i18n/*.json` (all languages).

**Links to the original project**

| Where | Link |
| --- | --- |
| `settings-about-section.component.html:362` | `https://github.com/4gray/iptvnator` (GitHub card) |
| `settings-about-section.component.html:382` | `https://4gray.github.io/iptvnator/` (blog card) |
| `settings-about-section.component.html:397` | `https://t.me/iptvnator` (Telegram card) |
| `apps/web/src/app/settings/settings-backup-section.component.html:132` | `https://github.com/4gray/iptvnator/releases` |
| `apps/web/src/app/settings/settings-server-about-dialog.component.ts:5` | `…/4gray/iptvnator/blob/master/docker/README.md` (hosted server help) |
| `libs/ui/playback/src/lib/external-player-info-dialog/external-player-info-dialog.component.ts:30` | `…/4gray/iptvnator/wiki/…mpv…` |
| `apps/web/src/index.html:15,18` | `og:url` and `og:image` on `4gray.github.io` |
| `tv-shell/android/app/src/main/java/org/tvshell/iptvnator/ui/HostedAccessOAuth.java:65` | `client_uri` = `https://github.com/4gray/iptvnator` (Cloudflare Access; goes away if hosted mode is hidden) |

`http://iptvnator.local` in `libs/shared/m3u-utils/…` and `libs/tv/data-access/src/backend.ts` is only a dummy base for URL parsing. It is not a link and can stay.

**Name and icon (for Phase 4, listed here so nothing is missed)**

- Android: `tv-shell/android/app/src/main/res/values/strings.xml` (`app_name` and about 15 strings that say "IPTVnator"), `values-fr/strings.xml`, `mipmap-*/`, `drawable*/banner`, `res/xml/shortcuts.xml` (targetPackage), launcher art made by `tv-shell/tools/gen-brand-assets.mjs`.
- Package ID: `applicationId` and `namespace` `org.tvshell.iptvnator` in `tv-shell/android/app/build.gradle`. The OAuth scheme `org.tvshell.iptvnator://oauth/callback` and the `iptvnator://pair` deep link are in `AndroidManifest.xml`. Changing `applicationId` alone is enough for a new install identity. Renaming the Java package is optional and a lot of churn.
- PWA: `apps/web/src/index.html` (title, splash text "IPTVnator"), `apps/web/src/manifest.webmanifest`, `apps/web/src/assets/icons/`, About hero (`settings-about-section.component.html`, text "IPTVnator" and logo).
- Upstream `TRADEMARK.md` asks redistributed modified builds to use a different name and icon, which Phase 4 already does. Keep `LICENSE.md` (MIT) and add the "based on IPTVnator" line.

## 4. Building the APK

### Locally

Prerequisites: Node (version in `.nvmrc`) with pnpm, **JDK 17** (not 25; Gradle
8.14.3 fails with "Unsupported class file major version 69"), Android SDK 36,
NDK 28.2.13676358.

```bash
# from the repository root
pnpm install --frozen-lockfile --ignore-scripts
pnpm nx build web --configuration=pwa
tv-shell/scripts/bundle-pwa.sh dist/apps/web
sdkmanager "platforms;android-36" "ndk;28.2.13676358"
cd tv-shell/android
./gradlew :backend:check :app:assembleRelease
# output: tv-shell/android/app/build/outputs/apk/release/app-release.apk
```

Notes:

- **Windows:** the README supports only macOS or x86-64 Linux, because
  `preBuild` runs `scripts/build-media3-ffmpeg.sh` with bash to compile FFmpeg
  with the NDK. On this Windows PC use WSL2 (Ubuntu) or GitHub Actions.
- Without signing variables the release APK is signed with the committed debug
  key (`tv-shell/android/app/debug.keystore`, password `android`). For your own
  key set `TVSHELL_KEYSTORE_PATH`, `TVSHELL_KEYSTORE_PASSWORD`, `TVSHELL_KEY_ALIAS`,
  `TVSHELL_KEY_PASSWORD`.
- `versionCode` comes from `TVSHELL_VERSION_CODE` (defaults to 1 locally). CI
  uses the commit time in minutes.
- Other checks: `node --test tv-shell/tests/*.test.mjs`, `./gradlew :app:hostedConnectionTests`.

### With GitHub Actions

Workflow: `.github/workflows/build-tv-shell-apk.yml` ("Build TV shell APK").

- Runs automatically on pushes to `master` and on pull requests that touch `tv-shell/**`, the workflow, `package.json` or `pnpm-lock.yaml`.
- Manual run: **Actions → Build TV shell APK → Run workflow**, or
  ```bash
  gh workflow run build-tv-shell-apk.yml --repo online1220/iptvnator --ref master \
    -f create_release=true -f prerelease=false
  ```
  `create_release=true` publishes a GitHub release `tv-shell-v0.1.0-<run>`. Untick `prerelease` in a fork that ships to its own users.
- Output: artifact `iptvnator-tv-shell-<versionName>-<sha7>.apk` (plus the FFmpeg source archive for LGPL).
- Release signing: add repository secrets `TVSHELL_KEYSTORE_B64` (base64 keystore), `TVSHELL_KEYSTORE_PASSWORD`, `TVSHELL_KEY_ALIAS`, `TVSHELL_KEY_PASSWORD`.
- **Forks have Actions turned off by default.** Enable them once under the fork's **Actions** tab before the first run.

**Signing key warning (from the plan, confirmed by the code):** the Android ID
is per signing key. The first APK a customer installs must already use your
final release key, or their MAC-style ID changes when you switch keys.

## 5. Later LG webOS build (`apps/tv`)

- **It is a different app, not the Angular PWA.** `apps/tv` is React + Vite
  (`apps/tv/src/main.tsx`, `vite.config.ts`) with its own libraries in
  `libs/tv/{data-access,feature,ui,util,testing}`. It also builds for Samsung
  Tizen (`apps/tv/tizen/`, `package-tizen.mjs`). None of the Android Java work
  carries over. Registration, sync, Activation screen and managed mode must be written again in TypeScript there.
- **Package:** `pnpm nx run tv:package` runs `ares-package dist/apps/tv -o dist/tv-package`
  (`apps/tv/project.json`). It needs LG's `ares-cli` installed.
- **App ID and title:** `apps/tv/public/appinfo.json` (`id: com.iptvnator.tv.prototype`,
  `title: IPTVnator TV`, `vendor: IPTVnator`, icons). `requiredACG` is empty today.
- **Device ID:** LGUDID via `luna://com.webos.service.sm/deviceid/getIDs`. Per
  LG's docs this needs the device-ID permission declared in `appinfo.json`. It
  does not work in the emulator (check the exact permission name against the LG page linked in the plan).
- **Backend still needed:** provider calls go through `libs/tv/data-access/src/transport.ts`
  and `backend.ts` to the IPTVnator web backend (`apps/web-backend`), because a
  TV app cannot call Xtream/Stalker/M3U hosts directly (CORS). If the plugin owns
  the playlists, the backend's source library and phone-setup page are no longer
  needed. Its provider proxy still is. So a VPS running the Docker image stays on the LG list.
- **Allowed origin:** the backend accepts only origins in `CLIENT_URL`
  (`apps/web-backend/src/app/web-backend-app.ts:547`). A packaged webOS app's
  origin is `file://<appId>-webos`, so after the rebrand add
  `file://<newAppId>-webos` to `CLIENT_URL` in `docker/docker-compose.yml`.
- **Local storage:** IndexedDB `iptvnator-tv-user-data` (`libs/tv/data-access/src/storage.ts`).
  Managed playlists would be written there.
- **Target:** webOS 5.x / Chromium 68 (`apps/tv/README.md`), so new code must
  build for that old engine.

## Things to settle before Phase 3

1. Confirm the split in point 2 (Java: ID, token, status, network; Angular: apply playlists, hide UI).
2. Turn off the hosted-library, pairing and QR features in managed mode, or customers can load other playlists.
3. Add a `managed` marker to the `Playlist` type, or keep a separate list of managed IDs.
4. Build on WSL2 or GitHub Actions, not native Windows.
5. Create the release keystore before the first customer APK.
