# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

`ti` is a single-module Android app (Kotlin, no Compose, UI built in code) for a daily selfie: front camera with a face-alignment guide, overlays of the previous shot, a date watermark, and an eye-aligned timelapse video. User-facing strings are Russian.

## Commands

```bash
./gradlew assembleDebug                      # debug APK (debuggable: enables the adb hooks below)
./gradlew assembleRelease                    # release APK, signed with the local debug key (personal sideload, not Play)
adb install -r app/build/outputs/apk/release/app-release.apk
./gradlew lint                               # AGP lint
./gradlew testDebugUnitTest                  # JVM tests: video timeline (TimelineTest), reminder dates (ReminderTest)
./gradlew testDebugUnitTest --tests 'app.ti.TimelineTest.easeIsSlowerAtTheEdges'
```

Toolchain: AGP 9.5 with built-in Kotlin (no `org.jetbrains.kotlin.android` plugin), Gradle 9.9 wrapper, compileSdk/targetSdk 36, minSdk 30, Java 17.

Debug-build-only hooks (`MainActivity.handleDebugIntent`). Force-stop first, otherwise Android brings the existing task forward and drops the extras:

```bash
adb shell am force-stop app.ti
adb shell am start -n app.ti/.MainActivity --ez renderVideo true   # save the timelapse without touching the UI
#   optional style, not remembered (VideoStyle.encode): --es style 3,FLOW,EVEN,EVEN,SPLIT,DATE,FULL
adb shell am start -n app.ti/.MainActivity --ez calibrate true     # ML Kit landmarks/contours of the reference + every photo
adb logcat -d -s ti:I ti-cal:I
```

Behind the lock screen the app runs on the slow cores, so timings from such runs are several times too long.

`/storage/emulated/0/ti/` on the owner's phone is their only archive. To test deletion or a year of photos, build a throwaway copy of the project with another `applicationId` and another folder name in `Storage.kt`.

Permissions for testing without the UI: `adb shell pm grant app.ti android.permission.CAMERA` and `adb shell appops set --uid app.ti MANAGE_EXTERNAL_STORAGE allow`.

## Architecture

**One coordinate frame.** Everything is expressed in normalized coordinates of a 3:4 portrait frame that is **mirrored like the selfie preview**. `MainActivity.AspectFrame` forces the preview box to 3:4. CameraX Preview, ImageCapture and ImageAnalysis all use 4:3 and share a `ViewPort`. Captured photos are rotated and then mirrored (`toUprightMirrored`) before saving. As a result, the saved photo, the ghost overlay, the guide and the preview line up pixel for pixel. Keep this invariant when touching camera or saving code.

**`FaceTemplate` is the single source of truth for the target face.** Three consumers read it:
- `GuideOverlayView` draws the guide. The oval is a hand-made egg shape (the user rejected the ML Kit contour oval). The eye, nose and lip contours and the ear anchors are ML Kit measurements.
- `MainActivity.onFaces` runs the live check through `FaceTemplate.evaluate`: eye scale and position, roll, yaw, pitch, with hint strings.
- `FaceAlign.matrix` (`Reel.kt`) aligns every timelapse frame by mapping the detected eyes onto `EYE_L`/`EYE_R` with a similarity transform, plus a 5% `ZOOM`. Where the frame still sticks out of the photo, `FaceAlign.draw` continues the photo mirrored.

The template values came from running the `calibrate` hook on the reference photo. If you change the reference, re-measure and paste the new values.

**Mirroring and sign conventions.** ImageAnalysis frames are *not* mirrored. `onFaces` flips x (`1 - x/w`) and passes `-headEulerAngleY` as yaw. Pitch is unaffected. `YAW_REF`/`PITCH_REF` were measured on mirrored images. In mirrored coordinates, negative yaw means the nose points to the screen's left.

**Capture flow** is the `Shot` state machine in `MainActivity`: LIVE → CAPTURING → FROZEN → SAVING → LIVE. `save()` (✓) is the only writer. ✕ and back (via `onBackPressedDispatcher`, since `onBackPressed` isn't called under predictive back) cancel only from FROZEN. Both buttons are locked during SAVING: previously, pressing ✕ mid-write looked like a cancel, but the photo was saved anyway. `shotId` drops stale async capture results. Every transition is logged under tag `ti`.

**`GalleryActivity`** shows photos newest first in a `GridView`. Tap opens a viewer; long-press starts multi-select. Delete goes through `Storage.delete`, which removes the photo together with its `.src` copy and bumps `Storage.version`, so `MainActivity` reloads the ghost overlay on resume. The «Видео» button here is the only way to the timelapse; `reload()` also prunes `FrameStore` and starts preparing new photos, so the preview can start at once. Thumbnails are set straight into visible cells; calling `notifyDataSetChanged` per thumbnail made taps hit the wrong cell.

**Daily reminder (`Reminder.kt`)**: one exact alarm at a time; `ReminderReceiver` shows the notification and sets the next one. It is silent if the current day already has a photo, and a day starts at 5 am (`Days.of`, also used for day numbers in the video). `Reminder.schedule` must rerun after reboot, app update, clock changes (receiver) and force-stop (`MainActivity.onCreate`), because Android drops or shifts the alarm. Prefs: `reminderOn`, `reminderAt` (minutes since midnight), edited in `SettingsActivity`.

**Storage (`Storage.kt`)** uses direct `File` I/O under `/storage/emulated/0/ti/` and needs `MANAGE_EXTERNAL_STORAGE`. `MainActivity` gates on `Environment.isExternalStorageManager()`.
- `ti_yyyyMMdd_HHmmss.jpg`: photo with the watermark. The date is parsed back from this filename.
- `.src/<same name>`: clean copy without the watermark. The ghost overlay and the video read these via `sourceFor()`, so the burned-in date never shifts during alignment.
- `.nomedia`: hides the folder from gallery apps.

Videos go straight to `Movies/` as `.ti_*.mp4.part` and are renamed only on success, then media-scanned. A `.part` left by a killed save is deleted by the next one.

**Overlay modes**, saved in SharedPreferences `"ti"` under the key `ghostMode`: 0 = previous clean photo, 1 = edge map of it (`ImageUtils.contour`: Sobel at 540px, top 10% magnitudes), 2 = static edge map of the reference photo. One opacity slider applies to all three modes.

**The timelapse is described once and drawn twice.** `VideoStyle` (what the user chose, saved in prefs as `videoStyle`) and the photo timestamps go into `Timeline`, which returns a `FrameSpec` for any frame number: which photos are blended with what weights, in which vertical bands, plus captions and the divider line. It has no Android classes and is unit-tested. Two backends draw the same `FrameSpec`, and a new effect must work in both:
- `FramePlayerView` is the live preview: 720×960 bitmaps on a hardware canvas, no rendering step. Photos load ahead of the playback position; if one is late, the clock waits.
- `VideoRenderer` writes the file on «Сохранить»: H.264, 24 fps, 1080×1440 or 1080×1920, `MediaCodec` + `MediaMuxer` through `getInputImage()` (YUV420 flexible, not an input Surface), so timestamps are explicit. Each photo is converted to BT.709 YUV once, frames are blended directly in YUV, and only a thin strip is converted for captions. `writePlanes` handles NV12, NV21 and planar layouts by probing whether the U and V buffers alias (`aliasOffset`).

`Reel` holds what both need: files, `FrameStore.Meta`, captions and `LightCurves` (Light.EVEN: white balance gain, then one soft brightness curve, as 256-entry tables). Keep `VideoStyle.RATES` divisors of 24, otherwise photos get uneven numbers of frames.

**`FrameStore`** computes per photo, once: eye positions (ML Kit ACCURATE on a 480 px copy; larger input is slower and no more precise), median skin colour, and the aligned 720×960 JPEG. All of it lives in `cacheDir/frames_vN`, keyed by file name. Bump `VERSION` when alignment or the format changes. `prune` must run after deletions: a deleted photo must not survive in the cache.

## Reference photo (private)

`app/src/main/assets/reference.jpg` is the owner's face and is **gitignored**. Never commit it or put it into a published APK. `Storage.loadReference` falls back to `/storage/emulated/0/ti/reference.jpg` when the asset is absent. To build a public release, move the asset out, run `./gradlew clean assembleRelease`, check with `unzip -l` that no `reference.jpg` is inside, then restore the asset. `FaceTemplate.kt` contains only numeric measurements derived from it.

## Repository

Public at `github.com/suver7fps/ti`. Commits use the GitHub noreply identity set in the local git config. Releases are tagged `vX.Y` and carry the APK built without the reference photo.
