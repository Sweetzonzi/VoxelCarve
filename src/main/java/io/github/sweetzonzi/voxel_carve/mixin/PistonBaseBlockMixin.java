package io.github.sweetzonzi.voxel_carve.mixin;

import io.github.sweetzonzi.voxel_carve.core.PistonDamageTransfer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * 活塞推动/拉回损伤快照抓取 Mixin（注入 {@link PistonBaseBlock#moveBlocks}）。
 * <p>
 * 仅在服务端执行时通过 {@link PistonDamageTransfer} 的线程局部帧栈工作：
 * 在覆写世界方块之前一次性抓取 {@code toPush} 列表上的微体素损伤快照，
 * 随后在创建对应 {@code PistonMovingBlockEntity} 时按目标坐标挂载，并在方法返回时释放帧栈。
 */
@Mixin(PistonBaseBlock.class)
public abstract class PistonBaseBlockMixin {

    @Inject(method = "moveBlocks", at = @At("HEAD"))
    private void voxelCarve$beginPistonMove(
        Level level,
        BlockPos pos,
        Direction facing,
        boolean extending,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (level instanceof ServerLevel) {
            PistonDamageTransfer.beginMove();
        }
    }

    @ModifyVariable(
        method = "moveBlocks",
        at = @At(
            value = "INVOKE_ASSIGN",
            target = "Lnet/minecraft/world/level/block/piston/PistonStructureResolver;getToPush()Ljava/util/List;"
        ),
        ordinal = 0
    )
    private List<BlockPos> voxelCarve$capturePushedDamages(
        List<BlockPos> toPush,
        Level level,
        BlockPos pos,
        Direction facing,
        boolean extending
    ) {
        if (level instanceof ServerLevel serverLevel) {
            PistonDamageTransfer.captureToPush(serverLevel, toPush, extending ? facing : facing.getOpposite());
        }
        return toPush;
    }

    @ModifyArg(
        method = "moveBlocks",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockEntity(Lnet/minecraft/world/level/block/entity/BlockEntity;)V",
            ordinal = 0
        ),
        index = 0
    )
    private BlockEntity voxelCarve$attachCarriedDamage(BlockEntity blockEntity) {
        PistonDamageTransfer.attachCarriedDamage(blockEntity);
        return blockEntity;
    }

    @Inject(method = "moveBlocks", at = @At("RETURN"))
    private void voxelCarve$endPistonMove(
        Level level,
        BlockPos pos,
        Direction facing,
        boolean extending,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (level instanceof ServerLevel) {
            PistonDamageTransfer.endMove();
        }
    }
}
