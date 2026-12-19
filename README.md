# Chameleon 🦎

Rotates your Samsung Gallery **favourites** as the home screen wallpaper and makes
One UI's colour palette follow each new image.

One UI does not recompute the palette when another app changes the wallpaper.
This app works around it: after setting the wallpaper it opens **Wallpaper and
style → Colour palette**, picks the first palette suggested for the new image and
taps **Apply**, using an accessibility service. Buttons are matched by resource
ID, so it works whatever the phone's language.

## Install

1. Push this repo to GitHub. The *Build APK* workflow runs only when a `v*` tag is pushed.
2. Cut a release by pushing a tag (`git tag v1.0.1 && git push origin v1.0.1`):
   the workflow publishes a GitHub release with `chameleon-v1.0.1.apk` attached
   (also available as the `chameleon-apk` artifact of the run).
3. Install it: `adb install -r chameleon-<version>.apk` (or copy it to the phone and open it).

## Set up

1. Open **Chameleon** and tap *Allow photo access* — choose **Allow all**,
   otherwise photos in other folders (WhatsApp etc.) are invisible.
2. Tap *Turn on the accessibility service* and enable **Chameleon**.
   One UI may first ask you to allow restricted settings for sideloaded apps:
   Settings → Apps → Chameleon → ⋮ → *Allow restricted settings*.
3. Samsung only lets apps holding `WRITE_SECURE_SETTINGS` open Wallpaper and
   style. Grant it once from a computer (it survives updates and reboots):
   `adb shell pm grant fr.guerard.palettewall android.permission.WRITE_SECURE_SETTINGS`
4. Tap *Allow unrestricted battery* so Samsung's background limits don't stop
   the scheduled screen-off rotation or accessibility service.
5. Switch off any other wallpaper changer, and make sure the current wallpaper is
   a normal image, not a live wallpaper.
6. Tap *Change wallpaper now* to test the whole flow.

After that the picture rotates silently by itself while the screen is off (at
most once per interval, default 120 min, triggered when the screen turns off or
via a scheduled background alarm during long sleep, paused in power-saving
mode). By default, Chameleon never hijacks your screen: it shows a discreet
non-blocking *Match colours* pill on the home screen alongside a silent
notification (with thumbnail, *Skip* button, and swipe-to-dismiss) so the
One UI colour palette updates only when you tap. You can also switch to *Silent
notification & tile only* or an optional *Automatic when home is idle (5 s)*
mode. When applying colours, the screen stays covered behind a frozen
screenshot (or the new wallpaper if capture fails) that fades out at the end.

You can also add the **Chameleon** Quick Settings tile to apply pending colours
or rotate to a new wallpaper in one tap, pick a specific Gallery album instead of
favourites, filter to portrait photos only, choose suggested palette 1–4, go
back to the previous wallpaper, or exclude photos locally without editing your
Gallery. Photos are shuffled with no repeats within each round.

### Immich favourites

Chameleon can also rotate photos from your **Immich** favourites (alone or
combined with Gallery favourites) and mark your existing local Gallery
favourites as favourites on Immich in one tap (matched by SHA-1 checksum).
Create an API key in **Immich → Account Settings → API Keys** with
`asset.read` and `asset.view` (plus `asset.update` if you use *Sync local
favourites → Immich*), then configure the server URL and key under
**Behaviour → Immich server**.

## Debugging

```bash
adb logcat -s Chameleon
```

Or tap *Copy debug log* in the app (includes a state summary and recent log
lines; failed runs also dump the active `dressroom` view IDs). If the palette
screen layout changes after a One UI update, check the logged IDs or dump the
screen with `adb shell uiautomator dump` and update `PaletteService.kt`.

## License

[MIT](LICENSE)
