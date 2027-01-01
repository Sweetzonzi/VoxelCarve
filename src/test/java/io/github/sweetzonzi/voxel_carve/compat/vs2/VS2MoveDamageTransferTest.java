package io.github.sweetzonzi.voxel_carve.compat.vs2;

import io.github.sweetzonzi.voxel_carve.core.BlockVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelHalfCollision;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link VS2MoveDamageTransfer} 的纯逻辑单元测试：
 * <ul>
 *     <li>批量搬运 NBT 编解码往返（含大船厂坐标、焦痕与恢复时刻）；</li>
 *     <li>搬运中心差值的精确整数方块偏移计算；</li>
 *     <li>16×16×16 微体素位图绕 Y 轴 0°/90°/180°/270° 旋转正确性与群封闭性。</li>
 * </ul>
 */
class VS2MoveDamageTransferTest {

    @Test
    void encodeAndDecodeRoundTripPreservesMasksAndMetadata() {
        Long2ObjectOpenHashMap<BlockVoxelDamage> input = new Long2ObjectOpenHashMap<>();
        assertNull(VS2MoveDamageTransfer.encodeMovedDamages(input));

        long[] maskA = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(maskA, 1, 2, 3);
        VoxelBitMath.setBit(maskA, 14, 15, 12);
        BlockPos posA = new BlockPos(12, 64, -35);
        input.put(posA.asLong(), new BlockVoxelDamage(maskA, 2, 1, 123456L, VoxelHalfCollision.UNCHANGED, 9));

        long[] maskB = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(maskB, 0, 0, 0);
        BlockPos posB = new BlockPos(-28999990, 120, 1456789);
        input.put(posB.asLong(), new BlockVoxelDamage(maskB, 1, 1, 0L, VoxelHalfCollision.UNCHANGED, 0));

        CompoundTag encoded = VS2MoveDamageTransfer.encodeMovedDamages(input);
        assertNotNull(encoded);

        Long2ObjectOpenHashMap<BlockVoxelDamage> decoded = VS2MoveDamageTransfer.decodeMovedDamages(encoded);
        assertEquals(2, decoded.size());

        BlockVoxelDamage decA = decoded.get(posA.asLong());
        assertNotNull(decA);
        assertArrayEquals(maskA, decA.carvedMask);
        assertEquals(2, decA.carvedSolidCount);
        assertEquals(123456L, decA.recoverAtGameTime);
        assertEquals(9, decA.scorchLevel);

        BlockVoxelDamage decB = decoded.get(posB.asLong());
        assertNotNull(decB);
        assertArrayEquals(maskB, decB.carvedMask);
        assertEquals(1, decB.carvedSolidCount);
        assertEquals(0L, decB.recoverAtGameTime);
        assertEquals(0, decB.scorchLevel);
    }

    @Test
    void computeIntegerDeltaExactForLargeShipyardOffsets() {
        BlockPos delta = VS2MoveDamageTransfer.computeIntegerDelta(
            2.5, 64.5, 2.5,
            -28999997.5, 64.5, 1234567.5
        );
        assertEquals(new BlockPos(-29000000, 0, 1234565), delta);
    }

    @Test
    void rotateMaskYMatchesDiscreteBlockRotationAndGroupClosure() {
        long[] src = new long[VoxelBitMath.WORD_COUNT];
        // 非对称单点 (lx=2, ly=7, lz=4)
        VoxelBitMath.setBit(src, 2, 7, 4);

        long[] r0 = VS2MoveDamageTransfer.rotateMaskY(src, Rotation.NONE);
        assertArrayEquals(src, r0);

        // CLOCKWISE_90: (x, z) -> (15 - z, x) = (11, 2)
        long[] r90 = VS2MoveDamageTransfer.rotateMaskY(src, Rotation.CLOCKWISE_90);
        assertTrue(VoxelBitMath.isBitSet(r90, 11, 7, 2));
        assertFalse(VoxelBitMath.isBitSet(r90, 2, 7, 4));
        assertEquals(1, VoxelBitMath.countBits(r90));

        // CLOCKWISE_180: (x, z) -> (15 - x, 15 - z) = (13, 11)
        long[] r180 = VS2MoveDamageTransfer.rotateMaskY(src, Rotation.CLOCKWISE_180);
        assertTrue(VoxelBitMath.isBitSet(r180, 13, 7, 11));
        assertArrayEquals(r180, VS2MoveDamageTransfer.rotateMaskY(r90, Rotation.CLOCKWISE_90));

        // COUNTERCLOCKWISE_90: (x, z) -> (z, 15 - x) = (4, 13)
        long[] r270 = VS2MoveDamageTransfer.rotateMaskY(src, Rotation.COUNTERCLOCKWISE_90);
        assertTrue(VoxelBitMath.isBitSet(r270, 4, 7, 13));
        assertArrayEquals(r270, VS2MoveDamageTransfer.rotateMaskY(r180, Rotation.CLOCKWISE_90));

        // 旋转四次回到原位
        assertArrayEquals(src, VS2MoveDamageTransfer.rotateMaskY(r270, Rotation.CLOCKWISE_90));
        assertArrayEquals(src, VS2MoveDamageTransfer.rotateMaskY(r90, Rotation.COUNTERCLOCKWISE_90));
    }

    @Test
    void rotateDamageYPreservesMetadata() {
        long[] src = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(src, 1, 5, 2);
        BlockVoxelDamage dmg = new BlockVoxelDamage(src, 1, 1, 999L, VoxelHalfCollision.UNCHANGED, 7);

        BlockVoxelDamage rotated = VS2MoveDamageTransfer.rotateDamageY(dmg, Rotation.CLOCKWISE_90);
        assertTrue(VoxelBitMath.isBitSet(rotated.carvedMask, 13, 5, 1));
        assertEquals(1, rotated.carvedSolidCount);
        assertEquals(999L, rotated.recoverAtGameTime);
        assertEquals(7, rotated.scorchLevel);
    }
}
