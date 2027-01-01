package io.github.sweetzonzi.voxel_carve;

import io.github.sweetzonzi.voxel_carve.compat.sable.SableMoveDamageTransfer;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SableMoveDamageTransferTest {

    @Test
    void rotateMaskYMatchesMinecraftRotationAndIsInvertible() {
        long[] mask = new long[VoxelBitMath.WORD_COUNT];
        // 非对称测试点 (x=2, y=7, z=5) 与 (x=0, y=15, z=15)
        VoxelBitMath.setBit(mask, 2, 7, 5);
        VoxelBitMath.setBit(mask, 0, 15, 15);

        assertSame(mask, SableMoveDamageTransfer.rotateMaskY(mask, Rotation.NONE));

        long[] r90 = SableMoveDamageTransfer.rotateMaskY(mask, Rotation.CLOCKWISE_90);
        assertTrue(VoxelBitMath.isBitSet(r90, 10, 7, 2));   // (15 - 5, 7, 2)
        assertTrue(VoxelBitMath.isBitSet(r90, 0, 15, 0));   // (15 - 15, 15, 0)
        assertEquals(2, bitCount(r90));

        long[] r180 = SableMoveDamageTransfer.rotateMaskY(mask, Rotation.CLOCKWISE_180);
        assertTrue(VoxelBitMath.isBitSet(r180, 13, 7, 10)); // (15 - 2, 7, 15 - 5)
        assertTrue(VoxelBitMath.isBitSet(r180, 15, 15, 0)); // (15 - 0, 15, 15 - 15)
        assertEquals(2, bitCount(r180));

        long[] r270 = SableMoveDamageTransfer.rotateMaskY(mask, Rotation.COUNTERCLOCKWISE_90);
        assertTrue(VoxelBitMath.isBitSet(r270, 5, 7, 13));  // (5, 7, 15 - 2)
        assertTrue(VoxelBitMath.isBitSet(r270, 15, 15, 15));// (15, 15, 15 - 0)
        assertEquals(2, bitCount(r270));

        // 顺时针 90° 连续 4 次回到原掩码
        long[] roundTrip = SableMoveDamageTransfer.rotateMaskY(
            SableMoveDamageTransfer.rotateMaskY(
                SableMoveDamageTransfer.rotateMaskY(r90, Rotation.CLOCKWISE_90),
                Rotation.CLOCKWISE_90
            ),
            Rotation.CLOCKWISE_90
        );
        assertArrayEquals(mask, roundTrip);
    }

    private static int bitCount(long[] mask) {
        int count = 0;
        for (long w : mask) count += Long.bitCount(w);
        return count;
    }
}
