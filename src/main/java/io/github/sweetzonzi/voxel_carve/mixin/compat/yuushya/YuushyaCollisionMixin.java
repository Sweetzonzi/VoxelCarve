package io.github.sweetzonzi.voxel_carve.mixin.compat.yuushya;

import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在 Yuushya 展开共享碰撞定义后、生成方块状态缓存前写入精确形状。 */
@Pseudo
@Mixin(targets = "com.yuushya.utils.AddonLoader", remap = false)
abstract class YuushyaCollisionMixin {
    /**
     * 加载线程或服务端主线程处理一轮完整的碰撞定义。
     * @param ci Yuushya 加载完成回调
     */
    @Inject(method = "getCollision()V", at = @At("RETURN"), require = 0)
    private static void voxelCarve$applyDecorationShapes(CallbackInfo ci) {
        YuushyaCompat.onCollisionLoad();
    }
}
