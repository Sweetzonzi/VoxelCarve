package io.github.sweetzonzi.voxel_carve.core;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.ArrayVoxelShape;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.NotNull;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * 全局共享的 {@code BlockState -> 16³ 原始实心掩码} 与 {@code 2×2×2 原始半格象限计数} 缓存。
 * <p>
 * 线程安全，供主线程与任意工作线程共用；所有完整方块共享同一个 {@link VoxelBitMath#FULL_BLOCK_MASK} 单例。
 */
public final class VoxelSolidMaskCache {

    public static final int HALF_VOXEL_NONE = 0;
    public static final int HALF_VOXEL_FULL = 0xFF;

    private static final int[] FULL_OCTANT_COUNTS = new int[8];
    private static final int[] EMPTY_OCTANT_COUNTS = new int[8];

    static {
        Arrays.fill(FULL_OCTANT_COUNTS, 512);
    }

    public static final class Entry {
        public final long[] mask;
        public final int solidCount;
        public final boolean isFullCube;
        /** XZ 全覆盖、从底部连续实心的平顶高度，单位 1/16 格。其他形状为 0。 */
        public final int flatTop16;
        /**
         * 原始 8-bit 半格掩码，位序为 {@code (sy << 2) | (sz << 1) | sx}。
         * {@code 0} 表示空碰撞或非半格对齐的复杂方块（栅栏/玻璃板/地毯等），这类方块不参与 2×2×2 半格碰撞变形。
         */
        public final int origHalfMask;
        /** 8 个 0.5m³ 象限各自原始实心微体素数（满块均为 512）。 */
        public final int[] origOctantCounts;

        public Entry(long[] mask, int solidCount, boolean isFullCube, int origHalfMask, int[] origOctantCounts) {
            this.mask = mask;
            this.solidCount = solidCount;
            this.isFullCube = isFullCube;
            this.flatTop16 = isFullCube ? 16 : flatHeight(mask, solidCount);
            this.origHalfMask = origHalfMask;
            this.origOctantCounts = origOctantCounts;
        }
    }

    private static final Entry FULL_ENTRY = new Entry(
        VoxelBitMath.FULL_BLOCK_MASK,
        VoxelBitMath.VOXEL_COUNT,
        true,
        HALF_VOXEL_FULL,
        FULL_OCTANT_COUNTS
    );
    private static final Entry EMPTY_ENTRY = new Entry(
        VoxelBitMath.EMPTY_MASK,
        0,
        false,
        HALF_VOXEL_NONE,
        EMPTY_OCTANT_COUNTS
    );

    private static final ConcurrentHashMap<BlockState, Entry> CACHE = new ConcurrentHashMap<>();

    private VoxelSolidMaskCache() {
    }

    public static @NotNull Entry get(@NotNull BlockState state) {
        return CACHE.computeIfAbsent(state, VoxelSolidMaskCache::compute);
    }

    public static long @NotNull [] getMask(@NotNull BlockState state) {
        return get(state).mask;
    }

    public static int getSolidCount(@NotNull BlockState state) {
        return get(state).solidCount;
    }

    public static boolean isFullCube(@NotNull BlockState state) {
        return get(state).isFullCube;
    }

    public static void clear() {
        CACHE.clear();
    }

    /**
     * 资源加载线程将单格的 16³ 材料同时烘焙为碰撞形状和战损基底。相同形状可由多个状态共享。
     * @param material 按 x + 16y + 256z 寻址的本格实心体素，范围 0 至 4095
     * @return 持有独立材料快照的碰撞形状
     */
    public static VoxelShape gridShape(BitSet material) {
        if (material.length() > VoxelBitMath.VOXEL_COUNT) throw new IllegalArgumentException("Grid exceeds 16³");
        var cells = new BitSetDiscreteVoxelShape(16, 16, 16);
        for (int i = material.nextSetBit(0); i >= 0; i = material.nextSetBit(i + 1)) {
            cells.fill(i & 15, (i >> 4) & 15, i >> 8);
        }
        return new GridShape(cells, material);
    }

    private static final class GridShape extends ArrayVoxelShape {
        private static final double[] COORDS = IntStream.rangeClosed(0, 16).mapToDouble(i -> i / 16.0).toArray();
        private final Entry entry;

        /**
         * 资源加载线程保留精确掩码，仅整象限构成的模型参与半格碰撞更新。
         * @param cells Minecraft 坐标顺序的碰撞网格
         * @param material 相同几何的战损位图
         */
        private GridShape(BitSetDiscreteVoxelShape cells, BitSet material) {
            super(cells, COORDS, COORDS, COORDS);
            long[] mask = Arrays.copyOf(material.toLongArray(), VoxelBitMath.WORD_COUNT);
            int[] counts = VoxelHalfCollision.countOctants(mask);
            int halves = 0;
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] == 0) continue;
                if (counts[i] != 512) {
                    halves = HALF_VOXEL_NONE;
                    break;
                }
                halves |= 1 << i;
            }
            entry = new Entry(mask, material.cardinality(), false, halves,
                    halves == HALF_VOXEL_NONE ? EMPTY_OCTANT_COUNTS : counts);
        }
    }

    private static Entry compute(BlockState state) {
        if (state.isAir()) return EMPTY_ENTRY;
        if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return FULL_ENTRY;
        }
        VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty());
        if (shape.isEmpty()) return EMPTY_ENTRY;
        if (shape instanceof GridShape grid) return grid.entry;
        List<AABB> aabbs = shape.toAabbs();
        long[] mask = VoxelBitMath.rasterizeAabbs(aabbs);
        if (mask == VoxelBitMath.EMPTY_MASK) return EMPTY_ENTRY;
        if (mask == VoxelBitMath.FULL_BLOCK_MASK) return FULL_ENTRY;

        int origHalfMask = computeHalfVoxelMask(aabbs);
        int[] octCounts = origHalfMask != HALF_VOXEL_NONE
            ? VoxelHalfCollision.countOctants(mask)
            : EMPTY_OCTANT_COUNTS;
        return new Entry(mask, VoxelBitMath.countBits(mask), false, origHalfMask, octCounts);
    }

    private static int flatHeight(long[] mask, int count) {
        if (count == 0 || (count & 255) != 0) return 0;
        int layers = count >>> 8;
        // Each word holds four 16-bit X rows at consecutive heights.
        for (int i = 0; i < mask.length; i++) {
            int rows = layers - (i & 3) * 4;
            long expected = rows >= 4 ? -1L : rows <= 0 ? 0L : (1L << (rows * 16)) - 1;
            if (mask[i] != expected) return 0;
        }
        return layers;
    }

    private static int computeHalfVoxelMask(List<AABB> aabbs) {
        if (aabbs.isEmpty()) return HALF_VOXEL_NONE;
        int mask = 0;
        for (AABB aabb : aabbs) {
            int x0 = halfGridCoord(aabb.minX);
            int x1 = halfGridCoord(aabb.maxX);
            int y0 = halfGridCoord(aabb.minY);
            int y1 = halfGridCoord(aabb.maxY);
            int z0 = halfGridCoord(aabb.minZ);
            int z1 = halfGridCoord(aabb.maxZ);
            if (x0 < 0 || x1 < 0 || y0 < 0 || y1 < 0 || z0 < 0 || z1 < 0) return HALF_VOXEL_NONE;
            if (x1 <= x0 || y1 <= y0 || z1 <= z0) continue;
            for (int sy = y0; sy < y1; sy++) {
                for (int sz = z0; sz < z1; sz++) {
                    for (int sx = x0; sx < x1; sx++) {
                        mask |= (1 << ((sy << 2) | (sz << 1) | sx));
                    }
                }
            }
        }
        return mask;
    }

    private static int halfGridCoord(double value) {
        if (value == 0.0) return 0;
        if (value == 0.5) return 1;
        if (value == 1.0) return 2;
        return -1;
    }
}
