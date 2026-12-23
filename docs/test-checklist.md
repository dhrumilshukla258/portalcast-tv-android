# Manual test checklist

Run before a release, on a phone over USB (`adb install -r app/build/outputs/apk/release/app-release.apk`)
and, for focus behaviour, on the Android TV (`adb connect <tv-ip>:5555`).
Automated checks first: `./gradlew assembleRelease testDebugUnitTest`.

On an emulator, drive it with `adb shell input dpad keyevent DPAD_CENTER` etc.: plain
`input keyevent` is a hardware-keyboard event and behaves differently in text fields. For quick
text entry, `input tap` the field then `input text`.

## Start
- [ ] App launches to the Server URL screen with no session stored.
- [ ] `adb logcat | grep -i portalcast` shows no crash on start.

## Auth, data, playback
- [ ] Server URL: `192.168.x.x:3000` (no scheme) is accepted; unreachable host shows a clear error, not a crash.
- [ ] Pairing: QR + code shown; approving from the phone (`/#/verify?code=`) lands on Home within ~4 s.
- [ ] Pairing: letting the code expire (5 min) shows "Generate new code"; new code works.
- [ ] Password login with `clientType:"tv"`; wrong password shows the server's message; 6th attempt in 5 min shows the rate-limit message.
- [ ] Kill and relaunch: still signed in (session restored), profile refetched.
- [ ] Simulate token expiry (edit `exp` is not possible; instead change the server's JWT secret and restart it): app returns to pairing, not a crash loop.
- [ ] Player: a live channel plays; a progressive movie plays and seeks; an HLS movie plays.
- [ ] Player: restart the server mid-stream → playback recovers by re-resolving (watch logcat for a single re-resolve, no tight loop).
- [ ] Player: stop the server while a channel plays → "Trying again…", after about a minute a message with "Try again" focused; start the server, press it → it plays.
- [ ] Player: restart the server, then pick channels in Live TV, Search and Sports → each plays; the list is asked for once.
- [ ] Progress: watch a movie > 30 s, back out, Continue Watching on the **webui** shows it at the right position.

## Browse
- [ ] Live: groups list, channel grid, now/next from EPG, favourite toggle syncs to the webui.
- [ ] Movies: category rail, paging past 14 items, search, sort toggle (Latest, A–Z), detail page, Play and Resume.
- [ ] Series: seasons tabs, episode list with progress bars, Play, next-episode prompt near the end.
- [ ] Discover: Continue Watching, Because You Watched, What's New, genre rows load lazily; filters; variant picker.
- [ ] Cold server cache (fresh profile as a non-admin): "library not synced" panel, no crash.
- [ ] Back navigation: player → where you came from; home → exit prompt/exit.

## Discover, Search, Series, Player
- [ ] Discover: selectors open under themselves; Channel / Platform only with Series selected; badges on cards.
- [ ] Search: one result per title (versions → picker); Live TV results play.
- [ ] Series: opens on the episode being watched ("Continue watching" row focused); dates out of episode names.
- [ ] Continue Watching: hold Center → popup with Cancel focused; releasing the key does not remove.
- [ ] Movies grid: hold Down, focus stays in its column.
- [ ] Player: Up/Down brings up the control row (play/pause, ±10 s, next episode, CC, audio) with focus on play/pause; CC and audio open a popup above the row; Back/Up returns to the video; the row hides after 6 s idle while playing; resolution/fps in the overlay.
- [ ] Cast & crew: movie page row / series "Cast & crew" button → person page → a title opens (version picker when needed).
- [ ] Frames: `adb shell dumpsys gfxinfo com.portalcast.tv reset`, browse Discover 20 s, check janky % and p99.

## TV-only (focus)
- [ ] Every tile reachable with d-pad only; focus visibly highlighted; no focus traps in rows.
- [ ] Focus is restored to the tile you left when returning from detail/player.
- [ ] Settings closed (also after another theme): the gear has focus. Filters, IPTV categories and My library closed: the Filters button.
- [ ] Long content rows scroll the focused item into view.
