package io.github.sweetzonzi.voxel_carve.api;

/**
 * 一次微体素挖掘操作的聚合统计结果（可能跨越多个相邻方块）。
 * <p>
 * <b>线程安全：</b>不可变值记录（{@code record}），任意线程安全共享。
 *
 * @param affectedBlocks    实际有新实心微体素被挖掉的方块数（{@code >= 0}）
 * @param newlyCarvedVoxels 本次总计新挖掉的实心微体素总数（{@code >= 0}，单方块上限 {@code 4096}）
 * @param collapsedBlocks   本次挖掘触发全局崩塌阈值并整块破碎的方块数（{@code >= 0}，不超过 {@code affectedBlocks}）
 */
public record VoxelCarveResult(
    int affectedBlocks,
    int newlyCarvedVoxels,
    int collapsedBlocks
) {
    /** 空结果单例（无任何微体素被挖除）。 */
    public static final VoxelCarveResult EMPTY = new VoxelCarveResult(0, 0, 0);

    /**
     * 判断本次挖掘是否实际挖除了至少一个实心微体素。
     *
     * @return {@code true} 当且仅当 {@code newlyCarvedVoxels > 0}
     */
    public boolean hasCarved() {
        return newlyCarvedVoxels > 0;
    }
}
