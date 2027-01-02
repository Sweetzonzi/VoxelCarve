package io.github.sweetzonzi.voxel_carve.mixin.compat.physicsmod;

import io.github.sweetzonzi.voxel_carve.client.physicsmod.DebrisHeat;
import net.diebuddies.physics.IRigidBody;
import net.diebuddies.physics.PhysicsEntity;
import org.joml.Vector3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在物理模组完成碎片切分并登记模型时读取渲染描述。 */
@Pseudo
@Mixin(targets = "net.diebuddies.physics.PhysicsWorld", remap = false)
abstract class PhysicsWorldHeatMixin {
    /**
     * 客户端主线程读取物理场景的坐标原点。
     * @return 物理局部空间的世界偏移，单位为格，只读
     */
    @Shadow public abstract Vector3d getOffset();

    /**
     * 客户端主线程按出生位置匹配爆炸，粒子沿用当前雕刻提交的温度。
     * @param body 物理模组正在登记的对象，仅访问渲染实体
     * @param ci 登记回调
     */
    @Inject(method = "addBody", at = @At("HEAD"), require = 0)
    private void voxelCarve$attachHeat(IRigidBody body, CallbackInfo ci) {
        var e = body.getEntity();
        if (e == null || (e.type != PhysicsEntity.Type.BLOCK && e.type != PhysicsEntity.Type.PARTICLE)) return;
        var transform = e.getTransformation();
        var offset = getOffset();
        DebrisHeat.spawn(e, transform.m30() + offset.x, transform.m31() + offset.y, transform.m32() + offset.z);
    }
}
