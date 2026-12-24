# VoxelCarve

A lightweight, pure-Java 16×16×16 sub-voxel terrain destruction library for Minecraft (`1.21.1` NeoForge).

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
  - Zero-rebake 60fps additive blackbody cooling glow (`heat`) + cooling smoke wisps.
  - World-clock quantized 6-neighbor inward progressive recovery (default: 30s idle delay, 1 layer/sec growth with entity-blocking safety deferral).

## Maven Coordinates

```gradle
repositories {
    maven { url = 'https://maven.sighs.cc/repository/maven-releases/' }
}

dependencies {
    implementation 'io.github.sweetzonzi:voxel_carve-1.21.1-neoforge:1.0.0'
    // Optional: bundle via NeoForge Jar-in-Jar (keeps independent JAR boundary for LGPL-3.0 compliance)
    jarJar 'io.github.sweetzonzi:voxel_carve-1.21.1-neoforge:1.0.0'
}
```

## Performance Benchmarks

Measured on Java 21 (`.\gradlew.bat --offline benchmark`, warmed up, `ThreadMXBean` exact allocation & Anvil GZip NBT):

| Metric | Measured Result |
| :--- | :--- |
| **Ray slice walk (16m intact wall, O(1) fast-path)** | `0.31 us/op` (zero internal allocation) |
| **Ray slice walk (4m damaged wall, K=13, 64 slices)** | `7.05 us/op` |
| **Single-block carve (`computeConeDelta`, rifle / APFSDS)** | `20.9 us` / `50.3 us` (`528 B` result mask) |
| **Single-block blast carve (`computeSphereDelta`, r=0.95m, rough=0.65)** | `93.9 us` (`528 B` result mask; 40-block HE shell ≈ `3.8 ms`) |
| **Floating pruner / inward recovery (1 step)** | `2.94 us/block` / `0.68 us/block` (40-block wave ≈ `0.027 ms/s`) |
| **`2×2×2` half-voxel collision & `16³` hole raycast** | `88 ns` (`0 B/op`) / `91 ns` (`0 B/op`) |
| **Client mesh build (outer cut cold / 2-tier soot)** | `2.40 us` (8 quads, `0 B` temp GC) / `5.56 us` (24 quads, `0 B` temp GC) |
| **Client interior walls (direct BLOCK format, rifle / blast)** | `1.73 us` (4 quads, `0 B` temp GC) / `57.9 us` (508 quads, `0 B` temp GC) |
| **Client heat overlay (`extractHeatQuads` 561 quads / blackbody color)** | `56.0 us` (1 flat `float[]`, `0` quad objects) / `16.7 ns` (`0 B/op`, frustum-culled) |
| **Heap footprint (1 block / 512-block chunk cap)** | `~640 B` / `~416 KB` (drops to `0 B` after default 30s + ~8s recovery) |
| **Chunk disk NBT (Anvil GZip, 50 / 512 blocks)** | `1.34 KB` (`27.4 B/blk`) / `9.42 KB` (`18.8 B/blk`) |
| **Network sync (1x 125mm APFSDS 3 blocks)** | `77 B` (**19.9×** smaller than raw `512 B/blk`) |
| **Network sync (1x 120mm HE 40-block shell)** | `199 B` (**102.9×** smaller than raw `20.5 KB`) |
| **Network sync (40-block world-clock recovery wave)** | `87 B/step` (**235.4×** smaller; full 8s heal ≈ `696 B` total) |

## License

`VoxelCarve` is licensed under **GNU LGPL 3.0** (see [LICENSE](LICENSE)).

- Clean-room pure-Java implementation inspired by community sub-voxel terrain destruction concepts.
- Mods under MIT, Apache-2.0, BSD, or other licenses may depend on or bundle `VoxelCarve` via standard NeoForge/Forge **Jar-in-Jar (JiJ)** without changing their own license, provided the bundled `voxel_carve` JAR remains an independent, replaceable sub-JAR (do not shadow/merge its classes into your mod JAR) and attribution with source link is included.
