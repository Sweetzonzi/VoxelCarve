package io.github.sweetzonzi.voxel_carve.mixin.compat.physicsmod;

import com.mojang.blaze3d.systems.RenderSystem;
import io.github.sweetzonzi.voxel_carve.client.physicsmod.DebrisHeat;
import io.github.sweetzonzi.voxel_carve.client.physicsmod.DebrisHeatRenderer;
import net.diebuddies.compat.Iris;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsEntity;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.physics.StarterClient;
import net.diebuddies.render.MainRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 复用物理模组完成插值和缩放的模型位姿，保持红热随碎块运动。 */
@Pseudo
@Mixin(targets = "net.diebuddies.render.MainRenderer", remap = false)
abstract class PhysicsHeatRendererMixin {
    @Shadow private Matrix4f currentPose;
    @Unique private int voxelCarve$glow;
    @Unique private int voxelCarve$light;

    /**
     * 渲染线程读取一次当前热量。物理模组标准着色器使用独立热层，光影与透明通道仅调制颜色和方块光。
     * @param physics 物理世界
     * @param level 游戏世界
     * @param entity 物理模组渲染实体
     * @param model 当前模型
     * @param pos 光照采样坐标
     * @param ci 绘制回调
     */
    @Inject(method = "renderFast", at = @At("HEAD"), require = 0)
    private void voxelCarve$glowStart(PhysicsWorld physics, ClientLevel level, PhysicsEntity entity,
                                      Model model, BlockPos.MutableBlockPos pos, CallbackInfo ci) {
        voxelCarve$glow = 0;
        voxelCarve$light = 0;
        int color = DebrisHeat.color(entity);
        if (color == 0 || (StarterClient.iris && Iris.isExtending() && Iris.isShadowPass())) return;
        if (DebrisHeatRenderer.available() && RenderSystem.getShader() == MainRenderer.solidPhysicsShader) {
            voxelCarve$glow = color;
        } else {
            float a = (color >>> 24) / 255f;
            float[] tint = RenderSystem.getShaderColor();
            RenderSystem.setShaderColor(tint[0] * (1 - a) + ((color >>> 16) & 255) * a / 255f,
                    tint[1] * (1 - a) + ((color >>> 8) & 255) * a / 255f,
                    tint[2] * (1 - a) + (color & 255) * a / 255f, tint[3]);
            voxelCarve$light = Math.min(15, Math.round(a * 20)) << 4;
        }
    }

    /**
     * 渲染线程仅对调色路径提高当前模型的光照下限，保留天空光与模组缓存。
     * @param light 场景打包光照
     * @return 当前批次使用的打包光照
     */
    @ModifyVariable(method = "renderFast", at = @At("STORE"), ordinal = 0, require = 0)
    private int voxelCarve$hotLight(int light) {
        return Math.max(light & 0xffff, voxelCarve$light) | (light & 0xffff0000);
    }

    /**
     * 渲染线程在物理模组绘制实体后，用相同的顶点范围与纹理绘制无光照热层。
     * @param physics 物理世界，提供顶点步长
     * @param level 游戏世界
     * @param entity 当前实体
     * @param model 已上传的网格
     * @param pos 光照采样坐标
     * @param ci 绘制回调
     */
    @Inject(method = "renderFast", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glDrawArrays(III)V",
            shift = At.Shift.AFTER), require = 0)
    private void voxelCarve$glowLayer(PhysicsWorld physics, ClientLevel level, PhysicsEntity entity,
                                      Model model, BlockPos.MutableBlockPos pos, CallbackInfo ci) {
        if (voxelCarve$glow != 0) {
            int stride = physics.format.getStride();
            DebrisHeatRenderer.draw(currentPose, entity, model, voxelCarve$glow,
                    model.memorySegment.offset / stride, model.memorySegment.size / stride);
        }
    }
}
