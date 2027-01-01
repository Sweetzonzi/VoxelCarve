package io.github.sweetzonzi.voxel_carve.mixin.compat.vs2;

import io.github.sweetzonzi.voxel_carve.compat.vs2.VS2MoveDamageTransfer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.mod.util.RelocationUtilKt;

/**
 * 可选 Valkyrien Skies 2 单格迁移 Mixin（仅在检测到 {@code valkyrienskies} 模组时由
 * {@code VoxelCarveMixinPlugin} 启用）。
 * <p>
 * 拦截 {@link RelocationUtilKt#relocateBlock(LevelChunk, BlockPos, LevelChunk, BlockPos, boolean, ServerShip, Rotation)}，
 * 捕获直接通过 {@code LevelChunk#setBlockState} 搬运单个方块（含船体拆解与第三方附属调用）时的微体素损伤，
 * 清理源格幽灵损伤并按离散旋转还原到目标格。
 */
@Mixin(value = RelocationUtilKt.class, remap = false)
public final class VS2RelocationUtilMixin {

    @Inject(
        method = "relocateBlock(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;ZLorg/valkyrienskies/core/api/ships/ServerShip;Lnet/minecraft/world/level/block/Rotation;)V",
        at = @At("HEAD"),
        remap = false
    )
    private static void voxelCarve$beforeRelocateBlock(
        LevelChunk fromChunk,
        BlockPos from,
        LevelChunk toChunk,
        BlockPos to,
        boolean doUpdate,
        ServerShip toShip,
        Rotation rotation,
        CallbackInfo ci
    ) {
        VS2MoveDamageTransfer.beginRelocate(fromChunk, from);
    }

    @Inject(
        method = "relocateBlock(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;ZLorg/valkyrienskies/core/api/ships/ServerShip;Lnet/minecraft/world/level/block/Rotation;)V",
        at = @At("RETURN"),
        remap = false
    )
    private static void voxelCarve$afterRelocateBlock(
        LevelChunk fromChunk,
        BlockPos from,
        LevelChunk toChunk,
        BlockPos to,
        boolean doUpdate,
        ServerShip toShip,
        Rotation rotation,
        CallbackInfo ci
    ) {
        VS2MoveDamageTransfer.endRelocate(fromChunk, from, toChunk, to, rotation);
    }
}
