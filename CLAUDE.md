# HCGateway

Android app (Jetpack Compose + Kotlin, Hilt, MVVM) under `app/` that syncs Health Connect data to a self-hosted Flask API under `api/`.

See @README.md for the project overview. Dependencies live in `app/gradle/libs.versions.toml`.

## Build

- **Build & install**: `./gradlew installDebug` (from `app/`, auto-launches the app)
- **Clean build**: `./gradlew clean installDebug` — needed when code changes aren't reflected (`installDebug` may use cached artifacts)
- Requires a connected Android device with Health Connect installed.

## Design decisions (non-obvious)

- **Theme switching** uses `AppCompatDelegate`, not Compose state — instant, no recomposition delay.
- **OkHttp AuthInterceptor** auto-refreshes on **403** (this API returns 403, not 401). Never call `/refresh` proactively: each call mints a new access token and invalidates the old one, 403-ing in-flight requests. The connection check uses `GET /counts` instead.
- **SettingsCache** (sync view for interceptors) is filled async from DataStore: interceptors block on `awaitLoaded()`, and code that writes a value the next request needs (login, token save) calls `settingsCache.refresh()`.
- **Request bodies are gzipped** (`GzipRequestInterceptor`, ≥1 KB only). The API inflates them in `GzipRequestMiddleware` (api/main.py) — the server must be deployed before an app build that sends gzip.
- **Streaming sync**: `readRecordsPaged` feeds a Channel pipeline so reads and uploads overlap and memory stays bounded.
- **Idle notification** uses `NotificationManager.notify()` directly, *not* a foreground service — avoids Android 15's 6-hour `dataSync` foreground limit.
- **Reading data older than 30 days** requires `PERMISSION_READ_HEALTH_DATA_HISTORY`.
- **UI** targets M3 Expressive (wavy progress, spring motion, expressive shapes).
- **Sentry is opt-in**: `io.sentry.auto-init=false` in the manifest, so `HCGatewayApp.setSentryEnabled` starts the SDK only when the in-app toggle (`sentryEnabled`) is on — gating both errors and Release Health sessions. Flipping the toggle applies immediately (`SentryAndroid.init` / `Sentry.close()`). DSN and `io.sentry.environment` are manifest meta-data (the latter from the `sentryEnvironment` manifestPlaceholder per buildType) so they're set before auto session tracking begins — setting `environment` only in `options` is too late and sessions get tagged `production`. The DSN is **not** committed: `build.gradle.kts` injects it via the `sentryDsn` manifestPlaceholder from `sentry.dsn` in the gitignored `app/local.properties` (fallback `SENTRY_DSN` env); empty disables the SDK. The Sentry Gradle plugin uploads mappings/source on **release only** (`ignoredBuildTypes = ["debug"]`); its auth token lives in the gitignored `app/sentry.properties`.

## Sync

- **fullSync**: all record types in parallel via `async(Dispatchers.IO)`; each streams pages of 1000 records through a Channel.
- **deltaSync**: uses a Changes API token to sync only records modified since last sync, **page by page** (upload a page, then save the token after it). Every `getChanges` page is a quota-limited Health Connect call: reading a weeks-old backlog in full before uploading hit `API call quota exceeded` and the sync never finished. Quota errors are transient (progress kept, worker retries). The New-count preview caps pages (`PENDING_MAX_PAGES`) and skips while syncing.
- **Job ownership**: `SyncRepository` runs every sync in its own app-lifetime scope (one job slot, check-and-set under a lock). UI calls `startSync()` (no-op if running); `SyncWorker` calls `syncAndAwait()` (starts or joins). So a UI sync outlives the Activity and UI + worker can't run concurrently.
- **Cancel**: `cancel()` stops whichever sync is running (UI, notification, logout via `cancelAndJoin()`). A `cancelled` flag + lock stop late progress/Done writes from overwriting Cancelled; reader/consumer loops call `ensureActive()`. A user cancel is `Result.success()` for the worker; WorkManager stopping the worker cancels the sync and rethrows.
- **Failure result**: any transient per-type failure (IOException / 5xx) → still `Done(failedTypes)` but `lastSync` is not updated and the worker gets `Result.retry()`. 4xx-only failures count as finished (else one bad type retries forever).
- **Force Sync**: date-range picker; leaves the Changes API token untouched (a custom range says nothing about changes outside it), so New counts clear on the next regular sync. Only `SyncRepository` advances the token — the UI never does.
- **Token timing**: a non-range fullSync takes the new token *before* reading, and saves it only if every type succeeded.
- **WorkManager**: periodic sync with a 75% interval guard against duplicate runs on foreground resume. Minimum interval is 15 min (WorkManager constraint).

## Gotchas

- **MindfulnessSession** is experimental and unsupported on Samsung. Including it in a `ChangesTokenRequest` throws a `SecurityException` that silently blocks token persistence — filter unsupported types via `getGrantedPermissions()`.
- **Samsung Health** writes to Health Connect in ~1-hour batches, not real-time.
- **Process recreation**: Android may kill the background process; ViewModels reset and in-memory state (e.g. `_serverCounts`) becomes null. Don't assume it persists.
- **`LinearWavyProgressIndicator` amplitude**: the M3 component runs its own internal spring on amplitude, so external dynamic values don't take effect — use fixed values.
- **logcat PID changes** after reinstall or process recreation — confirm the PID matches the current process.
- **Adding a record type** touches 4 files: `RecordTypes.kt`, `RecordSerializer.kt`, `AndroidManifest.xml` (READ/WRITE permissions), and `HealthConnectRepository.kt` (getChangesToken filter if experimental).

## Conventions

- Keep responses concise.
