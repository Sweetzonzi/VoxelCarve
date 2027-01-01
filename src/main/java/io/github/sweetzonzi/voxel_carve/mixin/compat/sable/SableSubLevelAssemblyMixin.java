package io.github.sweetzonzi.voxel_carve.mixin.compat.sable;

import dev.ryanhcode.sable.api.SubLevelAssemblyHelper;
import io.github.sweetzonzi.voxel_carve.compat.sable.SableMoveDamageTransfer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sable 子世界方块搬迁（装配、断裂分裂、拆卸）微体素损伤迁移 Mixin。
 * <p>
 * 由 {@link io.github.sweetzonzi.voxel_carve.mixin.VoxelCarveMixinPlugin} 门控，仅在安装 Sable 时启用。
 */
@Mixin(value = SubLevelAssemblyHelper.class, remap = false)
public abstract class SableSubLevelAssemblyMixin {

    @Inject(method = "moveBlocks", at = @At("HEAD"), remap = false)
    private static void voxelCarve$beginSableMoveBlocks(
        ServerLevel sourceLevel,
        SubLevelAssemblyHelper.AssemblyTransform transform,
        Iterable<BlockPos> positions,
        CallbackInfo ci
    ) {
        SableMoveDamageTransfer.beginMove(sourceLevel, transform, positions);
    }

    @Inject(method = "moveBlocks", at = @At("RETURN"), remap = false)
    private static void voxelCarve$endSableMoveBlocks(
        ServerLevel sourceLevel,
        SubLevelAssemblyHelper.AssemblyTransform transform,
        Iterable<BlockPos> positions,
        CallbackInfo ci
    ) {
        SableMoveDamageTransfer.endMove(sourceLevel, transform);
    }
}
