package io.github.sweetzonzi.voxel_carve.mixin;

import io.github.sweetzonzi.voxel_carve.core.BlockVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.PistonDamageCarrier;
import io.github.sweetzonzi.voxel_carve.core.PistonDamageTransfer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 移动活塞方块实体损伤承载与落位还原 Mixin（注入 {@link PistonMovingBlockEntity}）。
 * <p>
 * 通过 Mixin 字段与原生 {@link CompoundTag} 在推动过渡期内保存受损快照（兼容区块卸载/重载），
 * 并同时覆盖正常落位（{@code tick}）与提前强制落位（{@code finalTick}）两条结算路径。
 */
@Mixin(PistonMovingBlockEntity.class)
public abstract class PistonMovingBlockEntityMixin extends BlockEntity implements PistonDamageCarrier {

    @Unique
    private @Nullable BlockVoxelDamage voxelCarve$carriedDamage;

    protected PistonMovingBlockEntityMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @Override
    public void voxelCarve$setCarriedDamage(@Nullable BlockVoxelDamage damage) {
        this.voxelCarve$carriedDamage = damage;
    }

    @Override
    public @Nullable BlockVoxelDamage voxelCarve$peekCarriedDamage() {
        return this.voxelCarve$carriedDamage;
    }

    @Override
    public @Nullable BlockVoxelDamage voxelCarve$takeCarriedDamage() {
        BlockVoxelDamage carried = this.voxelCarve$carriedDamage;
        this.voxelCarve$carriedDamage = null;
        return carried;
    }

    @Inject(
        method = "finalTick",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z",
            shift = At.Shift.AFTER
        )
    )
    private void voxelCarve$restoreOnFinalTickSettle(CallbackInfo ci) {
        if (!(this.level instanceof ServerLevel serverLevel)) return;
        BlockVoxelDamage carried = this.voxelCarve$takeCarriedDamage();
        if (carried != null) {
            LevelVoxelDamageManager.get(serverLevel).restoreMovedDamage(this.worldPosition, carried);
        }
    }

    @Inject(
        method = "tick",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z",
            ordinal = 1,
            shift = At.Shift.AFTER
        )
    )
    private static void voxelCarve$restoreOnTickSettle(
        Level level,
        BlockPos pos,
        BlockState state,
        PistonMovingBlockEntity blockEntity,
        CallbackInfo ci
    ) {
        if (!(level instanceof ServerLevel serverLevel)) return;
        if (!(blockEntity instanceof PistonDamageCarrier carrier)) return;
        BlockVoxelDamage carried = carrier.voxelCarve$takeCarriedDamage();
        if (carried != null) {
            LevelVoxelDamageManager.get(serverLevel).restoreMovedDamage(pos, carried);
        }
    }

    @Inject(method = "saveAdditional", at = @At("TAIL"))
    private void voxelCarve$saveCarriedDamage(CompoundTag tag, HolderLookup.Provider registries, CallbackInfo ci) {
        PistonDamageTransfer.writeNbt(tag, this.voxelCarve$carriedDamage);
    }

    @Inject(method = "loadAdditional", at = @At("TAIL"))
    private void voxelCarve$loadCarriedDamage(CompoundTag tag, HolderLookup.Provider registries, CallbackInfo ci) {
        this.voxelCarve$carriedDamage = PistonDamageTransfer.readNbt(tag);
    }
}
