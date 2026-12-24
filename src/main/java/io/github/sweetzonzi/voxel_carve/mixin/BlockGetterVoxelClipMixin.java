package io.github.sweetzonzi.voxel_carve.mixin;

import io.github.sweetzonzi.voxel_carve.core.VoxelBlockClipper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 原版及第三方模组射线检测的微体素穿孔适配 Mixin（注入 {@link BlockGetter#clipWithInteractionOverride}）。
 * <p>
 * 与 {@link ClipContextAccessor} 协同工作：捕获由 {@code BlockGetter.clip}（含 {@code ProjectileUtil}、
 * 枪械/弹道模组与视线检测）发起的 {@code COLLIDER} 与 {@code VISUAL} 射线，在命中受损方块时改由
 * {@link VoxelBlockClipper#clipDamagedBlock} 在 {@code 16×16×16} 剩余实心微体素网格上执行 3D DDA 精确求交，
 * 使子弹与视线能够穿过弹孔；{@code OUTLINE}（玩家选框交互）不受影响，仍可正常指向受损方块。
 * <p>
 * <b>零开销快路径保证：</b>
 * {@link VoxelBlockClipper#shouldInterceptBlock} 依次检查：非 {@link Level} 实例、未匹配当前线程
 * {@link ClipContextAccessor} 记录的坐标/模式、空碰撞形状、维度无任何微体素损伤、或当前方块无空洞记录——
 * 任一不满足即立即回退原版方法，零对象分配。
 */
@Mixin(BlockGetter.class)
public interface BlockGetterVoxelClipMixin {

    /**
     * 在单方块射线求交入口按需接管受损方块的 {@code COLLIDER} / {@code VISUAL} 射线求交。
     */
    @Inject(
        method = "clipWithInteractionOverride(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/phys/BlockHitResult;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void voxelCarve$clipDamagedBlockWithVoxelHoles(
        Vec3 startVec,
        Vec3 endVec,
        BlockPos pos,
        VoxelShape shape,
        BlockState state,
        CallbackInfoReturnable<BlockHitResult> cir
    ) {
        if ((Object) this instanceof Level level && VoxelBlockClipper.shouldInterceptBlock(level, pos, shape)) {
            cir.setReturnValue(VoxelBlockClipper.clipDamagedBlock(level, startVec, endVec, pos, state));
        }
    }
}
