# Architecture

How the Android TV app is built. Server calls are in `docs/api-contract.md`; the look is in the
[design system](https://github.com/dhrumilshukla258/portalcast-webui/blob/main/docs/design-system.md).
Not in the app: admin dashboard, content manager, casting, Google sign-in, downloads, local subtitle files.

## Decisions

| Decision | Why |
|---|---|
| Talk to `/api/v2/*` only, signed in through the server's user system. | Discover, overrides, TMDB art, Continue Watching and no account password in stream URLs. |
| Device-code pairing is the main login; email/password is a second screen. | Built for TVs. Password login stays for phones and testing. |
| One Gradle module, package per layer, manual DI in `AppContainer`. No Hilt. | Small enough that Hilt adds build time for no gain. |
| Compose for TV (`androidx.tv:tv-material`) with `navigation-compose`. | A real back stack: pairing, home, detail, player. |
| kotlinx.serialization with lenient settings and `LenientStr`/`LenientInt`. | Server answers drift and mix string and number ids. |
| Media3 ExoPlayer (HLS, OkHttp data source, FFmpeg audio decoder), our User-Agent, a load-error policy that backs off on 429 and re-resolves on 401/403. | The contract's rate-limit and token rules live in one place. |
| Coil for images; the `/api/images` prefix rule lives in `util/ImageUrl`. | One rule, one place. |
| DataStore for the session and device prefs; no encryption layer. | A TV is a single-user device; an encryption layer risks lockouts. |
| Progress and preferences mirror the web app's shapes exactly. | Continue Watching and recommendations are shared across devices. |
| Answers are kept on disk (`data/repo/DiskCache`, an OkHttp cache) and a Home snapshot is kept per user. | Screens open at once on a cold start. |

## Package layout (`com.portalcast.tv`)

See the Structure section of `CLAUDE.md`; it is the one list of packages and files.

## Screens and navigation

Routes (`ui/nav/Routes.kt`): `splash`, `server`, `pair`, `login`, `home/{tab}`,
`movie/{id}?category=`, `series/{id}?category=`, `person/{id}`, `player`, `settings`.
`AppNavHost` is session-gated: no session goes to `server`/`pair`, a session goes to Home.
The player reads its input from `PlaybackHolder`, not from route args.

Home (`ui/home/HomeScreen.kt`) has text tabs along the top: Home (Discover), Live TV, Sports,
Search, My List, and a Settings entry. Under the tabs a chips row holds Movies, Series and Cast.
These three are sections of Home (`HomeTab.MOVIES`, `SERIES`, `PEOPLE`). Up from the content reaches
the chips and then the tabs; resting on a tab for 350 ms shows its screen, Center at once. The last
tab is remembered (`LocalPrefs.lastTab`). Back goes to the tabs, then to Home, then out of the app.
Closing Settings, Filters or a page opened from Filters puts focus back on the button that opened it.

| Screen | What it shows |
|---|---|
| Home | Hero, Continue Watching, the server's personal rows (`/api/v2/home`), What's new, genre rows loaded lazily, filters in a side panel, variant picker, open-item resolve |
| Live TV | Groups (Recent, Favourites, All, server groups), channel list with now/next from the guide (refreshed every 30 min), a details pane; favourites sync through preferences |
| Movies / Series | Category list, search, sort, poster grid paged 14 at a time; detail pages (Play / Resume, seasons and episodes with progress, Cast) |
| Sports | The next 30 days of the viewer's leagues, with the channel the guide shows each match on |
| Search | One result per title (versions in a picker), channels and cast |
| My List | My List, Watched, Not interested |
| Cast / Person | People as posters by role; a person's page lists their titles |
| Player | Controls row (play/pause, back/forward 10 s, next episode, subtitles, audio), live channel up/down, resolution and frame rate, subtitles (online and embedded), open in another player |
| Settings | Server, signed-in user, theme, direct live streams, external player, subtitle accounts, sign out |

### 10-foot rules every screen follows
- Everything focusable is a `tv-material` `Card`/`Surface` with a visible focus scale and border. No hover; touch still works for phone testing.
- Rows and grids use `FocusMemory` and `GridFocus`; keys are item ids.
- Hold Center on a card opens the title menu (My List, Mark as watched, Not interested, Remove from Continue Watching).
- Text entry uses `TvTextField`.

## Playback and state rules

- Live: play `channel.cmd` as HLS. 401/403: refetch channels and retry once. Never save progress.
- VOD and episodes: resolve the file id, call movie-link with `title` and `category`, play `origin + cmd`; `m3u8=1` decides HLS or progressive. A 401 mid-play re-resolves and seeks back.
- Progress rules (30 s saves, 90 % completion, two rows per episode, resume above 2 s) are in contract section 6.2 and `DefaultProgressReporter`.
- Favourites, recent channels and the last selected group/channel sync through `PUT /api/user/preferences` with whole maps.
- A 403 on the four list routes means a cold server cache: show the "library not synced" panel.

## Memory and idle

- The stream loaded ahead takes at most two fifths of the app's heap (`PlayerFactory.bufferBytes`), 77 MB on a TV that gives an app 192 MB: 50 s up to 12 Mbit/s, about 25 s at 25 Mbit/s (4K), 16 s at 40 and 10 s at 60.
- Off screen: live TV stops at once; a film or episode pauses and after 30 s the player lets go of its decoder, connection and buffer. The player's one-second tick, Live TV's clock and the guide refresh run only on screen.
- One guide load at a time, shared by all who ask (`DefaultLiveRepository.epg`).
- Values that change every frame are read while drawing (`graphicsLayer { }`), not in composition.
- `app/src/main/baseline-prof.txt` lists the app's own code. Rules for OkHttp, serialization, Coil and Media3 would add about 775 KB of dex; not taken without a measured gain on a TV.

## Tests

Unit tests are plain JVM with MockWebServer and fixtures (see `CLAUDE.md`). Manual checks:
`docs/test-checklist.md`.
