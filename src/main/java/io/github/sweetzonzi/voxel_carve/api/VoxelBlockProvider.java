package io.github.sweetzonzi.voxel_carve.api;

import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 抽象方块与微体素数据源接口，供主线程、独立物理线程、第三方异步线程与纯 JVM 单元测试
 * 复用同一套零 GC 射线切片遍历算法（{@link VoxelMath#walkSolidSlices}）。
 * <p>
 * <b>线程安全契约：</b>单次遍历只在调用线程内顺序访问同一个 {@code VoxelBlockProvider} 实例，
 * 实现类可在实例内部持有复用游标与 Section 缓存而无需加锁，但不应跨线程并发共享同一可变实例。
 */
public interface VoxelBlockProvider {

    /**
     * 查询指定方块坐标的实心方块状态。
     *
     * @param bx 方块世界 X 坐标
     * @param by 方块世界 Y 坐标
     * @param bz 方块世界 Z 坐标
     * @return 含至少 1 个实心微体素的 {@link BlockState}；空气、无碰撞方块或未加载区域返回 {@code null}
     */
    @Nullable BlockState getSolidBlockState(int bx, int by, int bz);

    /**
     * 返回非空方块的原始 {@code 16×16×16} 实心位图掩码（{@code long[64]}）。
     * <p>
     * 位序固定为 {@code localIndex = lx + (ly << 4) + (lz << 8)}（{@code 0..4095}），
     * 第 {@code i} 位落在 {@code mask[i >>> 6]} 的 {@code (1L << (i & 63))}。调用方不得修改返回数组内容。
     *
     * @param state 非空方块状态（不可为 {@code null}）
     * @return 长度为 {@code 64} 的原始实心掩码（不可为 {@code null}）
     */
    long @NotNull [] getOriginalSolidMask(@NotNull BlockState state);

    /**
     * 判断指定方块状态是否为 {@code 16×16×16} 全满完整方块（用于未受损时的 {@code O(1)} 整块跳跃快路径）。
     *
     * @param state 非空方块状态（不可为 {@code null}）
     * @return {@code true} 表示全部 {@code 4096} 个微体素均为实心；否则返回 {@code false}
     */
    boolean isFullSolidCube(@NotNull BlockState state);

    /**
     * 快速判断指定方块是否存在任何微体素空洞（主线程权威快照或工作线程本地叠加缓存任一非空）。
     * <p>
     * 当本方法返回 {@code false} 时，遍历器不会再对该方块调用 {@link #isHoleBitSet(int, int, int, int)}。
     *
     * @param bx 方块世界 X 坐标
     * @param by 方块世界 Y 坐标
     * @param bz 方块世界 Z 坐标
     * @return {@code true} 表示该方块存在空洞掩码；{@code false} 表示未受损
     */
    boolean hasHoleDamage(int bx, int by, int bz);

    /**
     * 判断方块 {@code (bx, by, bz)} 内指定局部索引处的微体素是否已被挖空。
     *
     * @param bx         方块世界 X 坐标
     * @param by         方块世界 Y 坐标
     * @param bz         方块世界 Z 坐标
     * @param localIndex 块内微体素局部索引，编码为 {@code lx + (ly << 4) + (lz << 8)}，范围 {@code 0..4095}
     * @return {@code true} 表示该微体素已被挖空；{@code false} 表示仍未被挖空
     */
    boolean isHoleBitSet(int bx, int by, int bz, int localIndex);
}
