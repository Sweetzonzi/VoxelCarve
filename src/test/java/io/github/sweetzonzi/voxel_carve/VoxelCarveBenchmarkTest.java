package io.github.sweetzonzi.voxel_carve;

import com.mojang.blaze3d.platform.NativeImage;
import com.sun.management.ThreadMXBean;
import io.github.sweetzonzi.voxel_carve.api.VoxelBlockProvider;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
import io.github.sweetzonzi.voxel_carve.api.VoxelTread;
import io.github.sweetzonzi.voxel_carve.api.async.ThreadVoxelOverlay;
import io.github.sweetzonzi.voxel_carve.client.VoxelDamageMeshBuilder;
import io.github.sweetzonzi.voxel_carve.client.VoxelHeatOverlayRenderer;
import io.github.sweetzonzi.voxel_carve.core.BlockVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.ChunkVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelBlockClipper;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelFloatingPruner;
import io.github.sweetzonzi.voxel_carve.core.VoxelHalfCollision;
import io.github.sweetzonzi.voxel_carve.core.VoxelRecoveryGrower;
import io.github.sweetzonzi.voxel_carve.core.VoxelSliceWalker;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelDamagePayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VoxelCarve 性能基准测试（CPU 耗时、每调用堆分配、内存占用、区块 NBT/GZip 磁盘体积与网络包尺寸）。
 * <p>
 * 常规 {@code test} 排除 {@code benchmark} 标签；通过 {@code .\gradlew.bat --offline benchmark} 单独运行。
 */
@Tag("benchmark")
class VoxelCarveBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
        (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static volatile long blackhole = 0;

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class BenchSprite extends TextureAtlasSprite {
        BenchSprite(ResourceLocation loc, SpriteContents contents) {
            super(loc, contents, 16, 16, 0, 0);
        }
    }

    private static long allocatedBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    private static void bench(String label, int warmup, int iters, Runnable op) {
        for (int i = 0; i < warmup; i++) op.run();
        long allocBefore = allocatedBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) op.run();
        long elapsedNs = System.nanoTime() - t0;
        long allocBytes = Math.max(0L, allocatedBytes() - allocBefore);
        double nsPerOp = (double) elapsedNs / iters;
        double bytesPerOp = (double) allocBytes / iters;
        System.out.printf("  %-52s | %9.1f ns/op | %8.2f us/op | %7.0f B/op%n",
            label, nsPerOp, nsPerOp / 1000.0, bytesPerOp);
    }

    @Test
    void runFullPerformanceSuite() throws Exception {
        BlockState stone = Blocks.STONE.defaultBlockState();
        VoxelSolidMaskCache.Entry fullEntry = VoxelSolidMaskCache.get(stone);
        long[] fullSolid = fullEntry.mask;

        // 准备典型微体素损伤样本
        long[] rifleHole = VoxelCarveMath.computeConeDelta(
            BlockPos.ZERO, fullSolid, null, null,
            new Vec3(0.5, 0.5, 0.0), new Vec3(0.5, 0.5, 1.0),
            0.06f, 0.08f, VoxelCarveProfile.rough(0.30f, 101)
        );
        long[] apfsdsHole = VoxelCarveMath.computeConeDelta(
            BlockPos.ZERO, fullSolid, null, null,
            new Vec3(0.5, 0.5, 0.0), new Vec3(0.5, 0.5, 1.0),
            0.12f, 0.20f, VoxelCarveProfile.rough(0.35f, 202).withScorch(0.35f).withHeat(0.80f)
        );
        long[] blastCavity = VoxelCarveMath.computeSphereDelta(
            BlockPos.ZERO, fullSolid, null, null,
            new Vec3(0.5, 0.5, 1.25), 0.95f, VoxelCarveProfile.blast(0.65f, 303)
        );
        assertNotNull(rifleHole);
        assertNotNull(apfsdsHole);
        assertNotNull(blastCavity);

        System.out.println("\n================ VOXELCARVE PERFORMANCE BENCHMARK ================");
        System.out.println("\n[1] CPU Time & Per-Call Heap Allocation (warmed up)");
        System.out.printf("  %-52s | %15s | %14s | %12s%n", "Operation", "ns/op", "us/op", "alloc B/op");
        System.out.println("  " + "-".repeat(102));
        var stroke = VoxelCarveMath.surfaceStroke(new Vec3(0, 1, .5), new Vec3(1, 1, .5), .35f, .125f);
        bench("Surface stroke (1 m, 0.35 m x 0.125 m)", 10_000, 100_000, () ->
            blackhole += VoxelBitMath.countBits(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, fullSolid, null, stroke)));
        var rut = VoxelCarveProfile.rough(.75f, 0).withScorch(4f / 15).withImpactEffects(VoxelCarveProfile.ImpactEffects.NONE);
        bench("Surface stroke (STANDARD, roughness 0.75)", 10_000, 100_000, () ->
            blackhole += VoxelBitMath.countBits(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, fullSolid, null, stroke, rut)));
        var start = new Vec3(0, 1, .5);
        var end = new Vec3(1, 1, .5);
        var band = VoxelCarveMath.surfaceStroke(start, end, .625f, .0625f);
        var tread = VoxelCarveMath.surfaceStroke(start, end, .625f, .0625f, VoxelTread.of(.203375246, 0));
        bench("Continuous band (1 m, 0.625 m x 1/16 m)", 10_000, 100_000, () ->
            blackhole += VoxelBitMath.countBits(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, fullSolid, null, band, rut)));
        bench("Tread stroke (1 m, 0.625 m x 1/16 m)", 10_000, 100_000, () ->
            blackhole += VoxelBitMath.countBits(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, fullSolid, null, tread, rut)));

        // 1A. 射线切片遍历（无损快路径 vs 受损块）
        VoxelBlockProvider intactWall = new VoxelBlockProvider() {
            @Override public BlockState getSolidBlockState(int bx, int by, int bz) {
                return (bx >= 0 && bx < 16 && by == 0 && bz == 0) ? stone : null;
            }
            @Override public long[] getOriginalSolidMask(BlockState s) { return fullSolid; }
            @Override public boolean isFullSolidCube(BlockState s) { return true; }
            @Override public boolean hasHoleDamage(int bx, int by, int bz) { return false; }
            @Override public boolean isHoleBitSet(int bx, int by, int bz, int localIndex) { return false; }
        };
        VoxelBlockProvider damagedWall = new VoxelBlockProvider() {
            @Override public BlockState getSolidBlockState(int bx, int by, int bz) {
                return (bx >= 0 && bx < 4 && by == 0 && bz == 0) ? stone : null;
            }
            @Override public long[] getOriginalSolidMask(BlockState s) { return fullSolid; }
            @Override public boolean isFullSolidCube(BlockState s) { return true; }
            @Override public boolean hasHoleDamage(int bx, int by, int bz) { return bx >= 0 && bx < 4; }
            @Override public boolean isHoleBitSet(int bx, int by, int bz, int localIndex) {
                return VoxelBitMath.isBitSet(apfsdsHole, localIndex);
            }
        };

        Vec3 ray16Start = new Vec3(-0.5, 0.5, 0.5);
        Vec3 ray16End = new Vec3(16.5, 0.5, 0.5);
        Vec3 ray4Start = new Vec3(-0.5, 0.5, 0.5);
        Vec3 ray4End = new Vec3(4.5, 0.5, 0.5);

        bench("walkSolidSlices: 16m intact wall (O(1) jump, K=1)", 5000, 50000, () -> {
            int[] c = {0};
            VoxelSliceWalker.walk(intactWall, ray16Start, ray16End, 0f, s -> { c[0] += s.solidVoxelCount(); return true; });
            blackhole ^= c[0];
        });
        bench("walkSolidSlices: 4m intact wall (O(1) jump, K=13)", 5000, 50000, () -> {
            int[] c = {0};
            VoxelSliceWalker.walk(intactWall, ray4Start, ray4End, 0.13f, s -> { c[0] += s.solidVoxelCount(); return true; });
            blackhole ^= c[0];
        });
        bench("walkSolidSlices: 4m damaged wall (K=13, 64 slices)", 2000, 20000, () -> {
            int[] c = {0};
            VoxelSliceWalker.walk(damagedWall, ray4Start, ray4End, 0.13f, s -> { c[0] += s.solidVoxelCount(); return true; });
            blackhole ^= c[0];
        });

        // 1B. 几何雕刻计算
        VoxelCarveProfile rifleProf = VoxelCarveProfile.rough(0.30f, 101);
        VoxelCarveProfile apProf = VoxelCarveProfile.rough(0.35f, 202);
        VoxelCarveProfile blastProf = VoxelCarveProfile.blast(0.65f, 303);
        Vec3 cStart = new Vec3(0.5, 0.5, 0.0);
        Vec3 cEnd = new Vec3(0.5, 0.5, 1.0);
        Vec3 spCenter = new Vec3(0.5, 0.5, 1.25);

        bench("computeConeDelta: 1 block rifle (r=0.07, rough=0.3)", 2000, 20000, () -> {
            long[] d = VoxelCarveMath.computeConeDelta(BlockPos.ZERO, fullSolid, null, null, cStart, cEnd, 0.06f, 0.08f, rifleProf);
            blackhole ^= d[0];
        });
        bench("computeConeDelta: 1 block APFSDS (r=0.12->0.20)", 2000, 10000, () -> {
            long[] d = VoxelCarveMath.computeConeDelta(BlockPos.ZERO, fullSolid, null, null, cStart, cEnd, 0.12f, 0.20f, apProf);
            blackhole ^= d[0];
        });
        bench("computeSphereDelta: 1 block blast shell (r=0.95)", 1000, 5000, () -> {
            long[] d = VoxelCarveMath.computeSphereDelta(BlockPos.ZERO, fullSolid, null, null, spCenter, 0.95f, blastProf);
            blackhole ^= d[0];
        });

        // 1C. 悬空剪枝 / 向心生长 / 半格碰撞 / 16^3 射线求交
        VoxelFloatingPruner.NeighborSupportProvider backSupport = dir -> dir == 4 ? VoxelBitMath.FULL_BLOCK_MASK : null;
        bench("VoxelFloatingPruner.computePruneDelta (supported)", 2000, 20000, () -> {
            long[] p = VoxelFloatingPruner.computePruneDelta(fullSolid, blastCavity, backSupport);
            blackhole ^= (p != null ? p[0] : 0L);
        });
        bench("VoxelRecoveryGrower.computeGrow (1 step inward)", 2000, 30000, () -> {
            var g = VoxelRecoveryGrower.computeGrow(fullSolid, blastCavity, backSupport, 1);
            blackhole ^= g.healedVoxels();
        });
        bench("VoxelHalfCollision.computeEffectiveHalfMask", 10000, 200000, () -> {
            blackhole ^= VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, blastCavity, 0.20f);
        });
        Vec3 clipPassStart = new Vec3(0.5, 0.5, -0.5);
        Vec3 clipPassEnd = new Vec3(0.5, 0.5, 1.5);
        Vec3 clipWallEnd = new Vec3(0.95, 0.5, 0.8);
        bench("VoxelBlockClipper.clipSingleMask (pass thru hole)", 5000, 100000, () -> {
            var hit = VoxelBlockClipper.clipSingleMask(clipPassStart, clipPassEnd, BlockPos.ZERO, fullSolid, apfsdsHole);
            blackhole ^= (hit == null ? 1 : 0);
        });
        bench("VoxelBlockClipper.clipSingleMask (hit cavity wall)", 5000, 100000, () -> {
            var hit = VoxelBlockClipper.clipSingleMask(clipPassStart, clipWallEnd, BlockPos.ZERO, fullSolid, apfsdsHole);
            blackhole ^= (hit != null ? 1 : 0);
        });

        // 1D. 客户端网格生成（洁净重写后的 16-bit 行位图条带 + 直写 DefaultVertexFormat.BLOCK）
        @SuppressWarnings("removal")
        ResourceLocation dummyLoc = new ResourceLocation(VoxelCarve.MOD_ID, "bench_stone");
        NativeImage img = new NativeImage(16, 16, false);
        SpriteContents contents = new SpriteContents(dummyLoc, new FrameSize(16, 16), img, AnimationMetadataSection.EMPTY);
        TextureAtlasSprite stubSprite = new BenchSprite(dummyLoc, contents);
        BakedQuad southFaceQuad = makeFullSouthFaceQuad(stubSprite);
        List<BakedQuad> quadOut = new ArrayList<>(64);

        bench("MeshBuilder.cutOuterQuad (APFSDS, scorch=0)", 2000, 20000, () -> {
            quadOut.clear();
            VoxelDamageMeshBuilder.cutOuterQuad(southFaceQuad, apfsdsHole, quadOut, 0f);
            blackhole ^= quadOut.size();
        });
        bench("MeshBuilder.cutOuterQuad (APFSDS, 2-tier soot)", 2000, 20000, () -> {
            quadOut.clear();
            VoxelDamageMeshBuilder.cutOuterQuad(southFaceQuad, apfsdsHole, quadOut, 0.85f);
            blackhole ^= quadOut.size();
        });
        bench("MeshBuilder.buildInteriorWalls (direct, rifle)", 2000, 20000, () -> {
            quadOut.clear();
            VoxelDamageMeshBuilder.buildInteriorWalls(fullSolid, rifleHole, stubSprite, -1, quadOut, 0f);
            blackhole ^= quadOut.size();
        });
        bench("MeshBuilder.buildInteriorWalls (direct, blast)", 1000, 10000, () -> {
            quadOut.clear();
            VoxelDamageMeshBuilder.buildInteriorWalls(fullSolid, blastCavity, stubSprite, -1, quadOut, 0.85f);
            blackhole ^= quadOut.size();
        });
        bench("MeshBuilder.extractHeatQuads (blast walls + rim)", 2000, 20000, () -> {
            float[] hq = VoxelDamageMeshBuilder.extractHeatQuads(fullSolid, blastCavity, blastCavity, 0x3F);
            blackhole ^= hq.length;
        });
        bench("HeatRenderer.sampleBlackbodyArgb (0-alloc)", 10000, 200000, () -> {
            blackhole ^= VoxelHeatOverlayRenderer.sampleBlackbodyArgb(0.62f);
        });

        quadOut.clear();
        VoxelDamageMeshBuilder.cutOuterQuad(southFaceQuad, apfsdsHole, quadOut, 0f);
        int apOuterColdQuads = quadOut.size();
        quadOut.clear();
        VoxelDamageMeshBuilder.cutOuterQuad(southFaceQuad, apfsdsHole, quadOut, 0.85f);
        int apOuterSootQuads = quadOut.size();
        quadOut.clear();
        VoxelDamageMeshBuilder.buildInteriorWalls(fullSolid, blastCavity, stubSprite, -1, quadOut, 0.85f);
        int blastInnerQuads = quadOut.size();
        int blastHeatQuads = VoxelDamageMeshBuilder.extractHeatQuads(fullSolid, blastCavity, blastCavity, 0x3F).length
            / VoxelHeatOverlayRenderer.FLOATS_PER_QUAD;
        quadOut.clear();
        VoxelDamageMeshBuilder.buildInteriorWalls(fullSolid, rifleHole, stubSprite, -1, quadOut, 0f);
        int rifleInnerQuads = quadOut.size();
        contents.close();

        System.out.printf("  Mesh quad counts: rifleInner=%d, apOuterCold=%d, apOuterSoot=%d, blastInner=%d, blastHeat=%d%n",
            rifleInnerQuads, apOuterColdQuads, apOuterSootQuads, blastInnerQuads, blastHeatQuads);

        // 2. 堆内存占用实测
        System.out.println("\n[2] Heap Memory Footprint (measured via ThreadMXBean allocation)");
        long a0 = allocatedBytes();
        BlockVoxelDamage[] dmgArr = new BlockVoxelDamage[1000];
        for (int i = 0; i < 1000; i++) dmgArr[i] = new BlockVoxelDamage();
        long perBlockBytes = (allocatedBytes() - a0) / 1000;
        blackhole ^= dmgArr[999].hashCode();

        long a1 = allocatedBytes();
        ChunkVoxelDamage chunk512 = buildSampleChunk(512, rifleHole, apfsdsHole, blastCavity);
        long chunk512Mem = allocatedBytes() - a1;
        blackhole ^= chunk512.entries.size();

        long a2 = allocatedBytes();
        ThreadVoxelOverlay overlay = new ThreadVoxelOverlay();
        for (int i = 0; i < 40; i++) {
            overlay.accumulatePending(i & 15, (i >> 4) & 15, 0, apfsdsHole);
        }
        long overlay40Mem = allocatedBytes() - a2;
        blackhole ^= (overlay.hasHoleDamage(0, 0, 0) ? 1 : 0);

        System.out.printf("  Single BlockVoxelDamage (incl. long[64])      : ~%d B%n", perBlockBytes);
        System.out.printf("  ChunkVoxelDamage (512 blocks, max cap)        : ~%.1f KB (%.0f B/block incl. map)%n",
            chunk512Mem / 1024.0, chunk512Mem / 512.0);
        System.out.printf("  ThreadVoxelOverlay (40 pending blocks)        : ~%.1f KB%n", overlay40Mem / 1024.0);

        // 3. 区块 NBT 磁盘存储开销（未压缩 vs GZip 模拟 .mca Anvil 压缩）
        System.out.println("\n[3] Chunk NBT Storage Overhead (ChunkVoxelDamage.CODEC -> raw NBT & Anvil GZip)");
        System.out.printf("  %-34s | %12s | %12s | %12s%n", "Scenario", "Raw NBT", "GZip (.mca)", "GZip B/blk");
        System.out.println("  " + "-".repeat(78));
        for (int count : new int[]{10, 50, 100, 512}) {
            ChunkVoxelDamage chunk = buildSampleChunk(count, rifleHole, apfsdsHole, blastCavity);
            net.minecraft.nbt.Tag encoded = ChunkVoxelDamage.CODEC.encodeStart(NbtOps.INSTANCE, chunk)
                .getOrThrow(false, msg -> { throw new IllegalStateException(msg); });
            CompoundTag wrapper = new CompoundTag();
            wrapper.put("chunk_voxel_damage", encoded);

            ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
            NbtIo.write(wrapper, new DataOutputStream(rawOut));
            byte[] rawBytes = rawOut.toByteArray();

            ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
            NbtIo.writeCompressed(wrapper, gzOut);
            byte[] gzBytes = gzOut.toByteArray();

            System.out.printf("  %-34s | %9.2f KB | %9.2f KB | %9.1f B%n",
                count + " damaged blocks in 1 chunk",
                rawBytes.length / 1024.0,
                gzBytes.length / 1024.0,
                (double) gzBytes.length / count);
        }

        // 4. 网络同步流量 / 包尺寸对比
        System.out.println("\n[4] Network Sync Packet Sizes (exact FriendlyByteBuf encoded bytes)");
        System.out.printf("  %-44s | %10s | %12s | %10s%n", "Packet Scenario", "Encoded B", "Raw 512B/blk", "Savings");
        System.out.println("  " + "-".repeat(86));

        reportOpPacket("1x Rifle hit (1 block ConeCarve)",
            new SectionVoxelOpsPayload(SectionPos.of(0, 4, 0), List.of(
                new SectionVoxelOpsPayload.Op.ConeCarve(0.5, 64.5, 0.0, 0.5, 64.5, 1.0, 0.06f, 0.08f, 0.30f, 101, new short[]{42}, (byte) 0)
            )), 1);

        reportOpPacket("1x 125mm APFSDS through 3-block wall",
            new SectionVoxelOpsPayload(SectionPos.of(0, 4, 0), List.of(
                new SectionVoxelOpsPayload.Op.ConeCarve(0.5, 64.5, 0.0, 0.5, 64.5, 3.0, 0.12f, 0.22f, 0.35f, 202,
                    new short[]{10, 266, 522}, VoxelCarveProfile.rough(0.35f, 202).withScorch(0.35f).withHeat(0.80f).packStyleByte())
            )), 3);

        short[] idx40 = new short[40];
        short[] rad40 = new short[40];
        for (int i = 0; i < 40; i++) {
            idx40[i] = (short) (i * 19);
            rad40[i] = VoxelBitMath.quantizeRadius(1.2f + (i % 7) * 0.15f);
        }
        int heOpsBytes = reportOpPacket("1x 120mm HE blast shell (40 blocks)",
            new SectionVoxelOpsPayload(SectionPos.of(0, 4, 0), List.of(
                new SectionVoxelOpsPayload.Op.PerBlockSphere(8.5, 65.5, 8.5, 0.65f, 303, idx40, rad40, VoxelCarveProfile.blast(0.65f, 303).packStyleByte())
            )), 40);

        List<SectionVoxelDamagePayload.BlockEntry> snap40 = new ArrayList<>(40);
        for (int i = 0; i < 40; i++) {
            long[] m = (i % 3 == 0) ? blastCavity : ((i % 3 == 1) ? apfsdsHole : rifleHole);
            snap40.add(new SectionVoxelDamagePayload.BlockEntry(idx40[i], m, 12));
        }
        FriendlyByteBuf snapBuf = new FriendlyByteBuf(Unpooled.buffer());
        new SectionVoxelDamagePayload(SectionPos.of(0, 4, 0), snap40).encode(snapBuf);
        int snap40Bytes = snapBuf.readableBytes();
        System.out.printf("  %-44s | %8d B | %10d B | %9.1fx%n",
            "Chunk-load RLE snapshot (40 mixed blocks)", snap40Bytes, 40 * 512, (40.0 * 512.0) / snap40Bytes);

        int recover40Bytes = reportOpPacket("World-clock RecoverGrow (40 blocks, 1 step)",
            new SectionVoxelOpsPayload(SectionPos.of(0, 4, 0), List.of(
                new SectionVoxelOpsPayload.Op.RecoverGrow(idx40, (byte) 1)
            )), 40);

        int clear10Bytes = reportOpPacket("ClearBlocks (10 collapsed blocks)",
            new SectionVoxelOpsPayload(SectionPos.of(0, 4, 0), List.of(
                new SectionVoxelOpsPayload.Op.ClearBlocks(new short[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
            )), 10);

        System.out.printf("  Full 8-step recovery total (40 blocks, 8s)   : ~%d B total (~%d B/s)%n",
            recover40Bytes * 8, recover40Bytes);
        System.out.printf("  Sanity: heOps=%d B, snap40=%d B, clear10=%d B, blackhole=%d%n",
            heOpsBytes, snap40Bytes, clear10Bytes, blackhole);
        System.out.println("==================================================================\n");

        assertTrue(heOpsBytes < 250);
        assertTrue(recover40Bytes < 110);
    }

    private static int reportOpPacket(String label, SectionVoxelOpsPayload payload, int blocks) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        payload.encode(buf);
        int bytes = buf.readableBytes();
        int raw = blocks * 512;
        System.out.printf("  %-44s | %8d B | %10d B | %9.1fx%n", label, bytes, raw, (double) raw / bytes);
        return bytes;
    }

    private static ChunkVoxelDamage buildSampleChunk(int count, long[] m0, long[] m1, long[] m2) {
        ChunkVoxelDamage chunk = new ChunkVoxelDamage();
        for (int i = 0; i < count; i++) {
            long[] base = (i % 3 == 0) ? m0 : ((i % 3 == 1) ? m1 : m2);
            long[] copy = base.clone();
            // 轻微扰动避免 GZip 把所有条目压成同一字节序列而失真
            copy[i & 31] ^= (1L << (i & 63));
            BlockVoxelDamage dmg = new BlockVoxelDamage(copy, VoxelBitMath.countBits(copy), 1, 600L + i, -1, i % 16);
            chunk.entries.put(BlockPos.asLong(i & 15, 64 + ((i >> 4) & 31), (i >> 9) & 15), dmg);
        }
        chunk.recomputeEarliestRecoverAt();
        return chunk;
    }

    private static BakedQuad makeFullSouthFaceQuad(TextureAtlasSprite sprite) {
        // SOUTH (+Z) 满面 Quad：v0=(0,1,1), v1=(0,0,1), v2=(1,0,1), v3=(1,1,1)
        int[] v = new int[32];
        float[][] pts = {{0f, 1f, 1f, 0f, 0f}, {0f, 0f, 1f, 0f, 1f}, {1f, 0f, 1f, 1f, 1f}, {1f, 1f, 1f, 1f, 0f}};
        for (int i = 0; i < 4; i++) {
            int off = i * 8;
            v[off] = Float.floatToRawIntBits(pts[i][0]);
            v[off + 1] = Float.floatToRawIntBits(pts[i][1]);
            v[off + 2] = Float.floatToRawIntBits(pts[i][2]);
            v[off + 3] = 0xFFFFFFFF;
            v[off + 4] = Float.floatToRawIntBits(sprite.getU(pts[i][3] * 16.0));
            v[off + 5] = Float.floatToRawIntBits(sprite.getV(pts[i][4] * 16.0));
            v[off + 6] = 0;
            v[off + 7] = 127 << 16;
        }
        return new BakedQuad(v, -1, Direction.SOUTH, sprite, true, true);
    }
}
