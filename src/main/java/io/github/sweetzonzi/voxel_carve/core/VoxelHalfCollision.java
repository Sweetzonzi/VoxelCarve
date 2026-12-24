package io.github.sweetzonzi.voxel_carve.core;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 16³ 微体素空洞 → {@code 2×2×2} 半格（0.5m）碰撞降采样与 256 态预烘焙 {@link VoxelShape} 查表器。
 * <p>
 * 位序：{@code bit = (sy << 2) | (sz << 1) | sx}（0..7），与原版/物理地形半格位序一致。
 */
public final class VoxelHalfCollision {

    /** 哨兵值：不覆写碰撞（未受损、配置禁用、非半格方块，或 8 个象限均未跌破清空阈值）。 */
    public static final int UNCHANGED = -1;

    private static final long LOW_X_HALF_MASK = 0x00FF_00FF_00FF_00FFL;
    private static final long HIGH_X_HALF_MASK = 0xFF00_FF00_FF00_FF00L;

    /** 懒加载 Holder，避免纯 JVM 单元测试提前触发 Minecraft Shapes 静态初始化。 */
    private static final class ShapeTableHolder {
        static final VoxelShape[] SHAPES = new VoxelShape[256];

        static {
            for (int mask = 0; mask < 256; mask++) {
                SHAPES[mask] = buildVoxelShapeForMask(mask);
            }
        }
    }

    private VoxelHalfCollision() {
    }

    public static @NotNull VoxelShape shapeForMask(int mask) {
        return ShapeTableHolder.SHAPES[mask & 0xFF];
    }

    /** 统计原始 16³ 掩码在 8 个 0.5m³ 象限中的实心体素数。 */
    public static int @NotNull [] countOctants(long @NotNull [] solidMask) {
        int[] counts = new int[8];
        int limit = Math.min(solidMask.length, VoxelBitMath.WORD_COUNT);
        for (int w = 0; w < limit; w++) {
            long word = solidMask[w];
            if (word == 0L) continue;
            int baseOct = (((w >>> 1) & 1) << 2) | ((w >>> 5) << 1);
            counts[baseOct] += Long.bitCount(word & LOW_X_HALF_MASK);
            counts[baseOct | 1] += Long.bitCount(word & HIGH_X_HALF_MASK);
        }
        return counts;
    }

    /**
     * 计算受损方块的 8-bit 有效碰撞半格掩码（零分配）。
     *
     * @return 若碰撞未变化（或方块不参与半格碰撞变形、或阈值 {@code <= 0}）返回 {@link #UNCHANGED}（{@code -1}）；
     * 否则返回 {@code 0..254}（至少削掉了 1 个原本实心的 0.5m 象限）。
     */
    public static int computeEffectiveHalfMask(
        @NotNull VoxelSolidMaskCache.Entry solidEntry,
        long @Nullable [] holes,
        float thresholdRatio
    ) {
        if (holes == null || thresholdRatio <= 0f) return UNCHANGED;
        int origMask = solidEntry.origHalfMask;
        if (origMask == VoxelSolidMaskCache.HALF_VOXEL_NONE) return UNCHANGED;

        long[] solid = solidEntry.mask;
        int limit = Math.min(Math.min(solid.length, holes.length), VoxelBitMath.WORD_COUNT);
        int c0 = 0, c1 = 0, c2 = 0, c3 = 0, c4 = 0, c5 = 0, c6 = 0, c7 = 0;

        for (int w = 0; w < limit; w++) {
            long rem = solid[w] & ~holes[w];
            if (rem == 0L) continue;
            int lo = Long.bitCount(rem & LOW_X_HALF_MASK);
            int hi = Long.bitCount(rem & HIGH_X_HALF_MASK);
            switch ((((w >>> 1) & 1) << 1) | (w >>> 5)) {
                case 0 -> { c0 += lo; c1 += hi; }
                case 1 -> { c2 += lo; c3 += hi; }
                case 2 -> { c4 += lo; c5 += hi; }
                default -> { c6 += lo; c7 += hi; }
            }
        }

        int[] origCounts = solidEntry.origOctantCounts;
        int effective = 0;
        if ((origMask & 0x01) != 0 && c0 > origCounts[0] * thresholdRatio) effective |= 0x01;
        if ((origMask & 0x02) != 0 && c1 > origCounts[1] * thresholdRatio) effective |= 0x02;
        if ((origMask & 0x04) != 0 && c2 > origCounts[2] * thresholdRatio) effective |= 0x04;
        if ((origMask & 0x08) != 0 && c3 > origCounts[3] * thresholdRatio) effective |= 0x08;
        if ((origMask & 0x10) != 0 && c4 > origCounts[4] * thresholdRatio) effective |= 0x10;
        if ((origMask & 0x20) != 0 && c5 > origCounts[5] * thresholdRatio) effective |= 0x20;
        if ((origMask & 0x40) != 0 && c6 > origCounts[6] * thresholdRatio) effective |= 0x40;
        if ((origMask & 0x80) != 0 && c7 > origCounts[7] * thresholdRatio) effective |= 0x80;

        return effective == origMask ? UNCHANGED : effective;
    }

    /** 供 {@code BlockStateBaseVoxelCollisionMixin} 在 {@code getCollisionShape} 入口调用（热路径零分配）。 */
    public static @Nullable VoxelShape resolveCollisionShape(@NotNull BlockGetter getter, @NotNull BlockPos pos) {
        if (!(getter instanceof Level level)) return null;
        if (!VoxelBlockClipper.hasAnyDamage(level)) return null;
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return null;
        int mask = getEffectiveHalfMask(level, pos);
        if (mask < 0) return null;
        return ShapeTableHolder.SHAPES[mask & 0xFF];
    }

    /** 判断指定方块是否因 2×2×2 半格降采样而不再是完整实心方块（用于窒息、视线遮挡与透光判据）。 */
    public static boolean isHalfCollisionReduced(@NotNull BlockGetter getter, @NotNull BlockPos pos) {
        return getReducedHalfMaskThreadSafe(getter, pos) >= 0;
    }

    /** 任意线程安全：若目标方块存在至少 1 个贯通顶底的 0.5m×0.5m 竖直空列，返回 {@code true} 允许天光穿透。 */
    public static boolean allowsSkylightPropagation(@NotNull BlockGetter getter, @NotNull BlockPos pos) {
        int mask = getReducedHalfMaskThreadSafe(getter, pos);
        if (mask < 0) return false;
        int blockedCols = (mask & 0x0F) | ((mask >>> 4) & 0x0F);
        return blockedCols != 0x0F;
    }

    private static int getReducedHalfMaskThreadSafe(BlockGetter getter, BlockPos pos) {
        if (!(getter instanceof Level level)) return UNCHANGED;
        if (!VoxelBlockClipper.hasAnyDamage(level)) return UNCHANGED;
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return UNCHANGED;
        if (level instanceof ServerLevel serverLevel) {
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
            return mgr != null ? mgr.getReducedHalfMaskThreadSafe(pos.asLong()) : UNCHANGED;
        }
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        return bridge != null ? bridge.getEffectiveHalfMask(level, pos.getX(), pos.getY(), pos.getZ()) : UNCHANGED;
    }

    /** 双端统一读取已缓存的受损方块有效碰撞半格掩码（未受损或未变形返回 {@link #UNCHANGED}）。 */
    public static int getEffectiveHalfMask(@NotNull Level level, @NotNull BlockPos pos) {
        if (level instanceof ServerLevel serverLevel) {
            if (!serverLevel.getServer().isSameThread()) return UNCHANGED;
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
            return mgr != null ? mgr.getEffectiveHalfMask(pos) : UNCHANGED;
        }
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        return bridge != null ? bridge.getEffectiveHalfMask(level, pos.getX(), pos.getY(), pos.getZ()) : UNCHANGED;
    }

    private static VoxelShape buildVoxelShapeForMask(int mask) {
        if (mask == 0) return Shapes.empty();
        if (mask == 0xFF) return Shapes.block();
        VoxelShape shape = Shapes.empty();
        for (int oct = 0; oct < 8; oct++) {
            if ((mask & (1 << oct)) == 0) continue;
            int sx = oct & 1;
            int sz = (oct >>> 1) & 1;
            int sy = (oct >>> 2) & 1;
            VoxelShape box = Shapes.box(
                sx * 0.5, sy * 0.5, sz * 0.5,
                (sx + 1) * 0.5, (sy + 1) * 0.5, (sz + 1) * 0.5
            );
            shape = Shapes.or(shape, box);
        }
        return shape.optimize();
    }
}
