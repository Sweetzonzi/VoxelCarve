package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelHalfCollision;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 校验 {@link ClientVoxelDamage#clearChunkInternal} 的清理完整性：
 * 1. 纯表面焦痕 Section 也必须清理 {@code pendingDirtySections} 与受影响计数；
 * 2. 移除含半格碰撞缩减的方块时必须触发客户端碰撞变更回调，未变形方块不误触发；
 * 3. 同步清除被卸载区块的延迟红热与叠画红热条目，且不影响其他区块。
 */
class ClientVoxelDamageClearChunkTest {

    @AfterEach
    void cleanup() {
        ClientVoxelDamage.INSTANCE.clearAllState();
    }

    @Test
    void clearsSurfaceScorchOnlySectionPendingDirtyAndHeatEntries() {
        ClientVoxelDamage client = ClientVoxelDamage.INSTANCE;
        client.clearAllState();

        BlockPos pos = new BlockPos(34, 66, 18); // chunk (2, 1), section (2, 4, 1)
        BlockPos otherPos = new BlockPos(2, 66, 2); // chunk (0, 0)
        long secLong = SectionPos.asLong(pos);
        int localIdx = VoxelBitMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        int upMask = 1 << Direction.UP.get3DDataValue();

        client.applyClientSurfaceScorch(secLong, localIdx, pos, upMask, 8, null);
        VoxelDeferredHeatRenderer.INSTANCE.addSurfaceHeat(
            pos.getX(), pos.getY(), pos.getZ(), upMask, Vec3.atCenterOf(pos), 0.7f, 4.0f, 1.5f
        );
        VoxelDeferredHeatRenderer.INSTANCE.addSurfaceHeat(
            otherPos.getX(), otherPos.getY(), otherPos.getZ(), upMask, Vec3.atCenterOf(otherPos), 0.7f, 4.0f, 1.5f
        );
        float[] quad = VoxelDamageMeshBuilder.extractSurfaceMarkHeatQuads(
            VoxelBitMath.FULL_BLOCK_MASK, null, upMask,
            pos.getX(), pos.getY(), pos.getZ(), Vec3.atCenterOf(pos), 0.7f, 4.0f
        );
        VoxelHeatOverlayRenderer.INSTANCE.addSurfacePatch(pos.getX(), pos.getY(), pos.getZ(), upMask, quad, 0.7f);

        assertTrue(client.affectsSection(pos));
        assertNotNull(client.getSurfaceScorch(pos));
        assertTrue(client.hasPendingDirtySection(secLong));
        assertEquals(2, VoxelDeferredHeatRenderer.INSTANCE.activeBlockCount());
        assertEquals(1, VoxelHeatOverlayRenderer.INSTANCE.activePatchCount());

        List<SectionPos> notified = new ArrayList<>();
        client.clearChunkInternal(new ChunkPos(pos), 0, 8, notified::add);

        assertNull(client.getSurfaceScorch(pos));
        assertFalse(client.affectsSection(pos));
        assertFalse(client.hasPendingDirtySection(secLong), "纯表面焦痕 Section 也必须清理 pendingDirtySections");
        assertTrue(notified.isEmpty(), "无空洞半格碰撞缩减时不应误触发碰撞监听");
        assertEquals(1, VoxelDeferredHeatRenderer.INSTANCE.activeBlockCount(), "应清除本区块延迟红热并保留其他区块");
        assertEquals(0, VoxelHeatOverlayRenderer.INSTANCE.activePatchCount(), "应清除本区块叠画红热");
    }

    @Test
    void notifiesCollisionListenerOnlyForSectionsWithReducedHalfMaskAndPurgesHeat() {
        ClientVoxelDamage client = ClientVoxelDamage.INSTANCE;
        client.clearAllState();

        // 同一区块 (3, 2) 内的两个 Section：sy=4 含半格碰撞变形，sy=5 未改变半格碰撞
        BlockPos reducedPos = new BlockPos(50, 68, 36);
        BlockPos unchangedPos = new BlockPos(50, 84, 36);
        long reducedSec = SectionPos.asLong(reducedPos);
        long unchangedSec = SectionPos.asLong(unchangedPos);
        int localIdx = VoxelBitMath.sectionLocalIndex(reducedPos.getX() & 15, reducedPos.getY() & 15, reducedPos.getZ() & 15);

        long[] holes = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(holes, 8, 8, 8);
        client.storeBlockDamage(reducedSec, localIdx, reducedPos, new ClientVoxelDamage.ClientBlockDamage(holes, 1, 0x0F, 4));
        client.storeBlockDamage(unchangedSec, localIdx, unchangedPos,
            new ClientVoxelDamage.ClientBlockDamage(holes, 2, VoxelHalfCollision.UNCHANGED, 2));

        VoxelDeferredHeatRenderer.INSTANCE.addCarveHeat(
            reducedPos.getX(), reducedPos.getY(), reducedPos.getZ(),
            VoxelBitMath.FULL_BLOCK_MASK, holes, holes, Vec3.atCenterOf(reducedPos), 0.8f, 5.0f, 1.5f
        );

        assertEquals(1, VoxelDeferredHeatRenderer.INSTANCE.activeBlockCount());
        assertTrue(client.hasPendingDirtySection(reducedSec));
        assertTrue(client.hasPendingDirtySection(unchangedSec));

        List<SectionPos> notified = new ArrayList<>();
        client.clearChunkInternal(new ChunkPos(reducedPos), 0, 8, notified::add);

        assertNull(client.get(reducedPos));
        assertNull(client.get(unchangedPos));
        assertFalse(client.affectsSection(reducedPos));
        assertFalse(client.affectsSection(unchangedPos));
        assertFalse(client.hasPendingDirtySection(reducedSec));
        assertFalse(client.hasPendingDirtySection(unchangedSec));
        assertEquals(0, VoxelDeferredHeatRenderer.INSTANCE.activeBlockCount());
        assertEquals(List.of(SectionPos.of(reducedSec)), notified,
            "仅含半格碰撞缩减的 Section 应触发客户端碰撞变更通知");
    }
}
