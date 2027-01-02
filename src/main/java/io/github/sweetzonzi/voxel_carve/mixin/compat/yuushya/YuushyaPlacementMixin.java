package io.github.sweetzonzi.voxel_carve.mixin.compat.yuushya;

import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaPartBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

/** Yuushya 三段结构的持久渲染方式和放置入口。 */
@Pseudo
@Mixin(targets = "com.yuushya.block.TriPartBlock", remap = false)
abstract class YuushyaPlacementMixin {
    /**
     * 加载线程给三段结构附加补格标记，默认值 0 使用竖向切分。
     * @param cir 来源模型的属性列表
     */
    @Inject(method = "getBlockStateProperty", at = @At("RETURN"), cancellable = true, require = 0)
    private void voxelCarve$properties(CallbackInfoReturnable<List<Property<?>>> cir) {
        var properties = new ArrayList<>(cir.getReturnValue());
        properties.add(YuushyaPartBlock.EXPANDED);
        cir.setReturnValue(properties);
    }

    /**
     * 主线程在三段完成放置后尝试补齐外围。
     * @param level 放置世界
     * @param pos 底段位置，单位为格
     * @param state 底段状态
     * @param placer 放置者，可以为空
     * @param stack 放置物品
     * @param ci 放置回调
     */
    @Inject(method = "setPlacedBy", at = @At("RETURN"), require = 0)
    private void voxelCarve$place(Level level, BlockPos pos, BlockState state, LivingEntity placer,
            ItemStack stack, CallbackInfo ci) {
        YuushyaPartBlock.expand(level, pos, state, placer, stack);
    }
}
