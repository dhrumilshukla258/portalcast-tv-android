# CLAUDE.md

Start-here map for Claude Code in this repository.

## What this is

Native Android TV app (Kotlin, Jetpack Compose for TV, Media3/ExoPlayer). It is a first-party
client of `portalcast-server` over its `/api/v2/*` surface, signed in through the server's own
user system (device-code pairing or email/password). Package `com.portalcast.tv`.

Read before changing anything:
- [docs/api-contract.md](docs/api-contract.md): every server call the app makes, field for field.
  `data/model/` must match it; nothing enforces that across repos.
- [docs/architecture-plan.md](docs/architecture-plan.md): decisions, package layout, screens.
- [Project ecosystem skill](.claude/skills/project-ecosystem/SKILL.md): how this repo relates to the
  server and the web app. Do not port web components here.
- [Design system](https://github.com/dhrumilshukla258/portalcast-webui/blob/main/docs/design-system.md): colours, type, spacing, cards, panels (one copy, in the web repo).
- [docs/test-checklist.md](docs/test-checklist.md): manual checks.
- Skills in `.claude/skills/`: `data-layer`, `app-structure`, `project-ecosystem`.

## Structure (`app/src/main/java/com/portalcast/tv`)

- `PortalcastApp.kt`: Application; owns `di/AppContainer` (manual DI, no Hilt) and the Coil loader.
- `data/net/`: `ApiService` (Retrofit, one fun per route), `Json` (kotlinx, lenient serializers for
  mixed-type ids), `DynamicBaseUrlInterceptor` (the user's server origin per request),
  `AuthInterceptor` (Bearer + proactive refresh), `TokenAuthenticator` + `TokenRefresher` (reactive
  single-flight refresh), `ApiError`, `AnswerVersions` (`v=` cache addresses), `EpgStream` (stream
  parser for the guide), `UserAgent`.
- `data/model/`: response and request shapes. Everything nullable, `LenientStr`/`LenientInt` for ids.
- `data/store/`: `SessionStore` (server URL, tokens, user; DataStore) behind the `SessionSource`
  interface the network layer uses; `LocalPrefs` (device-only: last tab, direct live streams,
  external player, theme).
- `data/repo/`: `Repositories.kt` interfaces; one `Default<Name>Repository.kt` each (auth, user, live,
  vod, series, discover); `SessionCache`/`KeyedSessionCache` (per-session TTL, single-flight),
  `DiskCache` (answers kept across restarts), `RepoSupport` (category `*` fallbacks, synthetic All
  group), `ApiPaths` (route constants for cold-cache mapping).
- `playback/`: `PlaybackSession` (+ `PlaybackHolder`), `DefaultStreamResolver`,
  `DefaultProgressReporter`, `PlayerFactory`, `StreamTries`, `ExternalPlayer`, `SubtitleCues`, `SubtitlePrefs`.
- `ui/nav/`: `Routes` (and `HomeTab`), `AppNavHost` (session-gated), `TitleTransitions`.
- `ui/<feature>/`: auth, home (top tabs), discover, live, movies, series, search, sports, people,
  person, mylist, player, settings; `ui/components/` shared pieces; `ui/theme/`; `ui/Copy.kt`
  (words shown on more than one screen, defined once).
- `util/`: `ImageUrl` (the one `/api/images` rule), `ImageSizes`, `Jwt` (exp decode), `TitleKey`.

## Rules that are easy to get wrong

- Never play `cmd` from a list/detail response or show `stream_icon`/`cover`.
  Live: play `channel.cmd`. VOD/episode: `/api/v2/movie-link`, prefix the origin.
  A `cmd` may be sealed (`sealed:...`): hand it back as is, never parse or log it.
- Always pass `category` (use `*`) on `/movies` and `/series`; page size is 14, fixed.
- Always resolve a movie's file (`resolveFile`) before movie-link. Do not treat `cmd != null` as
  "already a file": Stalker list items all carry `cmd`, and sending the list id gives
  `nothing_to_play`. Fall back to `item.id` only when resolve fails on a Discover-resolved item.
- Progress rows and `meta` must mirror the web app (two rows per episode save, `catalogId`), or
  Continue Watching diverges across devices.
- The User-Agent must never contain Tizen/SMART-TV/SmartTV/Web0S/WebOS (the server then ignores `proxy=1`).
- A 302/403 on the four list routes means the server cache is cold, not a bug.
- Do not use `/api/config`; `provider-key` is the non-admin way to learn the provider.
- `AppJson` has `encodeDefaults = false`: a request field that must be sent even at its default
  needs `@EncodeDefault` (see `LoginRequest.clientType`, `ProgressRecord`).
- Interceptors may only throw `IOException`s; OkHttp swallows anything else (see `NoServerConfiguredException`).
- Compose key handlers: `onKeyEvent`/`onPreviewKeyEvent` go BEFORE `focusable()` in the chain; after
  it they are children of the focus target and never fire. Request initial focus after a frame and retry.
- Text fields use `ui/components/TvTextField`: read-only while merely focused, editable on Center.
  An open keyboard captures the d-pad and traps focus.
- Rows/grids that replace a focused element (Retry to content) must not leave focus nowhere.
- Do not use `Modifier.focusRestorer()`: on Compose 1.7 it crashes when the remembered item is
  disposed. Use `ui/components/FocusMemory` (`focusMemory` on the list, `rememberedIn` on each child).
- Poster grids use `ui/components/GridFocus` (`keepColumn` on the grid, `gridItem` on each card);
  otherwise holding Down outruns composition and focus falls to column 1.
- Lazy-list keys are item ids (`uniqueKeys`), never `"$index:$id"`: positional keys change when a
  page is appended and re-sorted, which throws focus to the top.
- Full-screen art and gradients are drawn into one offscreen layer (`CompositingStrategy.Offscreen`);
  re-shading them every frame is slow on mid-range TV GPUs. Measure with
  `dumpsys gfxinfo com.portalcast.tv` before and after UI changes.
- Episode numbers, titles and air dates come from `ui/series/EpisodeInfo` (same rules as the web
  app's `utils/episodeInfo.ts`); Search groups by the server's `title_key` (fallback `util/TitleKey`).
- Words shown on several screens live in `ui/Copy.kt`; the web app keeps its own copy in `src/copy.ts`.
  Change both together.
- Rules the web app shares (variant labels, episode order, seek ramp, trying a stream again) have one JSON file of cases,
  `app/src/test/resources/shared-cases/`, the same file as the web repo's `tests/shared-cases/`;
  `SharedCasesTest` runs it. Change a case in both repos.

## Build

```bash
JAVA_HOME=/path/to/jdk17 ./gradlew assembleRelease testDebugUnitTest   # APK: app/build/outputs/apk/release/app-release.apk
```

Test on release builds: debug Compose is several times slower on a TV. Unit tests run as
`testDebugUnitTest`: the screen tests need the Compose test manifest, which only the debug variant
has; under `testReleaseUnitTest` they fail with "Unable to resolve activity". Releases are built by
`.github/workflows/release.yml` on a `v*` tag (it runs `testDebugUnitTest lintRelease assembleRelease`).

On kiln (`kiln.toml`): `android-tv-check` day to day, `android-tv` before a release (lint and the APK too),
`android-tv-install` to put a checked commit on the TV. The check compiles only what changed (`kiln/kept.gradle`: what is
built outlives the job; Kotlin is incremental only in its daemon) and runs every test, in up to four processes.
`kiln/times.gradle` prints the ten longest tasks and test classes of each job, `kiln/Quick.java` Kotlin's own times.

Needs a JDK 17 and an Android SDK with `platforms;android-34`, `build-tools;34.0.0` and
`platform-tools`; point `local.properties` (gitignored) at it with forward slashes
(`sdk.dir=C:/path/to/Sdk`). The Gradle wrapper is committed. Unit tests are plain JVM:
`app/src/test` has a MockWebServer stack wired like `AppContainer` (`TestStack.kt`) with hand-written
fixtures under `src/test/resources/fixtures/`. Add a fixture and a test whenever you add a route or
change a model.

Run on a phone over USB (`adb install -r ...`; sideloading ignores the leanback requirement) for
data, auth and playback checks, and on a real Android TV (`adb connect <ip>:5555`) for focus.
Kotlin gotcha: `/*` inside a KDoc opens a nested comment, so write `/api/auth/` not `/api/auth/*`.

## Brand

Logo, icons, banner and colours come from the shared kit in
[portalcast-webui/brand](https://github.com/dhrumilshukla258/portalcast-webui/tree/main/brand).
The product name is written "PortalCast"; never "PortalcastTV". The Android vectors in
`res/drawable/` (`ic_launcher_foreground`, `portalcast_logo`, `portalcast_symbol`) are translations
of that kit; update them when the kit changes.

## Where we differ (from the shared baseline)
- Kotlin/Gradle, not Rust: the baseline's cargo gate and kiln release profile do not apply. Gate =
  `assembleRelease testDebugUnitTest` (+ `lintRelease`); release builds are R8-minified and built by
  `.github/workflows/release.yml` on a `v*` tag (owner only).
- Installing a passed release build on the owner's TV needs no permission, but not while the app is
  playing (installing closes it). Never drive the TV with key presses: the owner tests there. Phone
  over USB for data checks only when asked.
