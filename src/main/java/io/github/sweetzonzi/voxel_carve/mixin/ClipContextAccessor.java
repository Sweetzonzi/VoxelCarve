package io.github.sweetzonzi.voxel_carve.mixin;

import io.github.sweetzonzi.voxel_carve.core.VoxelBlockClipper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 射线模式上下文捕获 Mixin（注入 {@link ClipContext#getBlockShape}）。
 * <p>
 * 原版 {@code BlockGetter.clipWithInteractionOverride} 签名不包含 {@link ClipContext.Block} 模式，
 * 因此本 Mixin 在紧邻其前的 {@link ClipContext#getBlockShape} 入口将当前线程正在求交的方块坐标与
 * {@code ClipContext.Block} 模式写入 {@code ThreadLocal} 复用槽，供 {@link BlockGetterVoxelClipMixin}
 * 区分需要穿孔的 {@code COLLIDER}/{@code VISUAL} 射线与需保持原版选框的 {@code OUTLINE} 射线。
 * <p>
 * <b>零开销快路径保证：</b>仅向每线程预分配的复用槽写入两个基本字段（{@code long} 与枚举引用），
 * 零堆分配、无锁且线程隔离，绝不修改 {@code getBlockShape} 返回值。
 */
@Mixin(ClipContext.class)
public abstract class ClipContextAccessor {

    @Shadow
    @Final
    private ClipContext.Block block;

    /**
     * 在获取方块射线形状前记录当前线程的 {@link ClipContext.Block} 模式与目标方块坐标。
     */
    @Inject(method = "getBlockShape", at = @At("HEAD"))
    private void voxelCarve$recordClipBlockMode(
        BlockState blockState,
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<VoxelShape> cir
    ) {
        VoxelBlockClipper.recordThreadClipMode(this.block, pos);
    }
}
