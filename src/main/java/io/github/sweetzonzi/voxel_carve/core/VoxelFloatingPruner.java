package io.github.sweetzonzi.voxel_carve.core;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;

/**
 * 16×16×16 单方块微体素悬空碎渣与悬针毛刺清理器（纯 64-bit 位并行，无内层 4096 循环）。
 */
public final class VoxelFloatingPruner {

    private static final int WORDS = VoxelBitMath.WORD_COUNT;
    private static final long MASK_X0 = 0x0001_0001_0001_0001L;
    private static final long MASK_X15 = 0x8000_8000_8000_8000L;
    private static final long NOT_X0 = ~MASK_X0;
    private static final long NOT_X15 = ~MASK_X15;
    private static final long ROW0_MASK = 0x0000_0000_0000_FFFFL;
    private static final long ROW3_MASK = 0xFFFF_0000_0000_0000L;

    /**
     * 邻块支撑查询接口（索引顺序：0=-X, 1=+X, 2=-Y, 3=+Y, 4=-Z, 5=+Z）。
     */
    @FunctionalInterface
    public interface NeighborSupportProvider {
        @Nullable long[] getNeighborRemainingSolid(int dirIndex);
    }

    private VoxelFloatingPruner() {
    }

    public static long @Nullable [] computePruneDelta(
        long @NotNull [] originalSolid,
        long @NotNull [] currentHoles,
        @NotNull NeighborSupportProvider neighbors
    ) {
        long[] remaining = new long[WORDS];
        int initialRemCount = 0;
        for (int w = 0; w < WORDS; w++) {
            long r = originalSolid[w] & ~currentHoles[w];
            remaining[w] = r;
            if (r != 0L) initialRemCount += Long.bitCount(r);
        }
        if (initialRemCount == 0) return null;

        long[] extXm = new long[WORDS];
        long[] extXp = new long[WORDS];
        long[] extYm = new long[WORDS];
        long[] extYp = new long[WORDS];
        long[] extZm = new long[WORDS];
        long[] extZp = new long[WORDS];
        boolean hasAnyNeighborBlock = false;

        long[] n0 = neighbors.getNeighborRemainingSolid(0);
        if (n0 != null) {
            hasAnyNeighborBlock = true;
            if (n0 == VoxelBitMath.FULL_BLOCK_MASK) {
                Arrays.fill(extXm, MASK_X0);
            } else {
                for (int w = 0; w < WORDS; w++) extXm[w] = (n0[w] >>> 15) & MASK_X0;
            }
        }
        long[] n1 = neighbors.getNeighborRemainingSolid(1);
        if (n1 != null) {
            hasAnyNeighborBlock = true;
            if (n1 == VoxelBitMath.FULL_BLOCK_MASK) {
                Arrays.fill(extXp, MASK_X15);
            } else {
                for (int w = 0; w < WORDS; w++) extXp[w] = (n1[w] & MASK_X0) << 15;
            }
        }
        long[] n2 = neighbors.getNeighborRemainingSolid(2);
        if (n2 != null) {
            hasAnyNeighborBlock = true;
            if (n2 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int lz = 0; lz < 16; lz++) extYm[lz << 2] = ROW0_MASK;
            } else {
                for (int lz = 0; lz < 16; lz++) {
                    int base = lz << 2;
                    extYm[base] = n2[base + 3] >>> 48;
                }
            }
        }
        long[] n3 = neighbors.getNeighborRemainingSolid(3);
        if (n3 != null) {
            hasAnyNeighborBlock = true;
            if (n3 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int lz = 0; lz < 16; lz++) extYp[(lz << 2) + 3] = ROW3_MASK;
            } else {
                for (int lz = 0; lz < 16; lz++) {
                    int base = lz << 2;
                    extYp[base + 3] = (n3[base] & ROW0_MASK) << 48;
                }
            }
        }
        long[] n4 = neighbors.getNeighborRemainingSolid(4);
        if (n4 != null) {
            hasAnyNeighborBlock = true;
            if (n4 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int yg = 0; yg < 4; yg++) extZm[yg] = -1L;
            } else {
                System.arraycopy(n4, 60, extZm, 0, 4);
            }
        }
        long[] n5 = neighbors.getNeighborRemainingSolid(5);
        if (n5 != null) {
            hasAnyNeighborBlock = true;
            if (n5 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int yg = 0; yg < 4; yg++) extZp[60 + yg] = -1L;
            } else {
                System.arraycopy(n5, 0, extZp, 60, 4);
            }
        }

        // 阶段 1：1 轮 6-邻域悬针/孤点修剪（保留邻域数 >= 2 的体素）
        long[] afterNeedle = new long[WORDS];
        for (int w = 0; w < WORDS; w++) {
            long v = remaining[w];
            if (v == 0L) continue;
            int yGroup = w & 3;
            int lz = w >>> 2;

            long a = ((v << 1) & NOT_X0) | extXm[w];
            long b = ((v >>> 1) & NOT_X15) | extXp[w];
            long c = (v << 16) | (yGroup > 0 ? remaining[w - 1] >>> 48 : extYm[w]);
            long d = (v >>> 16) | (yGroup < 3 ? remaining[w + 1] << 48 : extYp[w]);
            long e = lz > 0 ? remaining[w - 4] : extZm[w];
            long f = lz < 15 ? remaining[w + 4] : extZp[w];

            long one = a;
            long two = 0L;
            two |= (one & b); one |= b;
            two |= (one & c); one |= c;
            two |= (one & d); one |= d;
            two |= (one & e); one |= e;
            two |= (one & f);

            afterNeedle[w] = v & two;
        }

        // 阶段 2：位并行 6-邻域连通性 Flood-Fill
        long[] kept = new long[WORDS];
        if (hasAnyNeighborBlock) {
            boolean anyAnchor = false;
            for (int w = 0; w < WORDS; w++) {
                long anchor = afterNeedle[w] & (extXm[w] | extXp[w] | extYm[w] | extYp[w] | extZm[w] | extZp[w]);
                kept[w] = anchor;
                if (anchor != 0L) anyAnchor = true;
            }
            if (anyAnchor) {
                floodFill6(kept, afterNeedle);
            }
        } else {
            keepLargestComponent6(afterNeedle, kept);
        }

        long[] delta = null;
        for (int w = 0; w < WORDS; w++) {
            long removed = remaining[w] & ~kept[w];
            if (removed != 0L) {
                if (delta == null) delta = new long[WORDS];
                delta[w] = removed;
            }
        }
        return delta;
    }

    private static void floodFill6(long[] reached, long[] domain) {
        while (true) {
            boolean changed = false;
            for (int w = 0; w < WORDS; w++) {
                long dom = domain[w];
                if (dom == 0L) continue;
                long cur = reached[w];
                if (cur == dom) continue;
                int yGroup = w & 3;
                int lz = w >>> 2;

                long expanded = cur;
                expanded |= ((cur << 1) & NOT_X0);
                expanded |= ((cur >>> 1) & NOT_X15);
                expanded |= (cur << 16);
                expanded |= (cur >>> 16);
                if (yGroup > 0) expanded |= (reached[w - 1] >>> 48);
                if (yGroup < 3) expanded |= (reached[w + 1] << 48);
                if (lz > 0) expanded |= reached[w - 4];
                if (lz < 15) expanded |= reached[w + 4];

                long next = expanded & dom;
                if (next != cur) {
                    reached[w] = next;
                    changed = true;
                }
            }
            if (!changed) break;
            changed = false;
            for (int w = WORDS - 1; w >= 0; w--) {
                long dom = domain[w];
                if (dom == 0L) continue;
                long cur = reached[w];
                if (cur == dom) continue;
                int yGroup = w & 3;
                int lz = w >>> 2;

                long expanded = cur;
                expanded |= ((cur << 1) & NOT_X0);
                expanded |= ((cur >>> 1) & NOT_X15);
                expanded |= (cur << 16);
                expanded |= (cur >>> 16);
                if (yGroup > 0) expanded |= (reached[w - 1] >>> 48);
                if (yGroup < 3) expanded |= (reached[w + 1] << 48);
                if (lz > 0) expanded |= reached[w - 4];
                if (lz < 15) expanded |= reached[w + 4];

                long next = expanded & dom;
                if (next != cur) {
                    reached[w] = next;
                    changed = true;
                }
            }
            if (!changed) break;
        }
    }

    private static void keepLargestComponent6(long[] domain, long[] outBest) {
        long[] unvisited = domain.clone();
        long[] comp = new long[WORDS];
        int bestCount = 0;

        while (true) {
            int seedWord = -1;
            long seedBit = 0L;
            for (int w = 0; w < WORDS; w++) {
                long u = unvisited[w];
                if (u != 0L) {
                    seedWord = w;
                    seedBit = u & -u;
                    break;
                }
            }
            if (seedWord < 0) break;

            Arrays.fill(comp, 0L);
            comp[seedWord] = seedBit;
            floodFill6(comp, unvisited);

            int count = 0;
            for (int w = 0; w < WORDS; w++) {
                long c = comp[w];
                if (c != 0L) {
                    count += Long.bitCount(c);
                    unvisited[w] &= ~c;
                }
            }
            if (count > bestCount) {
                bestCount = count;
                System.arraycopy(comp, 0, outBest, 0, WORDS);
            }
        }
    }
}
