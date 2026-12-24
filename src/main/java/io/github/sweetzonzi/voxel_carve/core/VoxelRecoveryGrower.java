package io.github.sweetzonzi.voxel_carve.core;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;

/**
 * 16×16×16 单方块微体素 6-邻域向心渐进生长器（纯 64-bit 位并行，双端确定性逐位一致）。
 * <p>
 * 线程安全契约：本类为无状态纯函数工具类，所有公开方法均为线程安全且不修改调用方传入的位图数组。
 * <p>
 * 每走 1 步，将当前剩余实心体素（连同 6 个外部邻块贴合面的实心支撑）向 6-邻域膨胀 1 层，
 * 填补紧邻的空洞微体素：
 * <pre>{@code
 * holes' = holes & ~dilate6(remainingSolid | externalSupport)
 * }</pre>
 * <ul>
 *     <li>细弹孔 1~3 步即可完全合拢，大爆坑 6~10 步由外向内平滑收缩闭合；</li>
 *     <li>空洞轮廓始终连续，客户端 2D 贪心矩形合并依然紧凑，无随机椒盐噪点；</li>
 *     <li>单块单步约 150ns、零内层 4096 循环；即使处于 6 面全空气且块内完全挖空的极端情况，
 *         也会兜底清零，保证有限步内必能闭合而不死锁在待恢复列表。</li>
 * </ul>
 */
public final class VoxelRecoveryGrower {

    /** 每步生长同步淡化的焦黑等级步长（8 步内可将满级 15 淡至 0，与 16³ 腔体闭合节奏匹配）。 */
    public static final int SCORCH_DECAY_PER_STEP = 2;

    private static final int WORDS = VoxelBitMath.WORD_COUNT;
    private static final long MASK_X0 = 0x0001_0001_0001_0001L;
    private static final long MASK_X15 = 0x8000_8000_8000_8000L;
    private static final long NOT_X0 = ~MASK_X0;
    private static final long NOT_X15 = ~MASK_X15;
    private static final long ROW0_MASK = 0x0000_0000_0000_FFFFL;
    private static final long ROW3_MASK = 0xFFFF_0000_0000_0000L;

    /**
     * 单方块向心生长计算结果。
     *
     * @param nextHoles    生长后的新 16³ 空洞位图（独立副本，调用方可安全提交）
     * @param healedVoxels 本次累计闭合的微体素数量
     * @param fullyHealed  若生长后空洞位图已全 0（方块完全复原）则为 {@code true}
     */
    public record GrowResult(long[] nextHoles, int healedVoxels, boolean fullyHealed) {
    }

    private VoxelRecoveryGrower() {
    }

    /**
     * 计算当前空洞位图向前向心生长 {@code steps} 步后的新空洞位图（不修改入参，方便服务端在通过实体防卡死检查后再提交）。
     *
     * @param originalSolid 该方块原始 16³ 实心掩码
     * @param currentHoles  当前空洞掩码
     * @param neighbors     6 个外部邻块的剩余实心支撑查询（顺序同 {@link VoxelFloatingPruner.NeighborSupportProvider}）
     * @param steps         生长步数（{@code >= 1}，小于 1 时自动钳位为 1）
     * @return 包含新空洞位图、本次闭合体素数及是否完全复原标志的 {@link GrowResult}
     */
    public static @NotNull GrowResult computeGrow(
        long @NotNull [] originalSolid,
        long @NotNull [] currentHoles,
        @NotNull VoxelFloatingPruner.NeighborSupportProvider neighbors,
        int steps
    ) {
        int clampedSteps = Math.max(1, steps);
        long[] extSupport = buildExternalBoundarySupport(neighbors);
        long[] holes = currentHoles.clone();
        long[] remaining = new long[WORDS];
        int totalHealed = 0;

        for (int s = 0; s < clampedSteps; s++) {
            boolean anyRemaining = false;
            boolean anyHole = false;
            for (int w = 0; w < WORDS; w++) {
                long orig = originalSolid[w];
                long h = holes[w] & orig;
                holes[w] = h;
                if (h != 0L) anyHole = true;
                long rem = orig & ~h;
                remaining[w] = rem;
                if (rem != 0L) anyRemaining = true;
            }
            if (!anyHole) {
                return new GrowResult(holes, totalHealed, true);
            }

            int healedThisStep = 0;
            for (int w = 0; w < WORDS; w++) {
                long h = holes[w];
                if (h == 0L) continue;

                long r = remaining[w];
                int yGroup = w & 3;
                int lz = w >>> 2;

                long dilated = extSupport[w];
                if (anyRemaining) {
                    dilated |= ((r << 1) & NOT_X0);
                    dilated |= ((r >>> 1) & NOT_X15);
                    dilated |= (r << 16);
                    dilated |= (r >>> 16);
                    if (yGroup > 0) dilated |= (remaining[w - 1] >>> 48);
                    if (yGroup < 3) dilated |= (remaining[w + 1] << 48);
                    if (lz > 0) dilated |= remaining[w - 4];
                    if (lz < 15) dilated |= remaining[w + 4];
                }

                long healedBits = h & dilated;
                if (healedBits != 0L) {
                    holes[w] = h & ~healedBits;
                    healedThisStep += Long.bitCount(healedBits);
                }
            }

            if (healedThisStep == 0) {
                // 极端兜底（例如 collapseRatio=0 且 6 面全空气、块内已完全挖空）：直接清零避免死锁在待恢复列表
                int leftover = VoxelBitMath.countBits(holes);
                Arrays.fill(holes, 0L);
                return new GrowResult(holes, totalHealed + leftover, true);
            }
            totalHealed += healedThisStep;
        }

        boolean fullyHealed = VoxelBitMath.isAllZero(holes);
        return new GrowResult(holes, totalHealed, fullyHealed);
    }

    /**
     * 按步数衰减焦黑烟熏等级（双端确定性公式，结果不低于 0）。
     *
     * @param currentScorch 当前焦黑等级（{@code 0..15}）
     * @param steps         已推进的恢复步数（小于 1 时按 1 处理）
     * @return 衰减后的焦黑等级（{@code >= 0}）
     */
    public static int decayScorchLevel(int currentScorch, int steps) {
        if (currentScorch <= 0) return 0;
        return Math.max(0, currentScorch - Math.max(1, steps) * SCORCH_DECAY_PER_STEP);
    }

    private static long[] buildExternalBoundarySupport(VoxelFloatingPruner.NeighborSupportProvider neighbors) {
        long[] ext = new long[WORDS];

        long[] n0 = neighbors.getNeighborRemainingSolid(0);
        if (n0 != null) {
            if (n0 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int w = 0; w < WORDS; w++) ext[w] |= MASK_X0;
            } else {
                for (int w = 0; w < WORDS; w++) ext[w] |= ((n0[w] >>> 15) & MASK_X0);
            }
        }
        long[] n1 = neighbors.getNeighborRemainingSolid(1);
        if (n1 != null) {
            if (n1 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int w = 0; w < WORDS; w++) ext[w] |= MASK_X15;
            } else {
                for (int w = 0; w < WORDS; w++) ext[w] |= ((n1[w] & MASK_X0) << 15);
            }
        }
        long[] n2 = neighbors.getNeighborRemainingSolid(2);
        if (n2 != null) {
            if (n2 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int lz = 0; lz < 16; lz++) ext[lz << 2] |= ROW0_MASK;
            } else {
                for (int lz = 0; lz < 16; lz++) {
                    int base = lz << 2;
                    ext[base] |= (n2[base + 3] >>> 48);
                }
            }
        }
        long[] n3 = neighbors.getNeighborRemainingSolid(3);
        if (n3 != null) {
            if (n3 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int lz = 0; lz < 16; lz++) ext[(lz << 2) + 3] |= ROW3_MASK;
            } else {
                for (int lz = 0; lz < 16; lz++) {
                    int base = lz << 2;
                    ext[base + 3] |= ((n3[base] & ROW0_MASK) << 48);
                }
            }
        }
        long[] n4 = neighbors.getNeighborRemainingSolid(4);
        if (n4 != null) {
            if (n4 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int yg = 0; yg < 4; yg++) ext[yg] = -1L;
            } else {
                for (int yg = 0; yg < 4; yg++) ext[yg] |= n4[60 + yg];
            }
        }
        long[] n5 = neighbors.getNeighborRemainingSolid(5);
        if (n5 != null) {
            if (n5 == VoxelBitMath.FULL_BLOCK_MASK) {
                for (int yg = 0; yg < 4; yg++) ext[60 + yg] = -1L;
            } else {
                for (int yg = 0; yg < 4; yg++) ext[60 + yg] |= n5[yg];
            }
        }
        return ext;
    }
}
