# VoxelCarve — AGENTS.md

## Quick start

```powershell
# Client live testing (AutoJS + Rhino loaded automatically; optional Embeddium/Oculus jars in mods-client/)
.\gradlew.bat --offline runClient

# Unit tests (pure Java + Minecraft bootstrap, no server needed)
.\gradlew.bat --offline test

# Javadoc check (strict UTF-8 doclint)
.\gradlew.bat --offline javadoc

# GameTests (real headless NeoForge server, exits with code 0 when all pass)
.\gradlew.bat --offline runGameTestServer

# Performance benchmarks (CPU, allocation, chunk NBT/GZip, network packet bytes)
.\gradlew.bat --offline benchmark

# Publish locally for sister workspaces (Spark-Core / Machine-Max)
.\gradlew.bat --offline publishToMavenLocal
```

## Project facts

- **Branch layout**: one branch per loader (`1.21.1-neoforge`, Java 21; `1.20.1-forge`, Java 17 — current branch).
- **mod_id**: `voxel_carve` | **group**: `io.github.sweetzonzi` | **artifactId**: `voxel_carve-1.20.1-forge` (publishes `reobfJar` with `voxel_carve.refmap.json` and `MixinConfigs` manifest)
- **Pure Java, zero third-party runtime dependencies** (no Kotlin, no Bullet).
- **License**: GNU LGPL 3.0 (`META-INF/LICENSE` bundled in JAR; safe for MIT/other mods to embed via NeoForge `jarJar` as an independent replaceable sub-JAR).

## Architecture

```
io.github.sweetzonzi.voxel_carve/
├── VoxelCarve.java              # @Mod entrypoint (SimpleChannel, Configs, Events)
├── api/                         # Public main-thread API & pure thread-safe math facade
│   ├── TerrainVoxelDamage.java  # Main-thread carve / query / slice-walk entrypoint
│   ├── VoxelCarveProfile.java   # Roughness, seed, scorch (0..1), heat (0..1), 4+4-bit styleByte
│   ├── VoxelCarveResult.java
│   ├── VoxelRaySlice.java / VoxelSliceVisitor.java / VoxelBlockProvider.java
│   ├── VoxelMath.java           # Stateless, thread-safe math & DDA kernel (zero Level dependency)
│   └── async/                   # Engine-agnostic multi-threading bridge
│       ├── VoxelCarveCollector.java   # Lock-free enqueue (primitives or precomputed deltaMask) + drainPending + section snapshots
│       ├── VoxelCarveOpMeta.java      # Deterministic sync op metadata for precomputed deltas
│       ├── VoxelDamageListener.java   # Dirty section callbacks (server damage, server/client 2x2x2 collision)
│       └── ThreadVoxelOverlay.java    # Optional worker-thread Read-Your-Own-Writes overlay
├── config/                      # VoxelCarveServerConfig (SERVER, default 600t delay / 20t step) & VoxelCarveClientConfig (CLIENT)
├── core/                        # Bit math, solid mask cache, 2x2x2 collision, floating pruner, inward recovery grower, ChunkDataEvent NBT persistence, level manager
├── network/                     # VoxelCarveNetwork (SimpleChannel), SectionVoxelDamagePayload (RLE snapshot + 4-bit scorch) & SectionVoxelOpsPayload (deterministic ops + 2B RecoverGrow)
├── client/                      # VoxelDamageBakedModel, VoxelDamageMeshBuilder (scorch + 2-tier rim), VoxelDeferredHeatRenderer + VoxelHeatFieldStore (default screen-space deferred heat, 16384 blocks), VoxelHeatOverlayRenderer (legacy fallback)
├── mixin/                       # Arrow hole (@Redirect), Level clipWithInteractionOverride, ClipContext mode, BlockStateBase 2x2x2 collision/light, ServerLevel state change, client/LevelRendererHeatMixin (Oculus/Iris opaqueDepth & final pass)
└── gametest/                    # Excluded from release JAR (empty_platform.snbt in data/voxel_carve/gameteststructures/)
```

## Key invariants

- **Never block worldgen threads**: `LevelVoxelDamageManager.onBlockStateChanged` must check `!mgr.hasAnyDamagedBlocks() || !level.getServer().isSameThread()` and `getLoadedChunk` must use non-blocking `getChunkNow`.
- **World-clock quantized recovery**: `tickRecovery()` runs only on `level.getGameTime() % stepTicks == 0`, O(1) skips chunks where `now < chunkDamage.earliestRecoverAt`, defers individual blocks when expanding `2×2×2` collision would trap an alive non-spectator entity, and batches all growing blocks in each Section into a single 2-byte/block `RecoverGrow` op.
- **Heat overlay render stage**: `VoxelHeatOverlayRenderer` must run at `AFTER_BLOCK_ENTITIES` (after `LevelRenderer` pushes `frustumMatrix` onto `RenderSystem.getModelViewStack()`), never `AFTER_SOLID_BLOCKS`.
