package io.github.sweetzonzi.voxel_carve.api;

import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelFloatingPruner;
import io.github.sweetzonzi.voxel_carve.core.VoxelSliceWalker;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * <b>全线程安全</b>、零 {@code Level} 依赖的微体素纯函数数学与遍历内核门面。
 * <p>
 * 专为跨线程调用方（独立物理引擎线程、异步投射物/爆炸求解线程与纯 JVM 单元测试）设计：
 * 工作线程可在完全不触碰主线程世界的前提下完成：
 * <ol>
 *     <li>查询任意 {@link BlockState} 的 {@code 16×16×16} 原始实心掩码与无状态可雕刻预判；</li>
 *     <li>通过自定义 {@link VoxelBlockProvider} 零 GC 执行射线切片遍历；</li>
 *     <li>计算球形/圆台雕刻的单方块增量掩码 {@code deltaMask}，就地写入工作线程本地叠加缓存后，
 *         通过 {@link io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector} 无锁投递给主线程。</li>
 * </ol>
 * <p>
 * <b>位图布局约定：</b>每个方块的 {@code 16×16×16 = 4096} 个微体素打包为 {@code long[64]}（512 字节），
 * 局部坐标 {@code (lx, ly, lz)}（每轴范围 {@code 0..15}）映射至线性索引
 * {@code index = lx + (ly << 4) + (lz << 8)}（范围 {@code 0..4095}），对应
 * {@code mask[index >>> 6]} 的第 {@code (index & 63)} 位。
 *
 * <h2>使用示例（工作线程预计算增量掩码）</h2>
 * <pre>{@code
 * VoxelMath.forEachBlockInSphere(center, radius, profile, (bx, by, bz) -> {
 *     BlockState state = snapshotLookup(bx, by, bz);
 *     if (state == null || !VoxelMath.isBlockStateCarvableStateless(state)) return;
 *     long[] solid = VoxelMath.getOriginalSolidMask(state);
 *     long[] delta = VoxelMath.computeSphereDelta(
 *         new BlockPos(bx, by, bz), solid,
 *         overlay.getSyncedHoles(bx, by, bz), overlay.getPendingHoles(bx, by, bz),
 *         center, radius, profile
 *     );
 *     if (delta != null) {
 *         overlay.accumulatePending(bx, by, bz, delta);
 *         VoxelCarveCollector.enqueueBlockDelta(serverLevel, new BlockPos(bx, by, bz), state, delta, profile.quantizedScorch(), opMeta);
 *     }
 * });
 * }</pre>
 */
public final class VoxelMath {

    /** 每条方块边上的微体素分辨率（{@code 16}）。 */
    public static final int GRID_SIZE = VoxelBitMath.GRID_SIZE;

    /** 单个方块内的微体素总数（{@code 16³ = 4096}）。 */
    public static final int VOXEL_COUNT = VoxelBitMath.VOXEL_COUNT;

    /** 单个方块微体素位图所需的 {@code long} 字数（{@code 4096 / 64 = 64}）。 */
    public static final int WORD_COUNT = VoxelBitMath.WORD_COUNT;

    /** 单个微体素的边长（单位：米，{@code 1.0 / 16 = 0.0625}）。 */
    public static final double VOXEL_SIZE = VoxelBitMath.VOXEL_SIZE;

    /** 单个微体素的边长单精度浮点值（单位：米，{@code 0.0625f}）。 */
    public static final float VOXEL_SIZE_F = VoxelBitMath.VOXEL_SIZE_F;

    /** 完整方块全 1 实心掩码只读单例（{@code long[64]}，所有 4096 位均为 1；<b>切勿修改其元素</b>）。 */
    public static final long[] FULL_BLOCK_MASK = VoxelBitMath.FULL_BLOCK_MASK;

    /** 空掩码只读单例（{@code long[64]}，所有 4096 位均为 0；<b>切勿修改其元素</b>）。 */
    public static final long[] EMPTY_MASK = VoxelBitMath.EMPTY_MASK;

    private VoxelMath() {
    }

    /**
     * 三整数方块坐标消费者，用于避免遍历期间分配 {@link BlockPos} 对象。
     */
    @FunctionalInterface
    public interface BlockPosIntConsumer {

        /**
         * 接收一个方块世界整数坐标。
         *
         * @param bx 方块世界 X 坐标
         * @param by 方块世界 Y 坐标
         * @param bz 方块世界 Z 坐标
         */
        void accept(int bx, int by, int bz);
    }

    /**
     * 将方块内微体素局部坐标编码为线性位索引（{@code lx + (ly << 4) + (lz << 8)}）。
     *
     * @param lx 块内 X 坐标（范围 {@code 0..15}）
     * @param ly 块内 Y 坐标（范围 {@code 0..15}）
     * @param lz 块内 Z 坐标（范围 {@code 0..15}）
     * @return 微体素线性索引，范围 {@code 0..4095}
     */
    public static int voxelIndex(int lx, int ly, int lz) {
        return VoxelBitMath.index(lx, ly, lz);
    }

    /**
     * 将 {@code 16×16×16} Section 内方块相对坐标编码为线性索引（{@code lx + (ly << 4) + (lz << 8)}）。
     *
     * @param lx Section 内 X 相对坐标（范围 {@code 0..15}）
     * @param ly Section 内 Y 相对坐标（范围 {@code 0..15}）
     * @param lz Section 内 Z 相对坐标（范围 {@code 0..15}）
     * @return Section 内方块线性索引，范围 {@code 0..4095}
     */
    public static int sectionLocalIndex(int lx, int ly, int lz) {
        return VoxelBitMath.sectionLocalIndex(lx, ly, lz);
    }

    /**
     * 检查 {@code long[64]} 位图在指定线性索引处的位是否为 1。
     *
     * @param mask  微体素位图（可为 {@code null}，为 {@code null} 时返回 {@code false}）
     * @param index 线性索引（{@code lx + (ly << 4) + (lz << 8)}，范围 {@code 0..4095}；越界时返回 {@code false}）
     * @return {@code true} 表示该位为 1；否则返回 {@code false}
     */
    public static boolean isBitSet(long @Nullable [] mask, int index) {
        return VoxelBitMath.isBitSet(mask, index);
    }

    /**
     * 统计位图中置 1 的总位数。
     *
     * @param mask 位图数组（不可为 {@code null}，通常为 {@code long[64]}）
     * @return 置 1 的总位数（标准掩码范围为 {@code 0..4096}）
     */
    public static int countBits(long @NotNull [] mask) {
        return VoxelBitMath.countBits(mask);
    }

    /**
     * 统计单层空洞掩码扣除后的剩余实心微体素数（即 {@code popcount(originalSolid & ~holes)}）。
     *
     * @param originalSolid 方块原始实心位图（{@code long[64]}，不可为 {@code null}）
     * @param holes         已挖空洞位图（可为 {@code null}，为 {@code null} 时按无空洞计）
     * @return 剩余实心微体素数，范围 {@code 0..4096}
     */
    public static int countRemainingSolid(long @NotNull [] originalSolid, long @Nullable [] holes) {
        return VoxelBitMath.countRemainingSolid(originalSolid, holes);
    }

    /**
     * 统计主线程空洞与工作线程待合入空洞并集扣除后的剩余实心微体素数
     * （即 {@code popcount(originalSolid & ~(mainHoles | pendingHoles))}）。
     *
     * @param originalSolid 方块原始实心位图（{@code long[64]}，不可为 {@code null}）
     * @param mainHoles     主线程权威空洞位图（可为 {@code null}）
     * @param pendingHoles  工作线程本地叠加空洞位图（可为 {@code null}）
     * @return 剩余实心微体素数，范围 {@code 0..4096}
     */
    public static int countRemainingSolid(
        long @NotNull [] originalSolid,
        long @Nullable [] mainHoles,
        long @Nullable [] pendingHoles
    ) {
        return VoxelBitMath.countRemainingSolid(originalSolid, mainHoles, pendingHoles);
    }

    /**
     * 将半径（单位：米，有效范围 {@code [0, 32.7675]}）量化为 {@code 0.5mm} 精度的无符号 16 位定点数，
     * 确保服务端、物理线程与客户端按完全一致的半径计算球形掩码。
     *
     * @param radius 球形半径（单位：米；非正或非有限值量化为 {@code 0}，超上限钳位至 {@code 65535}）
     * @return 量化后的 16 位无符号短整型（按位存储于 {@code short}）
     */
    public static short quantizeRadius(float radius) {
        return VoxelBitMath.quantizeRadius(radius);
    }

    /**
     * 将 {@link #quantizeRadius(float)} 编码的 16 位无符号定点数还原为米。
     *
     * @param encoded 量化半径编码
     * @return 还原后的半径（单位：米，范围 {@code [0, 32.7675]}，步进 {@code 0.0005m}）
     */
    public static float dequantizeRadius(short encoded) {
        return VoxelBitMath.dequantizeRadius(encoded);
    }

    /**
     * 读取指定 {@link BlockState} 的 {@code 16×16×16} 原始实心掩码（全线程安全，带全局共享缓存）。
     * <p>
     * <b>注意：</b>返回数组由缓存共享，调用方<b>切勿修改</b>其元素。
     *
     * @param state 目标方块状态（不可为 {@code null}）
     * @return 长度为 {@code 64} 的只读原始实心位图（不可为 {@code null}）
     */
    public static long @NotNull [] getOriginalSolidMask(@NotNull BlockState state) {
        return VoxelSolidMaskCache.getMask(state);
    }

    /**
     * @param state 方块原始状态
     * @return 从底部连续实心且覆盖整个水平面的顶高，单位 1/16 格。其他形状返回 0
     */
    public static int flatTop16(@NotNull BlockState state) {
        return VoxelSolidMaskCache.get(state).flatTop16;
    }

    /**
     * 读取指定 {@link BlockState} 的 {@code 16×16×16} 原始实心微体素总数（全线程安全）。
     *
     * @param state 目标方块状态（不可为 {@code null}）
     * @return 原始实心微体素数，范围 {@code 0..4096}
     */
    public static int getOriginalSolidCount(@NotNull BlockState state) {
        return VoxelSolidMaskCache.getSolidCount(state);
    }

    /**
     * 判断指定 {@link BlockState} 是否为完整 {@code 16×16×16} 实心方块（全线程安全）。
     *
     * @param state 目标方块状态（不可为 {@code null}）
     * @return {@code true} 表示全部 {@code 4096} 个微体素均为实心；否则返回 {@code false}
     */
    public static boolean isFullSolidCube(@NotNull BlockState state) {
        return VoxelSolidMaskCache.isFullCube(state);
    }

    /**
     * 无世界访问的静态可雕刻预判（全线程安全）。
     * <p>
     * 过滤空气、流体、方块实体、非模型方块以及基岩类不可破坏方块；适合工作线程在无 {@code Level}
     * 状态下预先排除不可雕刻目标。
     *
     * @param state 待判定的方块状态（不可为 {@code null}）
     * @return {@code true} 表示静态规则允许参与微体素雕刻；{@code false} 表示不可雕刻
     */
    public static boolean isBlockStateCarvableStateless(@NotNull BlockState state) {
        return LevelVoxelDamageManager.isBlockStateCarvableStateless(state);
    }

    /**
     * 任意线程零 GC 射线切片遍历：沿 {@code start → end} 按从近到远顺序吐出含实心微体素的切片。
     * <p>
     * <b>线程安全：</b>算法本身无共享可变状态，线程安全性由调用方传入的 {@code provider} 决定。
     *
     * @param provider    方块与微体素数据源（不可为 {@code null}）
     * @param start       射线起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end         射线终点（世界坐标，单位：米，不可为 {@code null}）
     * @param probeRadius 探测截面半径（单位：米，非负；{@code 0} 为中心细线）
     * @param visitor     切片回调（不可为 {@code null}），返回 {@code false} 立即终止遍历
     */
    public static void walkSolidSlices(
        @NotNull VoxelBlockProvider provider,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float probeRadius,
        @NotNull VoxelSliceVisitor visitor
    ) {
        VoxelSliceWalker.walk(provider, start, end, probeRadius, visitor);
    }

    /**
     * 遍历球形雕刻（含毛刺噪声外扩包络）可能触及的全部方块整数坐标（全线程安全、零分配）。
     *
     * @param center   球心世界坐标（单位：米，不可为 {@code null}）
     * @param radius   球形半径（单位：米，{@code <= 0} 或非有限时不触发回调）
     * @param profile  挖掘轮廓（不可为 {@code null}，其 {@code roughness} 决定噪声外扩边距）
     * @param consumer 坐标消费者（不可为 {@code null}）
     */
    public static void forEachBlockInSphere(
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile,
        @NotNull BlockPosIntConsumer consumer
    ) {
        VoxelCarveMath.forEachBlockInSphere(center, radius, profile, consumer);
    }

    /**
     * 遍历圆台/圆柱雕刻（含毛刺噪声外扩包络）可能触及的全部方块整数坐标（全线程安全、零分配）。
     *
     * @param start       线段起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end         线段终点（世界坐标，单位：米，不可为 {@code null}）
     * @param startRadius 起点半径（单位：米，非负）
     * @param endRadius   终点半径（单位：米，非负）
     * @param profile     挖掘轮廓（不可为 {@code null}）
     * @param consumer    坐标消费者（不可为 {@code null}）
     */
    public static void forEachBlockInCone(
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile,
        @NotNull BlockPosIntConsumer consumer
    ) {
        VoxelCarveMath.forEachBlockInCone(start, end, startRadius, endRadius, profile, consumer);
    }

    /**
     * 计算球形雕刻在单个方块内新挖掉的实心微体素增量掩码（全线程安全）。
     * <p>
     * 仅对「原始实心且在 {@code existingMainHoles} 与 {@code existingPendingHoles} 中均未被挖空」
     * 的微体素置 1。
     *
     * @param blockPos             目标方块世界坐标（不可为 {@code null}）
     * @param originalSolid        方块原始实心掩码（{@code long[64]}，不可为 {@code null}）
     * @param existingMainHoles    已有主线程空洞掩码（可为 {@code null}）
     * @param existingPendingHoles 已有工作线程本地叠加空洞掩码（可为 {@code null}）
     * @param center               球心世界坐标（单位：米，不可为 {@code null}）
     * @param radius               球形半径（单位：米）
     * @param profile              挖掘轮廓（不可为 {@code null}）
     * @return 新挖微体素的 {@code long[64]} 增量掩码；若本块无新增被挖体素则返回 {@code null}
     */
    public static long @Nullable [] computeSphereDelta(
        @NotNull BlockPos blockPos,
        long @NotNull [] originalSolid,
        long @Nullable [] existingMainHoles,
        long @Nullable [] existingPendingHoles,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return VoxelCarveMath.computeSphereDelta(
            blockPos, originalSolid, existingMainHoles, existingPendingHoles, center, radius, profile
        );
    }

    /**
     * 计算圆台/圆柱雕刻在单个方块内新挖掉的实心微体素增量掩码（全线程安全）。
     * <p>
     * 仅对「原始实心且在 {@code existingMainHoles} 与 {@code existingPendingHoles} 中均未被挖空」
     * 的微体素置 1。
     *
     * @param blockPos             目标方块世界坐标（不可为 {@code null}）
     * @param originalSolid        方块原始实心掩码（{@code long[64]}，不可为 {@code null}）
     * @param existingMainHoles    已有主线程空洞掩码（可为 {@code null}）
     * @param existingPendingHoles 已有工作线程本地叠加空洞掩码（可为 {@code null}）
     * @param start                线段起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end                  线段终点（世界坐标，单位：米，不可为 {@code null}）
     * @param startRadius          起点半径（单位：米）
     * @param endRadius            终点半径（单位：米）
     * @param profile              挖掘轮廓（不可为 {@code null}）
     * @return 新挖微体素的 {@code long[64]} 增量掩码；若本块无新增被挖体素则返回 {@code null}
     */
    public static long @Nullable [] computeConeDelta(
        @NotNull BlockPos blockPos,
        long @NotNull [] originalSolid,
        long @Nullable [] existingMainHoles,
        long @Nullable [] existingPendingHoles,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile
    ) {
        return VoxelCarveMath.computeConeDelta(
            blockPos, originalSolid, existingMainHoles, existingPendingHoles, start, end, startRadius, endRadius, profile
        );
    }

    /**
     * 6-邻域悬针与悬空浮岛剪枝纯算法（全线程安全，供自定义求解器或单元测试直接调用）。
     * <p>
     * 从与 6 个相邻方块实心面接触的锚点出发执行 6-邻域连通泛洪，识别所有失去外部支撑的悬空碎块，
     * 并返回应额外清除的微体素增量掩码。
     *
     * @param originalSolid 方块原始实心掩码（{@code long[64]}，不可为 {@code null}）
     * @param currentHoles  当前已挖空洞掩码（{@code long[64]}，不可为 {@code null}）
     * @param neighbors     6 个方向相邻方块剩余实心掩码提供器（不可为 {@code null}）
     * @return 需剪枝清除的 {@code long[64]} 增量掩码；若无悬空碎块则返回 {@code null}
     */
    public static long @Nullable [] computeFloatingPruneDelta(
        long @NotNull [] originalSolid,
        long @NotNull [] currentHoles,
        @NotNull VoxelFloatingPruner.NeighborSupportProvider neighbors
    ) {
        return VoxelFloatingPruner.computePruneDelta(originalSolid, currentHoles, neighbors);
    }

    /**
     * 计算单个目标块的新增挖空位。纯计算，不修剪、不坍塌。
     * @param pos 世界方块坐标
     * @param originalSolid 原始实心掩码
     * @param existingHoles 已经生效的孔洞，可为 null
     * @param pendingHoles 工作线程叠加孔洞，可为 null
     * @param field 量化场
     * @param profile 轮廓参数
     * @return 新增掩码，无新增或非目标时为 null
     */
    public static long @Nullable [] computeFieldDelta(
        @NotNull BlockPos pos, long @NotNull [] originalSolid,
        long @Nullable [] existingHoles, long @Nullable [] pendingHoles,
        @NotNull VoxelFieldCarve field, @NotNull VoxelCarveProfile profile
    ) {
        return VoxelCarveMath.computeFieldDelta(pos, originalSolid, existingHoles, pendingHoles, field, profile);
    }
}
