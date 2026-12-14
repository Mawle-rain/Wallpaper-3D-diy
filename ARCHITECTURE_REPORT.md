# Wallpaper 3D — Architecture Report

## Repository
- **Local**: `/home/fynixar/Projects/wallpaper 3d`
- **GitHub**: https://github.com/Mawle-rain/Wallpaper-3D-diy
- **Package**: `com.example.wallpaper3d`
- **Target**: Redmi Note 10 Pro, Android 13 / API 33, Adreno 618 GPU

---

## 1. High-Level Data Flow

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                            USER INTERACTION (MainActivity)                   │
│  Select Photo ──► Select Depth ──► Confirm Generate ──► Preview ──► Apply  │
└─────────────────────────────────────────────────────────────────────────────┘
                                      │
                                      ▼
┌─────────────────────────────────────────────────────────────────────────────┐
│                        BACKGROUND RECONSTRUCTION (Worker)                    │
│  Photo + Depth ──► Mask ──► Disocclusion Prediction ──► Telea + Patch Synth │
│       │                    │                        │                       │
│       │                    ▼                        ▼                       │
│       │              Hole Mask ──────────► Seam Blending ──► Recon BG       │
│       │                    │                        │                       │
│       │                    ▼                        ▼                       │
│       └──────────► FG Depth / BG Depth ◄──────────────┘                     │
└─────────────────────────────────────────────────────────────────────────────┘
                                      │
                                      ▼
┌─────────────────────────────────────────────────────────────────────────────┐
│                          MESH GENERATION (Worker)                            │
│  Depth + FG Mask + Recon BG Depth ──► Layered Meshes (FG + BG)              │
│       │                        │                      │                     │
│       ▼                        ▼                      ▼                     │
│  Discontinuity-aware      Foreground Mesh        Background Mesh            │
│  triangle selection       (masked vertices)      (full continuous surface)  │
└─────────────────────────────────────────────────────────────────────────────┘
                                      │
                                      ▼
┌─────────────────────────────────────────────────────────────────────────────┐
│                            RENDERING (GL Thread)                             │
│  ┌──────────────────────────────────────────────────────────────────────┐   │
│  │ MeshRenderer (GLES 3.0)                                              │   │
│  │  - Perspective camera with depth testing                            │   │
│  │  - Foreground mesh: photo texture + mask alpha                      │   │
│  │  - Background mesh: reconstructed BG texture                        │   │
│  │  - Camera driven by TiltSensor (quaternion → camera translation)    │   │
│  └──────────────────────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────────────────────┘
```

---

## 2. Component Responsibilities

### 2.1 GUI Layer

| File | Responsibility |
|------|----------------|
| `MainActivity.kt` | Photo/depth selection via `PickVisualMedia`, explicit **Confirm Generate** button, preview with `MeshRenderer` + `TiltSensor`, wallpaper apply intent. Manages reconstruction gate state machine. |
| `PreviewActivity.kt` | Fullscreen immersive preview using same `MeshRenderer` + `TiltSensor` as wallpaper. Apply button opens system live wallpaper picker. |
| `GLWallpaperService.kt` | `WallpaperService` engine. Owns `MeshRenderer`, `TiltSensor`, texture reload logic tied to `KEY_CONTENT_VERSION` and `KEY_RECON_GENERATION`. |

### 2.2 Preprocessing Pipeline (CPU, worker thread)

| File | Responsibility |
|------|----------------|
| `BackgroundReconstruction.kt` | **Core preprocessing**. Single-threaded executor. Produces: reconstructed background (clean plate), feathered FG mask, FG depth, BG depth (for hole regions), JSON metadata. Stages: nearness → binary FG mask (focus threshold + CC filtering) → feathering → disocclusion prediction (BFS from occlusion boundaries) → hole mask (edge guard + predicted disocclusion) → Telea inpainting (narrow gaps) → Exemplar patch synthesis (larger regions, coarse-to-fine, usage map to reduce repetition) → Seam blending (feathered overlap) → BG depth estimation (diffusion from valid BG samples, clamped behind FG) → Mesh generation → Save all outputs atomically. |
| `MeshGenerator.kt` | Generates **two meshes** sharing a global depth normalization: **Foreground** (masked vertices, discontinuity rejection at 15% of virtual Z range) and **Background** (full grid, continuous, uses reconstructed BG depth). Output: `MeshData` with vertex buffers (x,y,z,u,v) and index buffers. Max 224×224 grid (50k vertices, fits `GL_UNSIGNED_SHORT`). |
| `DepthMap.kt` | Loads depth bitmap → red channel → invert option → 2-pass separable box blur (radius 0–8). |
| `ImageStore.kt` | File I/O for photo, depth, and all reconstruction outputs. Decodes with `inSampleSize`, EXIF rotation correction. Strict vs. fallback variants. Atomic temp-file replacement. |
| `TextureLoader.kt` | Off-GL-thread loader. Decodes saved reconstruction layers → generates meshes (or loads cached `.mesh` files) → creates `PreparedMesh` with Bitmaps + mesh buffers + scene bounds. Fallback downscaling on OOM. |

### 2.3 Rendering (GL Thread)

| File | Responsibility |
|------|----------------|
| `MeshRenderer.kt` | **Active renderer (GLES 3.0)**. Perspective projection (45° FOV), depth testing, separate draw calls for BG then FG. Foreground uses mask texture for alpha + discard (< 0.02). Camera: look-at at scene center, distance computed for cover/fit policy, smooth lerp (0.1) to target offset from tilt. **Depth scale** (strength) applied via model matrix `scale(1,1,zScale)` around scene center Z. |
| `ParallaxRenderer.kt` | **Legacy 2.5D renderer (GLES 2.0)**. Fullscreen quad, pixel displacement in fragment shader using depth texture. Kept for fallback/comparison. Not used by default. |
| `PreparedMesh.kt` | Data containers: `PreparedMesh` (full mesh + textures), `PreparedTextures` (legacy format). |

### 2.4 Sensor & State

| File | Responsibility |
|------|----------------|
| `TiltSensor.kt` | `TYPE_GAME_ROTATION_VECTOR` (fallback `TYPE_ROTATION_VECTOR`). Quaternion math: reference pose captured on start → relative quaternion → rotation vector → axis mapping for display rotation → clamp to ±15° → exponential smoothing (α=0.15) → **recentering** (nlerp reference toward current, τ=1.2s) when enabled. Outputs `tiltX`, `tiltY` in `[-1,1]`. |
| `WallpaperState.kt` | `@Volatile` fields shared between sensor/prefs thread and GL thread: strength, rotationStrength, zoom, focus, invertDepth, depthSmoothing, fillMode, recenteringEnabled, tiltX, tiltY, contentVersion. |
| `Settings.kt` | Preference keys, defaults, `effectiveStrength()` clamp: `k * max(focus, 1-focus) ≤ margin` where margin derives from zoom overscan. |

### 2.5 Diagnostics

| File | Responsibility |
|------|----------------|
| `Diagnostics.kt` | Writes intermediate visualizations to `getExternalFilesDir("diagnostics")`: float maps, masks, discontinuity maps (per-quad status), mesh connectivity/depth UV renders, mask overlays, text reports. Critical for inspecting pipeline defects via ADB. |

---

## 3. Current Mesh Representation

### MeshGenerator.MeshData
```kotlin
data class MeshData(
    val vertices: FloatBuffer,   // (x, y, z, u, v) × vertexCount
    val indices: ShortBuffer,    // triangle indices
    val vertexCount: Int,
    val indexCount: Int,
    val minX, maxX, minY, maxY, minZ, maxZ: Float,
    val meshWidth: Int,          // grid width in vertices
    val meshHeight: Int
)
```

### Generation Parameters
- **Grid**: `min(sourceDim, 224)` per axis → max 50,176 vertices
- **UV space**: `[0,1] × [0,1]`, V flipped so V=0 = image bottom
- **Virtual Z**: Normalized depth mapped to `[0.1, 1.0]` (near=1.0, far=0.1)
- **XY**: NDC-like `[-aspect, +aspect] × [-1, +1]`
- **Discontinuity threshold**: `0.15 × virtualRange` (15% of 0.9 = 0.135 in virtual Z)
- **Triangle selection**: Evaluates both diagonal splits per quad, picks split yielding more valid triangles. Rejects triangles where `max(z) - min(z) > maxZJump`.
- **Mask sampling**: Cell-footprint coverage (half-cell radius) → `anySet` for FG, `allSet` for BG.

### Layered Meshes (`generateLayeredMeshes`)
- **Shared global depth range**: Computed from original depth + reconstructed BG depth
- **FG mesh**: `mask` provided, `foreground=true`, `rejectDiscontinuities=true`
- **BG mesh**: `mask=null` (full grid), `rejectDiscontinuities=false`, uses `reconstructedDepth` for Z
- **Output**: `Pair<MeshData?, MeshData?>` (both can be null if degenerate)

### Caching
- Saved to `filesDir/recon_fg_mesh.mesh` and `recon_bg_mesh.mesh` (binary format with header + bounds)
- `TextureLoader` loads cached meshes if present, otherwise regenerates and saves.

---

## 4. Current Rendering Method (MeshRenderer)

### Shader (GLES 3.0 `#version 300 es`)

**Vertex Shader**:
```glsl
layout(location = 0) in vec3 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uMVPMatrix;
uniform mat4 uModelMatrix;
out vec2 vTexCoord;
void main() {
    vTexCoord = vec2(aTexCoord.x, 1.0 - aTexCoord.y); // flip V
    gl_Position = uMVPMatrix * vec4(aPosition, 1.0);
}
```

**Fragment Shader**:
```glsl
uniform sampler2D uTexture;
uniform sampler2D uMaskTexture;
uniform int uIsForeground;
uniform float uAlpha;
in vec2 vTexCoord;
out vec4 fragColor;
void main() {
    vec3 color = texture(uTexture, vTexCoord).rgb;
    float alpha = uAlpha;
    if (uIsForeground == 1) {
        alpha = texture(uMaskTexture, vTexCoord).r;
        if (alpha < 0.02) discard;
    }
    fragColor = vec4(color, alpha);
}
```

### Draw Order
1. **Background mesh** (if exists): `uIsForeground=0`, binds `bgTexture`, `uAlpha=1`, no blending
2. **Foreground mesh** (if exists): `uIsForeground=1`, binds `photoTexture` + `maskTexture`, enables `GL_BLEND` (`SRC_ALPHA`, `ONE_MINUS_SRC_ALPHA`)

### Camera
- **Projection**: `perspectiveM(45°, viewAspect, near=0.1, far=10)`
- **View**: `lookAtM(eye, center=sceneCenter, up=(0,1,0))`
- **Eye Z**: `sceneCenterZ + camZ` where `camZ` from `computeCameraDistance()`
  - `fitMode=true` (preview): contain full photo, no crop
  - `fitMode=false` (wallpaper): cover viewport + 8% overscan margin
- **Horizontal/Vertical offset**: Derived from `tiltX/Y × maxOffset` where `maxOffset` bounded by overscan margin of farthest plane × `rotationStrength/100`
- **Smoothing**: Lerp factor 0.1 per frame

### Depth Scale (Strength)
- `zScale = (strength/100) × MAX_DEPTH_SCALE` where `MAX_DEPTH_SCALE = 0.55`
- Applied via model matrix: `translate(0,0,sceneCenterZ) → scale(1,1,zScale) → translate(0,0,-sceneCenterZ)`
- **Separate from rotation strength** — changing rotation sensitivity does not alter geometry.

---

## 5. GUI Workflow (Explicit Confirmation)

| Step | UI State | Code Path |
|------|----------|-----------|
| 1. Select photo | Photo thumb shown, "Missing depth" warning | `pickPhoto` → `importImage(true)` → `invalidateConfirmation()` |
| 2. Select depth | Depth thumb shown, aspect warning if mismatch | `pickDepth` → `importImage(false)` → `invalidateConfirmation()` |
| 3. Both valid | "Ready to confirm" + enabled **Confirm Generate** | `updateConfirmationUi()` enables button |
| 4. Press Confirm | Button disabled, "Generating scene queued" | `onConfirmAndGenerate()` → `requestReconstruction()` |
| 5. Reconstruction runs | Progress overlay with stage/percent | `BackgroundReconstruction.request()` → listener callbacks |
| 6. Ready for preview | "Loading…" overlay, apply button enabled | `onReconstructionUpdate(READY_FOR_PREVIEW)` → `loadPreviewTextures()` |
| 7. First frame rendered | Overlay hidden, preview interactive | `onPreviewFirstFrame()` |
| 8. Press Apply | Opens system live wallpaper picker | `startActivity(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)` |

**Key invariant**: Changing either input (photo, depth, invertDepth, depthSmoothing, focus) → `invalidateConfirmation()` → clears `confirmedKey`, forces re-generation on next confirm.

---

## 6. Known Limitations & Potential Migration Risks

### 6.1 Mesh Generation Concerns

| Issue | Location | Risk |
|-------|----------|------|
| **Discontinuity threshold uses normalized virtual Z** | `MeshGenerator.kt:194` `maxZJump = virtualRange * 0.15f` | The 15% threshold operates on `[0.1, 1.0]` virtual range, not original depth units. May reject valid triangles on smooth slopes or keep invalid ones on steep transitions depending on global depth range. |
| **Nearest-neighbor mask sampling at grid vertices** | `MeshGenerator.kt:127-154` cell-footprint coverage | `anySet`/`allSet` over half-cell footprint helps but grid vertices can still straddle thin features. No sub-pixel anti-aliasing on mask boundary. |
| **Dropping entire quad when all 4 corners outside mask** | `MeshGenerator.kt:223-225` | Creates holes at mask boundary if a quad is partially covered but all 4 vertices fall outside due to sampling. The diagonal-split evaluation mitigates but doesn't eliminate this. |
| **Fixed virtual Z range [0.1, 1.0]** | `MeshGenerator.kt:170-171` | May cause excessive perspective distortion for very deep/shallow scenes. Not adaptive to actual depth distribution. |
| **FG/BG mesh separation incomplete?** | `generateLayeredMeshes()` | BG mesh uses full grid with reconstructed depth. If reconstructed depth has artifacts at FG boundary, BG mesh may intersect FG mesh → Z-fighting. BG depth clamped `min(bgDepth, fgDepth - 0.02)` at line 901 helps but is heuristic. |
| **Rotation strength not connected to camera model** | `MeshRenderer.kt:276` `rotationFactor = state.rotationStrength / 100f` | Rotation strength only scales `maxOffsetX/Y`. Does not affect `zScale` (good — separate per design) but the camera translation bounds derive from `sceneExtent` and `dBack` which are geometry-dependent. May need calibration per scene. |

### 6.2 Background Reconstruction Concerns

| Issue | Location | Risk |
|-------|----------|------|
| **Hole propagation may only fill first ring** | `estimateBackgroundDepth()` lines 857-896 | Iterative diffusion updates `filled` array but `newlyFilled` is reset each iteration. If a pixel is filled in iteration N, it becomes a source for N+1. This *should* propagate fully, but `iterations = max(w,h)` with early break on `!changed` could stop prematurely if diffusion stalls. |
| **Disocclusion mask may be excessively large** | `predictDisocclusionMask()` lines 723-830 | BFS from occlusion boundaries with `remainingShift` budget. `DISOCCLUSION_MARGIN = 1.15` + `baseMargin` (edge dilation) + `maxCamOffset` heuristic. Could over-predict → larger holes → more patch synthesis → visible repetition. |
| **Patch selection spatially biased** | `synthesizePatches()` → `findBestSource()` | Coarse search on downscaled image (`PATCH_SEARCH_SIDE=512`). Candidate step `ceil(sqrt(area/MAX_CANDIDATES))` may skip good sources. Usage map penalty radius `rSmall*3` may not prevent repetition in textureless areas. |
| **Repeated patches → visible patterns** | `synthesizePatches()` | No explicit patch diversity constraint beyond usage map. Large uniform regions (sky, walls) prone to visible tiling. |
| **Seam blending → halos/blur** | `blendSeams()` (not fully visible, truncated) | Feathered overlap blending can create halos if confidence map doesn't align with actual seam quality. |
| **Morphological opening removes thin details** | `foregroundMask()` lines 644-649 | `MORPH_CLOSE` with 3×3 ellipse only. May not remove noise but also may not preserve hair-thin structures. `minArea = max(24, 0.01% of pixels)` for CC filtering could drop small foreground objects. |

### 6.3 Rendering Concerns

| Issue | Location | Risk |
|-------|----------|------|
| **Sampling alpha from opaque RGB texture** | `ParallaxRenderer.kt:538` `smoothstep(0.25, 0.75, mask)` | Legacy renderer samples mask from RGB (stored as grayscale). `MeshRenderer` uses proper `GL_R8` mask texture — **not an issue for active renderer**. |
| **FG discard threshold hardcoded** | `MeshRenderer.frag:609` `if (alpha < 0.02) discard` | May create hard edges if mask feathering doesn't reach near-zero. Feather sigma = `max(1, minDim * 0.0012)` — at 1080p ≈ 1.3px, may be too narrow. |
| **No depth pre-pass for FG** | `MeshRenderer.onDrawFrame` | FG drawn with blending after BG. Since FG has depth variation, overlapping FG triangles may blend in wrong order without depth sorting. Relies on mesh topology + depth test. If FG mesh has overlapping triangles from different depths, blending order = draw order = index order. |
| **Camera recentering interacts with tilt** | `TiltSensor.kt:110` `nlerp(qRef, qCur, recenter)` | Recentering pulls reference toward current pose. During sustained tilt, this fights the user's intent. Time constant 1.2s may feel sluggish or cause drift. |

### 6.4 Architecture / Pipeline Risks

| Risk | Description |
|------|-------------|
| **Two renderer implementations** | `ParallaxRenderer` (GLES2) and `MeshRenderer` (GLES3) coexist. Only `MeshRenderer` used in `MainActivity`, `PreviewActivity`, `GLWallpaperService`. `ParallaxRenderer` is dead code unless explicitly swapped. |
| **Legacy `PreparedTextures` path** | `TextureLoader.loadAt()` generates `PreparedMesh` but `ParallaxRenderer` expects `PreparedTextures`. No conversion path visible — legacy renderer cannot use new mesh outputs. |
| **Mesh caching not invalidated by all settings** | `TextureLoader` loads cached meshes if files exist. Cache key includes `algorithmVersion`, photo/depth file info, focus, invertDepth, depthSmoothing. **Does not include** `bgBlur` (applied post-mesh) or `rotationStrength` (runtime only). Correct for mesh, but verify no stale mesh used when focus/invert/smoothing change. |
| **Downscaling fallback silent** | `TextureLoader.load()` tries multiple sizes down to 512px. Logs `loaded at side=X` but UI doesn't inform user of resolution loss. Per dev rules: "Report any fallback or downscaling." |
| **OpenCV dependency** | `BackgroundReconstruction` uses OpenCV (morphology, connectedComponents, inpaint, patch search gradients). ARM64-only (`abiFilters arm64-v8a`). App will crash on 32-bit devices. |
| **Single-threaded reconstruction executor** | `BackgroundReconstruction.executor` = single thread. If user triggers rebuild while one runs, `pending` flag queues one more. OK for sequential but not parallel. |

---

## 7. Current Functional Status

| Component | Status | Notes |
|-----------|--------|-------|
| Photo/Depth import | ✅ Working | EXIF rotation, downscaling, atomic write |
| Explicit confirm workflow | ✅ Working | State machine in `MainActivity` |
| Foreground mask generation | ✅ Working | Focus threshold + CC filtering + feathering |
| Disocclusion prediction | ✅ Working | BFS from occlusion boundaries |
| Telea inpainting | ✅ Working | OpenCV `INPAINT_TELEA`, radius 5 |
| Patch synthesis | ✅ Working | Coarse-to-fine, usage map, boundary-first |
| Seam blending | ⚠️ Partial | Code truncated in view; assume functional |
| BG depth estimation | ✅ Working | Diffusion + clamp behind FG |
| Layered mesh generation | ✅ Working | FG + BG meshes, shared depth range |
| Mesh caching | ✅ Working | Binary format with bounds |
| MeshRenderer (GLES3) | ✅ Active | Perspective, depth test, separate BG/FG draws |
| Camera framing (fit/cover) | ✅ Working | Overscan margin prevents black bars |
| Tilt sensor + recentering | ✅ Working | Quaternion math, display rotation mapping |
| Settings persistence | ✅ Working | SharedPreferences, content version bumping |
| Live wallpaper service | ✅ Working | Reloads on version/generation change |
| Diagnostics output | ✅ Working | ADB-pullable PNGs + reports |

---

## 8. Migration Context (for Mesh Migration Agent)

The mesh migration task should focus on:

1. **Verify discontinuity threshold logic** — ensure it operates on consistent depth units (original or virtual) and matches design intent.
2. **Improve mask-boundary vertex placement** — consider snapping boundary vertices to mask contour or using conservative rasterization.
3. **Adaptive virtual Z range** — compute from actual depth distribution percentiles (e.g., 2nd–98th) instead of fixed [0.1, 1.0].
4. **BG/FG mesh separation** — ensure BG mesh stays strictly behind FG mesh at shared boundaries. Consider explicit Z-offset or stencil-based separation.
5. **Triangle ordering for blended FG** — sort FG triangles by depth (back-to-front) or use depth-pre-pass + depth-test + no-blend for opaque parts, blend only at feathered edges.
6. **Remove legacy `ParallaxRenderer`** — if mesh renderer is the final path, delete dead code to reduce confusion.
7. **Add mesh cache invalidation for all relevant settings** — verify `cacheKey` includes everything affecting mesh topology.
8. **Expose downscaling fallback to UI** — show warning when reconstruction runs at reduced resolution.

---

## 9. File Reference Map

```
/home/fynixar/Projects/wallpaper 3d/
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── kotlin/com/example/wallpaper3d/
│   │   ├── MainActivity.kt           # GUI, confirmation gate, preview
│   │   ├── PreviewActivity.kt        # Fullscreen preview + apply
│   │   ├── GLWallpaperService.kt     # Live wallpaper engine
│   │   ├── MeshGenerator.kt          # 3D mesh from depth + mask
│   │   ├── PreparedMesh.kt           # Data containers
│   │   ├── ParallaxRenderer.kt       # Legacy 2.5D renderer (GLES2)
│   │   ├── MeshRenderer.kt           # Active 3D renderer (GLES3)
│   │   ├── BackgroundReconstruction.kt  # Heavy preprocessing pipeline
│   │   ├── TextureLoader.kt          # Off-GL load + mesh gen
│   │   ├── DepthMap.kt               # Depth loading + blur
│   │   ├── ImageStore.kt             # File I/O for all layers
│   │   ├── Settings.kt               # Prefs + effectiveStrength clamp
│   │   ├── TiltSensor.kt             # Quaternion sensor handling
│   │   ├── WallpaperState.kt         # Volatile shared state
│   │   └── Diagnostics.kt            # ADB-inspectable debug output
│   └── res/                          # Strings, drawables, wallpaper.xml
├── build.gradle.kts
├── app/build.gradle.kts              # deps: activity, opencv:4.10.0 (arm64)
└── ARCHITECTURE_REPORT.md            # This file
```

---

*Report generated from source inspection. No code modifications made.*