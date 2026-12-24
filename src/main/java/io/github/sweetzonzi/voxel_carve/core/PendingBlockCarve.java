package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveOpMeta;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 工作线程提交给主线程的单方块预计算增量挖掘记录。
 */
public record PendingBlockCarve(
    @NotNull BlockPos blockPos,
    @NotNull BlockState expectedState,
    long @NotNull [] deltaMask,
    @Nullable VoxelCarveOpMeta opMeta,
    int scorchLevel
) {
}
