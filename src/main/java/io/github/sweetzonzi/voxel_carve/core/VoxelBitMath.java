package io.github.sweetzonzi.voxel_carve.core;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * 16×16×16 块内微体素位图、紧凑游程编解码与世界坐标确定性哈希工具。
 * <p>
 * 索引编码：{@code index = lx + (ly << 4) + (lz << 8)}（0..4095），存储为 {@code long[64]}（512 字节）。
 */
public final class VoxelBitMath {

    public static final int GRID_SIZE = 16;
    public static final int VOXEL_COUNT = GRID_SIZE * GRID_SIZE * GRID_SIZE; // 4096
    public static final int WORD_COUNT = VOXEL_COUNT / 64; // 64
    public static final double VOXEL_SIZE = 1.0 / GRID_SIZE; // 0.0625
    public static final float VOXEL_SIZE_F = 1.0f / GRID_SIZE;

    /** 完整方块的只读实心掩码单例（全部 4096 位为 1）。 */
    public static final long[] FULL_BLOCK_MASK = new long[WORD_COUNT];

    /** 空掩码单例（全部 4096 位为 0）。 */
    public static final long[] EMPTY_MASK = new long[WORD_COUNT];

    static {
        Arrays.fill(FULL_BLOCK_MASK, -1L);
    }

    private VoxelBitMath() {
    }

    public static int index(int lx, int ly, int lz) {
        return lx + (ly << 4) + (lz << 8);
    }

    /** 与 16³ Section 内方块相对索引一致的位编码（{@code lx + (ly << 4) + (lz << 8)}）。 */
    public static int sectionLocalIndex(int lx, int ly, int lz) {
        return lx + (ly << 4) + (lz << 8);
    }

    public static boolean isInside(int coord) {
        return coord >= 0 && coord < GRID_SIZE;
    }

    public static boolean isBitSet(long @Nullable [] mask, int index) {
        if (mask == null) return false;
        int word = index >>> 6;
        if (word >= mask.length) return false;
        return (mask[word] & (1L << (index & 63))) != 0L;
    }

    public static boolean isBitSet(long @Nullable [] mask, int lx, int ly, int lz) {
        if (!isInside(lx) || !isInside(ly) || !isInside(lz)) return false;
        return isBitSet(mask, index(lx, ly, lz));
    }

    public static void setBit(long @NotNull [] mask, int index) {
        int word = index >>> 6;
        mask[word] |= (1L << (index & 63));
    }

    public static void setBit(long @NotNull [] mask, int lx, int ly, int lz) {
        setBit(mask, index(lx, ly, lz));
    }

    /** 将方块的一组 AABB 栅格化到 16×16×16 实心掩码。 */
    public static long @NotNull [] rasterizeAabbs(@NotNull List<AABB> aabbs) {
        if (aabbs.isEmpty()) return EMPTY_MASK;
        long[] mask = new long[WORD_COUNT];
        int filled = 0;
        for (AABB box : aabbs) {
            int minX = rasterMin(box.minX);
            int maxX = rasterMax(box.maxX);
            int minY = rasterMin(box.minY);
            int maxY = rasterMax(box.maxY);
            int minZ = rasterMin(box.minZ);
            int maxZ = rasterMax(box.maxZ);
            if (minX >= maxX || minY >= maxY || minZ >= maxZ) continue;
            for (int z = minZ; z < maxZ; z++) {
                for (int y = minY; y < maxY; y++) {
                    int base = (y << 4) + (z << 8);
                    for (int x = minX; x < maxX; x++) {
                        int idx = base + x;
                        int w = idx >>> 6;
                        long bit = 1L << (idx & 63);
                        if ((mask[w] & bit) == 0L) {
                            mask[w] |= bit;
                            filled++;
                        }
                    }
                }
            }
        }
        if (filled == 0) return EMPTY_MASK;
        if (filled == VOXEL_COUNT) return FULL_BLOCK_MASK;
        return mask;
    }

    private static int rasterMin(double coord) {
        int v = (int) Math.floor(coord * GRID_SIZE + 1e-6);
        return Math.max(0, Math.min(GRID_SIZE, v));
    }

    private static int rasterMax(double coord) {
        int v = (int) Math.ceil(coord * GRID_SIZE - 1e-6);
        return Math.max(0, Math.min(GRID_SIZE, v));
    }

    /** 统计掩码中置 1 的总位数。 */
    public static int countBits(long @NotNull [] mask) {
        int total = 0;
        for (long word : mask) {
            total += Long.bitCount(word);
        }
        return total;
    }

    /** 统计 {@code originalSolid & ~holes} 的剩余实心体素数。 */
    public static int countRemainingSolid(long @NotNull [] originalSolid, long @Nullable [] holes) {
        if (holes == null) return countBits(originalSolid);
        int total = 0;
        int limit = Math.min(originalSolid.length, holes.length);
        for (int w = 0; w < limit; w++) {
            total += Long.bitCount(originalSolid[w] & ~holes[w]);
        }
        for (int w = limit; w < originalSolid.length; w++) {
            total += Long.bitCount(originalSolid[w]);
        }
        return total;
    }

    /** 统计 {@code originalSolid & ~(mainHoles | pendingHoles)} 的剩余实心体素数。 */
    public static int countRemainingSolid(
        long @NotNull [] originalSolid,
        long @Nullable [] mainHoles,
        long @Nullable [] pendingHoles
    ) {
        int total = 0;
        for (int w = 0; w < WORD_COUNT; w++) {
            long solid = originalSolid[w];
            if (solid == 0L) continue;
            long m = (mainHoles != null && w < mainHoles.length) ? mainHoles[w] : 0L;
            long p = (pendingHoles != null && w < pendingHoles.length) ? pendingHoles[w] : 0L;
            total += Long.bitCount(solid & ~(m | p));
        }
        return total;
    }

    /** 判断掩码是否全 0。 */
    public static boolean isAllZero(long @Nullable [] mask) {
        if (mask == null) return true;
        for (long word : mask) {
            if (word != 0L) return false;
        }
        return true;
    }

    /** 截断尾部全 0 的 long，便于网络与 NBT 紧凑存储。 */
    public static long @NotNull [] trimTrailingZeros(long @NotNull [] mask) {
        int lastNonZero = mask.length - 1;
        while (lastNonZero >= 0 && mask[lastNonZero] == 0L) {
            lastNonZero--;
        }
        if (lastNonZero < 0) return new long[0];
        return Arrays.copyOf(mask, lastNonZero + 1);
    }

    /** 将截断后的掩码展开为标准 64 长度数组。 */
    public static long @NotNull [] expandToFull(long @NotNull [] trimmed) {
        long[] full = new long[WORD_COUNT];
        int len = Math.min(trimmed.length, WORD_COUNT);
        System.arraycopy(trimmed, 0, full, 0, len);
        return full;
    }

    /**
     * 基于世界微体素整数坐标的确定性 3D 哈希噪声，返回范围 {@code [-1f, 1f]}。
     * 仅依赖世界坐标与种子，跨方块与跨 Section 边界完全连续。
     */
    public static float signedNoise(int vx, int vy, int vz, int seed) {
        int h = seed;
        h ^= vx * 0x27d4eb2d;
        h = Integer.rotateLeft(h, 13) * 0x165667b1;
        h ^= vy * 0x85ebca6b;
        h = Integer.rotateLeft(h, 15) * 0xc2b2ae35;
        h ^= vz * 0x27d4eb2d;
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        h *= 0xc2b2ae35;
        h ^= (h >>> 16);
        float unit = (h >>> 8) / 8388607.5f - 1.0f;
        return Math.max(-1.0f, Math.min(1.0f, unit));
    }

    /**
     * 双频 3D 连续雕刻噪声（零分配），返回范围 {@code [-1f, 1f]}：
     * 78% 4-体素平滑值噪声 + 22% 1-体素细粒度毛刺。
     */
    public static float fractalCarveNoise(int vx, int vy, int vz, int seed) {
        int cx = vx >> 2;
        int cy = vy >> 2;
        int cz = vz >> 2;
        float fx = ((vx & 3) + 0.5f) * 0.25f;
        float fy = ((vy & 3) + 0.5f) * 0.25f;
        float fz = ((vz & 3) + 0.5f) * 0.25f;
        float ux = fx * fx * (3.0f - 2.0f * fx);
        float uy = fy * fy * (3.0f - 2.0f * fy);
        float uz = fz * fz * (3.0f - 2.0f * fz);

        float c000 = signedNoise(cx, cy, cz, seed);
        float c100 = signedNoise(cx + 1, cy, cz, seed);
        float c010 = signedNoise(cx, cy + 1, cz, seed);
        float c110 = signedNoise(cx + 1, cy + 1, cz, seed);
        float c001 = signedNoise(cx, cy, cz + 1, seed);
        float c101 = signedNoise(cx + 1, cy, cz + 1, seed);
        float c011 = signedNoise(cx, cy + 1, cz + 1, seed);
        float c111 = signedNoise(cx + 1, cy + 1, cz + 1, seed);

        float x00 = c000 + (c100 - c000) * ux;
        float x10 = c010 + (c110 - c010) * ux;
        float x01 = c001 + (c101 - c001) * ux;
        float x11 = c011 + (c111 - c011) * ux;
        float y0 = x00 + (x10 - x00) * uy;
        float y1 = x01 + (x11 - x01) * uy;
        float coarse = y0 + (y1 - y0) * uz;

        float fine = signedNoise(vx, vy, vz, seed ^ 0x517cc1b7);
        float combined = coarse * 0.78f + fine * 0.22f;
        return Math.max(-1.0f, Math.min(1.0f, combined));
    }

    /** 将半径（米，范围 {@code 0..32.7675m}）量化为 0.5mm 精度的无符号 16 位短整型，确保双端逐位一致。 */
    public static short quantizeRadius(float radius) {
        if (!Float.isFinite(radius) || radius <= 0f) return 0;
        int q = Math.max(0, Math.min(65535, Math.round(radius * 2000.0f)));
        return (short) q;
    }

    /** 将 {@link #quantizeRadius(float)} 编码的 16 位定点数还原为米。 */
    public static float dequantizeRadius(short encoded) {
        return (encoded & 0xFFFF) * 0.0005f;
    }

    /** 将 64-long 微体素掩码按 0 游程 + 重复字游程 + 字面量压缩写入缓冲。 */
    public static void writeCompactMask(@NotNull FriendlyByteBuf buf, long @NotNull [] mask) {
        long[] trimmed = trimTrailingZeros(mask);
        if (trimmed.length == 0) {
            buf.writeByte(0);
            return;
        }
        int i = 0;
        int n = trimmed.length;
        while (i < n) {
            long v = trimmed[i];
            if (v == 0L) {
                int run = 1;
                while (i + run < n && run < 63 && trimmed[i + run] == 0L) run++;
                buf.writeByte((1 << 6) | run);
                i += run;
            } else {
                int sameRun = 1;
                while (i + sameRun < n && sameRun < 63 && trimmed[i + sameRun] == v) sameRun++;
                if (sameRun >= 2) {
                    buf.writeByte((2 << 6) | sameRun);
                    buf.writeLong(v);
                    i += sameRun;
                } else {
                    int litRun = 1;
                    while (i + litRun < n && litRun < 63) {
                        long cur = trimmed[i + litRun];
                        if (cur == 0L) break;
                        if (i + litRun + 1 < n && trimmed[i + litRun + 1] == cur) break;
                        litRun++;
                    }
                    buf.writeByte((3 << 6) | litRun);
                    for (int k = 0; k < litRun; k++) {
                        buf.writeLong(trimmed[i + k]);
                    }
                    i += litRun;
                }
            }
        }
        buf.writeByte(0);
    }

    /** 读取 {@link #writeCompactMask} 编码的微体素掩码（空掩码返回长度 0 数组，非空返回 64-long 全长数组）。 */
    public static long @NotNull [] readCompactMask(@NotNull FriendlyByteBuf buf) {
        int firstHeader = buf.readUnsignedByte();
        if (firstHeader == 0) return new long[0];
        long[] out = new long[WORD_COUNT];
        int pos = 0;
        int header = firstHeader;
        while (header != 0) {
            int tag = (header >>> 6) & 3;
            int count = header & 63;
            switch (tag) {
                case 1 -> pos = Math.min(WORD_COUNT, pos + count);
                case 2 -> {
                    long word = buf.readLong();
                    int end = Math.min(WORD_COUNT, pos + count);
                    while (pos < end) out[pos++] = word;
                }
                case 3 -> {
                    for (int k = 0; k < count; k++) {
                        long word = buf.readLong();
                        if (pos < WORD_COUNT) out[pos++] = word;
                    }
                }
                default -> {
                }
            }
            header = buf.readUnsignedByte();
        }
        return out;
    }
}
