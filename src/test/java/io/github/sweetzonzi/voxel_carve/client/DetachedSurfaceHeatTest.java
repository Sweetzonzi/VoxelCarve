package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DetachedSurfaceHeatTest {
    /** 测试主线程核对两种地形渲染器的余热查询，验证采样时间和格子隔离。 */
    @Test
    void departingFragmentsSampleResidualHeat() {
        var field = new VoxelHeatFieldStore();
        var patches = VoxelHeatOverlayRenderer.INSTANCE;
        patches.clear();
        try {
            var pos = BlockPos.ZERO;
            var origin = new Vec3(0.5, 1.5, 0.5);
            int up = 1 << Direction.UP.get3DDataValue();
            field.addSurfaceHeatAt(0, 0, 0, up, origin, 0.8f, 4, 1000);
            var faces = VoxelDamageMeshBuilder.extractSurfaceMarkHeatQuads(
                    VoxelBitMath.FULL_BLOCK_MASK, null, up, 0, 0, 0, origin, 0.8f, 4);
            patches.addSurfacePatchAt(0, 0, 0, up, faces, 0.8f, 1000);
            assertEquals(0, field.temperatureAt(pos.above(), 1000));
            assertEquals(0, patches.temperatureAt(pos.above(), 1000));
            assertTrue(field.temperatureAt(pos, 1000) > field.temperatureAt(pos, 2000));
            assertTrue(patches.temperatureAt(pos, 1000) > patches.temperatureAt(pos, 2000));
            assertTrue(field.temperatureAt(pos, 2000) > 0);
            assertTrue(patches.temperatureAt(pos, 2000) > 0);
            field.removeBlock(0, 0, 0);
            patches.removeBlock(pos);
            assertEquals(0, field.temperatureAt(pos, 2000));
            assertEquals(0, patches.temperatureAt(pos, 2000));
        } finally {
            patches.clear();
        }
    }

    /** 测试主线程检查缩小采样网格时的字节序、最大值和精确接触边界。 */
    @Test
    void packedHeatCannotActivateAnAdjacentColdFragment() {
        var field = new FragmentHeatField();
        for (int i = 0; i < 512; i++) {
            int voxel = VoxelBitMath.index((i & 7) * 2, ((i >> 3) & 7) * 2, (i >> 6) * 2);
            int value = 255 - i % 192;
            field.mark(voxel, value / 255f);
            field.mark(voxel, 0.1f);
            assertEquals(0, field.peak(new int[]{voxel + 1, voxel + 16, voxel + 256}));
            assertEquals(value / 255f, field.peak(new int[]{voxel}));
        }
        assertEquals(128, field.packed().length);
        for (int i = 0; i < 512; i++) {
            int word = field.packed()[i / 4];
            assertEquals(255 - i % 192, word >>> (8 * (i % 4)) & 255);
        }
    }

    /** 测试主线程核对残量坍塌、延迟热场和面片路径，只允许紧邻新孔的六个材料体素带热。 */
    @Test
    void hotContactSurvivesDetachmentOnBothTerrainPaths() {
        var solid = VoxelBitMath.FULL_BLOCK_MASK;
        var delta = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(delta, VoxelBitMath.index(7, 8, 12));
        var hot = new long[VoxelBitMath.WORD_COUNT];
        assertTrue(VoxelHeatFieldStore.computeCarveHotMask(solid, delta, delta, hot));
        var cut = new FragmentHeatField();
        cut.addCut(BlockPos.ZERO, null, hot, 0.8f);
        var deferred = new FragmentHeatField();
        var store = new VoxelHeatFieldStore();
        store.addCarveHeatAt(0, 0, 0, solid, delta, delta, null, 0.8f, 4, 1000);
        store.copyHeat(BlockPos.ZERO, 1100, deferred);
        var overlay = new FragmentHeatField();
        var patches = VoxelHeatOverlayRenderer.INSTANCE;
        patches.clear();
        try {
            var faces = VoxelDamageMeshBuilder.extractHeatQuads(solid, delta, delta);
            patches.addSurfacePatchAt(0, 0, 0, 0x3f, faces, 0.8f, 1000);
            patches.copyHeat(BlockPos.ZERO, 1100, overlay);
        } finally {
            patches.clear();
        }
        for (int i = 0; i < 4096; i++) {
            int dist = Math.abs((i & 15) - 7) + Math.abs(((i >> 4) & 15) - 8) + Math.abs((i >> 8) - 12);
            var piece = new int[]{i};
            assertEquals(dist == 1, cut.peak(piece) > 0);
            assertEquals(dist == 1, deferred.peak(piece) > 0);
            assertEquals(dist == 1, overlay.peak(piece) > 0);
        }
    }

    /** 测试主线程检查外表面受热只命中对应最外层，左右相邻的格子互不影响。 */
    @Test
    void exposedFaceStaysInOneLayer() {
        var store = new VoxelHeatFieldStore();
        int up = 1 << Direction.UP.get3DDataValue();
        store.addSurfaceHeatAt(0, 0, 0, up, new Vec3(0.5, 1.5, 0.5), 0.8f, 4, 1000);
        var field = new FragmentHeatField();
        var top = new int[]{VoxelBitMath.index(15, 15, 15)};
        store.copyHeat(BlockPos.ZERO.east(), 1100, field);
        assertEquals(0, field.peak(top));
        store.copyHeat(BlockPos.ZERO, 1100, field);
        assertTrue(field.peak(top) > 0);
        assertEquals(0, field.peak(new int[]{VoxelBitMath.index(15, 14, 15)}));
    }
}
