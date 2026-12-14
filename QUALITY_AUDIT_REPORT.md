# Image and Depth Map Quality Degradation Audit

## Executive Summary

**The pipeline introduces multiple stages of quality degradation for both the photograph and depth map.** The most significant issues are:

1. **Photograph**: Lossy JPEG re-encoding at import (quality 90), potential downscaling at multiple stages, final JPEG save at quality 92 for reconstructed background
2. **Depth map**: 8-bit quantization at import, box blur (2 passes, radius 0-8), bilinear sampling for mesh at max 224×224 grid
3. **Mesh**: Max 224×224 vertices (50k) vs source up to 4096×4096, discontinuity rejection at virtual Z threshold, mask sampling at grid vertices
4. **Texture upload**: GL_LINEAR filtering, no mipmaps, RGB→RGBA conversion

---

## 1. Photograph Pipeline Trace

### Stage-by-Stage Analysis

| Stage | Input | Output | Format | Operation | Source |
|-------|-------|--------|--------|-----------|--------|
| **Original file** | User picked URI | — | Original (JPEG/PNG/HEIC) | — | — |
| **Import decode** | URI stream | Bitmap | ARGB_8888 | `inSampleSize` power-of-2 subsampling, `scaleToFit` to max 4096 | `ImageStore.decodeSampled()` L356-387, `scaleToFit()` L393-403 |
| **Import re-encode** | Bitmap | File `photo.jpg` | **JPEG Q90** | `bitmap.compress(JPEG, 90)` | `ImageStore.importPhoto()` L119-141 |
| **Load for preview** | `photo.jpg` | Bitmap | ARGB_8888 | `decodeSampled` + `scaleToFit` to `maxSide` param | `ImageStore.decodeStoredPhotoBitmap()` L194-200 |
| **Reconstruction load** | `photo.jpg` | Bitmap | ARGB_8888 | `decodeStoredPhotoBitmap(context, side)` where `side` = candidate resolution | `BackgroundReconstruction.buildAtSide()` L360 |
| **Reconstruction processing** | Bitmap | Multiple Bitmaps | ARGB_8888 | Telea inpainting, patch synthesis, seam blending (all CPU, ARGB_8888) | `BackgroundReconstruction.buildAtSide()` L410-433 |
| **Reconstruction save** | Blended Bitmap | `recon_bg.jpg` | **JPEG Q92** | `bitmap.compress(JPEG, 92)` | `BackgroundReconstruction.saveOutputs()` L1695 |
| **Texture load** | `recon_bg.jpg` + `photo.jpg` | Bitmaps | ARGB_8888 | `decodeStoredPhotoBitmap(context, side)` with fallback downscaling | `TextureLoader.loadAt()` L95, L107 |
| **GL upload** | Bitmap | GPU texture | RGBA8 (implied) | `GLUtils.texImage2D` → driver converts | `MeshRenderer.createColorTexture()` L487-495 |
| **Shader sampling** | GPU texture | Fragment color | — | `texture(uTexture, vTexCoord)` with **GL_LINEAR** | `MeshRenderer.applyTextureParameters()` L525-526 |

### Critical Photograph Degradation Points

| # | Issue | Severity | Evidence |
|---|-------|----------|----------|
| P1 | **Lossy JPEG at import** | **Confirmed (A)** | `ImageStore.importPhoto()` L126: `compress(JPEG, 90)` — 10% quality loss on every import |
| P2 | **Lossy JPEG for reconstructed BG** | **Confirmed (A)** | `BackgroundReconstruction.saveOutputs()` L1695: `compress(JPEG, 92)` — reconstructed background saved as JPEG Q92 |
| P3 | **Import downscale to 4096** | **Confirmed (A)** | `MAX_IMPORT_PHOTO = 4096` (L42), `decodeSampled` subsamples to fit | Source images >4096px lose resolution |
| P4 | **Reconstruction resolution fallback** | **Confirmed (A)** | `TextureLoader.load()` L62-70: tries `max(info.w, info.h)` then ¾, ½, 1024, 768, 512 — **silent downscaling on OOM** |
| P5 | **GL_LINEAR filtering** | **Confirmed (D)** | `MeshRenderer.applyTextureParameters()` L525-526: `GL_LINEAR` for both min/mag — bilinear blur at all scales |
| P6 | **No mipmaps** | **Confirmed (D)** | No `glGenerateMipmap` or `GL_LINEAR_MIPMAP_LINEAR` — minification uses single LOD |
| P7 | **UV flip in vertex shader** | **Confirmed (D)** | `MeshRenderer.VERTEX_SHADER` L586: `vTexCoord.y = 1.0 - aTexCoord.y` — correct for Bitmap origin but adds sampling indirection |
| P8 | **Cover/fit crop in shader** | **Confirmed (D)** | Legacy `ParallaxRenderer` has `cover()` function; `MeshRenderer` uses mesh UV which is [0,1]×[0,1] — no crop if mesh matches |

### Photograph Dimension Tracking Example

```
Original:     6000×4000 (24 MP)
  │
  ├─ Import:     inSampleSize=2 → 3000×2000 → scaleToFit(4096) → 3000×2000 (no change)
  │                JPEG Q90 save → photo.jpg
  │
  ├─ Reconstruction at side=3000 (if memory permits)
  │     → All processing at 3000×2000
  │     → recon_bg.jpg saved as JPEG Q92 at 3000×2000
  │
  ├─ TextureLoader: tries side=3000, if OOM → 2250×1500 → 1500×1000 → 1024×683 → 768×512 → 512×341
  │
  └─ GPU:        Final resolution depends on first successful candidate
```

---

## 2. Depth Map Pipeline Trace

### Stage-by-Stage Analysis

| Stage | Input | Output | Format | Operation | Source |
|-------|-------|--------|--------|-----------|--------|
| **Original file** | User picked URI | — | Original (PNG/JPEG) | — | — |
| **Import decode** | URI stream | Bitmap | ARGB_8888 | `inSampleSize` power-of-2, `scaleToFit` to max 4096 | `ImageStore.decodeSampled()` L356-387 |
| **Import re-encode** | Bitmap | File `depth.png` | **PNG lossless** | `bitmap.compress(PNG, 100)` | `ImageStore.importDepth()` L144-166 |
| **Load for mesh** | `depth.png` | Bitmap | ARGB_8888 | `decodeStoredDepthBitmap(context, maxSide)` | `DepthMap.load()` L25 |
| **Channel extraction** | Bitmap ARGB_8888 | FloatArray | Float32 [0,1] | **Red channel only**: `(pixels[i] >> 16) & 0xFF / 255f` | `DepthMap.load()` L31-39 |
| **Invert option** | Float [0,1] | Float [0,1] | `1.0 - value` if inverted | `DepthMap.load()` L38 |
| **Box blur** | FloatArray | FloatArray | Float32 | **2-pass separable box blur**, radius 0-8 (default 4) | `DepthMap.boxBlur()` L46-61, `load()` L42 |
| **Nearness (recon)** | Depth bitmap | FloatArray | Float32 | Same red-channel extract + box blur (smoothing) | `BackgroundReconstruction.nearness()` L590-602 |
| **Mesh sampling** | DepthMap.Data (FloatArray) | Grid vertices | Float32 | **Bilinear sampling** at mesh grid vertices (max 224×224) | `MeshGenerator.generateMesh()` L97-124 |
| **Depth visualization** | DepthMap.Data | Bitmap | ARGB_8888 | Nearest-neighbor downscale for debug | `TextureLoader.createDepthVisualization()` L246-262 |
| **GL upload (legacy)** | DepthMap.Data | GPU texture | LUMINANCE8 | `createLuminanceTexture` — 8-bit | `ParallaxRenderer.createDepthTexture()` L367-373 |

### Critical Depth Map Degradation Points

| # | Issue | Severity | Evidence |
|---|-------|----------|----------|
| D1 | **8-bit quantization at import** | **Confirmed (B)** | `DepthMap.load()` L37: `((pixels[i] >> 16) & 0xFF) / 255f` — only red channel, 256 levels max |
| D2 | **Box blur (2 passes, radius 0-8)** | **Confirmed (C)** | `DepthMap.load()` L42: `boxBlur(depth, ..., radius, passes=2)` — default radius=4, two passes = effective ~Gaussian σ≈2.3px |
| D3 | **Blur at reconstruction too** | **Confirmed (C)** | `BackgroundReconstruction.nearness()` L601: `DepthMap.boxBlur(depth, ..., smoothing, passes=2)` — **second blur** on already-blurred data |
| D4 | **Bilinear mesh sampling** | **Confirmed (E)** | `MeshGenerator.generateMesh()` L108-115: bilinear interpolation at grid vertices — smooths depth discontinuities before discontinuity check |
| D5 | **Mesh grid max 224×224** | **Confirmed (E)** | `MeshGenerator.MAX_MESH_DIM = 224` (L35) — 50,176 vertices max vs source up to 16M pixels |
| D6 | **Discontinuity threshold in virtual Z** | **Confirmed (E)** | `MeshGenerator.generateMesh()` L194: `maxZJump = virtualRange * 0.15f` where `virtualRange = 0.9` → threshold = 0.135 in [0.1, 1.0] space |
| D7 | **Red-channel only assumption** | **Hypothesis (F)** | Code assumes Depth Anything V2 format (brighter=nearer in red). If depth map uses different encoding, values are wrong. |
| D8 | **PNG import is lossless but...** | **Mitigating** | `importDepth()` uses PNG Q100 — no compression loss at import, but 8-bit quantization remains |

### Depth Map Dimension Tracking Example

```
Original:     6000×4000 (Depth Anything V2 output)
  │
  ├─ Import:     inSampleSize=2 → 3000×2000 → scaleToFit(4096) → 3000×2000
  │                PNG save → depth.png (lossless, but 8-bit red channel only)
  │
  ├─ DepthMap.load(maxSide=3000):
  │     → decode at 3000×2000
  │     → extract red channel → FloatArray[6M] in [0,1]
  │     → boxBlur radius=4, 2 passes → smoothed FloatArray[6M]
  │
  ├─ BackgroundReconstruction.nearness():
  │     → same resolution (3000×2000)
  │     → another boxBlur radius=4 (default), 2 passes → double-blurred
  │
  ├─ MeshGenerator.generateMesh():
  │     → meshW = min(3000, 224) = 224, meshH = min(2000, 224) = 224
  │     → 224×224 = 50,176 grid vertices
  │     → bilinear depth sample at each vertex from 3000×2000 source
  │     → discontinuity rejection at virtual Z jump > 0.135
  │
  └─ GPU:        Mesh vertices have Z from normalized depth; texture is photo (not depth)
```

---

## 3. Mesh Quality Audit

### Mesh Resolution vs Source

| Parameter | Value | Source |
|-----------|-------|--------|
| Max mesh dimension | 224 | `MeshGenerator.MAX_MESH_DIM` L35 |
| Max vertices | 224 × 224 = 50,176 | `generateMesh()` L89-90 |
| Max triangles | ~100k | 2 triangles per quad |
| Source resolution | Up to 4096×4096 | `MAX_IMPORT_PHOTO/DEPTH` L42-43 |
| **Vertex:Pixel ratio** | **1:335** (at 4096²) | 16M pixels / 50k vertices |
| Grid cell size | ~18×18 px (at 4096) | 4096/224 ≈ 18.3 |

### Mask Sampling Resolution

| Aspect | Detail | Source |
|--------|--------|--------|
| Method | Cell-footprint coverage | `generateMesh()` L127-154 |
| Footprint radius | `max(1, width/(meshW*2))` | L129-130 |
| At 4096→224 | Radius = max(1, 4096/448) = **9 px** | Half-cell covers ~18×18 source pixels |
| Decision | `anySet` for FG, `allSet` for BG | L148 |
| **Risk** | Thin features <18px may be missed or falsely kept | — |

### Boundary Rejection Rules

| Rule | Implementation | Source |
|------|----------------|--------|
| Skip quad if all 4 corners outside mask | `!inMask(i00) && !inMask(i10) && !inMask(i01) && !inMask(i11)` | L223-225 |
| Discontinuity rejection | `max(z) - min(z) > virtualRange * 0.15` | L194, L200-206 |
| Virtual Z range | [0.1, 1.0] (near=1.0, far=0.1) | L170-171 |
| Split selection | Picks diagonal yielding more valid triangles | L227-261 |

### Mesh Artifacts Confirmed

| # | Artifact | Type | Evidence |
|---|----------|------|----------|
| M1 | **Severe geometry undersampling** | **Confirmed (E)** | 50k vertices for 16M pixels — 1 vertex per 335 pixels |
| M2 | **Discontinuity threshold in wrong space** | **Confirmed (E)** | Threshold applied to normalized virtual Z [0.1,1.0], not original depth — sensitivity varies with scene depth range |
| M3 | **Bilinear depth sampling before rejection** | **Confirmed (C/E)** | Depth interpolated at vertices (L108-115), then discontinuity checked — smooths edges before they can be rejected |
| M4 | **Mask sampling at grid vertices only** | **Confirmed (E)** | No sub-vertex mask evaluation — 18px features aliased to grid |
| M5 | **Quad dropping creates holes** | **Confirmed (E)** | L223-225: if all 4 corners outside mask, entire quad skipped — leaves gaps at mask boundary |
| M6 | **No depth sorting for blended FG** | **Confirmed (E)** | `MeshRenderer.onDrawFrame()` L200-229: FG drawn in index order with blending — overlapping triangles blend incorrectly |
| M7 | **FG discard at alpha<0.02** | **Confirmed (D/E)** | `MeshRenderer.FRAGMENT_SHADER` L609: `if (alpha < 0.02) discard` — hard edge if feathering doesn't reach ~0 |

---

## 4. Texture Sampling Artifacts

### OpenGL Texture Configuration

| Parameter | Value | Source |
|-----------|-------|--------|
| Format (color) | RGBA8 (via `GLUtils.texImage2D`) | `MeshRenderer.createColorTexture()` L493 |
| Format (mask) | R8 (`GL_R8`, `GL_RED`, `GL_UNSIGNED_BYTE`) | `MeshRenderer.createMaskTexture()` L510-519 |
| Min filter | **GL_LINEAR** | `applyTextureParameters()` L525 |
| Mag filter | **GL_LINEAR** | `applyTextureParameters()` L526 |
| Wrap S/T | CLAMP_TO_EDGE | L527-528 |
| Mipmaps | **None** | No `glGenerateMipmap` call |
| Anisotropy | Not requested | — |

### Sampling Artifacts

| # | Artifact | Type | Evidence |
|---|----------|------|----------|
| T1 | **Bilinear blur at all scales** | **Confirmed (D)** | `GL_LINEAR` for both min/mag — no nearest-neighbor option |
| T2 | **No mipmap → aliasing on minification** | **Confirmed (D)** | When camera zooms out, high-frequency detail aliases |
| T3 | **UV covers full [0,1]×[0,1]** | **Mitigating** | Mesh UV matches texture — no unexpected crop if mesh correct |
| T4 | **V-flip in vertex shader** | **Confirmed (D)** | `vTexCoord.y = 1.0 - aTexCoord.y` — correct for Bitmap origin |

---

## 5. Complete Stage Tables

### Photograph Stages

| Stage | Input Dim | Output Dim | Format | Operation | Lossy? |
|-------|-----------|------------|--------|-----------|--------|
| Original | N×M | N×M | JPEG/PNG/HEIC | — | No |
| Import decode | N×M | ≤4096² | ARGB_8888 | `inSampleSize` (pow2) + `scaleToFit` | **Yes** (subsampling) |
| Import save | ≤4096² | ≤4096² | **JPEG Q90** | `compress(JPEG, 90)` | **Yes** |
| Recon load | ≤4096² | side×side | ARGB_8888 | `decodeSampled` + `scaleToFit(side)` | **Yes** (if side < stored) |
| Recon process | side×side | side×side | ARGB_8888 | Telea + patches + blend | CPU only, ARGB_8888 |
| Recon save | side×side | side×side | **JPEG Q92** | `compress(JPEG, 92)` | **Yes** |
| Texture load | side×side | candidate×candidate | ARGB_8888 | Fallback downscaling on OOM | **Yes** (silent) |
| GL upload | candidate² | GPU tex | RGBA8 | `GLUtils.texImage2D` | Driver-dependent |
| Shader sample | GPU tex | Fragment | — | `texture()` + `GL_LINEAR` | **Yes** (bilinear) |

### Depth Map Stages

| Stage | Input Dim | Output Dim | Format | Operation | Lossy? |
|-------|-----------|------------|--------|-----------|--------|
| Original | N×M | N×M | PNG/JPEG | — | No |
| Import decode | N×M | ≤4096² | ARGB_8888 | `inSampleSize` + `scaleToFit` | **Yes** (subsampling) |
| Import save | ≤4096² | ≤4096² | **PNG lossless** | `compress(PNG, 100)` | No (but 8-bit) |
| DepthMap.load | ≤4096² | ≤4096² | Float32 [0,1] | Red channel / 255 + **box blur 2×** | **Yes** (quantize + blur) |
| Recon nearness | ≤4096² | ≤4096² | Float32 [0,1] | Red channel / 255 + **box blur 2×** | **Yes** (2nd blur) |
| Mesh sampling | ≤4096² | 224×224 grid | Float32 | Bilinear at vertices | **Yes** (undersample) |
| Discontinuity | 224×224 Z | Triangles kept/rejected | — | Threshold in virtual Z [0.1,1.0] | **Yes** (geometry loss) |
| GL depth (legacy) | ≤4096² | GPU tex | LUMINANCE8 | 8-bit upload | **Yes** (re-quantize) |

---

## 6. Final Diagnosis Classification

### A. Confirmed Image Compression or Resolution Loss

| ID | Finding | Evidence |
|----|---------|----------|
| **A1** | Photograph re-encoded as JPEG Q90 on import | `ImageStore.importPhoto()` L126 |
| **A2** | Reconstructed background saved as JPEG Q92 | `BackgroundReconstruction.saveOutputs()` L1695 |
| **A3** | Silent downscaling on OOM during texture load | `TextureLoader.load()` L62-84 (tries ¾, ½, 1024, 768, 512) |
| **A4** | Import downscale to 4096 max | `MAX_IMPORT_PHOTO = 4096` L42, `decodeSampled()` L368-370 |
| **A5** | GL_LINEAR filtering on all textures | `MeshRenderer.applyTextureParameters()` L525-526 |

### B. Confirmed Depth-Map Precision or Resolution Loss

| ID | Finding | Evidence |
|----|---------|----------|
| **B1** | 8-bit quantization (red channel only) | `DepthMap.load()` L37: `(pixels[i] >> 16) & 0xFF / 255f` |
| **B2** | Box blur applied at load (radius 0-8, 2 passes) | `DepthMap.load()` L42, `boxBlur()` L46-61 |
| **B3** | Second box blur during reconstruction | `BackgroundReconstruction.nearness()` L601 |
| **B4** | Mesh samples at max 224×224 grid | `MeshGenerator.MAX_MESH_DIM = 224` L35 |

### C. Confirmed Preprocessing Artifacts

| ID | Finding | Evidence |
|----|---------|----------|
| **C1** | Double blur on depth (load + recon) | `DepthMap.load()` + `BackgroundReconstruction.nearness()` |
| **C2** | Bilinear depth sampling before discontinuity check | `MeshGenerator.generateMesh()` L108-115 → L200-206 |
| **C3** | Discontinuity threshold in normalized virtual Z | `MeshGenerator.generateMesh()` L194: `virtualRange * 0.15f` |
| **C4** | Patch synthesis at coarse resolution (512px search) | `BackgroundReconstruction.PATCH_SEARCH_SIDE = 512` L48 |
| **C5** | Reconstructed BG depth clamped `fgDepth - 0.02` | `BackgroundReconstruction.estimateBackgroundDepth()` L901 |

### D. Confirmed Texture-Sampling Artifacts

| ID | Finding | Evidence |
|----|---------|----------|
| **D1** | GL_LINEAR min/mag filter (no nearest option) | `MeshRenderer.applyTextureParameters()` L525-526 |
| **D2** | No mipmaps generated | No `glGenerateMipmap` call anywhere |
| **D3** | FG discard threshold at alpha < 0.02 | `MeshRenderer.FRAGMENT_SHADER` L609 |

### E. Confirmed Mesh or Segmentation Artifacts

| ID | Finding | Evidence |
|----|---------|----------|
| **E1** | Extreme geometry undersampling (1 vert per 335 px at 4K) | `MAX_MESH_DIM=224` vs `MAX_IMPORT=4096` |
| **E2** | Mask sampling at grid vertices (18px cell footprint) | `MeshGenerator.generateMesh()` L129-130 |
| **E3** | Quad dropping at mask boundary creates holes | `generateMesh()` L223-225 |
| **E4** | No depth sorting for blended FG triangles | `MeshRenderer.onDrawFrame()` L200-229 |
| **E5** | FG/BG mesh Z-fighting risk (heuristic 0.02 offset) | `BackgroundReconstruction.estimateBackgroundDepth()` L901 |

### F. Issues That Cannot Yet Be Verified

| ID | Hypothesis | Verification Needed |
|----|------------|---------------------|
| **F1** | Depth map red-channel assumption wrong for some sources | Test with non-Depth-Anything-V2 depth maps |
| **F2** | Patch synthesis repetition visible in large uniform regions | Visual inspection of `stageD_reconstructed_rgb` diagnostic |
| **F3** | Seam blending creates halos at patch boundaries | Check `blendSeams()` implementation (code truncated) |
| **F4** | EXIF rotation applied twice (import + load) | Trace `applyOrientation` calls |
| **F5** | GPU texture format precision (RGBA8 vs RGB10_A2) | Check `GLUtils.texImage2D` driver behavior |

---

## 7. Recommendations (For Future Migration)

### Immediate (No Architecture Change)

1. **PNG for photograph import** — Change `importPhoto()` to use `PNG` instead of `JPEG Q90`
2. **PNG for reconstructed background** — Change `saveOutputs()` to use `PNG` for `recon_bg.jpg`
3. **Expose downscaling warning** — UI should show when `TextureLoader` falls back to lower resolution
4. **Add mipmap generation** — Call `glGenerateMipmap` after texture upload, use `GL_LINEAR_MIPMAP_LINEAR`
5. **Increase `MAX_MESH_DIM`** — To 512 (262k vertices, still fits `GL_UNSIGNED_SHORT`)

### Architecture Changes

1. **Mesh resolution adaptive to source** — Target ~1 vertex per 4-16 source pixels
2. **Discontinuity detection in original depth space** — Before normalization to virtual Z
3. **Sub-vertex mask evaluation** — Conservative rasterization or analytic contour
4. **Depth-prepass for FG** — Render FG depth-only first, then color with depth-test
5. **16-bit depth texture** — Use `GL_R16F` or `GL_DEPTH_COMPONENT16` for depth map upload

---

## 8. Diagnostic Files Available for Verification

Pull via ADB:
```bash
adb pull /sdcard/Android/data/com.example.wallpaper3d/files/diagnostics/
```

Key files:
- `stageD_reconstructed_rgb.png` — Final reconstructed background
- `stageD_confidence.png` — Patch synthesis confidence map
- `stageD_mask_overlay.png` — FG mask (cyan) + hole mask (red) on photo
- `stageD_reconstructed_bg_depth.png` — BG depth visualization
- `stageD_fg_connectivity_depth.png` — FG mesh connectivity + depth
- `stageD_bg_connectivity_depth.png` — BG mesh connectivity + depth
- `stageD_report.txt` — Dimensions, vertex counts, Z ranges

---

*Audit complete. No code modifications made.*