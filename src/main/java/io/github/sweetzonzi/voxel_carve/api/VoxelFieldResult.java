package io.github.sweetzonzi.voxel_carve.api;

import net.minecraft.core.BlockPos;
import java.util.Set;

/**
 * 服务端同步空腔操作的结算结果。
 * @param stats 实际发生的破坏
 * @param handledPositions 服务端接受的目标，含有意保留和已坍塌的位置
 */
public record VoxelFieldResult(VoxelCarveResult stats, Set<BlockPos> handledPositions) {
    /** 无接管目标。 */
    public static final VoxelFieldResult EMPTY = new VoxelFieldResult(VoxelCarveResult.EMPTY, Set.of());

    /** 固定接管结果。 */
    public VoxelFieldResult {
        handledPositions = Set.copyOf(handledPositions);
    }

    /**
     * @param pos 世界坐标
     * @return 该目标是否已由本次操作接管
     */
    public boolean handled(BlockPos pos) {
        return handledPositions.contains(pos);
    }
}
