package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VoxelHeatOverlayTest {

    @AfterEach
    void cleanup() {
        VoxelHeatOverlayRenderer.INSTANCE.clear();
    }

    @Test
    void sameEventDedupesWithoutBoostingWhileRepeatHitSuperposesInPlace() {
        VoxelHeatOverlayRenderer renderer = VoxelHeatOverlayRenderer.INSTANCE;
        renderer.clear();

        int upMask = 1 << Direction.UP.get3DDataValue();
        Vec3 origin = new Vec3(0.5, 1.5, 0.5);
        float[] first = VoxelDamageMeshBuilder.extractSurfaceMarkHeatQuads(
            VoxelBitMath.FULL_BLOCK_MASK, null, upMask, 0, 0, 0, origin, 0.55f, 4.0f
        );
        float[] second = VoxelDamageMeshBuilder.extractSurfaceMarkHeatQuads(
            VoxelBitMath.FULL_BLOCK_MASK, null, upMask, 0, 0, 0, origin, 0.55f, 5.5f
        );
        assertEquals(16 * VoxelHeatOverlayRenderer.FLOATS_PER_QUAD, first.length);

        // t=1000ms 第一次受热
        renderer.addSurfacePatchAt(0, 0, 0, upMask, first, 0.55f, 1_000L);
        assertEquals(1, renderer.activePatchCount());
        assertEquals(16, renderer.totalActiveQuadCount());
        float initialMaxT = renderer.maxInitialTempOfBlock(0, 0, 0);

        // t=1050ms（<=120ms 同事件多桶重入）：纯去重取最大温度，不得叠双面片也不额外抬温
        renderer.addSurfacePatchAt(0, 0, 0, upMask, first, 0.55f, 1_050L);
        assertEquals(1, renderer.activePatchCount());
        assertEquals(16, renderer.totalActiveQuadCount());
        assertEquals(initialMaxT, renderer.maxInitialTempOfBlock(0, 0, 0), 1e-4f);

        // t=2000ms（>120ms 二次受热冲击）：原地叠加抬温并保留更长时间常数，且面片总数仍维持 16
        float invTauBefore = renderer.minInvTauOfBlock(0, 0, 0);
        renderer.addSurfacePatchAt(0, 0, 0, upMask, second, 0.55f, 2_000L);
        assertEquals(1, renderer.activePatchCount());
        assertEquals(16, renderer.totalActiveQuadCount());
        float boostedMaxT = renderer.maxInitialTempOfBlock(0, 0, 0);
        assertTrue(boostedMaxT > initialMaxT + 0.08f,
            "二次受热应基于残余温度显著抬温: before=" + initialMaxT + ", after=" + boostedMaxT);
        assertTrue(renderer.minInvTauOfBlock(0, 0, 0) < invTauBefore,
            "更长时间常数的新冲击应拉长保留下来的冷却时间常数");
    }

    @Test
    void surfaceMarkAbsorbsEarlierProjectedHoleQuadsWithoutDoubleDrawing() {
        VoxelHeatOverlayRenderer renderer = VoxelHeatOverlayRenderer.INSTANCE;
        renderer.clear();

        // 先对西邻块 (0,0,0) 打通一个 8×8 穿孔，投影到东块 (1,0,0) 的西面
        long[] srcDelta = new long[VoxelBitMath.WORD_COUNT];
        for (int y = 4; y < 12; y++) {
            for (int z = 4; z < 12; z++) {
                VoxelBitMath.setBit(srcDelta, 15, y, z);
            }
        }
        int westMask = 1 << Direction.WEST.get3DDataValue();
        Vec3 origin = new Vec3(0.5, 0.5, 0.5);
        float[] proj = VoxelDamageMeshBuilder.extractProjectedFaceHeatQuads(
            VoxelBitMath.FULL_BLOCK_MASK, null, srcDelta, Direction.EAST, 1, 0, 0, origin, 0.65f, 4.0f
        );
        renderer.addProjectedPatchAt(1, 0, 0, westMask, proj, 0.65f, 1_000L);
        assertEquals(1, renderer.activePatchCount());
        int projQuads = renderer.totalActiveQuadCount();
        assertTrue(projQuads > 0);

        // 1 秒后西邻块整体崩毁，东块 (1,0,0) 西面收到 SurfaceMark 大面接力
        float[] surf = VoxelDamageMeshBuilder.extractSurfaceMarkHeatQuads(
            VoxelBitMath.FULL_BLOCK_MASK, null, westMask, 1, 0, 0, origin, 0.65f, 4.0f
        );
        float surfRawMaxT = 0f;
        for (int off = 0; off < surf.length; off += VoxelHeatOverlayRenderer.FLOATS_PER_QUAD) {
            if (surf[off + 13] > surfRawMaxT) surfRawMaxT = surf[off + 13];
        }
        renderer.addSurfacePatchAt(1, 0, 0, westMask, surf, 0.65f, 2_000L);

        // 旧穿孔投影面片被全部吸收合并，总面片数严格等于 SurfaceMark 的 16 片，且叠加区温度高于单次峰值
        assertEquals(1, renderer.activePatchCount());
        assertEquals(16, renderer.totalActiveQuadCount());
        assertTrue(renderer.maxInitialTempOfBlock(1, 0, 0) > surfRawMaxT + 0.08f,
            "大面接力应吸收旧穿孔投影余温并原地抬温");
    }
}
