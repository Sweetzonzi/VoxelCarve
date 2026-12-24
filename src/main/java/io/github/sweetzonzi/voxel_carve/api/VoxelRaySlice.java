package io.github.sweetzonzi.voxel_carve.api;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * 射线在 {@code 16×16×16} 微体素网格中推进时的单个横向切片只读视图。
 * <p>
 * 沿主步进轴每 {@code 1/16} 米（{@code 0.0625} 米）产生一片；对于完整且无损伤的方块，
 * 遍历器可将同一方块内的连续微体素合并为整段单片以减少回调次数。
 * <p>
 * <b>生命周期与线程安全：</b>该对象及其返回的 {@link #blockPos(int)} 均为遍历器内部复用实例，
 * <b>非线程安全</b>且仅在单次 {@link VoxelSliceVisitor#onSolidSlice(VoxelRaySlice)} 回调期间有效；
 * 若调用方需在回调返回后保留坐标，必须调用 {@code slice.blockPos(i).immutable()}。
 */
public interface VoxelRaySlice {

    /**
     * 返回本片起点距射线起点的弧长距离。
     *
     * @return 起点距离（单位：米 / 方块，{@code >= 0}）
     */
    double startDistance();

    /**
     * 返回本片终点距射线起点的弧长距离。
     *
     * @return 终点距离（单位：米 / 方块，满足 {@code endDistance() >= startDistance()}）
     */
    double endDistance();

    /**
     * 返回本片沿射线方向的推进厚度 {@code endDistance() - startDistance()}。
     *
     * @return 切片厚度（单位：米 / 方块，{@code >= 0}）
     */
    default double thickness() {
        return endDistance() - startDistance();
    }

    /**
     * 返回探测截面覆盖的微体素总数 {@code K}。
     * <p>
     * 细射线（{@code probeRadius == 0}）恒为 {@code 1}；大口径探测按截面圆盘栅格化为 {@code 5 / 13 / 29} 等正整数。
     *
     * @return 截面微体素总数 {@code K}（{@code >= 1}）
     */
    int footprintVoxelCount();

    /**
     * 返回本片截面中实际仍为实心的微体素总数 {@code M}。
     *
     * @return 实心微体素总数 {@code M}，严格满足 {@code 0 < M <= footprintVoxelCount()}
     */
    int solidVoxelCount();

    /**
     * 返回本片截面的实心占比 {@code M / K}。
     *
     * @return 实心占比，范围 {@code (0, 1]}（当 {@link #footprintVoxelCount()} 为 {@code 0} 时返回 {@code 0.0f}）
     */
    default float solidFillRatio() {
        int footprint = footprintVoxelCount();
        return footprint > 0 ? (float) solidVoxelCount() / footprint : 0f;
    }

    /**
     * 返回本片涉及的不同方块条目数。
     *
     * @return 条目数（{@code >= 1}；通常为 {@code 1}，跨越方块接缝时一般为 {@code 2~4}）
     */
    int entryCount();

    /**
     * 返回第 {@code index} 个方块条目的世界坐标。
     * <p>
     * <b>注意：</b>返回值为遍历器复用的可变 {@link BlockPos}，请勿在回调外直接持有引用；
     * 如需保存请调用 {@link BlockPos#immutable()}。
     *
     * @param index 条目下标，范围 {@code [0, entryCount())}
     * @return 对应的方块坐标（非 {@code null}）
     */
    BlockPos blockPos(int index);

    /**
     * 返回第 {@code index} 个方块条目的方块状态（可用于查询材质、硬度或等效护甲）。
     *
     * @param index 条目下标，范围 {@code [0, entryCount())}
     * @return 对应的 {@link BlockState}（非 {@code null}）
     */
    BlockState blockState(int index);

    /**
     * 返回第 {@code index} 个方块条目在本片中占据的实心微体素数。
     * <p>
     * 全部条目 {@code 0..entryCount()-1} 之和严格等于 {@link #solidVoxelCount()}。
     *
     * @param index 条目下标，范围 {@code [0, entryCount())}
     * @return 该方块在本片中贡献的实心微体素数（{@code >= 1}）
     */
    int solidVoxelCount(int index);

    /**
     * 返回本片中心轴线的进入点世界坐标。
     *
     * @return 进入点世界坐标（单位：米，非 {@code null}）
     */
    Vec3 entryPoint();

    /**
     * 返回本片对应的主步进进入面朝向（指向射线来向的外法线）。
     *
     * @return 进入面方向（非 {@code null}）
     */
    Direction entryFace();
}
