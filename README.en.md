<p align="center">
  <img src="docs/media/icon_512.png" width="160" alt="VoxelCarve Logo" />
</p>

# VoxelCarve — Sub-Voxel Terrain Destruction Library

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-green)
![NeoForge](https://img.shields.io/badge/NeoForge-21.1.219-blue)
![Java](https://img.shields.io/badge/Java-21-orange)
![License](https://img.shields.io/badge/License-LGPL%203.0-blue)

[中文版](README.md) | [Forge 1.20.1 Branch](https://github.com/Sweetzonzi/VoxelCarve/tree/1.20.1-forge)

---

## Overview

**VoxelCarve** is a lightweight, **pure-Java, zero-runtime-dependency** `16×16×16` sub-voxel terrain destruction library for Minecraft (`1.21.1` NeoForge), built for firearm, artillery, vehicle, explosion, and beam weapon mods.

## Showcase

### Caliber & Destruction Style Comparison

> Left to right: 7.62mm cold kinetic rifle holes (Oak) → 30mm AP autocannon burst (Stone Bricks) → 125mm APFSDS tapered cone with glow (Bricks) → Thermal beam bore (Iron Block) → 120mm HE blast crater with 2-tier outer soot halo (Bricks)

![Caliber and destruction style comparison](docs/media/caliber_comparison.png)

### Surface Fracture Styles In-Game (`CLEAN / STANDARD / CHIPPED / BLOCKY`)

| Sphere Cavity (`carveSphere`, r = 2.12, seed = 42) | Twin-Lobe Shared Field (`VoxelFieldCarve.fromCorners`, seed = 42) |
| :---: | :---: |
| ![Sphere 4-style comparison](docs/media/surface_styles_sphere.png) | ![Shared field 4-style comparison](docs/media/surface_styles_field.png) |
| Same geometry on Smooth Stone comparing clean, standard roughness, layered chipping, and blocky steps | Cross-block seamless shared-corner field for arbitrary irregular or multi-lobe cavities |

### Blackbody Cooling Glow & Progressive Inward Recovery

| Red-Hot → Cooled Charcoal (Zero Chunk Rebake) | World-Clock Inward Progressive Recovery (Sped Up) |
| :---: | :---: |
| ![Heat cooling glow showcase](docs/media/heat_cooling.gif) | ![Progressive inward recovery showcase](docs/media/progressive_recovery.gif) |
| White-hot → orange → crimson → ember → scorched charcoal + smoke wisps | 6-neighbor bit-parallel inward growth + scorch decay + entity-safe deferral |

### Hole Raycast / Slow Arrow Passthrough & `2×2×2` Half-Voxel Walkthrough

| Slow Arrow Flying Through Micro-Voxel Hole to Target | Player Walking Through Half-Voxel Carved Breach |
| :---: | :---: |
| ![Slow arrow passthrough showcase](docs/media/arrow_passthrough.gif) | ![Half-voxel breach walkthrough showcase](docs/media/half_voxel_walkthrough.gif) |
| Unified passthrough for vanilla arrows & third-party raycast weapons | `2×2×2` half-voxel collision sill & lintel with zero suffocation and full sky light |

### Shader Compatibility (`Sodium + Iris + BSL`, Identical Deterministic Breach)

> Left: Vanilla Lighting (`Sodium 0.6.13`) | Right: Shaders Enabled (`Iris 1.8.8 + BSL v8.2.09`) — identical deterministic cavity & bore (`seed = 42`), demonstrating real-time 16³ micro-voxel shadows, through-hole sunlight projection, HDR blackbody bloom, and inward asynchronous cooling.

![Vanilla vs Iris+BSL shader comparison](docs/media/shader_compat_bsl.gif)

## Features

- **16³ Sub-Voxel Carving**: Sphere, single-block sphere, per-block variable-radius sphere shell, cylinder tunnel, and tapered cone carving with seamless cross-block 3D fractal roughness.
- **Zero-GC Ray Slice Traversal**: `VoxelMath.walkSolidSlices` walks 16³ micro-voxel cross-sections strictly near-to-far without allocating voxel lists, supporting multi-material seam counts and caliber-aware fill ratios.
- **Multi-Threaded Engine Ready**: Engine-agnostic lock-free collector (`VoxelCarveCollector`), pure thread-safe math facade (`VoxelMath`), optional per-worker read-your-own-writes overlay (`ThreadVoxelOverlay`), and dirty-section callbacks (`VoxelDamageListener`).
- **Compact Deterministic Sync**: Real-time carving and progressive recovery sync via lightweight deterministic operation primitives (`SectionVoxelOpsPayload`, 2–4 bytes/block), with RLE snapshots (`SectionVoxelDamagePayload`) on chunk load.
- **Physics, Raycast & Lighting Integration**:
  - `2×2×2` half-voxel downsampled entity collision (256 pre-baked `VoxelShape` LUT), anti-suffocation, anti-view-blocking, and sky/block light propagation.
  - Unified raycast passthrough for vanilla (`BlockGetter.clip`, arrows) and third-party raycast mods (e.g. TaCZ, SuperbWarfare).
  - 6-neighbor bit-parallel floating island & dangling needle pruning.
- **Destruction Styles & Progressive Recovery**:
  - Persistent static charcoal/soot tinting (`scorch`) with 2-tier outer hole-rim halo.
  - Zero-rebake 60fps frustum-culled additive blackbody cooling glow (`heat`) + cooling smoke wisps (zero per-frame heap allocation).
  - World-clock quantized 6-neighbor inward progressive recovery (default: 30s idle delay, 1 layer/sec growth with entity-blocking safety deferral).

## Maven Coordinates

```groovy
repositories {
    maven { url = 'https://maven.sighs.cc/repository/maven-releases/' }
}

dependencies {
    implementation 'io.github.sweetzonzi:voxel_carve-1.21.1-neoforge:1.4.0'
    // Optional: bundle via NeoForge Jar-in-Jar (keeps independent JAR boundary for LGPL-3.0 compliance)
    jarJar 'io.github.sweetzonzi:voxel_carve-1.21.1-neoforge:1.4.0'
}
```

VoxelCarve 1.4.0 uses network protocol 6 for surface patches. Both the client and the server must use protocol 6.

## Quick Start

```java
// Cold kinetic bullet tunnel
VoxelCarveProfile bullet = VoxelCarveProfile.rough(0.30f, seed);
TerrainVoxelDamage.carveTunnel(serverLevel, entryPos, exitPos, 0.06f, bullet);

// High-velocity APFSDS / thermal beam with scorch + cooling glow
VoxelCarveProfile apfsds = VoxelCarveProfile.rough(0.35f, seed)
    .withScorch(0.40f)
    .withHeat(0.85f);
TerrainVoxelDamage.carveCone(serverLevel, entryPos, exitPos, 0.12f, 0.22f, apfsds);

// Lock-free submission from an async physics/ballistics worker thread
VoxelCarveCollector.enqueueCone(serverLevel, entryPos, exitPos, 0.12f, 0.22f, apfsds);
```

## Surface strokes and per-operation feedback (1.2.1)

```java
var rut = VoxelCarveProfile.rough(0.75f, 0).withScorch(4f / 15)
    .withImpactEffects(VoxelCarveProfile.ImpactEffects.NONE);
TerrainVoxelDamage.carveSurfaceStroke(serverLevel, start, end, 0.35f, 0.125f, targets, rut);
```

Call this on the server thread with endpoints at the same surface elevation. Supply a `Map<BlockPos, BlockState>` of authorized flat targets and their expected states. Each segment supports up to 8 blocks of travel, 2 blocks of full width, half a block of depth and 64 targets. Rim noise stays inside the specified envelope. Share a seed across segments. `ImpactEffects.NONE` suppresses impact sounds and debris independently of the surface, scorch and heat. The overload accepting only `ImpactEffects` uses `CLEAN` geometry.

## Convex surface patches (1.4.0)

```java
var outline = List.of(a, b, c, d);
TerrainVoxelDamage.carveSurfacePatch(serverLevel, outline, 1f / 16, targets,
    rut.withSurface(VoxelSurfaceStyle.CHIPPED));
```

Supply 3–64 world-space `Vec3` vertices in either winding, without repeating the first point. Use a common Y aligned to 1/16 block. The polygon must be strictly convex after XZ quantization to 1/256 block and span at most 8 blocks per axis. For a sweep, take the convex hull of two consecutive footprints of the same convex child. Submit separate supports, elevations and disconnected contact intervals independently.

Call on the server thread with the same target map and depth limits as a surface stroke. Depth is absolute from the intact top. Edge noise stays inside the outline. The API accepts a full `VoxelCarveProfile` or just `ImpactEffects` for a clean cut. Invalid outlines return an empty result.

## Transverse tread imprints (1.3.0)

```java
var tread = VoxelTread.of(0.203375246, 0);
TerrainVoxelDamage.carveTreadStroke(serverLevel, start, end, 0.60f, 1f / 16, targets, rut, tread);
var next = tread.advance(start, end);
```

The pitch ranges from 1/8 to 1 block. The phase is the signed distance from the plate center in blocks. A tread stroke has square ends and leaves a one-voxel ridge between plates. Keep `next` per track for the following segment, or use `next.reversed()` to retrace the same path. Zero-length tread strokes do nothing. Use a continuous surface stroke to smear the ridges during a skid. The same authorization, profiles and segment limits apply. The pattern adds four bytes per segment per section.

## Surface styles and shared fields

Spheres, per-block spheres, cylinders, cones, surface strokes and fields all accept `VoxelCarveProfile`. The default surface is `STANDARD`. The `CLEAN` preset uses `STANDARD` with zero roughness, seed, scorch and heat, plus default impact feedback.

```java
var profile = VoxelCarveProfile.blast(0.55f, seed).withSurface(VoxelSurfaceStyle.BLOCKY);
var field = VoxelFieldCarve.fromVolume(footprint, 1.0f, 0.20f)
    .targets(rim)
    .assumeEmpty(confirmedCore)
    .origin(blastCenter)
    .build();
var result = TerrainVoxelDamage.carveField(serverLevel, field, profile);
```

- All six geometry entry points accept the same profile. Use `CLEAN` for a smooth reference, `STANDARD` for the original noise, `CHIPPED` for correlated chips or `BLOCKY` for world-aligned steps. Zero roughness leaves grouping active. Small bores retain the centerline.
- The volume includes the core and rim. Positive inset shrinks the cavity. Only targets may change. Optional, disjoint `assumeEmpty` blocks affect support only. The caller clears those blocks. Check `result.handled(pos)` for accepted targets including intentionally preserved ones.
- Alternatively use `VoxelFieldCarve.fromCorners(sampler)`. Return a signed margin in blocks, positive inside the cut. Subtract world coordinates before converting to float. Each unique node is sampled once, quantized in 1/64 block units and clamped to ±127.
- Use `VoxelMath.computeFieldDelta` for raw per-block deltas or `VoxelCarveCollector.enqueueField` for deferred processing against current world state. For precomputed spheres and cones use the `VoxelCarveOpMeta` constructors accepting the full profile to preserve the surface.
- Pruning uses frozen support after the raw cuts and initial collapses. Given the same target baseline, the client needs no neighboring section updates. Common support modes fit in the target index. Exceptional configurations use two extra bytes plus 32 bytes per necessary partial face. Initial tracking still uses snapshots.
- **Physically-based red-hot cooling (`voxel_carve-client.toml` → `heatCoolingTimeConstantSeconds`, default `4.0s`, `0.0` disables)**: each heat quad carries its own `(T0, 1/τ)` scaled by material thermal inertia (metal > masonry > wood > soil), feature scale, and cavity geometry, evaluated via the closed-form radiation + Newton-cooling Bernoulli solution with zero per-tick simulation or network overhead, automatic ghost-quad pruning on re-carving/block removal, and in-place same-face thermal superposition.

## Performance Benchmarks

Measured on Java 21 (`.\gradlew.bat --offline benchmark`, warmed up, `ThreadMXBean` exact allocation & Anvil GZip NBT):

| Metric | Measured Result |
| :--- | :--- |
| **Ray slice walk (16m intact wall, O(1) fast-path)** | `0.33 us/op` (zero internal allocation) |
| **Ray slice walk (4m damaged wall, K=13, 64 slices)** | `3.16 us/op` |
| **Single-block carve (`computeConeDelta`, rifle / APFSDS)** | `20.8 us` / `50.7 us` (`528 B` result mask) |
| **Single-block blast carve (`computeSphereDelta`, r=0.95m, rough=0.65)** | `96.1 us` (`528 B` result mask; 40-block HE shell ≈ `3.8 ms`) |
| **Floating pruner / inward recovery (1 step)** | `2.21 us/block` / `0.75 us/block` (40-block wave ≈ `0.03 ms/s`) |
| **`2×2×2` half-voxel collision & `16³` hole raycast** | `95 ns` (`0 B/op`) / `97 ns` (`0 B/op`) |
| **Client mesh build (outer cut cold / 2-tier soot)** | `2.40 us` (8 quads, `0 B` temp GC) / `5.56 us` (24 quads, `0 B` temp GC) |
| **Client interior walls (direct BLOCK format, rifle / blast)** | `1.73 us` (4 quads, `0 B` temp GC) / `57.9 us` (508 quads, `0 B` temp GC) |
| **Client heat overlay (`extractHeatQuads` 561 quads / blackbody color)** | `56.0 us` (1 flat `float[]`, `0` quad objects) / `16.7 ns` (`0 B/op`, frustum-culled) |
| **Heap footprint (1 block / 512-block chunk cap)** | `~640 B` / `~416 KB` (drops to `0 B` after default 30s + ~8s recovery) |
| **Chunk disk NBT (Anvil GZip, 50 / 512 blocks)** | `1.34 KB` (`27.4 B/blk`) / `9.42 KB` (`18.8 B/blk`) |
| **Network sync (1x 125mm APFSDS 3 blocks)** | `77 B` (**19.9×** smaller than raw `512 B/blk`) |
| **Network sync (1x 120mm HE 40-block shell)** | `199 B` (**102.9×** smaller than raw `20.5 KB`) |
| **Network sync (40-block world-clock recovery wave)** | `87 B/step` (**235.4×** smaller; full 8s heal ≈ `696 B` total) |

## License & Acknowledgements

`VoxelCarve` is licensed under **GNU LGPL 3.0** (see [LICENSE](LICENSE)).

- Inspired by the `16×16×16` sub-voxel terrain destruction concept pioneered in [TaCZ-Ballistic](https://github.com/b121918/TaCZ-Ballistic) (GPL-3.0). `VoxelCarve` is an independent clean-room pure-Java implementation with its own ray-slice traversal, bit-parallel strip mesher, deterministic op sync, `2×2×2` collision/lighting, world-clock progressive recovery, scorch/heat visuals, and async collector architecture.
- Mods under MIT, Apache-2.0, BSD, or other licenses may depend on or bundle `VoxelCarve` via standard NeoForge/Forge **Jar-in-Jar (JiJ)** without changing their own license, provided the bundled `voxel_carve` JAR remains an independent, replaceable sub-JAR (do not shadow/merge its classes into your mod JAR) and attribution with source link is included.
