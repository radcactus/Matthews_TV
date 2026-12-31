# Matthews TV: project handoff

Everything needed to keep working on Matthews TV in a new project or session.
Last updated: December 30, 2026 (latest build `b7fd817`, December 6, 2026).

---

## 1. What it is

**Matthews TV** is a custom, native Android TV app that replaces the Stremio
app's browsing and recommendations, while using the owner's existing Stremio
account (addons, library, watch history) behind the scenes.

- **Runs on:** 2 Google TVs (priority) and 1 Amazon Fire TV. All three run
  the same APK.
- **Built with:** Kotlin, Jetpack Compose for TV (`androidx.tv:tv-material`),
  libVLC (VLC's engine, built in), Media3/ExoPlayer as a backup engine.
- **Repo:** https://github.com/radcactus/Matthews_TV (public, branch `main`).
- **Package name:** `app.marquee.tv`. The app started life as "Marquee", so
  code and some identifiers still use that name. The user-facing name is
  "Matthews TV".

## 2. Installing and updating on the TVs

Every push to `main` builds a signed APK on GitHub Actions (about 3 minutes)
and publishes it at a fixed address:

**github.com/radcactus/Matthews_TV/releases/latest/download/matthews-tv.apk**

On each TV, type that address into the **Downloader** app (AFTVnews). It
installs over the old version and keeps the login. Each build gets a higher
version number automatically (`GITHUB_RUN_NUMBER`).

First-time setup on a TV:
- **Google TV:** Settings → System → About → click "Android TV OS build" 7
  times. Then Settings → Apps → Security & restrictions → Unknown sources →
  allow Downloader.
- **Fire TV:** Settings → My Fire TV → Developer options → Install unknown
  apps → allow Downloader.

## 3. Build and signing (GitHub Actions)

- **Workflow:** `.github/workflows/build.yml` builds `assembleRelease` and
  publishes the APK to the "latest" release.
- **Signing:** a private keystore is stored only in the repo's **Actions
  secrets**: `SIGNING_KEY` (keystore, base64) and `SIGNING_PASSWORD`. Key
  alias: `matthewstv`.
  - Never commit a keystore or password to the repo (it's public).
  - The owner has a backup copy of both values (`SIGNING_KEY.txt` and
    `SIGNING_PASSWORD.txt`). If the key is lost, a new one works, but every TV
    must uninstall and reinstall once (losing local settings).
- **Release builds:** use R8 shrinking. Keep rules are in
  `app/proguard-rules.pro`: libVLC is kept whole, as is the app's own package.
  If a release build crashes at runtime in a way that looks like missing
  classes, R8 is the first suspect.
- **No Android SDK locally:** the cloud workspace used so far had no Android
  SDK, so changes were syntax-checked with a standalone `kotlinc` and
  compiled for real by GitHub Actions. Failed builds email the owner. Check
  with `gh run list` / `gh run view --log-failed`.
- **Commit identity used:** `radcactus <radcactus@users.noreply.github.com>`.

## 4. Code map

```
app/src/main/java/app/marquee/tv/
  MainActivity.kt        App start (image loader, caches, background refresh), deep links
  Playback.kt            PlayTarget (what's playing) and which player handles a stream
  VlcPlayerActivity.kt   Default player (libVLC): pause screen, scrub preview, subtitles, sound/EQ, autoplay
  PlayerActivity.kt      Backup player (ExoPlayer); the two hand off to each other on decode errors
  ExternalPlayers.kt     Optional VLC app / MX Player / Just Player (opt-in only)
  data/
    Repo.kt              Central state: account, addons, library, Home rows, progress, Stremio sync
    StremioApi.kt        Stremio account API (login, addons, library) + addon protocol (catalog/meta/stream/subtitles)
    Models.kt            Data models (addon manifest, metas, streams, library items, rows)
    Prefs.kt             All settings (SharedPreferences)
    Http.kt              Shared OkHttp client (50 MB HTTP cache), JSON helpers
    Recommender.kt       Picked for you, Because you watched, Top <genre> for you, More like this
    Blends.kt            ~33 Netflix-style themed rows; 8 picked per day
    Seasonal.kt          Holiday row by date (hand-picked films + TMDB tags + genre)
    Tmdb.kt              Optional TMDB lookups (recommendations, discover, keywords, runtimes)
    WatchStore.kt        Ratings, watched marks, Watch later (synced via CloudSync)
    CloudSync.kt         Syncs WatchStore between TVs through a hidden Stremio library entry
    StreamChecker.kt     Tests stream links before you pick (working / broken / uncached)
    StreamQuality.kt     Parses resolution/codec/source/HDR from stream names; TV decoder check
    StreamRank.kt        The single "best stream" ordering (list + autoplay)
    WatchNext.kt         Puts in-progress titles on the Google TV home screen row
    RefreshWorker.kt     Background refresh every 12h (WorkManager)
  ui/
    App.kt               Nav rail + screen switching; page layering; deep links
    HomeScreen.kt        Hero backdrop/info + rows
    BrowseScreen.kt      Type / catalog / genre filters, endless grid
    SearchScreen.kt      Search across addons, Clear button
    LibraryScreen.kt     Library with All / Movies / Series / Watch later / Watched
    DetailScreen.kt      Show/movie page: resume, seasons, episodes, rating, Watch later
    StreamsPanel.kt      Stream list with link checking and quality sorting
    SettingsScreen.kt    Account, TMDB key, player, autoplay, link checks, Home rows
    Components.kt, Theme.kt, PlayerIcons.kt, LoginScreen.kt
```

## 5. Features as built

### Home
- **Hero:** a backdrop plus title, year, runtime, IMDb rating and genres for
  the focused item. It also shows "You: Thumbs up/Meh/Thumbs down" and a
  "Watched" tag where they apply.
- **Row order** (the owner's rows first, then Stremio addon catalogs):
  1. Continue watching (with "Up next" for the next episode)
  2. Watch later
  3. Holiday row (changes by date)
  4. Picked for you
  5. Because you watched <title> (needs TMDB)
  6. Top <genre> <movies/series> for you
  7. Themed rows (8 per day)
  8. Watch again
  9. Your library
  10. Addon catalogs
- **Rows hold up to 50 titles.** Each title appears in only one row (except
  Continue watching, Watch later, Watch again and Library).
- **Instant start:** Home opens with the last session's rows, then swaps in
  fresh ones.
- **Staying current:** Home refreshes on a new day, after 3+ hours away,
  every 30 minutes while open, and every 12 hours in the background.

### Recommendations
- Based on watch history from all TVs (via the Stremio library) plus ratings.
  Recent titles weigh more.
- Thumbs up counts double toward taste, meh a little, and thumbs down pushes
  those genres down. Rated or fully watched titles are never recommended.
- "Because you watched" uses TMDB recommendations + similar titles, seeded by
  thumbs-up titles first, then recent history.
- **Themed rows** (Blends.kt): about 33 genre/era/mood mashups with fun names,
  such as "Mind-Bending Sci-Fi Thrillers", "Feel-Good Comedies from the '90s"
  and "Swords, Dragons & Sorcery".
  - Each day picks 6 that fit your taste plus 2 wildcards, and reshuffles the
    titles inside them.
  - With TMDB they use discover; without it they cross Cinemeta's genre
    lists. "Quick Thrills Under 90 Minutes", "Hidden Gems" and "Subtitled &
    Worth It" need TMDB.
- **Holiday row** (Seasonal.kt): Halloween (October), Thanksgiving (until US
  Thanksgiving), Christmas (until Dec 26), New Year's, Valentine's,
  St. Patrick's, Fourth of July, Summer.
  - Each uses a hand-picked list of films actually about the holiday, matched
    in Cinemeta by title and year and cached.
  - TMDB holiday keywords (if a key is set) and a genre fill (horror for
    Halloween, romance for Valentine's) top it up.
  - It does **not** rely on title search (the owner complained that
    Thanksgiving results all had "Thanksgiving" in the title).

### Show / movie page
- **Buttons:** Play/Resume, Already watched/Your rating, Watch later, Open in
  Stremio.
- **Already watched:** opens a rating screen (Thumbs up / Meh / Thumbs down,
  or Mark as not watched). Rating marks the title watched; for a series, the
  whole series.
- **Episodes:** season tabs and an episode list with progress, runtime and
  "Watched" tags. Long-press an episode to toggle watched.
- **Runtimes:** per episode from TMDB, otherwise the show's typical length.
- **More like this:** up to 50 titles.
- **Watched rules:** a movie counts as watched when finished (92%+), rated,
  marked, or watched per Stremio. A series counts only when every released
  episode is watched, or the whole series is rated or marked.

### Streams panel
- Lists streams from all addons as they arrive.
- **Link checker:** each link gets a small ranged request to catch dead
  hosts, expired links, error pages and debrid "downloading/failed"
  placeholder clips.
  - Torrent links are judged by their seeder count.
  - Uncached debrid links are shown in orange and not tested by default
    (testing starts a download on the debrid service).
  - Broken links are hidden behind "Show N broken links". Links that fail in
    the player are remembered as broken.
- **Sort order** (StreamRank.qualityKey):
  1. Codecs the TV can decode
  2. Not a camera recording
  3. Resolution: 2160p > 1080p > 720p
  4. Codec: AV1 > HEVC > VP9 > H.264 > old
  5. Source: Remux > BluRay > WEB-DL > WEBRip > HDTV
  6. Verified links first
  7. Addon order

  Links still being checked rank with the working ones, so quality, not check
  timing, decides the order.
- **Quality limit** (Settings → Playback, separate on each TV; off by
  default): with 1080p or 720p chosen, links above it move below the ones
  within it, and Remuxes go last within their resolution. Nothing is hidden.
  Autoplay follows it too, even over staying in the same release group.
- Each row shows a quality line, such as "2160p · HEVC · DV · WEB-DL".
- **Long-press a stream:** choose a player for that one stream.

### Player (VLC engine built in; the default)
- **Pause screen, laid out like Netflix's:**
  - **Top left:** thin outline icons for Back, Start over, Back 10, Forward
    10 and Next episode. The focused icon grows and shows its label.
  - **Top right:** show name and `S2: E1 "Episode title"`.
  - **Bottom:** play-state circle, elapsed time, progress bar and time left,
    then one **Audio & Subtitles** button.
  - The picture dims while paused.
- **Remote:** the progress bar is focused by default.
  - **Left/right:** skip 10s.
  - **Hold left/right:** starts a scrub preview at 2x, 4x, 8x, 16x, 32x and
    64x (true multiples of real time), with a thumbnail from a second, silent
    VLC player. **OK jumps** there, **Back cancels**.
  - **Up:** top icons. **Down:** Audio & Subtitles. **OK:** pause or play.
- **Audio & Subtitles menu** (tabs):
  - **Audio:** tracks. English is the default.
  - **Subtitles:** Stremio-style, grouped by language. Tracks come from the
    file plus subtitle addons (OpenSubtitles v3 as a fallback). The last
    language is remembered.
  - **Subtitle style:** delay, size, white/yellow, background.
  - **Sound:**
    - "Original audio" (no EQ, no leveling) in one press.
    - Presets: Balanced (the default), Clear dialogue, Night, More bass.
    - Manual Bass, Voices and Treble.
    - Volume leveling (a compressor; needs a player restart).
- **Autoplay next episode:** when the credits start (detected from chapter
  markers, otherwise the last 3%, between 30 and 90s), an "Up next" card
  counts down 15s. It picks the best working link, same release group first.
  A setting turns it off.
- **Reliability fixes:**
  - The picture is re-fitted to the screen whenever VLC's video output
    changes. This fixed the picture shrinking into the lower-left corner with
    pause/seek/HDR/DTS.
  - Skipping resumes playback.
  - Resuming after a pause of more than 15s reconnects at the same spot. This
    fixed a freeze about a minute after a pause.
  - A watchdog reconnects, then rebuilds the player, if the picture stops for
    10s. It waits while the buffer is still filling, so a slow connection
    doesn't lose what it has loaded.
  - VLC buffers 5s of video and downloads up to 64 MB ahead (32 MB on TVs
    with little memory).
- **Backup engine:** if VLC can't start a file, ExoPlayer tries, and vice
  versa. External apps (VLC app, MX, Just Player) are opt-in only; the owner
  wants everything inside the app.

### Syncing between the three TVs
- **Progress:** written to the Stremio account for every title on pause,
  every minute, and on stop. Titles not in the library get hidden "temp"
  library entries, the way Stremio's own apps do. A finished episode saves
  the next one as "up next".
- **Pulling:** TVs re-read the library when the app wakes and when opening a
  title, so you can stop on one TV and resume on another.
- **Ratings, watched marks and Watch later:** synced through one hidden
  library entry, `_id: "matthewstv:sync"` (type "other", removed). Its name
  field holds gzip+base64 JSON. Changes are merged item by item
  (three-way, against the copy the TV last saw), so TVs don't overwrite each
  other; for the same title, the later upload wins.

### Other
- **Search:** Clear button. Results are kept when you come back from a title.
- **Library filters:** All, Movies, Series, Watch later, Watched.
- **Google TV home screen:** in-progress titles go to the "Watch Next" list,
  and a deep link `matthewstv://detail/{type}/{id}` opens the title.
  Unconfirmed whether Google TV shows entries for a sideloaded app. Fire TV
  doesn't support it.
- **Caching:**
  - HTTP cache for catalogs and metadata (never streams).
  - 300 MB image cache.
  - Persistent TMDB↔IMDb id cache and holiday-title cache.
- **Settings:** Stremio sign-in/out, TMDB key (optional, strongly
  recommended), streaming server URL (for torrent streams), player choice,
  autoplay, link checking, uncached-link testing, quality limit, Home rows on/off.

## 6. The owner's preferences (keep these)

- **Native and fast on the TVs:** no web wrapper. Google TV is the priority.
- **Everything plays inside the app:** VLC engine built in. Never default to
  launching another app.
- **Streams sorted by quality,** then by codec efficiency within each
  quality.
- **Pause screen:** keep the Netflix layout with these exact buttons. Use
  thin outline icons in a tight group top left, the title top right, and one
  "Audio & Subtitles" button (not Netflix-style language chips).
- **Defaults:** English audio. Sound defaults to "Balanced" (the owner found
  lows too strong and highs too sharp), with an easy "Original audio" button.
- **Skipping:** a tap skips 10s. Hold to scrub with a thumbnail, then press
  OK to jump.
- **Home:** the owner's rows on top, addon catalogs below. Fun Netflix-style
  names for themed rows. Holiday rows must contain films about the holiday.
- **Recommendation rows:** up to 50 titles. Titles shouldn't repeat across
  rows.
- **The three TVs share everything:** progress, history, ratings, Watch
  later.
- **How the owner tests:** reports bugs from the TV, often with photos.
  Explain changes in plain language, without jargon.

## 7. Known limitations and things to verify on the TVs

- **Cross-TV sync is new:** progress, ratings and Watch later syncing was
  added December 6 and needs real testing across all three TVs.
  - The first sync after the item-by-item merge was added combines all TVs'
    ratings and Watch later lists. A title removed on one TV just before that
    may come back once. Update every TV: older builds still overwrite.
  - Progress from before that update didn't carry over.
- **Freeze-after-pause fix and watchdog:** need confirmation on real streams.
- **Picture-size fix:** HDR and DTS should be confirmed on the TVs.
- **Scrub thumbnails:** use a second VLC player. They can be slow on 4K
  HEVC, and a TV with only one hardware decoder may struggle.
- **Credits detection** is a heuristic unless the file has chapter markers.
- **Watch Next on Google TV** is unconfirmed for sideloaded apps.
- **TMDB key:** without one, Because-you-watched rows, some themed rows and
  per-episode runtimes are missing. The key is entered per TV (Settings →
  Recommendations); typing it is easiest with the phone keyboard via the
  Google TV / Fire TV remote app.
- **Torrent streams:** play inside the app only if a Stremio streaming
  server URL is set. Otherwise they open in the Stremio app.

## 8. How to keep working on it

1. Clone the repo (or attach `radcactus/Matthews_TV` with push access).
2. Make changes in `app/src/main/java/app/marquee/tv/…`.
3. Optionally syntax-check with a standalone `kotlinc` (Android classes won't
   resolve; only look for syntax errors).
4. Commit and push to `main`, then watch the run with `gh run watch`. Read
   errors with `gh run view <id> --log-failed`.
5. Confirm the release says "Built from <commit>". The owner then reinstalls
   from the Downloader address.

Add `[skip ci]` to a commit message for doc-only changes that shouldn't
trigger a build.

## 9. Ideas not done yet

- Picking the right Stremio streaming server automatically for torrent
  streams.
- A "Next episode" link choice remembered per show (beyond release-group
  matching).
- More holiday lists (Easter, Hanukkah, Mother's/Father's Day) and more
  themed rows.
