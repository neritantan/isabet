# Two Android apps from one project

The Android app is built as two apps that install side by side. They are two
product flavors of `mobile/app` (dimension `ui`), not copies of the code.

| Flavor | Name on the phone | applicationId | Screen |
|---|---|---|---|
| `classic` | İsabet Test | `org.isabet.app` | The technical screen: boxes, eye lines, numbers. This is the debug app. |
| `modern` | İsabet | `org.isabet.app.modern` | The new screen ([docs/android-ui.md](../android-ui.md)). |

Both apps share everything except the screen: `src/main` (camera, MediaPipe, tip
models, session, sounds, cloud client, `GuidanceActivity`) and `:core`. Each
flavor only adds its `MainActivity` and its resources:

- `src/classic/`
- `src/modern/`: also the fonts and the language files
- `src/modernDebug/`: the screen gallery, also used by the `device` build

## Builds

| What | Command (in `mobile/`) | APK |
|---|---|---|
| classic, phone tests | `./gradlew :app:assembleClassicDevice` | `app/build/outputs/apk/classic/device/app-classic-device.apk` |
| modern, phone tests | `./gradlew :app:assembleModernDevice` | `app/build/outputs/apk/modern/device/app-modern-device.apk` |
| classic debug | `./gradlew :app:assembleClassicDebug` | `app/build/outputs/apk/classic/debug/app-classic-debug.apk` |
| modern debug | `./gradlew :app:assembleModernDebug` | `app/build/outputs/apk/modern/debug/app-modern-debug.apk` |

`:app:assembleDebug` builds both debug APKs, so CI and `make android` build both
flavors without a change. `make install-phone FLAVOR=modern` installs the modern
debug APK. The default is `FLAVOR=classic`.

## On the phone

- Only one app can use the camera at a time. Close one, with
  `adb shell am force-stop <id>`, before you start the other.
- Each app keeps its own data, so it also keeps its own cloud key. The modern app
  needs its own `cloud.json` at `/sdcard/Android/data/org.isabet.app.modern/files/cloud.json`.
  The steps are the same as in [android-cloud-client.md](android-cloud-client.md)
  with `org.isabet.app.modern` in place of `org.isabet.app`. Without a key the
  app works normally and the result screen shows no cloud line.
- The modern app opens on `HomeActivity` (Today). `adb shell am start -n org.isabet.app.modern/org.isabet.app.MainActivity`
  still opens the session screen by itself, for the launch extras below; it then waits for Start.
  The class keeps the package name `org.isabet.app`; only the app id differs.
  The launch extras (`--es delegate`, `--es sise`, `--ef mp_hz`, ...) work the
  same in both apps, because they are read in `GuidanceActivity`.
- The gallery shows every modern screen with fake data and no camera. It is in
  the debug and device builds only:
  `adb shell am start -n org.isabet.app.modern/org.isabet.app.GalleryActivity --es screen F07`.

## Notes for Sadık (files I did not edit)

- `docs/notes/android-cloud-client.md` uses `org.isabet.app` in its steps. That
  is still right for "İsabet Test". For "İsabet" the id is `org.isabet.app.modern`.
- `Makefile`: `install-phone` got a `FLAVOR` variable (default `classic`) because the
  old APK path no longer exists. Please check it.
