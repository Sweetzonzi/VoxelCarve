package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 屏幕空间延迟红热稀疏 GPU 热力表 {@link VoxelHeatFieldStore} 的纯 JVM 单元测试。
 */
class VoxelHeatFieldStoreTest {

    @Test
    void bitParallelCarveHotMaskMatchesReferenceSixNeighborDilation() {
        long[] solid = VoxelBitMath.FULL_BLOCK_MASK;
        long[] delta = new long[VoxelBitMath.WORD_COUNT];
        // 混合测试内部点、Y=3/4 字边界点、X=0/15 边沿点与 Z=0/15 边沿点
        int[][] carved = {
            {5, 4, 2}, {5, 3, 2}, {0, 0, 0}, {15, 15, 15}, {15, 7, 8}, {0, 8, 7}, {7, 15, 7}
        };
        for (int[] c : carved) {
            VoxelBitMath.setBit(delta, c[0], c[1], c[2]);
        }

        long[] fastOut = new long[VoxelBitMath.WORD_COUNT];
        assertTrue(VoxelHeatFieldStore.computeCarveHotMask(solid, delta, delta, fastOut));

        long[] refOut = new long[VoxelBitMath.WORD_COUNT];
        for (int z = 0; z < 16; z++) {
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    if (VoxelBitMath.isBitSet(delta, x, y, z)) continue;
                    boolean adj = VoxelBitMath.isBitSet(delta, x - 1, y, z)
                        || VoxelBitMath.isBitSet(delta, x + 1, y, z)
                        || VoxelBitMath.isBitSet(delta, x, y - 1, z)
                        || VoxelBitMath.isBitSet(delta, x, y + 1, z)
                        || VoxelBitMath.isBitSet(delta, x, y, z - 1)
                        || VoxelBitMath.isBitSet(delta, x, y, z + 1);
                    if (adj) {
                        VoxelBitMath.setBit(refOut, x, y, z);
                    }
                }
            }
        }
        assertArrayEquals(refOut, fastOut, "位并行 6-邻域膨胀必须与逐体素参考实现逐位一致");
    }

    @Test
    void bitParallelProjectedHotMaskMatchesAllSixDirections() {
        long[] srcDelta = new long[VoxelBitMath.WORD_COUNT];
        // 在六个外边界面上各打一个非对称点
        VoxelBitMath.setBit(srcDelta, 15, 3, 11); // EAST
        VoxelBitMath.setBit(srcDelta, 0, 12, 4);  // WEST
        VoxelBitMath.setBit(srcDelta, 6, 15, 9);  // UP
        VoxelBitMath.setBit(srcDelta, 10, 0, 2);  // DOWN
        VoxelBitMath.setBit(srcDelta, 7, 5, 15);  // SOUTH
        VoxelBitMath.setBit(srcDelta, 4, 14, 0);  // NORTH

        long[] out = new long[VoxelBitMath.WORD_COUNT];
        assertTrue(VoxelHeatFieldStore.computeProjectedHotMask(VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.EAST, out));
        assertTrue(VoxelBitMath.isBitSet(out, 0, 3, 11));
        assertEquals(1, VoxelBitMath.countBits(out));

        assertTrue(VoxelHeatFieldStore.computeProjectedHotMask(VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.WEST, out));
        assertTrue(VoxelBitMath.isBitSet(out, 15, 12, 4));
        assertEquals(1, VoxelBitMath.countBits(out));

        assertTrue(VoxelHeatFieldStore.computeProjectedHotMask(VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.UP, out));
        assertTrue(VoxelBitMath.isBitSet(out, 6, 0, 9));
        assertEquals(1, VoxelBitMath.countBits(out));

        assertTrue(VoxelHeatFieldStore.computeProjectedHotMask(VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.DOWN, out));
        assertTrue(VoxelBitMath.isBitSet(out, 10, 15, 2));
        assertEquals(1, VoxelBitMath.countBits(out));

        assertTrue(VoxelHeatFieldStore.computeProjectedHotMask(VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.SOUTH, out));
        assertTrue(VoxelBitMath.isBitSet(out, 7, 5, 0));
        assertEquals(1, VoxelBitMath.countBits(out));

        assertTrue(VoxelHeatFieldStore.computeProjectedHotMask(VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.NORTH, out));
        assertTrue(VoxelBitMath.isBitSet(out, 4, 14, 15));
        assertEquals(1, VoxelBitMath.countBits(out));
    }

    @Test
    void handlesTenThousandSimultaneousSurfaceHotBlocksWithExactGpuHashLookup() {
        VoxelHeatFieldStore store = new VoxelHeatFieldStore();
        int upMask = 1 << Direction.UP.get3DDataValue();
        Vec3 origin = new Vec3(50.0, 65.0, 50.0);
        long now = 10_000L;

        // 100 × 100 = 10,000 个红热弹坑方块（远超旧上限 384）
        for (int x = 0; x < 100; x++) {
            for (int z = 0; z < 100; z++) {
                store.addSurfaceHeatAt(x, 64, z, upMask, origin, 0.85f, 4.0f, 12.5f, now);
            }
        }
        assertEquals(10_000, store.activeBlockCount());
        assertEquals(0, store.activeMaskSlotCount(), "纯 SurfaceMark 不应占用 16³ 微体素位图槽");
        assertEquals(12.5f, store.decodedRadialExtentOfBlock(50, 64, 50), 0.01f, "热力特征半径应以 0.5m 精度编码到 flags bits 6..11");
        assertEquals(0, store.boundsMinX());
        assertEquals(99, store.boundsMaxX());
        assertEquals(64, store.boundsMinY());
        assertEquals(64, store.boundsMaxY());
        assertEquals(0, store.boundsMinZ());
        assertEquals(99, store.boundsMaxZ());

        // 模拟 GLSL lookupBlock 验证全部 10,000 个坐标都能在哈希表与打包元数据中精准命中
        int[] gpuHash = store.rebuildGpuHashTableIfDirty();
        int rows = (store.activeBlockCount() + VoxelHeatFieldStore.META_ENTRIES_PER_ROW - 1)
            / VoxelHeatFieldStore.META_ENTRIES_PER_ROW;
        for (int r = 0; r < rows; r++) {
            store.packMetaRow(r);
        }
        int[] meta = store.gpuMetaStaging();

        int maxProbes = 0;
        for (int x = 0; x < 100; x++) {
            for (int z = 0; z < 100; z++) {
                int h = VoxelHeatFieldStore.hashBlock(x, 64, z);
                int found = -1;
                for (int probe = 0; probe < 32; probe++) {
                    int stored = gpuHash[(h + probe) & VoxelHeatFieldStore.HASH_MASK];
                    assertNotEquals(0, stored, "块 (" + x + ",64," + z + ") 不应在哈希表中丢失");
                    int entryIdx = stored - 1;
                    int off = entryIdx * VoxelHeatFieldStore.META_INTS_PER_ENTRY;
                    if (meta[off] == x && meta[off + 1] == 64 && meta[off + 2] == z) {
                        found = entryIdx;
                        if (probe + 1 > maxProbes) maxProbes = probe + 1;
                        assertEquals(upMask, meta[off + 3] & VoxelHeatFieldStore.FLAG_SURFACE_MASK_BITS);
                        break;
                    }
                }
                assertTrue(found >= 0, "哈希表必须命中块 (" + x + ",64," + z + ")");
            }
        }
        assertTrue(maxProbes <= 12, "30% 负载下最大探测步数应在着色器 12 步预算内，实测=" + maxProbes);
    }

    @Test
    void sameEventDedupesRepeatHitSuperposesAndPruneReclaimsMaskSlots() {
        VoxelHeatFieldStore store = new VoxelHeatFieldStore();
        int upMask = 1 << Direction.UP.get3DDataValue();
        Vec3 origin = new Vec3(0.5, 1.5, 0.5);

        store.addSurfaceHeatAt(0, 0, 0, upMask, origin, 0.55f, 4.0f, 1_000L);
        float t1 = store.maxInitialTempOfBlock(0, 0, 0);

        // <=120ms 同事件去重不抬温
        store.addSurfaceHeatAt(0, 0, 0, upMask, origin, 0.55f, 4.0f, 1_050L);
        assertEquals(t1, store.maxInitialTempOfBlock(0, 0, 0), 1e-4f);

        // >120ms 二次受热叠加抬温并拉长冷却时间常数
        float invTauBefore = store.minInvTauOfBlock(0, 0, 0);
        store.addSurfaceHeatAt(0, 0, 0, upMask, origin, 0.55f, 5.5f, 2_000L);
        assertTrue(store.maxInitialTempOfBlock(0, 0, 0) > t1 + 0.08f);
        assertTrue(store.minInvTauOfBlock(0, 0, 0) < invTauBefore);

        // 微体素雕刻 + pruneBlock 裁剪清除全部热点后自动归还槽位
        long[] delta = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(delta, 8, 8, 8);
        store.addCarveHeatAt(5, 5, 5, VoxelBitMath.FULL_BLOCK_MASK, delta, delta, origin, 0.8f, 4.0f, 2_000L);
        assertEquals(1, store.activeMaskSlotCount());
        assertTrue(store.isHotVoxelSet(5, 5, 5, 9, 8, 8));
        assertFalse(store.isHotVoxelSet(5, 5, 5, 8, 8, 8));

        store.pruneBlock(5, 5, 5, VoxelBitMath.FULL_BLOCK_MASK);
        assertEquals(0, store.activeMaskSlotCount(), "全部热体素被挖空后应归还位图槽");
        assertEquals(1, store.activeBlockCount(), "被完全裁剪的微体素块应从活跃表移除");
    }

    @Test
    void maskPoolOverCapacityRecyclesCleanlyWithoutCrashing() {
        VoxelHeatFieldStore store = new VoxelHeatFieldStore();
        long[] delta = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(delta, 8, 8, 8);
        long now = 5_000L;

        int total = VoxelHeatFieldStore.MAX_MASK_SLOTS + 256;
        for (int i = 0; i < total; i++) {
            store.addCarveHeatAt(i, 64, 0, VoxelBitMath.FULL_BLOCK_MASK, delta, delta, null, 0.8f, 4.0f, now);
        }
        assertEquals(VoxelHeatFieldStore.MAX_MASK_SLOTS, store.activeBlockCount(), "纯微体素槽回收时应同步移除旧条目，零僵尸条目");
        assertEquals(VoxelHeatFieldStore.MAX_MASK_SLOTS, store.activeMaskSlotCount());
        // 最新插入的块必须拥有有效微体素热位
        assertTrue(store.isHotVoxelSet(total - 1, 64, 0, 9, 8, 8));

        // 过期后全部回收
        assertEquals(0, store.purgeExpired(now + 120_000L));
        assertEquals(0, store.activeMaskSlotCount());
    }

    @Test
    void multiSpaceSlotIsolationBoundsSwapRemoveAndFlagsPacking() {
        VoxelHeatFieldStore store = new VoxelHeatFieldStore();
        int upMask = 1 << Direction.UP.get3DDataValue();
        long[] delta = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(delta, 8, 8, 8);
        long now = 10_000L;

        // 两个不同提供者使用相同值的 spaceKey (1L) 必须分入独立空间槽，不得串槽
        VoxelSpaceProvider.ChunkTransform tA = p -> p;
        VoxelSpaceProvider.ChunkTransform tB = p -> p;
        VoxelSpaceProvider providerA = (lvl, cx, cz) -> tA;
        VoxelSpaceProvider providerB = (lvl, cx, cz) -> tB;
        Long sharedId = 1L;

        // 固定地形槽 0 在 (2, 64, 2)
        store.addCarveHeatAt(2, 64, 2, VoxelBitMath.FULL_BLOCK_MASK, delta, delta, null, 0.8f, 4.0f, 1.5f, now);
        // 提供者 A 在 (16000, 64, 0) 与 (16005, 68, 3)
        store.addCarveHeatAt(
            16000, 64, 0, VoxelBitMath.FULL_BLOCK_MASK, delta, delta, null, 0.8f, 4.0f, 1.5f,
            providerA, sharedId, tA, now
        );
        store.addSurfaceHeatAt(
            16005, 68, 3, upMask, null, 0.7f, 4.0f, 2.0f,
            providerA, sharedId, tA, now
        );
        // 提供者 B 使用相同的 Long(1L) 在 (-16000, 70, -5)
        store.addCarveHeatAt(
            -16000, 70, -5, VoxelBitMath.FULL_BLOCK_MASK, delta, delta, null, 0.8f, 4.0f, 1.5f,
            providerB, sharedId, tB, now
        );

        assertEquals(2, store.activeMovingSpaceCount());
        int slot0 = store.spaceSlotOfBlock(2, 64, 2);
        int slotA = store.spaceSlotOfBlock(16000, 64, 0);
        int slotB = store.spaceSlotOfBlock(-16000, 70, -5);
        assertEquals(0, slot0);
        assertTrue(slotA > 0 && slotB > 0 && slotA != slotB, "不同提供者同值 spaceKey 必须分配不同空间槽");
        assertEquals(slotA, store.spaceSlotOfBlock(16005, 68, 3));
        assertEquals(slotA, store.packedSpaceSlotOfBlock(16000, 64, 0));
        assertEquals(slotA, store.packedSpaceSlotOfBlock(16005, 68, 3));
        assertEquals(slotB, store.packedSpaceSlotOfBlock(-16000, 70, -5));

        // 槽 0 包围盒不得被船厂远坐标污染
        assertEquals(2, store.boundsMinX());
        assertEquals(2, store.boundsMaxX());
        assertEquals(16000, store.spaceBoundsMinX(slotA));
        assertEquals(16005, store.spaceBoundsMaxX(slotA));
        assertEquals(64, store.spaceBoundsMinY(slotA));
        assertEquals(68, store.spaceBoundsMaxY(slotA));

        // GPU 打包校验：spaceSlot 与 maskSlot 连续位布局互不破坏
        store.packMetaRow(0);
        int[] meta = store.gpuMetaStaging();
        int[] gpuHash = store.rebuildGpuHashTableIfDirty();
        int h = VoxelHeatFieldStore.hashBlock(16000, 64, 0);
        boolean foundA = false;
        for (int probe = 0; probe < 12; probe++) {
            int stored = gpuHash[(h + probe) & VoxelHeatFieldStore.HASH_MASK];
            if (stored == 0) break;
            int off = (stored - 1) * VoxelHeatFieldStore.META_INTS_PER_ENTRY;
            if (meta[off] == 16000 && meta[off + 1] == 64 && meta[off + 2] == 0) {
                int fw = meta[off + 3];
                assertEquals(slotA, fw >>> 27, "GLSL flags >> 27 必须还原精确空间槽");
                assertTrue((fw & VoxelHeatFieldStore.FLAG_HAS_VOXEL_MASK) != 0);
                foundA = true;
                break;
            }
        }
        assertTrue(foundA);

        // pruneBlock 在同时有 surface + carve 时释放位图槽不得清除 spaceSlot
        store.addSurfaceHeatAt(16000, 64, 0, upMask, null, 0.7f, 4.0f, 1.5f, providerA, sharedId, tA, now);
        store.pruneBlock(16000, 64, 0, VoxelBitMath.FULL_BLOCK_MASK);
        assertEquals(slotA, store.packedSpaceSlotOfBlock(16000, 64, 0), "pruneBlock 归还位图槽不得清零 spaceSlot");

        // 删除边界块后单遍刷新包围盒收缩回剩余块，并校验 swap-remove 同步搬移 entrySpaceSlot
        store.removeBlock(16005, 68, 3);
        assertEquals(1, store.spaceBlockCount(slotA));
        assertEquals(16000, store.spaceBoundsMinX(slotA));
        assertEquals(16000, store.spaceBoundsMaxX(slotA));
        assertEquals(slotB, store.spaceSlotOfBlock(-16000, 70, -5), "swap-remove 后末尾条目的空间槽必须保持正确");

        // 同坐标跨空间复用（地块回收）：将 (16000, 64, 0) 迁至 providerB，原 slotA 计数归零并释放全部引用
        store.addSurfaceHeatAt(16000, 64, 0, upMask, null, 0.7f, 4.0f, 1.5f, providerB, sharedId, tB, now + 500L);
        assertEquals(0, store.spaceBlockCount(slotA));
        assertNull(store.spaceProvider(slotA), "空间槽归零后必须释放 provider 引用");
        assertNull(store.spaceKey(slotA), "空间槽归零后必须释放 spaceKey 引用");
        assertNull(store.spaceTransform(slotA), "空间槽归零后必须释放 transform 引用");
        assertEquals(1, store.activeMovingSpaceCount());
        assertEquals(slotB, store.spaceSlotOfBlock(16000, 64, 0));
        assertEquals(slotB, store.packedSpaceSlotOfBlock(16000, 64, 0));

        // removeChunk 整区块回收
        store.removeChunk(16000 >> 4, 0);
        assertEquals(-1, store.spaceSlotOfBlock(16000, 64, 0));
        assertEquals(1, store.spaceBlockCount(slotB));
    }

    @Test
    void movingSpaceCapacityPurgesExpiredBeforeRejectingOverflow() {
        VoxelHeatFieldStore store = new VoxelHeatFieldStore();
        int upMask = 1 << Direction.UP.get3DDataValue();
        VoxelSpaceProvider.ChunkTransform t = p -> p;
        VoxelSpaceProvider provider = (lvl, cx, cz) -> t;
        long now = 10_000L;

        // 填满全部 31 个移动子空间槽（第 1 个使用短冷却寿命，其余长寿命）
        store.addSurfaceHeatAt(1000, 64, 0, upMask, null, 0.5f, 0.5f, 1.0f, provider, "ship-short", t, now);
        for (int i = 1; i < VoxelHeatFieldStore.MAX_MOVING_SPACES; i++) {
            store.addSurfaceHeatAt(1000 + i * 32, 64, 0, upMask, null, 0.8f, 10.0f, 1.0f, provider, "ship-" + i, t, now);
        }
        assertEquals(VoxelHeatFieldStore.MAX_MOVING_SPACES, store.activeMovingSpaceCount());

        // 全部仍存活时，第 32 个子空间安全拒绝且不崩溃、不影响固定地形槽 0
        store.addSurfaceHeatAt(5000, 64, 0, upMask, null, 0.8f, 10.0f, 1.0f, provider, "ship-overflow", t, now + 100L);
        assertEquals(-1, store.spaceSlotOfBlock(5000, 64, 0));
        store.addSurfaceHeatAt(0, 64, 0, upMask, null, 0.8f, 10.0f, 1.0f, now + 100L);
        assertEquals(0, store.spaceSlotOfBlock(0, 64, 0), "移动空间槽满时不得影响固定地形槽 0");

        // 等待 ship-short 冷却过期后，新增子空间应自动先 purgeExpired 腾槽并成功插入
        store.addSurfaceHeatAt(6000, 64, 0, upMask, null, 0.8f, 10.0f, 1.0f, provider, "ship-reclaimed", t, now + 20_000L);
        assertTrue(store.spaceSlotOfBlock(6000, 64, 0) > 0, "满槽前应先回收已过期的子空间槽");
        assertEquals(-1, store.spaceSlotOfBlock(1000, 64, 0));
    }
}
