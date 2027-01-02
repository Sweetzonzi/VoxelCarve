package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.util.RandomSource;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.*;

/** 在测试线程验证每块断片的归属、连通性和总体积。 */
class VoxelFragmentsTest {
    /** 测试线程验证空洞落在模型外时保留完整破裂，材料或预算耗尽时不产生额外刚体。 */
    @Test
    void onlyReplacesActualDamage() {
        long[] shape = new long[VoxelBitMath.WORD_COUNT];
        long[] holes = new long[shape.length];
        shape[12] = 0xFF;
        var random = RandomSource.create(42);
        assertNull(VoxelFragments.split(shape, 8, holes, 32, random));
        holes[11] = -1L;
        assertNull(VoxelFragments.split(shape, 8, holes, 0, random));
        holes[12] = 1;
        assertEquals(0, VoxelFragments.split(shape, 8, holes, 0, random).size());
        holes[12] = -1;
        assertEquals(0, VoxelFragments.split(shape, 8, holes, 12, random).size());
    }

    /** 测试线程检查位序边界，坐标相距一行或一层的单元即使位序连续也必须独立。 */
    @Test
    void neverConnectsAcrossRowsOrLayers() {
        long[] shape = new long[VoxelBitMath.WORD_COUNT];
        long[] holes = new long[shape.length];
        for (int i : new int[]{15, 16, 255, 256, 257, 4095}) VoxelBitMath.setBit(shape, i);
        VoxelBitMath.setBit(holes, 257);
        var pieces = VoxelFragments.split(shape, 6, holes, 12, RandomSource.create(1));
        assertNotNull(pieces);
        assertEquals(5, pieces.size());
        for (var piece : pieces) assertEquals(1, piece.length);
    }

    /** 测试线程检查预算不足时保留较大连通片，且不会因一刀切出过多孤岛而丢失本可保留的材料。 */
    @Test
    void limitsAlreadySeparateIslandsAndKeepsConnectedMaterialWhenCutsOverflow() {
        long[] shape = new long[VoxelBitMath.WORD_COUNT];
        Arrays.fill(shape, -1L);
        long[] holes = new long[shape.length];
        Arrays.fill(holes, -1L);
        holes[0] = ~0b1110011001L;
        var islands = VoxelFragments.split(shape, 4096, holes, 2, RandomSource.create(1));
        assertNotNull(islands);
        assertEquals(2, islands.size());
        assertEquals(3, islands.get(0).length);
        assertEquals(2, islands.get(islands.size() - 1).length);

        // 梳齿只通过底边相连，横切会同时切开多根齿。
        Arrays.fill(holes, -1L);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 13; x += y == 0 ? 1 : 3) {
                int i = x + y * 16;
                holes[i >>> 6] &= ~(1L << (i & 63));
            }
        }
        for (int seed = 0; seed < 16; seed++) {
            var pieces = VoxelFragments.split(shape, 4096, holes, 2, RandomSource.create(seed));
            assertNotNull(pieces);
            assertTrue(pieces.size() <= 2);
            assertEquals(13 + 15 * 5, pieces.stream().mapToInt(piece -> piece.length).sum());
            pieces.forEach(VoxelFragmentsTest::assertConnected);
        }
    }

    /** 测试线程检查两层薄片、厚板及贯穿开口的剩余材料在多组断面下都被恰好分配一次。 */
    @Test
    void conservesEveryOccupiedVoxelAndLeavesHolesEmpty() {
        long[] shape = new long[VoxelBitMath.WORD_COUNT];
        Arrays.fill(shape, -1L);
        for (int layers : new int[]{1, 2, 4, 8, 12, 15}) {
            long[] holes = new long[shape.length];
            Arrays.fill(holes, layers * 4, holes.length, -1L);
            for (int z = 0; z < layers; z++) {
                for (int x = 5; x < 11; x++) {
                    for (int y = 5; y < 11; y++) VoxelBitMath.setBit(holes, x, y, z);
                }
            }
            var expected = BitSet.valueOf(shape);
            expected.andNot(BitSet.valueOf(holes));
            var original = holes.clone();
            for (int seed = 0; seed < 16; seed++) {
                var pieces = VoxelFragments.split(shape, 4096, holes, 12, RandomSource.create(seed));
                assertNotNull(pieces);
                assertTrue(pieces.size() > 1);
                int last = 4096;
                var used = new BitSet(4096);
                for (var piece : pieces) {
                    assertTrue(piece.length > 0 && piece.length <= last);
                    last = piece.length;
                    assertConnected(piece);
                    for (int index : piece) {
                        assertFalse(used.get(index));
                        used.set(index);
                    }
                }
                assertEquals(expected, used);
            }
            assertArrayEquals(original, holes);
            assertTrue(Arrays.stream(shape).allMatch(w -> w == -1L));
        }
    }

    /**
     * 测试线程从任意体素遍历相邻单元，使用显式三维坐标校验六邻域。
     * @param piece 一块非空断片包含的体素位序
     */
    private static void assertConnected(int[] piece) {
        var left = new BitSet(4096);
        for (int i : piece) left.set(i);
        var queue = new ArrayDeque<Integer>();
        queue.add(piece[0]);
        left.clear(piece[0]);
        while (!queue.isEmpty()) {
            int index = queue.remove();
            int x = index % 16, y = index / 16 % 16, z = index / 256;
            for (int step : new int[]{-1, 1, -16, 16, -256, 256}) {
                int next = index + step;
                if (next < 0 || !left.get(next)) continue;
                int distance = Math.abs(next % 16 - x) + Math.abs(next / 16 % 16 - y) + Math.abs(next / 256 - z);
                if (distance == 1) {
                    left.clear(next);
                    queue.add(next);
                }
            }
        }
        assertTrue(left.isEmpty());
    }
}
