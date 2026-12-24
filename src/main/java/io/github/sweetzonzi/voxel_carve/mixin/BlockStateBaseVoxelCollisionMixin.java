package io.github.sweetzonzi.voxel_carve.mixin;

import io.github.sweetzonzi.voxel_carve.core.VoxelHalfCollision;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code 2×2×2} 半格（{@code 0.5m}）降采样碰撞、窒息、视线遮挡与透光适配 Mixin
 * （注入 {@link BlockBehaviour.BlockStateBase}）。
 * <p>
 * 当受损方块至少有一个 {@code 0.5m³} 象限的剩余实心微体素比例跌破配置阈值时，提供五项原版行为覆写：
 * <ol>
 *     <li>{@code getCollisionShape}：查表返回预烘焙的 256 态半格 {@link VoxelShape}，允许实体钻过足够大的洞口；</li>
 *     <li>{@code isSuffocating}：防止进入半格空洞的玩家或生物触发方块窒息伤害；</li>
 *     <li>{@code isViewBlocking}：防止第一人称视角贴近半格洞口时出现全屏方块遮挡贴图；</li>
 *     <li>{@code getLightBlock}：允许光照透入已开洞的受损方块内部；</li>
 *     <li>{@code propagatesSkylightDown}：当存在至少一条贯通顶底的 {@code 0.5m×0.5m} 竖直空列时允许天光垂直穿透。</li>
 * </ol>
 * <p>
 * <b>零开销快路径保证：</b>所有注入点在 {@link VoxelHalfCollision} 中均以「非 {@code Level} / 全局禁用 /
 * 维度无任何微体素受损方块 / 该方块无半格碰撞变更」四重 {@code O(1)} 零分配短路，对未受损世界与方块几乎零额外开销；
 * 光照相关钩子采用任意线程安全的只读路径，兼容异步光照引擎线程。
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockStateBaseVoxelCollisionMixin {

    /**
     * 覆写受损方块的碰撞形状为预烘焙 {@code 2×2×2} 半格 {@link VoxelShape}（无变化时返回 {@code null} 走原版路径）。
     */
    @Inject(
        method = "getCollisionShape(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/phys/shapes/CollisionContext;)Lnet/minecraft/world/phys/shapes/VoxelShape;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void voxelCarve$resolveDownsampledVoxelCollision(
        BlockGetter level,
        BlockPos pos,
        CollisionContext context,
        CallbackInfoReturnable<VoxelShape> cir
    ) {
        VoxelShape override = VoxelHalfCollision.resolveCollisionShape(level, pos);
        if (override != null) {
            cir.setReturnValue(override);
        }
    }

    /**
     * 当方块已发生半格碰撞削减时取消窒息判定，避免实体穿过洞口时受到窒息伤害。
     */
    @Inject(
        method = "isSuffocating(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void voxelCarve$preventSuffocationInCarvedHalfBlock(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (VoxelHalfCollision.isHalfCollisionReduced(level, pos)) {
            cir.setReturnValue(false);
        }
    }

    /**
     * 当方块已发生半格碰撞削减时取消第一人称方块遮挡判定。
     */
    @Inject(
        method = "isViewBlocking(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void voxelCarve$preventFirstPersonOverlayInCarvedHalfBlock(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (VoxelHalfCollision.isHalfCollisionReduced(level, pos)) {
            cir.setReturnValue(false);
        }
    }

    /**
     * 当方块已发生半格碰撞削减时将挡光值降为 {@code 0}，使光线进入空腔内部（任意线程安全）。
     */
    @Inject(
        method = "getLightBlock(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)I",
        at = @At("HEAD"),
        cancellable = true
    )
    private void voxelCarve$allowLightIntoCarvedHalfBlock(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Integer> cir
    ) {
        if (VoxelHalfCollision.isHalfCollisionReduced(level, pos)) {
            cir.setReturnValue(0);
        }
    }

    /**
     * 当方块存在至少一条贯通顶底的 {@code 0.5m×0.5m} 竖直空列时允许天光垂直穿透（任意线程安全）。
     */
    @Inject(
        method = "propagatesSkylightDown(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void voxelCarve$allowSkylightThroughVerticalCarvedShaft(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (VoxelHalfCollision.allowsSkylightPropagation(level, pos)) {
            cir.setReturnValue(true);
        }
    }
}
