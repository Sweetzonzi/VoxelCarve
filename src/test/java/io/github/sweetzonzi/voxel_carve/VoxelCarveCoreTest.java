package io.github.sweetzonzi.voxel_carve;

import io.github.sweetzonzi.voxel_carve.api.VoxelBlockProvider;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
import io.github.sweetzonzi.voxel_carve.api.async.ThreadVoxelOverlay;
import io.github.sweetzonzi.voxel_carve.client.VoxelDamageMeshBuilder;
import io.github.sweetzonzi.voxel_carve.client.VoxelHeatOverlayRenderer;
import io.github.sweetzonzi.voxel_carve.core.BlockVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.ChunkVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.PistonDamageTransfer;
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
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GrassBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RedStoneOreBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VoxelCarve 核心算法单元测试（纯 JVM，无需启动世界）。
 */
class VoxelCarveCoreTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class InMemoryGrid implements VoxelBlockProvider {
        final Map<Long, BlockState> blocks = new HashMap<>();
        final Map<Long, BlockVoxelDamage> damages = new HashMap<>();

        void setBlock(int bx, int by, int bz, BlockState state) {
            blocks.put(BlockPos.asLong(bx, by, bz), state);
        }

        int carveCone(Vec3 start, Vec3 end, float startR, float endR, VoxelCarveProfile profile) {
            int[] total = {0};
            VoxelCarveMath.forEachBlockInCone(start, end, startR, endR, profile, (bx, by, bz) -> {
                long key = BlockPos.asLong(bx, by, bz);
                BlockState st = blocks.get(key);
                if (st == null) return;
                long[] solid = VoxelSolidMaskCache.getMask(st);
                BlockVoxelDamage existing = damages.get(key);
                long[] delta = VoxelCarveMath.computeConeDelta(
                    new BlockPos(bx, by, bz),
                    solid,
                    existing != null ? existing.carvedMask : null,
                    null,
                    start, end, startR, endR, profile
                );
                if (delta != null) {
                    BlockVoxelDamage dmg = damages.computeIfAbsent(key, k -> new BlockVoxelDamage());
                    total[0] += dmg.mergeCarvedMask(delta, solid);
                }
            });
            return total[0];
        }

        int carveSphere(Vec3 center, float radius, VoxelCarveProfile profile) {
            int[] total = {0};
            VoxelCarveMath.forEachBlockInSphere(center, radius, profile, (bx, by, bz) -> {
                long key = BlockPos.asLong(bx, by, bz);
                BlockState st = blocks.get(key);
                if (st == null) return;
                long[] solid = VoxelSolidMaskCache.getMask(st);
                BlockVoxelDamage existing = damages.get(key);
                long[] delta = VoxelCarveMath.computeSphereDelta(
                    new BlockPos(bx, by, bz),
                    solid,
                    existing != null ? existing.carvedMask : null,
                    null,
                    center, radius, profile
                );
                if (delta != null) {
                    BlockVoxelDamage dmg = damages.computeIfAbsent(key, k -> new BlockVoxelDamage());
                    total[0] += dmg.mergeCarvedMask(delta, solid);
                }
            });
            return total[0];
        }

        double integrateEffectiveThickness(Vec3 start, Vec3 end, float probeRadius) {
            double[] sum = {0.0};
            VoxelSliceWalker.walk(this, start, end, probeRadius, slice -> {
                sum[0] += slice.thickness() * slice.solidFillRatio();
                return true;
            });
            return sum[0];
        }

        @Override
        public BlockState getSolidBlockState(int bx, int by, int bz) {
            return blocks.get(BlockPos.asLong(bx, by, bz));
        }

        @Override
        public long[] getOriginalSolidMask(BlockState state) {
            return VoxelSolidMaskCache.getMask(state);
        }

        @Override
        public boolean isFullSolidCube(BlockState state) {
            return VoxelSolidMaskCache.isFullCube(state);
        }

        @Override
        public boolean hasHoleDamage(int bx, int by, int bz) {
            return damages.containsKey(BlockPos.asLong(bx, by, bz));
        }

        @Override
        public boolean isHoleBitSet(int bx, int by, int bz, int localIndex) {
            BlockVoxelDamage dmg = damages.get(BlockPos.asLong(bx, by, bz));
            return dmg != null && VoxelBitMath.isBitSet(dmg.carvedMask, localIndex);
        }
    }

    @Test
    void isotropyHoldsForAxisAlignedAndDiagonalRays() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        double straight = grid.integrateEffectiveThickness(new Vec3(-1.0, 0.5, 0.5), new Vec3(2.0, 0.5, 0.5), 0f);
        assertEquals(1.0, straight, 1e-4);

        double diagonal = grid.integrateEffectiveThickness(new Vec3(-0.5, -0.5, 0.5), new Vec3(1.5, 1.5, 0.5), 0f);
        assertEquals(Math.sqrt(2.0), diagonal, 0.08);
    }

    @Test
    void smallPinholeReducesLargeShellEnergyConsumptionAcrossSameDepth() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        Vec3 start = new Vec3(-0.5, 0.53125, 0.53125);
        Vec3 end = new Vec3(1.5, 0.53125, 0.53125);

        float bigShellRadius = 0.13f;
        assertEquals(13, VoxelSliceWalker.footprintCountForRadius(bigShellRadius));
        assertEquals(1.0, grid.integrateEffectiveThickness(start, end, bigShellRadius), 1e-3);

        int carvedByRifle = grid.carveCone(start, end, 0.01f, 0.01f, VoxelCarveProfile.CLEAN);
        assertEquals(16, carvedByRifle);
        assertEquals(0.0, grid.integrateEffectiveThickness(start, end, 0f), 1e-6);

        double[] minDist = {Double.POSITIVE_INFINITY};
        double[] maxDist = {Double.NEGATIVE_INFINITY};
        double[] effectiveThickness = {0.0};
        VoxelSliceWalker.walk(grid, start, end, bigShellRadius, slice -> {
            minDist[0] = Math.min(minDist[0], slice.startDistance());
            maxDist[0] = Math.max(maxDist[0], slice.endDistance());
            effectiveThickness[0] += slice.thickness() * slice.solidFillRatio();
            return true;
        });

        assertEquals(1.0, maxDist[0] - minDist[0], 1e-3);
        assertEquals(12.0 / 13.0, effectiveThickness[0], 0.02);
    }

    @Test
    void partialPenetrationDrillsBlindHoleThenSecondShotBreaksThrough() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        Vec3 start = new Vec3(-0.5, 0.53125, 0.53125);
        Vec3 end = new Vec3(1.5, 0.53125, 0.53125);
        double penBudget = 0.55;

        double[] remaining1 = {penBudget};
        double[] stopDist1 = {Double.NaN};
        VoxelSliceWalker.walk(grid, start, end, 0f, slice -> {
            double cost = slice.thickness() * slice.solidFillRatio();
            if (remaining1[0] >= cost) {
                remaining1[0] -= cost;
                return true;
            }
            stopDist1[0] = slice.startDistance() + slice.thickness() * (remaining1[0] / cost);
            return false;
        });
        assertFalse(Double.isNaN(stopDist1[0]));
        assertEquals(1.05, stopDist1[0], 1e-3);

        Vec3 stopPoint = new Vec3(start.x + stopDist1[0], start.y, start.z);
        grid.carveCone(new Vec3(0.0, start.y, start.z), stopPoint, 0.01f, 0.01f, VoxelCarveProfile.CLEAN);

        double[] remaining2 = {penBudget};
        boolean[] stopped2 = {false};
        VoxelSliceWalker.walk(grid, start, end, 0f, slice -> {
            double cost = slice.thickness() * slice.solidFillRatio();
            if (remaining2[0] >= cost) {
                remaining2[0] -= cost;
                return true;
            }
            stopped2[0] = true;
            return false;
        });
        assertFalse(stopped2[0]);
        assertTrue(remaining2[0] > 0.05);
    }

    @Test
    void mixedMaterialSeamReportsBothBlocksWithExactVoxelCounts() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.OAK_PLANKS.defaultBlockState());
        grid.setBlock(0, 0, 1, Blocks.IRON_BLOCK.defaultBlockState());

        Vec3 start = new Vec3(-0.5, 0.5, 1.0);
        Vec3 end = new Vec3(1.5, 0.5, 1.0);
        float radius = 0.13f;

        boolean[] sawMixedSlice = {false};
        VoxelSliceWalker.walk(grid, start, end, radius, slice -> {
            assertEquals(13, slice.footprintVoxelCount());
            assertEquals(13, slice.solidVoxelCount());
            if (slice.entryCount() == 2) {
                sawMixedSlice[0] = true;
                assertEquals(slice.solidVoxelCount(), slice.solidVoxelCount(0) + slice.solidVoxelCount(1));
                assertNotEquals(slice.blockState(0), slice.blockState(1));
            }
            return true;
        });
        assertTrue(sawMixedSlice[0]);
    }

    @Test
    void taperedConeCarvesWiderExitThanEntry() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        grid.carveCone(new Vec3(0.0, 0.5, 0.5), new Vec3(1.0, 0.5, 0.5), 0.05f, 0.25f, VoxelCarveProfile.CLEAN);

        BlockVoxelDamage dmg = grid.damages.get(BlockPos.asLong(0, 0, 0));
        assertNotNull(dmg);

        int entryFaceHoles = 0;
        int exitFaceHoles = 0;
        for (int ly = 0; ly < 16; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                if (VoxelBitMath.isBitSet(dmg.carvedMask, 0, ly, lz)) entryFaceHoles++;
                if (VoxelBitMath.isBitSet(dmg.carvedMask, 15, ly, lz)) exitFaceHoles++;
            }
        }
        assertTrue(entryFaceHoles > 0);
        assertTrue(exitFaceHoles > entryFaceHoles * 3);
    }

    @Test
    void sphereCarveSpansBlockBoundaryAndSmallRadiusStillCarvesAtLeastOneVoxel() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());
        grid.setBlock(1, 0, 0, Blocks.STONE.defaultBlockState());

        int carved = grid.carveSphere(new Vec3(1.0, 0.5, 0.5), 0.25f, VoxelCarveProfile.rough(0.4f, 42));
        assertTrue(carved > 20);
        assertTrue(grid.hasHoleDamage(0, 0, 0));
        assertTrue(grid.hasHoleDamage(1, 0, 0));

        InMemoryGrid ricochetGrid = new InMemoryGrid();
        ricochetGrid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());
        assertTrue(ricochetGrid.carveSphere(new Vec3(0.02, 0.5, 0.5), 0.005f, VoxelCarveProfile.CLEAN) >= 1);
    }

    @Test
    void bitmaskTrimExpandAndMergeAreLosslessAndIdempotent() {
        BlockVoxelDamage dmg = new BlockVoxelDamage();
        long[] delta = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(delta, 0, 0, 0);
        VoxelBitMath.setBit(delta, 15, 7, 3);

        assertEquals(2, dmg.mergeCarvedMask(delta, VoxelBitMath.FULL_BLOCK_MASK));
        assertEquals(0, dmg.mergeCarvedMask(delta, VoxelBitMath.FULL_BLOCK_MASK));

        long[] trimmed = VoxelBitMath.trimTrailingZeros(dmg.carvedMask);
        assertTrue(trimmed.length < VoxelBitMath.WORD_COUNT);
        assertArrayEquals(dmg.carvedMask, VoxelBitMath.expandToFull(trimmed));
    }

    @Test
    void compactMaskRleRoundTripsAndSavesBandwidth() {
        long[] zCarved = VoxelCarveMath.computeSphereDelta(
            BlockPos.ZERO, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(0.5, 0.5, -0.3), 0.95f, VoxelCarveProfile.rough(0.6f, 12345)
        );
        assertNotNull(zCarved);
        FriendlyByteBuf bufZ = new FriendlyByteBuf(Unpooled.buffer());
        VoxelBitMath.writeCompactMask(bufZ, zCarved);
        assertTrue(bufZ.readableBytes() < 256);
        assertArrayEquals(zCarved, VoxelBitMath.readCompactMask(bufZ));

        long[] bulletCarved = VoxelCarveMath.computeConeDelta(
            BlockPos.ZERO, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(0.5, 0.5, 0.0), new Vec3(0.5, 0.5, 1.0), 0.08f, 0.10f, VoxelCarveProfile.rough(0.35f, 77)
        );
        assertNotNull(bulletCarved);
        FriendlyByteBuf bufB = new FriendlyByteBuf(Unpooled.buffer());
        VoxelBitMath.writeCompactMask(bufB, bulletCarved);
        assertTrue(bufB.readableBytes() < 350);
        assertArrayEquals(bulletCarved, VoxelBitMath.readCompactMask(bufB));

        FriendlyByteBuf emptyBuf = new FriendlyByteBuf(Unpooled.buffer());
        VoxelBitMath.writeCompactMask(emptyBuf, new long[VoxelBitMath.WORD_COUNT]);
        assertEquals(1, emptyBuf.readableBytes());
        assertEquals(0, VoxelBitMath.readCompactMask(emptyBuf).length);
    }

    @Test
    void sectionVoxelOpsPayloadRoundTripsCompactly() {
        short[] indices = new short[40];
        short[] radii = new short[40];
        for (int i = 0; i < 40; i++) {
            indices[i] = (short) (i * 17);
            radii[i] = VoxelBitMath.quantizeRadius(1.5f + i * 0.02f);
        }
        SectionVoxelOpsPayload original = new SectionVoxelOpsPayload(
            SectionPos.of(2, -4, -3),
            List.of(
                new SectionVoxelOpsPayload.Op.PerBlockSphere(10.5, -57.5, -40.2, 0.65f, 98765, indices, radii, (byte) 0xD7),
                new SectionVoxelOpsPayload.Op.ConeCarve(0.0, 0.5, 0.5, 1.0, 0.5, 0.5, 0.08f, 0.12f, 0.35f, 42, new short[]{5}, (byte) 0x9F),
                new SectionVoxelOpsPayload.Op.ClearBlocks(new short[]{12, 34})
            )
        );

        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        SectionVoxelOpsPayload.STREAM_CODEC.encode(buf, original);
        assertTrue(buf.readableBytes() < 350);

        SectionVoxelOpsPayload decoded = SectionVoxelOpsPayload.STREAM_CODEC.decode(buf);
        assertEquals(original.sectionPos(), decoded.sectionPos());
        assertEquals(3, decoded.ops().size());
        SectionVoxelOpsPayload.Op.PerBlockSphere pbs = (SectionVoxelOpsPayload.Op.PerBlockSphere) decoded.ops().get(0);
        assertArrayEquals(indices, pbs.localIndices());
        assertArrayEquals(radii, pbs.quantizedRadii());
        assertEquals((byte) 0xD7, pbs.styleByte());
    }

    @Test
    void floatingIslandAndDanglingNeedleArePrunedWhileSupportedVeneerSurvives() {
        VoxelFloatingPruner.NeighborSupportProvider backWall =
            dir -> dir == 4 ? VoxelBitMath.FULL_BLOCK_MASK : null;

        long[] holes = new long[VoxelBitMath.WORD_COUNT];
        Arrays.fill(holes, -1L);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                clearBit(holes, VoxelBitMath.index(x, y, 0));
            }
        }
        clearBit(holes, VoxelBitMath.index(7, 7, 1));
        for (int z = 10; z <= 12; z++) {
            for (int y = 6; y <= 8; y++) {
                for (int x = 6; x <= 8; x++) {
                    clearBit(holes, VoxelBitMath.index(x, y, z));
                }
            }
        }

        long[] pruned = VoxelFloatingPruner.computePruneDelta(VoxelBitMath.FULL_BLOCK_MASK, holes, backWall);
        assertNotNull(pruned);
        assertEquals(28, VoxelBitMath.countBits(pruned));
        assertTrue(VoxelBitMath.isBitSet(pruned, 7, 7, 1));
        assertTrue(VoxelBitMath.isBitSet(pruned, 7, 7, 11));
        assertFalse(VoxelBitMath.isBitSet(pruned, 0, 0, 0));
    }

    @Test
    void skyblockWithSixAirNeighborsKeepsLargestComponentAndPrunesDetachedFragment() {
        VoxelFloatingPruner.NeighborSupportProvider allAir = dir -> null;

        long[] holes = new long[VoxelBitMath.WORD_COUNT];
        Arrays.fill(holes, -1L);
        for (int z = 1; z <= 6; z++) {
            for (int y = 1; y <= 6; y++) {
                for (int x = 1; x <= 6; x++) {
                    clearBit(holes, VoxelBitMath.index(x, y, z));
                }
            }
        }
        for (int z = 12; z <= 13; z++) {
            for (int y = 12; y <= 13; y++) {
                for (int x = 12; x <= 13; x++) {
                    clearBit(holes, VoxelBitMath.index(x, y, z));
                }
            }
        }

        long[] pruned = VoxelFloatingPruner.computePruneDelta(VoxelBitMath.FULL_BLOCK_MASK, holes, allAir);
        assertNotNull(pruned);
        assertEquals(8, VoxelBitMath.countBits(pruned));
    }

    @Test
    void voxelBlockClipperPassesThroughHoleAndHitsCavityWallPrecisely() {
        BlockPos pos = new BlockPos(10, 64, -5);
        long[] holes = VoxelCarveMath.computeConeDelta(
            pos, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(10.5, 64.5, -5.0), new Vec3(10.5, 64.5, -4.0),
            0.25f, 0.25f, VoxelCarveProfile.CLEAN
        );
        assertNotNull(holes);

        assertNull(VoxelBlockClipper.clipSingleMask(
            new Vec3(10.5, 64.5, -6.0), new Vec3(10.5, 64.5, -3.0),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        ));
        assertNull(VoxelBlockClipper.clipSingleMask(
            new Vec3(10.5, 64.5, -4.5), new Vec3(10.5, 64.5, -3.5),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        ));

        var wallHit = VoxelBlockClipper.clipSingleMask(
            new Vec3(10.5, 64.5, -5.5), new Vec3(10.95, 64.5, -4.2),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        );
        assertNotNull(wallHit);
        assertEquals(pos, wallHit.getBlockPos());
        assertTrue(wallHit.getLocation().z > -4.95);

        var rimHit = VoxelBlockClipper.clipSingleMask(
            new Vec3(10.1, 64.1, -6.0), new Vec3(10.1, 64.1, -3.0),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        );
        assertNotNull(rimHit);
        assertEquals(Direction.NORTH, rimHit.getDirection());
        assertEquals(-5.0, rimHit.getLocation().z, 1e-4);
    }

    @Test
    void halfVoxelCollisionDropsCarvedOctantsAndKeepsSmallBulletHolesUnchanged() {
        VoxelSolidMaskCache.Entry fullEntry = new VoxelSolidMaskCache.Entry(
            VoxelBitMath.FULL_BLOCK_MASK, VoxelBitMath.VOXEL_COUNT, true, 0xFF,
            new int[]{512, 512, 512, 512, 512, 512, 512, 512}
        );

        long[] smallBullet = VoxelCarveMath.computeConeDelta(
            BlockPos.ZERO, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(0.5, 0.5, 0.0), new Vec3(0.5, 0.5, 1.0),
            0.08f, 0.08f, VoxelCarveProfile.CLEAN
        );
        assertNotNull(smallBullet);
        assertEquals(VoxelHalfCollision.UNCHANGED, VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, smallBullet, 0.20f));

        long[] upperHalfCarved = new long[VoxelBitMath.WORD_COUNT];
        for (int z = 0; z < 16; z++) {
            for (int y = 8; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    VoxelBitMath.setBit(upperHalfCarved, x, y, z);
                }
            }
        }
        assertEquals(0x0F, VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, upperHalfCarved, 0.20f));
        assertEquals(VoxelHalfCollision.UNCHANGED, VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, upperHalfCarved, 0.0f));
    }

    @Test
    void interiorDirectionalShadeDistinguishesFacesAndDepth() {
        float up = VoxelDamageMeshBuilder.interiorShadeFor(Direction.UP, 4);
        float north = VoxelDamageMeshBuilder.interiorShadeFor(Direction.NORTH, 4);
        float east = VoxelDamageMeshBuilder.interiorShadeFor(Direction.EAST, 4);
        float down = VoxelDamageMeshBuilder.interiorShadeFor(Direction.DOWN, 4);
        assertTrue(up > north && north > east && east > down);
        assertTrue(VoxelDamageMeshBuilder.interiorShadeFor(Direction.NORTH, 1)
            > VoxelDamageMeshBuilder.interiorShadeFor(Direction.NORTH, 8));
    }

    @Test
    void radialScorchDecaysSmoothlyWithDistanceFromOrigin() {
        Vec3 origin = new Vec3(0.5, 0.5, 0.5);
        int near = VoxelCarveMath.radialScorchLevel(origin, new BlockPos(1, 0, 0), 12);
        int mid = VoxelCarveMath.radialScorchLevel(origin, new BlockPos(3, 0, 0), 12);
        int far = VoxelCarveMath.radialScorchLevel(origin, new BlockPos(6, 0, 0), 12);
        assertEquals(12, near);
        assertTrue(near > mid && mid > far && far >= 1, "Expected smooth radial decay: " + near + " > " + mid + " > " + far);
        assertEquals(0, VoxelCarveMath.radialScorchLevel(origin, new BlockPos(1, 0, 0), 0));
        assertEquals(12, VoxelCarveMath.radialScorchLevel(null, new BlockPos(5, 0, 0), 12));
    }

    @Test
    void carveProfileStylePackingHeatQuadsAndBlackbodyCurveWork() {
        VoxelCarveProfile blast = VoxelCarveProfile.blast(0.65f, 123);
        byte packed = blast.packStyleByte();
        assertEquals(blast.quantizedScorch(), VoxelCarveProfile.unpackScorchLevel(packed));
        assertEquals(blast.scorch(), VoxelCarveProfile.unpackScorch(packed), 0.07f);
        assertEquals(blast.heat(), VoxelCarveProfile.unpackHeat(packed), 0.07f);

        long[] hole = VoxelCarveMath.computeSphereDelta(
            BlockPos.ZERO, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(0.5, 0.5, 0.5), 0.25f, VoxelCarveProfile.CLEAN
        );
        assertNotNull(hole);
        SectionVoxelDamagePayload dmgPayload = new SectionVoxelDamagePayload(
            SectionPos.of(1, 2, 3),
            List.of(new SectionVoxelDamagePayload.BlockEntry((short) 2748, hole, 13))
        );
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        SectionVoxelDamagePayload.STREAM_CODEC.encode(buf, dmgPayload);
        SectionVoxelDamagePayload decoded = SectionVoxelDamagePayload.STREAM_CODEC.decode(buf);
        assertEquals(2748, decoded.entries().get(0).localIndex() & 0xFFF);
        assertEquals(13, decoded.entries().get(0).scorchLevel());

        float[] heatQuads = VoxelDamageMeshBuilder.extractHeatQuads(VoxelBitMath.FULL_BLOCK_MASK, hole, hole);
        assertTrue(heatQuads.length > 0 && heatQuads.length % VoxelHeatOverlayRenderer.FLOATS_PER_QUAD == 0);

        int hot = VoxelHeatOverlayRenderer.sampleBlackbodyArgb(1.0f);
        int mid = VoxelHeatOverlayRenderer.sampleBlackbodyArgb(0.5f);
        int dim = VoxelHeatOverlayRenderer.sampleBlackbodyArgb(0.15f);
        int cold = VoxelHeatOverlayRenderer.sampleBlackbodyArgb(0.0f);
        assertTrue((hot & 0xFF) > (mid & 0xFF));
        assertTrue(((mid >>> 8) & 0xFF) > ((dim >>> 8) & 0xFF));
        assertTrue(((dim >>> 16) & 0xFF) > ((cold >>> 16) & 0xFF));
        assertEquals(0, cold);

        // 验证紧凑红热贴片队列添加、去重移除与 FIFO 上限裁剪
        VoxelHeatOverlayRenderer renderer = VoxelHeatOverlayRenderer.INSTANCE;
        renderer.clear();
        renderer.addPatch(1, 64, 2, heatQuads, 0.9f);
        renderer.addPatch(1, 64, 2, heatQuads, 0.7f);
        renderer.addPatch(3, 64, 4, heatQuads, 0.8f);
        assertEquals(3, renderer.activePatchCount());
        renderer.removeBlock(1, 64, 2);
        assertEquals(1, renderer.activePatchCount());
        for (int i = 0; i < 420; i++) {
            renderer.addPatch(i, 64, 0, heatQuads, 0.8f);
        }
        assertEquals(384, renderer.activePatchCount());
        renderer.clear();
        // 同块同面短窗表面接力贴片去重验证
        renderer.addSurfacePatch(2, 64, 2, 0x04, heatQuads, 0.7f);
        renderer.addSurfacePatch(2, 64, 2, 0x04, heatQuads, 0.7f);
        assertEquals(1, renderer.activePatchCount());
        // 二次雕刻挖空旧支撑体素后，悬空红热面片应立即被裁剪清理
        long[] allCarved = VoxelBitMath.FULL_BLOCK_MASK.clone();
        renderer.pruneBlockQuads(2, 64, 2, allCarved);
        assertEquals(0, renderer.activePatchCount());
        renderer.clear();
        assertEquals(0, renderer.activePatchCount());
    }

    @Test
    void threadVoxelOverlaySupportsReadYourOwnWritesAndSectionRefresh() {
        ThreadVoxelOverlay overlay = new ThreadVoxelOverlay();
        BlockPos pos = new BlockPos(5, 66, -3);
        long secLong = SectionPos.asLong(pos);
        int blockLocal = VoxelMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);

        long[] delta = VoxelMath.computeSphereDelta(
            pos, VoxelMath.FULL_BLOCK_MASK, null, null,
            new Vec3(5.5, 66.5, -2.5), 0.2f, VoxelCarveProfile.CLEAN
        );
        assertNotNull(delta);
        int centerVoxel = VoxelMath.voxelIndex(8, 8, 8);
        assertTrue(VoxelMath.isBitSet(delta, centerVoxel));

        // 写入本地 pending 叠加缓存后立即对同线程可见
        overlay.accumulatePending(pos, delta);
        assertTrue(overlay.hasHoleDamage(5, 66, -3));
        assertTrue(overlay.isHoleBitSet(5, 66, -3, centerVoxel));

        // 模拟同步窗口刷新主线程快照：旧 pending 被清除，新 synced 接管
        Int2ObjectOpenHashMap<long[]> synced = new Int2ObjectOpenHashMap<>();
        synced.put(blockLocal, delta.clone());
        overlay.replaceSectionSyncedHoles(secLong, synced);
        assertNull(overlay.getPendingHoles(5, 66, -3));
        assertTrue(overlay.isHoleBitSet(5, 66, -3, centerVoxel));
    }

    @Test
    void inwardRecoveryGrowerShrinksCavitySmoothlyDecaysScorchAndRoundTripsPayload() {
        VoxelFloatingPruner.NeighborSupportProvider noNeighbors = dir -> null;

        long[] smallHole = VoxelCarveMath.computeConeDelta(
            BlockPos.ZERO, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(0.5, 0.5, 0.0), new Vec3(0.5, 0.5, 1.0),
            0.09f, 0.09f, VoxelCarveProfile.CLEAN
        );
        long[] bigCavity = VoxelCarveMath.computeSphereDelta(
            BlockPos.ZERO, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(0.5, 0.5, 0.5), 0.38f, VoxelCarveProfile.CLEAN
        );
        assertNotNull(smallHole);
        assertNotNull(bigCavity);

        int smallSteps = 0;
        long[] curSmall = smallHole;
        int prevSmallCount = VoxelBitMath.countBits(curSmall);
        while (smallSteps < 16) {
            var res = VoxelRecoveryGrower.computeGrow(VoxelBitMath.FULL_BLOCK_MASK, curSmall, noNeighbors, 1);
            smallSteps++;
            int nextCount = VoxelBitMath.countBits(res.nextHoles());
            assertTrue(nextCount < prevSmallCount, "每步向心生长都必须严格减少空洞体素数");
            prevSmallCount = nextCount;
            curSmall = res.nextHoles();
            if (res.fullyHealed()) break;
        }
        assertEquals(0, prevSmallCount);
        assertTrue(smallSteps <= 4, "细弹孔应在 4 步内闭合，实际=" + smallSteps);

        int bigSteps = 0;
        long[] curBig = bigCavity;
        while (bigSteps < 16) {
            var res = VoxelRecoveryGrower.computeGrow(VoxelBitMath.FULL_BLOCK_MASK, curBig, noNeighbors, 1);
            bigSteps++;
            curBig = res.nextHoles();
            if (res.fullyHealed()) break;
        }
        assertTrue(VoxelBitMath.isAllZero(curBig));
        assertTrue(bigSteps > smallSteps, "大腔体应比细弹孔需要更多生长步数: big=" + bigSteps + ", small=" + smallSteps);

        // 焦黑随生长步进淡化
        assertEquals(13, VoxelRecoveryGrower.decayScorchLevel(15, 1));
        assertEquals(0, VoxelRecoveryGrower.decayScorchLevel(15, 8));

        // RecoverGrow 网络原语 2 字节/块极简往返
        short[] indices = new short[40];
        for (int i = 0; i < 40; i++) indices[i] = (short) (i * 19);
        SectionVoxelOpsPayload payload = new SectionVoxelOpsPayload(
            SectionPos.of(3, 4, -2),
            List.of(new SectionVoxelOpsPayload.Op.RecoverGrow(indices, (byte) 1))
        );
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        SectionVoxelOpsPayload.STREAM_CODEC.encode(buf, payload);
        assertTrue(buf.readableBytes() < 110, "40 块向心恢复原语应小于 110 字节，实际=" + buf.readableBytes());
        SectionVoxelOpsPayload decoded = SectionVoxelOpsPayload.STREAM_CODEC.decode(buf);
        var rg = (SectionVoxelOpsPayload.Op.RecoverGrow) decoded.ops().get(0);
        assertEquals((byte) 1, rg.steps());
        assertArrayEquals(indices, rg.localIndices());
    }

    @Test
    void chunkVoxelDamageTracksAndRecomputesEarliestRecoverAt() {
        ChunkVoxelDamage chunk = new ChunkVoxelDamage();
        assertEquals(Long.MAX_VALUE, chunk.earliestRecoverAt);
        assertEquals(Long.MAX_VALUE, chunk.recomputeEarliestRecoverAt());

        // 非正时间戳被忽略
        chunk.noteRecoverAt(0L);
        chunk.noteRecoverAt(-10L);
        assertEquals(Long.MAX_VALUE, chunk.earliestRecoverAt);

        // noteRecoverAt 仅在更早时收紧最小值
        chunk.noteRecoverAt(500L);
        assertEquals(500L, chunk.earliestRecoverAt);
        chunk.noteRecoverAt(800L);
        assertEquals(500L, chunk.earliestRecoverAt);
        chunk.noteRecoverAt(300L);
        assertEquals(300L, chunk.earliestRecoverAt);

        // 填充实际条目：含未排期条目（0L）与多个正值条目
        long posA = BlockPos.asLong(1, 64, 1);
        long posB = BlockPos.asLong(2, 64, 1);
        long posC = BlockPos.asLong(3, 64, 1);
        BlockVoxelDamage dmgA = new BlockVoxelDamage();
        dmgA.recoverAtGameTime = 0L;
        BlockVoxelDamage dmgB = new BlockVoxelDamage();
        dmgB.recoverAtGameTime = 400L;
        BlockVoxelDamage dmgC = new BlockVoxelDamage();
        dmgC.recoverAtGameTime = 250L;
        chunk.entries.put(posA, dmgA);
        chunk.entries.put(posB, dmgB);
        chunk.entries.put(posC, dmgC);

        assertEquals(250L, chunk.recomputeEarliestRecoverAt());
        assertEquals(250L, chunk.earliestRecoverAt);

        // 模拟原先持有最小值的方块再次受击、恢复时刻被推迟
        dmgC.recoverAtGameTime = 900L;
        assertEquals(400L, chunk.recomputeEarliestRecoverAt());
        assertEquals(400L, chunk.earliestRecoverAt);

        // 移除次小值方块后，最小值回落到剩余唯一正值条目
        chunk.entries.remove(posB);
        assertEquals(900L, chunk.recomputeEarliestRecoverAt());
        assertEquals(900L, chunk.earliestRecoverAt);

        // 移除全部正值条目，仅剩未排期条目时恢复为 Long.MAX_VALUE
        chunk.entries.remove(posC);
        assertEquals(Long.MAX_VALUE, chunk.recomputeEarliestRecoverAt());
        assertEquals(Long.MAX_VALUE, chunk.earliestRecoverAt);
    }

    @Test
    void surfaceMarkRoundTripsCompactly() {
        short[] indices = {5, 42, 1024};
        byte[] masks = {0x01, 0x15, 0x3F};
        SectionVoxelOpsPayload payload = new SectionVoxelOpsPayload(
            SectionPos.of(1, -2, 3),
            List.of(new SectionVoxelOpsPayload.Op.SurfaceMark(10.5, -20.25, 30.75, indices, masks, (byte) 0xBC))
        );
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        SectionVoxelOpsPayload.STREAM_CODEC.encode(buf, payload);
        assertTrue(buf.readableBytes() < 64, "3 块表面焦痕/红热原语应小于 64 字节，实际=" + buf.readableBytes());
        SectionVoxelOpsPayload decoded = SectionVoxelOpsPayload.STREAM_CODEC.decode(buf);
        assertEquals(1, decoded.ops().size());
        var sm = (SectionVoxelOpsPayload.Op.SurfaceMark) decoded.ops().get(0);
        assertEquals(10.5, sm.originX(), 1e-6);
        assertEquals(-20.25, sm.originY(), 1e-6);
        assertEquals(30.75, sm.originZ(), 1e-6);
        assertEquals((byte) 0xBC, sm.styleByte());
        assertArrayEquals(indices, sm.localIndices());
        assertArrayEquals(masks, sm.faceMasks());
    }

    @Test
    void radialHeatAndBernoulliCoolingPhysicsWork() {
        Vec3 origin = new Vec3(0.5, 0.5, 0.5);
        float nearFactor = VoxelCarveMath.radialHeatFactor(origin, 0.6, 0.5, 0.5);
        float midFactor = VoxelCarveMath.radialHeatFactor(origin, 2.3, 0.5, 0.5);
        float farFactor = VoxelCarveMath.radialHeatFactor(origin, 4.2, 0.5, 0.5);
        assertTrue(nearFactor > midFactor, "近爆心热度应高于中圈: " + nearFactor + " vs " + midFactor);
        assertTrue(midFactor > farFactor, "中圈热度应高于外缘: " + midFactor + " vs " + farFactor);
        assertTrue(farFactor >= 0.22f && nearFactor <= 1.15f);

        // 材质热惯性排序：金属 > 砖石 > 木材 > 泥土
        float metalMat = VoxelCarveMath.materialThermalFactor(Blocks.IRON_BLOCK.defaultBlockState());
        float stoneMat = VoxelCarveMath.materialThermalFactor(Blocks.STONE_BRICKS.defaultBlockState());
        float woodMat = VoxelCarveMath.materialThermalFactor(Blocks.OAK_PLANKS.defaultBlockState());
        float dirtMat = VoxelCarveMath.materialThermalFactor(Blocks.DIRT.defaultBlockState());
        assertTrue(metalMat > stoneMat && stoneMat > woodMat && woodMat > dirtMat);

        // 特征尺度排序：大弹坑 > 机炮 > 轻武器小孔；腔体深度排序：深腔 > 外唇边
        assertTrue(VoxelCarveMath.scaleThermalFactor(2.8f) > VoxelCarveMath.scaleThermalFactor(0.4f));
        assertTrue(VoxelCarveMath.scaleThermalFactor(0.4f) > VoxelCarveMath.scaleThermalFactor(0.08f));
        assertTrue(VoxelCarveMath.cavityGeometryFactor(6, 1.0f) > VoxelCarveMath.cavityGeometryFactor(0, 1.0f));

        // Bernoulli 解析解验证：T(0)=T0、高温 T⁴ 初始骤降快于低温余烬拖尾、精确寿命截断
        float invTau = 1.0f / 5.0f;
        assertEquals(0.90f, VoxelHeatOverlayRenderer.coolingTemp(0.90f, invTau, 0f), 1e-5f);
        float dropEarly = 0.90f - VoxelHeatOverlayRenderer.coolingTemp(0.90f, invTau, 1.5f);
        float tMid = VoxelHeatOverlayRenderer.coolingTemp(0.90f, invTau, 6.0f);
        float dropLate = tMid - VoxelHeatOverlayRenderer.coolingTemp(0.90f, invTau, 7.5f);
        assertTrue(dropEarly > dropLate * 3.0f, "高温辐射段降温应远快于低温余烬段: " + dropEarly + " vs " + dropLate);

        // 低热度小时间常数外缘先熄灭，高热度大时间常数金属/坑芯仍留余烬
        float rimLife = VoxelCarveMath.maxVisibleCoolingSeconds(0.42f, 1.0f / 2.4f);
        float coreLife = VoxelCarveMath.maxVisibleCoolingSeconds(0.88f, 1.0f / 6.5f);
        assertTrue(coreLife > rimLife * 2.0f, "坑芯可见寿命应明显长于外缘: " + coreLife + " vs " + rimLife);
        assertEquals(0f, VoxelHeatOverlayRenderer.coolingTemp(0.42f, 1.0f / 2.4f, rimLife + 0.05f), 1e-6f);
        assertTrue(VoxelHeatOverlayRenderer.coolingTemp(0.88f, 1.0f / 6.5f, rimLife + 0.05f) > 0.12f);
    }

    @Test
    void projectedAndSurfaceMarkHeatQuadsProduce15FloatEntriesAndPruneCleanly() {
        long[] srcDelta = new long[VoxelBitMath.WORD_COUNT];
        for (int y = 4; y < 12; y++) {
            for (int z = 4; z < 12; z++) {
                VoxelBitMath.setBit(srcDelta, 15, y, z);
            }
        }
        Vec3 origin = new Vec3(0.5, 0.5, 0.5);
        float[] proj = VoxelDamageMeshBuilder.extractProjectedFaceHeatQuads(
            VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.EAST, 1, 0, 0, origin, 0.82f, 4.5f
        );
        assertTrue(proj.length >= VoxelHeatOverlayRenderer.FLOATS_PER_QUAD);
        assertEquals(0, proj.length % VoxelHeatOverlayRenderer.FLOATS_PER_QUAD);

        float[] surf = VoxelDamageMeshBuilder.extractSurfaceMarkHeatQuads(
            VoxelBitMath.FULL_BLOCK_MASK, null, 1 << Direction.UP.get3DDataValue(), 0, -1, 0, origin, 0.82f, 4.5f
        );
        // 1/4 格细分下完整一面应拆成 4x4 = 16 个面片，每片带独立 (t0, invTau)
        assertEquals(16 * VoxelHeatOverlayRenderer.FLOATS_PER_QUAD, surf.length);
        for (int off = 0; off < surf.length; off += VoxelHeatOverlayRenderer.FLOATS_PER_QUAD) {
            float t0 = surf[off + 13];
            float invTau = surf[off + 14];
            assertTrue(t0 > VoxelCarveMath.VISIBLE_TEMP_CUTOFF && t0 <= 1.0f, "t0 越界: " + t0);
            assertTrue(invTau > 0.05f && invTau < 4.0f, "invTau 越界: " + invTau);
        }

        // 部分挖空该大面的一角时，仅裁剪被挖空的小块，其余小块保留
        VoxelHeatOverlayRenderer renderer = VoxelHeatOverlayRenderer.INSTANCE;
        renderer.clear();
        renderer.addSurfacePatch(0, -1, 0, 1 << Direction.UP.get3DDataValue(), surf, 0.82f);
        long[] partialHole = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(partialHole, 1, 15, 1); // 落在 (u=0..3, v=0..3) 第一个小块背后
        renderer.pruneBlockQuads(0, -1, 0, partialHole);
        assertEquals(1, renderer.activePatchCount());
        renderer.clear();
    }

    @Test
    void compatibleStateTransitionsPreserveDamageWithoutCrossBlockBleed() {
        // 正向：同方块属性变更
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.GRASS_BLOCK.defaultBlockState().setValue(GrassBlock.SNOWY, false),
            Blocks.GRASS_BLOCK.defaultBlockState().setValue(GrassBlock.SNOWY, true)
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1),
            Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 4)
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.REDSTONE_ORE.defaultBlockState().setValue(RedStoneOreBlock.LIT, false),
            Blocks.REDSTONE_ORE.defaultBlockState().setValue(RedStoneOreBlock.LIT, true)
        ));

        // 正向：自然演替族
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.DIRT.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.DIRT.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.DIRT.defaultBlockState(), Blocks.MYCELIUM.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.MYCELIUM.defaultBlockState(), Blocks.DIRT.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.NETHERRACK.defaultBlockState(), Blocks.CRIMSON_NYLIUM.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.WARPED_NYLIUM.defaultBlockState(), Blocks.NETHERRACK.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.COPPER_BLOCK.defaultBlockState(), Blocks.EXPOSED_COPPER.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.EXPOSED_COPPER.defaultBlockState(), Blocks.OXIDIZED_COPPER.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.COPPER_BLOCK.defaultBlockState(), Blocks.WAXED_COPPER_BLOCK.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.WAXED_COPPER_BLOCK.defaultBlockState(), Blocks.COPPER_BLOCK.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.CUT_COPPER_SLAB.defaultBlockState(), Blocks.EXPOSED_CUT_COPPER_SLAB.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.TUBE_CORAL_BLOCK.defaultBlockState(), Blocks.DEAD_TUBE_CORAL_BLOCK.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.RED_CONCRETE_POWDER.defaultBlockState(), Blocks.RED_CONCRETE.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.SPONGE.defaultBlockState(), Blocks.WET_SPONGE.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.WET_SPONGE.defaultBlockState(), Blocks.SPONGE.defaultBlockState()
        ));
        assertTrue(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.STONE.defaultBlockState(), Blocks.SCULK.defaultBlockState()
        ));

        // 反向：异质替换、几何变化或不可雕刻目标一律拒绝保留
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.DIRT.defaultBlockState(), Blocks.WATER.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.STONE.defaultBlockState(), Blocks.OAK_PLANKS.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.DIRT.defaultBlockState(), Blocks.IRON_BLOCK.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.COPPER_BLOCK.defaultBlockState(), Blocks.CUT_COPPER.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.DIRT.defaultBlockState(), Blocks.DIRT_PATH.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.DIRT.defaultBlockState(), Blocks.FARMLAND.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.MUD.defaultBlockState(), Blocks.CLAY.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.PISTON.defaultBlockState().setValue(PistonBaseBlock.EXTENDED, false),
            Blocks.PISTON.defaultBlockState().setValue(PistonBaseBlock.EXTENDED, true)
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.DEAD_TUBE_CORAL_BLOCK.defaultBlockState(), Blocks.TUBE_CORAL_BLOCK.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.SCULK.defaultBlockState(), Blocks.STONE.defaultBlockState()
        ));
        assertFalse(LevelVoxelDamageManager.isCompatibleStateTransition(
            Blocks.STONE.defaultBlockState(), Blocks.CHEST.defaultBlockState()
        ));
    }

    @Test
    void pistonDamageTransferNbtRoundTripAndReentrancy() {
        long[] mask = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(mask, 3, 4, 5);
        VoxelBitMath.setBit(mask, 15, 14, 13);
        BlockVoxelDamage src = new BlockVoxelDamage(mask, 2, 7, 12345L, VoxelHalfCollision.UNCHANGED, 11);

        CompoundTag tag = new CompoundTag();
        PistonDamageTransfer.writeNbt(tag, src);
        assertTrue(tag.contains(PistonDamageTransfer.NBT_KEY));

        BlockVoxelDamage decoded = PistonDamageTransfer.readNbt(tag);
        assertNotNull(decoded);
        assertArrayEquals(mask, decoded.carvedMask);
        assertEquals(2, decoded.carvedSolidCount);
        assertEquals(12345L, decoded.recoverAtGameTime);
        assertEquals(11, decoded.scorchLevel);
        assertEquals(VoxelHalfCollision.UNCHANGED, decoded.effectiveHalfMask);

        CompoundTag emptyTag = new CompoundTag();
        assertNull(PistonDamageTransfer.readNbt(emptyTag));
        PistonDamageTransfer.writeNbt(emptyTag, new BlockVoxelDamage());
        assertFalse(emptyTag.contains(PistonDamageTransfer.NBT_KEY));

        // 嵌套压栈/出栈与空操作安全
        PistonDamageTransfer.beginMove();
        PistonDamageTransfer.beginMove();
        PistonDamageTransfer.attachCarriedDamage(null);
        PistonDamageTransfer.endMove();
        PistonDamageTransfer.endMove();
        PistonDamageTransfer.endMove();
    }

    private static void clearBit(long[] mask, int idx) {
        mask[idx >>> 6] &= ~(1L << (idx & 63));
    }
}
