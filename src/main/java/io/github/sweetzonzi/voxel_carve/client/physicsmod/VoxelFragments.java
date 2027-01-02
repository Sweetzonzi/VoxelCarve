package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.util.RandomSource;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;

/** 客户端为单个 16³ 方块分割剩余材料。每一片只包含沿面连通的体素。 */
final class VoxelFragments {
    private static final Comparator<int[]> LARGEST_FIRST = Comparator.comparingInt((int[] piece) -> piece.length).reversed();

    private VoxelFragments() {}

    /**
     * 客户端主线程先提取独立材料，再沿随机斜面切分最大的连通片。
     * @param solid 完整模型实心位图，固定 64 个字，只读
     * @param solidCount 完整模型实心体素数，范围 0 到 4096
     * @param holes 最后可见空洞的只读位图
     * @param budget 可用刚体数，耗尽时抑制整格破裂
     * @param random 断面方向的随机源
     * @return 按体积降序的碎片，独立材料超过预算时仅取最大的几片。完整方块返回空值，材料或预算耗尽返回空列表
     */
    static @Nullable List<int[]> split(long[] solid, int solidCount, long[] holes, int budget, RandomSource random) {
        int remaining = VoxelBitMath.countRemainingSolid(solid, holes);
        if (remaining == solidCount) return null;
        if (remaining == 0 || budget <= 0) return List.of();
        BitSet material = BitSet.valueOf(solid);
        material.andNot(BitSet.valueOf(holes));
        var pieces = new ArrayList<int[]>();
        int[] queue = new int[remaining];
        collect(material, pieces, queue);
        pieces.sort(LARGEST_FIRST);
        if (pieces.size() > budget) return List.copyOf(pieces.subList(0, budget));
        int target = Math.min(budget, (int) Math.ceil(Math.sqrt(remaining / 32.0)));
        var other = new BitSet(4096);
        while (pieces.size() < target) {
            int[] largest = pieces.removeFirst();
            if (largest.length < 2) {
                pieces.add(largest);
                break;
            }
            // 沿最宽方向切开，另外两轴给出斜率。过质心的平面使两边都有材料。
            int minX = 15, minY = 15, minZ = 15, maxX = 0, maxY = 0, maxZ = 0;
            for (int i : largest) {
                int x = i & 15, y = (i >>> 4) & 15, z = i >>> 8;
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                minZ = Math.min(minZ, z);
                maxZ = Math.max(maxZ, z);
            }
            int sx = maxX - minX, sy = maxY - minY, sz = maxZ - minZ;
            int nx = random.nextInt(23) - 11, ny = random.nextInt(23) - 11, nz = random.nextInt(23) - 11;
            if (sx >= sy && sx >= sz) nx = 16;
            else if (sy >= sz) ny = 16;
            else nz = 16;
            int sum = 0;
            for (int i : largest) sum += project(i, nx, ny, nz);
            for (int i : largest) {
                (project(i, nx, ny, nz) * largest.length < sum ? material : other).set(i);
            }
            int kept = pieces.size();
            collect(material, pieces, queue);
            collect(other, pieces, queue);
            // 切过孔洞时一刀可能产生多片。预算容不下时保留这片完整的材料。
            if (pieces.size() > budget) {
                pieces.subList(kept, pieces.size()).clear();
                pieces.addFirst(largest);
                break;
            }
            pieces.sort(LARGEST_FIRST);
        }
        return pieces;
    }

    /**
     * 客户端主线程计算体素在断面法线上的整数投影。
     * @param i 局部体素位序，范围 0 到 4095
     * @param nx 法线 X 分量
     * @param ny 法线 Y 分量
     * @param nz 法线 Z 分量
     * @return 未归一化的投影坐标
     */
    private static int project(int i, int nx, int ny, int nz) {
        return (i & 15) * nx + ((i >>> 4) & 15) * ny + (i >>> 8) * nz;
    }

    /**
     * 客户端主线程以六邻域广度优先搜索取出每个连通片，跨行、跨层的位序不相连。
     * @param mask 待处理材料，调用后为空
     * @param out 按搜索次序追加各片的体素位序
     * @param queue 可容纳本格全部剩余体素的工作区
     */
    private static void collect(BitSet mask, List<int[]> out, int[] queue) {
        for (int start = mask.nextSetBit(0); start >= 0; start = mask.nextSetBit(start + 1)) {
            mask.clear(start);
            queue[0] = start;
            int end = 1;
            for (int head = 0; head < end; head++) {
                int v = queue[head];
                for (int shift = 0; shift <= 8; shift += 4) {
                    int c = (v >>> shift) & 15;
                    int step = 1 << shift;
                    if (c > 0 && mask.get(v - step)) {
                        mask.clear(v - step);
                        queue[end++] = v - step;
                    }
                    if (c < 15 && mask.get(v + step)) {
                        mask.clear(v + step);
                        queue[end++] = v + step;
                    }
                }
            }
            out.add(Arrays.copyOf(queue, end));
        }
    }
}
