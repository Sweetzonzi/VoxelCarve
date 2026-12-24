package io.github.sweetzonzi.voxel_carve.core;

import org.jetbrains.annotations.NotNull;

/**
 * 单个受损方块的 16×16×16 微体素空洞权威状态。
 * <p>
 * 线程安全契约：本实例非线程安全，仅允许在服务端主线程读写；跨线程导出快照时必须通过
 * {@link #copyMask()} 复制位图。
 * <p>
 * 关键不变量：
 * <ul>
 *     <li>{@link #carvedMask} 长度恒为 {@link VoxelBitMath#WORD_COUNT}（64 个 {@code long}，共 4096 位），
 *         位为 1 表示对应微体素已被挖空；</li>
 *     <li>{@link #carvedSolidCount} 与当前方块原始实心掩码和 {@link #carvedMask} 的交集置位数保持一致；</li>
 *     <li>{@link #scorchLevel} 始终钳位在 {@code [0, 15]} 区间；</li>
 *     <li>{@link #recoverAtGameTime} 小于等于 0 表示未排期自动恢复。</li>
 * </ul>
 */
public final class BlockVoxelDamage {

    /** 16×16×16 空洞位图（64 个 {@code long}，位序由 {@link VoxelBitMath#index(int, int, int)} 定义）。 */
    public final long[] carvedMask;

    /** 已从原始实心体素中挖空的微体素数量（用于快速计算剩余实心比例与坍塌阈值）。 */
    public int carvedSolidCount;

    /** 单调递增的本地变更版本号，每次有效雕刻、焦黑加深或渐进恢复后自增。 */
    public int version;

    /** 下一次触发恢复的世界时刻（{@code Level.getGameTime()}）；{@code <= 0} 表示未排期恢复。 */
    public long recoverAtGameTime;

    /** 缓存的 2×2×2 半格碰撞掩码（{@code 0..254} 表示碰撞已变形；{@link VoxelHalfCollision#UNCHANGED} 表示保持原碰撞）。 */
    public int effectiveHalfMask;

    /** 持久化焦黑烟熏等级（{@code 0..15}）。 */
    public int scorchLevel;

    /**
     * 构造一份空白的单方块微体素损伤记录（空洞掩码全 0、版本 1、未排期恢复、碰撞未变形、无焦黑）。
     */
    public BlockVoxelDamage() {
        this(new long[VoxelBitMath.WORD_COUNT], 0, 1, 0L, VoxelHalfCollision.UNCHANGED, 0);
    }

    /**
     * 使用指定初始字段构造单方块微体素损伤记录。
     *
     * @param carvedMask        16×16×16 空洞位图（调用方须保证长度为 {@link VoxelBitMath#WORD_COUNT}）
     * @param carvedSolidCount  已被挖空的原始实心微体素计数
     * @param version           初始变更版本号
     * @param recoverAtGameTime 计划恢复的世界时刻（{@code <= 0} 表示未排期）
     * @param effectiveHalfMask 缓存的 2×2×2 半格碰撞掩码（{@code 0..254} 或 {@link VoxelHalfCollision#UNCHANGED}）
     * @param scorchLevel       初始焦黑等级（自动钳位至 {@code [0, 15]}）
     */
    public BlockVoxelDamage(
        long @NotNull [] carvedMask,
        int carvedSolidCount,
        int version,
        long recoverAtGameTime,
        int effectiveHalfMask,
        int scorchLevel
    ) {
        this.carvedMask = carvedMask;
        this.carvedSolidCount = carvedSolidCount;
        this.version = version;
        this.recoverAtGameTime = recoverAtGameTime;
        this.effectiveHalfMask = effectiveHalfMask;
        this.scorchLevel = Math.max(0, Math.min(15, scorchLevel));
    }

    /**
     * 将增量挖空位图与当前方块原始实心掩码求交后合并进 {@link #carvedMask}，
     * 仅累计新增被挖空的实心微体素并更新 {@link #carvedSolidCount} 与 {@link #version}。
     *
     * @param deltaMask     待合并的增量空洞位图
     * @param originalSolid 当前方块状态的原始 16³ 实心掩码
     * @return 本次实际新增挖空的实心微体素数量（{@code 0} 表示无任何新变化）
     */
    public int mergeCarvedMask(long @NotNull [] deltaMask, long @NotNull [] originalSolid) {
        int newlyCarved = 0;
        int limit = Math.min(Math.min(carvedMask.length, deltaMask.length), originalSolid.length);
        for (int w = 0; w < limit; w++) {
            long effective = deltaMask[w] & originalSolid[w];
            long added = effective & ~carvedMask[w];
            if (added != 0L) {
                carvedMask[w] |= added;
                newlyCarved += Long.bitCount(added);
            }
        }
        if (newlyCarved > 0) {
            carvedSolidCount += newlyCarved;
            version++;
        }
        return newlyCarved;
    }

    /**
     * 按给定原始实心掩码重新统计 {@link #carvedSolidCount}（用于区块读盘校准或渐进恢复后同步计数）。
     *
     * @param originalSolid 当前方块状态的原始 16³ 实心掩码
     * @return 重算后的已挖空实心微体素数量
     */
    public int recomputeCarvedSolidCount(long @NotNull [] originalSolid) {
        int count = 0;
        int limit = Math.min(carvedMask.length, originalSolid.length);
        for (int w = 0; w < limit; w++) {
            count += Long.bitCount(carvedMask[w] & originalSolid[w]);
        }
        carvedSolidCount = count;
        return count;
    }

    /**
     * 根据当前空洞位图与半格碰撞清空阈值重新计算并更新 {@link #effectiveHalfMask}。
     *
     * @param solidEntry     当前方块状态的原始实心掩码与象限统计缓存条目
     * @param thresholdRatio 象限保留实心比例阈值（{@code <= 0} 时禁用碰撞变形）
     * @return 若 {@link #effectiveHalfMask} 发生实际变化则返回 {@code true}
     */
    public boolean updateEffectiveHalfMask(@NotNull VoxelSolidMaskCache.Entry solidEntry, float thresholdRatio) {
        int next = VoxelHalfCollision.computeEffectiveHalfMask(solidEntry, carvedMask, thresholdRatio);
        if (next == effectiveHalfMask) return false;
        effectiveHalfMask = next;
        return true;
    }

    /**
     * 向上合并焦黑等级（取当前值与目标值钳位后的较大者）；若等级提升则自增 {@link #version}。
     *
     * @param level 目标焦黑等级（自动钳位至 {@code [0, 15]}）
     */
    public void mergeScorchLevel(int level) {
        int clamped = Math.max(0, Math.min(15, level));
        if (clamped > scorchLevel) {
            scorchLevel = clamped;
            version++;
        }
    }

    /**
     * 判断当前空洞位图是否全部为 0（即已无任何挖空微体素）。
     *
     * @return 若 {@link #carvedMask} 全 0 则返回 {@code true}
     */
    public boolean isEmpty() {
        return VoxelBitMath.isAllZero(carvedMask);
    }

    /**
     * 复制当前空洞位图数组，用于跨线程快照导出或隔离读写。
     *
     * @return 独立的 64-word {@link #carvedMask} 副本
     */
    public long @NotNull [] copyMask() {
        return carvedMask.clone();
    }
}
