# Chameleon — project context

Android app (repo `palette-wallpaper`, package `fr.guerard.palettewall`, kept
for upgrade compatibility) for Laurent's Galaxy S23 Ultra on One UI 9 /
Android 17. It rotates his Samsung Gallery **favourites** as the wallpaper and
makes One UI's colour palette follow each picture.

## Why it works the way it does (all verified on the phone)

- Samsung Gallery favourites are exposed through the standard MediaStore flag
  `is_favorite = 1`, readable with `READ_MEDIA_IMAGES` ("Allow all").
- One UI does **not** recompute the palette when another app sets the
  wallpaper (WallpaperManager), nor for live wallpapers (it uses a thumbnail).
- Samsung's "set as wallpaper" screen refuses adb calls
  ("restricted adb call") and, called from an app, still doesn't refresh the
  palette. Dead end.
- What works is driving **Wallpaper and style → Palette de couleurs** with an
  accessibility service, in this exact order: switch palette **off → Appliquer
  → on**, set "Applic. palette aux icônes appli.", pick **Couleur 1** on the
  "Couleurs fond écran" tab → **Appliquer**. Anything shorter leaves the system
  UI on the old colours.
- That screen is `com.samsung.android.app.dressroom/.presentation.settings.WallpaperSettingActivity`.
  dressroom has no launcher entry, and the activity requires
  `WRITE_SECURE_SETTINGS`, granted once with
  `adb shell pm grant fr.guerard.palettewall android.permission.WRITE_SECURE_SETTINGS`.
- Nodes are matched by resource ID (`color_icon`, `color_theme_switch_bar`,
  `switch_toggle`, `switch_app_icon`, `color_list_tab_layout`,
  `color_palette_container`, `bottom_button`), from uiautomator dumps, so the
  flow doesn't depend on the UI language (French).

## Current behaviour

- Screen off (once per interval, default 120 min, triggered both on
  `ACTION_SCREEN_OFF` and via `AlarmManager.setAndAllowWhileIdle` during long
  sleep; paused in power-save mode): acquire `PARTIAL_WAKE_LOCK` before spawning
  the worker thread, set the next candidate photo (`IS_FAVORITE = 1` or chosen
  `BUCKET_DISPLAY_NAME` album, optional portrait-only filter with fallback,
  local exclusion list, 20-item history, shuffled no-repeat queue, centre-cropped
  and scaled to full physical screen size), wait up to 5 s for
  `WallpaperManager.OnColorsChangedListener` (`WallpaperColors`), pre-decode a
  <=1080 px preview bitmap for the overlay, and mark the palette as pending.
- Trigger modes (`Prefs.triggerMode`, migrated to `TRIGGER_HOME_PILL` in prefs v2):
  - `TRIGGER_HOME_PILL` (default): never hijacks the screen. Shows a discreet
    non-blocking floating *Match colours* pill (`TYPE_ACCESSIBILITY_OVERLAY`,
    `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL`) on the unlocked home desktop
    (600 ms delay, then re-checks the desktop every 400 ms for up to 5 s, logging
    `Pill waiting: <reason>`; auto-hides after 6 s, dismissed on tap outside / scroll /
    app switch / `✕`, and hidden before `takeScreenshot`) alongside a silent
    low-importance notification (`PaletteService.NOTIF_ID`) with wallpaper
    thumbnail, *Skip* action, and swipe-to-dismiss
    (`WallpaperAlarmReceiver.ACTION_DISMISS_PENDING` clears `palettePending`
    and hides the pill).
  - `TRIGGER_NOTIFICATION`: silent notification and Quick Settings tile only.
  - `TRIGGER_HOME_AUTO`: optional automatic update after 5 s completely
    untouched on a verified home desktop (`isHomeDesktopReady()` rejects IME,
    split-screen, multi-window/PiP, large/active system panels, editable focus,
    and launcher drawers/recents/folders/search). Scrolling or tapping cancels
    for the rest of the unlock session; no 500 ms unlock ambush.
  - Screen-off alarm scheduling continues even when `palettePending` is true so
    subsequent intervals keep rotating wallpaper during long idle periods.
  Auto-triggers and the home pill also pause during power-save mode and
  active/ringing calls.
- Quick Settings tile (`ChameleonTileService`): shows pending/next-change state
  and launches `ApplyPaletteActivity` (`ACTION_APPLY_PALETTE` if pending, else
  `ACTION_NEXT_WALLPAPER`).
- Linear 50 ms polling palette flow behind the accessibility overlay (One UI
  ignores outside writes to `theme_customization_overlay_packages` and
  `wallpapertheme_color`, tested 2026-11-02): self-learns an exported direct
  Dressroom palette activity when seen (with automatic fallback to
  `MAIN_ACTIVITY`); skips OFF Apply if the palette switch is already off;
  otherwise toggles OFF → Apply and waits for `onConfigurationChanged` (or
  settled `wallpapertheme_state = 0` + theme write); turns ON (with one
  automatic ON retry if ON fails after OFF already committed), cycles the icons
  toggle when enabled, picks suggested palette `Colour 1..4` with confirmed
  click, and waits for `onConfigurationChanged` / `wallpapertheme_state = 1`.
  The cover is a screenshot of the screen it starts from
  (`takeScreenshot`, `canTakeScreenshot`; the wallpaper preview if that fails),
  with no text, faded out at the end; Wallpaper and style opens with no
  animation and excluded from Recents; failures of automatic runs never toast.
  28 s timeout; tap overlay to cancel (counts as a retry, colours stay pending
  for the next unlock); max 2 auto-retries; dumps `dressroom` view
  IDs on failure/timeout; goes straight home from home-screen/tile launches (or
  backs out when run from Chameleon).
- Options and UI in `MainActivity`: Setup checklist (photo access, Immich
  connection when active, accessibility service, `WRITE_SECURE_SETTINGS`,
  unrestricted battery, notifications when needed); Behaviour pickers/switches
  (auto on/off, trigger mode, photo source, Immich server, 1-tap local → Immich
  favourite sync, portrait-only, suggested palette 1–4, lock screen too, icons
  too, hide flash, debounced interval >= 1 min); Current card (rounded preview,
  round progress `shown of total`, pending status, Previous / Exclude photo /
  Restore excluded); Actions (`Change wallpaper now`, `Only re-apply the
  palette`, `Copy debug log` with full state header, never logging URL/key).
- Immich favourites (`ImmichClient`): pure-SDK REST client (`HttpURLConnection`,
  `org.json`, SHA-1 via `MessageDigest` + Base64). Lists `isFavorite = true`
  images via `POST /api/search/metadata` (15-min JSON cache in
  `cacheDir/immich_favs.json`), fetches previews via
  `GET /api/assets/{id}/thumbnail?size=preview&edited=true` (original fallback,
  LRU 5-file cache in `cacheDir/immich_cache/`), and syncs local
  `IS_FAVORITE = 1` photos to Immich by SHA-1 checksum via
  `PUT /api/assets`, hashing `MediaStore.setRequireOriginal` streams (needs
  `ACCESS_MEDIA_LOCATION`, asked on first sync: otherwise Android blanks GPS
  EXIF and geotagged photos never match). Unified string keys (`<mediaStoreId>` or `immich:<uuid>`)
  keep existing numeric prefs backwards-compatible. Required API key scopes:
  `asset.read`, `asset.view`, and `asset.update` (for sync).

## Build

No local Android SDK assumed. GitHub Actions (`.github/workflows/build.yml`)
builds the minified release APK on `v*` tag pushes or a manual run with a version, with Gradle 8.11.1 / AGP 8.7.3, signed (release too) with the committed
`app/debug.keystore` so updates install over each other. Artifact:
`chameleon-apk`. Install with `adb install -r app-release.apk`.

## Debugging

`adb logcat -s Chameleon`. After a One UI update, re-dump the screens with
`adb shell uiautomator dump` and check the IDs in `PaletteService.kt`.

## Commits and releases

Commits must be conventional, because git-cliff (`cliff.toml`) builds the
release notes from them: `<type>(<scope>): <icon> <short description>`, first
line under 78 characters. Types that appear in the notes: `feat`, `fix`, `perf`,
`refactor`, `docs`, `ci`, `build`; `chore`, `style`, `test`, `wip` are skipped.
Release: `git tag vX.Y.Z && git push origin vX.Y.Z` builds the APK and publishes
a GitHub release whose notes come from `git cliff --latest`. Without pushing a
tag (cloud sessions can't): run the "Build APK" workflow by hand (Actions tab,
or `workflow_dispatch` with input `version` = `X.Y.Z`) on `main`; it creates the
`vX.Y.Z` tag itself, then builds and publishes the same way.
