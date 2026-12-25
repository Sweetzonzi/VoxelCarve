package io.github.sweetzonzi.voxel_carve.mixin.client;

import com.mojang.blaze3d.vertex.PoseStack;
import io.github.sweetzonzi.voxel_carve.client.VoxelDeferredHeatRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在 {@link LevelRenderer#renderLevel} 的半透明绘制前与返回前分别挂钩延迟红热渲染器的 Oculus / Iris 阶段。
 * <ul>
 *     <li>在 {@code RenderType.translucent()} 调用前：Oculus / Iris 的批量实体缓冲
 *         与第一人称实心手部已全部刷新至主深度缓冲，而水体/玻璃尚未绘制，此时抓取 {@code opaqueDepth}
 *         用于前景实体/手部精准遮挡；</li>
 *     <li>在 {@code renderLevel} 返回前（高优先级 {@code 1500}，确保晚于 Oculus / Iris {@code FinalPass}）：
 *         执行延迟红热最终合成。</li>
 * </ul>
 * <p>
 * 非光影模式下延迟红热已在 {@code AFTER_CUTOUT_BLOCKS} 直接绘制完毕，两处回调均以一次布尔判断零开销跳过。
 */
@Mixin(value = LevelRenderer.class, priority = 1500)
public abstract class LevelRendererHeatMixin {

    @Inject(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/RenderType;translucent()Lnet/minecraft/client/renderer/RenderType;"
        )
    )
    private void voxelCarve$beforeTranslucentLayer(
        PoseStack poseStack,
        float partialTick,
        long finishNanoTime,
        boolean renderBlockOutline,
        Camera camera,
        GameRenderer gameRenderer,
        LightTexture lightTexture,
        Matrix4f projectionMatrix,
        CallbackInfo ci
    ) {
        VoxelDeferredHeatRenderer.INSTANCE.onBeforeTranslucentLayer();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void voxelCarve$onRenderLevelReturn(
        PoseStack poseStack,
        float partialTick,
        long finishNanoTime,
        boolean renderBlockOutline,
        Camera camera,
        GameRenderer gameRenderer,
        LightTexture lightTexture,
        Matrix4f projectionMatrix,
        CallbackInfo ci
    ) {
        VoxelDeferredHeatRenderer.INSTANCE.onRenderLevelReturn();
    }
}
