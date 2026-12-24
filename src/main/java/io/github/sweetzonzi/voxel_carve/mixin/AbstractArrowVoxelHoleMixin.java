package io.github.sweetzonzi.voxel_carve.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.sweetzonzi.voxel_carve.core.VoxelBlockClipper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 箭矢穿孔行为适配 Mixin（注入 {@link AbstractArrow#tick()}）。
 * <p>
 * 原版箭矢在 {@code tick()} 中通过检查其当前坐标是否落在所在方块碰撞箱 {@link AABB} 内来判定是否应插在方块上；
 * 当箭矢穿过一个仅挖出小孔（未跌破 {@code 2×2×2} 半格碰撞阈值）的受损方块时，方块仍保留完整 AABB，
 * 若不修正会导致箭矢凌空卡在弹孔中央。
 * <p>
 * <b>零开销快路径保证：</b>
 * <ol>
 *     <li>若原版 {@link AABB#contains(Vec3)} 本身返回 {@code false}，立即短路返回，不执行任何查表；</li>
 *     <li>若当前维度没有任何微体素受损方块（{@link VoxelBlockClipper#hasAnyDamage(Level)} 为 {@code false}），
 *         单次布尔判空即直接放行原版结果；</li>
 *     <li>仅当维度存在损伤且箭矢坐标落入该方块时，才按 {@code 16×16×16} 剩余实心位图做单点判定。</li>
 * </ol>
 */
@Mixin(AbstractArrow.class)
public abstract class AbstractArrowVoxelHoleMixin {

    /**
     * 拦截箭矢 {@code tick} 中判断箭矢是否位于方块碰撞箱内的 {@link AABB#contains(Vec3)} 调用，
     * 对已挖空微体素返回 {@code false}，使箭矢可顺利穿过弹孔或从被挖空的位置自然脱落。
     */
    @WrapOperation(
        method = "tick",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/phys/AABB;contains(Lnet/minecraft/world/phys/Vec3;)Z"
        )
    )
    private boolean voxelCarve$checkArrowInsideVoxelHole(AABB box, Vec3 point, Operation<Boolean> original) {
        if (!original.call(box, point)) {
            return false;
        }
        AbstractArrow self = (AbstractArrow) (Object) this;
        Level level = self.level();
        if (!VoxelBlockClipper.hasAnyDamage(level)) {
            return true;
        }
        BlockPos pos = self.blockPosition();
        BlockState state = level.getBlockState(pos);
        return VoxelBlockClipper.isPointInRemainingSolid(level, pos, state, point);
    }
}
