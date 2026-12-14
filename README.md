# Wallpaper 3D

An Android live wallpaper that turns one photo plus its depth map into a gyro-driven
3D parallax scene. Stage 1: no ML, no Compose — just OpenGL ES 2.0 and the rotation vector
sensor.

## How it works

- `photo.jpg` and `depth.png` live in `app/src/main/assets/`.
- The depth map comes from Depth Anything V2, where **brighter = nearer**. The red channel
  is read as depth in `[0, 1]` and blurred on the CPU (two separable box passes, ~3 px radius
  at 512 px width) to reduce tearing at object edges.
- A fullscreen quad samples the photo with a "cover" crop, so screen aspect changes never
  stretch the image.
- The fragment shader computes:

  ```
  uvView = 0.5 + (uv - 0.5) / s
  d      = texture(depth, uvView).r
  offset = t * (d - f) * k
  margin = (1.0 - 1.0 / s) / 2.0
  offset = clamp(offset, -margin, margin)
  color  = texture(photo, uvView + offset)
  ```

- On the CPU, `k` is additionally clamped so `k * max(f, 1 - f) <= margin`, which guarantees
  the sampled coordinate never leaves the photo and the frame edge never shows empty space.
- `TYPE_GAME_ROTATION_VECTOR` is used with a fallback to `TYPE_ROTATION_VECTOR`. The sensor
  is registered only while the wallpaper is visible. A reference pose is captured on
  visibility and slowly re-centered toward the current pose (time constant ~3 s). Tilt is
  mapped so ±15° becomes ±1 and smoothed with an exponential filter (alpha 0.15).
- Rendering is continuous only while visible; `onVisibilityChanged(false)` pauses the
  GL surface view and unregisters the sensor.

## Settings

The launcher activity writes these values to `SharedPreferences`; the wallpaper engine
listens for changes and applies them live.

| Setting  | Range      | Default |
|----------|------------|---------|
| Strength | 0–100      | 65      |
| Zoom     | 1.00–1.30  | 1.15    |
| Focus    | 0.00–1.00  | 0.50    |

"Set as wallpaper" opens `ACTION_CHANGE_LIVE_WALLPAPER` for this service.

## Build

The project uses a Gradle wrapper pinned to **Gradle 9.6.0** and **AGP 9.5.3** with
minSdk 26, compileSdk 35 and targetSdk 35. Kotlin is provided by AGP's built-in Kotlin
support.

```bash
./gradlew assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/`.

## CI

`.github/workflows/build.yml` runs on every push and on manual dispatch. It sets up
Temurin JDK 17 and Gradle, runs `assembleDebug`, and uploads
`app/build/outputs/apk/debug/*.apk` as the `wallpaper3d-debug-apk` artifact.

## Install

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **Wallpaper 3D**, adjust the sliders, and tap **Set as wallpaper**.

## Target device

Built for a Redmi Note 10 Pro (Android 11–13), but works on any device with Android 8.0+
and a rotation vector sensor.
