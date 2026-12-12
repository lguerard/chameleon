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
- Trigger modes (`Prefs.triggerMode`):
  - `TRIGGER_HOME_AUTO` (default): never right at unlock. Once unlocked, the
    home screen is polled every 500 ms; the flow runs only after it has been in
    front without a break, and with no launcher tap/scroll/window change, for 3 s
    (`TYPE_WINDOW_CONTENT_CHANGED` ignored). Leaving it restarts the count.
  - `TRIGGER_UNLOCK_ONLY`: only at unlock onto the home screen.
  - `TRIGGER_NOTIFICATION`: posts a silent low-importance notification
    (`PaletteService.NOTIF_ID`) launching `ApplyPaletteActivity`.
  Auto-triggers also pause during power-save mode and active/ringing calls.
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
- Options and UI in `MainActivity`: Setup checklist (photo access,
  accessibility service, `WRITE_SECURE_SETTINGS`, unrestricted battery,
  notifications when needed); Behaviour pickers/switches (auto on/off, trigger
  mode, photo source, portrait-only, suggested palette 1–4, lock screen too,
  icons too, hide flash, debounced interval >= 1 min); Current card (rounded
  preview, round progress `shown of total`, pending status, Previous / Exclude
  photo / Restore excluded); Actions (`Change wallpaper now`, `Only re-apply
  the palette`, `Copy debug log` with full state header).

## Build

No local Android SDK assumed. GitHub Actions (`.github/workflows/build.yml`)
builds the minified release APK, only on `v*` tag pushes, with Gradle 8.11.1 / AGP 8.7.3, signed (release too) with the committed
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
a GitHub release whose notes come from `git cliff --latest`.
